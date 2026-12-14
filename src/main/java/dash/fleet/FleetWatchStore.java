package dash.fleet;

import dash.fleet.FleetWatchModels.Entry;
import dash.fleet.FleetWatchModels.HistoryEvent;
import dash.fleet.FleetWatchModels.Rating;
import dash.fleet.FleetWatchModels.Warning;
import dash.mcp.McpJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.function.LongSupplier;

/**
 * Memory of the fleet cross-check: which warnings are open (and when they were last recorded), snoozes per problem
 * fingerprint, the history list and which problem ids each server had as its headline. Persisted as one small JSON
 * file; a missing or damaged file starts empty. Platform free.
 */
public final class FleetWatchStore {

    public static final int MAX_HISTORY = 200;
    public static final long MIN_SNOOZE_MILLIS = 60_000L;
    public static final long MAX_SNOOZE_MILLIS = 30L * 86_400_000L;

    private static final class Active {
        long firstSeen;
        long lastSeen;
        long lastRecorded;
        Rating level = Rating.UNKNOWN;
        boolean notified;
        String artifact = "";
        String title = "";
        long source;
        String sourceName = "";
    }

    private static final class Snooze {
        long until;
        String by = "";
        long at;
    }

    private final Path file;
    private final LongSupplier clock;
    private final Map<String, Active> active = new LinkedHashMap<>();
    private final Map<String, Snooze> snoozes = new LinkedHashMap<>();
    private final List<HistoryEvent> history = new ArrayList<>();
    /** server id -> problem id -> last seen millis */
    private final Map<Long, Map<String, Long>> seen = new HashMap<>();

    public FleetWatchStore(Path file, LongSupplier clock) {
        this.file = file;
        this.clock = clock;
        load();
    }

    /** What {@link #reconcile} decided: the entries to show and the warnings that should be announced now. */
    public record Result(List<Entry> entries, List<Warning> announce) {
    }

    // ------------------------------------------------------------------ reconcile

    public synchronized Result reconcile(List<Warning> current, long dedupeMillis) {
        long now = clock.getAsLong();
        List<Warning> announce = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (Warning w : current) {
            keys.add(w.key());
            Active a = active.get(w.key());
            Snooze sn = snoozes.get(w.key());
            boolean snoozed = sn != null && sn.until > now;
            String kind = null;
            if (a == null) {
                a = new Active();
                a.firstSeen = now;
                active.put(w.key(), a);
                kind = "RAISED";
            } else if (w.level().ordinal() > a.level.ordinal()) {
                kind = "ESCALATED";
            } else if (!snoozed && (now - a.lastRecorded >= dedupeMillis
                    || sn != null && sn.until <= now && sn.until > a.lastRecorded)) {
                kind = "RE_RAISED";
            }
            a.lastSeen = now;
            a.artifact = w.artifact();
            a.title = w.title();
            a.source = w.sourceServerId();
            a.sourceName = w.sourceServerName();
            if (kind != null) {
                a.lastRecorded = now;
                a.level = w.level();
                a.notified = !snoozed;
                addHistory(new HistoryEvent(now, kind, w.key(), w.artifact(), w.title(), w.sourceServerId(), w.sourceServerName(),
                        w.level().name(), w.exposures().size(), snoozed ? "snoozed, not announced" : ""));
                if (!snoozed) {
                    announce.add(w);
                }
            } else if (w.level().ordinal() < a.level.ordinal()) {
                a.level = w.level();
            }
            if (sn != null && sn.until <= now) {
                snoozes.remove(w.key());
            }
        }
        List<String> gone = new ArrayList<>();
        for (Map.Entry<String, Active> e : active.entrySet()) {
            if (!keys.contains(e.getKey())) {
                gone.add(e.getKey());
            }
        }
        for (String key : gone) {
            Active a = active.remove(key);
            addHistory(new HistoryEvent(now, "CLEARED", key, a.artifact, a.title, a.source, a.sourceName, a.level.name(), 0, "no longer detected"));
        }
        snoozes.values().removeIf(s -> s.until <= now - 7L * 86_400_000L);
        List<Entry> entries = new ArrayList<>();
        for (Warning w : current) {
            Active a = active.get(w.key());
            Snooze sn = snoozes.get(w.key());
            entries.add(new Entry(w, a == null ? now : a.firstSeen, a == null ? now : a.lastSeen,
                    sn != null && sn.until > now ? sn.until : 0L, sn == null ? "" : sn.by, a != null && a.notified));
        }
        save();
        return new Result(entries, announce);
    }

    // ------------------------------------------------------------------ snooze

    /** Snoozes a warning key; the duration is clamped to 1 minute .. 30 days. Returns the end time. */
    public synchronized long snooze(String key, long durationMillis, String by) {
        long now = clock.getAsLong();
        Snooze s = new Snooze();
        s.until = now + Math.max(MIN_SNOOZE_MILLIS, Math.min(MAX_SNOOZE_MILLIS, durationMillis));
        s.by = by == null ? "" : by;
        s.at = now;
        snoozes.put(key, s);
        Active a = active.get(key);
        addHistory(new HistoryEvent(now, "SNOOZED", key, a == null ? "" : a.artifact, a == null ? "" : a.title, a == null ? 0 : a.source,
                a == null ? "" : a.sourceName, a == null ? "" : a.level.name(), 0,
                "until " + java.time.Instant.ofEpochMilli(s.until) + (s.by.isEmpty() ? "" : " by " + s.by)));
        save();
        return s.until;
    }

    public synchronized boolean unsnooze(String key) {
        boolean had = snoozes.remove(key) != null;
        if (had) {
            Active a = active.get(key);
            if (a != null) {
                a.lastRecorded = 0L; // the next evaluation announces it again
            }
            addHistory(new HistoryEvent(clock.getAsLong(), "UNSNOOZED", key, a == null ? "" : a.artifact, a == null ? "" : a.title,
                    a == null ? 0 : a.source, a == null ? "" : a.sourceName, a == null ? "" : a.level.name(), 0, ""));
            save();
        }
        return had;
    }

    public synchronized boolean isActive(String key) {
        return active.containsKey(key);
    }

    // ------------------------------------------------------------------ seen problems

    public synchronized void recordSeen(long serverId, String problemId) {
        if (problemId == null || problemId.isBlank()) {
            return;
        }
        seen.computeIfAbsent(serverId, k -> new HashMap<>()).put(problemId, clock.getAsLong());
    }

    /** Problem ids per server seen within the history window. */
    public synchronized Map<Long, Set<String>> seenIds() {
        long limit = clock.getAsLong() - FleetCheck.HISTORY_WINDOW_MILLIS;
        Map<Long, Set<String>> out = new HashMap<>();
        for (Map.Entry<Long, Map<String, Long>> e : seen.entrySet()) {
            Set<String> ids = new HashSet<>();
            e.getValue().entrySet().removeIf(x -> x.getValue() < limit);
            ids.addAll(e.getValue().keySet());
            out.put(e.getKey(), ids);
        }
        return out;
    }

    public synchronized void forgetServer(long serverId) {
        seen.remove(serverId);
    }

    // ------------------------------------------------------------------ history

    private void addHistory(HistoryEvent e) {
        history.add(e);
        while (history.size() > MAX_HISTORY) {
            history.remove(0);
        }
    }

    /** Newest first. */
    public synchronized List<HistoryEvent> history(int limit) {
        List<HistoryEvent> out = new ArrayList<>(history);
        java.util.Collections.reverse(out);
        return out.size() > limit ? new ArrayList<>(out.subList(0, Math.max(0, limit))) : out;
    }

    // ------------------------------------------------------------------ persistence

    public synchronized void save() {
        if (file == null) {
            return;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        List<Object> act = new ArrayList<>();
        for (Map.Entry<String, Active> e : active.entrySet()) {
            act.add(McpJson.obj("key", e.getKey(), "firstSeen", e.getValue().firstSeen, "lastSeen", e.getValue().lastSeen,
                    "lastRecorded", e.getValue().lastRecorded, "level", e.getValue().level.name(), "notified", e.getValue().notified,
                    "artifact", e.getValue().artifact, "title", e.getValue().title, "source", e.getValue().source, "sourceName", e.getValue().sourceName));
        }
        List<Object> sn = new ArrayList<>();
        for (Map.Entry<String, Snooze> e : snoozes.entrySet()) {
            sn.add(McpJson.obj("key", e.getKey(), "until", e.getValue().until, "by", e.getValue().by, "at", e.getValue().at));
        }
        List<Object> hist = new ArrayList<>();
        for (HistoryEvent h : history) {
            hist.add(McpJson.obj("at", h.at(), "kind", h.kind(), "key", h.key(), "artifact", h.artifact(), "title", h.title(),
                    "server", h.sourceServerId(), "serverName", h.sourceServerName(), "level", h.level(), "exposed", (long) h.exposed(),
                    "note", h.note()));
        }
        List<Object> seenList = new ArrayList<>();
        for (Map.Entry<Long, Map<String, Long>> e : seen.entrySet()) {
            for (Map.Entry<String, Long> p : e.getValue().entrySet()) {
                seenList.add(McpJson.obj("server", e.getKey(), "problem", p.getKey(), "at", p.getValue()));
            }
        }
        root.put("active", act);
        root.put("snoozes", sn);
        root.put("history", hist);
        root.put("seen", seenList);
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, McpJson.write(root), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException ex) {
            // memory stays correct; the next save retries
        }
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            Map<String, Object> root = McpJson.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            for (Object o : arr(root.get("active"))) {
                Map<String, Object> m = McpJson.asObject(o);
                if (m == null) {
                    continue;
                }
                Active a = new Active();
                a.firstSeen = num(m.get("firstSeen"));
                a.lastSeen = num(m.get("lastSeen"));
                a.lastRecorded = num(m.get("lastRecorded"));
                a.level = level(String.valueOf(m.get("level")));
                a.notified = Boolean.TRUE.equals(m.get("notified"));
                a.artifact = String.valueOf(m.getOrDefault("artifact", ""));
                a.title = String.valueOf(m.getOrDefault("title", ""));
                a.source = num(m.get("source"));
                a.sourceName = String.valueOf(m.getOrDefault("sourceName", ""));
                active.put(String.valueOf(m.get("key")), a);
            }
            for (Object o : arr(root.get("snoozes"))) {
                Map<String, Object> m = McpJson.asObject(o);
                if (m == null) {
                    continue;
                }
                Snooze s = new Snooze();
                s.until = num(m.get("until"));
                s.by = String.valueOf(m.getOrDefault("by", ""));
                s.at = num(m.get("at"));
                snoozes.put(String.valueOf(m.get("key")), s);
            }
            for (Object o : arr(root.get("history"))) {
                Map<String, Object> m = McpJson.asObject(o);
                if (m == null) {
                    continue;
                }
                history.add(new HistoryEvent(num(m.get("at")), String.valueOf(m.get("kind")), String.valueOf(m.get("key")),
                        String.valueOf(m.getOrDefault("artifact", "")), String.valueOf(m.getOrDefault("title", "")), num(m.get("server")),
                        String.valueOf(m.getOrDefault("serverName", "")), String.valueOf(m.getOrDefault("level", "")),
                        (int) num(m.get("exposed")), String.valueOf(m.getOrDefault("note", ""))));
            }
            for (Object o : arr(root.get("seen"))) {
                Map<String, Object> m = McpJson.asObject(o);
                if (m == null) {
                    continue;
                }
                seen.computeIfAbsent(num(m.get("server")), k -> new HashMap<>()).put(String.valueOf(m.get("problem")), num(m.get("at")));
            }
        } catch (IOException | RuntimeException ex) {
            active.clear();
            snoozes.clear();
            history.clear();
            seen.clear();
        }
    }

    private static List<Object> arr(Object o) {
        List<Object> a = McpJson.asArray(o);
        return a == null ? List.of() : a;
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static Rating level(String name) {
        try {
            return Rating.valueOf(name);
        } catch (IllegalArgumentException ex) {
            return Rating.UNKNOWN;
        }
    }
}
