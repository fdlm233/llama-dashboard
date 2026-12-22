import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 集中配置，解析顺序：环境变量 > config.json > 内置默认值。
 * config.json 默认在工作目录，可用 LLAMA_DASHBOARD_CONFIG 指定路径；
 * 首次运行文件不存在时自动探测常见位置并生成一份完整配置供手改。
 * 默认值全部可移植（$HOME 相对），节点专属值只存在于生成的 config.json 里。
 */
final class Config {
    static final Path FILE = Path.of(
            System.getenv().getOrDefault("LLAMA_DASHBOARD_CONFIG", "config.json"));

    private static final String HOME = System.getProperty("user.home", ".");
    private static final Map<String, String> DEFAULTS = defaults();
    private static final Map<String, Object> VALUES = load();

    private Config() {
    }

    private static Map<String, String> defaults() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("dashboard_port", "8090");
        out.put("dashboard_bind", "127.0.0.1");
        out.put("serve_https_port", "8443");
        out.put("llama_service", "llama-server");
        out.put("monitor_config", HOME + "/.config/llama-dashboard/monitor-config.json");
        out.put("selection_file", "profile-selection.txt");
        out.put("control_token_file", "control-token.txt");
        out.put("launch_overrides", HOME + "/.config/llama-dashboard/launch-overrides.json");
        out.put("strata_config", HOME + "/.local/state/strata/launch/balanced-128k.json");
        out.put("tailscale_cli", "tailscale");
        out.put("demo_mode", "false");
        return out;
    }

    static String get(String key, String env) {
        String fromEnv = System.getenv(env);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv;
        }
        if (VALUES.get(key) instanceof String text && !text.isBlank()) {
            return text;
        }
        return DEFAULTS.get(key);
    }

    static Path path(String key, String env) {
        return Path.of(get(key, env));
    }

    static int intOf(String key, String env) {
        try {
            return Integer.parseInt(get(key, env).trim());
        } catch (NumberFormatException error) {
            return Integer.parseInt(DEFAULTS.get(key));
        }
    }

    private static Map<String, Object> load() {
        if (Files.isRegularFile(FILE)) {
            try {
                return MiniJson.parseObject(Files.readString(FILE, StandardCharsets.UTF_8));
            } catch (Exception error) {
                System.err.println("config.json 解析失败，回退环境变量/默认值: " + error.getMessage());
                return Map.of();
            }
        }
        Map<String, String> generated = new LinkedHashMap<>(DEFAULTS);
        generated.putAll(detect());
        try {
            StringBuilder out = new StringBuilder("{\n");
            int i = 0;
            for (Map.Entry<String, String> entry : generated.entrySet()) {
                if (i++ > 0) {
                    out.append(",\n");
                }
                out.append("  ").append(MiniJson.quote(entry.getKey())).append(": ")
                        .append(MiniJson.quote(entry.getValue()));
            }
            Files.writeString(FILE, out.append("\n}\n").toString(), StandardCharsets.UTF_8);
            System.out.println("首次运行，已生成配置: " + FILE.toAbsolutePath());
        } catch (Exception error) {
            System.err.println("config.json 不可写，本次运行使用内存生成配置（未落盘）: " + error.getMessage());
        }
        return new LinkedHashMap<>(generated);
    }

    /** 只探测本机真实存在的位置；探不到的键保留可移植默认值。 */
    private static Map<String, String> detect() {
        Map<String, String> out = new LinkedHashMap<>();
        Path monitor = firstExisting(
                Path.of(HOME, ".config/llama-dashboard/monitor-config.json"),
                Path.of("monitor-config.json"));
        if (monitor != null) {
            out.put("monitor_config", monitor.toString());
        }
        Path strata = Path.of(HOME, ".local/state/strata/launch/balanced-128k.json");
        if (Files.isRegularFile(strata)) {
            out.put("strata_config", strata.toString());
        }
        Path tailscale = Path.of("/usr/bin/tailscale");
        if (Files.isRegularFile(tailscale)) {
            out.put("tailscale_cli", tailscale.toString());
        }
        return out;
    }

    private static Path firstExisting(Path... candidates) {
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}
