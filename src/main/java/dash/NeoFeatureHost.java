package dash;

import dash.data.DatabaseManager;
import dash.feature.FeatureHost;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * NeoDash implementation of {@link FeatureHost}: module settings live in the {@code global_settings} table of the
 * NeoDash database (key = the module's config key), audit goes through {@link WebActionLogger}, staff notices through
 * the Discord webhooks. NeoDash is a fleet daemon without a game thread, so "server thread" work runs on a shared timer.
 */
public final class NeoFeatureHost implements FeatureHost {
    private static final Pattern MODULE_ID = Pattern.compile("[a-z][a-z0-9-]{1,31}");
    /** The panel user the current request thread acts for (set by the web server when it resolves the session). */
    private static final ThreadLocal<String> ACTOR = new ThreadLocal<>();

    private final Logger logger;
    private final Path dataDir;
    private final Path serverRoot;
    private final DatabaseManager database;
    private final BiPredicate<String, String> permissions;
    private final Predicate<String> mainAdmins;
    private final Predicate<String> existingUsers;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "NeoDash-Feature-Timer");
        thread.setDaemon(true);
        return thread;
    });

    public NeoFeatureHost(Logger logger, Path dataDir, Path serverRoot, DatabaseManager database,
            BiPredicate<String, String> permissions, Predicate<String> mainAdmins, Predicate<String> existingUsers) {
        this.logger = logger;
        this.dataDir = dataDir;
        this.serverRoot = serverRoot;
        this.database = database;
        this.permissions = permissions;
        this.mainAdmins = mainAdmins;
        this.existingUsers = existingUsers;
    }

    /** Stops the shared timer thread (web server stop). */
    public void close() {
        timer.shutdownNow();
    }

    /** The panel user of the current request thread (empty when none). */
    public static String actor() {
        String actor = ACTOR.get();
        return actor == null ? "" : actor;
    }

    public static void setActor(String user) {
        if (user == null || user.isBlank()) {
            ACTOR.remove();
        } else {
            ACTOR.set(user);
        }
    }

    // ------------------------------------------------------------------ configuration

    @Override
    public String configString(String key, String fallback) {
        try {
            String value = database.getGlobalSetting(key, fallback);
            return value == null ? fallback : value;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    @Override
    public boolean configBoolean(String key, boolean fallback) {
        String value = configString(key, null);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        return v.equals("true") || v.equals("1") || v.equals("yes") || v.equals("on");
    }

    @Override
    public long configLong(String key, long fallback) {
        String value = configString(key, null);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    @Override
    public void configSet(String key, Object value) {
        database.setGlobalSetting(key, value == null ? "" : String.valueOf(value));
    }

    // ------------------------------------------------------------------ folders

    @Override
    public Path dataDir() {
        return dataDir;
    }

    @Override
    public Path moduleDataDir(String moduleId) {
        if (moduleId == null || !MODULE_ID.matcher(moduleId).matches()) {
            throw new IllegalArgumentException("invalid module id");
        }
        Path dir = dataDir.resolve("features").resolve(moduleId);
        try {
            Files.createDirectories(dir);
        } catch (IOException ex) {
            warn("Could not create the data folder of feature module " + moduleId, ex);
        }
        return dir;
    }

    @Override
    public Path serverRoot() {
        return serverRoot;
    }

    // ------------------------------------------------------------------ audit and notifications

    @Override
    public void audit(String action, String detail, String actor) {
        audit(action, detail, actor, null);
    }

    @Override
    public void audit(String action, String detail, String actor, String clientIp) {
        WebActionLogger.log(action == null ? "FEATURE" : action.toUpperCase(Locale.ROOT), detail == null ? "" : detail,
                actor == null || actor.isBlank() ? null : actor, clientIp == null || clientIp.isBlank() ? null : clientIp);
    }

    @Override
    public void notifyStaff(String title, String message, Severity severity) {
        Severity level = severity == null ? Severity.INFO : severity;
        try {
            DiscordWebhookManager hooks = NeoDash.getDiscordWebhookManager();
            if (hooks != null) {
                int color = switch (level) {
                    case CRITICAL -> 0xF43F5E;
                    case WARNING -> 0xF59E0B;
                    default -> 0x3B82F6;
                };
                hooks.dispatchEmbed(DiscordWebhookManager.EVENT_AUDIT, clean(title, 240), clean(message, 1_800), color);
            }
        } catch (RuntimeException ex) {
            warn("Feature notification could not be sent to Discord", ex);
        }
        logger.info("[Security] " + clean(title, 120) + (message == null || message.isBlank() ? "" : ": " + clean(message, 200)));
    }

    private static String clean(String value, int max) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(value.length(), max));
        for (int i = 0; i < value.length() && out.length() < max; i++) {
            char c = value.charAt(i);
            out.append(Character.isISOControl(c) ? ' ' : c);
        }
        return out.toString().trim();
    }

    // ------------------------------------------------------------------ scheduling

    @Override
    public void runOnServerThread(Runnable task) {
        runLater(task, 0L);
    }

    @Override
    public void runLater(Runnable task, long delayMillis) {
        try {
            timer.schedule(() -> {
                try {
                    task.run();
                } catch (RuntimeException ex) {
                    warn("A delayed feature task failed", ex);
                }
            }, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    // ------------------------------------------------------------------ people and permissions

    @Override
    public boolean isMainAdmin(String user) {
        return user != null && !user.isBlank() && mainAdmins.test(user);
    }

    @Override
    public boolean userExists(String user) {
        return user != null && !user.isBlank() && existingUsers.test(user);
    }

    @Override
    public boolean hasPermission(String user, String permission) {
        return user != null && !user.isBlank() && permission != null && !permission.isBlank()
                && permissions.test(user, permission);
    }

    @Override
    public String currentUser() {
        String actor = ACTOR.get();
        return actor == null ? "" : actor;
    }

    @Override
    public List<String> onlinePlayers() {
        return List.of();
    }

    // ------------------------------------------------------------------ guarded operations

    @Override
    public Guard checkGuardrails(String action, String user, String reason, Map<String, String> params) {
        // The security modules have no guarded actions; fleet guardrails are per server and live in the Intelligence page.
        return Guard.allow();
    }

    @Override
    public CommandResult runConsoleCommand(String command, String actor, String reason) {
        return new CommandResult(false, "NeoDash has no console of its own; use the fleet console of a server.");
    }

    // ------------------------------------------------------------------ logging

    @Override
    public void info(String message) {
        logger.info(message);
    }

    @Override
    public void warn(String message, Throwable error) {
        if (error == null) {
            logger.warning(message);
        } else {
            logger.log(Level.WARNING, message, error);
        }
    }
}
