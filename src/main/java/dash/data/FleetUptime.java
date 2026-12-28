package dash.data;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Availability history per server for the status page: one state per 5-minute bucket (up, down, maintenance, no data) for
 * the last 30 days in a ring of 2-bit values (about 2 KB per server on disk, {@code fleet_uptime.dat}). A bucket is
 * maintenance when any sample in it was an expected stop, else down when most samples were offline, else up. Minutes in
 * which NeoDash itself did not run stay "no data" (NeoDash cannot know). The percentage of a window is
 * up / (up + down); maintenance counts neither way. Thread-safe.
 */
public final class FleetUptime {
    public static final byte NONE = 0;
    public static final byte UP = 1;
    public static final byte DOWN = 2;
    public static final byte MAINTENANCE = 3;
    public static final long BUCKET_MS = 5L * 60_000L;
    public static final int BUCKETS_PER_DAY = 24 * 12;
    /** 30 days of 5-minute buckets. */
    public static final int CAPACITY = 30 * BUCKETS_PER_DAY;

    /** One calendar day (UTC) of one server: bucket counts by state. */
    public record Day(long startMillis, int up, int down, int maintenance) {
        public double percent() {
            return up + down == 0 ? -1.0 : Math.floor(up * 10000.0 / (up + down)) / 100.0;
        }

        public boolean maintenanceOnly() {
            return up + down == 0 && maintenance > 0;
        }
    }

    private static final class Ring {
        final byte[] slots = new byte[CAPACITY];
        long latest = Long.MIN_VALUE;
        long countBucket = Long.MIN_VALUE;
        int ups;
        int downs;
        boolean maint;

        void put(long bucket, byte state) {
            if (latest == Long.MIN_VALUE || bucket > latest) {
                if (latest != Long.MIN_VALUE) {
                    long skipped = Math.min(bucket - latest - 1, CAPACITY);
                    for (long i = 1; i <= skipped; i++) {
                        slots[slot(latest + i)] = NONE;
                    }
                }
                latest = bucket;
            } else if (bucket <= latest - CAPACITY) {
                return;
            }
            slots[slot(bucket)] = state;
        }

        byte at(long bucket) {
            if (latest == Long.MIN_VALUE || bucket > latest || bucket <= latest - CAPACITY) {
                return NONE;
            }
            return slots[slot(bucket)];
        }
    }

    private final Map<Long, Ring> rings = new HashMap<>();
    private final Path file;
    private int unsaved;

    public FleetUptime(Path dataRoot) {
        this.file = dataRoot == null ? null : dataRoot.resolve("fleet_uptime.dat");
        load();
    }

    public static long bucketOf(long millis) {
        return Math.floorDiv(millis, BUCKET_MS);
    }

    /** One probe result: {@code online}, or offline while a stop was expected ({@code maintenance}). */
    public synchronized void record(long serverId, long at, boolean online, boolean maintenance) {
        Ring r = rings.computeIfAbsent(serverId, id -> new Ring());
        long bucket = bucketOf(at);
        if (bucket < r.countBucket) {
            return; // the clock went back: ignore instead of rewriting history
        }
        if (bucket != r.countBucket) {
            r.countBucket = bucket;
            r.ups = 0;
            r.downs = 0;
            r.maint = false;
        }
        if (online) {
            r.ups++;
        } else if (maintenance) {
            r.maint = true;
        } else {
            r.downs++;
        }
        byte state = r.maint ? MAINTENANCE : r.downs > r.ups ? DOWN : r.ups > 0 ? UP : DOWN;
        r.put(bucket, state);
        if (++unsaved >= 40) {
            save();
        }
    }

    public synchronized byte stateAt(long serverId, long bucket) {
        Ring r = rings.get(serverId);
        return r == null ? NONE : r.at(bucket);
    }

    /** Availability over the last {@code buckets} buckets up to {@code now}; -1 without data. */
    public synchronized double percent(long serverId, long now, int buckets) {
        Ring r = rings.get(serverId);
        if (r == null) {
            return -1.0;
        }
        long last = bucketOf(now);
        long up = 0;
        long down = 0;
        for (int i = 0; i < Math.min(buckets, CAPACITY); i++) {
            byte s = r.at(last - i);
            if (s == UP) {
                up++;
            } else if (s == DOWN) {
                down++;
            }
        }
        return up + down == 0 ? -1.0 : Math.floor(up * 10000.0 / (up + down)) / 100.0;
    }

    /** The last {@code days} calendar days (UTC) up to {@code now}, oldest first; the last one is today so far. */
    public synchronized List<Day> days(long serverId, long now, int days) {
        Ring r = rings.get(serverId);
        List<Day> out = new ArrayList<>();
        long todayStart = Math.floorDiv(now, 86_400_000L) * 86_400_000L;
        long nowBucket = bucketOf(now);
        for (int d = days - 1; d >= 0; d--) {
            long start = todayStart - d * 86_400_000L;
            int up = 0;
            int down = 0;
            int maint = 0;
            if (r != null) {
                long first = bucketOf(start);
                long end = Math.min(first + BUCKETS_PER_DAY - 1, nowBucket);
                for (long b = first; b <= end; b++) {
                    byte s = r.at(b);
                    if (s == UP) {
                        up++;
                    } else if (s == DOWN) {
                        down++;
                    } else if (s == MAINTENANCE) {
                        maint++;
                    }
                }
            }
            out.add(new Day(start, up, down, maint));
        }
        return out;
    }

    public synchronized void forget(Collection<Long> keepIds) {
        rings.keySet().removeIf(id -> !keepIds.contains(id));
    }

    // ------------------------------------------------------------------ persistence

    public synchronized String serialize() {
        StringBuilder b = new StringBuilder("v1\n");
        for (Map.Entry<Long, Ring> e : rings.entrySet()) {
            Ring r = e.getValue();
            if (r.latest == Long.MIN_VALUE) {
                continue;
            }
            byte[] packed = new byte[(CAPACITY + 3) / 4];
            for (int i = 0; i < CAPACITY; i++) {
                packed[i / 4] |= (byte) ((r.slots[i] & 3) << ((i % 4) * 2));
            }
            b.append(e.getKey()).append(',').append(r.latest).append(',').append(Base64.getEncoder().encodeToString(packed)).append('\n');
        }
        return b.toString();
    }

    synchronized void parse(String text) {
        rings.clear();
        if (text == null) {
            return;
        }
        String[] lines = text.split("\n");
        if (lines.length == 0 || !"v1".equals(lines[0].trim())) {
            return;
        }
        for (int l = 1; l < lines.length && rings.size() < 10_000; l++) {
            String[] p = lines[l].trim().split(",");
            if (p.length != 3) {
                continue;
            }
            try {
                long id = Long.parseLong(p[0]);
                long latest = Long.parseLong(p[1]);
                byte[] packed = Base64.getDecoder().decode(p[2]);
                if (packed.length != (CAPACITY + 3) / 4) {
                    continue;
                }
                Ring r = new Ring();
                for (int i = 0; i < CAPACITY; i++) {
                    r.slots[i] = (byte) ((packed[i / 4] >> ((i % 4) * 2)) & 3);
                }
                r.latest = latest;
                rings.put(id, r);
            } catch (RuntimeException ignored) {
                // skip a damaged line
            }
        }
    }

    public synchronized void save() {
        unsaved = 0;
        if (file == null) {
            return;
        }
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, serialize(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // history is a convenience; a failed write only loses status bars
        }
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            if (Files.size(file) < 64L * 1024L * 1024L) {
                parse(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ignored) {
            // start empty
        }
    }

    private static int slot(long bucket) {
        return (int) Math.floorMod(bucket, (long) CAPACITY);
    }
}
