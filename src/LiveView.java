import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 唯一的采集循环。
 *
 * 以前 /api/status 和 HistoryStore 的采样线程各自完整采集一遍，每轮包含
 * 5 个 HTTP、一次 nvidia-smi（实测 95ms）、一次可能 843ms 的 PowerShell 全表扫描，
 * 外加每次请求起一个 tailscale.exe。手机 2 秒轮询时就是双倍劳动。
 * 现在只有一条采样线，所有只读接口读它发布的快照。
 */
final class LiveView {
    static final int INTERVAL_SECONDS = 2;

    private static volatile Snapshot latest = new Snapshot();
    private static volatile String sampledBase = "";
    private static ScheduledExecutorService sampler;

    private LiveView() {
    }

    /** 读最新快照；从未采样过时就地补一次，避免刚启动的几秒整页空值。 */
    static Snapshot current() {
        Snapshot data = latest;
        if (data.sampledAt == 0) {
            sample();
            data = latest;
        }
        return data;
    }

    static void start() {
        if (sampler != null) {
            return;
        }
        sampler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "live-sampler");
            thread.setDaemon(true);
            return thread;
        });
        sampler.scheduleAtFixedRate(() -> {
            try {
                sample();
            } catch (Exception ignored) {
                // 单轮失败保留上一轮快照，下一轮再试
            }
        }, 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private static synchronized void sample() {
        String base = Profiles.currentBase();
        if (!base.equals(sampledBase)) {
            // 换档位 = 换监控对象，两条端点的曲线混在一张图里是同一条线画两个真相
            sampledBase = base;
            HistoryStore.reset();
        }

        Snapshot data = Demo.ENABLED ? Demo.collect(base) : Collector.collect(base);
        data.sampledAt = System.currentTimeMillis() / 1000;
        data.proxyEnabled = !Demo.ENABLED && Tailscale.serveEnabled();

        if (data.online) {
            Profiles.alignTo(data.model);
        }
        latest = data;
        HistoryStore.add(data, data.sampledAt);
    }
}
