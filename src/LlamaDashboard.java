import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class LlamaDashboard {
    private static final String DASHBOARD_RESOURCE = "/dashboard.html";
    private static String dashboardHtml;

    private static final Path CONTROL_TOKEN_FILE = Config.path("control_token_file", "CONTROL_TOKEN_FILE");
    private static final String CONTROL_TOKEN = loadControlToken();
    private static final AtomicBoolean CONTROL_BUSY = new AtomicBoolean(false);
    private static final Set<String> CONTROL_ACTIONS =
            Set.of("start", "stop", "restart", "switch", "proxy_on", "proxy_off");

    private static final int DASHBOARD_PORT = Config.intOf("dashboard_port", "DASHBOARD_PORT");
    private static final long MAX_PROXY_BODY_BYTES = 64L * 1024 * 1024;
    private static final int MAX_CONTROL_BODY_BYTES = 4096;
    private static final String SERVE_HTTPS_PORT = Config.get("serve_https_port", "SERVE_HTTPS_PORT");
    private static final String LLAMA_SERVICE = Config.get("llama_service", "LLAMA_SERVICE");
    private static final HttpClient MODEL_PROXY_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public static void main(String[] args) throws IOException {
        String bindSpec = Config.get("dashboard_bind", "DASHBOARD_BIND");

        Profiles.restoreSelection();
        dashboardHtml = loadDashboardHtml();
        LiveView.start();

        ExecutorService executor = Executors.newFixedThreadPool(8);
        List<HttpServer> servers = new ArrayList<>();

        for (String rawBind : bindSpec.split(",")) {
            String bind = rawBind.trim();
            if (bind.isEmpty()) {
                continue;
            }
            try {
                HttpServer server = HttpServer.create(new InetSocketAddress(bind, DASHBOARD_PORT), 0);
                registerContexts(server);
                server.setExecutor(executor);
                server.start();
                servers.add(server);
                System.out.println("看板地址：http://" + bind + ":" + DASHBOARD_PORT);
            } catch (IOException error) {
                System.err.println("看板绑定失败：http://" + bind + ":" + DASHBOARD_PORT + " -> " + error.getMessage());
            }
        }

        if (servers.isEmpty()) {
            throw new IOException("没有任何地址绑定成功，请检查 DASHBOARD_BIND");
        }
    }

    private static void registerContexts(HttpServer server) {
        server.createContext("/api/status", exchange -> {
            String publicBase = requestBaseUrl(exchange);
            sendJson(exchange, 200, rewriteModelUrl(statusJson(publicBase), publicBase));
        });
        server.createContext("/api/profiles", exchange ->
                sendJson(exchange, 200, Profiles.json(requestBaseUrl(exchange))));
        server.createContext("/api/history", exchange -> sendJson(exchange, 200, HistoryStore.json()));
        server.createContext("/api/requests", exchange -> sendJson(exchange, 200, requestsJson()));
        server.createContext("/api/log", LlamaDashboard::handleLog);
        server.createContext("/api/select", LlamaDashboard::handleSelect);
        server.createContext("/api/control", LlamaDashboard::handleControl);
        server.createContext("/api/launch", LlamaDashboard::handleLaunch);
        server.createContext("/api/launch/estimate", LlamaDashboard::handleLaunchEstimate);
        server.createContext("/api/launch-config", LlamaDashboard::handleLaunchConfig);

        server.createContext("/strata", LlamaDashboard::handleStrataConsole);
        server.createContext("/v1/", LlamaDashboard::handleModelProxy);
        server.createContext("/health", LlamaDashboard::handleModelProxy);
        server.createContext("/props", LlamaDashboard::handleModelProxy);
        server.createContext("/metrics", LlamaDashboard::handleModelProxy);
        server.createContext("/completion", LlamaDashboard::handleModelProxy);
        server.createContext("/tokenize", LlamaDashboard::handleModelProxy);
        server.createContext("/detokenize", LlamaDashboard::handleModelProxy);
        server.createContext("/embedding", LlamaDashboard::handleModelProxy);

        server.createContext("/", exchange -> {
            byte[] body = dashboardHtml.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html;charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
    }

    // ==================== 只读接口 ====================

    private static String statusJson(String publicBase) {
        Snapshot data = LiveView.current();
        Profiles.Profile profile = Profiles.current();
        String base = Collector.jsonOf(
                data,
                Profiles.selected(),
                profile == null ? "" : profile.model(),
                profile == null ? "" : profile.logName(),
                Profiles.recognizes(data.model)
        );

        int close = base.lastIndexOf('}');
        if (close >= 0) {
            base = base.substring(0, close)
                    + ",\"demo\":" + Demo.ENABLED
                    + ",\"profiles\":"
                    + Profiles.profilesArrayJson(publicBase, portFromBase(publicBase))
                    + base.substring(close);
        }
        return base;
    }

    private static String requestsJson() {
        if (Demo.ENABLED) {
            return Demo.requestsJson();
        }
        Profiles.Profile profile = Profiles.current();
        Path log = profile == null ? null : profile.logPath();
        long bootEpoch = bootEpochSeconds();

        StringBuilder out = new StringBuilder("{\"logFile\":")
                .append(MiniJson.quote(profile == null ? "" : profile.logName()))
                .append(",\"sourceExists\":").append(log != null && Files.isRegularFile(log))
                .append(",\"items\":[");

        List<ServerLog.Entry> entries = log == null
                ? List.of()
                : ServerLog.requests(log, bootEpoch, 20);
        for (int i = 0; i < entries.size(); i++) {
            ServerLog.Entry item = entries.get(i);
            if (i > 0) {
                out.append(',');
            }
            out.append(String.format(
                    java.util.Locale.ROOT,
                    "{\"time\":\"%s\",\"status\":\"%s\",\"promptTokens\":%d,\"completionTokens\":%d,"
                            + "\"decodeTps\":%.1f,\"promptTps\":%.1f,\"durationMs\":%d,\"error\":",
                    item.time(), item.status(), item.promptTokens(), item.completionTokens(),
                    item.decodeTps(), item.promptTps(), item.durationMs()
            )).append(item.error() == null ? "null" : MiniJson.quote(item.error())).append('}');
        }
        return out.append("]}").toString();
    }

    private static void handleLog(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            sendJson(exchange, 401, "{\"ok\":false,\"code\":\"unauthorized\",\"message\":\"需要控制令牌\"}");
            return;
        }

        Profiles.Profile profile = Profiles.current();
        Path log = profile == null ? null : profile.logPath();
        int lines = Math.min(queryInt(exchange, "lines", 80), ServerLog.MAX_DISPLAY_LINES);
        if (Demo.ENABLED) {
            sendJson(exchange, 200, Demo.logJson(lines));
            return;
        }

        if (log == null || !Files.isRegularFile(log)) {
            sendJson(exchange, 200, "{\"logFile\":" + MiniJson.quote(profile == null ? "" : profile.logName())
                    + ",\"sourceExists\":false,\"lines\":[]}");
            return;
        }

        StringBuilder out = new StringBuilder("{\"logFile\":")
                .append(MiniJson.quote(profile.logName()))
                .append(",\"sourceExists\":true,\"lines\":[");
        try {
            List<String> tail = ServerLog.tailLines(log, lines);
            for (int i = 0; i < tail.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(MiniJson.quote(tail.get(i)));
            }
        } catch (IOException error) {
            // 读不到就返回空数组，sourceExists 已经说明文件状态
        }
        sendJson(exchange, 200, out.append("]}").toString());
    }

    private static void handleSelect(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            sendJson(exchange, 401, "{\"ok\":false,\"code\":\"unauthorized\",\"message\":\"需要控制令牌\"}");
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"ok\":false,\"code\":\"method_not_allowed\"}");
            return;
        }

        Map<String, Object> payload;
        try {
            payload = readJsonBody(exchange);
        } catch (PayloadTooLargeException error) {
            sendJson(exchange, 413, "{\"ok\":false,\"code\":\"payload_too_large\",\"message\":"
                    + MiniJson.quote(error.getMessage()) + "}");
            return;
        }
        String name = MiniJson.string(payload, "profile", "");
        if (Profiles.byName(name) == null) {
            sendJson(exchange, 400, "{\"ok\":false,\"code\":\"invalid_profile\",\"message\":\"档位不存在\"}");
            return;
        }
        Profiles.select(name);
        sendJson(exchange, 200, "{\"ok\":true,\"code\":\"selected\",\"message\":" + MiniJson.quote(name) + "}");
    }

    // ==================== 控制接口 ====================

    private static void handleControl(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            sendJson(exchange, 401, "{\"ok\":false,\"code\":\"unauthorized\",\"message\":\"需要控制令牌\"}");
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"ok\":false,\"code\":\"method_not_allowed\"}");
            return;
        }
        if (!CONTROL_BUSY.compareAndSet(false, true)) {
            sendJson(exchange, 409, "{\"ok\":false,\"code\":\"busy\",\"message\":\"control operation busy\"}");
            return;
        }

        try {
            Map<String, Object> payload = readJsonBody(exchange);
            String action = MiniJson.string(payload, "action", "");
            if (!CONTROL_ACTIONS.contains(action)) {
                sendJson(exchange, 400, "{\"ok\":false,\"code\":\"invalid_action\",\"message\":\"invalid action\"}");
                return;
            }

            Result result = switch (action) {
                case "proxy_on" -> Demo.ENABLED ? demoResult("proxy_on", "")
                        : new Result(true, "tailscale_on",
                        Tailscale.setServe(true, Integer.toString(DASHBOARD_PORT), SERVE_HTTPS_PORT));
                case "proxy_off" -> Demo.ENABLED ? demoResult("proxy_off", "")
                        : new Result(true, "tailscale_off",
                        Tailscale.setServe(false, Integer.toString(DASHBOARD_PORT), SERVE_HTTPS_PORT));
                case "start" -> controlStart();
                case "stop" -> controlStop();
                case "restart" -> controlRestart();
                default -> controlSwitch(MiniJson.string(payload, "profile", ""));
            };

            sendJson(exchange, result.code().equals("invalid_profile") ? 400 : 200,
                    String.format("{\"ok\":%s,\"code\":\"%s\",\"message\":%s}",
                            result.ok(), result.code(), MiniJson.quote(result.message())));
        } catch (Exception error) {
            if (error instanceof PayloadTooLargeException) {
                sendJson(exchange, 413, "{\"ok\":false,\"code\":\"payload_too_large\",\"message\":"
                        + MiniJson.quote(error.getMessage()) + "}");
                return;
            }
            String message = error.getMessage() == null ? "control failed" : error.getMessage();
            sendJson(exchange, 500,
                    "{\"ok\":false,\"code\":\"failed\",\"message\":" + MiniJson.quote(message) + "}");
        } finally {
            CONTROL_BUSY.set(false);
        }
    }

    private record Result(boolean ok, String code, String message) {
    }

    private static Result demoResult(String action, String name) {
        String[] demo = Demo.control(action, name);
        return new Result(Boolean.parseBoolean(demo[0]), demo[1], demo[2]);
    }

    /**
     * 端口上已经有服务时不能再无脑拉起：新进程会 bind 失败直接退出，
     * 旧进程继续跑，看起来"点了启动但没反应"。换模型走 /switch。
     */
    private static Result controlStart() throws Exception {
        if (Demo.ENABLED) {
            return demoResult("start", "");
        }
        if (!Platform.WINDOWS) {
            if (serviceActive()) {
                return new Result(false, "already_running",
                        Running.model().isEmpty() ? LLAMA_SERVICE + " 已在运行" : Running.model() + " 已在运行，无需重复启动");
            }
            systemctl("start");
            return new Result(true, "started", "systemctl --user start " + LLAMA_SERVICE + " 已执行");
        }

        if (modelOnline()) {
            return new Result(false, "already_running",
                    Running.model().isEmpty() ? "模型已在运行" : Running.model() + " 已在运行，无需重复启动");
        }
        // /health 要等 bind 完成才返回 ok，而模型加载有 6~8 秒窗口。
        // 只探 /health 的话，窗口内的第二次点击会在未就绪的进程旁边再起一个：
        // 两份权重同时进显存，而只有一个能 bind 成功，另一个白占着不走。
        ServerProcess.invalidateCache();
        ServerProcess.Info loading = ServerProcess.find(llamaPort());
        if (loading != null) {
            return new Result(false, "loading",
                    "PID " + loading.pid() + " 已在加载该端口，尚未就绪，未重复启动");
        }
        launchSelected();
        return new Result(true, "started", "本地模型启动命令已发送");
    }

    private static Result controlStop() throws Exception {
        if (Demo.ENABLED) {
            return demoResult("stop", "");
        }
        if (!Platform.WINDOWS) {
            if (!serviceActive()) {
                return new Result(false, "not_running", "当前没有 " + LLAMA_SERVICE + " 在运行");
            }
            systemctl("stop");
            return new Result(true, "stopped", "systemctl --user stop " + LLAMA_SERVICE + " 已执行");
        }

        List<ServerProcess.Info> infos = ServerProcess.findAll(llamaPort());
        if (infos.isEmpty()) {
            return new Result(false, "not_running", "当前没有 llama-server 在运行");
        }
        String failed = killAll(infos);
        if (failed != null) {
            return new Result(false, "kill_failed", "以下进程未能终止，未继续：" + failed);
        }
        return new Result(true, "stopped", "本地模型已关闭");
    }

    private static Result controlRestart() throws Exception {
        if (Demo.ENABLED) {
            return demoResult("restart", "");
        }
        if (!Platform.WINDOWS) {
            systemctl("restart");
            return new Result(true, "restarted", "systemctl --user restart " + LLAMA_SERVICE + " 已执行");
        }

        List<ServerProcess.Info> infos = ServerProcess.findAll(llamaPort());
        if (!infos.isEmpty()) {
            String failed = killAll(infos);
            if (failed != null) {
                return new Result(false, "kill_failed",
                        "以下进程未能终止，未启动新实例：" + failed);
            }
            Thread.sleep(2000);
        }
        launchSelected();
        return new Result(true, "restarted", "本地模型重启命令已发送");
    }

    private static Result controlSwitch(String name) throws Exception {
        if (Demo.ENABLED) {
            return demoResult("switch", name);
        }
        if (Profiles.byName(name) == null) {
            return new Result(false, "invalid_profile", "档位不存在：" + name);
        }
        Profiles.select(name);

        if (!Platform.WINDOWS) {
            systemctl("restart");
            return new Result(true, "switched", "已切换到 " + name + "，并重启 " + LLAMA_SERVICE);
        }

        List<ServerProcess.Info> infos = ServerProcess.findAll(llamaPort());
        if (!infos.isEmpty()) {
            String failed = killAll(infos);
            if (failed != null) {
                return new Result(false, "kill_failed",
                        "以下进程未能终止，未启动新实例：" + failed);
            }
            Thread.sleep(2000);
        }
        launchSelected();
        return new Result(true, "switched", "已切换到 " + name + " 并发送启动命令");
    }

    /** 终止列表里的每个进程；返回 null 表示全部成功，否则返回失败 PID 列表。 */
    private static String killAll(List<ServerProcess.Info> infos) throws Exception {
        List<String> failed = new ArrayList<>();
        for (ServerProcess.Info info : infos) {
            if (!ServerProcess.kill(info.pid())) {
                failed.add(Long.toString(info.pid()));
            }
        }
        ServerProcess.invalidateCache();
        return failed.isEmpty() ? null : String.join("、", failed);
    }

    private static void launchSelected() throws Exception {
        Profiles.Profile profile = Profiles.current();
        if (profile == null || profile.launcher().isEmpty()) {
            throw new IOException("当前档位没有配置 launcher");
        }
        Path launcher = Path.of(profile.launcher());
        if (!Files.isRegularFile(launcher)) {
            throw new IOException("launcher 不存在：" + launcher);
        }
        new ProcessBuilder("pythonw", launcher.toString())
                .directory(launcher.getParent().toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    /** 当前档位的端口；档位缺失或 url 无端口时抛错，绝不回退到 8080。 */
    private static String llamaPort() {
        String port = Profiles.currentPort();
        if (port.isEmpty()) {
            throw new IllegalStateException(
                    "当前档位没有可用端口，检查 monitor-config.json 的 url 字段");
        }
        return port;
    }

    private static boolean modelOnline() {
        try {
            String base = Profiles.currentBase();
            return !base.isEmpty() && Collector.get(base, "/health").contains("ok");
        } catch (Exception error) {
            return false;
        }
    }

    private static boolean serviceActive() {
        try {
            Process process = new ProcessBuilder("systemctl", "--user", "is-active", "--quiet", LLAMA_SERVICE).start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Exception error) {
            return false;
        }
    }

    private static void systemctl(String verb) throws Exception {
        Process process = new ProcessBuilder("systemctl", "--user", verb, LLAMA_SERVICE)
                .redirectErrorStream(true)
                .start();
        // 必须先 waitFor 再读输出：readAllBytes 会阻塞到进程关闭 stdout，
        // 放在 waitFor 前面时挂起的 systemctl 会让 30s 超时永远不触发，
        // 调用线程持有 CONTROL_BUSY 不放，整个控制面永久 409。
        // systemctl 输出只有几 KB，远小于管道缓冲，退出后再读不会死锁。
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            throw new IOException("systemctl 超时: " + verb);
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (process.exitValue() != 0) {
            throw new IOException(output.isEmpty() ? ("systemctl --user " + verb + " 失败") : output);
        }
    }

    private static long bootEpochSeconds() {
        // 用采样快照里记下的进程创建时刻，避免每次请求都扫一遍进程表（实测 843ms）
        return LiveView.current().bootEpochSec;
    }

    // ==================== 启动配置 ====================

    private static Profiles.Profile launchProfile(HttpExchange exchange) throws IOException {
        String name = queryString(exchange, "profile", "");
        if (name.isEmpty()) {
            name = Profiles.selected();
        }
        Profiles.Profile profile = Profiles.byName(name);
        if (profile == null) {
            sendJson(exchange, 400, "{\"ok\":false,\"code\":\"invalid_profile\",\"message\":\"档位不存在\"}");
        }
        return profile;
    }

    private static void handleLaunch(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            sendJson(exchange, 401, "{\"ok\":false,\"code\":\"unauthorized\",\"message\":\"需要控制令牌\"}");
            return;
        }
        Profiles.Profile profile = launchProfile(exchange);
        if (profile == null) {
            return;
        }
        sendJson(exchange, 200, LaunchProbe.json(LaunchProbe.snapshot(profile)));
    }

    private static void handleLaunchEstimate(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            sendJson(exchange, 401, "{\"ok\":false,\"code\":\"unauthorized\",\"message\":\"需要控制令牌\"}");
            return;
        }
        Profiles.Profile profile = launchProfile(exchange);
        if (profile == null) {
            return;
        }
        Map<String, Object> snap = LaunchProbe.snapshot(profile);
        int ctx = queryInt(exchange, "ctx", numberOf(snap.get("ctx")));
        int ngl = queryInt(exchange, "ngl", numberOf(snap.get("ngl")));
        String cache = queryString(exchange, "cache", String.valueOf(snap.get("cache_type")));
        sendJson(exchange, 200, LaunchProbe.json(LaunchProbe.estimate(profile, ctx, ngl, cache)));
    }

    private static void handleLaunchConfig(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            sendJson(exchange, 401, "{\"ok\":false,\"code\":\"unauthorized\",\"message\":\"需要控制令牌\"}");
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"ok\":false,\"code\":\"method_not_allowed\"}");
            return;
        }
        if (!CONTROL_BUSY.compareAndSet(false, true)) {
            sendJson(exchange, 409, "{\"ok\":false,\"code\":\"busy\",\"message\":\"control operation busy\"}");
            return;
        }
        try {
            Map<String, Object> payload = readJsonBody(exchange);
            String name = MiniJson.string(payload, "profile", Profiles.selected());
            Profiles.Profile profile = Profiles.byName(name);
            if (profile == null) {
                sendJson(exchange, 400, "{\"ok\":false,\"code\":\"invalid_profile\",\"message\":\"档位不存在\"}");
                return;
            }
            if (!(payload.get("updates") instanceof Map<?, ?> raw)) {
                sendJson(exchange, 400, "{\"ok\":false,\"code\":\"invalid_updates\",\"message\":\"updates 必须是对象\"}");
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> updates = (Map<String, Object>) raw;
            LaunchProbe.WriteResult result;
            try {
                result = LaunchProbe.applyUpdates(profile, updates);
            } catch (IllegalArgumentException error) {
                sendJson(exchange, 400, "{\"ok\":false,\"code\":\"invalid_flag\",\"message\":"
                        + MiniJson.quote(error.getMessage()) + "}");
                return;
            }
            if (result.changed().isEmpty()) {
                sendJson(exchange, 200, "{\"ok\":true,\"code\":\"unchanged\",\"message\":\"参数与当前一致，未做改动\"}");
                return;
            }
            String code = "saved";
            String message = "已保存 " + String.join("、", result.changed())
                    + (result.backup() == null ? "" : "，备份 " + Path.of(result.backup()).getFileName());
            if (MiniJson.bool(payload, "restart")) {
                Result restarted = controlRestart();
                code = "saved_restarted";
                message += "；" + restarted.message();
            } else {
                message += "；重启后生效";
            }
            sendJson(exchange, 200, "{\"ok\":true,\"code\":\"" + code + "\",\"changed\":"
                    + LaunchProbe.json(result.changed()).trim() + ",\"backup\":"
                    + (result.backup() == null ? "null" : MiniJson.quote(result.backup()))
                    + ",\"message\":" + MiniJson.quote(message) + "}");
        } catch (Exception error) {
            if (error instanceof PayloadTooLargeException) {
                sendJson(exchange, 413, "{\"ok\":false,\"code\":\"payload_too_large\",\"message\":"
                        + MiniJson.quote(error.getMessage()) + "}");
                return;
            }
            String message = error.getMessage() == null ? "launch config failed" : error.getMessage();
            sendJson(exchange, 500, "{\"ok\":false,\"code\":\"failed\",\"message\":" + MiniJson.quote(message) + "}");
        } finally {
            CONTROL_BUSY.set(false);
        }
    }

    private static int numberOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static String queryString(HttpExchange exchange, String key, String fallback) {
        String raw = exchange.getRequestURI().getQuery();
        if (raw == null) {
            return fallback;
        }
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(key)) {
                return java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        return fallback;
    }

    // ==================== 模型 API 代理 ====================

    private static void handleModelProxy(HttpExchange exchange) throws IOException {
        proxyToModel(exchange, exchange.getRequestURI().toString());
    }

    /**
     * Strata 控制台同源前缀代理：控制台资源与 API 全是相对路径，
     * 剥掉 /strata 前缀转发后相对引用自然落在前缀下，局域网/tailnet 同一入口。
     */
    private static void handleStrataConsole(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().toString();
        if (path.equals("/strata")) {
            exchange.getResponseHeaders().set("Location", "/strata/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }
        if (!path.startsWith("/strata/")) {
            sendJson(exchange, 404, "{\"error\":\"not_found\"}");
            return;
        }
        if (Demo.ENABLED) {
            byte[] body = ("<!doctype html><meta charset=utf-8><title>演示模式</title>"
                    + "<body style='font-family:sans-serif;padding:2rem'>"
                    + "<h1>演示模式</h1><p>Strata 控制台是引擎自带网页，演示模式不含引擎，"
                    + "故此处仅为提示页。其余面板均为模拟数据。</p></body>")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html;charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            return;
        }
        proxyToModel(exchange, path.substring("/strata".length()));
    }

    private static void proxyToModel(HttpExchange exchange, String path) throws IOException {
        long start = System.currentTimeMillis();
        String method = exchange.getRequestMethod();
        String base = Profiles.currentBase();
        if (base == null || base.isBlank()) {
            sendJson(exchange, 503, "{\"error\":\"no_model_base\",\"message\":\"当前档位没有配置模型 url\"}");
            return;
        }
        if (Demo.ENABLED) {
            sendJson(exchange, 200, Demo.proxyBody(path, method));
            return;
        }

        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(300));
            copyRequestHeaders(exchange, builder);

            if ("GET".equalsIgnoreCase(method)) {
                builder.GET();
            } else if ("HEAD".equalsIgnoreCase(method)) {
                builder.method("HEAD", HttpRequest.BodyPublishers.noBody());
            } else {
                byte[] body = readLimited(exchange.getRequestBody(), MAX_PROXY_BODY_BYTES);
                builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            }

            HttpResponse<InputStream> response = MODEL_PROXY_CLIENT.send(
                    builder.build(),
                    HttpResponse.BodyHandlers.ofInputStream()
            );

            for (Map.Entry<String, List<String>> entry : response.headers().map().entrySet()) {
                String key = entry.getKey();
                if (isProxySkipHeader(key)) {
                    continue;
                }
                exchange.getResponseHeaders().put(key, entry.getValue());
            }

            exchange.sendResponseHeaders(response.statusCode(), 0);
            if (!"HEAD".equalsIgnoreCase(method)) {
                try (InputStream in = response.body(); OutputStream out = exchange.getResponseBody()) {
                    if (in != null) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) >= 0) {
                            out.write(buf, 0, n);
                            out.flush();
                        }
                    }
                }
            }
            System.out.println("model proxy " + method + " " + path + " status=" + response.statusCode()
                    + " ms=" + (System.currentTimeMillis() - start));
        } catch (Exception error) {
            if (error instanceof PayloadTooLargeException) {
                sendJson(exchange, 413, "{\"error\":\"payload_too_large\",\"message\":"
                        + MiniJson.quote(error.getMessage()) + "}");
                return;
            }
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            sendJson(exchange, 502, "{\"error\":\"model_proxy_failed\",\"message\":" + MiniJson.quote(message) + "}");
            System.err.println("model proxy failed " + method + " " + path + " -> " + message);
        } finally {
            exchange.close();
        }
    }

    private static void copyRequestHeaders(HttpExchange exchange, HttpRequest.Builder builder) {
        for (Map.Entry<String, List<String>> entry : exchange.getRequestHeaders().entrySet()) {
            String key = entry.getKey();
            if (isProxySkipHeader(key) || key.equalsIgnoreCase("Host")) {
                continue;
            }
            for (String value : entry.getValue()) {
                try {
                    builder.header(key, value);
                } catch (IllegalArgumentException ignored) {
                    // HttpClient 会拒绝少量受限头，忽略即可
                }
            }
        }
    }

    private static boolean isProxySkipHeader(String name) {
        return name.equalsIgnoreCase("connection")
                || name.equalsIgnoreCase("content-length")
                || name.equalsIgnoreCase("expect")
                || name.equalsIgnoreCase("host")
                || name.equalsIgnoreCase("upgrade")
                || name.equalsIgnoreCase("transfer-encoding")
                || name.equalsIgnoreCase("accept-encoding");
    }

    private static String requestBaseUrl(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("X-Forwarded-Host");
        if (host == null || host.isBlank()) {
            host = exchange.getRequestHeaders().getFirst("Host");
        }
        if (host == null || host.isBlank()) {
            host = "127.0.0.1:" + DASHBOARD_PORT;
        }

        String proto = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
        boolean https = "https".equalsIgnoreCase(proto)
                || host.contains(".ts.net")
                || host.endsWith(":8443")
                || host.endsWith(":443");
        String scheme = https ? "https" : "http";
        if (!host.contains(":")) {
            host = host + ":" + (https ? "443" : DASHBOARD_PORT);
        }
        return scheme + "://" + host;
    }

    private static String rewriteModelUrl(String text, String baseUrl) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String currentBase = Profiles.currentBase();
        String out = text;
        if (currentBase != null && !currentBase.isBlank()) {
            out = out.replace(currentBase, baseUrl);
        }
        out = out.replace("http://127.0.0.1:8080", baseUrl);
        return out;
    }

    private static String portFromBase(String base) {
        try {
            int value = URI.create(base).getPort();
            return value > 0 ? Integer.toString(value) : "";
        } catch (Exception error) {
            return "";
        }
    }

    // ==================== 工具 ====================

    private static boolean authorized(HttpExchange exchange) {
        String token = exchange.getRequestHeaders().getFirst("X-Control-Token");
        return token != null && CONTROL_TOKEN.equals(token);
    }

    private static Map<String, Object> readJsonBody(HttpExchange exchange) throws IOException {
        String body = new String(readLimited(exchange.getRequestBody(), MAX_CONTROL_BODY_BYTES), StandardCharsets.UTF_8);
        return MiniJson.parseObject(body.isEmpty() ? "{}" : body);
    }

    /** 限长读取：多读 1 字节用于判定超限，超限抛 PayloadTooLargeException 由调用方回 413。 */
    private static byte[] readLimited(InputStream in, long max) throws IOException {
        byte[] body = in.readNBytes((int) max + 1);
        if (body.length > max) {
            throw new PayloadTooLargeException("请求体超过上限 " + max + " 字节");
        }
        return body;
    }

    private static final class PayloadTooLargeException extends IOException {
        PayloadTooLargeException(String message) {
            super(message);
        }
    }

    private static int queryInt(HttpExchange exchange, String key, int fallback) {
        String raw = exchange.getRequestURI().getQuery();
        if (raw == null) {
            return fallback;
        }
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(key)) {
                try {
                    return Integer.parseInt(kv[1]);
                } catch (NumberFormatException error) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    private static String loadDashboardHtml() {
        try (InputStream in = LlamaDashboard.class.getResourceAsStream(DASHBOARD_RESOURCE)) {
            if (in == null) {
                throw new IOException(DASHBOARD_RESOURCE + " 不在 classpath 上");
            }
            String html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (html.isBlank()) {
                throw new IOException(DASHBOARD_RESOURCE + " 内容为空");
            }
            return html;
        } catch (IOException error) {
            throw new RuntimeException(
                    "无法读取 dashboard.html，请确认它已被编译进 jar",
                    error
            );
        }
    }

    private static String loadControlToken() {
        try {
            if (!Files.exists(CONTROL_TOKEN_FILE)) {
                return generateControlToken();
            }
            String token = Files.readString(CONTROL_TOKEN_FILE, StandardCharsets.UTF_8).trim();
            if (token.isEmpty()) {
                throw new IOException("control-token.txt is empty");
            }
            return token;
        } catch (IOException error) {
            throw new RuntimeException(
                    "无法读取控制令牌文件: " + CONTROL_TOKEN_FILE.toAbsolutePath(),
                    error
            );
        }
    }

    /** 首次运行自动生成令牌，陌生人克隆后无需手工准备即可启动。 */
    private static String generateControlToken() throws IOException {
        byte[] raw = new byte[32];
        new java.security.SecureRandom().nextBytes(raw);
        String token = java.util.Base64.getEncoder().encodeToString(raw);
        Path file = CONTROL_TOKEN_FILE.toAbsolutePath();
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Files.writeString(file, token + System.lineSeparator(), StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(file,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException error) {
            // 非 POSIX 文件系统（Windows）没有 600 权限位，跳过收紧
        }
        System.out.println("首次运行，已生成控制令牌: " + file);
        return token;
    }
}
