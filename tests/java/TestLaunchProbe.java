import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯函数单测：不需要 GPU、模型或运行中的服务。
 * 由 scripts/test-unit.sh 以临时 LAUNCH_OVERRIDES/STRATA_CONFIG 环境启动，
 * 写盘语义全部落在临时目录，不碰现网配置。
 */
public class TestLaunchProbe {
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        kvFormulas();
        parseArgvSemantics();
        budgetMargin();
        whitelist();
        ggufSynthetic();
        weightShards();
        llamaWriteSemantics();
        strataWriteSemantics();
        configResolution();
        demoBudget();
        System.out.println("通过 " + passed + " · 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  PASS " + name);
        } else {
            failed++;
            System.out.println("  FAIL " + name);
        }
    }

    private static void throwsIae(String name, Runnable action) {
        try {
            action.run();
            check(name, false);
        } catch (IllegalArgumentException expected) {
            check(name, true);
        }
    }

    private static Map<String, Object> meta(int block, int interval, int kvHeads, int keyLen, int valLen) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("block_count", block);
        m.put("full_attention_interval", interval);
        m.put("head_count_kv", kvHeads);
        m.put("key_length", keyLen);
        m.put("value_length", valLen);
        return m;
    }

    private static void kvFormulas() {
        check("混合注意力 33 层 interval 4 → 8", LaunchProbe.fullAttentionLayers(meta(33, 4, 8, 128, 128)) == 8);
        check("interval 1 → 全层", LaunchProbe.fullAttentionLayers(meta(32, 1, 8, 128, 128)) == 32);
        check("无层数 → 0", LaunchProbe.fullAttentionLayers(meta(0, 4, 8, 128, 128)) == 0);
        check("q8_0 含 scale 34/32", LaunchProbe.bytesPerElement("q8_0") == 1.0625);
        check("q4_0 18/32", LaunchProbe.bytesPerElement("q4_0") == 0.5625);
        check("q4_1 20/32(不跟随笔记本笔误)", LaunchProbe.bytesPerElement("q4_1") == 0.625);
        check("f16=2", LaunchProbe.bytesPerElement("f16") == 2.0);
        Map<String, Object> m = meta(32, 4, 8, 128, 128);
        check("每 token 字节 q8_0", LaunchProbe.kvBytesPerToken(m, "q8_0") == 8L * 8 * 256 * 34 / 32);
        check("每 token 字节 f16", LaunchProbe.kvBytesPerToken(m, "f16") == 8L * 8 * 256 * 2);
        check("KV MiB 换算", LaunchProbe.kvMib(m, 102400, "q8_0") == 1700.0);
        check("KV 随 ctx 单调", LaunchProbe.kvMib(m, 65536, "q8_0") < LaunchProbe.kvMib(m, 131072, "q8_0"));
    }

    private static void parseArgvSemantics() {
        Map<String, Object> args = LaunchProbe.parseArgv(List.of(
                "llama-server", "-m", "/x.gguf", "--flash-attn", "on", "--metrics", "-ngl", "99"));
        check("__exe__ 单独存", "llama-server".equals(args.get("__exe__")));
        check("flag→值", "/x.gguf".equals(args.get("-m")) && "on".equals(args.get("--flash-attn")));
        check("布尔 flag→TRUE", Boolean.TRUE.equals(args.get("--metrics")));
        check("数值 flag", "99".equals(args.get("-ngl")));
        check("argInt 回退", LaunchProbe.argInt(args, "--ctx-size", 7) == 7);
    }

    private static void budgetMargin() {
        check("越线 1MiB 判险", LaunchProbe.overBudget(22400.0 - 128 + 1, 22400));
        check("压线不判险", !LaunchProbe.overBudget(22400.0 - 128, 22400));
        check("无预估不判险", !LaunchProbe.overBudget(null, 22400));
        check("无总量不判险", !LaunchProbe.overBudget(99999.0, 0));
    }

    private static void whitelist() {
        throwsIae("未知 flag 拒", () -> LaunchProbe.validate(false, "--expert-cache", "auto"));
        throwsIae("ctx 超上限拒", () -> LaunchProbe.validate(false, "--ctx-size", "99999999"));
        throwsIae("ctx 低于下限拒", () -> LaunchProbe.validate(false, "--ctx-size", "1"));
        throwsIae("ngl 超范围拒", () -> LaunchProbe.validate(false, "-ngl", "201"));
        throwsIae("负 ngl 拒", () -> LaunchProbe.validate(false, "-ngl", "-1"));
        throwsIae("KV 量化枚举外拒", () -> LaunchProbe.validate(false, "--cache-type-k", "q5_0"));
        throwsIae("strata 档拒 llama flag", () -> LaunchProbe.validate(true, "--ctx-size", "4096"));
        throwsIae("llama 档拒 strata flag", () -> LaunchProbe.validate(false, "--max-context", "4096"));
        LaunchProbe.validate(false, "--ctx-size", "512");
        LaunchProbe.validate(false, "-ngl", "auto");
        LaunchProbe.validate(false, "--ctx-size", null);
        LaunchProbe.validate(true, "--kv", "int8");
        LaunchProbe.validate(true, "--spec", "0");
        check("白名单合法值通过", true);
    }

    // ==================== 合成 GGUF ====================

    private static void le32(DataOutputStream out, int v) throws IOException {
        out.writeInt(Integer.reverseBytes(v));
    }

    private static void le64(DataOutputStream out, long v) throws IOException {
        out.writeLong(Long.reverseBytes(v));
    }

    private static void gstr(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        le64(out, b.length);
        out.write(b);
    }

    private static void kvStr(DataOutputStream out, String key, String value) throws IOException {
        gstr(out, key);
        le32(out, 8);
        gstr(out, value);
    }

    private static void kvU32(DataOutputStream out, String key, int value) throws IOException {
        gstr(out, key);
        le32(out, 4);
        le32(out, value);
    }

    private static Path writeGguf(Path file, boolean withDims, boolean altKeys) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(buf);
        out.writeBytes("GGUF");
        le32(out, 3);
        le64(out, 0); // tensor_count
        int kv = 5 + (altKeys ? 1 : 2) + (withDims ? 4 : 0) + 1;
        le64(out, kv);
        kvStr(out, "general.architecture", "testarch");
        kvU32(out, "testarch.block_count", 32);
        kvU32(out, "testarch.embedding_length", 2048);
        kvU32(out, "testarch.context_length", 131072);
        kvU32(out, "testarch.attention.head_count", 16);
        if (altKeys) {
            kvU32(out, "testarch.linear_num_attention_layers", 4);
        } else {
            kvU32(out, "testarch.full_attention_interval", 4);
            kvU32(out, "testarch.attention.head_count_kv", 8);
        }
        if (withDims) {
            kvU32(out, "testarch.attention.key_length", 128);
            kvU32(out, "testarch.attention.value_length", 128);
            kvU32(out, "testarch.attention.head_dim", 64);
            kvU32(out, "testarch.num_hidden_layers", 99);
        }
        // tokenizer 大数组：只验证被跳过而不入堆
        gstr(out, "tokenizer.ggml.tokens");
        le32(out, 9);
        le32(out, 8);
        le64(out, 3);
        gstr(out, "a");
        gstr(out, "bb");
        gstr(out, "ccc");
        Files.write(file, buf.toByteArray());
        return file;
    }

    private static void ggufSynthetic() throws IOException {
        Path dir = Files.createTempDirectory("gguf-test");
        Path full = writeGguf(dir.resolve("full.gguf"), true, false);
        Map<String, Object> m = LaunchProbe.ggufMeta(full);
        check("合成头 block_count", Integer.valueOf(32).equals(m.get("block_count")));
        check("合成头 interval", Integer.valueOf(4).equals(m.get("full_attention_interval")));
        check("合成头 kv 头数", Integer.valueOf(8).equals(m.get("head_count_kv")));
        check("合成头 key_length 优先于 head_dim", Integer.valueOf(128).equals(m.get("key_length")));
        check("合成头 context_length", Integer.valueOf(131072).equals(m.get("context_length")));
        check("合成头 KV 每 token", LaunchProbe.kvBytesPerToken(m, "q8_0") == 8L * 8 * 256 * 34 / 32);

        Path fallback = writeGguf(dir.resolve("fallback.gguf"), false, true);
        Map<String, Object> f = LaunchProbe.ggufMeta(fallback);
        check("interval 别名键", Integer.valueOf(4).equals(f.get("full_attention_interval")));
        check("kv 头数回退 head_count", Integer.valueOf(16).equals(f.get("head_count_kv")));
        check("key_length 回退 emb/heads", Integer.valueOf(128).equals(f.get("key_length")));
        check("value_length 回退 key_length", Integer.valueOf(128).equals(f.get("value_length")));

        Path broken = dir.resolve("broken.gguf");
        Files.write(broken, "NOT A GGUF FILE".getBytes(StandardCharsets.UTF_8));
        check("损坏头返回空", LaunchProbe.ggufMeta(broken).isEmpty());
        check("缺失文件返回空", LaunchProbe.ggufMeta(dir.resolve("nope.gguf")).isEmpty());
    }

    private static void weightShards() throws IOException {
        Path dir = Files.createTempDirectory("shard-test");
        byte[] mib = new byte[1024 * 1024];
        Files.write(dir.resolve("m-00001-of-00003.gguf"), mib);
        Files.write(dir.resolve("m-00002-of-00003.gguf"), new byte[2 * 1024 * 1024]);
        Files.write(dir.resolve("m-00003-of-00003.gguf"), new byte[3 * 1024 * 1024]);
        check("分片体积求和", LaunchProbe.weightMib(dir.resolve("m-00001-of-00003.gguf")) == 6.0);
        Path single = dir.resolve("single.gguf");
        Files.write(single, mib);
        check("单文件体积", LaunchProbe.weightMib(single) == 1.0);
        check("缺失文件 0", LaunchProbe.weightMib(dir.resolve("nope.gguf")) == 0.0);
    }

    private static Profiles.Profile profile(String name) {
        return new Profiles.Profile(name, "", "", "", "http://127.0.0.1:8080");
    }

    private static void llamaWriteSemantics() throws Exception {
        Path ov = LaunchProbe.OVERRIDES_FILE;
        Files.deleteIfExists(ov);
        Profiles.Profile p = profile("unit-prof");

        LaunchProbe.WriteResult noop = LaunchProbe.applyUpdates(p, Map.of());
        check("noop 不写盘", noop.changed().isEmpty() && noop.backup() == null && !Files.exists(ov));

        LaunchProbe.WriteResult first = LaunchProbe.applyUpdates(p, Map.of("--ctx-size", "65536"));
        check("首写无备份", first.changed().equals(List.of("--ctx-size")) && first.backup() == null);
        check("override 落盘", LaunchProbe.overridesFor("unit-prof").get("--ctx-size").equals("65536"));

        LaunchProbe.WriteResult again = LaunchProbe.applyUpdates(p, Map.of("--ctx-size", "65536"));
        check("同值 noop", again.changed().isEmpty() && again.backup() == null);

        LaunchProbe.WriteResult second = LaunchProbe.applyUpdates(p, Map.of("--ctx-size", "32768"));
        check("改值产备份", second.backup() != null && Files.isRegularFile(Path.of(second.backup())));
        check("备份是改动前原文", Files.readString(Path.of(second.backup())).contains("65536"));

        Thread.sleep(1100); // 备份名按秒戳,避免同秒碰撞
        Map<String, Object> delete = new LinkedHashMap<>();
        delete.put("--ctx-size", null);
        LaunchProbe.WriteResult removed = LaunchProbe.applyUpdates(p, delete);
        check("null 删除 override", removed.changed().equals(List.of("--ctx-size"))
                && LaunchProbe.overridesFor("unit-prof").isEmpty());
    }

    private static void strataWriteSemantics() throws Exception {
        Path cfg = LaunchProbe.STRATA_CONFIG;
        Map<String, Object> root = new LinkedHashMap<>();
        List<String> base = List.of("--max-context", "131072", "--kv", "int8");
        root.put("args", base);
        root.put("args_written", base);
        root.put("args_derived", base);
        Files.writeString(cfg, LaunchProbe.json(root));

        Profiles.Profile p = profile("unit-strata");
        throwsIae("strata 白名单外拒写", () -> {
            try {
                LaunchProbe.applyUpdates(p, Map.of("--expert-cache", "auto"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        check("拒写后配置未动", Files.readString(cfg).contains("131072"));

        LaunchProbe.WriteResult noop = LaunchProbe.applyUpdates(p, Map.of("--max-context", "131072"));
        check("strata noop 不写盘", noop.changed().isEmpty() && noop.backup() == null);

        LaunchProbe.WriteResult changed = LaunchProbe.applyUpdates(p, Map.of("--max-context", "262144"));
        check("strata 改值产备份", changed.backup() != null);
        Map<String, Object> after = MiniJson.parseObject(Files.readString(cfg));
        boolean synced = true;
        for (String key : List.of("args", "args_written", "args_derived")) {
            List<?> list = (List<?>) after.get(key);
            synced &= list.contains("262144") && !list.contains("131072");
        }
        check("三表同步改写", synced);
    }

    private static void demoBudget() {
        Map<String, Object> m = Demo.meta();
        check("demo KV 102400 q8_0 = 6800", LaunchProbe.kvMib(m, 102400, "q8_0") == 6800.0);
        double base = Demo.BASELINE_USED_MIB;
        double safe = base - 6800 + LaunchProbe.kvMib(m, 114688, "q8_0");
        double oom = base - 6800 + LaunchProbe.kvMib(m, 131072, "q8_0");
        check("demo 114688 不越线", !LaunchProbe.overBudget(safe, Demo.GPU_TOTAL_MIB));
        check("demo 131072 判险", LaunchProbe.overBudget(oom, Demo.GPU_TOTAL_MIB));
        check("单测环境 demo 默认关", !Demo.ENABLED);
    }

    private static void configResolution() {
        check("env 覆盖生效", LaunchProbe.OVERRIDES_FILE.toString().equals(System.getenv("LAUNCH_OVERRIDES")));
        check("默认端口可移植", "8090".equals(Config.get("dashboard_port", "DASHBOARD_PORT")));
        check("默认 bind 回环", "127.0.0.1".equals(Config.get("dashboard_bind", "DASHBOARD_BIND")));
        check("首次运行生成配置", Files.isRegularFile(Config.FILE));
    }
}
