package dash.data;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import dash.bridge.ServerStateCache;

import java.io.BufferedReader;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ServerInsightsManager {

    private static final Gson GSON = new Gson();
    private static final Type STATE_TYPE = new TypeToken<InsightState>() {
    }.getType();
    private static final Pattern JOIN_PATTERN =
            Pattern.compile("\\[(\\d{2}):(\\d{2}):(\\d{2})\\].*?:\\s*([A-Za-z0-9_]{3,16}) joined the game");
    private static final Pattern LEAVE_PATTERN =
            Pattern.compile("\\[(\\d{2}):(\\d{2}):(\\d{2})\\].*?:\\s*([A-Za-z0-9_]{3,16}) left the game");
    private static final int MAX_EVENTS = 2400;
    private static final int MAX_SAMPLES = 720;
    private static final long SAMPLE_INTERVAL_MS = 30_000L;
    private static final DateTimeFormatter HOUR_LABEL = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    private final DatabaseManager databaseManager;

    public ServerInsightsManager(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public synchronized ServerInsights recordAndSummarize(long serverId,
            Path root,
            ServerStateCache.ServerStateSnapshot live) {
        if (serverId <= 0) {
            return ServerInsights.empty();
        }
        InsightState state = readState(serverId);
        ingestLogEvents(state, root);
        recordPerformanceSample(state, root, live);
        trim(state);
        writeState(serverId, state);
        return summarize(state);
    }

    public synchronized ServerInsights summarize(long serverId) {
        if (serverId <= 0) {
            return ServerInsights.empty();
        }
        return summarize(readState(serverId));
    }

    private InsightState readState(long serverId) {
        if (databaseManager == null) {
            return InsightState.empty();
        }
        String json = databaseManager.getGlobalSetting(key(serverId), "{}");
        try {
            InsightState parsed = GSON.fromJson(json, STATE_TYPE);
            if (parsed == null) {
                return InsightState.empty();
            }
            return parsed.sanitized();
        } catch (Exception ignored) {
            return InsightState.empty();
        }
    }

    private void writeState(long serverId, InsightState state) {
        if (databaseManager == null || serverId <= 0) {
            return;
        }
        InsightState safe = state == null ? InsightState.empty() : state.sanitized();
        trim(safe);
        databaseManager.setGlobalSetting(key(serverId), GSON.toJson(safe));
    }

    private String key(long serverId) {
        return "maintenance_server_insights_" + serverId;
    }

    private void ingestLogEvents(InsightState state, Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return;
        }
        for (String line : tailLog(root, 2200)) {
            ingestLine(state, line, true);
            ingestLine(state, line, false);
        }
    }

    private void ingestLine(InsightState state, String line, boolean join) {
        if (line == null || line.isBlank()) {
            return;
        }
        Matcher matcher = (join ? JOIN_PATTERN : LEAVE_PATTERN).matcher(line);
        if (!matcher.find()) {
            return;
        }
        String player = matcher.group(4);
        long timestamp = eventMillis(matcher.group(1), matcher.group(2), matcher.group(3));
        String eventKey = Integer.toHexString((player + ":" + (join ? "join:" : "leave:") + line).hashCode());
        if (state.seenEvents().contains(eventKey)) {
            return;
        }
        state.seenEvents().add(eventKey);

        String normalized = normalizePlayer(player);
        PlayerAggregate aggregate = state.players().get(normalized);
        if (aggregate == null) {
            aggregate = new PlayerAggregate(player, timestamp, 0L, 0, 0, 0L, 0, 0L);
        }
        int hour = LocalDateTime.ofInstant(Instant.ofEpochMilli(timestamp), ZoneId.systemDefault()).getHour();
        if (join) {
            aggregate = aggregate.withJoin(player, timestamp);
            state.hourBuckets()[hour] = state.hourBuckets()[hour] + 1;
        } else {
            aggregate = aggregate.withLeave(player, timestamp);
        }
        state.players().put(normalized, aggregate);
    }

    private long eventMillis(String hour, String minute, String second) {
        LocalDate today = LocalDate.now();
        LocalTime time = LocalTime.of(parseInt(hour), parseInt(minute), parseInt(second));
        LocalDateTime candidate = LocalDateTime.of(today, time);
        LocalDateTime now = LocalDateTime.now();
        if (candidate.isAfter(now.plusMinutes(5))) {
            candidate = candidate.minusDays(1);
        }
        return candidate.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private void recordPerformanceSample(InsightState state, Path root,
            ServerStateCache.ServerStateSnapshot live) {
        ServerStateCache.ServerStateSnapshot snapshot =
                live == null ? ServerStateCache.ServerStateSnapshot.offline() : live;
        boolean hasSignal = snapshot.online()
                || snapshot.tps() > 0.0d
                || snapshot.ramUsedMb() > 0
                || snapshot.cpuUsage() > 0.0d;
        if (!hasSignal) {
            return;
        }
        long now = System.currentTimeMillis();
        List<PerformanceSample> samples = state.samples();
        if (!samples.isEmpty() && now - samples.get(samples.size() - 1).timestamp() < SAMPLE_INTERVAL_MS) {
            return;
        }
        double ramPct = snapshot.ramMaxMb() > 0
                ? snapshot.ramUsedMb() * 100.0d / snapshot.ramMaxMb()
                : 0.0d;
        double mspt = snapshot.tps() > 0.0d
                ? 1000.0d / Math.max(1.0d, Math.min(20.0d, snapshot.tps()))
                : 0.0d;
        samples.add(new PerformanceSample(
                now,
                snapshot.online(),
                clamp(snapshot.tps(), 0.0d, 20.0d),
                mspt,
                clamp(snapshot.cpuUsage(), 0.0d, 100.0d),
                clamp(ramPct, 0.0d, 100.0d),
                diskUsedPercent(root)));
    }

    private ServerInsights summarize(InsightState state) {
        InsightState safe = state == null ? InsightState.empty() : state.sanitized();
        return new ServerInsights(summarizePlayers(safe), summarizePerformance(safe));
    }

    private PlayerAnalytics summarizePlayers(InsightState state) {
        long now = System.currentTimeMillis();
        long sevenDaysAgo = now - 7L * 24L * 60L * 60L * 1000L;
        int newPlayers = 0;
        int returningPlayers = 0;
        int joins = 0;
        int leaves = 0;
        long totalSessionMs = 0L;
        int completedSessions = 0;
        List<PlayerActivity> topPlayers = new ArrayList<>();
        for (PlayerAggregate player : state.players().values()) {
            if (player.firstSeen() >= sevenDaysAgo) {
                newPlayers++;
            }
            if (player.joins() > 1 || (player.firstSeen() > 0 && player.firstSeen() < sevenDaysAgo)) {
                returningPlayers++;
            }
            joins += player.joins();
            leaves += player.leaves();
            totalSessionMs += player.totalSessionMs();
            completedSessions += player.completedSessions();
            topPlayers.add(new PlayerActivity(
                    player.name(),
                    player.joins(),
                    player.completedSessions(),
                    player.totalSessionMs(),
                    player.lastSeen()));
        }
        topPlayers.sort(Comparator
                .comparingLong(PlayerActivity::totalSessionMs)
                .thenComparingInt(PlayerActivity::joins)
                .reversed());
        if (topPlayers.size() > 5) {
            topPlayers = new ArrayList<>(topPlayers.subList(0, 5));
        }

        int peakHour = 0;
        int peakValue = 0;
        List<HourBucket> heatmap = new ArrayList<>();
        for (int hour = 0; hour < 24; hour++) {
            int value = state.hourBuckets()[hour];
            if (value > peakValue) {
                peakHour = hour;
                peakValue = value;
            }
            heatmap.add(new HourBucket(hour, value));
        }
        long avgSessionMs = completedSessions <= 0 ? 0L : totalSessionMs / completedSessions;
        return new PlayerAnalytics(
                state.players().size(),
                newPlayers,
                returningPlayers,
                joins,
                leaves,
                Math.max(0, leaves - joins),
                avgSessionMs,
                peakValue <= 0 ? "Unknown" : String.format(Locale.ROOT, "%02d:00", peakHour),
                topPlayers,
                heatmap);
    }

    private PerformanceProfile summarizePerformance(InsightState state) {
        List<PerformanceSample> samples = state.samples();
        if (samples.isEmpty()) {
            return PerformanceProfile.empty();
        }
        List<PerformanceSample> window = samples.size() > 120
                ? samples.subList(samples.size() - 120, samples.size())
                : samples;
        double avgTps = average(window.stream().map(PerformanceSample::tps).toList());
        double minTps = window.stream().mapToDouble(PerformanceSample::tps).filter(value -> value > 0.0d).min().orElse(0.0d);
        double avgMspt = average(window.stream().map(PerformanceSample::mspt).toList());
        double maxMspt = window.stream().mapToDouble(PerformanceSample::mspt).max().orElse(0.0d);
        double avgCpu = average(window.stream().map(PerformanceSample::cpu).toList());
        double avgRam = average(window.stream().map(PerformanceSample::ramPct).toList());
        PerformanceSample latest = samples.get(samples.size() - 1);
        String memoryTrend = memoryTrend(samples);
        List<String> warnings = new ArrayList<>();
        if (minTps > 0.0d && minTps < 18.0d) {
            warnings.add("TPS dipped below 18 in the retained window.");
        }
        if (maxMspt > 55.0d) {
            warnings.add("MSPT exceeded the 50 ms target.");
        }
        if (avgRam >= 85.0d || latest.ramPct() >= 90.0d) {
            warnings.add("Memory pressure is high.");
        }
        if ("Leak watch".equals(memoryTrend)) {
            warnings.add("RAM has climbed repeatedly across recent samples.");
        }
        if (avgCpu >= 90.0d) {
            warnings.add("CPU load is close to saturation.");
        }
        List<MetricPoint> recent = samples.stream()
                .skip(Math.max(0, samples.size() - 10))
                .map(sample -> new MetricPoint(
                        sample.timestamp(),
                        sample.tps(),
                        sample.mspt(),
                        sample.cpu(),
                        sample.ramPct(),
                        sample.diskUsedPct()))
                .toList();
        return new PerformanceProfile(
                samples.size(),
                avgTps,
                minTps,
                avgMspt,
                maxMspt,
                avgCpu,
                avgRam,
                latest.ramPct(),
                memoryTrend,
                warnings,
                recent);
    }

    private String memoryTrend(List<PerformanceSample> samples) {
        if (samples.size() < 6) {
            return "Learning";
        }
        List<PerformanceSample> recent = samples.subList(samples.size() - 6, samples.size());
        double first = recent.get(0).ramPct();
        double last = recent.get(recent.size() - 1).ramPct();
        int rising = 0;
        for (int i = 1; i < recent.size(); i++) {
            if (recent.get(i).ramPct() >= recent.get(i - 1).ramPct()) {
                rising++;
            }
        }
        if (rising >= 5 && last - first >= 8.0d) {
            return "Leak watch";
        }
        if (last >= 90.0d) {
            return "High";
        }
        return "Stable";
    }

    private double average(List<Double> values) {
        double sum = 0.0d;
        int count = 0;
        for (double value : values) {
            if (Double.isFinite(value) && value > 0.0d) {
                sum += value;
                count++;
            }
        }
        return count == 0 ? 0.0d : sum / count;
    }

    private void trim(InsightState state) {
        while (state.seenEvents().size() > MAX_EVENTS) {
            state.seenEvents().remove(0);
        }
        while (state.samples().size() > MAX_SAMPLES) {
            state.samples().remove(0);
        }
        Set<String> playerKeys = new HashSet<>();
        state.players().entrySet().removeIf(entry -> entry.getValue() == null || !playerKeys.add(entry.getKey()));
    }

    private List<String> tailLog(Path root, int maxLines) {
        Path latestLog = dash.pumpkin.PumpkinServer.consoleLog(root);
        Path screenLog = root.resolve("logs").resolve("neodash-screen.log");
        Path fallback = root.resolve("server.log");
        Path log = Files.isRegularFile(latestLog) ? latestLog : (Files.isRegularFile(screenLog) ? screenLog : fallback);
        if (!Files.isRegularFile(log)) {
            return List.of();
        }
        ArrayDeque<String> tail = new ArrayDeque<>();
        try (BufferedReader reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                tail.addLast(line);
                if (tail.size() > maxLines) {
                    tail.removeFirst();
                }
            }
        } catch (IOException ignored) {
        }
        return new ArrayList<>(tail);
    }

    private double diskUsedPercent(Path root) {
        if (root == null || !Files.exists(root)) {
            return 0.0d;
        }
        try {
            FileStore store = Files.getFileStore(root);
            long total = store.getTotalSpace();
            long free = store.getUsableSpace();
            if (total <= 0L) {
                return 0.0d;
            }
            return clamp((total - free) * 100.0d / total, 0.0d, 100.0d);
        } catch (IOException ignored) {
            return 0.0d;
        }
    }

    private static String normalizePlayer(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static double clamp(double value, double min, double max) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    public static String timeLabel(long millis) {
        if (millis <= 0L) {
            return "Unknown";
        }
        return HOUR_LABEL.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault()));
    }

    private record InsightState(
            Map<String, PlayerAggregate> players,
            List<String> seenEvents,
            int[] hourBuckets,
            List<PerformanceSample> samples) {

        private static InsightState empty() {
            return new InsightState(new LinkedHashMap<>(), new ArrayList<>(), new int[24], new ArrayList<>());
        }

        private InsightState sanitized() {
            int[] safeBuckets = new int[24];
            if (hourBuckets != null) {
                System.arraycopy(hourBuckets, 0, safeBuckets, 0, Math.min(24, hourBuckets.length));
            }
            return new InsightState(
                    new LinkedHashMap<>(players == null ? Map.of() : players),
                    new ArrayList<>(seenEvents == null ? List.of() : seenEvents),
                    safeBuckets,
                    new ArrayList<>(samples == null ? List.of() : samples));
        }
    }

    private record PlayerAggregate(
            String name,
            long firstSeen,
            long lastSeen,
            int joins,
            int leaves,
            long totalSessionMs,
            int completedSessions,
            long activeSessionStart) {

        private PlayerAggregate withJoin(String nextName, long timestamp) {
            long first = firstSeen <= 0L ? timestamp : Math.min(firstSeen, timestamp);
            return new PlayerAggregate(nextName, first, Math.max(lastSeen, timestamp),
                    joins + 1, leaves, totalSessionMs, completedSessions, timestamp);
        }

        private PlayerAggregate withLeave(String nextName, long timestamp) {
            long first = firstSeen <= 0L ? timestamp : firstSeen;
            long sessionMs = totalSessionMs;
            int sessions = completedSessions;
            if (activeSessionStart > 0L && timestamp > activeSessionStart) {
                sessionMs += timestamp - activeSessionStart;
                sessions++;
            }
            return new PlayerAggregate(nextName, first, Math.max(lastSeen, timestamp),
                    joins, leaves + 1, sessionMs, sessions, 0L);
        }
    }

    private record PerformanceSample(
            long timestamp,
            boolean online,
            double tps,
            double mspt,
            double cpu,
            double ramPct,
            double diskUsedPct) {
    }

    public record ServerInsights(PlayerAnalytics players, PerformanceProfile performance) {
        public ServerInsights {
            players = players == null ? PlayerAnalytics.empty() : players;
            performance = performance == null ? PerformanceProfile.empty() : performance;
        }

        public static ServerInsights empty() {
            return new ServerInsights(PlayerAnalytics.empty(), PerformanceProfile.empty());
        }
    }

    public record PlayerAnalytics(
            int uniquePlayers,
            int newPlayers,
            int returningPlayers,
            int joins,
            int leaves,
            int churn,
            long averageSessionMs,
            String peakHour,
            List<PlayerActivity> topPlayers,
            List<HourBucket> heatmap) {

        public PlayerAnalytics {
            peakHour = peakHour == null ? "Unknown" : peakHour;
            topPlayers = topPlayers == null ? List.of() : List.copyOf(topPlayers);
            heatmap = heatmap == null ? List.of() : List.copyOf(heatmap);
        }

        public static PlayerAnalytics empty() {
            return new PlayerAnalytics(0, 0, 0, 0, 0, 0, 0L, "Unknown", List.of(), List.of());
        }
    }

    public record PlayerActivity(
            String name,
            int joins,
            int completedSessions,
            long totalSessionMs,
            long lastSeen) {
        public PlayerActivity {
            name = name == null ? "" : name;
        }
    }

    public record HourBucket(int hour, int joins) {
    }

    public record PerformanceProfile(
            int sampleCount,
            double averageTps,
            double minTps,
            double averageMspt,
            double maxMspt,
            double averageCpu,
            double averageRamPct,
            double latestRamPct,
            String memoryTrend,
            List<String> warnings,
            List<MetricPoint> recent) {

        public PerformanceProfile {
            memoryTrend = memoryTrend == null ? "Learning" : memoryTrend;
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            recent = recent == null ? List.of() : List.copyOf(recent);
        }

        public static PerformanceProfile empty() {
            return new PerformanceProfile(0, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d,
                    "Learning", List.of(), List.of());
        }
    }

    public record MetricPoint(
            long timestamp,
            double tps,
            double mspt,
            double cpu,
            double ramPct,
            double diskUsedPct) {
    }
}
