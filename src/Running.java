/** 最近一次探测到的运行状态，供档位对齐和接口展示共用。 */
final class Running {
    private static volatile String model = "";
    private static volatile boolean online;

    private Running() {
    }

    static void set(String alias, boolean alive) {
        model = alias == null ? "" : alias;
        online = alive;
    }

    static String model() {
        return model;
    }

    static boolean online() {
        return online;
    }
}
