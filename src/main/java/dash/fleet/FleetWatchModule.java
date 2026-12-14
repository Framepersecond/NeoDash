package dash.fleet;

import dash.feature.FeatureHost;
import dash.feature.FeatureModule;
import dash.feature.FeatureRequest;
import dash.feature.FeatureResponse;
import dash.fleet.FleetWatchModels.Entry;
import dash.fleet.FleetWatchModels.Exposure;
import dash.fleet.FleetWatchModels.HistoryEvent;
import dash.fleet.FleetWatchModels.Rating;
import dash.fleet.FleetWatchModels.ServerPoll;
import dash.fleet.FleetWatchModels.Warning;
import dash.mcp.McpJson;
import dash.web.M3;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;

/**
 * "Fleet warnings" (A3): a plugin or mod has a problem on one server, NeoDash checks every other server that runs the
 * same artifact and warns in advance. Read-only towards the servers: the page, the JSON endpoint and the MCP tool show
 * warnings with evidence and a recommended action as text; the only things a person can change here are snoozes, the
 * on-demand check and (main admin) the settings. Rights: viewing needs {@value #READ}, snoozing and "check now" need
 * {@value #WRITE}, settings are for the main admin.
 */
public final class FleetWatchModule implements FeatureModule {
    public static final String ID = "fleet-warnings";
    public static final String READ = "dash.web.stats.read";
    public static final String WRITE = "dash.web.fleet.write";
    public static final String PAGE = "/fleet-warnings";

    public static final String KEY_ENABLED = "features.fleet-warnings.enabled";
    public static final String KEY_NOTIFY = "features.fleet-warnings.notify";
    public static final String KEY_INTERVAL = "features.fleet-warnings.interval-sec";
    public static final String KEY_SNOOZE = "features.fleet-warnings.snooze-hours";
    public static final String KEY_BUDGET = "features.fleet-warnings.max-per-cycle";

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final LongSupplier clock;
    private volatile FeatureHost host;

    public FleetWatchModule() {
        this(System::currentTimeMillis);
    }

    public FleetWatchModule(LongSupplier clock) {
        this.clock = clock;
    }

    /** Settings from any key/value source (the daemon's global settings, a test map). Defaults: on, notifications off. */
    public static FleetWatchService.Settings settingsFrom(Function<String, String> read) {
        return new FleetWatchService.Settings(!"false".equalsIgnoreCase(trim(read.apply(KEY_ENABLED))),
                "true".equalsIgnoreCase(trim(read.apply(KEY_NOTIFY))),
                1000L * parse(read.apply(KEY_INTERVAL), 300), 3_600_000L * parse(read.apply(KEY_SNOOZE), 24),
                (int) parse(read.apply(KEY_BUDGET), 20));
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static long parse(String s, long fallback) {
        try {
            return Long.parseLong(trim(s));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Fleet warnings";
    }

    @Override
    public void onEnable(FeatureHost host) {
        this.host = host;
    }

    @Override
    public List<Route> routes() {
        return List.of(
                Route.get(PAGE, READ, this::page),
                Route.post(PAGE + "/snooze", WRITE, this::snooze),
                Route.post(PAGE + "/refresh", WRITE, this::refresh),
                Route.post(PAGE + "/settings", WRITE, this::settings).adminOnly());
    }

    @Override
    public List<ApiEndpoint> apiEndpoints() {
        return List.of(ApiEndpoint.get("", READ, this::api));
    }

    @Override
    public List<NavItem> navItems() {
        return List.of(NavItem.of("Fleet warnings", PAGE, "crisis_alert", READ).inGroup("Insight").withBadge(() -> {
            FleetWatchService s = FleetWatchAccess.Holder.service();
            return s == null || !s.settings().enabled() ? 0 : s.viewAll().open(clock.getAsLong());
        }));
    }

    @Override
    public List<BackgroundJob> backgroundJobs() {
        return List.of(new BackgroundJob("fleet-warnings-poll", 20_000L, 30_000L, h -> {
            FleetWatchService s = FleetWatchAccess.Holder.service();
            if (s != null) {
                s.tick();
            }
        }));
    }

    @Override
    public List<String> translations() {
        return TEXTS;
    }

    // ------------------------------------------------------------------ helpers

    private static LongPredicate visible(String user, boolean mainAdmin) {
        FleetWatchAccess access = FleetWatchAccess.Holder.access();
        if (access == null) {
            return id -> mainAdmin;
        }
        return access.visibleTo(user);
    }

    static String idOf(String key) {
        return Integer.toHexString(key.hashCode());
    }

    private static FeatureResponse back(String code, boolean error, String anchor) {
        return FeatureResponse.redirect(PAGE + "?m=" + code + (error ? "&e=1" : "") + (anchor == null ? "" : "&w=" + anchor));
    }

    // ------------------------------------------------------------------ actions

    private FeatureResponse snooze(FeatureRequest r) {
        FleetWatchService s = FleetWatchAccess.Holder.service();
        if (s == null) {
            return back("unavailable", true, null);
        }
        String want = r.form("id") == null ? "" : r.form("id").trim();
        FleetWatchService.View view = s.view(visible(r.user(), r.isMainAdmin()));
        Warning target = null;
        for (Entry e : view.entries()) {
            if (idOf(e.warning().key()).equals(want)) {
                target = e.warning();
            }
        }
        if (target == null) {
            return back("unknown", true, null);
        }
        if ("1".equals(r.form("clear"))) {
            s.unsnooze(target.key());
            host.audit("FLEET_WARNING_UNSNOOZED", "problem=" + target.problemId() + " artifact=" + target.artifact(), r.user(), r.clientIp());
            return back("unsnoozed", false, want);
        }
        long hours = parse(r.form("hours"), 0);
        if (hours != 1 && hours != 24 && hours != 168) {
            hours = s.settings().snoozeMillis() / 3_600_000L;
        }
        s.snooze(target.key(), hours * 3_600_000L, r.user());
        host.audit("FLEET_WARNING_SNOOZED", "problem=" + target.problemId() + " artifact=" + target.artifact() + " hours=" + hours,
                r.user(), r.clientIp());
        return back("snoozed", false, null);
    }

    private FeatureResponse refresh(FeatureRequest r) {
        FleetWatchService s = FleetWatchAccess.Holder.service();
        if (s == null || !s.settings().enabled()) {
            return back("off", true, null);
        }
        boolean ran = s.refreshNow();
        host.audit("FLEET_WARNING_CHECK", "on demand ran=" + ran, r.user(), r.clientIp());
        return back(ran ? "refreshed" : "wait", !ran, null);
    }

    private FeatureResponse settings(FeatureRequest r) {
        long interval = parse(r.form("interval"), -1);
        long snooze = parse(r.form("snooze_hours"), -1);
        long budget = parse(r.form("budget"), -1);
        if (interval < 60 || interval > 86_400 || snooze < 1 || snooze > 720 || budget < 1 || budget > 200) {
            return back("badsettings", true, null);
        }
        host.configSet(KEY_ENABLED, "1".equals(r.form("enabled")));
        host.configSet(KEY_NOTIFY, "1".equals(r.form("notify")));
        host.configSet(KEY_INTERVAL, interval);
        host.configSet(KEY_SNOOZE, snooze);
        host.configSet(KEY_BUDGET, budget);
        host.audit("FLEET_WARNING_SETTINGS", "enabled=" + "1".equals(r.form("enabled")) + " notify=" + "1".equals(r.form("notify"))
                + " interval=" + interval + " snooze_hours=" + snooze + " budget=" + budget, r.user(), r.clientIp());
        FleetWatchService s = FleetWatchAccess.Holder.service();
        if (s != null) {
            s.reevaluate();
        }
        return back("saved", false, null);
    }

    // ------------------------------------------------------------------ JSON (API endpoint and MCP tool)

    private FeatureResponse api(FeatureRequest r) {
        FleetWatchService s = FleetWatchAccess.Holder.service();
        if (s == null) {
            return FeatureResponse.json("{\"ok\":false,\"error\":\"unavailable\"}");
        }
        return FeatureResponse.json(McpJson.write(toJson(s.view(visible(r.user(), r.isMainAdmin())), clock.getAsLong())));
    }

    /** The JSON shape shared by the API endpoint and the MCP tool {@code fleet_warnings}. */
    public static Map<String, Object> toJson(FleetWatchService.View view, long now) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", view.enabled());
        out.put("lastCheckedAt", view.lastCycleAt());
        List<Object> list = new ArrayList<>();
        for (Entry e : view.entries()) {
            Warning w = e.warning();
            List<Object> ex = new ArrayList<>();
            for (Exposure x : w.exposures()) {
                ex.add(McpJson.obj("server", x.serverId(), "name", x.serverName(), "rating", x.rating().name(),
                        "version", x.targetVersion(), "sameJar", x.sameJar(), "problemActiveThere", x.problemActive(),
                        "problemSeenBefore", x.problemSeenBefore(), "stale", x.stale(), "reason", x.reason()));
            }
            list.add(McpJson.obj("id", idOf(w.key()), "problemId", w.problemId(), "title", w.title(), "artifact", w.artifact(),
                    "version", w.artifactVersion(), "sourceServer", w.sourceServerId(), "sourceName", w.sourceServerName(),
                    "severity", w.severity(), "level", w.level().name(), "firstSeen", e.firstSeen(), "lastSeen", e.lastSeen(),
                    "snoozedUntil", e.snoozedUntil(), "snoozed", e.snoozed(now), "exposures", ex,
                    "unchecked", new ArrayList<Object>(w.unchecked()), "evidence", new ArrayList<Object>(w.evidence()),
                    "recommendation", w.recommendation()));
        }
        out.put("warnings", list);
        List<Object> hist = new ArrayList<>();
        for (HistoryEvent h : view.history()) {
            hist.add(McpJson.obj("at", h.at(), "kind", h.kind(), "artifact", h.artifact(), "title", h.title(),
                    "server", h.sourceServerId(), "serverName", h.sourceServerName(), "level", h.level(), "note", h.note()));
        }
        out.put("history", hist);
        return out;
    }

    // ------------------------------------------------------------------ page

    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("unavailable", "Fleet warnings are not available right now."),
            Map.entry("unknown", "That warning is not open any more."),
            Map.entry("snoozed", "Snoozed. It comes back when the snooze ends and the problem is still there."),
            Map.entry("unsnoozed", "The snooze was removed."),
            Map.entry("off", "Fleet warnings are switched off."),
            Map.entry("refreshed", "The servers were checked."),
            Map.entry("wait", "A check ran a moment ago. Wait a few seconds and try again."),
            Map.entry("saved", "Settings saved."),
            Map.entry("badsettings", "Invalid settings. Nothing was changed."));

    private FeatureResponse page(FeatureRequest r) {
        FleetWatchService s = FleetWatchAccess.Holder.service();
        StringBuilder html = new StringBuilder("<div style=\"display:flex;flex-direction:column;gap:16px\">");
        String code = r.query("m");
        if (code != null && MESSAGES.containsKey(code)) {
            boolean err = r.query("e") != null;
            html.append(M3.banner(err ? "error" : "check_circle", M3.esc(MESSAGES.get(code)), err ? "err" : "ok"));
        }
        if (s == null) {
            html.append(M3.banner("info", "Fleet warnings are not available right now.", "info"));
            return FeatureResponse.page("Fleet warnings", html.append("</div>").toString());
        }
        FleetWatchService.View view = s.view(visible(r.user(), r.isMainAdmin()));
        long now = clock.getAsLong();
        boolean write = r.can(WRITE);
        if (!view.enabled()) {
            html.append(M3.banner("pause_circle", "Fleet warnings are switched off. No server is polled.", "warn"));
        }
        html.append(warningsSection(view, now, write, r.query("w")));
        html.append(serversSection(view, now, write));
        html.append(historySection(view));
        if (r.isMainAdmin()) {
            html.append(settingsSection(s.settings()));
        }
        return FeatureResponse.page("Fleet warnings", html.append("</div>").toString());
    }

    static String stamp(long millis) {
        return millis <= 0 ? "never" : STAMP.format(Instant.ofEpochMilli(millis));
    }

    static String tone(Rating rating) {
        return switch (rating) {
            case AFFECTED -> "err";
            case LIKELY -> "warn";
            case CHECK -> "info";
            default -> "neutral";
        };
    }

    static String icon(String severity) {
        return "critical".equals(severity) ? "error" : "warning".equals(severity) ? "warning" : "info";
    }

    /** One warning as a row with its expandable details; used by the page and the dashboard card. */
    static String warningBlock(Entry e, long now, boolean write, boolean open, boolean compact) {
        Warning w = e.warning();
        String id = idOf(w.key());
        StringBuilder b = new StringBuilder();
        int exposed = w.exposures().size();
        String sub = M3.esc(w.artifact() + (w.artifactVersion().isEmpty() ? "" : " " + w.artifactVersion())) + " &middot; "
                + (w.sourceServerId() > 0 ? "problem on " + M3.esc(w.sourceServerName()) : "problem on another server") + " &middot; "
                + exposed + (exposed == 1 ? " server exposed" : " servers exposed");
        String trailing = M3.chip(w.level().label(), tone(w.level()))
                + (e.snoozed(now) ? " " + M3.chip("Snoozed", "neutral") : "");
        b.append("<details id=\"fw-").append(M3.esc(id)).append("\"").append(open ? " open" : "")
                .append(" style=\"background:var(--bg);border-radius:20px;padding:0\"><summary style=\"list-style:none;cursor:pointer\">")
                .append(M3.row(icon(w.severity()), M3.esc(w.title()), sub, trailing, "20px")).append("</summary>");
        b.append("<div style=\"padding:4px 16px 16px;display:flex;flex-direction:column;gap:10px\">");
        b.append("<div style=\"font-size:14px\">").append(M3.esc(w.recommendation())).append("</div>");
        for (Exposure x : w.exposures()) {
            b.append(M3.row("dns", M3.esc(x.serverName()) + (x.targetVersion().isEmpty() ? "" : " &middot; " + M3.esc(x.targetVersion())),
                    M3.esc(x.reason()), M3.chip(x.rating().label(), tone(x.rating())), null));
        }
        if (!w.unchecked().isEmpty()) {
            b.append("<div style=\"font-size:13px;color:var(--onv)\">Not checked (no inventory yet): ")
                    .append(M3.esc(String.join(", ", w.unchecked()))).append("</div>");
        }
        b.append("<div style=\"font-size:12px;color:var(--onv)\">First seen ").append(M3.esc(stamp(e.firstSeen())))
                .append(" &middot; last seen ").append(M3.esc(stamp(e.lastSeen())))
                .append(e.snoozed(now) ? " &middot; snoozed until " + M3.esc(stamp(e.snoozedUntil())) + (e.snoozedBy().isEmpty() ? "" : " by " + M3.esc(e.snoozedBy())) : "")
                .append("</div>");
        if (!compact) {
            StringBuilder ev = new StringBuilder();
            for (String line : w.evidence()) {
                ev.append("<li>").append(M3.esc(line)).append("</li>");
            }
            b.append("<div style=\"font-size:13px\"><b>Evidence</b><ul style=\"margin:4px 0 0 18px;padding:0\">").append(ev).append("</ul></div>");
        }
        if (write) {
            b.append("<div style=\"display:flex;gap:8px;flex-wrap:wrap\">");
            if (e.snoozed(now)) {
                b.append("<form action=\"").append(PAGE).append("/snooze\" method=\"post\" style=\"margin:0\">")
                        .append(M3.hidden("id", id)).append(M3.hidden("clear", "1"))
                        .append(M3.button("outline", "notifications_active", "Remove snooze", null)).append("</form>");
            } else {
                for (String[] opt : new String[][] {{"1", "Snooze 1 h"}, {"24", "Snooze 24 h"}, {"168", "Snooze 7 d"}}) {
                    b.append("<form action=\"").append(PAGE).append("/snooze\" method=\"post\" style=\"margin:0\">")
                            .append(M3.hidden("id", id)).append(M3.hidden("hours", opt[0]))
                            .append(M3.button("outline", "snooze", opt[1], null)).append("</form>");
                }
            }
            b.append("</div>");
        }
        return b.append("</div></details>").toString();
    }

    private static String warningsSection(FleetWatchService.View view, long now, boolean write, String openId) {
        StringBuilder b = new StringBuilder();
        b.append("<div style=\"color:var(--onv);font-size:14px\">When a plugin or mod causes a problem on one server, NeoDash looks for the same artifact on the other servers and rates how exposed they are. It only warns; it never changes anything on a server.</div>");
        if (view.entries().isEmpty()) {
            b.append(M3.empty("verified_user", "No fleet warnings",
                    "No server has an open problem caused by a plugin or mod that another server also runs."));
        }
        for (Entry e : view.entries()) {
            b.append(warningBlock(e, now, write, openId != null && openId.equals(idOf(e.warning().key())), false));
        }
        int open = view.open(now);
        return M3.section("crisis_alert", "Fleet warnings", M3.chip(open + " open", open > 0 ? "warn" : "ok"), b.toString());
    }

    private static String serversSection(FleetWatchService.View view, long now, boolean write) {
        StringBuilder b = new StringBuilder();
        for (ServerPoll p : view.polls()) {
            String state = p.checkedAt() == 0 ? M3.chip("Not checked yet", "neutral")
                    : p.reachable() ? M3.chip("Checked", "ok") : M3.chip("Unreachable", "err");
            String sub = (p.inventoryKnown() ? p.items() + " plugins/mods via " + M3.esc(p.inventorySource()) : "inventory not available")
                    + " &middot; " + (p.diagnosisKnown() ? "Autopilot card read" : "no Autopilot card")
                    + " &middot; checked " + M3.esc(stamp(p.checkedAt()))
                    + (p.failures() > 0 ? " &middot; retry after " + M3.esc(stamp(p.nextAttemptAt())) + " (" + p.failures() + " failed)" : "")
                    + (p.error().isEmpty() ? "" : " &middot; " + M3.esc(p.error()));
            b.append(M3.row("dns", M3.esc(p.name()) + " &middot; #" + p.id(), sub, state, null));
        }
        if (view.polls().isEmpty()) {
            b.append(M3.empty("dns", "No servers", "Add a server to NeoDash first."));
        }
        String extra = "";
        if (write && view.enabled()) {
            b.append("<form action=\"").append(PAGE).append("/refresh\" method=\"post\" style=\"margin:0\">")
                    .append(M3.button("tonal", "refresh", "Check now", null)).append("</form>");
        }
        return M3.section("dns", "Servers checked", extra.isEmpty() ? M3.chip(view.polls().size() + (view.polls().size() == 1 ? " server" : " servers"), "neutral") : extra,
                b.toString());
    }

    private static String historySection(FleetWatchService.View view) {
        StringBuilder b = new StringBuilder();
        int shown = 0;
        for (HistoryEvent h : view.history()) {
            if (shown++ >= 40) {
                break;
            }
            String what = switch (h.kind()) {
                case "RAISED" -> "Warning raised";
                case "ESCALATED" -> "Warning escalated";
                case "RE_RAISED" -> "Warning raised again";
                case "CLEARED" -> "Warning cleared";
                case "SNOOZED" -> "Snoozed";
                case "UNSNOOZED" -> "Snooze removed";
                default -> h.kind();
            };
            String title = h.title().isEmpty() ? h.key() : h.artifact() + ": " + h.title();
            b.append(M3.row("history", M3.esc(what), M3.esc(stamp(h.at())) + " &middot; " + M3.esc(title)
                    + (h.sourceServerName().isEmpty() ? "" : " &middot; " + M3.esc(h.sourceServerName()))
                    + (h.note().isEmpty() ? "" : " &middot; " + M3.esc(h.note())), h.level().isEmpty() ? null : M3.chip(h.level(), "neutral"), null));
        }
        if (shown == 0) {
            b.append(M3.empty("history", "No history yet", null));
        }
        return M3.section("history", "History", null, b.toString());
    }

    private static String settingsSection(FleetWatchService.Settings s) {
        String form = "<form action=\"" + PAGE + "/settings\" method=\"post\" style=\"display:flex;flex-direction:column;gap:12px;margin:0\">"
                + "<label style=\"display:flex;gap:8px;align-items:center\"><input type=\"checkbox\" name=\"enabled\" value=\"1\"" + (s.enabled() ? " checked" : "") + "> Check the fleet (read-only)</label>"
                + "<label style=\"display:flex;gap:8px;align-items:center\"><input type=\"checkbox\" name=\"notify\" value=\"1\"" + (s.notifications() ? " checked" : "") + "> Send notifications for new warnings (panel notification and Discord event \"fleet_warning\")</label>"
                + "<div style=\"display:grid;grid-template-columns:repeat(auto-fit,minmax(200px,1fr));gap:12px\">"
                + M3.field("Check every (seconds, 60-86400)", "<input name=\"interval\" type=\"number\" min=\"60\" max=\"86400\" value=\"" + s.intervalMillis() / 1000 + "\" required>", "var(--scl)")
                + M3.field("Snooze and repeat after (hours, 1-720)", "<input name=\"snooze_hours\" type=\"number\" min=\"1\" max=\"720\" value=\"" + s.snoozeMillis() / 3_600_000L + "\" required>", "var(--scl)")
                + M3.field("Servers per check (1-200)", "<input name=\"budget\" type=\"number\" min=\"1\" max=\"200\" value=\"" + s.maxPerCycle() + "\" required>", "var(--scl)")
                + "</div><div>" + M3.button("filled", "save", "Save settings", null) + "</div></form>";
        return M3.section("tune", "Settings", null, form);
    }

    // ------------------------------------------------------------------ texts for the translation run

    private static final List<String> TEXTS = new ArrayList<>(List.of(
            "Fleet warnings", "No fleet warnings", "Servers checked", "History", "Settings", "Check now", "Snoozed", "Snooze 1 h",
            "Snooze 24 h", "Snooze 7 d", "Remove snooze", "Evidence", "Already affected", "Likely affected", "Check", "Unknown",
            "Not checked yet", "Checked", "Unreachable", "No history yet", "Save settings", "Check the fleet (read-only)",
            "Send notifications for new warnings (panel notification and Discord event \"fleet_warning\")",
            "Check every (seconds, 60-86400)", "Snooze and repeat after (hours, 1-720)", "Servers per check (1-200)",
            "Warning raised", "Warning escalated", "Warning raised again", "Warning cleared", "Snooze removed",
            "When a plugin or mod causes a problem on one server, NeoDash looks for the same artifact on the other servers and rates how exposed they are. It only warns; it never changes anything on a server.",
            "No server has an open problem caused by a plugin or mod that another server also runs.",
            "Fleet warnings are switched off. No server is polled.", "N open", "N server(s) exposed", "problem on X",
            "Not checked (no inventory yet): X", "First seen X", "N plugins/mods via X", "inventory not available", "Autopilot card read",
            "no Autopilot card", "Fleet warning", "Fleet warning: N server(s) may be affected"));

    static {
        TEXTS.addAll(MESSAGES.values());
    }
}
