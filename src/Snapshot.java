/** 一次完整采样。状态接口和历史缓冲共用，避免两套采集逻辑漂移。 */
final class Snapshot {
    boolean online;
    boolean visionLoaded;
    String health = "offline";
    String model = "";
    String endpoint = "";
    int contextWindow;
    int contextUsedTokens;
    double tokensPerSecond;
    double promptTokensPerSecond;
    String gpuName = "";
    int gpuMemoryTotalMiB;
    int gpuMemoryUsedMiB;
    int gpuUtilization;
    double gpuTemperatureC = -1;
    double gpuPowerW = -1;
    double cpuPercent;
    int ramUsedMb;
    int ramTotalMb;
    long uptimeSeconds;
    long bootEpochSec;
    long sampledAt;
    boolean proxyEnabled;

    int contextUsagePercent() {
        if (contextWindow <= 0) {
            return 0;
        }
        return (int) Math.round(Math.min(100, contextUsedTokens * 100.0 / contextWindow));
    }
}
