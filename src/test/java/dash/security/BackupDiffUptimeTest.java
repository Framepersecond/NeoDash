package dash.security;

import dash.backupdiff.BackupDiff;
import dash.backupdiff.BackupDiffUi;
import dash.data.FleetUptime;
import dash.web.UptimeStrip;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * NeoDash: rollback preview (BackupDiff against a server folder with the .neodash folder protected) and the per-server
 * 5-minute uptime history with its 30-day strip.
 */
public final class BackupDiffUptimeTest {
    private static final String S = "BackupDiffUptimeTest";

    private BackupDiffUptimeTest() {
    }

    public static void main(String[] args) throws Exception {
        run();
    }

    private static void ok(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(S + ": " + message);
        }
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("neodash-backup-diff");
        try {
            diff(root);
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        uptime();
        System.out.println("BackupDiffUptimeTest: all checks passed");
    }

    private static void diff(Path root) throws Exception {
        write(root.resolve("server.properties"), "a=1");
        write(root.resolve("world/level.dat"), "XXXX");
        write(root.resolve("world/extra.dat"), "new");
        write(root.resolve("world/session.lock"), "l");
        write(root.resolve(".neodash/meta.txt"), "secret");
        Path zip = root.resolve(".neodash/backups/maintenance-1.zip");
        Files.createDirectories(zip.getParent());
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            entry(out, "neodash-backup.txt", "manifest");
            entry(out, "server.properties", "a=2");
            entry(out, "world/level.dat", "YYYY");
            entry(out, "world/old.dat", "gone");
            entry(out, ".neodash/meta.txt", "old");
            entry(out, "../../etc/passwd", "x");
        }
        Path neo = root.resolve(".neodash").toAbsolutePath().normalize();
        BackupDiff.Result r = BackupDiff.compute(zip, root, p -> p.startsWith(neo), BackupDiff.Budget.defaults(), null);
        ok(r.ok() && !r.partial(), "complete: " + r.error());
        ok(r.added() == 1 && r.changed() == 2 && r.removed() == 1 && r.unchanged() == 0, "counts " + BackupDiff.json(r));
        ok(r.protectedSkipped() == 1 && r.unsafeSkipped() == 1 && r.entries() == 5, "guards");
        String page = BackupDiffUi.body(r, "/maintenance?id=1", "Back");
        ok(page.contains("world/old.dat") && !page.contains("meta.txt") && !page.contains("passwd"), "page lists only safe paths");
        AtomicLong t = new AtomicLong();
        BackupDiff.Result slow = BackupDiff.compute(zip, root, p -> p.startsWith(neo), new BackupDiff.Budget(500L, 1L << 30, 100, 100, 5),
                () -> t.addAndGet(1_000L));
        ok(slow.partial() && "time".equals(slow.partialReason()), "time budget -> partial");
    }

    private static void uptime() throws Exception {
        long day = 86_400_000L;
        long d0 = 20_000L * day;
        FleetUptime u = new FleetUptime(null);
        long now = d0 + day + 12 * 3_600_000L; // noon of the second day
        for (long at = d0; at <= now; at += 30_000L) {
            boolean down = at >= d0 + 3_600_000L && at < d0 + 2 * 3_600_000L; // one hour down on day one
            boolean maint = at >= d0 + day && at < d0 + day + 1_800_000L;   // 30 min expected stop on day two
            u.record(7L, at, !down && !maint, maint);
        }
        List<FleetUptime.Day> days = u.days(7L, now, 30);
        ok(days.size() == 30, "30 days");
        FleetUptime.Day one = days.get(28);
        ok(one.down() == 12 && one.up() == 288 - 12 && one.maintenance() == 0, "day one buckets: " + one);
        FleetUptime.Day two = days.get(29);
        ok(two.maintenance() == 6 && two.down() == 0 && two.up() == 12 * 12 - 6 + 1, "day two buckets: " + two);
        ok(two.percent() == 100.0 && days.get(0).percent() == -1.0, "maintenance counts neither way");
        double all = u.percent(7L, now, FleetUptime.CAPACITY);
        ok(all > 97.0 && all < 99.0, "30-day percent: " + all);
        // a single failed probe inside an otherwise good bucket does not mark the bucket down
        FleetUptime blip = new FleetUptime(null);
        long b0 = FleetUptime.BUCKET_MS * 1000;
        for (int i = 0; i < 10; i++) {
            blip.record(1L, b0 + i * 30_000L, i != 3, false);
        }
        ok(blip.stateAt(1L, FleetUptime.bucketOf(b0)) == FleetUptime.UP, "majority decides a bucket");
        // persistence round trip and bounded size
        FleetUptime back = new FleetUptime(null);
        String text = u.serialize();
        ok(text.length() < 4_000, "about 3 KB per server: " + text.length());
        java.lang.reflect.Method parse = FleetUptime.class.getDeclaredMethod("parse", String.class);
        parse.setAccessible(true);
        parse.invoke(back, text);
        ok(back.days(7L, now, 30).equals(days), "round trip");
        parse.invoke(back, "garbage");
        ok(back.days(7L, now, 1).get(0).percent() == -1.0, "garbage = empty");
        u.forget(List.of(8L));
        ok(u.percent(7L, now, 10) == -1.0, "forgotten server");
        // strip
        List<UptimeStrip.Bar> bars = UptimeStrip.bars(days, List.of(new long[] {d0 + 3_600_000L, d0 + 2 * 3_600_000L}, new long[] {d0 + day + 5, 0}), now);
        ok(bars.get(28).incidents() == 1 && bars.get(29).incidents() == 1 && bars.get(27).incidents() == 0, "incident counts");
        String pub = UptimeStrip.strip(bars, all, false);
        ok(pub.contains("Last 30 days") && pub.contains("1 incident") && !pub.contains("min down"), "public strip: " + pub);
        ok(UptimeStrip.strip(bars, all, true).contains("60 min down") && UptimeStrip.strip(bars, all, true).contains("30 min maintenance"), "staff strip");
        ok(!UptimeStrip.strip(UptimeStrip.bars(days, null, now), all, false).contains("incident"), "no counts without a list");
        ok(UptimeStrip.html(null, 7L, null, now, false).isEmpty() && UptimeStrip.html(new FleetUptime(null), 7L, null, now, false).isEmpty(), "no data, no strip");
    }

    private static void entry(ZipOutputStream out, String name, String text) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }
}
