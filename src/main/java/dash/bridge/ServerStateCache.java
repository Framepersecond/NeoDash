package dash.bridge;

import dash.data.DatabaseManager;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight per-server state cache used by page headers.
 */
public final class ServerStateCache {

    private static final long REFRESH_TTL_MS = 3000L;
    private static final Map<Long, CachedEntry> CACHE = new ConcurrentHashMap<>();
    private static final Map<Long, CompletableFuture<Void>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final BridgeApiClient BRIDGE_CLIENT = new BridgeApiClient();

    private ServerStateCache() {
    }

    /** True once a real answer (or a definite failure) for this server is cached. */
    public static boolean isWarm(long serverId) {
        return CACHE.containsKey(serverId);
    }

    public static ServerStateSnapshot getSnapshot(long serverId, DatabaseManager.ServerRecord server) {
        if (serverId <= 0 || server == null) {
            return ServerStateSnapshot.offline();
        }

        long now = System.currentTimeMillis();
        CachedEntry cached = CACHE.get(serverId);
        if (cached == null) {
            ServerStateSnapshot fallback = ServerStateSnapshot.offline();
            CACHE.putIfAbsent(serverId, new CachedEntry(fallback, 0L));
            triggerRefreshIfNeeded(serverId, server, now);
            return fallback;
        }

        if ((now - cached.timestampMs()) >= REFRESH_TTL_MS) {
            triggerRefreshIfNeeded(serverId, server, now);
        }
        return cached.snapshot();
    }

    public static ServerStateSnapshot getSnapshotBlocking(long serverId, DatabaseManager.ServerRecord server,
            long waitTimeoutMs) {
        ServerStateSnapshot initial = getSnapshot(serverId, server);
        CompletableFuture<Void> refresh = IN_FLIGHT.get(serverId);
        if (refresh == null) {
            return initial;
        }
        long timeout = Math.max(1L, waitTimeoutMs);
        try {
            refresh.get(timeout, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            return initial;
        }
        CachedEntry updated = CACHE.get(serverId);
        return updated == null ? initial : updated.snapshot();
    }

    private static void triggerRefreshIfNeeded(long serverId, DatabaseManager.ServerRecord server, long ignoredNow) {
        IN_FLIGHT.compute(serverId, (id, running) -> {
            if (running != null && !running.isDone()) {
                return running;
            }

            return fetchSnapshotAsync(server)
                    .exceptionally(ex -> ServerStateSnapshot.offline())
                    .thenAccept(snapshot -> CACHE.put(id, new CachedEntry(snapshot, System.currentTimeMillis())))
                    .whenComplete((unused, ex) -> IN_FLIGHT.remove(id));
        });
    }

    private static CompletableFuture<ServerStateSnapshot> fetchSnapshotAsync(DatabaseManager.ServerRecord server) {
        return BRIDGE_CLIENT.fetchHealth(server)
                .thenCombine(BRIDGE_CLIENT.fetchStats(server), ServerStateCache::mergeSnapshots)
                .exceptionally(ex -> ServerStateSnapshot.offline())
                .thenApplyAsync(snapshot -> snapshot.online() || !gamePortOpen(server.ipAddress(), server.port())
                        ? snapshot : snapshot.withoutPanel());
    }

    /** A server without a (working) web panel still runs when players can connect to it. */
    static boolean gamePortOpen(String address, int port) {
        if (port <= 0 || port > 65535) return false;
        String host = address == null || address.isBlank() || "0.0.0.0".equals(address.trim()) || "::".equals(address.trim())
                ? "127.0.0.1" : address.trim();
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), 800);
            return true;
        } catch (java.io.IOException | RuntimeException closed) {
            return false;
        }
    }

    private static ServerStateSnapshot mergeSnapshots(
            BridgeApiClient.HealthSnapshot health,
            BridgeApiClient.StatsSnapshot stats) {
        boolean healthOnline = health != null && health.online();
        boolean online = healthOnline || (stats != null && stats.hasServerData());
        String status = health == null || health.status() == null || health.status().isBlank()
                ? (online ? "online" : "offline")
                : health.status();
        if (online && "offline".equalsIgnoreCase(status)) {
            status = "online";
        }
        if (stats == BridgeApiClient.StatsSnapshot.UNAUTHORIZED) {
            status = "auth-failed";
        }
        String uptime = online
                ? (!healthOnline || health.uptime() == null || health.uptime().isBlank() ? "--" : health.uptime())
                : "Offline";

        return new ServerStateSnapshot(
                online,
                online,
                status,
                stats == null ? 0.0d : stats.tps(),
                stats == null ? 0.0d : stats.cpuUsage(),
                stats == null ? 0 : stats.ramUsedMb(),
                stats == null ? 0 : stats.ramMaxMb(),
                uptime,
                stats == null ? "" : stats.dashVersion());
    }

    private record CachedEntry(ServerStateSnapshot snapshot, long timestampMs) {
    }

    /** {@code online}: the web panel answers. {@code running}: the server itself is up, with or without a panel. */
    public record ServerStateSnapshot(
            boolean online,
            boolean running,
            String status,
            double tps,
            double cpuUsage,
            int ramUsedMb,
            int ramMaxMb,
            String uptime,
            String dashVersion) {

        public static ServerStateSnapshot offline() {
            return new ServerStateSnapshot(false, false, "offline", 0.0d, 0.0d, 0, 0, "Offline", "");
        }

        ServerStateSnapshot withoutPanel() {
            return new ServerStateSnapshot(false, true, status, tps, cpuUsage, ramUsedMb, ramMaxMb, uptime, dashVersion);
        }
    }
}
