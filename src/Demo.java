import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 无 GPU 演示模式（demo_mode=1 / DEMO_MODE=1）：假快照跑完整面板，可体验预算闸门。
 * 数据全部模拟且接口带 demo 标记，界面必须挂横幅，不允许冒充实测。
 * 写盘只落工作目录 demo-launch-overrides.json / demo-strata.json，不碰现网配置。
 */
final class Demo {
    static final boolean ENABLED = isOn(Config.get("demo_mode", "DEMO_MODE"));

    static final Path OVERRIDES = Path.of("demo-launch-overrides.json");
    static final Path STRATA = Path.of("demo-strata.json");

    static final int GPU_TOTAL_MIB = 22400;
    static final double WEIGHT_MIB = 13500;
    static final int BASE_CTX = 102400;
    // 权重 + KV(102400, q8_0) + CUDA 320 + 计算 200；差分预估同配置代入即等于它
    static final double BASELINE_USED_MIB = 20820;
    static final int STRATA_CTX = 262144;

    static final List<Profiles.Profile> PROFILES = List.of(
            new Profiles.Profile("demo-llama", "demo-llama-32b", "", "", "http://127.0.0.1:8080"),
            new Profiles.Profile("demo-strata", "demo-strata-35b", "", "", "http://127.0.0.1:8081"));

    private static final List<String> LLAMA_ARGV = List.of(
            "llama-server", "-m", "/demo/demo-llama-32b-q8_0.gguf",
            "--ctx-size", Integer.toString(BASE_CTX), "-ngl", "99",
            "--cache-type-k", "q8_0", "--cache-type-v", "q8_0",
            "--flash-attn", "on", "--metrics", "--port", "8080");
    private static final List<String> STRATA_ARGV = List.of(
            "--max-context", Integer.toString(STRATA_CTX), "--kv", "int8",
            "--prefill", "2048", "--spec", "0");

    private static final Map<String, Boolean> RUNNING = new LinkedHashMap<>();
    private static final Map<String, Long> STARTED_AT = new LinkedHashMap<>();
    // 生效参数在启动/重启时快照（同真机：override 改完要重启才进命令行）
    private static final Map<String, Map<String, Object>> EFFECTIVE = new LinkedHashMap<>();

    static {
        if (ENABLED) {
            for (Profiles.Profile p : PROFILES) {
                RUNNING.put(p.name(), true);
                STARTED_AT.put(p.name(), System.currentTimeMillis() / 1000 - 3600);
                refresh(p.name());
            }
            try {
                if (!Files.isRegularFile(STRATA)) {
                    Map<String, Object> root = new LinkedHashMap<>();
                    root.put("args", STRATA_ARGV);
                    root.put("args_written", STRATA_ARGV);
                    root.put("args_derived", STRATA_ARGV);
                    Files.writeString(STRATA, LaunchProbe.json(root), StandardCharsets.UTF_8);
                }
            } catch (Exception error) {
                System.err.println("演示 Strata 配置初始化失败: " + error.getMessage());
            }
        }
    }

    private Demo() {
    }

    private static boolean isOn(String value) {
        return value != null && (value.equals("1") || value.equalsIgnoreCase("true"));
    }

    static boolean running(String profile) {
        return RUNNING.getOrDefault(profile, false);
    }

    /** 演示模型架构：32 层全注意力、8 KV 头、128 维，q8_0 下 6800MiB@102400。 */
    static Map<String, Object> meta() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("architecture", "demo");
        m.put("block_count", 32);
        m.put("full_attention_interval", 1);
        m.put("head_count", 32);
        m.put("head_count_kv", 8);
        m.put("key_length", 128);
        m.put("value_length", 128);
        m.put("embedding_length", 4096);
        m.put("context_length", 131072);
        return m;
    }

    /** 重启时把 pending override 合进生效参数（llama last-wins；Strata 以三表文件为权威）。 */
    private static void refresh(String name) {
        boolean strata = LaunchProbe.isStrata(name);
        List<String> argv = new ArrayList<>(strata ? STRATA_ARGV : LLAMA_ARGV);
        if (strata) {
            try {
                Map<String, Object> root = MiniJson.parseObject(
                        Files.readString(STRATA, StandardCharsets.UTF_8));
                if (root.get("args") instanceof List<?> list) {
                    argv = new ArrayList<>(List.of("strata"));
                    for (Object item : list) {
                        if (item instanceof String text) {
                            argv.add(text);
                        }
                    }
                }
            } catch (Exception error) {
                // 演示配置被删时回退内置默认
            }
        }
        Map<String, Object> args = LaunchProbe.parseArgv(argv);
        if (!strata) {
            args.putAll(LaunchProbe.overridesFor(name));
        }
        EFFECTIVE.put(name, args);
    }

    static Map<String, Object> args(Profiles.Profile profile) {
        if (!EFFECTIVE.containsKey(profile.name())) {
            refresh(profile.name());
        }
        return new LinkedHashMap<>(EFFECTIVE.get(profile.name()));
    }

    static Map<String, Object> launchSnapshot(Profiles.Profile profile) {
        boolean strata = LaunchProbe.isStrata(profile.name());
        Map<String, Object> args = args(profile);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("engine", strata ? "strata" : "llama.cpp");
        out.put("online", running(profile.name()));
        out.put("pid", running(profile.name()) ? 4242 : 0);
        out.put("port", profile.port());
        out.put("args", args);

        int ctx;
        String cache;
        long kvPerToken;
        double kvNow;
        if (strata) {
            ctx = LaunchProbe.argInt(args, "--max-context", STRATA_CTX);
            cache = LaunchProbe.argString(args, "--kv", "int8");
            kvPerToken = cache.equals("f16")
                    ? LaunchProbe.STRATA_KV_BYTES_PER_TOKEN * 2 : LaunchProbe.STRATA_KV_BYTES_PER_TOKEN;
            kvNow = kvPerToken * (double) ctx / (1024 * 1024);
            out.put("model_path", "");
            out.put("meta", Map.of());
            out.put("weight_mib", 0.0);
            out.put("kv_source", "strata-measured-constant");
            out.put("prefill", LaunchProbe.argInt(args, "--prefill", 0));
            out.put("spec", LaunchProbe.argInt(args, "--spec", 0));
            out.put("ngl", 0);
            out.put("cpu_layers", 0);
        } else {
            Map<String, Object> meta = meta();
            ctx = LaunchProbe.argInt(args, "--ctx-size", BASE_CTX);
            cache = LaunchProbe.argString(args, "--cache-type-k", "f16");
            kvPerToken = LaunchProbe.kvBytesPerToken(meta, cache);
            kvNow = kvPerToken * (double) ctx / (1024 * 1024);
            out.put("model_path", "/demo/demo-llama-32b-q8_0.gguf");
            out.put("meta", meta);
            out.put("weight_mib", WEIGHT_MIB);
            out.put("kv_source", "measured");
            int block = 32;
            int ngl = LaunchProbe.argInt(args, "-ngl", block);
            ngl = Math.max(0, Math.min(ngl, block));
            out.put("ngl", ngl);
            out.put("cpu_layers", block - ngl);
        }
        out.put("ctx", ctx);
        out.put("cache_type", cache);
        out.put("kv_per_token_bytes", kvPerToken);
        out.put("kv_mib", LaunchProbe.round1(kvNow));
        out.put("batch", LaunchProbe.argInt(args, "--batch-size", 2048));
        out.put("ubatch", LaunchProbe.argInt(args, "--ubatch-size", 512));
        out.put("threads", LaunchProbe.argInt(args, "-t", 16));
        out.put("flash_attn", LaunchProbe.argString(args, "--flash-attn", "on"));
        out.put("mmproj_path", "");
        out.put("mmproj_offloaded", true);
        out.put("overrides", LaunchProbe.overridesFor(profile.name()));
        return out;
    }

    /** 假采样：占用随当前生效 ctx 的 KV 线性变化，叠加小幅正弦抖动让曲线活起来。 */
    static Snapshot collect(String base) {
        Profiles.Profile profile = PROFILES.stream()
                .filter(p -> p.base().equals(base)).findFirst().orElse(PROFILES.get(0));
        boolean strata = LaunchProbe.isStrata(profile.name());
        boolean online = running(profile.name());
        Map<String, Object> snap = launchSnapshot(profile);
        int ctx = ((Number) snap.get("ctx")).intValue();
        double kvNow = ((Number) snap.get("kv_mib")).doubleValue();
        double t = System.currentTimeMillis() / 1000.0;
        double jitter = Math.sin(t / 5) * 12;

        Snapshot data = new Snapshot();
        data.online = online;
        data.health = online ? "ok" : "offline";
        data.model = online ? profile.model() : "";
        data.endpoint = base;
        data.visionLoaded = false;
        data.contextWindow = ctx;
        data.contextUsedTokens = online ? (int) (ctx * (0.13 + 0.02 * Math.sin(t / 17))) : 0;
        data.tokensPerSecond = online ? 28 + 6 * Math.sin(t / 7) : 0;
        data.promptTokensPerSecond = online ? 420 + 80 * Math.sin(t / 11) : 0;
        data.gpuName = "Demo GPU 22G (simulated)";
        data.gpuMemoryTotalMiB = GPU_TOTAL_MIB;
        data.gpuMemoryUsedMiB = online
                ? (int) Math.round((strata ? 12900 + kvNow * 0.35 : WEIGHT_MIB + kvNow + 520) + jitter)
                : (int) Math.round(320 + jitter);
        data.gpuUtilization = online ? (int) Math.round(38 + 25 * Math.sin(t / 6)) : 0;
        data.gpuTemperatureC = 52 + 6 * Math.sin(t / 13);
        data.gpuPowerW = online ? 120 + 40 * Math.sin(t / 9) : 18;
        data.cpuPercent = 12 + 5 * Math.sin(t / 8);
        data.ramTotalMb = 30720;
        data.ramUsedMb = (int) Math.round(18000 + 400 * Math.sin(t / 21));
        long started = STARTED_AT.getOrDefault(profile.name(), System.currentTimeMillis() / 1000);
        data.bootEpochSec = started;
        data.uptimeSeconds = online ? Math.max(0, System.currentTimeMillis() / 1000 - started) : 0;
        Running.set(data.model, data.online);
        return data;
    }

    /** 控制面模拟：只改内存状态，不碰 systemctl / 进程 / Tailscale。返回 {ok, code, message}。 */
    static String[] control(String action, String name) {
        String target = name.isEmpty() ? Profiles.selected() : name;
        switch (action) {
            case "proxy_on", "proxy_off" -> {
                return new String[]{"true", "demo_proxy", "演示模式不操作 Tailscale Serve"};
            }
            case "start" -> {
                if (running(target)) {
                    return new String[]{"false", "already_running", target + " 已在运行（模拟）"};
                }
                RUNNING.put(target, true);
                STARTED_AT.put(target, System.currentTimeMillis() / 1000);
                refresh(target);
                return new String[]{"true", "started", "演示模型已启动（模拟）"};
            }
            case "stop" -> {
                if (!running(target)) {
                    return new String[]{"false", "not_running", target + " 没有在运行（模拟）"};
                }
                RUNNING.put(target, false);
                return new String[]{"true", "stopped", "演示模型已停止（模拟）"};
            }
            case "restart" -> {
                RUNNING.put(target, true);
                STARTED_AT.put(target, System.currentTimeMillis() / 1000);
                refresh(target);
                return new String[]{"true", "restarted", "演示模型已重启（模拟）"};
            }
            default -> {
                if (Profiles.byName(target) == null) {
                    return new String[]{"false", "invalid_profile", "档位不存在：" + target};
                }
                try {
                    Profiles.select(target);
                } catch (Exception error) {
                    return new String[]{"false", "failed", error.getMessage()};
                }
                RUNNING.put(target, true);
                STARTED_AT.put(target, System.currentTimeMillis() / 1000);
                refresh(target);
                return new String[]{"true", "switched", "已切换到 " + target + "（模拟重启）"};
            }
        }
    }

    static String requestsJson() {
        long now = System.currentTimeMillis() / 1000;
        StringBuilder out = new StringBuilder("{\"logFile\":\"demo.engine.log\",\"sourceExists\":true,\"items\":[");
        int[][] rows = {{12, 512, 180, 31, 460, 6200}, {47, 1024, 96, 29, 440, 4100},
                {95, 256, 220, 33, 470, 7300}};
        for (int i = 0; i < rows.length; i++) {
            int[] r = rows[i];
            if (i > 0) {
                out.append(',');
            }
            out.append(String.format(java.util.Locale.ROOT,
                    "{\"time\":\"%s\",\"status\":\"done\",\"promptTokens\":%d,\"completionTokens\":%d,"
                            + "\"decodeTps\":%d,\"promptTps\":%d,\"durationMs\":%d,\"error\":null}",
                    java.time.Instant.ofEpochSecond(now - r[0]).toString(), r[1], r[2], r[3], r[4], r[5]));
        }
        return out.append("]}").toString();
    }

    static String logJson(int lines) {
        List<String> fake = List.of(
                "demo: loading model /demo/demo-llama-32b-q8_0.gguf (simulated)",
                "demo: KV self size = 6800.00 MiB (q8_0, ctx 102400)",
                "demo: CUDA context 320 MiB, compute buffer 200 MiB",
                "demo: server listening on http://127.0.0.1:8080",
                "demo: slot update: n_past 13312, decode 31.2 t/s",
                "demo: 演示模式日志为模拟内容，不代表真实引擎输出");
        StringBuilder out = new StringBuilder("{\"logFile\":\"demo.engine.log\",\"sourceExists\":true,\"lines\":[");
        int n = Math.min(lines, fake.size());
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(MiniJson.quote(fake.get(i)));
        }
        return out.append("]}").toString();
    }

    /** 模型代理在演示模式下的假响应；/strata/ 由调用方单独回 HTML 提示。 */
    static String proxyBody(String path, String method) {
        Profiles.Profile profile = Profiles.current();
        Map<String, Object> snap = launchSnapshot(profile == null ? PROFILES.get(0) : profile);
        int ctx = ((Number) snap.get("ctx")).intValue();
        double kvMib = ((Number) snap.get("kv_mib")).doubleValue();
        if (path.startsWith("/health")) {
            return "{\"status\":\"ok\"}";
        }
        if (path.startsWith("/metrics")) {
            return "llama_cache_capacity_bytes " + (long) (kvMib * 1024 * 1024) + "\n";
        }
        if (path.startsWith("/v1/models")) {
            return "{\"data\":[{\"id\":\"" + snapModel(snap) + "\",\"n_ctx\":" + ctx
                    + ",\"meta\":{\"n_ctx\":" + ctx + "}}]}";
        }
        if (path.startsWith("/props")) {
            return "{\"vision\":false}";
        }
        if (path.startsWith("/slots")) {
            return "[{\"n_ctx\":" + ctx + ",\"n_past\":" + (int) (ctx * 0.13) + "}]";
        }
        if ("POST".equalsIgnoreCase(method)) {
            return "{\"id\":\"demo-1\",\"object\":\"chat.completion\",\"model\":\"" + snapModel(snap)
                    + "\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"演示模式：这是模拟回复，没有真实推理。\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":16,\"completion_tokens\":24,\"total_tokens\":40}}";
        }
        return "{\"demo\":true,\"message\":\"演示模式假响应\"}";
    }

    private static String snapModel(Map<String, Object> snap) {
        Profiles.Profile profile = Profiles.current();
        return profile == null ? "demo" : profile.model();
    }
}
