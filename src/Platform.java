import java.util.Locale;

final class Platform {
    static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private Platform() {
    }
}
