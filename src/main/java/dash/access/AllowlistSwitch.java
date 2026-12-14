package dash.access;

import dash.NeoDash;
import dash.WebActionLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Emergency bypass of the panel IP allow-list for NeoDash (a daemon without a game console): the switch is read at start
 * ({@code NEODASH_ALLOWLIST_OFF=1} or {@code -Dneodash.allowlist.off=true}) and a marker file {@code allowlist.off} in the
 * data folder (written by {@code java -jar NeoDash.jar allowlist off}) is picked up by the running panel within seconds.
 * The list itself is kept, only switched off. The NeoDash console ({@code allowlist off}) calls {@link PanelAccess#disable()}.
 */
public final class AllowlistSwitch {
    private AllowlistSwitch() {
    }

    public static Path marker() {
        return NeoDash.getDataRoot().resolve("allowlist.off");
    }

    static boolean flagSet() {
        return truthy(System.getenv("NEODASH_ALLOWLIST_OFF")) || truthy(System.getProperty("neodash.allowlist.off"));
    }

    private static boolean truthy(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim().toLowerCase(java.util.Locale.ROOT);
        return v.equals("1") || v.equals("true") || v.equals("yes") || v.equals("on");
    }

    /** Called once at start: startup flag, then a marker left while NeoDash was not running. */
    public static void applyAtStart(PanelAccess access) {
        if (flagSet()) {
            disable(access, "startup flag");
        }
        poll(access);
    }

    /** Called every few seconds by the running panel. */
    public static void poll(PanelAccess access) {
        try {
            if (Files.exists(marker())) {
                Files.deleteIfExists(marker());
                disable(access, "marker file");
            }
        } catch (IOException ex) {
            // retry on the next poll
        }
    }

    private static void disable(PanelAccess access, String how) {
        try {
            boolean changed = access.disable();
            WebActionLogger.log("IP_ALLOWLIST_DISABLED_CONSOLE", "was_enabled=" + changed + " by=" + how, "console", null);
        } catch (Exception ex) {
            WebActionLogger.log("IP_ALLOWLIST_DISABLE_FAILED", "by=" + how + " reason=" + ex.getMessage(), "console", null);
        }
    }
}
