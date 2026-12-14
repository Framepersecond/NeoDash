package dash.fleet;

import dash.fleet.FleetWatchModels.Entry;
import dash.fleet.FleetWatchModels.Exposure;
import dash.fleet.FleetWatchModels.HistoryEvent;
import dash.fleet.FleetWatchModels.Item;
import dash.fleet.FleetWatchModels.Problem;
import dash.fleet.FleetWatchModels.Rating;
import dash.fleet.FleetWatchModels.ServerPoll;
import dash.fleet.FleetWatchModels.ServerState;
import dash.fleet.FleetWatchModels.Warning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Polls every linked server (rate limited, with a per-cycle budget and exponential backoff for servers that do not
 * answer), keeps their last known state, runs the {@link FleetCheck} engine and the {@link FleetWatchStore}, and
 * announces new warnings once. Read-only towards the servers. Platform free: the servers come from a {@link Source}.
 */
public final class FleetWatchService {

    /** Where the servers and their data come from (the daemon implements it over the plugin bridge). */
    public interface Source {
        record Ref(long id, String name, String loaderHint) {
        }

        /** What one poll found. {@code reachable} is false when nothing answered at all. */
        record Fetched(boolean reachable, boolean diagnosisKnown, Problem top, boolean inventoryKnown, List<Item> inventory,
                String inventorySource, String error) {
            public static Fetched unreachable(String error) {
                return new Fetched(false, false, null, false, List.of(), "", error);
            }
        }

        List<Ref> servers();

        Fetched fetch(Ref server) throws Exception;
    }

    /** Live settings (read on every tick, so a change on the page applies at once). */
    public record Settings(boolean enabled, boolean notifications, long intervalMillis, long snoozeMillis, int maxPerCycle) {
        public static final long MIN_INTERVAL = 60_000L;
        public static final long MAX_BACKOFF = 30L * 60_000L;

        public Settings {
            intervalMillis = Math.max(MIN_INTERVAL, intervalMillis);
            snoozeMillis = Math.max(FleetWatchStore.MIN_SNOOZE_MILLIS, Math.min(FleetWatchStore.MAX_SNOOZE_MILLIS, snoozeMillis));
            maxPerCycle = Math.max(1, Math.min(200, maxPerCycle));
        }
    }

    /** What a user may see, already filtered to the servers the user can access. */
    public record View(boolean enabled, boolean notifications, List<Entry> entries, List<HistoryEvent> history, List<ServerPoll> polls,
            long lastCycleAt) {
        /** Open, not snoozed entries that involve the server (as source or as an exposed server). */
        public List<Entry> openFor(long serverId, long now) {
            List<Entry> out = new ArrayList<>();
            for (Entry e : entries) {
                if (e.snoozed(now)) {
                    continue;
                }
                boolean involved = e.warning().sourceServerId() == serverId;
                for (Exposure x : e.warning().exposures()) {
                    involved |= x.serverId() == serverId;
                }
                if (involved) {
                    out.add(e);
                }
            }
            return out;
        }

        public int open(long now) {
            int n = 0;
            for (Entry e : entries) {
                if (!e.snoozed(now)) {
                    n++;
                }
            }
            return n;
        }
    }

    public static final long ON_DEMAND_MIN_GAP = 15_000L;
    public static final long FETCH_DEADLINE_MILLIS = 60_000L;

    private static final class Track {
        long nextAt;
        int failures;
        long checkedAt;
        ServerState state;
        String lastError = "";
        Source.Ref ref;
    }

    private final Source source;
    private final FleetWatchStore store;
    private final Supplier<Settings> settings;
    private final Consumer<Warning> announcer;
    private final LongSupplier clock;
    private final Executor executor;
    private final Map<Long, Track> tracks = new LinkedHashMap<>();
    private volatile List<Entry> entries = List.of();
    private volatile long lastCycleAt;
    private volatile long lastOnDemand;

    public FleetWatchService(Source source, FleetWatchStore store, Supplier<Settings> settings, Consumer<Warning> announcer,
            LongSupplier clock, Executor executor) {
        this.source = source;
        this.store = store;
        this.settings = settings;
        this.announcer = announcer;
        this.clock = clock;
        this.executor = executor;
    }

    // ------------------------------------------------------------------ polling

    /** One scheduler step: polls the servers that are due (at most the budget) and re-evaluates. Returns how many were polled. */
    public int tick() {
        Settings s = settings.get();
        if (!s.enabled()) {
            return 0;
        }
        long now = clock.getAsLong();
        List<Source.Ref> refs;
        try {
            refs = source.servers();
        } catch (RuntimeException ex) {
            return 0;
        }
        List<Track> due = new ArrayList<>();
        synchronized (this) {
            Set<Long> present = new HashSet<>();
            for (Source.Ref ref : refs) {
                present.add(ref.id());
                Track t = tracks.computeIfAbsent(ref.id(), k -> new Track());
                t.ref = ref;
            }
            tracks.keySet().removeIf(id -> {
                if (!present.contains(id)) {
                    store.forgetServer(id);
                    return true;
                }
                return false;
            });
            for (Track t : tracks.values()) {
                if (t.nextAt <= now) {
                    due.add(t);
                }
            }
        }
        due.sort(Comparator.comparingLong((Track t) -> t.nextAt).thenComparingLong(t -> t.ref.id()));
        if (due.size() > s.maxPerCycle()) {
            due = new ArrayList<>(due.subList(0, s.maxPerCycle()));
        }
        if (due.isEmpty()) {
            return 0;
        }
        List<CompletableFuture<Source.Fetched>> futures = new ArrayList<>();
        for (Track t : due) {
            Source.Ref ref = t.ref;
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    Source.Fetched f = source.fetch(ref);
                    return f == null ? Source.Fetched.unreachable("no answer") : f;
                } catch (Exception | LinkageError ex) {
                    return Source.Fetched.unreachable(ex.getClass().getSimpleName());
                }
            }, executor));
        }
        long deadline = System.currentTimeMillis() + FETCH_DEADLINE_MILLIS;
        for (int i = 0; i < due.size(); i++) {
            Source.Fetched fetched;
            try {
                fetched = futures.get(i).get(Math.max(1L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            } catch (Exception ex) {
                futures.get(i).cancel(true);
                fetched = Source.Fetched.unreachable("timeout");
            }
            apply(due.get(i), fetched, s);
        }
        evaluate(s);
        return due.size();
    }

    private synchronized void apply(Track t, Source.Fetched f, Settings s) {
        long now = clock.getAsLong();
        t.checkedAt = now;
        Source.Ref ref = t.ref;
        ServerState previous = t.state;
        if (f.reachable()) {
            t.failures = 0;
            t.lastError = f.error();
            t.nextAt = now + s.intervalMillis();
            boolean keepOldInventory = !f.inventoryKnown() && previous != null && previous.inventoryKnown();
            t.state = new ServerState(ref.id(), ref.name(), true, f.diagnosisKnown(),
                    f.diagnosisKnown() ? f.top() : null,
                    f.inventoryKnown() || keepOldInventory, keepOldInventory ? previous.inventory() : f.inventory(),
                    keepOldInventory ? previous.inventorySource() : f.inventorySource(), now, f.error(), keepOldInventory);
        } else {
            t.failures = Math.min(t.failures + 1, 16);
            t.lastError = f.error();
            long backoff = Math.min(Settings.MAX_BACKOFF, s.intervalMillis() << Math.min(t.failures, 10));
            t.nextAt = now + backoff;
            t.state = previous == null
                    ? new ServerState(ref.id(), ref.name(), false, false, null, false, List.of(), "", now, f.error(), false)
                    : new ServerState(ref.id(), ref.name(), false, previous.diagnosisKnown(), previous.top(),
                            f.inventoryKnown() || previous.inventoryKnown(),
                            f.inventoryKnown() ? f.inventory() : previous.inventory(),
                            f.inventoryKnown() ? f.inventorySource() : previous.inventorySource(), previous.checkedAt(),
                            f.error(), true);
        }
    }

    private void evaluate(Settings s) {
        List<ServerState> states = new ArrayList<>();
        synchronized (this) {
            for (Track t : tracks.values()) {
                if (t.state != null) {
                    states.add(t.state);
                    if (t.state.top() != null && t.state.top().active() && t.state.reachable()) {
                        store.recordSeen(t.state.id(), t.state.top().id());
                    }
                }
            }
        }
        List<Warning> warnings = FleetCheck.evaluate(states, store.seenIds());
        FleetWatchStore.Result result = store.reconcile(warnings, s.snoozeMillis());
        entries = List.copyOf(result.entries());
        lastCycleAt = clock.getAsLong();
        if (s.notifications()) {
            for (Warning w : result.announce()) {
                try {
                    announcer.accept(w);
                } catch (RuntimeException ex) {
                    // a failing notification must not stop the cross-check
                }
            }
        }
    }

    /** "Check now": everything becomes due, bounded by the budget; at most once per {@link #ON_DEMAND_MIN_GAP}. */
    public boolean refreshNow() {
        long now = clock.getAsLong();
        synchronized (this) {
            if (now - lastOnDemand < ON_DEMAND_MIN_GAP) {
                return false;
            }
            lastOnDemand = now;
            for (Track t : tracks.values()) {
                t.nextAt = 0L;
                t.failures = 0;
            }
        }
        tick();
        return true;
    }

    /** Re-runs the engine on the stored state without polling (after a snooze or a settings change). */
    public void reevaluate() {
        evaluate(settings.get());
    }

    public Settings settings() {
        return settings.get();
    }

    public boolean snooze(String key, long durationMillis, String by) {
        boolean known = false;
        for (Entry e : entries) {
            known |= e.warning().key().equals(key);
        }
        if (!known) {
            return false;
        }
        store.snooze(key, durationMillis <= 0 ? settings.get().snoozeMillis() : durationMillis, by);
        reevaluate();
        return true;
    }

    public boolean unsnooze(String key) {
        boolean had = store.unsnooze(key);
        if (had) {
            reevaluate();
        }
        return had;
    }

    // ------------------------------------------------------------------ views

    /** Everything, for the owner of the whole fleet (main admin, tests). */
    public View viewAll() {
        return view(id -> true);
    }

    /**
     * What a user who can see only some servers gets: warnings that involve a visible server, exposures limited to visible
     * servers; when the source server is not visible its name and the evidence about it are replaced.
     */
    public View view(LongPredicate canView) {
        Settings s = settings.get();
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            Warning w = e.warning();
            boolean sourceVisible = canView.test(w.sourceServerId());
            List<Exposure> exposures = new ArrayList<>();
            for (Exposure x : w.exposures()) {
                if (canView.test(x.serverId())) {
                    exposures.add(x);
                }
            }
            if (!sourceVisible && exposures.isEmpty()) {
                continue;
            }
            if (sourceVisible && exposures.size() == w.exposures().size()) {
                out.add(e);
                continue;
            }
            List<String> evidence = new ArrayList<>();
            if (sourceVisible) {
                evidence.add(w.evidence().isEmpty() ? "" : w.evidence().get(0));
            } else {
                evidence.add("The same problem is open on another server of the fleet: " + w.title() + ".");
            }
            for (Exposure x : exposures) {
                evidence.add(x.serverName() + ": " + x.rating().label() + " - " + x.reason());
            }
            evidence.removeIf(String::isEmpty);
            Rating level = exposures.isEmpty() ? w.level() : exposures.get(0).rating();
            Warning redacted = new Warning(w.key(), w.problemId(), w.title(), w.artifact(), w.artifactVersion(),
                    sourceVisible ? w.sourceServerId() : 0L, sourceVisible ? w.sourceServerName() : "another server", w.severity(),
                    level, exposures, List.of(), evidence,
                    FleetCheck.recommendation(sourceVisible ? w.sourceServerName() : "another server", w.artifact(), w.title(), exposures));
            out.add(new Entry(redacted, e.firstSeen(), e.lastSeen(), e.snoozedUntil(), e.snoozedBy(), e.notified()));
        }
        List<HistoryEvent> history = new ArrayList<>();
        for (HistoryEvent h : store.history(100)) {
            if (h.sourceServerId() == 0L || canView.test(h.sourceServerId())) {
                history.add(h);
            }
        }
        List<ServerPoll> polls = new ArrayList<>();
        synchronized (this) {
            for (Track t : tracks.values()) {
                if (!canView.test(t.ref.id())) {
                    continue;
                }
                ServerState st = t.state;
                polls.add(new ServerPoll(t.ref.id(), t.ref.name(), st != null && st.reachable(), st != null && st.diagnosisKnown(),
                        st != null && st.inventoryKnown(), st == null ? 0 : st.inventory().size(),
                        st == null ? "" : st.inventorySource(), t.checkedAt, t.nextAt, t.failures, t.lastError));
            }
        }
        return new View(s.enabled(), s.notifications(), out, history, polls, lastCycleAt);
    }

    /** Servers currently tracked (tests and the status line). */
    public synchronized int trackedServers() {
        return tracks.size();
    }

    public synchronized Map<Long, Integer> failures() {
        Map<Long, Integer> out = new HashMap<>();
        tracks.forEach((id, t) -> out.put(id, t.failures));
        return out;
    }
}
