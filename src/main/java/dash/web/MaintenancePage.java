package dash.web;

import dash.NeoDash;
import dash.bridge.ServerStateCache;
import dash.data.AuditDataManager;
import dash.data.DatabaseManager;
import dash.data.NotificationCenter;
import dash.data.ServerInsightsManager;
import dash.data.StaffWorkflowManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class MaintenancePage {

    private static final Pattern MC_VERSION_PATTERN = Pattern.compile("Starting minecraft server version\\s+(.+)$");
    private static final Pattern VERSION_FALLBACK_PATTERN = Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+)?)");
    private static final Pattern JOIN_PATTERN = Pattern.compile("\\]:\\s*([a-zA-Z0-9_]{3,16}) joined the game");
    private static final Pattern LEAVE_PATTERN = Pattern.compile("\\]:\\s*([a-zA-Z0-9_]{3,16}) left the game");
    private static final DateTimeFormatter DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);
    private static final long FRESH_CRASH_WINDOW_MS = 14L * 24L * 60L * 60L * 1000L;

    private MaintenancePage() {
    }

    public static String render(long currentUserId,
            List<DatabaseManager.ServerRecord> servers,
            DatabaseManager.ServerRecord selectedServer,
            Path selectedRoot,
            List<NotificationCenter.Notification> notifications,
            int unreadNotifications,
            List<UpdateCandidate> updateCandidates,
            StaffWorkflowManager.ServerWorkflow staffWorkflow,
            ServerInsightsManager.ServerInsights serverInsights,
            boolean canManageFiles,
            String message,
            String error) {
        return render(currentUserId, servers, selectedServer, selectedRoot, notifications, unreadNotifications, updateCandidates,
                staffWorkflow, serverInsights, canManageFiles, message, error, null);
    }

    public static String render(long currentUserId,
            List<DatabaseManager.ServerRecord> servers,
            DatabaseManager.ServerRecord selectedServer,
            Path selectedRoot,
            List<NotificationCenter.Notification> notifications,
            int unreadNotifications,
            List<UpdateCandidate> updateCandidates,
            StaffWorkflowManager.ServerWorkflow staffWorkflow,
            ServerInsightsManager.ServerInsights serverInsights,
            boolean canManageFiles,
            String message,
            String error,
            String tab) {
        List<DatabaseManager.ServerRecord> safeServers = servers == null ? List.of() : servers;
        boolean staff = "staff".equals(tab) && HtmlTemplate.can("dash.web.staff.read");
        String content = pageStyles()
                + "<div class='nd-mt' data-screen-label='Maintenance' style='display:flex;flex-direction:column;gap:16px'>"
                + pageHeader(safeServers, selectedServer, message, error, staff)
                + (selectedServer == null
                        ? emptyState()
                        : selectedServerContent(selectedServer, selectedRoot, notifications, unreadNotifications, updateCandidates, staffWorkflow, serverInsights, canManageFiles, staff ? "staff" : tab))
                + "</div>"
                + pageScript();
        return HtmlTemplate.page("Maintenance", staff ? "/maintenance?tab=staff" : "/maintenance", content);
    }

    private static String pageHeader(List<DatabaseManager.ServerRecord> servers,
            DatabaseManager.ServerRecord selectedServer,
            String message,
            String error,
            boolean staff) {
        StringBuilder chips = new StringBuilder();
        for (DatabaseManager.ServerRecord server : servers) {
            boolean on = selectedServer != null && server.id() == selectedServer.id();
            chips.append("<a href='/maintenance?id=").append(server.id()).append(staff ? "&tab=staff" : "").append("' class='m3b' style='height:48px;padding:0 18px;border-radius:24px;display:inline-flex;align-items:center;gap:8px;font-weight:600;font-size:14px;text-decoration:none;flex:none;")
                    .append(on ? "background:var(--p);color:var(--op)" : "background:var(--sch);color:var(--on)").append("'><span class='material-symbols-rounded' style='font-size:18px'>dns</span>")
                    .append(escapeHtml(server.name())).append("</a>");
        }
        return (servers.size() > 1 ? "<div style='display:flex;align-items:center;gap:8px;overflow-x:auto;scrollbar-width:none;padding:2px 0'>" + chips + "</div>" : "")
                + Nd.notice(message, error);
    }

    private static String notificationCenter(List<NotificationCenter.Notification> notifications, int unreadCount) {
        boolean canManage = HtmlTemplate.can("dash.web.settings.write");
        List<NotificationCenter.Notification> safeNotifications = notifications == null ? List.of() : notifications;
        StringBuilder rows = new StringBuilder();
        int shown = Math.min(8, safeNotifications.size());
        for (int idx = 0; idx < shown; idx++) {
            NotificationCenter.Notification notification = safeNotifications.get(idx);
            String severity = notification.severity() == null ? "info" : notification.severity();
            String[] tone = switch (severity) {
                case "danger" -> new String[]{"error", "var(--e)"};
                case "warn" -> new String[]{"warning", "var(--warn)"};
                case "success" -> new String[]{"check_circle", "var(--ok)"};
                default -> new String[]{"info", "var(--p)"};
            };
            String details = (notification.serverName() == null || notification.serverName().isBlank() ? "" : escapeHtml(notification.serverName()) + " · ")
                    + "<span data-i18n-dyn>" + escapeHtml(notification.details()) + "</span> · " + escapeHtml(notificationTime(notification.timestamp()));
            String trailing = !notification.read() && canManage
                    ? "<form method='post' action='/maintenance/notifications/read' style='margin:0'><input type='hidden' name='notification_id' value='" + escapeHtml(notification.id())
                    + "'><input type='hidden' name='dismiss' value='1'><button type='submit' title='Dismiss' aria-label='Dismiss' style='width:48px;height:48px;border:0;border-radius:24px;background:transparent;color:var(--onv);display:grid;place-items:center;cursor:pointer'><span class='material-symbols-rounded' style='font-size:20px'>close</span></button></form>"
                    : null;
            rows.append("<div style='display:flex;align-items:center;gap:12px;padding:10px 8px 10px 14px;border-radius:").append(M3.stackRadius(idx, shown))
                    .append(";background:var(--bg)").append(notification.read() ? ";opacity:.6" : "").append("'>")
                    .append("<span class='material-symbols-rounded' style='color:").append(tone[1]).append(";font-variation-settings:\"FILL\" 1'>").append(tone[0]).append("</span>")
                    .append("<div style='flex:1;min-width:0'><div style='font-weight:600;overflow-wrap:anywhere'>").append(escapeHtml(notification.title())).append("</div>")
                    .append("<div style='font-size:12px;line-height:16px;color:var(--onv);overflow-wrap:anywhere'>").append(details).append("</div></div>")
                    .append(trailing == null ? "" : trailing).append("</div>");
        }
        if (rows.isEmpty()) {
            rows.append(M3.empty("notifications_off", "No smart alerts yet", "Alerts from monitored servers appear here."));
        }
        String actions = canManage
                ? "<div style='display:flex;gap:8px;flex-wrap:wrap'><form method='post' action='/maintenance/notifications/read' style='margin:0'><input type='hidden' name='all' value='1'>" + M3.button("text", "done_all", "Mark all read", null) + "</form>"
                + "<form method='post' action='/maintenance/notifications/clear' style='margin:0'>" + M3.button("text", "delete_sweep", "Clear read", null) + "</form></div>"
                : "";
        return M3.section("notifications_active", "Notifications", M3.chip(unreadCount + " unread", unreadCount > 0 ? "primary" : "neutral"),
                "<div style='display:flex;flex-direction:column;gap:2px'>" + rows + "</div>" + actions);
    }

    private static String emptyState() {
        return "<div style='background:var(--scl);border-radius:32px;padding:8px'>" + M3.empty("dns", "No assigned server", "Add a server or ask an administrator for access.") + "</div>";
    }

    private static String selectedServerContent(DatabaseManager.ServerRecord server, Path root,
            List<NotificationCenter.Notification> notifications, int unreadNotifications,
            List<UpdateCandidate> updateCandidates,
            StaffWorkflowManager.ServerWorkflow staffWorkflow,
            ServerInsightsManager.ServerInsights serverInsights,
            boolean canManageFiles,
            String tab) {
        Snapshot snapshot = scan(server, root);
        List<AlertItem> alerts = buildAlerts(snapshot);
        boolean online = snapshot.live().online();
        int risk = riskScore(alerts);
        String heroBg = risk >= 60 ? "var(--ec)" : risk >= 25 ? "var(--warnc)" : "var(--pc)";
        String heroFg = risk >= 60 ? "var(--oec)" : risk >= 25 ? "var(--onwarnc)" : "var(--opc)";
        String hero = "<section style='background:" + heroBg + ";color:" + heroFg + ";border-radius:48px 48px 48px 16px;padding:24px 28px;display:flex;flex-wrap:wrap;align-items:center;gap:20px;position:relative;overflow:hidden'>"
                + M3.shapeSvg(2, 240, "currentColor", "position:absolute;right:-60px;top:-80px;opacity:.08;pointer-events:none;animation:m3spin 60s linear infinite")
                + "<div style='position:relative;width:88px;height:88px;flex:none'>" + M3.shapeSvg(0, 88, "currentColor", "position:absolute;inset:0;opacity:.14")
                + "<div style='position:absolute;inset:0;display:grid;place-items:center;text-align:center'><div><div style='font-size:28px;font-weight:800;line-height:28px'>" + risk + "</div><div style='font-size:11px;font-weight:600;opacity:.85'>risk</div></div></div></div>"
                + "<div style='flex:1 1 260px;min-width:0;position:relative'><div style='display:flex;align-items:center;gap:8px;flex-wrap:wrap'><span style='font-size:26px;line-height:32px;font-weight:700'>" + escapeHtml(server.name()) + "</span>"
                + M3.chip(online ? "Online" : "Offline", online ? "ok" : "err") + "</div>"
                + "<div style='font:12px \"JetBrains Mono\",monospace;opacity:.85;overflow-wrap:anywhere;margin-top:4px'>" + escapeHtml(HtmlTemplate.isMainAdmin() || HtmlTemplate.can("dash.web.settings.write") ? pathText(snapshot.root())
                        : (snapshot.root() == null || snapshot.root().getFileName() == null ? "" : snapshot.root().getFileName().toString())) + "</div></div>"
                + "<div style='display:flex;gap:8px;flex-wrap:wrap;position:relative'>"
                + heroMetric("Type", snapshot.serverType()) + heroMetric("Version", snapshot.minecraftVersion().isBlank() ? "Unknown" : snapshot.minecraftVersion())
                + heroMetric("Root", snapshot.rootExists() ? "Available" : "Missing") + "</div></section>";

        boolean canStaff = HtmlTemplate.can("dash.web.staff.read");
        String[][] tabs = canStaff
                ? new String[][]{{"overview", "monitor_heart", "Overview"}, {"recovery", "healing", "Recovery"}, {"insights", "insights", "Insights"}, {"staff", "support_agent", "Tickets"}}
                : new String[][]{{"overview", "monitor_heart", "Overview"}, {"recovery", "healing", "Recovery"}, {"insights", "insights", "Insights"}};
        String active = "overview";
        for (String[] t : tabs) if (t[0].equals(tab)) active = t[0];
        StringBuilder tabRow = new StringBuilder("<div class='m3-tabrow' role='tablist' style='display:flex;gap:4px;overflow-x:auto;scrollbar-width:none'>");
        for (int i = 0; i < tabs.length; i++) {
            boolean on = tabs[i][0].equals(active);
            tabRow.append("<button type='button' role='tab' data-mt-tab='").append(tabs[i][0]).append("' aria-selected='").append(on)
                    .append("' style='height:48px;padding:0 18px;border:0;flex:none;font-size:14px;font-weight:600;display:inline-flex;align-items:center;gap:8px;cursor:pointer;border-radius:")
                    .append(M3.segRadius(i, tabs.length, on)).append(";background:").append(M3.segBg(on)).append(";color:").append(M3.segFg(on)).append("'><span class='material-symbols-rounded' style='font-size:18px'>")
                    .append(tabs[i][1]).append("</span>").append(tabs[i][2]).append("</button>");
        }
        tabRow.append("</div>");
        String cols = "display:grid;grid-template-columns:repeat(auto-fit,minmax(min(380px,100%),1fr));gap:16px;align-items:start";
        return hero + tabRow
                + "<div data-mt-panel='overview'" + ("overview".equals(active) ? "" : " hidden") + " style='" + cols + "'>"
                + "<div style='display:flex;flex-direction:column;gap:16px;min-width:0'>" + alertPanel(alerts) + opsSignalsPanel(snapshot) + "</div>"
                + "<div style='display:flex;flex-direction:column;gap:16px;min-width:0'>" + notificationCenter(notifications, unreadNotifications) + alertTargetPanel() + "</div></div>"
                + "<div data-mt-panel='recovery'" + ("recovery".equals(active) ? "" : " hidden") + " style='" + cols + "'>"
                + "<div style='display:flex;flex-direction:column;gap:16px;min-width:0'>" + backupPanel(server, snapshot, canManageFiles) + crashPanel(server, snapshot, canManageFiles) + "</div>"
                + "<div style='display:flex;flex-direction:column;gap:16px;min-width:0'>" + installPanel(server, snapshot, updateCandidates, canManageFiles) + "</div></div>"
                + "<div data-mt-panel='insights'" + ("insights".equals(active) ? "" : " hidden") + " style='" + cols + "'>"
                + "<div style='display:flex;flex-direction:column;gap:16px;min-width:0'>" + performancePanel(snapshot, serverInsights) + pluginBridgePanel(server, snapshot) + "</div>"
                + "<div style='display:flex;flex-direction:column;gap:16px;min-width:0'>" + playerPanel(snapshot, serverInsights) + (HtmlTemplate.can("dash.web.audit.read") ? auditPanel(snapshot) : "") + "</div></div>"
                + (canStaff ? "<div data-mt-panel='staff'" + ("staff".equals(active) ? "" : " hidden") + ">" + staffPanel(server, staffWorkflow) + "</div>" : "");
    }

    private static String heroMetric(String label, String value) {
        return "<div style='min-width:96px;padding:10px 14px;border-radius:20px;background:color-mix(in srgb,currentColor 10%,transparent)'><div style='font-size:11px;font-weight:600;opacity:.85'>" + escapeHtml(label)
                + "</div><div style='font-size:15px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:180px'>" + escapeHtml(value) + "</div></div>";
    }

    private static String alertPanel(List<AlertItem> alerts) {
        StringBuilder items = new StringBuilder();
        int idx = 0;
        for (AlertItem alert : alerts) {
            items.append("<div class='dash-alert-row rounded-xl border ")
                    .append(alert.level().equals("danger")
                            ? "border-rose-500/25 bg-rose-500/10"
                            : (alert.level().equals("warn")
                                    ? "border-amber-500/25 bg-amber-500/10"
                                    : "border-cyan-500/25 bg-cyan-500/10"))
                    .append(" p-3' style='animation-delay:")
                    .append(idx * 35)
                    .append("ms'>")
                    .append("<div class='flex items-center justify-between gap-3'>")
                    .append("<span class='text-sm font-semibold text-slate-100'>").append(escapeHtml(alert.title())).append("</span>")
                    .append("<span class='material-symbols-outlined text-[18px] ")
                    .append(alert.level().equals("danger") ? "text-rose-300" : (alert.level().equals("warn") ? "text-amber-300" : "text-cyan-300"))
                    .append("'>").append(alert.icon()).append("</span>")
                    .append("</div>")
                    .append("<p class='text-xs text-slate-400 mt-1'>").append(escapeHtml(alert.detail())).append("</p>")
                    .append("</div>");
            idx++;
        }
        if (items.isEmpty()) {
            items.append("<div class='rounded-xl border border-emerald-500/25 bg-emerald-500/10 p-3'>")
                    .append("<div class='flex items-center justify-between gap-3'>")
                    .append("<span class='text-sm font-semibold text-slate-100'>No active alerts</span>")
                    .append("<span class='material-symbols-outlined text-[18px] text-emerald-300'>check_circle</span>")
                    .append("</div>")
                    .append("<p class='text-xs text-slate-400 mt-1'>Current disk, log, backup, crash, and live metrics look calm.</p>")
                    .append("</div>");
        }
        return "<div class='nd-mt-panel' style='background:var(--scl);border-radius:32px;padding:20px'>"
                + "<div class='flex items-center justify-between gap-3 mb-4'>"
                + "<h2 class='text-lg font-bold text-white'>Smart Alerts</h2>"
                + "<span class='px-2.5 py-1 rounded-full bg-cyan-500/10 text-cyan-300 text-xs font-mono border border-cyan-500/20'>"
                + alerts.size() + " Active</span>"
                + "</div>"
                + "<div class='space-y-2'>"
                + items
                + "</div>"
                + "</div>";
    }

    private static String backupPanel(DatabaseManager.ServerRecord server, Snapshot snapshot, boolean canManageFiles) {
        StringBuilder worldOptions = new StringBuilder();
        worldOptions.append("<option value='all'>Full server</option>");
        worldOptions.append("<option value='config'>Configuration only</option>");
        for (Path world : snapshot.worlds()) {
            worldOptions.append("<option value='world:")
                    .append(escapeHtml(fileName(world)))
                    .append("'>World: ")
                    .append(escapeHtml(fileName(world)))
                    .append("</option>");
        }

        String latestBackup = snapshot.backups().isEmpty()
                ? "None"
                : fileName(snapshot.backups().get(0));
        StringBuilder backups = new StringBuilder();
        int count = 0;
        for (Path backup : snapshot.backups()) {
            if (count >= 5) {
                break;
            }
            backups.append("<tr class='border-b border-slate-800/70'>")
                    .append("<td class='px-3 py-2 text-xs text-slate-300 font-mono truncate max-w-[190px]' title='")
                    .append(escapeHtml(fileName(backup)))
                    .append("'>")
                    .append(escapeHtml(fileName(backup)))
                    .append("</td>")
                    .append("<td class='px-3 py-2 text-xs text-slate-400 whitespace-nowrap'>")
                    .append(escapeHtml(modified(backup)))
                    .append("</td>")
                    .append("<td class='px-3 py-2 text-right'>")
                    .append(!canManageFiles
                            ? "<span class='text-[11px] text-slate-500'>Read only</span>"
                            : "<a href='/maintenance/rollback-preview?server_id=" + server.id() + "&amp;backup="
                                    + escapeHtml(java.net.URLEncoder.encode(fileName(backup), java.nio.charset.StandardCharsets.UTF_8))
                                    + "' class='px-2.5 py-1 mr-1 rounded-lg bg-slate-500/20 text-slate-300 border border-slate-500/30 text-xs font-semibold' title='What would change'>Preview</a>")
                    .append(!canManageFiles
                            ? ""
                            : snapshot.live().online()
                            ? "<span class='text-[11px] text-slate-500'>Stop first</span>"
                            : "<form method='post' style='display:inline' action='/maintenance/restore' onsubmit=\"return confirm('Roll back this server from backup?')\">"
                                    + "<input type='hidden' name='server_id' value='" + server.id() + "'>"
                                    + "<input type='hidden' name='backup' value='" + escapeHtml(fileName(backup)) + "'>"
                                    + "<button class='px-2.5 py-1 rounded-lg bg-amber-500/20 text-amber-300 border border-amber-500/30 text-xs font-semibold'>Rollback</button>"
                                    + "</form>")
                    .append("</td>")
                    .append("</tr>");
            count++;
        }
        if (backups.isEmpty()) {
            backups.append("<tr><td colspan='3' class='px-3 py-7 text-center text-slate-500 text-sm'>No restore points yet.</td></tr>");
        }

        return panel("Backup & Recovery", "cloud_upload",
                "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Backups", String.valueOf(snapshot.backups().size()))
                        + metric("Latest", latestBackup)
                        + metric("Worlds", String.valueOf(snapshot.worlds().size()))
                        + metric("Restore Points", String.valueOf(snapshot.restorePoints().size()))
                        + "</div>"
                        + (canManageFiles ? "<form method='post' action='/maintenance/backup' class='space-y-3'>"
                        + "<input type='hidden' name='server_id' value='" + server.id() + "'>"
                        + "<div class='grid grid-cols-1 sm:grid-cols-2 gap-3'>"
                        + field("Scope", "<select name='scope'>" + worldOptions + "</select>")
                        + field("Target", "<select name='target'>"
                                + "<option value='local'>Local verified backup</option>"
                                + "<option value='gdrive'>Google Drive (connected account required)</option>"
                                + "</select>")
                        + "</div>"
                        + "<button type='submit' class='inline-flex w-full justify-center items-center gap-2 rounded-xl bg-cyan-500 px-4 py-2.5 text-sm font-bold text-black hover:bg-cyan-400'>"
                        + "<span class='material-symbols-outlined text-[18px]'>verified</span>Create Verified Backup</button>"
                        + "</form>" : "<div class='rounded-xl border border-slate-800 bg-slate-950/35 px-3 py-3 text-sm text-slate-500 text-center'>File-management permission is required to create or restore backups.</div>")
                        + "<div class='mt-4 overflow-x-auto rounded-xl border border-slate-800/80'>"
                        + "<table class='w-full text-left'><tbody>"
                        + backups
                        + "</tbody></table>"
                        + "</div>");
    }

    private static String pluginBridgePanel(DatabaseManager.ServerRecord server, Snapshot snapshot) {
        boolean bridgeReady = server.usePluginInterface();
        boolean online = snapshot.live().online();
        String bridgeStatus = bridgeReady
                ? (online ? "Ready" : "Waiting for server")
                : "Disabled";
        String bridgeHint = bridgeReady
                ? (online
                        ? "Open the local Dash/FabricDash/ForgeDash interface for plugin or mod install, updates, Crash Doctor, profiler, and player intelligence."
                        : "Start the server first. NeoDash will route the next dashboard open through SSO when the plugin interface is online.")
                : "Enable the plugin interface in server settings to use SSO into the local dashboard.";
        String dashPort = server.dashPort() == null ? "8080" : String.valueOf(server.dashPort());
        String bridgeClass = bridgeReady && online
                ? "border-emerald-500/25 bg-emerald-500/10 text-emerald-300"
                : (bridgeReady ? "border-amber-500/25 bg-amber-500/10 text-amber-300"
                        : "border-slate-600/40 bg-slate-800/40 text-slate-400");

        return panel("Plugin Dashboard", "open_in_new",
                "<div class='rounded-xl border " + bridgeClass + " p-3 mb-4'>"
                        + "<div class='flex items-center justify-between gap-3'>"
                        + "<span class='text-sm font-semibold text-slate-100'>" + escapeHtml(bridgeStatus) + "</span>"
                        + "<span class='material-symbols-outlined text-[18px]'>route</span>"
                        + "</div>"
                        + "<p class='text-xs text-slate-400 mt-1'>" + escapeHtml(bridgeHint) + "</p>"
                        + "</div>"
                        + "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Local UI", bridgeReady ? "Enabled" : "Off")
                        + metric("Dash Port", dashPort)
                        + metric("Loader", snapshot.loader())
                        + metric("Tools", "Local")
                        + "</div>"
                        + "<div class='grid grid-cols-1 sm:grid-cols-2 gap-2'>"
                        + "<a href='/server/plugin-dashboard?id=" + server.id() + "' class='inline-flex items-center justify-center gap-2 rounded-xl bg-cyan-500 px-3 py-2.5 text-xs font-bold text-black hover:bg-cyan-400'>"
                        + "<span class='material-symbols-outlined text-[16px]'>login</span>Open Plugin Dashboard</a>"
                        + linkButton("/server/settings?id=" + server.id(), "Bridge Settings", "settings")
                        + "</div>"
                        + "<p class='text-[11px] text-slate-500 mt-3'>Plugin/mod install, updates, Crash Doctor, player intelligence, and profiler now live inside the local plugin dashboard sidebar.</p>");
    }

    private static String opsSignalsPanel(Snapshot snapshot) {
        ServerStateCache.ServerStateSnapshot live = snapshot.live();
        LogSummary logs = snapshot.logSummary();
        DiskInfo disk = snapshot.disk();
        double ramPct = live.ramMaxMb() > 0 ? live.ramUsedMb() * 100.0d / live.ramMaxMb() : 0.0d;
        return panel("Ops Signals", "monitor_heart",
                "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Lifecycle", live.online() ? "Online" : "Offline")
                        + metric("Uptime", live.uptime() == null || live.uptime().isBlank() ? "Unknown" : live.uptime())
                        + metric("Console", logs.errors() + " errors")
                        + metric("Disk Free", disk == null ? "Unknown" : disk.freeLabel())
                        + "</div>"
                        + "<div class='dash-mini-chart' aria-hidden='true'>"
                        + bar("Memory", (int) Math.round(ramPct))
                        + bar("Warnings", Math.min(100, logs.warnings() * 4))
                        + bar("Audit", Math.min(100, snapshot.auditCount()))
                        + "</div>"
                        + "<div class='mt-4 rounded-xl border border-slate-800/80 bg-slate-950/35 p-3'>"
                        + "<p class='text-xs uppercase tracking-wider text-slate-500 mb-1'>Global Scope</p>"
                        + "<p class='text-sm text-slate-300'>NeoDash keeps server-wide risk, notifications, audit and offline recovery here. Loader-specific diagnostics and tickets stay in the local plugin dashboard.</p>"
                        + "</div>");
    }

    private static String installPanel(DatabaseManager.ServerRecord server, Snapshot snapshot,
            List<UpdateCandidate> updateCandidates, boolean canManageFiles) {
        if ("vanilla".equalsIgnoreCase(snapshot.loader())) {
            return panel("Plugin & Mod Manager", "extension",
                    "<div class='rounded-xl border border-amber-500/25 bg-amber-500/10 p-4'>"
                            + "<p class='text-sm font-semibold text-slate-100'>No extension loader detected</p>"
                            + "<p class='text-xs text-slate-400 mt-1'>Install a Paper-compatible or mod-loader server before adding plugin or mod JARs.</p>"
                            + "</div>");
        }
        StringBuilder jarRows = new StringBuilder();
        int shown = 0;
        for (JarInfo jar : snapshot.jars()) {
            if (shown >= 6) {
                break;
            }
            jarRows.append("<div class='flex items-center justify-between gap-3 rounded-xl bg-slate-950/35 border border-slate-800/80 px-3 py-2'>")
                    .append("<span class='min-w-0 truncate text-xs text-slate-300 font-mono' title='")
                    .append(escapeHtml(jar.name()))
                    .append("'>")
                    .append(escapeHtml(jar.name()))
                    .append("</span>")
                    .append("<span class='text-[11px] text-slate-500 whitespace-nowrap'>")
                    .append(escapeHtml(jar.size()))
                    .append("</span>")
                    .append("</div>");
            shown++;
        }
        if (jarRows.isEmpty()) {
            jarRows.append("<div class='rounded-xl bg-slate-950/35 border border-slate-800/80 px-3 py-5 text-center text-sm text-slate-500'>No jars detected.</div>");
        }

        String updateRows = updateRows(server, updateCandidates, canManageFiles);
        return panel("Plugin & Mod Manager", "extension",
                "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Loader", snapshot.loader())
                        + metric("Folder", snapshot.destinationFolder())
                        + metric("Installed", String.valueOf(snapshot.jars().size()))
                        + metric("MC", snapshot.minecraftVersion().isBlank() ? "Latest" : snapshot.minecraftVersion())
                        + "</div>"
                        + (canManageFiles ? "<form method='post' action='/maintenance/install-modrinth' class='space-y-3'>"
                        + "<input type='hidden' name='server_id' value='" + server.id() + "'>"
                        + field("Platform", "<select name='platform'>"
                                + "<option value='modrinth'>Modrinth</option>"
                                + "<option value='spigot'>Spigot direct JAR URL</option>"
                                + "<option value='trusted'>Trusted direct JAR URL</option>"
                                + "</select>")
                        + field("Project slug or direct URL", "<input type='text' name='project' required maxlength='2048' placeholder='lithium or https://downloads.example/plugin.jar'>")
                        + "<div class='grid grid-cols-1 sm:grid-cols-2 gap-3'>"
                        + field("Minecraft version (required for Modrinth)", "<input type='text' name='minecraft_version' maxlength='32' value='" + escapeHtml(snapshot.minecraftVersion()) + "' placeholder='1.21.1'>")
                        + field("Channel", "<select name='channel'>"
                                + "<option value='release'>Release</option>"
                                + "<option value='beta'>Beta</option>"
                                + "<option value='alpha'>Alpha</option>"
                                + "</select>")
                        + "</div>"
                        + "<div class='grid grid-cols-1 sm:grid-cols-2 gap-3'>"
                        + field("Direct JAR filename", "<input type='text' name='file_name' maxlength='160' placeholder='PluginName.jar (direct URL only)'>")
                        + field("Direct JAR SHA-256", "<input type='text' name='sha256' minlength='64' maxlength='64' pattern='[A-Fa-f0-9]{64}' placeholder='64 hexadecimal characters'>")
                        + "</div>"
                        + "<p class='text-xs text-slate-500'>SHA-256 is required for Spigot or trusted direct downloads; the filename is only needed when it cannot be derived from the URL. Modrinth supplies verified hashes automatically.</p>"
                        + "<button type='submit' class='inline-flex w-full justify-center items-center gap-2 rounded-xl bg-emerald-500 px-4 py-2.5 text-sm font-bold text-black hover:bg-emerald-400'>"
                        + "<span class='material-symbols-outlined text-[18px]'>download</span>Install With Restore Point</button>"
                        + "</form>"
                        + "<form method='post' action='/maintenance/check-updates' class='mt-3'>"
                        + "<input type='hidden' name='server_id' value='" + server.id() + "'>"
                        + "<button type='submit' class='inline-flex w-full justify-center items-center gap-2 rounded-xl border border-cyan-500/30 bg-cyan-500/10 px-4 py-2.5 text-sm font-bold text-cyan-200 hover:bg-cyan-500 hover:text-black'>"
                        + "<span class='material-symbols-outlined text-[18px]'>manage_search</span>Scan Installed Jars</button>"
                        + "</form>" : "<div class='rounded-xl border border-slate-800 bg-slate-950/35 px-3 py-3 text-sm text-slate-500 text-center'>File-management permission is required to install or scan JARs.</div>")
                        + "<div class='mt-4 rounded-xl border border-slate-800/80 bg-slate-950/20 p-3 space-y-2'>"
                        + "<div class='flex items-center justify-between gap-3'>"
                        + "<p class='text-xs uppercase tracking-wider text-slate-500'>Update Manager</p>"
                        + "<span class='text-[11px] text-slate-500'>Modrinth hash scan</span>"
                        + "</div>"
                        + updateRows
                        + "</div>"
                        + "<div class='mt-4 space-y-2'>"
                        + jarRows
                        + "</div>");
    }

    private static String updateRows(DatabaseManager.ServerRecord server, List<UpdateCandidate> updateCandidates,
            boolean canManageFiles) {
        List<UpdateCandidate> candidates = updateCandidates == null ? List.of() : updateCandidates;
        if (candidates.isEmpty()) {
            return "<div class='rounded-lg border border-slate-800/80 bg-slate-950/40 px-3 py-4 text-center text-xs text-slate-500'>"
                    + "No scan result yet."
                    + "</div>";
        }
        StringBuilder rows = new StringBuilder();
        int shown = 0;
        for (UpdateCandidate candidate : candidates) {
            if (shown >= 8) {
                break;
            }
            boolean update = candidate.updateAvailable();
            String statusClass = update
                    ? "bg-amber-500/15 text-amber-300 border-amber-500/25"
                    : (candidate.warning().isBlank()
                            ? "bg-emerald-500/15 text-emerald-300 border-emerald-500/25"
                            : "bg-slate-500/15 text-slate-300 border-slate-500/25");
            rows.append("<div class='rounded-xl border border-slate-800/80 bg-slate-950/35 p-3'>")
                    .append("<div class='flex flex-wrap items-start justify-between gap-3'>")
                    .append("<div class='min-w-0'>")
                    .append("<p class='text-sm font-semibold text-slate-100 truncate' title='")
                    .append(escapeHtml(candidate.fileName()))
                    .append("'>")
                    .append(escapeHtml(candidate.projectTitle().isBlank() ? candidate.fileName() : candidate.projectTitle()))
                    .append("</p>")
                    .append("<p class='text-[11px] text-slate-500 font-mono truncate'>")
                    .append(escapeHtml(candidate.currentVersion()))
                    .append(update ? " -> " + escapeHtml(candidate.latestVersion()) : "")
                    .append("</p>")
                    .append("</div>")
                    .append("<span class='px-2 py-1 rounded-full border text-[11px] font-semibold ")
                    .append(statusClass)
                    .append("'>")
                    .append(update ? "Update" : (candidate.warning().isBlank() ? "Current" : "Unknown"))
                    .append("</span>")
                    .append("</div>");
            if (!candidate.warning().isBlank()) {
                rows.append("<p class='text-xs text-amber-300/90 mt-2'>")
                        .append(escapeHtml(candidate.warning()))
                        .append("</p>");
            } else if (!candidate.changelog().isBlank()) {
                rows.append("<p class='text-xs text-slate-400 mt-2 line-clamp-2'>")
                        .append(escapeHtml(truncate(candidate.changelog(), 180)))
                        .append("</p>");
            }
            if (update && canManageFiles) {
                rows.append("<form method='post' action='/maintenance/apply-update' class='mt-3'>")
                        .append("<input type='hidden' name='server_id' value='").append(server.id()).append("'>")
                        .append("<input type='hidden' name='file_name' value='").append(escapeHtml(candidate.fileName())).append("'>")
                        .append("<button type='submit' class='inline-flex w-full justify-center items-center gap-2 rounded-lg bg-amber-500 px-3 py-2 text-xs font-bold text-black hover:bg-amber-400'>")
                        .append("<span class='material-symbols-outlined text-[16px]'>upgrade</span>Update With Backup</button>")
                        .append("</form>");
            }
            rows.append("</div>");
            shown++;
        }
        return rows.toString();
    }

    private static String crashPanel(DatabaseManager.ServerRecord server, Snapshot snapshot, boolean canManageFiles) {
        CrashReport crash = snapshot.latestCrash();
        String body;
        if (crash == null) {
            body = "<div class='rounded-xl border border-emerald-500/25 bg-emerald-500/10 p-4'>"
                    + "<div class='flex items-center justify-between gap-3'>"
                    + "<span class='text-sm font-semibold text-slate-100'>No crash reports detected</span>"
                    + "<span class='material-symbols-outlined text-[20px] text-emerald-300'>check_circle</span>"
                    + "</div>"
                    + "<p class='text-xs text-slate-400 mt-1'>Crash Intelligence will watch the crash-reports directory.</p>"
                    + "</div>";
        } else {
            body = "<div class='space-y-3'>"
                    + metric("Latest", crash.fileName())
                    + metric("Detected", crash.modified())
                    + metric("Likely Cause", crash.cause())
                    + "<div class='rounded-xl bg-slate-950/40 border border-slate-800/80 p-3'>"
                    + "<p class='text-xs uppercase tracking-wider text-slate-500 mb-1'>Suggested Fix</p>"
                    + "<p class='text-sm text-slate-300'>" + escapeHtml(crash.fix()) + "</p>"
                    + "</div>"
                    + (canManageFiles
                            ? "<div class='grid grid-cols-2 gap-2'>"
                                    + crashAction(server.id(), crash.fileName(), "review", "Mark reviewed", "task_alt", false)
                                    + crashAction(server.id(), crash.fileName(), "delete", "Delete report", "delete", true)
                                    + "</div>"
                            : "")
                    + "</div>";
        }
        return panel("Dash Doctor", "medical_services", body);
    }

    private static String crashAction(long serverId, String fileName, String action,
            String label, String icon, boolean confirm) {
        return "<form method='post' action='/maintenance/crash/" + escapeHtml(action) + "'"
                + (confirm ? " onsubmit=\"return confirm('Delete this crash report?')\"" : "") + ">"
                + "<input type='hidden' name='server_id' value='" + serverId + "'>"
                + "<input type='hidden' name='file' value='" + escapeHtml(fileName) + "'>"
                + "<button class='inline-flex w-full items-center justify-center gap-2 rounded-xl border border-slate-700 bg-slate-950/40 px-3 py-2 text-xs font-bold text-slate-200 hover:border-cyan-400 hover:text-cyan-200'>"
                + "<span class='material-symbols-outlined text-[16px]'>" + escapeHtml(icon) + "</span>"
                + escapeHtml(label) + "</button></form>";
    }

    private static String auditPanel(Snapshot snapshot) {
        return panel("Audit & Compliance", "policy",
                "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Audit Events", String.valueOf(snapshot.auditCount()))
                        + metric("File Changes", "Tracked")
                        + metric("Immutable Mode", "Ready")
                        + metric("Reports", "Per admin")
                        + "</div>"
                        + "<div class='grid grid-cols-2 gap-2'>"
                        + linkButton("/audit", "Timeline", "timeline")
                        + linkButton("/audit?export=csv", "CSV", "download")
                        + linkButton("/audit?export=json", "JSON", "data_object")
                        + (HtmlTemplate.can("dash.web.permissions.manage")
                                ? linkButton("/permissions", "Security", "shield") : "")
                        + "</div>");
    }

    private static String staffPanel(DatabaseManager.ServerRecord server,
            StaffWorkflowManager.ServerWorkflow workflow) {
        StaffWorkflowManager.ServerWorkflow safeWorkflow =
                workflow == null ? StaffWorkflowManager.ServerWorkflow.empty() : workflow;
        StaffWorkflowManager.StaffStats stats = safeWorkflow.stats();
        String serverId = String.valueOf(server.id());
        boolean canWrite = HtmlTemplate.can("dash.web.staff.write");

        String noteForm = "<form method='post' action='/maintenance/staff/note' class='space-y-3 rounded-xl border border-slate-800/80 bg-slate-950/25 p-3'>"
                + "<input type='hidden' name='server_id' value='" + serverId + "'>"
                + "<div class='grid grid-cols-1 sm:grid-cols-2 gap-3'>"
                + field("Player", "<input type='text' name='target_player' maxlength='48' placeholder='Optional player'>")
                + field("Category", "<select name='category'>"
                        + "<option value='note'>Note</option>"
                        + "<option value='warning'>Warning</option>"
                        + "<option value='watchlist'>Watchlist</option>"
                        + "<option value='praise'>Praise</option>"
                        + "</select>")
                + "</div>"
                + field("Moderator Note", "<textarea name='body' rows='3' required maxlength='600' placeholder='What should staff remember?'></textarea>")
                + "<button type='submit' class='inline-flex w-full justify-center items-center gap-2 rounded-xl bg-cyan-500 px-4 py-2.5 text-sm font-bold text-black hover:bg-cyan-400'>"
                + "<span class='material-symbols-outlined text-[18px]'>note_add</span>Add Note</button>"
                + "</form>";

        String ticketForm = "<form method='post' action='/maintenance/staff/ticket' class='space-y-3 rounded-xl border border-slate-800/80 bg-slate-950/25 p-3'>"
                + "<input type='hidden' name='server_id' value='" + serverId + "'>"
                + "<div class='grid grid-cols-1 sm:grid-cols-2 gap-3'>"
                + field("Type", "<select name='type'>"
                        + "<option value='ticket'>Ticket</option>"
                        + "<option value='player_report'>Player Report</option>"
                        + "<option value='punishment_review'>Punishment Review</option>"
                        + "<option value='ban_appeal'>Ban Appeal</option>"
                        + "</select>")
                + field("Priority", "<select name='priority'>"
                        + "<option value='normal'>Normal</option>"
                        + "<option value='high'>High</option>"
                        + "<option value='urgent'>Urgent</option>"
                        + "<option value='low'>Low</option>"
                        + "</select>")
                + field("Player", "<input type='text' name='target_player' maxlength='48' placeholder='Optional player'>")
                + field("Assignee", "<input type='text' name='assignee' maxlength='48' placeholder='Staff member'>")
                + "</div>"
                + field("Title", "<input type='text' name='title' required maxlength='120' placeholder='Queue title'>")
                + field("Details", "<textarea name='body' rows='3' required maxlength='800' placeholder='Context, evidence, next step'></textarea>")
                + "<button type='submit' class='inline-flex w-full justify-center items-center gap-2 rounded-xl bg-emerald-500 px-4 py-2.5 text-sm font-bold text-black hover:bg-emerald-400'>"
                + "<span class='material-symbols-outlined text-[18px]'>playlist_add</span>Create Queue Item</button>"
                + "</form>";

        String taskForm = "<form method='post' action='/maintenance/staff/task' class='space-y-3 rounded-xl border border-slate-800/80 bg-slate-950/25 p-3'>"
                + "<input type='hidden' name='server_id' value='" + serverId + "'>"
                + "<div class='grid grid-cols-1 sm:grid-cols-2 gap-3'>"
                + field("Assignee", "<input type='text' name='assignee' maxlength='48' placeholder='Staff member'>")
                + field("Due", "<input type='date' name='due_at'>")
                + "</div>"
                + field("Task", "<input type='text' name='title' required maxlength='120' placeholder='What needs doing?'>")
                + field("Details", "<textarea name='body' rows='2' maxlength='800' placeholder='Optional detail'></textarea>")
                + "<button type='submit' class='inline-flex w-full justify-center items-center gap-2 rounded-xl bg-amber-500 px-4 py-2.5 text-sm font-bold text-black hover:bg-amber-400'>"
                + "<span class='material-symbols-outlined text-[18px]'>assignment_add</span>Assign Task</button>"
                + "</form>";

        String chatForm = "<form method='post' action='/maintenance/staff/chat' class='flex flex-col sm:flex-row gap-2 rounded-xl border border-slate-800/80 bg-slate-950/25 p-3'>"
                + "<input type='hidden' name='server_id' value='" + serverId + "'>"
                + "<input type='text' name='message' required maxlength='600' placeholder='Staff chat message' class='min-w-0 flex-1'>"
                + "<button type='submit' class='inline-flex justify-center items-center gap-2 rounded-xl border border-cyan-500/30 bg-cyan-500/10 px-4 py-2 text-sm font-bold text-cyan-200 hover:bg-cyan-500 hover:text-black'>"
                + "<span class='material-symbols-outlined text-[18px]'>send</span>Send</button>"
                + "</form>";

        return panel("Staff Workflow", "groups",
                "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Tickets", stats.openTickets() + " Open")
                        + metric("Appeals", stats.pendingAppeals() + " Pending")
                        + metric("Tasks", stats.openTasks() + " Active")
                        + metric("Staff", stats.activeStaff() + " Active")
                        + "</div>"
                        + "<div class='space-y-3'>"
                        + (canWrite ? noteForm + ticketForm + taskForm + chatForm : "")
                        + workflowSection("Review Queue", ticketRows(server, safeWorkflow.tickets(), canWrite))
                        + workflowSection("Task Board", taskRows(server, safeWorkflow.tasks(), canWrite))
                        + workflowSection("Moderator Notes", noteRows(safeWorkflow.notes()))
                        + workflowSection("Staff Chat", chatRows(safeWorkflow.chat()))
                        + "</div>");
    }

    private static String workflowSection(String title, String rows) {
        return "<div class='rounded-xl border border-slate-800/80 bg-slate-950/20 p-3'>"
                + "<div class='flex items-center justify-between gap-3 mb-2'>"
                + "<p class='text-xs uppercase tracking-wider text-slate-500'>" + escapeHtml(title) + "</p>"
                + "</div>"
                + "<div class='space-y-2'>"
                + rows
                + "</div>"
                + "</div>";
    }

    private static String ticketRows(DatabaseManager.ServerRecord server,
            List<StaffWorkflowManager.StaffTicket> tickets,
            boolean canWrite) {
        if (tickets == null || tickets.isEmpty()) {
            return emptyWorkflowRow("No queue items yet.");
        }
        StringBuilder rows = new StringBuilder();
        int shown = 0;
        for (StaffWorkflowManager.StaffTicket ticket : tickets) {
            if (shown >= 6) {
                break;
            }
            rows.append("<div class='rounded-xl border border-slate-800/80 bg-slate-950/35 p-3'>")
                    .append("<div class='flex flex-wrap items-start justify-between gap-3'>")
                    .append("<div class='min-w-0'>")
                    .append("<div class='flex flex-wrap items-center gap-2'>")
                    .append(statusPill(ticket.status()))
                    .append(priorityPill(ticket.priority()))
                    .append("<span class='text-[11px] text-slate-500'>")
                    .append(escapeHtml(labelize(ticket.type())))
                    .append("</span>")
                    .append("</div>")
                    .append("<p class='text-sm font-semibold text-slate-100 mt-1 truncate' title='")
                    .append(escapeHtml(ticket.title()))
                    .append("'>")
                    .append(escapeHtml(ticket.title()))
                    .append("</p>")
                    .append("<p class='text-xs text-slate-400 mt-1 line-clamp-2'>")
                    .append(escapeHtml(ticket.body()))
                    .append("</p>")
                    .append("<p class='text-[11px] text-slate-500 mt-2'>")
                    .append(escapeHtml(workflowMeta(ticket.author(), ticket.assignee(), ticket.targetPlayer(), ticket.updatedAt())))
                    .append("</p>")
                    .append("</div>")
                    .append("</div>");
            if (canWrite) {
                rows.append("<form method='post' action='/maintenance/staff/ticket-status' class='grid grid-cols-[1fr_auto] gap-2 mt-3'>")
                    .append("<input type='hidden' name='server_id' value='").append(server.id()).append("'>")
                    .append("<input type='hidden' name='ticket_id' value='").append(escapeHtml(ticket.id())).append("'>")
                    .append("<select name='status'>")
                    .append(statusOption("open", ticket.status()))
                    .append(statusOption("in_review", ticket.status()))
                    .append(statusOption("resolved", ticket.status()))
                    .append(statusOption("denied", ticket.status()))
                    .append("</select>")
                    .append("<button type='submit' class='inline-flex items-center justify-center rounded-lg border border-slate-700 bg-slate-950/40 px-3 text-xs font-semibold text-slate-300 hover:text-cyan-200 hover:border-cyan-400'>")
                    .append("<span class='material-symbols-outlined text-[16px]'>done</span></button>")
                    .append("</form>");
            }
            rows.append("</div>");
            shown++;
        }
        return rows.toString();
    }

    private static String taskRows(DatabaseManager.ServerRecord server,
            List<StaffWorkflowManager.StaffTask> tasks,
            boolean canWrite) {
        if (tasks == null || tasks.isEmpty()) {
            return emptyWorkflowRow("No assigned tasks yet.");
        }
        StringBuilder rows = new StringBuilder();
        int shown = 0;
        for (StaffWorkflowManager.StaffTask task : tasks) {
            if (shown >= 6) {
                break;
            }
            rows.append("<div class='rounded-xl border border-slate-800/80 bg-slate-950/35 p-3'>")
                    .append("<div class='flex flex-wrap items-start justify-between gap-3'>")
                    .append("<div class='min-w-0'>")
                    .append("<div class='flex flex-wrap items-center gap-2'>")
                    .append(statusPill(task.status()))
                    .append(task.dueAt().isBlank()
                            ? ""
                            : "<span class='text-[11px] text-slate-500'>Due " + escapeHtml(task.dueAt()) + "</span>")
                    .append("</div>")
                    .append("<p class='text-sm font-semibold text-slate-100 mt-1 truncate' title='")
                    .append(escapeHtml(task.title()))
                    .append("'>")
                    .append(escapeHtml(task.title()))
                    .append("</p>")
                    .append(task.body().isBlank()
                            ? ""
                            : "<p class='text-xs text-slate-400 mt-1 line-clamp-2'>" + escapeHtml(task.body()) + "</p>")
                    .append("<p class='text-[11px] text-slate-500 mt-2'>")
                    .append(escapeHtml(workflowMeta(task.author(), task.assignee(), "", task.updatedAt())))
                    .append("</p>")
                    .append("</div>")
                    .append("</div>");
            if (canWrite) {
                rows.append("<form method='post' action='/maintenance/staff/task-status' class='grid grid-cols-[1fr_auto] gap-2 mt-3'>")
                    .append("<input type='hidden' name='server_id' value='").append(server.id()).append("'>")
                    .append("<input type='hidden' name='task_id' value='").append(escapeHtml(task.id())).append("'>")
                    .append("<select name='status'>")
                    .append(statusOption("open", task.status()))
                    .append(statusOption("doing", task.status()))
                    .append(statusOption("done", task.status()))
                    .append("</select>")
                    .append("<button type='submit' class='inline-flex items-center justify-center rounded-lg border border-slate-700 bg-slate-950/40 px-3 text-xs font-semibold text-slate-300 hover:text-cyan-200 hover:border-cyan-400'>")
                    .append("<span class='material-symbols-outlined text-[16px]'>done</span></button>")
                    .append("</form>");
            }
            rows.append("</div>");
            shown++;
        }
        return rows.toString();
    }

    private static String noteRows(List<StaffWorkflowManager.StaffNote> notes) {
        if (notes == null || notes.isEmpty()) {
            return emptyWorkflowRow("No moderator notes yet.");
        }
        StringBuilder rows = new StringBuilder();
        int shown = 0;
        for (StaffWorkflowManager.StaffNote note : notes) {
            if (shown >= 5) {
                break;
            }
            rows.append("<div class='rounded-xl border border-slate-800/80 bg-slate-950/35 p-3'>")
                    .append("<div class='flex flex-wrap items-center justify-between gap-2'>")
                    .append("<div class='flex flex-wrap items-center gap-2'>")
                    .append("<span class='px-2 py-1 rounded-full border border-cyan-500/25 bg-cyan-500/10 text-[11px] font-semibold text-cyan-200'>")
                    .append(escapeHtml(labelize(note.category())))
                    .append("</span>")
                    .append(note.targetPlayer().isBlank()
                            ? ""
                            : "<span class='text-[11px] text-slate-500'>" + escapeHtml(note.targetPlayer()) + "</span>")
                    .append("</div>")
                    .append("<span class='text-[11px] text-slate-500'>")
                    .append(escapeHtml(workflowTime(note.timestamp())))
                    .append("</span>")
                    .append("</div>")
                    .append("<p class='text-xs text-slate-300 mt-2 line-clamp-3'>")
                    .append(escapeHtml(note.body()))
                    .append("</p>")
                    .append("<p class='text-[11px] text-slate-500 mt-2'>")
                    .append(escapeHtml(note.author()))
                    .append("</p>")
                    .append("</div>");
            shown++;
        }
        return rows.toString();
    }

    private static String chatRows(List<StaffWorkflowManager.StaffChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return emptyWorkflowRow("No staff chat messages yet.");
        }
        StringBuilder rows = new StringBuilder();
        int shown = 0;
        for (StaffWorkflowManager.StaffChatMessage message : messages) {
            if (shown >= 5) {
                break;
            }
            rows.append("<div class='rounded-xl border border-slate-800/80 bg-slate-950/35 px-3 py-2'>")
                    .append("<div class='flex flex-wrap items-center justify-between gap-2'>")
                    .append("<span class='text-xs font-semibold text-slate-200'>")
                    .append(escapeHtml(message.author()))
                    .append("</span>")
                    .append("<span class='text-[11px] text-slate-500'>")
                    .append(escapeHtml(workflowTime(message.timestamp())))
                    .append("</span>")
                    .append("</div>")
                    .append("<p class='text-xs text-slate-400 mt-1'>")
                    .append(escapeHtml(message.message()))
                    .append("</p>")
                    .append("</div>");
            shown++;
        }
        return rows.toString();
    }

    private static String emptyWorkflowRow(String label) {
        return "<div class='rounded-lg border border-slate-800/80 bg-slate-950/40 px-3 py-4 text-center text-xs text-slate-500'>"
                + escapeHtml(label)
                + "</div>";
    }

    private static String statusOption(String value, String selectedValue) {
        return "<option value='" + escapeHtml(value) + "'"
                + (value.equalsIgnoreCase(selectedValue == null ? "" : selectedValue) ? " selected" : "")
                + ">"
                + escapeHtml(labelize(value))
                + "</option>";
    }

    private static String statusPill(String status) {
        String value = status == null ? "" : status;
        String color = switch (value) {
            case "resolved", "done" -> "border-emerald-500/25 bg-emerald-500/10 text-emerald-300";
            case "denied", "closed" -> "border-rose-500/25 bg-rose-500/10 text-rose-300";
            case "in_review", "doing" -> "border-cyan-500/25 bg-cyan-500/10 text-cyan-300";
            default -> "border-slate-600/40 bg-slate-800/40 text-slate-300";
        };
        return "<span class='px-2 py-1 rounded-full border text-[11px] font-semibold " + color + "'>"
                + escapeHtml(labelize(value))
                + "</span>";
    }

    private static String priorityPill(String priority) {
        String value = priority == null ? "" : priority;
        String color = switch (value) {
            case "urgent" -> "border-rose-500/25 bg-rose-500/10 text-rose-300";
            case "high" -> "border-amber-500/25 bg-amber-500/10 text-amber-300";
            case "low" -> "border-slate-600/40 bg-slate-800/40 text-slate-400";
            default -> "border-emerald-500/20 bg-emerald-500/10 text-emerald-300";
        };
        return "<span class='px-2 py-1 rounded-full border text-[11px] font-semibold " + color + "'>"
                + escapeHtml(labelize(value))
                + "</span>";
    }

    private static String workflowMeta(String author, String assignee, String targetPlayer, long updatedAt) {
        StringBuilder meta = new StringBuilder();
        if (author != null && !author.isBlank()) {
            meta.append(author);
        }
        if (assignee != null && !assignee.isBlank()) {
            if (!meta.isEmpty()) {
                meta.append(" -> ");
            }
            meta.append(assignee);
        }
        if (targetPlayer != null && !targetPlayer.isBlank()) {
            if (!meta.isEmpty()) {
                meta.append(" - ");
            }
            meta.append(targetPlayer);
        }
        if (!meta.isEmpty()) {
            meta.append(" - ");
        }
        meta.append(workflowTime(updatedAt));
        return meta.toString();
    }

    private static String workflowTime(long millis) {
        return notificationTime(millis);
    }

    private static String labelize(String value) {
        String normalized = value == null || value.isBlank() ? "open" : value.trim().replace('-', '_');
        String[] parts = normalized.split("_+");
        StringBuilder label = new StringBuilder();
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            if (!label.isEmpty()) {
                label.append(' ');
            }
            label.append(part.substring(0, 1).toUpperCase(Locale.ROOT));
            if (part.length() > 1) {
                label.append(part.substring(1).toLowerCase(Locale.ROOT));
            }
        }
        return label.isEmpty() ? "Open" : label.toString();
    }

    private static String playerPanel(Snapshot snapshot, ServerInsightsManager.ServerInsights insights) {
        LogSummary logs = snapshot.logSummary();
        ServerInsightsManager.PlayerAnalytics players = insights == null
                ? ServerInsightsManager.PlayerAnalytics.empty()
                : insights.players();
        int churn = Math.max(players.churn(), Math.max(0, logs.leaves() - logs.joins()));
        return panel("Player Intelligence", "monitoring",
                "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Unique Seen", String.valueOf(Math.max(logs.uniquePlayers(), players.uniquePlayers())))
                        + metric("New", String.valueOf(players.newPlayers()))
                        + metric("Returning", String.valueOf(players.returningPlayers()))
                        + metric("Churn", String.valueOf(churn))
                        + "</div>"
                        + "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Avg Session", durationLabel(players.averageSessionMs()))
                        + metric("Peak Hour", players.peakHour())
                        + metric("Joins", String.valueOf(Math.max(logs.joins(), players.joins())))
                        + metric("Leaves", String.valueOf(Math.max(logs.leaves(), players.leaves())))
                        + "</div>"
                        + "<div class='dash-mini-chart' aria-hidden='true'>"
                        + bar("Growth", percentOf(players.newPlayers(), Math.max(1, players.uniquePlayers())))
                        + bar("Retention", percentOf(players.returningPlayers(), Math.max(1, players.uniquePlayers())))
                        + bar("Activity", Math.min(100, Math.max(12, Math.max(logs.joins(), players.joins()) * 5)))
                        + "</div>"
                        + heatmap(players.heatmap())
                        + topPlayers(players.topPlayers()));
    }

    private static String performancePanel(Snapshot snapshot, ServerInsightsManager.ServerInsights insights) {
        ServerStateCache.ServerStateSnapshot live = snapshot.live();
        ServerInsightsManager.PerformanceProfile profile = insights == null
                ? ServerInsightsManager.PerformanceProfile.empty()
                : insights.performance();
        double ramPct = live.ramMaxMb() > 0 ? (live.ramUsedMb() * 100.0d / live.ramMaxMb()) : 0.0d;
        double mspt = live.tps() > 0.0d ? 1000.0d / Math.max(1.0d, Math.min(20.0d, live.tps())) : 0.0d;
        DiskInfo disk = snapshot.disk();
        return panel("Performance Profiler", "speed",
                "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("TPS", formatOne(live.tps()))
                        + metric("MSPT", live.tps() > 0 ? formatOne(mspt) : "--")
                        + metric("Memory", live.ramMaxMb() > 0 ? Math.round(ramPct) + "%" : "Unknown")
                        + metric("Disk Free", disk == null ? "Unknown" : disk.freeLabel())
                        + "</div>"
                        + "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("Avg TPS", profile.sampleCount() > 0 ? formatOne(profile.averageTps()) : "Learning")
                        + metric("Min TPS", profile.minTps() > 0.0d ? formatOne(profile.minTps()) : "Learning")
                        + metric("Peak MSPT", profile.maxMspt() > 0.0d ? formatOne(profile.maxMspt()) : "Learning")
                        + metric("RAM Trend", profile.memoryTrend())
                        + "</div>"
                        + "<div class='dash-mini-chart' aria-hidden='true'>"
                        + bar("TPS", profile.sampleCount() > 0
                                ? (int) Math.round(Math.min(100.0d, profile.averageTps() * 5.0d))
                                : (int) Math.round(Math.min(100.0d, live.tps() * 5.0d)))
                        + bar("CPU", (int) Math.round(Math.min(100.0d, profile.averageCpu())))
                        + bar("RAM", (int) Math.round(Math.min(100.0d,
                                profile.sampleCount() > 0 ? profile.latestRamPct() : ramPct)))
                        + bar("Disk", disk == null ? 0 : (int) Math.round(Math.max(0.0d, 100.0d - disk.usedPercent())))
                        + "</div>"
                        + profilerWarnings(profile)
                        + metricHistory(profile)
                        + "<p class='text-xs text-slate-500 mt-3'>Retains rolling TPS, MSPT, CPU, RAM, and disk samples when this server is inspected.</p>");
    }

    private static String heatmap(List<ServerInsightsManager.HourBucket> buckets) {
        List<ServerInsightsManager.HourBucket> safeBuckets = buckets == null ? List.of() : buckets;
        if (safeBuckets.isEmpty()) {
            return "<div class='rounded-xl border border-slate-800/80 bg-slate-950/25 p-3 mt-4 text-xs text-slate-500 text-center'>"
                    + "Playtime heatmap starts filling after join events are observed."
                    + "</div>";
        }
        int max = safeBuckets.stream().mapToInt(ServerInsightsManager.HourBucket::joins).max().orElse(0);
        StringBuilder bars = new StringBuilder();
        for (ServerInsightsManager.HourBucket bucket : safeBuckets) {
            int height = max <= 0 ? 6 : Math.max(6, (int) Math.round(bucket.joins() * 100.0d / max));
            bars.append("<div class='dash-hour' title='")
                    .append(String.format(Locale.ROOT, "%02d:00 - %d joins", bucket.hour(), bucket.joins()))
                    .append("'>")
                    .append("<span style='height:")
                    .append(height)
                    .append("%'></span>")
                    .append("</div>");
        }
        return "<div class='rounded-xl border border-slate-800/80 bg-slate-950/25 p-3 mt-4'>"
                + "<div class='flex items-center justify-between gap-3 mb-2'>"
                + "<p class='text-xs uppercase tracking-wider text-slate-500'>Peak Hours</p>"
                + "<span class='text-[11px] text-slate-500'>24h joins</span>"
                + "</div>"
                + "<div class='dash-heatmap' aria-hidden='true'>"
                + bars
                + "</div>"
                + "</div>";
    }

    private static String topPlayers(List<ServerInsightsManager.PlayerActivity> topPlayers) {
        List<ServerInsightsManager.PlayerActivity> players = topPlayers == null ? List.of() : topPlayers;
        if (players.isEmpty()) {
            return "<div class='rounded-xl border border-slate-800/80 bg-slate-950/25 p-3 mt-3 text-xs text-slate-500 text-center'>"
                    + "Most-active players appear after complete join/leave sessions are observed."
                    + "</div>";
        }
        StringBuilder rows = new StringBuilder();
        for (ServerInsightsManager.PlayerActivity player : players) {
            rows.append("<div class='flex items-center justify-between gap-3 rounded-lg bg-slate-950/35 border border-slate-800/80 px-3 py-2'>")
                    .append("<div class='min-w-0'>")
                    .append("<p class='text-sm font-semibold text-slate-200 truncate'>")
                    .append(escapeHtml(player.name()))
                    .append("</p>")
                    .append("<p class='text-[11px] text-slate-500'>")
                    .append(player.joins())
                    .append(" joins - ")
                    .append(player.completedSessions())
                    .append(" sessions</p>")
                    .append("</div>")
                    .append("<span class='text-xs text-cyan-300 whitespace-nowrap'>")
                    .append(escapeHtml(durationLabel(player.totalSessionMs())))
                    .append("</span>")
                    .append("</div>");
        }
        return "<div class='mt-3 space-y-2'>"
                + rows
                + "</div>";
    }

    private static String profilerWarnings(ServerInsightsManager.PerformanceProfile profile) {
        if (profile == null || profile.warnings().isEmpty()) {
            return "<div class='rounded-xl border border-emerald-500/20 bg-emerald-500/10 p-3 mt-4'>"
                    + "<div class='flex items-center justify-between gap-3'>"
                    + "<span class='text-sm font-semibold text-slate-100'>No retained lag warnings</span>"
                    + "<span class='material-symbols-outlined text-[18px] text-emerald-300'>check_circle</span>"
                    + "</div>"
                    + "<p class='text-xs text-slate-400 mt-1'>TPS, MSPT, CPU, RAM, and disk history look calm so far.</p>"
                    + "</div>";
        }
        StringBuilder rows = new StringBuilder();
        for (String warning : profile.warnings()) {
            rows.append("<div class='rounded-xl border border-amber-500/25 bg-amber-500/10 p-3'>")
                    .append("<div class='flex items-center justify-between gap-3'>")
                    .append("<span class='text-sm font-semibold text-slate-100'>Profiler warning</span>")
                    .append("<span class='material-symbols-outlined text-[18px] text-amber-300'>warning</span>")
                    .append("</div>")
                    .append("<p class='text-xs text-slate-400 mt-1'>")
                    .append(escapeHtml(warning))
                    .append("</p>")
                    .append("</div>");
        }
        return "<div class='space-y-2 mt-4'>"
                + rows
                + "</div>";
    }

    private static String metricHistory(ServerInsightsManager.PerformanceProfile profile) {
        if (profile == null || profile.recent().isEmpty()) {
            return "<div class='rounded-xl border border-slate-800/80 bg-slate-950/25 p-3 mt-3 text-xs text-slate-500 text-center'>"
                    + "Rolling profiler history starts after live samples are captured."
                    + "</div>";
        }
        StringBuilder rows = new StringBuilder();
        for (ServerInsightsManager.MetricPoint point : profile.recent()) {
            rows.append("<div class='grid grid-cols-4 gap-2 rounded-lg bg-slate-950/35 border border-slate-800/80 px-3 py-2 text-[11px]'>")
                    .append("<span class='text-slate-500'>")
                    .append(escapeHtml(ServerInsightsManager.timeLabel(point.timestamp())))
                    .append("</span>")
                    .append("<span class='text-cyan-300'>")
                    .append(escapeHtml(formatOne(point.tps())))
                    .append(" TPS</span>")
                    .append("<span class='text-amber-300'>")
                    .append(escapeHtml(formatOne(point.mspt())))
                    .append(" ms</span>")
                    .append("<span class='text-slate-300'>")
                    .append(Math.round(point.ramPct()))
                    .append("% RAM</span>")
                    .append("</div>");
        }
        return "<div class='mt-3 space-y-2'>"
                + rows
                + "</div>";
    }

    private static String alertTargetPanel() {
        int discordTargets = NeoDash.getDiscordWebhookManager() == null
                ? 0 : NeoDash.getDiscordWebhookManager().getWebhooks().size();
        return panel("Notification Targets", "notifications_active",
                "<div class='grid grid-cols-2 gap-3 mb-4'>"
                        + metric("NeoDash center", "Active")
                        + metric("Discord", discordTargets + " configured")
                        + metric("Smart alerts", "Active")
                        + metric("Google Drive", "Optional")
                        + "</div>"
                        + "<p class='text-sm text-slate-400 mb-3'>Smart alerts are always retained in NeoDash. Discord subscriptions and Google Drive backup delivery are configured in the delivery center.</p>"
                        + "<a href='/notifications' class='inline-flex items-center gap-2 text-sm font-bold text-cyan-300 hover:underline'>Configure delivery<span class='material-symbols-outlined text-[18px]'>arrow_forward</span></a>");
    }

    private static Snapshot scan(DatabaseManager.ServerRecord server, Path root) {
        Path normalizedRoot = root == null ? Path.of(".").toAbsolutePath().normalize() : root.toAbsolutePath().normalize();
        boolean rootExists = Files.isDirectory(normalizedRoot);
        ServerStateCache.ServerStateSnapshot live = ServerStateCache.getSnapshot(server.id(), server);
        List<String> logLines = rootExists ? tailLog(normalizedRoot, 1200) : List.of();
        String serverType = inferServerType(server, normalizedRoot);
        String loader = loaderFor(serverType);
        String destinationFolder = destinationFolder(serverType);
        String minecraftVersion = inferMinecraftVersion(server, logLines);
        return new Snapshot(
                normalizedRoot,
                rootExists,
                rootExists ? listWorlds(normalizedRoot) : List.of(),
                rootExists ? listBackups(normalizedRoot) : List.of(),
                rootExists ? listRestorePoints(normalizedRoot) : List.of(),
                rootExists ? listJars(normalizedRoot.resolve(destinationFolder)) : List.of(),
                rootExists ? findLatestCrash(normalizedRoot) : null,
                summarizeLogs(logLines),
                rootExists ? diskInfo(normalizedRoot) : null,
                serverType,
                loader,
                destinationFolder,
                minecraftVersion,
                live,
                auditCount());
    }

    private static List<AlertItem> buildAlerts(Snapshot snapshot) {
        List<AlertItem> alerts = new ArrayList<>();
        ServerStateCache.ServerStateSnapshot live = snapshot.live();
        if (!snapshot.rootExists()) {
            alerts.add(new AlertItem("danger", "Server root missing", "NeoDash cannot access the configured path.", "folder_off"));
        }
        if (live.online() && live.tps() > 0.0d && live.tps() < 18.0d) {
            alerts.add(new AlertItem("danger", "TPS below target", "TPS is " + formatOne(live.tps()) + " and needs attention.", "speed"));
        }
        if (live.ramMaxMb() > 0) {
            double ramPct = live.ramUsedMb() * 100.0d / live.ramMaxMb();
            if (ramPct >= 85.0d) {
                alerts.add(new AlertItem("warn", "Memory pressure", "RAM is at " + Math.round(ramPct) + "%.", "memory"));
            }
        }
        if (snapshot.disk() != null && (snapshot.disk().usedPercent() >= 90.0d || snapshot.disk().freeBytes() < 5L * 1024L * 1024L * 1024L)) {
            alerts.add(new AlertItem("danger", "Disk almost full", snapshot.disk().freeLabel() + " free on the server volume.", "storage"));
        }
        if (snapshot.latestCrash() != null) {
            alerts.add(new AlertItem("danger", "Crash report detected", snapshot.latestCrash().fileName(), "bug_report"));
        }
        if (snapshot.logSummary().errors() > 0) {
            alerts.add(new AlertItem("warn", "Console errors", snapshot.logSummary().errors() + " errors in latest log window.", "terminal"));
        }
        if (snapshot.logSummary().warnings() >= 15) {
            alerts.add(new AlertItem("warn", "Warning spike", snapshot.logSummary().warnings() + " warnings in latest log window.", "warning"));
        }
        if (snapshot.backups().isEmpty()) {
            alerts.add(new AlertItem("warn", "No backups", "Create the first verified restore point.", "cloud_upload"));
        }
        return alerts;
    }

    private static int riskScore(List<AlertItem> alerts) {
        int score = 0;
        for (AlertItem alert : alerts) {
            score += "danger".equals(alert.level()) ? 24 : 12;
        }
        return Math.min(100, score);
    }

    private static List<Path> listWorlds(Path root) {
        List<Path> worlds = new ArrayList<>();
        try (Stream<Path> stream = Files.list(root)) {
            stream.filter(path -> !Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> {
                        String name = fileName(path).toLowerCase(Locale.ROOT);
                        return Files.exists(path.resolve("level.dat"))
                                || name.equals("world")
                                || name.equals("world_nether")
                                || name.equals("world_the_end")
                                || name.startsWith("world-");
                    })
                    .sorted(Comparator.comparing(path -> fileName(path).toLowerCase(Locale.ROOT)))
                    .forEach(worlds::add);
        } catch (IOException ignored) {
        }
        return worlds;
    }

    private static List<Path> listBackups(Path root) {
        List<Path> backups = new ArrayList<>();
        List<Path> dirs = List.of(
                root.resolve(".neodash").resolve("backups"),
                root.resolve("backups"));
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(path -> !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                        .filter(path -> fileName(path).toLowerCase(Locale.ROOT).endsWith(".zip"))
                        .forEach(backups::add);
            } catch (IOException ignored) {
            }
        }
        backups.sort(Comparator.comparingLong(MaintenancePage::modifiedMillis).reversed());
        return backups;
    }

    private static List<Path> listRestorePoints(Path root) {
        Path restoreDir = root.resolve(".neodash").resolve("restore-points");
        if (!Files.isDirectory(restoreDir)) {
            return List.of();
        }
        List<Path> points = new ArrayList<>();
        try (Stream<Path> stream = Files.list(restoreDir)) {
            stream.sorted(Comparator.comparingLong(MaintenancePage::modifiedMillis).reversed())
                    .forEach(points::add);
        } catch (IOException ignored) {
        }
        return points;
    }

    private static List<JarInfo> listJars(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<JarInfo> jars = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(path -> !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> fileName(path).toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted(Comparator.comparing(path -> fileName(path).toLowerCase(Locale.ROOT)))
                    .forEach(path -> jars.add(new JarInfo(fileName(path), sizeLabel(size(path)))));
        } catch (IOException ignored) {
        }
        return jars;
    }

    private static CrashReport findLatestCrash(Path root) {
        Path crashDir = root.resolve("crash-reports");
        if (!Files.isDirectory(crashDir)) {
            return null;
        }
        Optional<Path> latest;
        try (Stream<Path> stream = Files.list(crashDir)) {
            latest = stream.filter(path -> !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> fileName(path).toLowerCase(Locale.ROOT).endsWith(".txt"))
                    .max(Comparator.comparingLong(MaintenancePage::modifiedMillis));
        } catch (IOException ignored) {
            latest = Optional.empty();
        }
        if (latest.isEmpty()) {
            return null;
        }
        if (System.currentTimeMillis() - modifiedMillis(latest.get()) > FRESH_CRASH_WINDOW_MS) {
            return null;
        }
        List<String> lines = readFirstLines(latest.get(), 260);
        String cause = "Unknown crash";
        String fix = "Open the crash report, remove the last changed mod or plugin, then retry with matching Java and Minecraft versions.";
        for (String line : lines) {
            String trimmed = line == null ? "" : line.trim();
            if (trimmed.startsWith("Description:")) {
                cause = trimmed.substring("Description:".length()).trim();
            }
            if (trimmed.startsWith("Caused by:")) {
                cause = trimmed.substring("Caused by:".length()).trim();
                break;
            }
        }
        String lower = String.join("\n", lines).toLowerCase(Locale.ROOT);
        if (lower.contains("unsupportedclassversionerror") || lower.contains("java.lang.classversionerror")) {
            fix = "Use the Java version required by this Minecraft/mod loader version, then restart from the start script.";
        } else if (lower.contains("mixin") || lower.contains("modloadingexception")) {
            fix = "Check the named mod, install missing dependencies, and make sure every jar matches this loader and Minecraft version.";
        } else if (lower.contains("outofmemoryerror")) {
            fix = "Increase max memory, lower view distance, and inspect large worlds or leaking plugins before restarting.";
        } else if (lower.contains("duplicate") || lower.contains("already exists")) {
            fix = "Remove duplicate plugin/mod jars and keep only one version of the affected dependency.";
        }
        return new CrashReport(fileName(latest.get()), modified(latest.get()), cause, fix);
    }

    private static LogSummary summarizeLogs(List<String> lines) {
        int errors = 0;
        int warnings = 0;
        int joins = 0;
        int leaves = 0;
        Set<String> players = new HashSet<>();
        for (String line : lines) {
            String lower = line == null ? "" : line.toLowerCase(Locale.ROOT);
            if (lower.contains(" error ") || lower.contains("[error]") || lower.contains("exception")) {
                errors++;
            }
            if (lower.contains(" warn ") || lower.contains("[warn]") || lower.contains("warning")) {
                warnings++;
            }
            Matcher join = JOIN_PATTERN.matcher(line == null ? "" : line);
            if (join.find()) {
                joins++;
                players.add(join.group(1));
            }
            Matcher leave = LEAVE_PATTERN.matcher(line == null ? "" : line);
            if (leave.find()) {
                leaves++;
                players.add(leave.group(1));
            }
        }
        return new LogSummary(errors, warnings, joins, leaves, players.size());
    }

    private static List<String> tailLog(Path root, int maxLines) {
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

    private static List<String> readFirstLines(Path path, int maxLines) {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null && lines.size() < maxLines) {
                lines.add(line);
            }
        } catch (IOException ignored) {
        }
        return lines;
    }

    private static DiskInfo diskInfo(Path root) {
        try {
            FileStore store = Files.getFileStore(root);
            long total = store.getTotalSpace();
            long free = store.getUsableSpace();
            double usedPercent = total <= 0 ? 0.0d : ((total - free) * 100.0d / total);
            return new DiskInfo(total, free, usedPercent, sizeLabel(free));
        } catch (IOException ex) {
            return null;
        }
    }

    private static int auditCount() {
        AuditDataManager audit = NeoDash.getAuditDataManager();
        return audit == null ? 0 : audit.countLogs();
    }

    private static String inferMinecraftVersion(DatabaseManager.ServerRecord server, List<String> logLines) {
        for (int i = logLines.size() - 1; i >= 0; i--) {
            Matcher matcher = MC_VERSION_PATTERN.matcher(logLines.get(i));
            if (matcher.find()) {
                return matcher.group(1).trim();
            }
        }
        String combined = (server.startCommand() == null ? "" : server.startCommand()) + " "
                + (server.pathToDir() == null ? "" : server.pathToDir());
        Matcher fallback = VERSION_FALLBACK_PATTERN.matcher(combined);
        return fallback.find() ? fallback.group(1) : "";
    }

    private static String inferServerType(DatabaseManager.ServerRecord server, Path root) {
        if (dash.pumpkin.PumpkinServer.is(root)) return "PUMPKIN";
        String combined = (server.name() == null ? "" : server.name()) + " "
                + (server.pathToDir() == null ? "" : server.pathToDir()) + " "
                + (server.startCommand() == null ? "" : server.startCommand());
        String lower = combined.toLowerCase(Locale.ROOT);
        if (lower.contains("neoforge")) return "NEOFORGE";
        if (lower.contains("forge")) return "FORGE";
        if (lower.contains("fabric")) return "FABRIC";
        if (lower.contains("quilt")) return "QUILT";
        if (lower.contains("paper")) return "PAPER";
        if (lower.contains("purpur")) return "PURPUR";
        if (lower.contains("spigot")) return "SPIGOT";
        if (lower.contains("bukkit")) return "BUKKIT";
        if (Files.isDirectory(root.resolve("mods"))) return "FABRIC";
        if (Files.isDirectory(root.resolve("plugins"))) return "PAPER";
        return "VANILLA";
    }

    private static String loaderFor(String serverType) {
        return switch (serverType == null ? "" : serverType.toUpperCase(Locale.ROOT)) {
            case "FABRIC" -> "fabric";
            case "QUILT" -> "quilt";
            case "NEOFORGE" -> "neoforge";
            case "FORGE" -> "forge";
            case "SPIGOT" -> "spigot";
            case "BUKKIT" -> "bukkit";
            case "PURPUR" -> "purpur";
            case "PAPER", "PUMPKIN" -> "paper";
            default -> "vanilla";
        };
    }

    private static String destinationFolder(String serverType) {
        String type = serverType == null ? "" : serverType.toUpperCase(Locale.ROOT);
        return switch (type) {
            case "FABRIC", "QUILT", "NEOFORGE", "FORGE" -> "mods";
            default -> "plugins";
        };
    }

    private static String panel(String title, String icon, String body) {
        return "<article class='nd-mt-panel' style='background:var(--scl);border-radius:32px;padding:20px;display:flex;flex-direction:column;gap:14px;min-width:0'>"
                + "<div style='display:flex;align-items:center;gap:12px'><span class='material-symbols-rounded' style='color:var(--p)'>" + escapeHtml(icon) + "</span>"
                + "<div style='flex:1;font-size:18px;font-weight:700'>" + escapeHtml(title) + "</div></div>"
                + "<div style='display:flex;flex-direction:column;gap:12px;min-width:0'>" + body + "</div></article>";
    }

    private static String metric(String label, String value) {
        return metric(label, value, true);
    }

    private static String metric(String label, String value, boolean escapeValue) {
        return "<div style='background:var(--bg);border-radius:20px;padding:12px 14px;min-width:0'>"
                + "<div style='font-size:12px;color:var(--onv)'>" + escapeHtml(label) + "</div>"
                + "<div style='font-size:15px;font-weight:700;margin-top:2px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis' title='" + escapeHtml(stripTags(value)) + "'>"
                + (escapeValue ? escapeHtml(value) : value) + "</div></div>";
    }

    private static String field(String label, String control) {
        return Nd.field(label, control, null);
    }

    private static String linkButton(String href, String label, String icon) {
        return "<a href='" + href + "' class='m3b' style='height:48px;padding:0 16px;border-radius:24px;border:1px solid var(--ol);color:var(--p);font-size:14px;font-weight:600;display:inline-flex;align-items:center;justify-content:center;gap:6px;text-decoration:none'>"
                + "<span class='material-symbols-rounded' style='font-size:18px'>" + escapeHtml(icon) + "</span>" + escapeHtml(label) + "</a>";
    }

    private static String workflowRow(String label, String detail) {
        return "<div style='display:flex;align-items:center;justify-content:space-between;gap:12px;border-radius:16px;background:var(--bg);padding:10px 14px'>"
                + "<span style='font-weight:600'>" + escapeHtml(label) + "</span><span style='font-size:12px;color:var(--onv)'>" + escapeHtml(detail) + "</span></div>";
    }

    private static String bar(String label, int percent) {
        int clamped = Math.max(0, Math.min(100, percent));
        return "<div style='display:flex;flex-direction:column;gap:4px'><div style='display:flex;justify-content:space-between;font-size:12px;color:var(--onv)'><span>" + escapeHtml(label) + "</span><span>" + clamped + "%</span></div>"
                + "<div style='height:8px;border-radius:4px;background:var(--sch);overflow:hidden'><div class='dash-bar' style='height:100%;border-radius:4px;background:var(--p);--dash-bar:" + (clamped / 100.0) + "'></div></div></div>";
    }

    private static int percentOf(int value, int total) {
        if (total <= 0) {
            return 0;
        }
        return Math.max(0, Math.min(100, (int) Math.round(value * 100.0d / total)));
    }

    private static String durationLabel(long millis) {
        if (millis <= 0L) {
            return "Learning";
        }
        long minutes = Math.max(1L, millis / 60_000L);
        long hours = minutes / 60L;
        long remainder = minutes % 60L;
        if (hours <= 0L) {
            return minutes + "m";
        }
        return hours + "h " + remainder + "m";
    }

    private static String pageStyles() {
        return "<style>"
                + ".nd-mt .dash-bar{width:100%;transform:scaleX(0);transform-origin:left;transition:transform .6s var(--std)}.nd-mt[data-bars-ready] .dash-bar{transform:scaleX(var(--dash-bar))}"
                + ".nd-mt .dash-heatmap{display:grid;grid-template-columns:repeat(24,minmax(3px,1fr));gap:3px;height:58px;align-items:end}"
                + ".nd-mt .dash-hour{height:100%;display:flex;align-items:end;min-width:0}"
                + ".nd-mt .dash-hour span{display:block;width:100%;min-height:5px;border-radius:999px;background:var(--p);opacity:.35;transform-origin:bottom;transform:scaleY(.35);transition:transform .7s cubic-bezier(.16,1,.3,1),opacity .5s ease}"
                + ".nd-mt[data-bars-ready] .dash-hour span{transform:scaleY(1);opacity:.9}.nd-mt .dash-mini-chart{display:grid;gap:.65rem}"
                // layout utilities the panels use (extracted from the retired Tailwind bundle) — nd-mt-utilities
                + ".nd-mt .mb-1{margin-bottom:.25rem}.nd-mt .mb-2{margin-bottom:.5rem}.nd-mt .mb-3{margin-bottom:.75rem}.nd-mt .mb-4{margin-bottom:1rem}.nd-mt .mt-1{margin-top:.25rem}.nd-mt .mt-2{margin-top:.5rem}.nd-mt .mt-3{margin-top:.75rem}.nd-mt .mt-4{margin-top:1rem}.nd-mt .line-clamp-2{-webkit-line-clamp:2}.nd-mt .line-clamp-2{overflow:hidden;display:-webkit-box;-webkit-box-orient:vertical}.nd-mt .line-clamp-3{overflow:hidden;display:-webkit-box;-webkit-box-orient:vertical}.nd-mt .line-clamp-3{-webkit-line-clamp:3}.nd-mt .flex{display:flex}.nd-mt .inline-flex{display:inline-flex}.nd-mt .grid{display:grid}.nd-mt .w-full{width:100%}.nd-mt .min-w-0{min-width:0}.nd-mt .max-w-\\[190px\\]{max-width:190px}.nd-mt .flex-1{flex:1 1 0%}.nd-mt .grid-cols-1{grid-template-columns:repeat(1,minmax(0,1fr))}.nd-mt .grid-cols-2{grid-template-columns:repeat(2,minmax(0,1fr))}.nd-mt .grid-cols-4{grid-template-columns:repeat(4,minmax(0,1fr))}.nd-mt .grid-cols-\\[1fr_auto\\]{grid-template-columns:1fr auto}.nd-mt .flex-col{flex-direction:column}.nd-mt .flex-wrap{flex-wrap:wrap}.nd-mt .items-start{align-items:flex-start}.nd-mt .items-center{align-items:center}.nd-mt .justify-center{justify-content:center}.nd-mt .justify-between{justify-content:space-between}.nd-mt .gap-2{gap:.5rem}.nd-mt .gap-3{gap:.75rem}.nd-mt .overflow-x-auto{overflow-x:auto}.nd-mt .truncate{overflow:hidden;text-overflow:ellipsis}.nd-mt .truncate{white-space:nowrap}.nd-mt .whitespace-nowrap{white-space:nowrap}.nd-mt .rounded-full{border-radius:9999px}.nd-mt .rounded-lg{border-radius:.5rem}.nd-mt .rounded-xl{border-radius:.75rem}.nd-mt .border{border-width:1px}.nd-mt .border-b{border-bottom-width:1px}.nd-mt .p-3{padding:.75rem}.nd-mt .p-4{padding:1rem}.nd-mt .px-2{padding-left:.5rem;padding-right:.5rem}.nd-mt .px-2\\.5{padding-left:.625rem;padding-right:.625rem}.nd-mt .px-3{padding-left:.75rem;padding-right:.75rem}.nd-mt .px-4{padding-left:1rem;padding-right:1rem}.nd-mt .py-1{padding-top:.25rem;padding-bottom:.25rem}.nd-mt .py-2{padding-top:.5rem;padding-bottom:.5rem}.nd-mt .py-2\\.5{padding-top:.625rem;padding-bottom:.625rem}.nd-mt .py-3{padding-top:.75rem;padding-bottom:.75rem}.nd-mt .py-4{padding-top:1rem;padding-bottom:1rem}.nd-mt .py-5{padding-top:1.25rem;padding-bottom:1.25rem}.nd-mt .py-7{padding-top:1.75rem;padding-bottom:1.75rem}.nd-mt .text-left{text-align:left}.nd-mt .text-center{text-align:center}.nd-mt .text-right{text-align:right}.nd-mt .font-mono{font-family:JetBrains Mono,monospace}.nd-mt .text-\\[11px\\]{font-size:11px}.nd-mt .text-\\[16px\\]{font-size:16px}.nd-mt .text-\\[18px\\]{font-size:18px}.nd-mt .text-\\[20px\\]{font-size:20px}.nd-mt .text-lg{font-size:1.125rem;line-height:1.75rem}.nd-mt .text-sm{font-size:.875rem;line-height:1.25rem}.nd-mt .text-xs{font-size:.75rem;line-height:1rem}.nd-mt .font-bold{font-weight:700}.nd-mt .font-semibold{font-weight:600}.nd-mt .uppercase{text-transform:uppercase}.nd-mt .tracking-wider{letter-spacing:.05em}@media (min-width:640px){.nd-mt .sm\\:grid-cols-2{grid-template-columns:repeat(2,minmax(0,1fr))}.nd-mt .sm\\:flex-row{flex-direction:row}}.nd-mt .space-y-1>:not([hidden])~:not([hidden]){margin-top:.25rem}.nd-mt .space-y-2>:not([hidden])~:not([hidden]){margin-top:.5rem}.nd-mt .space-y-3>:not([hidden])~:not([hidden]){margin-top:.75rem}.nd-mt .space-y-4>:not([hidden])~:not([hidden]){margin-top:1rem}.nd-mt .space-y-5>:not([hidden])~:not([hidden]){margin-top:1.25rem}"
                // token bridge for the remaining utility classes inside the panels
                + ".nd-mt .bg-\\[\\#1e293b\\]{background:var(--scl)!important;border-color:transparent!important;box-shadow:none!important}"
                + ".nd-mt [class*='bg-slate-9'],.nd-mt .bg-slate-950{background:var(--bg)!important}.nd-mt .bg-slate-500{background:var(--olv)!important}"
                + ".nd-mt [class*='border-slate-']{border-color:transparent!important}"
                + ".nd-mt .text-white,.nd-mt .text-slate-100,.nd-mt .text-slate-200{color:var(--on)!important}"
                + ".nd-mt .text-slate-300,.nd-mt .text-slate-400,.nd-mt .text-slate-500{color:var(--onv)!important}"
                + ".nd-mt [class*='text-cyan-']{color:var(--p)!important}.nd-mt [class*='text-emerald-']{color:var(--ok)!important}"
                + ".nd-mt [class*='text-amber-']{color:var(--warn)!important}.nd-mt [class*='text-rose-']{color:var(--e)!important}"
                + ".nd-mt .bg-cyan-500,.nd-mt .bg-cyan-400,.nd-mt .bg-cyan-300{background:var(--p)!important;color:var(--op)!important}"
                + ".nd-mt .bg-emerald-500{background:var(--ok)!important;color:var(--op)!important}.nd-mt .bg-amber-500{background:var(--warn)!important;color:var(--op)!important}"
                + ".nd-mt [class*='bg-cyan-500/']{background:var(--sc2)!important;color:var(--osc2)}.nd-mt [class*='bg-emerald-500/']{background:var(--okc)!important;color:var(--onokc)}"
                + ".nd-mt [class*='bg-amber-500/']{background:var(--warnc)!important;color:var(--onwarnc)}.nd-mt [class*='bg-rose-500/']{background:var(--ec)!important;color:var(--oec)}"
                + ".nd-mt [class*='border-cyan-'],.nd-mt [class*='border-emerald-'],.nd-mt [class*='border-amber-'],.nd-mt [class*='border-rose-']{border-color:transparent!important}"
                + ".nd-mt .text-black{color:var(--op)!important}.nd-mt [class*='shadow-']{box-shadow:none!important}"
                + ".nd-mt .rounded-lg{border-radius:12px!important}.nd-mt .rounded-xl{border-radius:16px!important}.nd-mt .rounded-2xl{border-radius:28px!important}"
                + ".nd-mt a[class*='rounded-'],.nd-mt button[class*='rounded-']{border-radius:20px!important;min-height:36px;font-weight:600}"
                + ".nd-mt a[class*='border-slate-'],.nd-mt button[class*='border-slate-']{border-color:var(--olv)!important;background:transparent!important;color:var(--p)!important}"
                + ".nd-mt [class*='hover:'][class*='cyan']:hover,.nd-mt [class*='hover:'][class*='rose']:hover{filter:brightness(1.08)}"
                + ".nd-mt table{border-collapse:separate;border-spacing:0 4px;width:100%}.nd-mt th{color:var(--onv);font-size:12px;font-weight:600;text-align:left;padding:4px 10px}.nd-mt td{background:var(--bg);padding:8px 10px}"
                + ".nd-mt td:first-child{border-radius:14px 0 0 14px}.nd-mt td:last-child{border-radius:0 14px 14px 0}"
                + "</style>";
    }

    private static String pageScript() {
        return "<script>(function(){var root=document.querySelector('.nd-mt');if(!root)return;requestAnimationFrame(function(){root.setAttribute('data-bars-ready','1');});"
                + "var tabs=[].slice.call(root.querySelectorAll('[data-mt-tab]'));function show(id,anim){var n=tabs.length;tabs.forEach(function(t,i){var on=t.dataset.mtTab===id;t.setAttribute('aria-selected',on);t.style.background=on?'var(--p)':'var(--sch)';t.style.color=on?'var(--op)':'var(--onv)';t.style.borderRadius=on||n===1?'20px':i===0?'20px 6px 6px 20px':i===n-1?'6px 20px 20px 6px':'6px';});"
                + "[].forEach.call(root.querySelectorAll('[data-mt-panel]'),function(p){var on=p.dataset.mtPanel===id;p.hidden=!on;if(on&&anim)m3.panelIn(p);});"
                + "try{var u=new URL(location.href);if(id==='overview')u.searchParams.delete('tab');else u.searchParams.set('tab',id);history.replaceState(history.state,'',u.pathname+u.search);}catch(e){}m3.store('nd.mt.tab',id);}"
                + "tabs.forEach(function(t){t.addEventListener('click',function(){show(t.dataset.mtTab,true);});});"
                + "var st=m3.store('nd.mt.tab');if(st&&!new URLSearchParams(location.search).get('tab')&&tabs.some(function(t){return t.dataset.mtTab===st;}))show(st,false);})();</script>";
    }

    private static long size(Path path) {
        try {
            return Files.size(path);
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private static long modifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private static String modified(Path path) {
        long millis = modifiedMillis(path);
        if (millis <= 0L) {
            return "Unknown";
        }
        LocalDateTime time = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
        return DATE_TIME.format(time);
    }

    private static String notificationTime(long millis) {
        if (millis <= 0L) {
            return "Unknown";
        }
        LocalDateTime time = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
        return DATE_TIME.format(time);
    }

    private static String sizeLabel(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double kb = bytes / 1024.0d;
        if (kb < 1024.0d) return formatOne(kb) + " KB";
        double mb = kb / 1024.0d;
        if (mb < 1024.0d) return formatOne(mb) + " MB";
        return formatOne(mb / 1024.0d) + " GB";
    }

    private static String formatOne(double value) {
        return new DecimalFormat("0.0").format(value);
    }

    private static String fileName(Path path) {
        return path == null || path.getFileName() == null ? "" : path.getFileName().toString();
    }

    private static String pathText(Path path) {
        return path == null ? "" : path.toString();
    }

    private static String stripTags(String value) {
        return value == null ? "" : value.replaceAll("<[^>]+>", "");
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, Math.max(0, maxLen)) + "...";
    }

    private static String escapeHtml(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private record Snapshot(
            Path root,
            boolean rootExists,
            List<Path> worlds,
            List<Path> backups,
            List<Path> restorePoints,
            List<JarInfo> jars,
            CrashReport latestCrash,
            LogSummary logSummary,
            DiskInfo disk,
            String serverType,
            String loader,
            String destinationFolder,
            String minecraftVersion,
            ServerStateCache.ServerStateSnapshot live,
            int auditCount) {
    }

    private record AlertItem(String level, String title, String detail, String icon) {
    }

    private record JarInfo(String name, String size) {
    }

    private record CrashReport(String fileName, String modified, String cause, String fix) {
    }

    private record LogSummary(int errors, int warnings, int joins, int leaves, int uniquePlayers) {
    }

    private record DiskInfo(long totalBytes, long freeBytes, double usedPercent, String freeLabel) {
    }

    public record UpdateCandidate(
            String fileName,
            String projectTitle,
            String currentVersion,
            String latestVersion,
            boolean updateAvailable,
            String warning,
            String changelog) {
        public UpdateCandidate {
            fileName = fileName == null ? "" : fileName;
            projectTitle = projectTitle == null ? "" : projectTitle;
            currentVersion = currentVersion == null ? "" : currentVersion;
            latestVersion = latestVersion == null ? "" : latestVersion;
            warning = warning == null ? "" : warning;
            changelog = changelog == null ? "" : changelog;
        }
    }
}
