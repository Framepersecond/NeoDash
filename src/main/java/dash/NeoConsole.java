package dash;

import dash.access.AllowlistSwitch;
import dash.access.PanelAccess;
import dash.data.DatabaseManager;
import dash.mfa.TwoFactorPolicy;
import dash.mfa.TwoFactorService;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * The few NeoDash console commands: {@code allowlist off|status} (emergency switch, never locked out) and
 * {@code 2fa status|reset <user>|reset-all|policy off} (recovery). They run live from the daemon's stdin and offline from
 * the command line ({@code java -jar NeoDash.jar allowlist off}).
 */
public final class NeoConsole {
    private NeoConsole() {
    }

    /** Reads commands from stdin on a daemon thread (stdin may be closed or a null device: the thread just ends). */
    public static void startLive(AdminWebServer web) {
        Thread thread = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    String result = execute(line, web.panelAccess(), null, web.twoFactorService());
                    if (result != null) {
                        System.out.println(result);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // no usable console
            }
        }, "neodash-console");
        thread.setDaemon(true);
        thread.start();
    }

    /** Runs one command; {@code access} is the live panel (or null offline, then {@code database} is used). Null: not ours. */
    public static String execute(String line, PanelAccess access, DatabaseManager database, TwoFactorService twoFactor) {
        String[] args = line == null ? new String[0] : line.trim().split("\\s+");
        if (args.length == 0 || args[0].isEmpty()) {
            return null;
        }
        String root = args[0].toLowerCase(Locale.ROOT);
        String sub = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        try {
            if (root.equals("allowlist")) {
                return allowlist(sub, access, database);
            }
            if (root.equals("2fa")) {
                return twoFactor(args, sub, twoFactor);
            }
            if (root.equals("help")) {
                return "Commands: allowlist off | allowlist status | 2fa status | 2fa reset <user> | 2fa reset-all | 2fa policy off";
            }
        } catch (IOException | RuntimeException ex) {
            return "Failed: " + ex.getMessage();
        }
        return null;
    }

    private static String allowlist(String sub, PanelAccess access, DatabaseManager database) throws IOException {
        switch (sub) {
            case "status" -> {
                if (access != null) {
                    return "Panel " + access.describe() + ". The console is never affected.";
                }
                return "IP allow-list is " + ("true".equalsIgnoreCase(database.getGlobalSetting("features.ip-allowlist.enabled", "false"))
                        ? "ON" : "off") + " (NeoDash is not running here).";
            }
            case "off" -> {
                if (access != null) {
                    boolean changed;
                    try {
                        changed = access.disable();
                    } catch (Exception ex) {
                        return "Failed: " + ex.getMessage();
                    }
                    WebActionLogger.log("IP_ALLOWLIST_DISABLED_CONSOLE", "was_enabled=" + changed + " by=console", "console", null);
                    return changed ? "The panel IP allow-list is now OFF (the list is kept). Everybody can reach the login page again."
                            : "The panel IP allow-list was already off.";
                }
                boolean was = "true".equalsIgnoreCase(database.getGlobalSetting("features.ip-allowlist.enabled", "false"));
                database.setGlobalSetting("features.ip-allowlist.enabled", "false");
                // A NeoDash that is running right now picks the marker up within seconds and applies the same switch.
                Files.createDirectories(AllowlistSwitch.marker().getParent());
                Files.writeString(AllowlistSwitch.marker(), "off\n", StandardCharsets.UTF_8);
                return was ? "The IP allow-list is switched OFF in the database; a running NeoDash applies it within a few seconds."
                        : "The IP allow-list was already off.";
            }
            default -> {
                return "Usage: allowlist off | status";
            }
        }
    }

    private static String twoFactor(String[] args, String sub, TwoFactorService service) throws IOException {
        switch (sub) {
            case "status" -> {
                return "2FA store " + (service.usable() ? "ok" : "UNREADABLE (" + service.loadProblem() + ")")
                        + ", policy " + service.policy().mode() + ", " + service.usersWithMethod().size()
                        + " account(s) with a second factor.";
            }
            case "reset" -> {
                if (args.length < 3) {
                    return "Usage: 2fa reset <user>";
                }
                return service.adminReset(args[2], "console", null)
                        ? "Removed the second factors of " + args[2] + "." : "That user has no second factor.";
            }
            case "reset-all" -> {
                String moved = service.resetAll("console");
                return "The 2FA store was reset" + (moved == null ? "." : " (old file kept as " + moved + ").");
            }
            case "policy" -> {
                if (args.length > 2 && args[2].equalsIgnoreCase("off")) {
                    service.setPolicy(TwoFactorPolicy.OFF, "console", null);
                    return "The two-step verification requirement is switched off.";
                }
                return "Usage: 2fa policy off";
            }
            default -> {
                return "Usage: 2fa status | reset <user> | reset-all | policy off";
            }
        }
    }
}
