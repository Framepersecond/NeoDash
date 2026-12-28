package dash.data;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public class NotificationCenter {

    private static final String DB_KEY = "maintenance_notifications";
    private static final String DISMISSED_DB_KEY = "maintenance_notifications_dismissed";
    private static final int MAX_NOTIFICATIONS = 240;
    private static final int MAX_DISMISSED = 500;
    private static final long DEDUPE_WINDOW_MS = 15L * 60L * 1000L;
    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<List<Notification>>() {
    }.getType();
    private static final Type STRING_LIST_TYPE = new TypeToken<List<String>>() {
    }.getType();

    private final DatabaseManager databaseManager;

    public NotificationCenter(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public synchronized List<Notification> list(int limit) {
        List<Notification> notifications = readAll();
        int safeLimit = Math.max(1, limit);
        return List.copyOf(notifications.subList(0, Math.min(safeLimit, notifications.size())));
    }

    public synchronized List<Notification> listForServers(Set<Long> serverIds, int limit) {
        if (serverIds == null || serverIds.isEmpty()) {
            return List.of();
        }
        List<Notification> filtered = new ArrayList<>();
        for (Notification notification : readAll()) {
            if (notification.serverId() <= 0 || serverIds.contains(notification.serverId())) {
                filtered.add(notification);
            }
            if (filtered.size() >= Math.max(1, limit)) {
                break;
            }
        }
        return List.copyOf(filtered);
    }

    public synchronized int unreadCountForServers(Set<Long> serverIds) {
        if (serverIds == null || serverIds.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (Notification notification : readAll()) {
            if (!notification.read()
                    && (notification.serverId() <= 0 || serverIds.contains(notification.serverId()))) {
                count++;
            }
        }
        return count;
    }

    public synchronized Notification add(long serverId,
            String serverName,
            String severity,
            String title,
            String details,
            String source) {
        return addWithResult(serverId, serverName, severity, title, details, source).notification();
    }

    public synchronized AddResult addWithResult(long serverId,
            String serverName,
            String severity,
            String title,
            String details,
            String source) {
        List<Notification> notifications = readAll();
        long now = System.currentTimeMillis();
        String normalizedSource = normalize(source);
        String normalizedTitle = normalize(title);
        String signature = signature(serverId, normalizedSource, normalizedTitle, details);
        if (readDismissed().contains(signature)) {
            return new AddResult(new Notification(
                    "",
                    now,
                    serverId,
                    serverName == null ? "" : serverName,
                    normalizeSeverity(severity),
                    title == null ? "Alert" : title,
                    details == null ? "" : details,
                    source == null ? "" : source,
                    true), false);
        }
        for (Notification notification : notifications) {
            boolean sameSource = normalize(notification.source()).equals(normalizedSource);
            boolean sameTitle = normalize(notification.title()).equals(normalizedTitle);
            boolean sameDetails = normalize(notification.details()).equals(normalize(details));
            boolean fresh = now - notification.timestamp() <= DEDUPE_WINDOW_MS;
            if (notification.serverId() == serverId
                    && sameSource
                    && sameTitle
                    && (fresh || sameDetails)) {
                return new AddResult(notification, false);
            }
        }

        Notification notification = new Notification(
                UUID.randomUUID().toString(),
                now,
                serverId,
                serverName == null ? "" : serverName,
                normalizeSeverity(severity),
                title == null ? "Alert" : title,
                details == null ? "" : details,
                source == null ? "" : source,
                false);
        notifications.add(0, notification);
        trim(notifications);
        writeAll(notifications);
        return new AddResult(notification, true);
    }

    public synchronized void markRead(String id) {
        markRead(id, null);
    }

    /** Only notifications of a visible server (or global ones) can be touched; null means no restriction. */
    public synchronized void markRead(String id, Set<Long> visibleServerIds) {
        String target = normalize(id);
        if (target.isBlank()) {
            return;
        }
        List<Notification> updated = new ArrayList<>();
        boolean changed = false;
        Set<String> dismissed = readDismissed();
        for (Notification notification : readAll()) {
            if (normalize(notification.id()).equals(target) && visibleTo(notification, visibleServerIds)) {
                updated.add(notification.withRead(true));
                dismissed.add(signature(notification));
                changed = true;
            } else {
                updated.add(notification);
            }
        }
        if (changed) {
            writeAll(updated);
            writeDismissed(dismissed);
        }
    }

    public synchronized void dismiss(String id) {
        dismiss(id, null);
    }

    public synchronized void dismiss(String id, Set<Long> visibleServerIds) {
        String target = normalize(id);
        if (target.isBlank()) {
            return;
        }
        List<Notification> kept = new ArrayList<>();
        boolean changed = false;
        Set<String> dismissed = readDismissed();
        for (Notification notification : readAll()) {
            if (normalize(notification.id()).equals(target) && visibleTo(notification, visibleServerIds)) {
                dismissed.add(signature(notification));
                changed = true;
            } else {
                kept.add(notification);
            }
        }
        if (changed) {
            writeAll(kept);
            writeDismissed(dismissed);
        }
    }

    private static boolean visibleTo(Notification notification, Set<Long> visibleServerIds) {
        return visibleServerIds == null || notification.serverId() <= 0
                || visibleServerIds.contains(notification.serverId());
    }

    public synchronized void markAllReadForServers(Set<Long> serverIds) {
        if (serverIds == null || serverIds.isEmpty()) {
            return;
        }
        List<Notification> updated = new ArrayList<>();
        boolean changed = false;
        Set<String> dismissed = readDismissed();
        for (Notification notification : readAll()) {
            if (!notification.read()
                    && (notification.serverId() <= 0 || serverIds.contains(notification.serverId()))) {
                updated.add(notification.withRead(true));
                dismissed.add(signature(notification));
                changed = true;
            } else {
                updated.add(notification);
            }
        }
        if (changed) {
            writeAll(updated);
            writeDismissed(dismissed);
        }
    }

    public synchronized void clearReadForServers(Set<Long> serverIds) {
        if (serverIds == null || serverIds.isEmpty()) {
            return;
        }
        List<Notification> kept = new ArrayList<>();
        Set<String> dismissed = readDismissed();
        for (Notification notification : readAll()) {
            if (notification.read()
                    && (notification.serverId() <= 0 || serverIds.contains(notification.serverId()))) {
                dismissed.add(signature(notification));
                continue;
            }
            kept.add(notification);
        }
        writeAll(kept);
        writeDismissed(dismissed);
    }

    private List<Notification> readAll() {
        if (databaseManager == null) {
            return new ArrayList<>();
        }
        String json = databaseManager.getGlobalSetting(DB_KEY, "[]");
        try {
            List<Notification> parsed = GSON.fromJson(json, LIST_TYPE);
            if (parsed == null) {
                return new ArrayList<>();
            }
            return new ArrayList<>(parsed);
        } catch (Exception ignored) {
            return new ArrayList<>();
        }
    }

    private void writeAll(List<Notification> notifications) {
        if (databaseManager == null) {
            return;
        }
        List<Notification> safe = new ArrayList<>(notifications == null ? List.of() : notifications);
        trim(safe);
        databaseManager.setGlobalSetting(DB_KEY, GSON.toJson(safe));
    }

    private Set<String> readDismissed() {
        if (databaseManager == null) {
            return new HashSet<>();
        }
        try {
            List<String> parsed = GSON.fromJson(databaseManager.getGlobalSetting(DISMISSED_DB_KEY, "[]"), STRING_LIST_TYPE);
            return new HashSet<>(parsed == null ? List.of() : parsed);
        } catch (Exception ignored) {
            return new HashSet<>();
        }
    }

    private void writeDismissed(Set<String> dismissed) {
        if (databaseManager == null) {
            return;
        }
        List<String> values = new ArrayList<>(dismissed == null ? Set.of() : dismissed);
        values.removeIf(value -> value == null || value.isBlank());
        values.sort(String::compareTo);
        while (values.size() > MAX_DISMISSED) {
            values.remove(0);
        }
        databaseManager.setGlobalSetting(DISMISSED_DB_KEY, GSON.toJson(values));
    }

    private void trim(List<Notification> notifications) {
        Set<String> seenIds = new HashSet<>();
        notifications.removeIf(notification -> notification == null || !seenIds.add(notification.id()));
        while (notifications.size() > MAX_NOTIFICATIONS) {
            notifications.remove(notifications.size() - 1);
        }
    }

    private String normalizeSeverity(String severity) {
        String value = normalize(severity).toLowerCase(Locale.ROOT);
        return switch (value) {
            case "critical", "danger", "error" -> "danger";
            case "warning", "warn" -> "warn";
            case "success", "ok" -> "success";
            default -> "info";
        };
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private String signature(Notification notification) {
        return notification == null
                ? ""
                : signature(notification.serverId(), notification.source(), notification.title(), notification.details());
    }

    private String signature(long serverId, String source, String title, String details) {
        return serverId + "|"
                + normalize(source).toLowerCase(Locale.ROOT) + "|"
                + normalize(title).toLowerCase(Locale.ROOT) + "|"
                + normalize(details).toLowerCase(Locale.ROOT);
    }

    public record Notification(
            String id,
            long timestamp,
            long serverId,
            String serverName,
            String severity,
            String title,
            String details,
            String source,
            boolean read) {

        public Notification withRead(boolean nextRead) {
            return new Notification(id, timestamp, serverId, serverName, severity, title, details, source, nextRead);
        }
    }

    public record AddResult(Notification notification, boolean created) {
    }
}
