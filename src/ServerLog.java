import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * llama-server 日志读取与请求解析。
 * 行首时间戳是运行时长（分.秒.毫秒.微秒），要配进程创建时刻才能换成墙钟。
 */
final class ServerLog {
    /** 显示上限：日志面板一次最多给这么多行。 */
    static final int MAX_DISPLAY_LINES = 400;
    /** 解析窗口要远大于显示窗口，否则 graphs reused 这类刷屏会把请求行挤出去。 */
    static final int MAX_READ_LINES = 4000;
    private static final int TAIL_BYTES = 2 * 1024 * 1024;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final Pattern LEAD = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)\\s");
    private static final Pattern TASK_ID = Pattern.compile("task (\\d+) \\|");
    private static final Pattern INIT = Pattern.compile("llama_server: initializing");
    private static final Pattern PROMPT = Pattern.compile(
            "prompt eval time =\\s+([\\d.]+) ms /\\s+(\\d+) tokens \\(\\s*[\\d.]+ ms per token,\\s+([\\d.]+) tokens per second\\)");
    private static final Pattern EVAL = Pattern.compile(
            "(?<!prompt )eval time =\\s+([\\d.]+) ms /\\s+(\\d+) tokens \\(\\s*[\\d.]+ ms per token,\\s+([\\d.]+) tokens per second\\)");
    private static final Pattern TOTAL = Pattern.compile(
            "total time =\\s+([\\d.]+) ms /\\s+(\\d+) tokens");
    private static final Pattern ERROR = Pattern.compile(
            "send_error: task id = (\\d+), error: (.*)");
    private static final Pattern RELEASE = Pattern.compile(
            "release: id\\s+\\d+ \\| task (\\d+) \\| stop processing: n_tokens = (\\d+), truncated = (\\d)");

    record Entry(long epochSec, String time, String status, long promptTokens,
                 long completionTokens, double decodeTps, double promptTps,
                 long durationMs, String error) {
    }

    private static final class Mutable {
        long epochSec = -1;
        long promptTokens = -1;
        long completionTokens = -1;
        double decodeTps;
        double promptTps;
        long durationMs = -1;
        String error;
        boolean truncated;
        boolean finished;
    }

    static List<String> tailLines(Path path, int requested) throws IOException {
        int limit = Math.max(1, Math.min(requested, MAX_READ_LINES));
        long size = Files.size(path);
        long start = Math.max(0, size - TAIL_BYTES);
        List<String> lines = new ArrayList<>();

        try (SeekableByteChannel channel = Files.newByteChannel(path)) {
            channel.position(start);
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(size - start, Integer.MAX_VALUE));
            while (buffer.hasRemaining() && channel.read(buffer) > 0) {
                // 读满尾部
            }
            buffer.flip();
            String text = StandardCharsets.UTF_8.decode(buffer).toString();
            for (String line : text.split("\r?\n")) {
                if (!line.isEmpty()) {
                    lines.add(line);
                }
            }
        }

        if (start > 0 && !lines.isEmpty()) {
            lines.remove(0);   // 截断处可能是半行
        }
        return lines.size() <= limit
                ? lines
                : new ArrayList<>(lines.subList(lines.size() - limit, lines.size()));
    }

    /**
     * bootEpochSec 为进程创建时刻；拿不到时传 0，此时只给相对秒数不猜墙钟。
     */
    static List<Entry> requests(Path path, long bootEpochSec, int limit) {
        List<String> lines;
        try {
            lines = tailLines(path, MAX_READ_LINES);
        } catch (IOException error) {
            return List.of();
        }

        Map<String, Mutable> tasks = new LinkedHashMap<>();
        for (String line : lines) {
            Matcher lead = LEAD.matcher(line);
            double uptimeSec = lead.find()
                    ? Integer.parseInt(lead.group(1)) * 60.0
                    + Integer.parseInt(lead.group(2))
                    + Integer.parseInt(lead.group(3)) / 1000.0
                    : -1;

            if (INIT.matcher(line).find()) {
                tasks.clear();       // 只报当前这次运行的请求
                continue;
            }

            Matcher error = ERROR.matcher(line);
            if (error.find()) {
                Mutable item = tasks.computeIfAbsent(error.group(1), key -> new Mutable());
                item.error = error.group(2).trim();
                item.finished = true;
                item.epochSec = (long) uptimeSec;
                continue;
            }

            Matcher release = RELEASE.matcher(line);
            if (release.find()) {
                Mutable item = tasks.computeIfAbsent(release.group(1), key -> new Mutable());
                item.truncated = !"0".equals(release.group(3));
                item.finished = true;
                item.epochSec = (long) uptimeSec;
                continue;
            }

            // prompt/eval/total 三类行的捕获组是"毫秒/token/速度"，task id 要单独取，
            // 否则同一个请求的两行会被记成两个条目
            Matcher idMatcher = TASK_ID.matcher(line);
            String taskId = idMatcher.find() ? idMatcher.group(1) : null;
            if (taskId == null) {
                continue;
            }

            Matcher prompt = PROMPT.matcher(line);
            if (prompt.find()) {
                Mutable item = task(tasks, taskId, uptimeSec);
                item.promptTokens = Long.parseLong(prompt.group(2));
                item.promptTps = Double.parseDouble(prompt.group(3));
                item.durationMs = (long) Double.parseDouble(prompt.group(1));
                continue;
            }

            Matcher eval = EVAL.matcher(line);
            if (eval.find()) {
                Mutable item = task(tasks, taskId, uptimeSec);
                item.completionTokens = Long.parseLong(eval.group(2));
                item.decodeTps = Double.parseDouble(eval.group(3));
                item.finished = true;
                continue;
            }

            Matcher total = TOTAL.matcher(line);
            if (total.find()) {
                Mutable item = task(tasks, taskId, uptimeSec);
                item.durationMs = (long) Double.parseDouble(total.group(1));
                item.finished = true;
            }
        }

        List<Entry> out = new ArrayList<>();
        for (Map.Entry<String, Mutable> row : tasks.entrySet()) {
            Mutable item = row.getValue();
            if (item.promptTokens < 0 && item.error == null) {
                continue;
            }
            long epoch = bootEpochSec > 0 && item.epochSec >= 0
                    ? bootEpochSec + (long) item.epochSec
                    : 0;
            out.add(new Entry(
                    epoch,
                    epoch > 0
                            ? CLOCK.format(Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault()))
                            : "--:--:--",
                    item.error != null ? "error" : (item.truncated ? "cancelled" : "done"),
                    Math.max(item.promptTokens, 0),
                    Math.max(item.completionTokens, 0),
                    item.decodeTps,
                    item.promptTps,
                    Math.max(item.durationMs, 0),
                    item.error
            ));
        }

        out.sort(Comparator.comparingLong(Entry::epochSec).reversed());
        return out.size() <= limit ? out : new ArrayList<>(out.subList(0, limit));
    }

    private static Mutable task(Map<String, Mutable> tasks, String id, double uptimeSec) {
        Mutable item = tasks.computeIfAbsent(id, key -> new Mutable());
        if (item.epochSec < 0) {
            item.epochSec = (long) uptimeSec;
        }
        return item;
    }
}
