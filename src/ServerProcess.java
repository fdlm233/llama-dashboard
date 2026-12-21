import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * llama-server 进程信息。日志行首时间戳是运行时长，换算墙钟必须要进程创建时刻；
 * 关闭也按 PID 杀，避免 taskkill /IM 误伤另一档位正在跑的实例。
 */
final class ServerProcess {
    private static final String SEP = "@@|@@";
    // CIM 的 CreationDate 是 .NET DateTime，Ticks 从 0001-01-01 起算，
    // 不是 FILETIME 的 1601 纪元
    private static final long EPOCH_OFFSET_TICKS = 621_355_968_000_000_000L;
    private static final long CACHE_MS = 15_000;

    record Info(long pid, long createdEpochSec, String cmdline) {
    }

    private static volatile Info cached;
    private static volatile long cachedAt;

    /** port 为 null 时返回任意一个 llama-server 进程。 */
    static Info find(String port) {
        long now = System.currentTimeMillis();
        Info cached = ServerProcess.cached;
        if (cached != null && now - cachedAt < CACHE_MS && (port == null || matches(cached, port))) {
            return cached;
        }

        for (Info info : scan()) {
            if (port == null || matches(info, port)) {
                ServerProcess.cached = info;
                ServerProcess.cachedAt = now;
                return info;
            }
        }
        return null;
    }

    /**
     * 该端口上的**全部** llama-server 进程。
     * 启动守卫只能判断"有没有"，但清理必须判断"有几个"——
     * 一旦重复进程已经存在，只杀第一个会把剩下那个继续留在显存里。
     */
    static List<Info> findAll(String port) {
        List<Info> out = new ArrayList<>();
        for (Info info : scan()) {
            if (port == null || matches(info, port)) {
                out.add(info);
            }
        }
        return out;
    }

    private static List<Info> scan() {
        List<Info> out = new ArrayList<>();
        // Java 的 ProcessBuilder 会吃掉脚本里的双引号，PowerShell 再把 -Filter 的
        // 单引号当语法消耗掉，所以这里完全不依赖引号形式的 WQL
        String script = "Get-CimInstance Win32_Process"
                + " | Where-Object Name -eq llama-server.exe"
                + " | ForEach-Object { [string]$_.ProcessId + '" + SEP + "'"
                + " + $_.CreationDate.ToUniversalTime().Ticks + '" + SEP + "'"
                + " + $_.CommandLine }";

        for (String line : run(script)) {
            // SEP 含正则元字符 |，必须按字面量切，否则 ticks 会落到空段
            String[] parts = line.split(java.util.regex.Pattern.quote(SEP), 3);
            if (parts.length < 3) {
                continue;
            }
            long pid;
            long ticks;
            try {
                pid = Long.parseLong(parts[0].trim());
                ticks = Long.parseLong(parts[1].trim());
            } catch (NumberFormatException error) {
                continue;
            }
            out.add(new Info(pid, (ticks - EPOCH_OFFSET_TICKS) / 10_000_000L, parts[2].trim()));
        }
        return out;
    }

    static void invalidateCache() {
        cached = null;
        cachedAt = 0;
    }

    static boolean kill(long pid) throws Exception {
        Process process = new ProcessBuilder("taskkill.exe", "/PID", Long.toString(pid), "/F")
                .redirectErrorStream(true)
                .start();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new java.io.IOException("taskkill timeout");
        }
        return process.exitValue() == 0;
    }

    private static boolean matches(Info info, String port) {
        return port.equals(argValue(info.cmdline(), "--port"));
    }

    /** 从命令行里取 flag 的值，够定位 --port 和 --alias 用。 */
    static String argValue(String cmdline, String flag) {
        String[] parts = cmdline.split("\\s+");
        for (int i = 0; i < parts.length - 1; i++) {
            if (parts[i].equals(flag)) {
                return parts[i + 1];
            }
        }
        return null;
    }

    private static List<String> run(String script) {
        List<String> out = new ArrayList<>();
        try {
            Process process = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script
            ).redirectErrorStream(true).start();

            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return out;
            }
            String text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            for (String line : text.split("\\r?\\n")) {
                if (line.contains(SEP)) {
                    out.add(line);
                }
            }
        } catch (Exception error) {
            // 探测失败当作没找到，调用方按离线处理
        }
        return out;
    }
}
