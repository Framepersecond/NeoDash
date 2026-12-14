package dash.web;

import dash.data.FleetUptime;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The 30-day uptime strip of one server (one bar per UTC day, coloured by availability, tooltip with percentage and
 * incidents, overall 30-day percentage) for the public {@code /status} page and the staff status card. The history comes
 * from {@link FleetUptime}, installed once by the web server through {@link Holder}.
 */
public final class UptimeStrip {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT).withZone(ZoneOffset.UTC);

    private UptimeStrip() {
    }

    /** The running history (null in tests or before start). */
    public static final class Holder {
        private static volatile FleetUptime current;

        private Holder() {
        }

        public static void install(FleetUptime uptime) {
            current = uptime;
        }

        public static FleetUptime current() {
            return current;
        }
    }

    /** A bar: percent -1 without data; incidents -1 when not shown. */
    public record Bar(long dayStartMillis, double percent, int downBuckets, int maintenanceBuckets, int incidents) {
        boolean maintenanceOnly() {
            return percent < 0 && maintenanceBuckets > 0;
        }
    }

    /** Bars from days; {@code incidents} are [start, end] pairs (end 0 = still open) the viewer may see, null hides counts. */
    public static List<Bar> bars(List<FleetUptime.Day> days, List<long[]> incidents, long now) {
        List<Bar> out = new ArrayList<>();
        for (FleetUptime.Day d : days) {
            long start = d.startMillis();
            long end = start + 86_400_000L;
            int count = -1;
            if (incidents != null) {
                count = 0;
                for (long[] i : incidents) {
                    long to = i[1] > 0 ? i[1] : now;
                    if (i[0] < end && to >= start) {
                        count++;
                    }
                }
            }
            out.add(new Bar(start, d.percent(), d.down(), d.maintenance(), count));
        }
        return out;
    }

    /** The strip for one server, or an empty string when there is no history yet. {@code detail} adds down/maintenance time. */
    public static String html(FleetUptime uptime, long serverId, List<long[]> incidents, long now, boolean detail) {
        if (uptime == null || serverId <= 0) {
            return "";
        }
        List<Bar> bars = bars(uptime.days(serverId, now, 30), incidents, now);
        if (bars.stream().noneMatch(b -> b.percent() >= 0 || b.maintenanceBuckets() > 0)) {
            return "";
        }
        return strip(bars, uptime.percent(serverId, now, FleetUptime.CAPACITY), detail);
    }

    public static String strip(List<Bar> bars, double overall, boolean detail) {
        String total = overall < 0 ? "no data yet" : String.format(Locale.ROOT, "%.2f%%", overall);
        StringBuilder b = new StringBuilder("<div class='dash-uptime-strip'><div style='display:flex;gap:8px;align-items:baseline;margin-bottom:6px'>")
                .append("<span style='font-size:13px;opacity:.75;flex:1'>Last 30 days</span><b style='font-size:13px'>").append(M3.esc(total))
                .append("</b><span style='font-size:12px;opacity:.75'>uptime</span></div><div role='img' aria-label='")
                .append(M3.esc("Uptime 30 days: " + total)).append("' style='display:flex;gap:3px;align-items:flex-end;height:40px'>");
        for (Bar bar : bars) {
            double v = bar.percent();
            String color = bar.maintenanceOnly() ? "#3b7bd4" : v < 0 ? "rgba(128,128,128,.35)" : v >= 99.0 ? "#2e9e5b" : v >= 95.0 ? "#d9a21b" : "#cf4a3d";
            int height = v < 0 ? (bar.maintenanceOnly() ? 40 : 10) : Math.max(10, (int) Math.round(v * 0.4));
            StringBuilder tip = new StringBuilder(DAY.format(Instant.ofEpochMilli(bar.dayStartMillis()))).append(": ")
                    .append(v < 0 ? (bar.maintenanceOnly() ? "maintenance" : "no data") : String.format(Locale.ROOT, "%.2f%%", v));
            if (bar.incidents() >= 0) {
                tip.append(", ").append(bar.incidents()).append(bar.incidents() == 1 ? " incident" : " incidents");
            }
            if (detail) {
                if (bar.downBuckets() > 0) {
                    tip.append(", ").append(bar.downBuckets() * 5).append(" min down");
                }
                if (bar.maintenanceBuckets() > 0) {
                    tip.append(", ").append(bar.maintenanceBuckets() * 5).append(" min maintenance");
                }
            } else if (bar.maintenanceBuckets() > 0 && v >= 0) {
                tip.append(", maintenance");
            }
            b.append("<div title='").append(M3.esc(tip.toString())).append("' style='flex:1;height:").append(height)
                    .append("px;border-radius:3px;background:").append(color).append("'></div>");
        }
        return b.append("</div><div style='display:flex;justify-content:space-between;font-size:11px;opacity:.75;margin-top:4px'>")
                .append("<span>30 days ago</span><span>Today</span></div></div>").toString();
    }
}
