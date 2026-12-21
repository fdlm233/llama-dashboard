import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 启动参数探测 + 显存预算 + 差量改写。
 * 公式契约来自笔记本控制台 test_launch_probe.py：KV 按全注意力层数算、
 * 差分预估以实测占用为基准、128MiB 安全余量、noop 不写盘、改写必带备份。
 * Linux 侧进程信息改读 /proc，launcher 改写落 override 文件而非 Python 列表手术。
 */
final class LaunchProbe {
    // 演示模式写盘隔离：demo-*.json 落工作目录，绝不碰现网 override / Strata 配置
    static final Path OVERRIDES_FILE = Demo.ENABLED
            ? Demo.OVERRIDES : Config.path("launch_overrides", "LAUNCH_OVERRIDES");
    static final Path STRATA_CONFIG = Demo.ENABLED
            ? Demo.STRATA : Config.path("strata_config", "STRATA_CONFIG");

    static final int CUDA_CONTEXT_MIB = 320;
    // 与笔记本 launch_probe.py 的 COMPUTE_BASE_MIB 对齐（常量，不随 ubatch 缩放）
    static final int COMPUTE_BASE_MIB = 200;
    static final int SAFETY_MARGIN_MIB = 128;
    // 节点实测 int8 弹性 KV ≈11.3KiB/token；Strata 无 GGUF 头可读，用常量
    static final long STRATA_KV_BYTES_PER_TOKEN = 11571;

    private LaunchProbe() {
    }

    record Proc(long pid, List<String> argv) {
    }

    static boolean isStrata(String profileName) {
        return profileName != null && profileName.toLowerCase().contains("strata");
    }

    /** 扫 /proc 找占用该端口的推理进程；只认 llama-server / strata，避免误认看板自己。 */
    static Proc findServer(String port) {
        if (port == null || port.isEmpty()) {
            return null;
        }
        try (var dirs = Files.newDirectoryStream(Path.of("/proc"), "[0-9]*")) {
            for (Path dir : dirs) {
                byte[] raw;
                try {
                    raw = Files.readAllBytes(dir.resolve("cmdline"));
                } catch (IOException error) {
                    continue;
                }
                if (raw.length == 0) {
                    continue;
                }
                List<String> argv = new ArrayList<>();
                for (String part : new String(raw, StandardCharsets.UTF_8).split("\0")) {
                    if (!part.isEmpty()) {
                        argv.add(part);
                    }
                }
                if (argv.isEmpty()) {
                    continue;
                }
                String exe = Path.of(argv.get(0)).getFileName().toString();
                // Strata 的端口在 terminal wrapper（python strata.py serve）上，
                // 引擎进程 cmdline 没有 --port，只认 exe 会漏掉它
                boolean strataWrapper = argv.stream().anyMatch(a -> a.endsWith("strata.py"));
                if (!exe.contains("llama-server") && !exe.contains("strata") && !strataWrapper) {
                    continue;
                }
                for (int i = 1; i < argv.size(); i++) {
                    String arg = argv.get(i);
                    if (arg.equals("--port") && i + 1 < argv.size() && argv.get(i + 1).equals(port)) {
                        return new Proc(Long.parseLong(dir.getFileName().toString()), argv);
                    }
                    if (arg.equals("--port=" + port)) {
                        return new Proc(Long.parseLong(dir.getFileName().toString()), argv);
                    }
                }
            }
        } catch (IOException error) {
            // 扫不到当作没运行，调用方按离线处理
        }
        return null;
    }

    /** flag→值；布尔 flag→true；与笔记本 parse_cmdline 同语义（__exe__ 单独存）。 */
    static Map<String, Object> parseArgv(List<String> argv) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (argv.isEmpty()) {
            return out;
        }
        out.put("__exe__", argv.get(0));
        for (int i = 1; i < argv.size(); i++) {
            String token = argv.get(i);
            if (!token.startsWith("-")) {
                continue;
            }
            if (i + 1 < argv.size() && !argv.get(i + 1).startsWith("-")) {
                out.put(token, argv.get(i + 1));
                i++;
            } else {
                out.put(token, Boolean.TRUE);
            }
        }
        return out;
    }

    static String argString(Map<String, Object> args, String flag, String fallback) {
        Object value = args.get(flag);
        return value instanceof String text ? text : fallback;
    }

    static int argInt(Map<String, Object> args, String flag, int fallback) {
        Object value = args.get(flag);
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException error) {
                return fallback;
            }
        }
        return fallback;
    }

    /**
     * 流式读 GGUF 头：只存标量整数和 architecture 字符串，数组一律跳过，
     * 避免把 tokenizer 大数组整块入堆。损坏/缺失返回空 map（契约同笔记本）。
     */
    static Map<String, Object> ggufMeta(Path model) {
        Map<String, Object> raw = new LinkedHashMap<>();
        if (model == null || !Files.isRegularFile(model)) {
            return Map.of();
        }
        try (DataInputStream in = new DataInputStream(Files.newInputStream(model))) {
            byte[] magic = new byte[4];
            in.readFully(magic);
            if (!new String(magic, StandardCharsets.US_ASCII).equals("GGUF")) {
                return Map.of();
            }
            long version = u32(in);
            if (version < 2 || version > 3) {
                return Map.of();
            }
            u64(in); // tensor_count
            long kvCount = u64(in);
            if (kvCount > 200_000) {
                return Map.of();
            }
            for (long i = 0; i < kvCount; i++) {
                String key = str(in);
                long type = u32(in);
                if (type == 8) {
                    String value = str(in);
                    if (key.equals("general.architecture")) {
                        raw.put(key, value);
                    }
                } else if (type == 9) {
                    skipArray(in);
                } else {
                    Object value = scalar(in, type);
                    if (value != null) {
                        raw.put(key, value);
                    }
                }
            }
        } catch (Exception error) {
            return Map.of();
        }
        String arch = raw.get("general.architecture") instanceof String a ? a : "";
        if (arch.isEmpty()) {
            return Map.of();
        }
        // 回退链与笔记本 gguf_meta/_pick 对齐：不同导出工具键名不一
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("architecture", arch);
        int block = pick(raw, arch, 0, "block_count", "num_hidden_layers");
        out.put("block_count", block);
        int interval = pick(raw, arch, 0, "full_attention_interval",
                "attention.full_attention_interval", "linear_num_attention_layers");
        out.put("full_attention_interval", interval > 0 ? interval : 1);
        int heads = pick(raw, arch, 0, "attention.head_count", "num_attention_heads");
        out.put("head_count", heads);
        int kvHeads = pick(raw, arch, heads, "attention.head_count_kv", "num_key_value_heads");
        out.put("head_count_kv", kvHeads);
        int emb = pick(raw, arch, 0, "embedding_length", "hidden_size");
        int keyLen = pick(raw, arch, 0, "attention.key_length", "attention.head_dim");
        if (keyLen <= 0) {
            keyLen = heads > 0 ? emb / heads : 0;
        }
        out.put("key_length", keyLen);
        int valLen = pick(raw, arch, keyLen, "attention.value_length");
        out.put("value_length", valLen);
        out.put("embedding_length", emb);
        out.put("context_length", pick(raw, arch, 0, "context_length"));
        return out;
    }

    private static int pick(Map<String, Object> raw, String arch, int fallback, String... suffixes) {
        for (String suffix : suffixes) {
            for (String key : new String[]{arch + "." + suffix, "general." + suffix}) {
                if (raw.get(key) instanceof Number n) {
                    return n.intValue();
                }
            }
        }
        return fallback;
    }

    private static long u32(DataInputStream in) throws IOException {
        return Integer.reverseBytes(in.readInt()) & 0xFFFFFFFFL;
    }

    private static long u64(DataInputStream in) throws IOException {
        return Long.reverseBytes(in.readLong());
    }

    private static String str(DataInputStream in) throws IOException {
        long len = u64(in);
        if (len > 64L * 1024 * 1024) {
            throw new IOException("GGUF 字符串长度异常");
        }
        byte[] buf = new byte[(int) len];
        in.readFully(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static Object scalar(DataInputStream in, long type) throws IOException {
        return switch ((int) type) {
            case 0 -> (int) in.readUnsignedByte();
            case 1 -> (int) in.readByte();
            case 2 -> (int) Short.reverseBytes(in.readShort());
            case 3 -> (int) Short.reverseBytes(in.readShort());
            case 4 -> u32(in);
            case 5 -> Integer.reverseBytes(in.readInt());
            case 6 -> Float.intBitsToFloat(Integer.reverseBytes(in.readInt()));
            case 7 -> in.readBoolean();
            case 10 -> u64(in);
            case 11 -> Long.reverseBytes(in.readLong());
            case 12 -> Double.longBitsToDouble(Long.reverseBytes(in.readLong()));
            default -> null;
        };
    }

    private static void skipArray(DataInputStream in) throws IOException {
        long elemType = u32(in);
        long count = u64(in);
        if (count > 100_000_000) {
            throw new IOException("GGUF 数组长度异常");
        }
        for (long i = 0; i < count; i++) {
            if (elemType == 8) {
                long len = u64(in);
                skipFully(in, len);
            } else if (elemType == 9) {
                skipArray(in);
            } else {
                skipFully(in, scalarSize(elemType));
            }
        }
    }

    private static long scalarSize(long type) {
        return switch ((int) type) {
            case 0, 1, 7 -> 1;
            case 2, 3 -> 2;
            case 4, 5, 6 -> 4;
            case 10, 11, 12 -> 8;
            default -> 0;
        };
    }

    private static void skipFully(DataInputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long skipped = in.skipBytes((int) Math.min(left, 1 << 20));
            if (skipped <= 0) {
                throw new IOException("GGUF 截断");
            }
            left -= skipped;
        }
    }

    /** 混合注意力：每 interval 层才有一层产生 KV；33 层 interval 4 → 8（契约测试锁定）。 */
    static int fullAttentionLayers(Map<String, Object> meta) {
        int block = meta.get("block_count") instanceof Number n ? n.intValue() : 0;
        int interval = meta.get("full_attention_interval") instanceof Number n ? n.intValue() : 1;
        if (block <= 0) {
            return 0;
        }
        return interval <= 1 ? block : block / interval;
    }

    /** ggml 块量化含 scale 开销：q8_0=34/32、q4_0=18/32、q4_1=20/32 字节每元素。 */
    static double bytesPerElement(String cache) {
        return switch (cache == null ? "f16" : cache) {
            case "q8_0" -> 1.0625;
            case "q4_0" -> 0.5625;
            case "q4_1" -> 0.625;
            default -> 2.0;
        };
    }

    static long kvBytesPerToken(Map<String, Object> meta, String cache) {
        int heads = meta.get("head_count_kv") instanceof Number n ? n.intValue() : 0;
        int keyLen = meta.get("key_length") instanceof Number n ? n.intValue() : 0;
        int valLen = meta.get("value_length") instanceof Number n ? n.intValue() : 0;
        long elements = (long) fullAttentionLayers(meta) * heads * (keyLen + valLen);
        return Math.round(elements * bytesPerElement(cache));
    }

    static double kvMib(Map<String, Object> meta, int ctx, String cache) {
        return kvBytesPerToken(meta, cache) * (double) ctx / (1024 * 1024);
    }

    /** 分片 GGUF 要把兄弟分片一起算，否则权重少算三分之二。 */
    static double weightMib(Path model) {
        if (model == null || !Files.isRegularFile(model)) {
            return 0;
        }
        String name = model.getFileName().toString();
        int marker = name.indexOf("-00001-of-");
        if (marker < 0) {
            return sizeMib(model);
        }
        String prefix = name.substring(0, marker);
        String suffix = name.substring(name.indexOf("-of-", marker) + 4);
        double total = 0;
        try (var shards = Files.newDirectoryStream(model.getParent(), prefix + "-*-of-" + suffix)) {
            for (Path shard : shards) {
                total += sizeMib(shard);
            }
        } catch (IOException error) {
            return sizeMib(model);
        }
        return total;
    }

    private static double sizeMib(Path file) {
        try {
            return Files.size(file) / (1024.0 * 1024.0);
        } catch (IOException error) {
            return 0;
        }
    }

    private static final java.net.http.HttpClient METRICS_HTTP = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(2)).build();
    private static final java.util.regex.Pattern METRIC_KV_CAPACITY = java.util.regex.Pattern.compile(
            "^(?:llama_cache_capacity_bytes|llamacpp:cache_capacity_bytes)(?:\\{[^}]*\\})?\\s+([0-9.eE+-]+)",
            java.util.regex.Pattern.MULTILINE);

    /** /metrics 的 KV 容量实测字节（同笔记本 metrics_cache）；取不到返回 0。 */
    static double measuredKvMib(String port) {
        try {
            var request = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + port + "/metrics"))
                    .timeout(java.time.Duration.ofSeconds(3)).GET().build();
            var response = METRICS_HTTP.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return 0;
            }
            var matcher = METRIC_KV_CAPACITY.matcher(response.body());
            if (matcher.find()) {
                return Double.parseDouble(matcher.group(1)) / (1024 * 1024);
            }
        } catch (Exception error) {
            // 引擎没开 --metrics 或暂时不可达：回退按架构计算
        }
        return 0;
    }

    /** 运行中实际生效的启动参数快照；离线时 args 为空但模型文件元数据仍可读。 */
    static Map<String, Object> snapshot(Profiles.Profile profile) {
        if (Demo.ENABLED) {
            return Demo.launchSnapshot(profile);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        boolean strata = isStrata(profile.name());
        Proc proc = findServer(profile.port());
        // Strata 参数以 launch json 为权威：wrapper cmdline 只有 --profile/--host/--port
        Map<String, Object> args = strata
                ? parseArgv(strataArgv())
                : (proc == null ? Map.of() : parseArgv(proc.argv()));
        out.put("engine", strata ? "strata" : "llama.cpp");
        out.put("online", proc != null);
        out.put("pid", proc == null ? 0 : proc.pid());
        out.put("port", profile.port());
        out.put("args", args);

        String modelPath = argString(args, "-m", "");
        if (modelPath.isEmpty() && profile.model().endsWith(".gguf")) {
            modelPath = profile.model();
        }
        Map<String, Object> meta = modelPath.isEmpty() ? Map.of() : ggufMeta(Path.of(modelPath));
        int block = meta.get("block_count") instanceof Number n ? n.intValue() : 0;
        out.put("model_path", modelPath);
        out.put("meta", meta);
        out.put("weight_mib", round1(weightMib(modelPath.isEmpty() ? null : Path.of(modelPath))));

        int ctx;
        String cache;
        long kvPerToken;
        double kvNowMib;
        String kvSource;
        if (strata) {
            ctx = argInt(args, "--max-context", 0);
            cache = argString(args, "--kv", "int8");
            kvPerToken = cache.equals("f16") ? STRATA_KV_BYTES_PER_TOKEN * 2 : STRATA_KV_BYTES_PER_TOKEN;
            kvNowMib = kvPerToken * (double) ctx / (1024 * 1024);
            kvSource = "strata-measured-constant";
            out.put("prefill", argInt(args, "--prefill", 0));
            out.put("spec", argInt(args, "--spec", 0));
        } else {
            ctx = argInt(args, "--ctx-size", argInt(args, "-c", 0));
            cache = argString(args, "--cache-type-k", "f16");
            kvPerToken = kvBytesPerToken(meta, cache);
            kvNowMib = kvPerToken * (double) ctx / (1024 * 1024);
            kvSource = "computed";
            if (proc != null) {
                double measured = measuredKvMib(profile.port());
                if (measured > 0) {
                    kvNowMib = measured;
                    kvSource = "measured";
                }
            }
        }
        out.put("ctx", ctx);
        out.put("cache_type", cache);
        out.put("kv_per_token_bytes", kvPerToken);
        out.put("kv_mib", round1(kvNowMib));
        out.put("kv_source", kvSource);

        String nglRaw = argString(args, "-ngl", argString(args, "--n-gpu-layers", "auto"));
        int ngl = block;
        if (!nglRaw.equals("auto")) {
            try {
                ngl = Integer.parseInt(nglRaw.trim());
            } catch (NumberFormatException error) {
                ngl = block;
            }
            ngl = Math.max(0, Math.min(ngl, block));
        }
        out.put("ngl", ngl);
        out.put("cpu_layers", block > 0 ? Math.max(0, block - ngl) : 0);
        out.put("batch", argInt(args, "--batch-size", argInt(args, "-b", 0)));
        out.put("ubatch", argInt(args, "--ubatch-size", 0));
        out.put("threads", argInt(args, "-t", argInt(args, "--threads", 0)));
        out.put("flash_attn", argString(args, "--flash-attn", "off"));
        out.put("mmproj_path", argString(args, "--mmproj", ""));
        out.put("mmproj_offloaded", !args.containsKey("--no-mmproj-offload"));
        out.put("overrides", overridesFor(profile.name()));
        return out;
    }

    private static List<String> strataArgv() {
        try {
            Map<String, Object> root = MiniJson.parseObject(
                    Files.readString(STRATA_CONFIG, StandardCharsets.UTF_8));
            List<String> argv = new ArrayList<>();
            argv.add("strata");
            if (root.get("args") instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String text) {
                        argv.add(text);
                    }
                }
            }
            return argv;
        } catch (Exception error) {
            return List.of("strata");
        }
    }

    /**
     * 显存预算。在线时主路径是差分：实测占用 - 旧 KV + 新 KV，不依赖任何估算常量；
     * 离线才退到绝对四笔账（权重按 ngl 比例折算，偏保守，界面必须标明）。
     */
    static Map<String, Object> estimate(Profiles.Profile profile, int ctx, int ngl, String cache) {
        Map<String, Object> snap = snapshot(profile);
        Snapshot gpu = LiveView.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("engine", snap.get("engine"));
        boolean strata = "strata".equals(snap.get("engine"));
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) snap.get("meta");
        int block = meta.get("block_count") instanceof Number n ? n.intValue() : 0;

        double kvNew;
        if (strata) {
            long perToken = "f16".equals(cache) ? STRATA_KV_BYTES_PER_TOKEN * 2 : STRATA_KV_BYTES_PER_TOKEN;
            kvNew = perToken * (double) ctx / (1024 * 1024);
            out.put("weights_mib", 0);
            out.put("cuda_context_mib", 0);
            out.put("compute_mib", 0);
            out.put("source", "strata-elastic");
        } else {
            kvNew = kvMib(meta, ctx, cache);
            double share = block > 0 ? Math.max(0, Math.min(ngl, block)) / (double) block : 0;
            double weights = doubleOf(snap.get("weight_mib")) * share;
            String mmprojPath = String.valueOf(snap.get("mmproj_path"));
            if (Boolean.TRUE.equals(snap.get("mmproj_offloaded")) && !mmprojPath.isEmpty()) {
                weights += weightMib(Path.of(mmprojPath));
            }
            out.put("weights_mib", round1(weights));
            out.put("cuda_context_mib", CUDA_CONTEXT_MIB);
            out.put("compute_mib", COMPUTE_BASE_MIB);
            out.put("source", "absolute");
        }
        out.put("kv_mib", round1(kvNew));
        double total = round1(doubleOf(out.get("weights_mib")) + kvNew
                + doubleOf(out.get("cuda_context_mib")) + doubleOf(out.get("compute_mib")));
        out.put("total_mib", total);

        Double predicted = null;
        int ctxNow = intOf(snap.get("ctx"));
        if (!strata && Boolean.TRUE.equals(snap.get("online")) && gpu.gpuMemoryUsedMiB > 0 && ctxNow > 0 && block > 0) {
            // KV 基准优先 /metrics 实测容量，取不到才按架构算（同笔记本 snapshot→predict 链）
            double kvNow = "measured".equals(snap.get("kv_source"))
                    ? doubleOf(snap.get("kv_mib"))
                    : kvMib(meta, ctxNow, String.valueOf(snap.get("cache_type")));
            predicted = round1(gpu.gpuMemoryUsedMiB - kvNow + kvNew);
            out.put("source", "measured-baseline");
        }
        out.put("predicted_mib", predicted);
        out.put("baseline_used_mib", gpu.gpuMemoryUsedMiB);
        out.put("gpu_total_mib", gpu.gpuMemoryTotalMiB);
        out.put("risk", overBudget(predicted == null ? total : predicted, gpu.gpuMemoryTotalMiB));
        return out;
    }

    static boolean overBudget(Double value, int totalMib) {
        return value != null && totalMib > 0 && value > totalMib - SAFETY_MARGIN_MIB;
    }

    private static double doubleOf(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0;
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    static double round1(double value) {
        return Math.round(value * 10) / 10.0;
    }

    // ==================== 差量改写 ====================

    private static final Map<String, String> LLAMA_FLAGS = Map.of(
            "--ctx-size", "int:512:1048576",
            "-ngl", "ngl",
            "--batch-size", "int:32:8192",
            "--ubatch-size", "int:8:4096",
            "-t", "int:1:64",
            "--cache-type-k", "enum:f16,q8_0,q4_0,q4_1",
            "--cache-type-v", "enum:f16,q8_0,q4_0,q4_1",
            "--flash-attn", "enum:on,off");
    private static final Map<String, String> STRATA_FLAGS = Map.of(
            "--max-context", "int:4096:1048576",
            "--kv", "enum:int8,f16",
            "--prefill", "int:512:8192",
            "--spec", "int:0:4");

    record WriteResult(List<String> changed, String backup) {
    }

    /** 白名单 + 值域校验；null 表示删除该 override（回到 launcher 默认），不是删基础 flag。 */
    static void validate(boolean strata, String flag, Object value) {
        String rule = (strata ? STRATA_FLAGS : LLAMA_FLAGS).get(flag);
        if (rule == null) {
            throw new IllegalArgumentException("不在白名单的参数: " + flag);
        }
        if (value == null) {
            return;
        }
        String text = String.valueOf(value);
        if (rule.equals("ngl")) {
            if (text.equals("auto")) {
                return;
            }
            checkInt(rule, flag, text, 0, 200);
            return;
        }
        if (rule.startsWith("int:")) {
            String[] bounds = rule.split(":");
            checkInt(rule, flag, text, Integer.parseInt(bounds[1]), Integer.parseInt(bounds[2]));
            return;
        }
        if (rule.startsWith("enum:") && !List.of(rule.substring(5).split(",")).contains(text)) {
            throw new IllegalArgumentException(flag + " 取值非法: " + text);
        }
    }

    private static void checkInt(String rule, String flag, String text, int min, int max) {
        int value;
        try {
            value = Integer.parseInt(text.trim());
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(flag + " 需要整数: " + text);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(flag + " 超出范围 " + min + ".." + max + ": " + text);
        }
    }

    static Map<String, String> overridesFor(String profile) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, Object> root = readOverrides();
        if (root.get(profile) instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getValue() instanceof String text) {
                    out.put(String.valueOf(entry.getKey()), text);
                }
            }
        }
        return out;
    }

    private static Map<String, Object> readOverrides() {
        try {
            return MiniJson.parseObject(Files.readString(OVERRIDES_FILE, StandardCharsets.UTF_8));
        } catch (Exception error) {
            return new LinkedHashMap<>();
        }
    }

    /** 只写真正变化的项；noop 不写盘不产备份（契约同笔记本 write_args_file）。 */
    static WriteResult applyUpdates(Profiles.Profile profile, Map<String, Object> updates) throws IOException {
        boolean strata = isStrata(profile.name());
        for (Map.Entry<String, Object> entry : updates.entrySet()) {
            validate(strata, entry.getKey(), entry.getValue());
        }
        return strata ? applyStrata(updates) : applyLlama(profile.name(), updates);
    }

    private static WriteResult applyLlama(String profile, Map<String, Object> updates) throws IOException {
        Map<String, Object> root = readOverrides();
        Map<String, String> existing = overridesFor(profile);
        Map<String, String> desired = new LinkedHashMap<>(existing);
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, Object> entry : updates.entrySet()) {
            String flag = entry.getKey();
            if (entry.getValue() == null) {
                if (desired.remove(flag) != null) {
                    changed.add(flag);
                }
            } else {
                String text = String.valueOf(entry.getValue());
                if (!text.equals(desired.get(flag))) {
                    desired.put(flag, text);
                    changed.add(flag);
                }
            }
        }
        if (changed.isEmpty()) {
            return new WriteResult(List.of(), null);
        }
        root.put(profile, desired);
        String backup = backup(OVERRIDES_FILE);
        writeAtomic(OVERRIDES_FILE, json(root));
        return new WriteResult(changed, backup);
    }

    /** Strata 运行配置三表（args/args_written/args_derived）必须同步改，否则下次 launch 回滚。 */
    private static WriteResult applyStrata(Map<String, Object> updates) throws IOException {
        Map<String, Object> root = MiniJson.parseObject(
                Files.readString(STRATA_CONFIG, StandardCharsets.UTF_8));
        List<String> base = stringList(root.get("args"));
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, Object> entry : updates.entrySet()) {
            String now = flagValue(base, entry.getKey());
            String next = entry.getValue() == null ? null : String.valueOf(entry.getValue());
            if (!java.util.Objects.equals(now, next)) {
                changed.add(entry.getKey());
            }
        }
        if (changed.isEmpty()) {
            return new WriteResult(List.of(), null);
        }
        for (String key : List.of("args", "args_written", "args_derived")) {
            List<String> list = stringList(root.get(key));
            for (Map.Entry<String, Object> entry : updates.entrySet()) {
                setFlag(list, entry.getKey(), entry.getValue() == null ? null : String.valueOf(entry.getValue()));
            }
            root.put(key, list);
        }
        String backup = backup(STRATA_CONFIG);
        writeAtomic(STRATA_CONFIG, json(root));
        return new WriteResult(changed, backup);
    }

    private static List<String> stringList(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String text) {
                    out.add(text);
                }
            }
        }
        return out;
    }

    private static String flagValue(List<String> argv, String flag) {
        for (int i = 0; i < argv.size() - 1; i++) {
            if (argv.get(i).equals(flag)) {
                return argv.get(i + 1);
            }
        }
        return null;
    }

    private static void setFlag(List<String> argv, String flag, String value) {
        for (int i = 0; i < argv.size() - 1; i++) {
            if (argv.get(i).equals(flag)) {
                if (value == null) {
                    argv.remove(i + 1);
                    argv.remove(i);
                } else {
                    argv.set(i + 1, value);
                }
                return;
            }
        }
        if (value != null) {
            argv.add(flag);
            argv.add(value);
        }
    }

    private static String backup(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path bak = file.resolveSibling(file.getFileName() + ".bak-" + stamp);
        Files.copy(file, bak);
        return bak.toString();
    }

    private static void writeAtomic(Path file, String text) throws IOException {
        // 演示模式的 demo-*.json 是纯文件名，getParent() 为 null
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    // ==================== JSON 输出 ====================

    static String json(Object value) {
        StringBuilder out = new StringBuilder();
        writeJson(value, out, 0);
        return out.append('\n').toString();
    }

    private static void writeJson(Object value, StringBuilder out, int depth) {
        String pad = "  ".repeat(depth);
        String padIn = "  ".repeat(depth + 1);
        if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                out.append("{}");
                return;
            }
            out.append("{\n");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(",\n");
                }
                first = false;
                out.append(padIn).append(MiniJson.quote(String.valueOf(entry.getKey()))).append(": ");
                writeJson(entry.getValue(), out, depth + 1);
            }
            out.append('\n').append(pad).append('}');
        } else if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                out.append("[]");
                return;
            }
            out.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    out.append(",\n");
                }
                out.append(padIn);
                writeJson(list.get(i), out, depth + 1);
            }
            out.append('\n').append(pad).append(']');
        } else if (value instanceof String text) {
            out.append(MiniJson.quote(text));
        } else if (value instanceof Double d) {
            out.append(String.format(java.util.Locale.ROOT, "%.1f", d));
        } else if (value == null) {
            out.append("null");
        } else {
            out.append(value);
        }
    }
}
