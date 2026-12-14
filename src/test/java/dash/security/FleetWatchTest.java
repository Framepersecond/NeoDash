package dash.security;

import dash.feature.FeatureHost;
import dash.feature.FeatureModule;
import dash.feature.FeatureRequest;
import dash.feature.FeatureResponse;
import dash.fleet.FleetCheck;
import dash.fleet.FleetVersions;
import dash.fleet.FleetWatchAccess;
import dash.fleet.FleetWatchModels.Exposure;
import dash.fleet.FleetWatchModels.Item;
import dash.fleet.FleetWatchModels.Problem;
import dash.fleet.FleetWatchModels.Rating;
import dash.fleet.FleetWatchModels.ServerState;
import dash.fleet.FleetWatchModels.Warning;
import dash.fleet.FleetWatchModule;
import dash.fleet.FleetWatchService;
import dash.fleet.FleetWatchService.Source;
import dash.fleet.FleetWatchStore;
import dash.fleet.InventoryScanner;
import dash.mcp.McpJson;

import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Wave 4 / A3: fleet cross-check engine, version matching, dedupe and snooze, polling budget, page, API and scanner. */
final class FleetWatchTest {
    private static final long HOUR = 3_600_000L;
    private static final long DAY = 24 * HOUR;

    private FleetWatchTest() {
    }

    static void run() throws Exception {
        versions();
        engine();
        store();
        service();
        scanner();
        module();
        System.out.println("FleetWatchTest: all checks passed");
    }

    // ------------------------------------------------------------------ helpers

    private static Item item(String name, String version, String loader) {
        return new Item(name, version, "", loader, name + ".jar");
    }

    private static Item jar(String name, String version, String sha) {
        return new Item(name, version, sha, "bukkit", name + ".jar");
    }

    private static Problem problem(String id, String culprit, String severity) {
        return new Problem(id, "Crash in " + culprit, culprit, severity, "OPEN", 90);
    }

    private static ServerState server(long id, String name, Problem top, Item... items) {
        return new ServerState(id, name, true, true, top, true, List.of(items), "test", 1L, "", false);
    }

    private static List<Warning> eval(Map<Long, Set<String>> seen, ServerState... states) {
        return FleetCheck.evaluate(List.of(states), seen);
    }

    // ------------------------------------------------------------------ versions

    private static void versions() {
        check(FleetVersions.relation("7.3.0", "7.3") == FleetVersions.Relation.SAME, "trailing zeros do not matter");
        check(FleetVersions.relation("v7.3.0", "7.3.0+build.5") == FleetVersions.Relation.SAME, "leading v and build metadata ignored");
        check(FleetVersions.relation("2.0.1-b123", "2.0.1") == FleetVersions.Relation.SAME, "a build tag is not a pre-release word");
        check(FleetVersions.relation("7.3.1", "7.3.9") == FleetVersions.Relation.CLOSE, "same major.minor is close");
        check(FleetVersions.relation("7.3.1", "7.4.0") == FleetVersions.Relation.DIFFERENT, "another minor is different");
        check(FleetVersions.relation("1.0-beta", "1.0") == FleetVersions.Relation.DIFFERENT || FleetVersions.relation("1.0-beta", "1.0") == FleetVersions.Relation.CLOSE,
                "a pre-release is not the release");
        check(FleetVersions.relation("1.0-beta", "1.0") != FleetVersions.Relation.SAME, "pre-release differs from release");
        check(FleetVersions.relation("", "1.0") == FleetVersions.Relation.UNKNOWN, "empty is unknown");
        check(FleetVersions.relation("git-abc", "git-abc") == FleetVersions.Relation.SAME, "identical text is the same");
        check(FleetVersions.relation("git-abc", "git-def") == FleetVersions.Relation.UNKNOWN, "unparseable different text is unknown");
        check(FleetVersions.compare("7.4", "7.3.9") > 0 && FleetVersions.compare("1.0", "1.0-beta") > 0 && FleetVersions.compare("1.2", "1.10") < 0,
                "ordering is numeric");
        check(FleetVersions.normalize("7.3.0-SNAPSHOT").equals("7.3-snapshot") && FleetVersions.normalize("weird").equals("weird"), "display form");
        check(FleetVersions.parse("99999999999.1").valid(), "huge numbers do not throw");
    }

    // ------------------------------------------------------------------ engine

    private static void engine() {
        Problem p = problem("dabc", "WorldEdit", "critical");
        ServerState a = server(1, "Survival", p, jar("WorldEdit", "7.3.0", "aa11"), item("Vault", "1.7", "bukkit"));
        ServerState sameVersion = server(2, "Creative", null, item("WorldEdit", "7.3", "bukkit"));
        ServerState otherVersion = server(3, "Lobby", null, item("worldedit", "7.2.0", "paper"));
        ServerState newer = server(4, "Event", null, item("World-Edit", "8.0.0", "bukkit"));
        ServerState without = server(5, "Minigames", null, item("Vault", "1.7", "bukkit"));
        ServerState fabricSame = server(6, "Fabric", null, item("WorldEdit", "7.3.0", "fabric"));
        List<Warning> out = eval(Map.of(), a, sameVersion, otherVersion, newer, without, fabricSame);
        check(out.size() == 1, "one warning for the blamed plugin, got " + out.size());
        Warning w = out.get(0);
        check(w.sourceServerId() == 1 && w.artifact().equals("WorldEdit") && w.artifactVersion().equals("7.3.0"), "source and artifact");
        Map<Long, Exposure> byId = new HashMap<>();
        w.exposures().forEach(x -> byId.put(x.serverId(), x));
        check(byId.size() == 3 && !byId.containsKey(5L) && !byId.containsKey(6L), "no exposure without the plugin or with an incompatible loader");
        check(byId.get(2L).rating() == Rating.LIKELY && byId.get(2L).reason().contains("Same version"), "same version is likely affected");
        check(byId.get(3L).rating() == Rating.CHECK && byId.get(3L).reason().contains("older"), "older version needs a check");
        check(byId.get(4L).rating() == Rating.CHECK && byId.get(4L).reason().contains("newer"), "newer version needs a check and mentions a possible fix");
        check(w.level() == Rating.LIKELY && w.severity().equals("critical"), "level and severity follow the strongest exposure");
        check(w.exposures().get(0).serverId() == 2, "the strongest exposure is listed first");
        check(w.recommendation().contains("Creative") && w.recommendation().contains("only warns") && !w.recommendation().toLowerCase().contains("will restart"),
                "recommendation is text that names the servers and executes nothing");
        check(!w.evidence().isEmpty() && w.evidence().get(0).contains("Survival"), "evidence starts with the source problem");

        // identical jar beats a different version string
        ServerState hashTwin = server(7, "Twin", null, jar("WorldEdit", "7.9.9", "aa11"));
        Warning hw = eval(Map.of(), a, hashTwin).get(0);
        check(hw.exposures().get(0).rating() == Rating.LIKELY && hw.exposures().get(0).sameJar(), "same checksum is likely affected");

        // only different versions: severity is lowered, critical -> warning
        Warning weak = eval(Map.of(), a, otherVersion).get(0);
        check(weak.level() == Rating.CHECK && weak.severity().equals("warning"), "only 'check' exposure lowers critical to warning");
        Warning weakInfo = eval(Map.of(), server(1, "Survival", problem("dabc", "WorldEdit", "warning"), jar("WorldEdit", "7.3.0", "")), otherVersion).get(0);
        check(weakInfo.severity().equals("info"), "warning with only 'check' exposure is info");

        // the same problem is open on another server: already affected, even without a matching inventory entry
        ServerState hit = server(8, "Hit", p, item("WorldEdit", "6.0", "bukkit"));
        Warning aw = eval(Map.of(), a, hit).get(0);
        check(aw.level() == Rating.AFFECTED && aw.exposures().get(0).problemActive(), "same problem active there is 'already affected'");
        check(eval(Map.of(), a, new ServerState(9, "NoInv", true, true, p, false, List.of(), "", 1L, "", false)).get(0).exposures().get(0).rating() == Rating.AFFECTED,
                "active problem is reported even when that server has no inventory");

        // learning from history: the problem appeared there before
        Warning hist = eval(Map.of(3L, Set.of("dabc")), a, otherVersion).get(0);
        check(hist.exposures().get(0).problemSeenBefore() && hist.exposures().get(0).rating() == Rating.LIKELY
                && hist.exposures().get(0).reason().contains("before"), "a problem seen there before raises a different version to likely");

        // unknown version
        Warning unknown = eval(Map.of(), a, server(10, "NoVer", null, item("WorldEdit", "", "bukkit"))).get(0);
        check(unknown.exposures().get(0).rating() == Rating.UNKNOWN, "no version is unknown");

        // not a plugin, resolved, unknown diagnosis, no inventory: nothing to compare
        check(eval(Map.of(), server(1, "S", problem("d1", "Disk", "critical"), item("Vault", "1", "bukkit")), sameVersion).isEmpty(), "a culprit that is not installed gives no warning");
        Problem resolved = new Problem("dabc", "x", "WorldEdit", "critical", "RESOLVED", 90);
        check(eval(Map.of(), server(1, "S", resolved, item("WorldEdit", "7.3", "bukkit")), sameVersion).isEmpty(), "a resolved problem gives no warning");
        check(eval(Map.of(), new ServerState(1, "S", true, false, p, true, List.of(item("WorldEdit", "7.3", "bukkit")), "t", 1, "", false), sameVersion).isEmpty(),
                "a server whose diagnosis is not known gives no warning");
        check(eval(Map.of(), new ServerState(1, "S", true, true, p, false, List.of(), "", 1, "", false), sameVersion).isEmpty(), "no source inventory gives no warning");
        // a server without inventory is listed as unchecked
        Warning unchecked = eval(Map.of(), a, sameVersion, new ServerState(11, "Blind", true, true, null, false, List.of(), "", 1, "", false)).get(0);
        check(unchecked.unchecked().equals(List.of("Blind")), "servers without inventory are listed as not checked");
        // jar-name culprit
        Warning byFile = eval(Map.of(), server(1, "S", problem("dz", "WorldEdit-7.3.0.jar", "critical"), jar("WorldEdit", "7.3.0", "")), sameVersion).get(0);
        check(byFile.artifact().equals("WorldEdit"), "a jar file name as culprit finds the plugin");
        check(FleetCheck.loadersCompatible("paper", "spigot") && FleetCheck.loadersCompatible("", "fabric") && !FleetCheck.loadersCompatible("fabric", "forge"), "loader groups");
        // unreachable server: last known state is used and marked
        ServerState stale = new ServerState(12, "Gone", false, false, null, true, List.of(item("WorldEdit", "7.3.0", "bukkit")), "t", 1, "bridge did not answer", true);
        Exposure ex = eval(Map.of(), a, stale).get(0).exposures().get(0);
        check(ex.stale() && ex.reason().contains("could not be reached"), "an unreachable server is rated from its last known inventory and says so");
        check(eval(Map.of(), a).isEmpty() && FleetCheck.evaluate(null, null).isEmpty(), "no other servers, no warning");
    }

    // ------------------------------------------------------------------ store: dedupe, snooze, history

    private static Warning sample(String problemId, Rating level) {
        Exposure x = new Exposure(2, "Creative", level, "7.3", "r", false, level == Rating.AFFECTED, false, false);
        return new Warning(FleetCheck.warningKey(problemId, "WorldEdit"), problemId, "Crash", "WorldEdit", "7.3", 1, "Survival", "warning",
                level, List.of(x), List.of(), List.of("e"), "text");
    }

    private static void store() throws Exception {
        Path dir = Files.createTempDirectory("neodash-fleetwatch");
        AtomicLong now = new AtomicLong(1_000_000L);
        Path file = dir.resolve("state.json");
        FleetWatchStore store = new FleetWatchStore(file, now::get);
        Warning w = sample("d1", Rating.LIKELY);
        FleetWatchStore.Result r = store.reconcile(List.of(w), DAY);
        check(r.announce().size() == 1 && r.entries().size() == 1, "new warning is announced once");
        now.addAndGet(HOUR);
        check(store.reconcile(List.of(w), DAY).announce().isEmpty(), "the same warning is deduplicated inside the window");
        now.addAndGet(HOUR);
        check(store.reconcile(List.of(sample("d1", Rating.CHECK)), DAY).announce().isEmpty(), "a weaker level is not announced");
        check(store.reconcile(List.of(sample("d1", Rating.AFFECTED)), DAY).announce().size() == 1, "an escalation is announced at once");
        now.addAndGet(DAY + 1);
        check(store.reconcile(List.of(sample("d1", Rating.AFFECTED)), DAY).announce().size() == 1, "after the window it is announced again");
        check(store.history(50).stream().map(h -> h.kind()).toList().containsAll(List.of("RAISED", "ESCALATED", "RE_RAISED")), "history has raised, escalated, raised again");

        // snooze: no announcement, still listed, comes back after the snooze
        Warning s = sample("d2", Rating.LIKELY);
        store.reconcile(List.of(s), DAY);
        long until = store.snooze(s.key(), 2 * HOUR, "alice");
        FleetWatchStore.Result snoozed = store.reconcile(List.of(s), DAY);
        check(snoozed.entries().get(0).snoozed(now.get()) && snoozed.entries().get(0).snoozedUntil() == until && snoozed.announce().isEmpty(), "snoozed warning is listed but silent");
        check(snoozed.entries().get(0).snoozedBy().equals("alice"), "who snoozed");
        now.addAndGet(HOUR);
        check(store.reconcile(List.of(s), DAY).announce().isEmpty(), "still snoozed after one hour");
        now.addAndGet(2 * HOUR);
        check(store.reconcile(List.of(s), DAY).announce().size() == 1, "announced again once the snooze has ended and the problem is still there");
        long clamped = store.snooze(s.key(), 1, "x") - now.get();
        check(clamped == FleetWatchStore.MIN_SNOOZE_MILLIS, "snooze is at least one minute");
        check(store.snooze(s.key(), 999 * DAY, "x") - now.get() == FleetWatchStore.MAX_SNOOZE_MILLIS, "snooze is at most 30 days");
        check(store.unsnooze(s.key()) && !store.unsnooze(s.key()), "unsnooze once");
        check(store.reconcile(List.of(s), DAY).announce().size() == 1, "after 'remove snooze' the next check announces again");

        // clear
        store.reconcile(List.of(), DAY);
        check(store.history(5).get(0).kind().equals("CLEARED") || store.history(5).stream().anyMatch(h -> h.kind().equals("CLEARED")), "cleared is recorded");
        check(!store.isActive(s.key()), "cleared warning is no longer active");

        // persistence
        store.recordSeen(5, "dseen");
        store.snooze("k|persist", HOUR, "bob");
        store.reconcile(List.of(sample("d3", Rating.LIKELY)), DAY);
        FleetWatchStore again = new FleetWatchStore(file, now::get);
        check(again.isActive(FleetCheck.warningKey("d3", "WorldEdit")) && again.seenIds().get(5L).contains("dseen"), "state survives a restart");
        check(again.reconcile(List.of(sample("d3", Rating.LIKELY)), DAY).announce().isEmpty(), "no duplicate announcement after a restart");
        check(again.history(500).size() == store.history(500).size(), "history survives a restart");
        Files.writeString(file, "{not json", StandardCharsets.UTF_8);
        check(new FleetWatchStore(file, now::get).history(5).isEmpty(), "a damaged file starts empty");
        // history is capped; seen ids expire
        FleetWatchStore capped = new FleetWatchStore(null, now::get);
        for (int i = 0; i < 300; i++) {
            capped.reconcile(List.of(sample("c" + i, Rating.LIKELY)), DAY);
        }
        check(capped.history(1000).size() == FleetWatchStore.MAX_HISTORY, "history is capped");
        capped.recordSeen(1, "old");
        now.addAndGet(FleetCheck.HISTORY_WINDOW_MILLIS + 1);
        check(capped.seenIds().getOrDefault(1L, Set.of()).isEmpty(), "old problem ids are forgotten");
    }

    // ------------------------------------------------------------------ service: polling, budget, backoff, rights

    private static final class FakeSource implements Source {
        final Map<Long, Fetched> answers = new LinkedHashMap<>();
        final List<Ref> refs = new ArrayList<>();
        final AtomicInteger fetches = new AtomicInteger();
        final Map<Long, Integer> perServer = new HashMap<>();
        boolean throwOn;

        @Override
        public synchronized List<Ref> servers() {
            return new ArrayList<>(refs);
        }

        @Override
        public Fetched fetch(Ref ref) throws Exception {
            fetches.incrementAndGet();
            synchronized (this) {
                perServer.merge(ref.id(), 1, Integer::sum);
            }
            if (throwOn) {
                throw new IllegalStateException("boom");
            }
            return answers.getOrDefault(ref.id(), Source.Fetched.unreachable("down"));
        }

        void add(long id, String name, Problem top, Item... items) {
            refs.add(new Ref(id, name, ""));
            answers.put(id, new Fetched(true, true, top, true, List.of(items), "fake", ""));
        }
    }

    private static void service() {
        AtomicLong now = new AtomicLong(10_000_000L);
        FakeSource src = new FakeSource();
        Problem p = problem("dabc", "WorldEdit", "critical");
        src.add(1, "Survival", p, jar("WorldEdit", "7.3.0", "aa"));
        src.add(2, "Creative", null, item("WorldEdit", "7.3.0", "bukkit"));
        src.add(3, "Lobby", null, item("Vault", "1", "bukkit"));
        List<Warning> announced = new ArrayList<>();
        FleetWatchService.Settings[] settings = {new FleetWatchService.Settings(true, true, 300_000L, DAY, 20)};
        FleetWatchService svc = new FleetWatchService(src, new FleetWatchStore(null, now::get), () -> settings[0], announced::add, now::get, Runnable::run);

        check(svc.tick() == 3 && src.fetches.get() == 3, "first tick polls every server");
        check(svc.viewAll().entries().size() == 1 && announced.size() == 1, "warning found and announced once");
        check(svc.tick() == 0 && src.fetches.get() == 3, "servers are not polled again before the interval");
        now.addAndGet(300_000L);
        check(svc.tick() == 3 && announced.size() == 1, "next round after the interval; no duplicate announcement");
        check(svc.view(id -> id == 3).entries().isEmpty(), "a user who sees only an unrelated server gets nothing");
        FleetWatchService.View onlyTarget = svc.view(id -> id == 2);
        check(onlyTarget.entries().size() == 1 && onlyTarget.entries().get(0).warning().sourceServerName().equals("another server")
                && onlyTarget.entries().get(0).warning().sourceServerId() == 0 && onlyTarget.entries().get(0).warning().exposures().size() == 1
                && onlyTarget.entries().get(0).warning().evidence().stream().noneMatch(l -> l.contains("Survival")), "a user who sees only the target never learns the source server");
        check(onlyTarget.polls().size() == 1 && onlyTarget.history().stream().allMatch(h -> h.sourceServerId() == 0 || h.sourceServerId() == 2), "poll list and history are filtered");
        FleetWatchService.View onlySource = svc.view(id -> id == 1);
        check(onlySource.entries().size() == 1 && onlySource.entries().get(0).warning().exposures().isEmpty(), "the source-only viewer sees no exposed server");

        // snooze through the service
        check(!svc.snooze("unknown|key", HOUR, "a") && svc.snooze(svc.viewAll().entries().get(0).warning().key(), HOUR, "alice"), "snooze known keys only");
        check(svc.viewAll().entries().get(0).snoozed(now.get()) && svc.viewAll().open(now.get()) == 0 && svc.viewAll().openFor(2, now.get()).isEmpty(), "snoozed warnings do not count as open");

        // unreachable server: failures, exponential backoff capped, last known state still rated
        src.answers.put(2L, Source.Fetched.unreachable("bridge did not answer"));
        now.addAndGet(300_000L);
        svc.tick();
        check(svc.failures().get(2L) == 1, "failure counted");
        long first = svc.viewAll().polls().stream().filter(x -> x.id() == 2).findFirst().get().nextAttemptAt();
        check(first - now.get() == 600_000L, "first retry after twice the interval");
        for (int i = 0; i < 10; i++) {
            now.set(svc.viewAll().polls().stream().filter(x -> x.id() == 2).findFirst().get().nextAttemptAt());
            svc.tick();
        }
        long gap = svc.viewAll().polls().stream().filter(x -> x.id() == 2).findFirst().get().nextAttemptAt() - now.get();
        check(gap == FleetWatchService.Settings.MAX_BACKOFF, "backoff is capped at 30 minutes");
        check(svc.viewAll().entries().get(0).warning().exposures().stream().anyMatch(x -> x.serverId() == 2 && x.stale()), "unreachable server keeps its last known exposure, marked stale");
        check(svc.viewAll().polls().stream().filter(x -> x.id() == 2).findFirst().get().error().contains("did not answer"), "poll list shows why");
        src.answers.put(2L, new Source.Fetched(true, true, null, true, List.of(item("WorldEdit", "7.3.0", "bukkit")), "fake", ""));
        now.addAndGet(FleetWatchService.Settings.MAX_BACKOFF);
        svc.tick();
        check(svc.failures().get(2L) == 0, "a server that answers again resets the backoff");

        // a throwing source does not break the service
        src.throwOn = true;
        now.addAndGet(DAY);
        svc.tick();
        check(svc.failures().values().stream().allMatch(f -> f >= 1), "exceptions count as failures");
        src.throwOn = false;

        // a removed server disappears
        src.refs.removeIf(r -> r.id() == 3);
        now.addAndGet(DAY);
        svc.tick();
        check(svc.trackedServers() == 2, "removed servers are forgotten");

        // switched off: nothing is polled; notifications off: nothing announced
        int before = src.fetches.get();
        settings[0] = new FleetWatchService.Settings(false, true, 300_000L, DAY, 20);
        now.addAndGet(DAY);
        check(svc.tick() == 0 && src.fetches.get() == before && !svc.viewAll().enabled(), "disabled service polls nothing");
        settings[0] = new FleetWatchService.Settings(true, false, 300_000L, DAY, 20);
        announced.clear();
        FakeSource src2 = new FakeSource();
        src2.add(1, "A", p, jar("WorldEdit", "7.3.0", ""));
        src2.add(2, "B", null, item("WorldEdit", "7.3.0", "bukkit"));
        FleetWatchService quiet = new FleetWatchService(src2, new FleetWatchStore(null, now::get), () -> settings[0], announced::add, now::get, Runnable::run);
        quiet.tick();
        check(quiet.viewAll().entries().size() == 1 && announced.isEmpty(), "notifications are off by default: the warning is shown but nothing is announced");

        // on-demand check is rate limited
        check(quiet.refreshNow() && !quiet.refreshNow(), "on-demand check at most once per 15 seconds");
        now.addAndGet(FleetWatchService.ON_DEMAND_MIN_GAP);
        check(quiet.refreshNow(), "on-demand check allowed again");

        // settings clamp
        FleetWatchService.Settings clamp = new FleetWatchService.Settings(true, false, 1L, 1L, 100000);
        check(clamp.intervalMillis() == 60_000L && clamp.maxPerCycle() == 200 && clamp.snoozeMillis() == FleetWatchStore.MIN_SNOOZE_MILLIS, "settings are clamped");
        FleetWatchService.Settings defaults = FleetWatchModule.settingsFrom(k -> null);
        check(defaults.enabled() && !defaults.notifications() && defaults.intervalMillis() == 300_000L && defaults.snoozeMillis() == DAY && defaults.maxPerCycle() == 20,
                "defaults: on, notifications off, 5 minutes, 24 hours");
        check(!FleetWatchModule.settingsFrom(k -> k.endsWith("enabled") ? "false" : null).enabled() && FleetWatchModule.settingsFrom(k -> k.endsWith("notify") ? "true" : null).notifications(), "settings parse");

        largeFleet();
    }

    private static void largeFleet() {
        AtomicLong now = new AtomicLong(50_000_000L);
        FakeSource src = new FakeSource();
        for (int i = 1; i <= 300; i++) {
            src.add(i, "S" + i, i == 1 ? problem("dabc", "WorldEdit", "critical") : null, item("WorldEdit", i % 2 == 0 ? "7.3.0" : "7.4.0", "bukkit"));
        }
        src.answers.put(1L, new Source.Fetched(true, true, problem("dabc", "WorldEdit", "critical"), true, List.of(item("WorldEdit", "7.3.0", "bukkit")), "fake", ""));
        FleetWatchService svc = new FleetWatchService(src, new FleetWatchStore(null, now::get),
                () -> new FleetWatchService.Settings(true, false, 300_000L, DAY, 20), w -> { }, now::get, Runnable::run);
        int ticks = 0;
        int max = 0;
        while (src.perServer.size() < 300 && ticks < 100) {
            int polled = svc.tick();
            max = Math.max(max, polled);
            ticks++;
        }
        check(max == 20, "no tick polls more than the budget, saw " + max);
        check(ticks == 15 && src.fetches.get() == 300, "300 servers take 15 ticks of 20 and each is polled once, ticks " + ticks);
        check(src.perServer.values().stream().allMatch(c -> c == 1), "every server was polled exactly once in the first round");
        check(svc.tick() == 0, "nothing is due right after the first round");
        Warning big = svc.viewAll().entries().get(0).warning();
        check(svc.viewAll().entries().size() == 1 && big.exposures().size() == 299
                && big.exposures().stream().filter(x -> x.rating() == Rating.LIKELY).count() == 150, "one warning covers 150 same-version and 149 other-version servers");
        now.addAndGet(300_000L);
        check(svc.tick() == 20, "the second round starts with the oldest servers, again within the budget");
    }

    // ------------------------------------------------------------------ scanner

    private static void writeJar(Path file, Map<String, String> entries) throws Exception {
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    private static void scanner() throws Exception {
        Path dir = Files.createTempDirectory("neodash-fleetscan");
        Files.createDirectories(dir.resolve("plugins"));
        Files.createDirectories(dir.resolve("mods"));
        writeJar(dir.resolve("plugins/we.jar"), Map.of("plugin.yml", "name: WorldEdit\nversion: '7.3.0'\nmain: x.Y\n"));
        writeJar(dir.resolve("plugins/paper.jar"), Map.of("paper-plugin.yml", "name: Modern\nversion: 2.1.0 # comment\n"));
        writeJar(dir.resolve("plugins/broken.jar"), Map.of("readme.txt", "no metadata"));
        Files.writeString(dir.resolve("plugins/notajar.jar"), "garbage");
        Files.writeString(dir.resolve("plugins/ignored.txt"), "x");
        writeJar(dir.resolve("mods/fabric.jar"), Map.of("fabric.mod.json", "{\"id\":\"sodium\",\"name\":\"Sodium\",\"version\":\"0.5.8\"}"));
        writeJar(dir.resolve("mods/forge.jar"), Map.of("META-INF/mods.toml", "[[mods]]\nmodId=\"jei\"\nversion=\"15.2.0\"\ndisplayName=\"Just Enough Items\"\n"));
        writeJar(dir.resolve("mods/neo.jar"), Map.of("META-INF/neoforge.mods.toml", "[[mods]]\nmodId=\"create\"\nversion=\"${file.jarVersion}\"\n"));
        InventoryScanner scanner = new InventoryScanner();
        List<Item> items = scanner.scan(dir);
        Map<String, Item> by = new HashMap<>();
        items.forEach(i -> by.put(i.name(), i));
        check(by.get("WorldEdit").version().equals("7.3.0") && by.get("WorldEdit").loader().equals("bukkit") && by.get("WorldEdit").sha256().length() == 64, "plugin.yml name, version, loader, sha256");
        check(by.get("Modern").version().equals("2.1.0"), "paper-plugin.yml, trailing comment dropped");
        check(by.get("Sodium").loader().equals("fabric") && by.get("Sodium").version().equals("0.5.8"), "fabric.mod.json");
        check(by.get("Just Enough Items").loader().equals("forge") && by.get("Just Enough Items").version().equals("15.2.0"), "mods.toml");
        check(by.get("create").loader().equals("neoforge") && by.get("create").version().isEmpty(), "neoforge toml, unresolved version placeholder dropped");
        check(by.containsKey("broken") && by.containsKey("notajar") && !by.containsKey("ignored"), "jars without metadata are listed by file name, other files are ignored");
        check(items.size() == 7 && InventoryScanner.hasInventoryDir(dir) && !InventoryScanner.hasInventoryDir(dir.resolve("none")), "inventory size and directory check");
        check(scanner.scan(dir).equals(items), "second scan (cached) gives the same result");
        check(InventoryScanner.sha256(dir.resolve("plugins/we.jar")).equals(by.get("WorldEdit").sha256()), "hash is the SHA-256 of the file");
    }

    // ------------------------------------------------------------------ module: page, actions, API

    private static FeatureHost host(Map<String, Object> config, List<String> audit, Set<String> perms) {
        return (FeatureHost) Proxy.newProxyInstance(FleetWatchTest.class.getClassLoader(), new Class<?>[] {FeatureHost.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "configSet" -> {
                    config.put((String) args[0], args[1]);
                    return null;
                }
                case "audit" -> {
                    audit.add(args[0] + "|" + args[1] + "|" + args[2]);
                    return null;
                }
                case "hasPermission" -> {
                    return perms.contains((String) args[1]) || "root".equals(args[0]);
                }
                default -> {
                }
            }
            Class<?> type = method.getReturnType();
            if (type == boolean.class) {
                return false;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == int.class) {
                return 0;
            }
            return null;
        });
    }

    private static FeatureResponse call(FleetWatchModule m, FeatureHost host, String user, boolean admin, String method, String path,
            Map<String, String> query, Map<String, String> form) throws Exception {
        FeatureRequest request = new FeatureRequest(method, path, query, form, "", Map.of(), user, "198.51.100.1", admin, host, "");
        for (FeatureModule.Route route : m.routes()) {
            if (route.path().equals(path) && route.methods().contains(method)) {
                return route.handler().handle(request);
            }
        }
        for (FeatureModule.ApiEndpoint api : m.apiEndpoints()) {
            if (api.fullPath(FleetWatchModule.ID).equals(path) && api.methods().contains(method)) {
                return api.handler().handle(request);
            }
        }
        throw new AssertionError("no route " + method + " " + path);
    }

    private static void module() throws Exception {
        AtomicLong now = new AtomicLong(90_000_000L);
        FakeSource src = new FakeSource();
        Problem p = problem("dabc", "WorldEdit", "critical");
        src.add(1, "Survival", p, jar("WorldEdit", "7.3.0", "aa"));
        src.add(2, "Creative <b>x</b>", null, item("WorldEdit", "7.3.0", "bukkit"));
        src.add(3, "Lobby", null, item("WorldEdit", "6.0.0", "bukkit"));
        Map<String, Object> config = new LinkedHashMap<>();
        List<String> audit = new ArrayList<>();
        FeatureHost host = host(config, audit, Set.of("dash.web.stats.read", FleetWatchModule.WRITE));
        FeatureHost viewerHost = host(config, audit, Set.of("dash.web.stats.read"));
        FleetWatchService svc = new FleetWatchService(src, new FleetWatchStore(null, now::get),
                () -> FleetWatchModule.settingsFrom(k -> config.get(k) == null ? null : String.valueOf(config.get(k))), w -> { }, now::get, Runnable::run);
        FleetWatchAccess.Holder.install(svc, user -> user.equals("viewer") ? id -> id == 3 : id -> true);
        try {
            svc.tick();
            FleetWatchModule module = new FleetWatchModule(now::get);
            module.onEnable(host);
            check(module.routes().stream().filter(r -> r.methods().contains("POST") && !r.path().endsWith("/settings")).allMatch(r -> r.permission().equals(FleetWatchModule.WRITE)), "snooze and refresh need the write right");
            check(module.routes().stream().filter(r -> r.methods().contains("GET")).allMatch(r -> r.permission().equals("dash.web.stats.read")), "the page needs the read right only");
            check(module.routes().stream().filter(r -> r.path().endsWith("/settings")).allMatch(FeatureModule.Route::mainAdminOnly), "settings are main-admin-only");
            check(module.navItems().size() == 1 && module.navItems().get(0).group().equals("Insight") && module.navItems().get(0).badge().getAsInt() == 1, "nav entry with badge");
            check(module.apiEndpoints().size() == 1 && module.apiEndpoints().get(0).fullPath("fleet-warnings").equals("/api/fleet-warnings"), "api path");
            check(module.backgroundJobs().size() == 1 && module.translations().contains("Fleet warnings"), "job and texts");

            String html = call(module, host, "root", true, "GET", "/fleet-warnings", Map.of(), Map.of()).body();
            check(html.contains("Crash in WorldEdit") && html.contains("Likely affected") && html.contains("Survival") && html.contains("Snooze 24 h"), "page shows the warning, rating and snooze buttons");
            check(!html.contains("<b>x</b>") && html.contains("&lt;b&gt;x&lt;/b&gt;"), "server names are escaped");
            check(html.contains("Settings") && html.contains("Check now") && html.contains("never changes anything"), "admin sees settings and the check button");
            check(!html.contains("aa11") && !html.toLowerCase().contains("secret") && !html.toLowerCase().contains("bearer"), "no secret on the page");
            String viewerHtml = call(module, viewerHost, "viewer", false, "GET", "/fleet-warnings", Map.of(), Map.of()).body();
            check(viewerHtml.contains("another server") && !viewerHtml.contains("Survival") && !viewerHtml.contains("Snooze 24 h") && !viewerHtml.contains("Save settings") && !viewerHtml.contains("Check now"),
                    "a viewer sees the warning for the server they own without the source server, without buttons and without settings");

            String json = call(module, host, "root", true, "GET", "/api/fleet-warnings", Map.of(), Map.of()).body();
            Map<String, Object> parsed = McpJson.parseObject(json);
            List<?> warnings = (List<?>) parsed.get("warnings");
            check(warnings.size() == 1 && ((Map<?, ?>) warnings.get(0)).get("level").equals("LIKELY") && ((List<?>) ((Map<?, ?>) warnings.get(0)).get("exposures")).size() == 2, "api JSON");
            Map<String, Object> viewerJson = McpJson.parseObject(call(module, viewerHost, "viewer", false, "GET", "/api/fleet-warnings", Map.of(), Map.of()).body());
            check(((List<?>) ((Map<?, ?>) ((List<?>) viewerJson.get("warnings")).get(0)).get("exposures")).size() == 1 && !McpJson.write(viewerJson).contains("Survival"), "api JSON is filtered per user");

            String id = (String) ((Map<?, ?>) warnings.get(0)).get("id");
            FeatureResponse bad = call(module, host, "root", true, "POST", "/fleet-warnings/snooze", Map.of(), Map.of("id", "nope", "hours", "24"));
            check(bad.body().contains("m=unknown"), "unknown warning id");
            FeatureResponse ok = call(module, host, "root", true, "POST", "/fleet-warnings/snooze", Map.of(), Map.of("id", id, "hours", "24"));
            check(ok.body().contains("m=snoozed") && audit.stream().anyMatch(a -> a.startsWith("FLEET_WARNING_SNOOZED|")), "snooze works and is audited");
            check(svc.viewAll().entries().get(0).snoozedUntil() == now.get() + DAY, "snoozed for 24 hours");
            String snoozedHtml = call(module, host, "root", true, "GET", "/fleet-warnings", Map.of(), Map.of()).body();
            check(snoozedHtml.contains("Remove snooze") && snoozedHtml.contains("snoozed until"), "page offers to remove the snooze");
            check(call(module, host, "root", true, "POST", "/fleet-warnings/snooze", Map.of(), Map.of("id", id, "clear", "1")).body().contains("m=unsnoozed"), "snooze removed");
            // a viewer cannot snooze a warning that is not visible to them (unknown id from their point of view)
            Map<String, String> foreign = Map.of("id", id, "hours", "1");
            check(call(module, viewerHost, "viewer", false, "POST", "/fleet-warnings/snooze", Map.of(), foreign).body().contains("m=snoozed"), "a viewer may snooze what they can see");
            FleetWatchAccess.Holder.install(svc, user -> id2 -> false);
            check(call(module, host, "nobody", false, "POST", "/fleet-warnings/snooze", Map.of(), foreign).body().contains("m=unknown"), "a user who sees no involved server cannot touch the warning");
            FleetWatchAccess.Holder.install(svc, user -> user.equals("viewer") ? id3 -> id3 == 3 : id3 -> true);

            check(call(module, host, "root", true, "POST", "/fleet-warnings/refresh", Map.of(), Map.of()).body().contains("m=refreshed"), "check now");
            check(call(module, host, "root", true, "POST", "/fleet-warnings/refresh", Map.of(), Map.of()).body().contains("m=wait"), "check now is rate limited");

            check(call(module, host, "root", true, "POST", "/fleet-warnings/settings", Map.of(), Map.of("interval", "5", "snooze_hours", "24", "budget", "20")).body().contains("m=badsettings"), "invalid interval refused");
            check(call(module, host, "root", true, "POST", "/fleet-warnings/settings", Map.of(), Map.of("interval", "120", "snooze_hours", "0", "budget", "20")).body().contains("m=badsettings"), "invalid snooze refused");
            check(config.isEmpty() || !config.containsKey(FleetWatchModule.KEY_INTERVAL), "nothing saved on refusal");
            check(call(module, host, "root", true, "POST", "/fleet-warnings/settings", Map.of(), Map.of("enabled", "1", "interval", "120", "snooze_hours", "12", "budget", "30")).body().contains("m=saved"), "settings saved");
            check("false".equals(String.valueOf(config.get(FleetWatchModule.KEY_NOTIFY))) && "120".equals(String.valueOf(config.get(FleetWatchModule.KEY_INTERVAL))), "notifications stay off unless ticked");
            check(svc.settings().intervalMillis() == 120_000L && svc.settings().snoozeMillis() == 12 * HOUR && svc.settings().maxPerCycle() == 30 && !svc.settings().notifications(), "service picks up the new settings");
            check(audit.stream().anyMatch(a -> a.startsWith("FLEET_WARNING_SETTINGS|")), "settings audited");
            call(module, host, "root", true, "POST", "/fleet-warnings/settings", Map.of(), Map.of("interval", "120", "snooze_hours", "12", "budget", "30"));
            check(String.valueOf(config.get(FleetWatchModule.KEY_ENABLED)).equals("false"), "unticked 'enabled' switches the feature off");
            String off = call(module, host, "root", true, "GET", "/fleet-warnings", Map.of(), Map.of()).body();
            check(off.contains("switched off"), "page says the feature is off");
            check(call(module, host, "root", true, "POST", "/fleet-warnings/refresh", Map.of(), Map.of()).body().contains("m=off"), "check now is refused while off");
        } finally {
            FleetWatchAccess.Holder.uninstall(svc);
        }
        check(FleetWatchAccess.Holder.service() == null, "holder uninstalled");
        FeatureResponse unavailable = call(new FleetWatchModule(now::get), host, "root", true, "GET", "/fleet-warnings", Map.of(), Map.of());
        check(unavailable.body().contains("not available"), "page without a running service");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("FleetWatchTest: " + message);
        }
    }
}
