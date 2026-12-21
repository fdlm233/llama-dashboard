import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Tailscale Serve 的探测与开关。
 * 单独成类是因为 serveEnabled() 原来挂在请求路径上——每次 /api/status 都要起一个
 * tailscale.exe，而现在它归采样线程定时刷新，控制接口仍然实时调用。
 */
final class Tailscale {
    // 默认走 PATH 找 tailscale；绝对路径用 config.json 的 tailscale_cli / TAILSCALE_CLI 指定
    private static final Path CLI = Config.path("tailscale_cli", "TAILSCALE_CLI");

    private Tailscale() {
    }

    static boolean serveEnabled() {
        try {
            Process process = new ProcessBuilder(
                    CLI.toString(), "serve", "status", "--json"
            ).redirectErrorStream(true).start();

            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            String output = new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8).trim();
            return !output.isEmpty() && !"{}".equals(output);
        } catch (Exception error) {
            return false;
        }
    }

    static String setServe(boolean enabled, String targetPort, String serveHttpsPort) throws Exception {
        String[] args = enabled
                ? new String[]{
                        "serve", "--bg", "--yes",
                        "--https=" + serveHttpsPort,
                        "http://127.0.0.1:" + targetPort
                }
                : new String[]{"serve", "reset"};

        String[] command = new String[args.length + 1];
        command[0] = CLI.toString();
        System.arraycopy(args, 0, command, 1, args.length);

        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        boolean finished = process.waitFor(8, TimeUnit.SECONDS);
        String output = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8).trim();

        if (!finished) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
            throw new IOException(output.contains("Serve is not enabled")
                    ? "Tailscale Serve 未在 tailnet 启用"
                    : "Tailscale Serve timeout");
        }
        if (process.exitValue() != 0) {
            throw new IOException(output.isEmpty() ? "Tailscale Serve failed" : output);
        }
        return enabled ? "Tailscale 反代已开启" : "Tailscale 反代已关闭";
    }
}
