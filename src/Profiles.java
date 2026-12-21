import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 档位注册表。列表读 monitor_config（config.json / MONITOR_CONFIG 环境变量），
 * 默认 ~/.config/llama-dashboard/monitor-config.json。
 * 本看板自己的选择存在 selection_file（默认 profile-selection.txt），不回写共享配置——
 * 桌面控制台也在写它的 default_port，两边写同一个键会互相覆盖。
 */
final class Profiles {
    static final Path CONFIG_FILE = Config.path("monitor_config", "MONITOR_CONFIG");
    static final Path SELECTION_FILE = Config.path("selection_file", "LLAMA_SELECTION_FILE");

    record Profile(String name, String model, String log, String launcher, String url) {
        String logName() {
            return log.isEmpty() ? "未配置" : Path.of(log).getFileName().toString();
        }

        Path logPath() {
            return log.isEmpty() ? null : Path.of(log);
        }

        boolean launcherExists() {
            return !launcher.isEmpty() && Files.isRegularFile(Path.of(launcher));
        }

        /**
         * 探测基址。url 缺失或非法时返回空串——探测会自然失败并显示离线，
         * 绝不回退到某个默认端口：静默回退正是"档位选 4B、数据来自 8080 上的 9B"的根源。
         */
        String base() {
            String trimmed = url == null ? "" : url.trim();
            while (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            return trimmed;
        }

        String port() {
            try {
                int value = URI.create(base()).getPort();
                return value > 0 ? Integer.toString(value) : "";
            } catch (Exception error) {
                return "";
            }
        }
    }

    private static volatile List<Profile> cache = List.of();
    private static volatile long cacheStamp = -1;
    private static volatile String selected = "";

    static synchronized List<Profile> all() {
        if (Demo.ENABLED) {
            return Demo.PROFILES;
        }
        long stamp = configStamp();
        if (stamp != cacheStamp) {
            cache = readConfig();
            cacheStamp = stamp;
        }
        return cache;
    }

    static synchronized String selected() {
        List<Profile> profiles = all();
        if (profiles.isEmpty()) {
            return "";
        }
        if (profiles.stream().noneMatch(p -> p.name().equals(selected))) {
            selected = firstUsable(profiles);
            persist(selected);
        }
        return selected;
    }

    static synchronized Profile current() {
        return byName(selected());
    }

    /** 当前档位的探测基址；无档位时返回空串，调用方按离线处理。 */
    static String currentBase() {
        Profile profile = current();
        return profile == null ? "" : profile.base();
    }

    static String currentPort() {
        Profile profile = current();
        return profile == null ? "" : profile.port();
    }

    /** 实际运行的模型能否在档位表里对上号。 */
    static boolean recognizes(String runningModel) {
        if (runningModel == null || runningModel.isBlank()) {
            return false;
        }
        String needle = normalize(runningModel);
        return all().stream()
                .anyMatch(p -> !p.model().isBlank() && normalize(p.model()).equals(needle));
    }

    static Profile byName(String name) {
        return all().stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
    }

    /** 用户显式选择，档位不存在时抛错给接口返回 400。 */
    static synchronized void select(String name) throws IOException {
        if (byName(name) == null) {
            throw new IOException("invalid profile: " + name);
        }
        selected = name;
        persist(name);
    }

    /**
     * 网页看板起了 4B，本地台打开就该认出 4B 并停在 4B 档，
     * 而不是继续显示"我要起 9B"。alias 不在档位列表里时保持原选择。
     */
    static synchronized void alignTo(String runningModel) {
        if (runningModel == null || runningModel.isBlank()) {
            return;
        }
        String needle = normalize(runningModel);
        all().stream()
                .filter(p -> !p.model().isBlank() && normalize(p.model()).equals(needle))
                .findFirst()
                .ifPresent(p -> {
                    if (!p.name().equals(selected)) {
                        selected = p.name();
                        persist(p.name());
                    }
                });
    }

    private static String normalize(String value) {
        return value.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
    }

    private static long configStamp() {
        try {
            return Files.getLastModifiedTime(CONFIG_FILE).toMillis();
        } catch (IOException error) {
            return -1;
        }
    }

    private static List<Profile> readConfig() {
        List<Profile> out = new ArrayList<>();
        try {
            Map<String, Object> root = MiniJson.parseObject(
                    Files.readString(CONFIG_FILE, StandardCharsets.UTF_8)
            );
            Object ports = root.get("ports");
            if (ports instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> raw) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> map = (Map<String, Object>) raw;
                        String name = MiniJson.string(map, "name", "");
                        if (name.isEmpty()) {
                            continue;
                        }
                        out.add(new Profile(
                                name,
                                MiniJson.string(map, "model", ""),
                                MiniJson.string(map, "log", ""),
                                MiniJson.string(map, "launcher", ""),
                                MiniJson.string(map, "url", "")
                        ));
                    }
                }
            }
            if (!out.isEmpty() && selected.isEmpty()) {
                selected = firstUsableWithDefault(out, MiniJson.string(root, "default_port", ""));
            }
        } catch (Exception error) {
            // 配置缺失或损坏时保持空列表，接口会明确报"档位列表为空"
        }
        return List.copyOf(out);
    }

    private static String firstUsable(List<Profile> profiles) {
        return profiles.get(0).name();
    }

    private static String firstUsableWithDefault(List<Profile> profiles, String defaultPort) {
        return profiles.stream()
                .map(Profile::name)
                .filter(name -> name.equals(defaultPort))
                .findFirst()
                .orElse(profiles.get(0).name());
    }

    private static void persist(String name) {
        try {
            Files.writeString(SELECTION_FILE, name + System.lineSeparator(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            // 选不了下次再选，不影响读取
        }
    }

    static void restoreSelection() {
        try {
            if (Files.isRegularFile(SELECTION_FILE)) {
                String name = Files.readString(SELECTION_FILE, StandardCharsets.UTF_8).trim();
                if (!name.isEmpty()) {
                    selected = name;
                }
            }
        } catch (IOException error) {
            // 用配置里的默认档位
        }
    }

    static String json() {
        return json(currentBase());
    }

    static String json(String publicBase) {
        String publicPort = portFromBase(publicBase);
        StringBuilder out = new StringBuilder("{\"selected\":")
                .append(MiniJson.quote(selected()))
                .append(",\"runningModel\":")
                .append(MiniJson.quote(Running.model()));
        out.append(",\"profiles\":").append(profilesArrayJson(publicBase, publicPort));
        return out.append('}').toString();
    }

    static String profilesArrayJson() {
        return profilesArrayJson(currentBase(), currentPort());
    }

    static String profilesArrayJson(String publicBase, String publicPort) {
        StringBuilder out = new StringBuilder("[");
        List<Profile> profiles = all();
        for (int i = 0; i < profiles.size(); i++) {
            Profile p = profiles.get(i);
            if (i > 0) {
                out.append(',');
            }
            String url = p.base();
            String port = p.port();
            if (!publicBase.isBlank() && url.equals(currentBase())) {
                url = publicBase;
                port = publicPort;
            }
            out.append("{\"name\":").append(MiniJson.quote(p.name()))
                    .append(",\"model\":").append(MiniJson.quote(p.model()))
                    .append(",\"url\":").append(MiniJson.quote(url))
                    .append(",\"port\":").append(MiniJson.quote(port))
                    .append(",\"log\":").append(MiniJson.quote(p.log()))
                    .append(",\"logName\":").append(MiniJson.quote(p.logName()))
                    .append(",\"launcher\":").append(MiniJson.quote(p.launcher()))
                    .append(",\"launcherExists\":").append(p.launcherExists())
                    .append('}');
        }
        return out.append(']').toString();
    }

    private static String portFromBase(String base) {
        try {
            int value = URI.create(base).getPort();
            return value > 0 ? Integer.toString(value) : "";
        } catch (Exception error) {
            return "";
        }
    }
}
