package dash.data;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Seven days of fleet metrics (TPS, CPU, RAM, players) per server, sampled every 30 seconds by NeoDash itself so the
 * Graphs page shows real history right away instead of only what a browser tab happened to see.
 */
public final class FleetHistory {

    public record Sample(long at, float tps, float cpu, int ramMb, int players) {
    }

    public static final long KEEP_MS = 7L * 24L * 60L * 60L * 1000L;
    private final Map<Long, ArrayDeque<Sample>> samples = new ConcurrentHashMap<>();
    private final Path file;
    private int unsaved;

    public FleetHistory(Path dataRoot) {
        this.file = dataRoot == null ? null : dataRoot.resolve("fleet_history.csv");
        load();
    }

    public synchronized void record(long serverId, Sample sample) {
        ArrayDeque<Sample> list = samples.computeIfAbsent(serverId, id -> new ArrayDeque<>());
        list.addLast(sample);
        long cutoff = sample.at() - KEEP_MS;
        while (!list.isEmpty() && list.peekFirst().at() < cutoff) {
            list.removeFirst();
        }
        if (++unsaved >= 20) {
            save();
        }
    }

    /** Samples for one server inside [since, now], averaged into at most {@code maxPoints} buckets. */
    public synchronized List<Sample> series(long serverId, long since, int maxPoints) {
        ArrayDeque<Sample> list = samples.get(serverId);
        List<Sample> in = new ArrayList<>();
        if (list != null) {
            for (Sample s : list) {
                if (s.at() >= since) in.add(s);
            }
        }
        if (in.size() <= maxPoints) return in;
        List<Sample> out = new ArrayList<>(maxPoints);
        double per = in.size() / (double) maxPoints;
        for (int b = 0; b < maxPoints; b++) {
            int from = (int) Math.floor(b * per), to = Math.min(in.size(), (int) Math.floor((b + 1) * per));
            if (to <= from) continue;
            double tps = 0, cpu = 0, ram = 0, players = 0;
            for (int i = from; i < to; i++) {
                Sample s = in.get(i);
                tps += s.tps();
                cpu += s.cpu();
                ram += s.ramMb();
                players += s.players();
            }
            int n = to - from;
            out.add(new Sample(in.get(to - 1).at(), (float) (tps / n), (float) (cpu / n), (int) Math.round(ram / n), (int) Math.round(players / n)));
        }
        return out;
    }

    public synchronized void forget(Collection<Long> keepIds) {
        samples.keySet().removeIf(id -> !keepIds.contains(id));
    }

    public synchronized void save() {
        unsaved = 0;
        if (file == null) return;
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (BufferedWriter out = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                for (Map.Entry<Long, ArrayDeque<Sample>> e : samples.entrySet()) {
                    for (Sample s : e.getValue()) {
                        out.write(e.getKey() + "," + s.at() + "," + String.format(Locale.ROOT, "%.2f,%.2f", s.tps(), s.cpu()) + "," + s.ramMb() + "," + s.players());
                        out.newLine();
                    }
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // history is a convenience; a failed write only loses graph points
        }
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) return;
        long cutoff = System.currentTimeMillis() - KEEP_MS;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] p = line.split(",");
                if (p.length != 6) continue;
                try {
                    long at = Long.parseLong(p[1]);
                    if (at < cutoff) continue;
                    samples.computeIfAbsent(Long.parseLong(p[0]), id -> new ArrayDeque<>())
                            .addLast(new Sample(at, Float.parseFloat(p[2]), Float.parseFloat(p[3]), Integer.parseInt(p[4]), Integer.parseInt(p[5])));
                } catch (NumberFormatException ignored) {
                    // skip a damaged line
                }
            }
        } catch (IOException ignored) {
            // start empty
        }
    }
}
