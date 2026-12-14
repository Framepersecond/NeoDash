package dash.security;

import dash.FeatureFlags;

import java.nio.file.Files;
import java.nio.file.Path;

/** Beta gating is gone: every feature is stable and on by default, and the settings and setup pages no longer offer an opt-in. */
final class BetaRemovalTest {
    private BetaRemovalTest() {
    }

    static void run() throws Exception {
        for (String id : FeatureFlags.IDS) {
            check(FeatureFlags.defaultEnabled(id), "feature " + id + " is on by default");
        }
        String flags = read("src/main/java/dash/FeatureFlags.java");
        check(!flags.contains("BETA_IDS") && !flags.contains("betaEnabled"), "FeatureFlags has no beta gate");
        check(flags.contains("migrateBeta"), "old installs are migrated once");
        String settings = read("src/main/java/dash/web/SettingsPage.java");
        check(!settings.contains("Beta features") && !settings.contains("\"beta\"") && !settings.contains("beta_features_enabled"), "settings page offers no beta opt-in");
        String setup = read("src/main/java/dash/web/SetupPage.java");
        check(!setup.contains("beta_opt_in") && !setup.contains("Opt in to beta"), "setup page offers no beta opt-in");
        String web = read("src/main/java/dash/AdminWebServer.java");
        check(!web.contains("BETA_FEATURES_SETTING_KEY") && !web.contains("beta_settings") && !web.contains("beta_opt_in"), "web server has no beta switch");
        System.out.println("BetaRemovalTest: all checks passed");
    }

    private static String read(String relative) throws Exception {
        Path root = Path.of(System.getProperty("user.dir", "."));
        return Files.readString(root.resolve(relative));
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("BetaRemovalTest: " + message);
        }
    }
}
