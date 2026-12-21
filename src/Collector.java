import com.sun.management.OperatingSystemMXBean;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Collector {
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final OperatingSystemMXBean OS =
            (OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();

    private Collector() {
    }

    /**
     * base 来自当前档位，不再用固定端口：档位写 8081 时探测仍打 8080，
     * 会让"切了档位"和"看到的数据"各说各话。
     */
    static Snapshot collect(String base) {
        Snapshot data = new Snapshot();
        data.endpoint = base == null ? "" : base;
        probeHealth(data, base);
        if (data.online) {
            probeModels(data, base);
            probeProps(data, base);
            probeSlots(data, base);
            probeMetrics(data, base);
        }
        probeGpu(data);
        probeSystem(data);
        probeUptime(data, base);
        Running.set(data.model, data.online);
        return data;
    }

    private static void probeHealth(Snapshot data, String base) {
        try {
            String body = get(base, "/health");
            data.health = extract(body, "\"status\"\\s*:\\s*\"([^\"]+)\"", "offline");
            data.online = "ok".equalsIgnoreCase(data.health);
        } catch (Exception ignored) {
            data.online = false;
        }
    }

    private static void probeModels(Snapshot data, String base) {
        try {
            String body = get(base, "/v1/models");
            data.model = extract(body, "\"id\"\\s*:\\s*\"([^\"]+)\"", "");
            data.contextWindow = Integer.parseInt(extract(body, "\"n_ctx\"\\s*:\\s*(\\d+)", "0"));
        } catch (Exception ignored) {
        }
    }

    private static void probeProps(Snapshot data, String base) {
        try {
            String body = get(base, "/props");
            data.visionLoaded = Boolean.parseBoolean(
                    extract(body, "\"vision\"\\s*:\\s*(true|false)", "false")
            );
        } catch (Exception ignored) {
        }
    }

    private static void probeSlots(Snapshot data, String base) {
        try {
            String body = get(base, "/slots");
            if (data.contextWindow == 0) {
                data.contextWindow = Integer.parseInt(extract(body, "\"n_ctx\"\\s*:\\s*(\\d+)", "0"));
            }
            data.contextUsedTokens = Integer.parseInt(extract(
                    body,
                    "\"n_past\"\\s*:\\s*(\\d+)",
                    extract(body, "\"n_prompt_tokens\"\\s*:\\s*(\\d+)", "0")
            ));
        } catch (Exception ignored) {
        }
    }

    private static void probeMetrics(Snapshot data, String base) {
        try {
            String body = get(base, "/metrics");
            double promptTokens = metric(body, "llamacpp:prompt_tokens_total");
            double promptSeconds = metric(body, "llamacpp:prompt_seconds_total");
            double predictedTokens = metric(body, "llamacpp:tokens_predicted_total");
            double predictedSeconds = metric(body, "llamacpp:tokens_predicted_seconds_total");

            if (promptSeconds > 0) {
                data.promptTokensPerSecond = promptTokens / promptSeconds;
            }
            if (predictedSeconds > 0) {
                data.tokensPerSecond = predictedTokens / predictedSeconds;
            }
        } catch (Exception ignored) {
        }
    }

    private static void probeGpu(Snapshot data) {
        try {
            Process process = new ProcessBuilder(
                    "nvidia-smi",
                    "--query-gpu=name,memory.total,memory.used,utilization.gpu,temperature.gpu,power.draw",
                    "--format=csv,noheader,nounits"
            ).redirectErrorStream(true).start();

            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return;
            }
            String line = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .strip();
            String[] fields = line.split(",\\s*");
            if (fields.length < 5) {
                return;
            }
            data.gpuName = fields[0];
            data.gpuMemoryTotalMiB = (int) Double.parseDouble(fields[1]);
            data.gpuMemoryUsedMiB = (int) Double.parseDouble(fields[2]);
            data.gpuUtilization = (int) Double.parseDouble(fields[3]);
            data.gpuTemperatureC = Double.parseDouble(fields[4]);
            if (fields.length > 5) {
                data.gpuPowerW = Double.parseDouble(fields[5]);
            }
        } catch (Exception ignored) {
        }
    }

    private static void probeSystem(Snapshot data) {
        try {
            double load = OS.getCpuLoad();
            data.cpuPercent = load < 0 ? 0 : Math.round(load * 1000) / 10.0;
            if (!Platform.WINDOWS) {
                Map<String, Long> mem = readMemInfoKb();
                long totalKb = mem.getOrDefault("MemTotal", 0L);
                long availableKb = mem.getOrDefault("MemAvailable", mem.getOrDefault("MemFree", 0L));
                data.ramTotalMb = (int) (totalKb / 1024);
                data.ramUsedMb = (int) ((totalKb - availableKb) / 1024);
                return;
            }

            long total = OS.getTotalMemorySize();
            long free = OS.getFreeMemorySize();
            data.ramTotalMb = (int) (total / 1048576);
            data.ramUsedMb = (int) ((total - free) / 1048576);
        } catch (Exception ignored) {
        }
    }

    private static Map<String, Long> readMemInfoKb() throws IOException {
        Map<String, Long> out = new java.util.HashMap<>();
        for (String line : Files.readAllLines(Path.of("/proc/meminfo"), StandardCharsets.UTF_8)) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String rest = line.substring(colon + 1).trim();
            String[] parts = rest.split("\\s+");
            if (parts.length == 0) {
                continue;
            }
            try {
                out.put(key, Long.parseLong(parts[0]));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private static void probeUptime(Snapshot data, String base) {
        if (!data.online) {
            return;
        }
        if (Platform.WINDOWS) {
            ServerProcess.Info info = ServerProcess.find(portOf(base));
            if (info != null) {
                // 顺带记下进程创建时刻：/api/requests 换算墙钟要用，
                // 否则每个请求都要再扫一次进程表（实测 843ms）
                data.bootEpochSec = info.createdEpochSec();
                data.uptimeSeconds = Math.max(0, System.currentTimeMillis() / 1000 - info.createdEpochSec());
            }
            return;
        }

        long epochSec = serviceActiveEpochSec();
        if (epochSec > 0) {
            data.bootEpochSec = epochSec;
            data.uptimeSeconds = Math.max(0, System.currentTimeMillis() / 1000 - epochSec);
        }
    }

    private static long serviceActiveEpochSec() {
        String service = Config.get("llama_service", "LLAMA_SERVICE");
        try {
            Process process = new ProcessBuilder(
                    "systemctl", "--user", "show",
                    "-p", "ActiveEnterTimestampMonotonic", "--value", service
            ).redirectErrorStream(true).start();

            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return 0;
            }
            String raw = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            long monoMicros = Long.parseLong(raw);
            if (monoMicros <= 0) {
                return 0;
            }

            String uptime = Files.readString(Path.of("/proc/uptime")).trim().split("\\s+")[0];
            double upSec = Double.parseDouble(uptime);
            return System.currentTimeMillis() / 1000 - (long) (upSec - monoMicros / 1_000_000L);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** 从基址里取端口，取不到就返回空串让进程匹配自然失败（不默认 8080）。 */
    private static String portOf(String base) {
        try {
            int value = URI.create(base).getPort();
            return value > 0 ? Integer.toString(value) : "";
        } catch (Exception error) {
            return "";
        }
    }

    static String get(String base, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(base + path))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new java.io.IOException("HTTP " + response.statusCode());
        }
        return response.body();
    }

    static String extract(String text, String regex, String fallback) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        return matcher.find() ? matcher.group(1) : fallback;
    }

    private static double metric(String text, String name) {
        return Double.parseDouble(extract(text, "(?m)^" + Pattern.quote(name) + "\\s+([^\\s]+)", "0"));
    }

    static String jsonOf(Snapshot data, String profile, String profileModel, String logName,
                         boolean recognized) {
        return String.format(
                Locale.ROOT,
                "{\"online\":%s,\"visionLoaded\":%s,\"health\":\"%s\",\"model\":\"%s\","
                        + "\"profile\":%s,\"profileModel\":%s,\"logFile\":%s,"
                        + "\"endpoint\":%s,\"recognized\":%s,\"sampledAt\":%d,"
                        + "\"contextWindow\":%d,\"contextUsedTokens\":%d,\"contextUsagePercent\":%d,"
                        + "\"tokensPerSecond\":%.1f,\"promptTokensPerSecond\":%.1f,"
                        + "\"gpuName\":\"%s\",\"gpuMemoryTotalMiB\":%d,\"gpuMemoryUsedMiB\":%d,"
                        + "\"gpuUtilization\":%d,\"gpuTemperatureC\":%.1f,\"gpuPowerW\":%.1f,"
                        + "\"cpuPercent\":%.1f,\"ramUsedMb\":%d,\"ramTotalMb\":%d,"
                        + "\"uptimeSeconds\":%d,\"proxyEnabled\":%s}",
                data.online,
                data.visionLoaded,
                MiniJson.escape(data.health),
                MiniJson.escape(data.model),
                MiniJson.quote(profile),
                MiniJson.quote(profileModel),
                MiniJson.quote(logName),
                MiniJson.quote(data.endpoint),
                recognized,
                data.sampledAt,
                data.contextWindow,
                data.contextUsedTokens,
                data.contextUsagePercent(),
                data.tokensPerSecond,
                data.promptTokensPerSecond,
                MiniJson.escape(data.gpuName),
                data.gpuMemoryTotalMiB,
                data.gpuMemoryUsedMiB,
                data.gpuUtilization,
                data.gpuTemperatureC,
                data.gpuPowerW,
                data.cpuPercent,
                data.ramUsedMb,
                data.ramTotalMb,
                data.uptimeSeconds,
                data.proxyEnabled
        );
    }
}
