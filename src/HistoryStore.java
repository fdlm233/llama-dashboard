import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;

/**
 * 内存环形缓冲：capacity × interval 秒，进程重启即清空。
 * 采样由 LiveView 统一负责，这里只管写入和出图数据。
 */
final class HistoryStore {
    static final int CAPACITY = 150;
    static final int INTERVAL_SECONDS = LiveView.INTERVAL_SECONDS;
    static final int WINDOW_SECONDS = CAPACITY * INTERVAL_SECONDS;

    private record Point(long t, double tps, double promptTps, int ctxUsed, int ctxWindow,
                         int vramUsed, int vramTotal, int gpuUtil, double gpuTempC,
                         double gpuPowerW, double cpuPercent, int ramUsedMb) {
    }

    private static final Deque<Point> POINTS = new ArrayDeque<>();

    static synchronized void add(Snapshot data, long epochSec) {
        Point last = POINTS.peekLast();
        if (last != null && epochSec <= last.t()) {
            return;      // 同一秒内不重复入点，保证时间严格递增
        }
        POINTS.addLast(new Point(
                epochSec,
                round(data.tokensPerSecond),
                round(data.promptTokensPerSecond),
                data.contextUsedTokens,
                data.contextWindow,
                data.gpuMemoryUsedMiB,
                data.gpuMemoryTotalMiB,
                data.gpuUtilization,
                round(data.gpuTemperatureC),
                round(data.gpuPowerW),
                round(data.cpuPercent),
                data.ramUsedMb
        ));
        while (POINTS.size() > CAPACITY) {
            POINTS.pollFirst();
        }
    }

    static synchronized String json() {
        StringBuilder out = new StringBuilder(String.format(
                Locale.ROOT,
                "{\"windowSeconds\":%d,\"intervalSeconds\":%d,\"capacity\":%d,\"points\":[",
                WINDOW_SECONDS, INTERVAL_SECONDS, CAPACITY));

        boolean first = true;
        for (Point p : POINTS) {
            if (!first) {
                out.append(',');
            }
            first = false;
            out.append(String.format(
                    Locale.ROOT,
                    "{\"t\":%d,\"tps\":%.1f,\"promptTps\":%.1f,\"ctxUsed\":%d,\"ctxWindow\":%d,"
                            + "\"vramUsed\":%d,\"vramTotal\":%d,\"gpuUtil\":%d,\"gpuTempC\":%.1f,"
                            + "\"gpuPowerW\":%.1f,\"cpuPercent\":%.1f,\"ramUsedMb\":%d}",
                    p.t(), p.tps(), p.promptTps(), p.ctxUsed(), p.ctxWindow(),
                    p.vramUsed(), p.vramTotal(), p.gpuUtil(), p.gpuTempC(),
                    p.gpuPowerW(), p.cpuPercent(), p.ramUsedMb()));
        }
        return out.append("]}").toString();
    }

    static synchronized int size() {
        return POINTS.size();
    }

    /** 档位端点变化时丢弃旧曲线，由 LiveView 调用。 */
    static synchronized void reset() {
        POINTS.clear();
    }

    private static double round(double value) {
        return value < 0 ? 0 : Math.round(value * 10) / 10.0;
    }
}
