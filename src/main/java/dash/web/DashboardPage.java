package dash.web;

import dash.NeoDash;
import dash.GithubUpdater;
import dash.bridge.BridgeApiClient;
import dash.bridge.ServerStateCache;
import dash.data.DatabaseManager;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletionException;

/** NeoDash fleet overview and the native server workspace in the "Dash M3 Expressive v2" design language. */
public class DashboardPage {

    public static String render() {
        return renderForUser(-1L, "", "");
    }

    public static String renderForUser(long userId, String username) {
        return renderForUser(userId, username, "");
    }

    public static String renderForUser(long userId, String username, String message) {
        DatabaseManager databaseManager = NeoDash.getDatabaseManager();
        List<DatabaseManager.ServerRecord> servers = databaseManager == null || userId <= 0
                ? List.of()
                : databaseManager.getServersForUser(userId);

        // Right after a NeoDash start the state cache is empty: start every refresh at once, then wait up to
        // 1.5 s in total so the first view shows real states instead of a red "0 of N online" flash.
        servers.forEach(server -> ServerStateCache.getSnapshot(server.id(), server));
        long deadline = System.currentTimeMillis() + 1500L;
        List<ServerLiveData> liveData = servers.stream()
                .map(server -> {
                    long left = deadline - System.currentTimeMillis();
                    ServerStateCache.ServerStateSnapshot snapshot = !ServerStateCache.isWarm(server.id()) && left > 0
                            ? ServerStateCache.getSnapshotBlocking(server.id(), server, left)
                            : ServerStateCache.getSnapshot(server.id(), server);
                    return new ServerLiveData(server, snapshot);
                })
                .toList();
        List<ServerGroupsPage.Group> groups = databaseManager == null ? List.of() : ServerGroupsPage.load(databaseManager);
        Map<Long, List<ServerGroupsPage.Group>> groupsByServer = new LinkedHashMap<>();
        for (ServerGroupsPage.Group group : groups) {
            if (group.serverIds() == null) continue;
            for (Long serverId : group.serverIds()) {
                if (serverId != null) groupsByServer.computeIfAbsent(serverId, ignored -> new ArrayList<>()).add(group);
            }
        }

        dash.fleet.FleetWatchUi fleetUi = dash.fleet.FleetWatchUi.forUser(username, false, HtmlTemplate.can("dash.web.fleet.write"));
        String latestDashVersion = normalizeVersionValue(GithubUpdater.LATEST_DASH_VERSION);
        String latestFabricDashVersion = normalizeVersionValue(GithubUpdater.LATEST_FABRICDASH_VERSION);
        String latestForgeDashVersion = normalizeVersionValue(GithubUpdater.LATEST_FORGEDASH_VERSION);
        boolean canManageServersGlobally = HtmlTemplate.can("dash.web.settings.write");

        int online = 0;
        int measured = 0;
        double tpsSum = 0;
        long ramUsed = 0;
        StringBuilder cards = new StringBuilder();
        List<String[]> attention = new java.util.ArrayList<>();
        for (ServerLiveData item : liveData) {
            DatabaseManager.ServerRecord server = item.server();
            if (item.online()) {
                online++;
                if (item.panel()) measured++;
                tpsSum += item.snapshot().tps();
                ramUsed += Math.max(0, item.snapshot().ramUsedMb());
            }
            boolean canStartServer = databaseManager != null && userId > 0 && databaseManager.hasOfflineStartPermission(userId, server.id());
            boolean canManageServerSettings = databaseManager != null && userId > 0 && databaseManager.hasOfflineServerSettingsPermission(userId, server.id());
            boolean canManageServerPermissions = HtmlTemplate.can("dash.web.permissions.manage");
            boolean canUseBridgeInterface = databaseManager != null && userId > 0
                    && (databaseManager.hasOfflineStartPermission(userId, server.id())
                    || databaseManager.hasOfflineFilesPermission(userId, server.id())
                    || databaseManager.hasOfflinePropertiesPermission(userId, server.id())
                    || databaseManager.hasOfflineServerSettingsPermission(userId, server.id()));
            String bridgePackageLabel = bridgePackageLabel(server);
            String latestBridgeVersion = switch (bridgePackageLabel) {
                case "FabricDash" -> latestFabricDashVersion;
                case "ForgeDash" -> latestForgeDashVersion;
                default -> latestDashVersion;
            };
            String dashVersion = normalizeVersionValue(item.snapshot().dashVersion());
            boolean updateAvailable = !dashVersion.isBlank() && !latestBridgeVersion.isBlank() && compareVersionValues(dashVersion, latestBridgeVersion) < 0;
            String sname = escapeHtml(server.name());
            String[] crash = CrashBoard.get(server.id());
            if (crash != null) {
                attention.add(new String[]{crash[0].startsWith("Fix") ? "healing" : "report", crash[0].startsWith("Fix") ? "var(--warn)" : "var(--e)",
                        sname + ": <span>" + escapeHtml(crash[0]) + "</span>", "Review", "/server?id=" + server.id() + "&native=1"});
            } else if ("auth-failed".equals(item.snapshot().status())) {
                attention.add(new String[]{"key_off", "var(--e)", sname + ": the bridge rejects NeoDash's secret", "Fix", "/server/settings?id=" + server.id()});
            } else if (!item.online()) {
                attention.add(new String[]{"power_off", "var(--onv)", sname + " is offline", "Open", "/server?id=" + server.id()});
            } else if (item.snapshot().tps() > 0 && item.snapshot().tps() < 18.0d) {
                attention.add(new String[]{"speed", "var(--warn)", sname + " runs slowly (TPS " + String.format(Locale.ROOT, "%.1f", item.snapshot().tps()) + ")", "Inspect", "/maintenance?id=" + server.id() + "&tab=insights"});
            }
            if (updateAvailable) {
                attention.add(new String[]{"system_update", "var(--warn)", sname + ": " + bridgePackageLabel + " " + escapeHtml(latestBridgeVersion) + " is available", "Updates", "/updates"});
            }
            cards.append(serverCard(item, bridgePackageLabel, dashVersion, updateAvailable, groupsByServer.get(server.id()),
                    canStartServer, canManageServerSettings, canManageServerPermissions, canUseBridgeInterface, canManageServersGlobally,
                    fleetUi == null ? "" : fleetUi.badge(server.id())));
        }

        String greeting = username == null || username.isBlank() ? "Welcome" : "Welcome back, " + escapeHtml(username);
        StringBuilder html = new StringBuilder(32_000);
        html.append("<style>.nd-grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(360px,100%),1fr));gap:16px;align-items:start}")
                .append(".nd-card{background:var(--scl);border-radius:32px;padding:20px;display:flex;flex-direction:column;gap:14px;transition:border-radius .3s var(--std),background var(--dur-s) var(--std)}")
                .append(".nd-card:hover{border-radius:36px;background:var(--scn)}.nd-card.is-refreshing .nd-pill{opacity:.75}")
                .append(".nd-tile{background:var(--bg);border-radius:16px;padding:10px 12px;min-width:0}.nd-tile-k{font-size:12px;font-weight:600;letter-spacing:.5px;color:var(--onv)}")
                .append(".nd-tile-v{font-size:15px;font-weight:650;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;font-variant-numeric:tabular-nums}")
                .append(".nd-pill{height:28px;padding:0 12px;border-radius:14px;font-size:12px;font-weight:700;display:inline-flex;align-items:center;gap:6px;white-space:nowrap;transition:background .4s,color .4s}")
                .append(".nd-pill::before{content:'';width:8px;height:8px;border-radius:4px;background:currentColor}")
                .append(".nd-details>summary{list-style:none;cursor:pointer;display:flex;align-items:center;gap:6px;font-size:12.5px;font-weight:600;color:var(--onv);padding:4px 2px;min-height:48px}.nd-details>summary::-webkit-details-marker{display:none}")
                .append("</style>");
        html.append("<div data-screen-label=\"Servers\" style=\"display:flex;flex-direction:column;gap:16px\">");
        if (message != null && !message.isBlank()) {
            String lower = message.toLowerCase(Locale.ROOT);
            boolean err = lower.contains("fail") || lower.contains("error") || lower.contains("denied") || lower.contains("invalid");
            html.append(M3.banner(err ? "error" : "check_circle", escapeHtml(message), err ? "err" : "ok"));
        }
        if (GithubUpdater.UPDATE_READY && HtmlTemplate.canControlSystem()) {
            html.append("<section style=\"background:var(--tc);color:var(--otc);border-radius:28px;padding:16px 20px;display:flex;align-items:center;gap:14px;flex-wrap:wrap\">")
                    .append("<span class=\"material-symbols-rounded\" style=\"font-size:28px\">system_update</span><div style=\"flex:1 1 240px\"><div style=\"font-weight:700\">A new NeoDash version is ready</div>")
                    .append("<div style=\"font-size:13px;opacity:.85\">Restart NeoDash to apply the downloaded update.</div></div>")
                    .append("<button type=\"button\" id=\"nd-restart-update\" style=\"height:44px;padding:0 20px;border:0;border-radius:22px;background:var(--p);color:var(--op);font-weight:600;display:flex;align-items:center;gap:8px;cursor:pointer\"><span class=\"material-symbols-rounded\" style=\"font-size:20px\">restart_alt</span>Restart now</button></section>")
                    .append("<script>(function(){var b=document.getElementById('nd-restart-update');if(!b)return;b.addEventListener('click',function(){m3.ask({icon:'restart_alt',title:'Restart NeoDash now?',body:'The panel is unavailable for a few seconds while the update is applied.',cta:'Restart'}).then(function(ok){if(!ok)return;m3.busy(b,true);fetch('/system/restart',{method:'POST',credentials:'same-origin'}).then(function(r){return r.json();}).then(function(j){if(!j.success)throw 0;m3.toast('Restarting NeoDash…');(function wait(n){setTimeout(function(){fetch('/login',{cache:'no-store'}).then(function(r){if(r.ok&&n>2)location.reload();else wait(n+1);}).catch(function(){wait(n+1);});},1500);})(0);}).catch(function(){m3.busy(b,false);m3.toast('Restart failed.');});});});})();</script>");
        }

        // Hero: fleet health at a glance
        int total = servers.size();
        boolean calm = total > 0 && online == total;
        String heroBg = total == 0 ? "var(--sc2)" : calm ? "var(--pc)" : online == 0 ? "var(--ec)" : "var(--warnc)";
        String heroFg = total == 0 ? "var(--osc2)" : calm ? "var(--opc)" : online == 0 ? "var(--oec)" : "var(--onwarnc)";
        html.append("<section data-i18n-dyn style=\"background:").append(heroBg).append(";color:").append(heroFg)
                .append(";border-radius:48px 48px 48px 16px;padding:28px 32px;display:flex;flex-direction:column;gap:22px;position:relative;overflow:hidden\">")
                .append(M3.shapeSvg(4, 320, "var(--p)", "position:absolute;right:-90px;bottom:-130px;pointer-events:none;opacity:.22;animation:m3spin 60s linear infinite"))
                .append("<div style=\"display:flex;gap:8px;flex-wrap:wrap;position:relative\"><span style=\"height:32px;padding:0 14px;border-radius:16px;background:var(--bg);color:var(--on);display:flex;align-items:center;gap:6px;font-size:13px;font-weight:600\"><span class=\"material-symbols-rounded\" style=\"font-size:18px\">hub</span>Fleet</span>")
                .append(HtmlTemplate.neoDashVersion().isBlank() ? "" : "<span style=\"height:32px;padding:0 14px;border-radius:16px;border:1px solid currentColor;display:flex;align-items:center;font-size:13px;font-weight:600;box-sizing:border-box\">NeoDash " + escapeHtml(HtmlTemplate.neoDashVersion()) + "</span>")
                .append("</div><div style=\"position:relative\"><div style=\"font-size:14px;font-weight:600\">").append(greeting).append("</div>")
                .append("<div style=\"font-size:clamp(34px,7vw,56px);line-height:1.12;font-weight:800;font-variation-settings:'wdth' 130;letter-spacing:-1.5px\">")
                .append(total == 0 ? "No servers yet" : online + " of " + total + " online").append("</div></div>")
                .append("<div style=\"display:flex;gap:36px;flex-wrap:wrap;position:relative\">")
                .append(heroFact("SERVERS", String.valueOf(total)))
                .append(heroFact("AVG TPS", measured == 0 ? "—" : String.format(Locale.ROOT, "%.1f", tpsSum / measured)))
                .append(heroFact("RAM IN USE", ramUsed >= 1024 ? String.format(Locale.ROOT, "%.1f GB", ramUsed / 1024.0) : ramUsed + " MB"))
                .append(heroFact("GROUPS", String.valueOf(groups.size())))
                .append("</div>");
        if (canManageServersGlobally) {
            html.append("<div style=\"display:flex;gap:8px;flex-wrap:wrap;position:relative\">")
                    .append("<a href=\"/installServer\" class=\"m3b\" style=\"height:48px;padding:0 20px;border-radius:16px;background:var(--p);color:var(--op);font-size:15px;font-weight:600;display:flex;align-items:center;gap:8px\" style-hover=\"border-radius:24px\"><span class=\"material-symbols-rounded\" style=\"font-size:20px\">download</span>Install server</a>")
                    .append("<a href=\"/createServer\" class=\"m3b\" style=\"height:48px;padding:0 20px;border-radius:24px;background:var(--bg);color:var(--on);font-size:15px;font-weight:600;display:flex;align-items:center;gap:8px\"><span class=\"material-symbols-rounded\" style=\"font-size:20px\">add</span>Add existing</a>")
                    .append("<a href=\"/scan-servers\" class=\"m3b\" style=\"height:48px;padding:0 20px;border-radius:24px;border:1px solid currentColor;color:inherit;font-size:15px;font-weight:600;display:flex;align-items:center;gap:8px;box-sizing:border-box\"><span class=\"material-symbols-rounded\" style=\"font-size:20px\">radar</span>Scan</a>")
                    .append(total == 0 ? "" : "<span style=\"flex:1\"></span>" + bulkButtons(servers.stream().map(x -> String.valueOf(x.id())).collect(java.util.stream.Collectors.joining(",")), "all servers", "currentColor"))
                    .append("</div>");
        }
        html.append("</section>");

        if (!attention.isEmpty()) {
            html.append("<section data-i18n-dyn style=\"background:var(--scl);border-radius:32px;padding:16px 16px 12px;display:flex;flex-direction:column;gap:4px\">")
                    .append("<div style=\"display:flex;align-items:center;gap:10px;padding:0 4px 6px\"><span class=\"material-symbols-rounded\" style=\"color:var(--warn)\">notification_important</span><span style=\"font-size:16px;font-weight:700;flex:1\">Needs attention</span>")
                    .append(M3.chip(attention.size() + (attention.size() == 1 ? " item" : " items"), "warn")).append("</div>");
            int shown = Math.min(6, attention.size());
            for (int i = 0; i < shown; i++) {
                String[] a = attention.get(i);
                html.append("<div style=\"display:flex;align-items:center;gap:12px;padding:8px 8px 8px 14px;border-radius:").append(M3.stackRadius(i, shown)).append(";background:var(--bg)\">")
                        .append("<span class=\"material-symbols-rounded\" style=\"color:").append(a[1]).append(";font-size:20px\">").append(a[0]).append("</span>")
                        .append("<span data-i18n-dyn style=\"flex:1;min-width:0;font-size:14px;font-weight:500\">").append(a[2]).append("</span>")
                        .append("<a href=\"").append(a[4]).append("\" class=\"m3b\" style=\"height:36px;padding:0 14px;border-radius:18px;color:var(--p);font-weight:600;font-size:13px;display:inline-flex;align-items:center\">").append(a[3]).append("</a></div>");
            }
            if (attention.size() > shown) {
                html.append("<div data-i18n-dyn style=\"font-size:12px;color:var(--onv);padding:4px 8px\">and ").append(attention.size() - shown).append(" more</div>");
            }
            html.append("</section>");
        }
        if (fleetUi != null) {
            html.append(fleetUi.card());
        }
        html.append(renderGroupsOverview(groups, liveData));
        html.append(bulkScript());
        if (cards.isEmpty()) {
            html.append("<section style=\"background:var(--scl);border-radius:32px;padding:8px\">")
                    .append(M3.empty("dns", "No servers assigned to your account", "Ask an administrator for access, or add a server with the quick actions."))
                    .append("</section>");
        } else {
            html.append("<div id=\"server-card-grid\" class=\"nd-grid\">").append(cards).append("</div>");
        }
        html.append("</div>")
                .append(renderServerGridPollingScript(latestDashVersion, latestFabricDashVersion, latestForgeDashVersion));
        return HtmlTemplate.page("Servers", "/", html.toString());
    }

    /** Open fleet warnings that involve the server, for the signed-in user (empty when none or the feature is off). */
    private static String fleetDetail(long serverId) {
        String user = dash.NeoFeatureHost.actor();
        if (user.isBlank()) {
            return "";
        }
        dash.fleet.FleetWatchUi ui = dash.fleet.FleetWatchUi.forUser(user, false, HtmlTemplate.can("dash.web.fleet.write"));
        return ui == null ? "" : ui.detail(serverId);
    }

    private static String heroFact(String label, String value) {
        return "<div><div style=\"font-size:12px;font-weight:600;letter-spacing:.5px;opacity:.85\">" + label
                + "</div><div style=\"font-size:24px;line-height:32px;font-weight:650;font-variation-settings:'wdth' 110\">" + escapeHtml(value) + "</div></div>";
    }

    private static String pillStyle(boolean online) {
        return online ? "background:var(--okc);color:var(--onokc)" : "background:var(--ec);color:var(--oec)";
    }

    private static String serverCard(ServerLiveData item, String bridgePackageLabel, String dashVersion, boolean updateAvailable,
            List<ServerGroupsPage.Group> groups, boolean canStart, boolean canSettings, boolean canPermissions, boolean canBridge, boolean canDelete, String fleetBadge) {
        DatabaseManager.ServerRecord server = item.server();
        long id = server.id();
        boolean online = item.online();
        String tps = String.format(Locale.ROOT, "%.2f", item.snapshot().tps());
        String ram = item.snapshot().ramMaxMb() > 0
                ? item.snapshot().ramUsedMb() + " / " + item.snapshot().ramMaxMb() + " MB"
                : item.snapshot().ramUsedMb() + " MB";
        String typeIcon = switch (bridgePackageLabel) {
            case "ForgeDash" -> "construction";
            case "FabricDash" -> "texture";
            default -> "description";
        };
        String ip = escapeHtml(server.ipAddress()) + ":" + server.port();
        StringBuilder html = new StringBuilder(4_000);
        html.append("<article data-server-id='").append(id).append("' data-use-plugin-interface='").append(server.usePluginInterface() && canBridge)
                .append("' data-dash-version='").append(escapeHtml(dashVersion)).append("' data-bridge-package='").append(bridgePackageLabel.toUpperCase(Locale.ROOT))
                .append("' class='nd-card dash-product-card ").append(online ? "is-online" : "is-offline").append("'>")
                .append("<div style='display:flex;align-items:center;gap:14px'>")
                .append(M3.shapeIcon(Math.floorMod(M3.indexFor(server.name()), 7), 52, "var(--sc2)", "var(--osc2)", typeIcon, 26, true))
                .append("<div style='flex:1;min-width:0'><h3 style='margin:0;font-size:18px;line-height:24px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>")
                .append(escapeHtml(server.name())).append("</h3><div style='font:12px \"JetBrains Mono\",monospace;color:var(--onv);white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>#")
                .append(id).append(" · ").append(escapeHtml(server.runnerType())).append(" · ").append(ip).append("</div>")
                .append(fleetBadge.isEmpty() ? "" : "<div style='margin-top:6px'>" + fleetBadge + "</div>").append("</div>")
                .append("<span id='server-status-").append(id).append("' class='nd-pill' style='").append(pillStyle(online)).append("'>")
                .append(online ? "Online" : "Offline").append("</span></div>")
                .append("<div style='display:grid;grid-template-columns:1fr 1fr 1fr;gap:6px'>")
                .append("<div class='nd-tile'><div class='nd-tile-k'>TPS</div><div class='nd-tile-v' id='server-tps-").append(id).append("'>").append(item.panel() ? tps : "N/A").append("</div></div>")
                .append("<div class='nd-tile'><div class='nd-tile-k'>RAM</div><div class='nd-tile-v' id='server-ram-").append(id).append("'>").append(item.panel() ? ram : "N/A").append("</div></div>")
                .append("<div class='nd-tile'><div class='nd-tile-k'>").append(escapeHtml(bridgePackageLabel).toUpperCase(Locale.ROOT)).append("</div><div class='nd-tile-v' id='server-dash-version-").append(id).append("'>")
                .append(dashVersion.isBlank() ? "Not reported" : escapeHtml(dashVersion)).append("</div></div></div>")
                .append("<span id='server-dash-update-").append(id).append("' class='").append(updateAvailable ? "" : "hidden")
                .append("' style='align-self:flex-start;height:28px;padding:0 12px;border-radius:14px;background:var(--warnc);color:var(--onwarnc);font-size:12px;font-weight:700;display:inline-flex;align-items:center;gap:6px'><span class='material-symbols-rounded' style='font-size:16px'>system_update</span>")
                .append(escapeHtml(bridgePackageLabel)).append(" update available</span>");
        if ("auth-failed".equals(item.snapshot().status())) {
            html.append("<a href='/server/settings?id=").append(id).append("' style='align-self:flex-start;min-height:28px;padding:4px 12px;border-radius:14px;background:var(--ec);color:var(--oec);font-size:12px;font-weight:700;display:inline-flex;align-items:center;gap:6px;text-decoration:none'><span class='material-symbols-rounded' style='font-size:16px'>key_off</span>")
                    .append("The bridge rejects NeoDash's secret. Copy bridge.secret from the server's panel config into the server settings.</a>");
        }
        if (groups != null && !groups.isEmpty()) {
            html.append("<div style='display:flex;flex-wrap:wrap;gap:6px'>");
            for (ServerGroupsPage.Group group : groups) {
                html.append("<span style='height:26px;padding:0 10px;border-radius:13px;").append(groupTone(group.color()))
                        .append(";font-size:12px;font-weight:700;display:inline-flex;align-items:center;gap:4px'><span class='material-symbols-rounded' style='font-size:14px'>workspaces</span>")
                        .append(escapeHtml(group.name())).append("</span>");
            }
            html.append("</div>");
        }
        html.append("<details class='nd-details'><summary><span class='material-symbols-rounded' style='font-size:18px'>expand_more</span>Directory and start command</summary>")
                .append("<div style='display:flex;flex-direction:column;gap:6px;padding:6px 0 2px'><div class='nd-tile' style='font:12px \"JetBrains Mono\",monospace;overflow-wrap:anywhere'>")
                .append(escapeHtml(server.pathToDir())).append("</div><div class='nd-tile' style='font:12px \"JetBrains Mono\",monospace;overflow-wrap:anywhere'>")
                .append(escapeHtml(server.startCommand())).append("</div></div></details>")
                .append("<div style='display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin-top:auto'>")
                .append("<a href='/server?id=").append(id).append("' data-open-dashboard='1' data-server-id='").append(id)
                .append("' title='Opens with a temporary session that ends when the tab is closed' class='open-dashboard-link m3b' style='height:44px;padding:0 18px;border-radius:16px;background:var(--p);color:var(--op);font-size:14px;font-weight:600;display:flex;align-items:center;gap:8px' style-hover='border-radius:22px'><span class='material-symbols-rounded' style='font-size:20px'>open_in_new</span>Open</a>");
        if (canStart) {
            html.append("<div id='server-start-action-").append(id).append("' class='").append(online ? "hidden" : "").append("' style='display:contents'>")
                    .append("<form method='post' action='/server/action' style='margin:0;display:contents'><input type='hidden' name='server_id' value='").append(id)
                    .append("'><input type='hidden' name='action' value='start'><button type='submit' style='height:44px;padding:0 18px;border:0;border-radius:22px;background:var(--okc);color:var(--onokc);font-size:14px;font-weight:600;display:flex;align-items:center;gap:8px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:20px'>play_arrow</span>Start</button></form></div>");
        }
        html.append("<span style='flex:1'></span>");
        String iconBtn = "width:48px;height:48px;border-radius:24px;border:0;background:var(--bg);color:var(--on);display:grid;place-items:center;cursor:pointer;flex:none";
        html.append("<a href='/server?id=").append(id).append("&native=1#nd-tools' class='m3b' title='Server tools' aria-label='Server tools' style='").append(iconBtn)
                .append("' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px'>construction</span></a>");
        if (canSettings) {
            html.append("<a href='/server/settings?id=").append(id).append("' class='m3b' title='Server settings' aria-label='Server settings' style='").append(iconBtn)
                    .append("' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px'>settings</span></a>");
        }
        if (canPermissions) {
            html.append("<a href='/server/permissions?id=").append(id).append("' class='m3b' title='Who can manage this server' aria-label='Server permissions' style='").append(iconBtn)
                    .append("' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px'>admin_panel_settings</span></a>");
        }
        if (HtmlTemplate.can("dash.web.settings.write")) {
            html.append("<a href='/server/clone?id=").append(id).append("' class='m3b' title='Clone server' aria-label='Clone server' style='").append(iconBtn)
                    .append("' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px'>content_copy</span></a>");
        }
        if (canDelete) {
            html.append("<form method='post' action='/server/delete' style='margin:0;display:contents' ")
                    .append(M3.confirm("delete", "Remove " + server.name() + " from NeoDash?", "The server files stay on disk. NeoDash forgets the entry, its permissions and its group memberships.", "Remove", true))
                    .append("><input type='hidden' name='id' value='").append(id).append("'><input type='hidden' name='confirm' value='1'><button type='submit' title='Remove from NeoDash' aria-label='Remove from NeoDash' style='").append(iconBtn)
                    .append("' style-hover='background:var(--ec);color:var(--oec)'><span class='material-symbols-rounded' style='font-size:20px'>delete</span></button></form>");
        }
        return html.append("</div></article>").toString();
    }

    private static String groupTone(String color) {
        return switch ((color == null ? "" : color).toLowerCase(Locale.ROOT)) {
            case "emerald" -> "background:var(--okc);color:var(--onokc)";
            case "amber" -> "background:var(--warnc);color:var(--onwarnc)";
            case "rose" -> "background:var(--ec);color:var(--oec)";
            default -> "background:var(--sc2);color:var(--osc2)";
        };
    }

    private static String renderGroupsOverview(List<ServerGroupsPage.Group> groups, List<ServerLiveData> liveData) {
        if (groups == null || groups.isEmpty()) {
            return "";
        }
        Map<Long, ServerLiveData> liveById = new LinkedHashMap<>();
        for (ServerLiveData item : liveData == null ? List.<ServerLiveData>of() : liveData) {
            if (item != null && item.server() != null) liveById.put(item.server().id(), item);
        }
        StringBuilder chips = new StringBuilder();
        int shown = 0;
        for (ServerGroupsPage.Group group : groups) {
            if (shown++ >= 8) break;
            int total = 0;
            int online = 0;
            for (Long serverId : group.serverIds() == null ? List.<Long>of() : group.serverIds()) {
                ServerLiveData data = liveById.get(serverId);
                if (data == null) continue;
                total++;
                if (data.online()) online++;
            }
            String groupIds = (group.serverIds() == null ? List.<Long>of() : group.serverIds()).stream().filter(liveById::containsKey).map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(","));
            chips.append("<div style='min-width:220px;flex:1 1 220px;display:flex;flex-direction:column;gap:6px'>");
            chips.append("<a href='/groups' class='m3b' style='border-radius:24px;padding:14px 16px;").append(groupTone(group.color()))
                    .append(";display:flex;align-items:center;gap:12px'><span class='material-symbols-rounded'>workspaces</span><span style='flex:1;min-width:0'><span style='display:block;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>")
                    .append(escapeHtml(group.name())).append("</span><span style='display:block;font-size:12px;opacity:.85'>").append(online).append(" of ").append(total)
                    .append(" online</span></span></a>");
            if (!groupIds.isEmpty() && HtmlTemplate.can("dash.web.settings.write")) {
                chips.append("<div style='display:flex;gap:4px;padding-left:6px'>").append(bulkButtons(groupIds, "the group " + escapeHtml(group.name()), "var(--onv)")).append("</div>");
            }
            chips.append("</div>");
        }
        return M3.section("workspaces", "Groups", M3.linkButton("text", "tune", "Manage", "/groups", null),
                "<div style='display:flex;gap:8px;flex-wrap:wrap'>" + chips + "</div>");
    }

    /** Start / restart / stop buttons for several servers at once (one request per server, permissions checked per server). */
    private static String bulkButtons(String ids, String label, String color) {
        String btn = "height:48px;padding:0 14px;border-radius:24px;border:1px solid " + color + ";background:transparent;color:inherit;font-size:13px;font-weight:600;display:inline-flex;align-items:center;gap:6px;cursor:pointer";
        String stop = "height:48px;padding:0 14px;border-radius:24px;border:0;background:var(--ec);color:var(--oec);font-size:13px;font-weight:600;display:inline-flex;align-items:center;gap:6px;cursor:pointer";
        String caption = "all servers".equals(label) ? "<span style='align-self:center;padding:0 6px 0 2px;font-size:12px;font-weight:700;letter-spacing:.5px;opacity:.85'>ALL SERVERS</span>" : "";
        return "<span role='group' aria-label='Server actions' style='display:inline-flex;gap:4px;flex-wrap:wrap;position:relative;align-items:center'>" + caption
                + "<button type='button' data-bulk='start' data-ids='" + ids + "' data-label='" + label + "' style=\"" + btn + "\"><span class='material-symbols-rounded' style='font-size:18px'>play_arrow</span>Start</button>"
                + "<button type='button' data-bulk='restart' data-ids='" + ids + "' data-label='" + label + "' style=\"" + btn + "\"><span class='material-symbols-rounded' style='font-size:18px'>restart_alt</span>Restart</button>"
                + "<button type='button' data-bulk='stop' data-ids='" + ids + "' data-label='" + label + "' style=\"" + stop + "\"><span class='material-symbols-rounded' style='font-size:18px'>stop_circle</span>Stop</button></span>";
    }

    private static String bulkScript() {
        return "<script>(function(){if(window.__ndBulk)return;window.__ndBulk=1;document.addEventListener('click',function(e){var b=e.target.closest('[data-bulk]');if(!b)return;"
                + "var T=function(s){return window.__dashT?window.__dashT(s):s;};var act=b.getAttribute('data-bulk'),ids=b.getAttribute('data-ids').split(',').filter(Boolean),label=b.getAttribute('data-label');"
                + "var words={start:['Start','play_arrow','Servers that are already running stay as they are.'],restart:['Restart','restart_alt','Players are disconnected for a moment while each server restarts.'],stop:['Stop','stop_circle','Players are disconnected and worlds are saved.']}[act];"
                + "m3.ask({icon:words[1],title:T(words[0]+' '+ids.length+' server'+(ids.length>1?'s':'')+'?'),body:T(words[0]+' '+label+'.')+' '+T(words[2]),cta:T(words[0]),danger:act==='stop'}).then(function(ok){if(!ok)return;var done=0,failed=0;"
                + "ids.forEach(function(id,i){setTimeout(function(){var f=new URLSearchParams();f.set('server_id',id);f.set('id',id);f.set('action',act);"
                + "fetch('/server/action',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:f.toString()}).then(function(r){if(!r.ok)failed++;}).catch(function(){failed++;}).then(function(){if(++done===ids.length){m3.toast(T(words[0]+' sent to '+(ids.length-failed)+' of '+ids.length+' servers'));setTimeout(function(){m3.go(location.pathname+location.search);},2500);}});},i*400);});});});})();</script>";
    }

    private static String renderServerGridPollingScript(String latestDashVersion, String latestFabricDashVersion, String latestForgeDashVersion) {
        return "<script>\n"
                + "(function(){\n"
                + "  if (window.dashboardPollInterval) { clearInterval(window.dashboardPollInterval); window.dashboardPollInterval = null; }\n"
                + "  function el(p, id) { return document.getElementById(p + id); }\n"
                + "  function cardFor(id) { return document.querySelector(\"article[data-server-id='\" + id + \"']\"); }\n"
                + "  function setText(node, value) { if (!node) { return; } if (window.dashSetText) { window.dashSetText(node, value); } else { node.textContent = String(value); } }\n"
                + "  const latest = {DASH:'" + escapeJsLiteral(latestDashVersion) + "', FABRICDASH:'" + escapeJsLiteral(latestFabricDashVersion) + "', FORGEDASH:'" + escapeJsLiteral(latestForgeDashVersion) + "'};\n"
                + "  let routingTable = null, routingFetch = null;\n"
                + "  const inFlight = new Set();\n"
                + "  function loadRoutingTable(){\n"
                + "    if (routingTable) { return Promise.resolve(routingTable); }\n"
                + "    if (routingFetch) { return routingFetch; }\n"
                + "    routingFetch = fetch('/api/servers', {credentials: 'same-origin'}).then(r => r.ok ? r.json() : null).then(data => {\n"
                + "      const map = Object.create(null);\n"
                + "      (Array.isArray(data && data.servers) ? data.servers : []).forEach(s => { const id = String(s && s.id || '').trim(); if (id) { map[id] = (s && s.usePluginInterface) === true; } });\n"
                + "      routingTable = map; return map;\n"
                + "    }).catch(() => (routingTable || Object.create(null))).finally(() => { routingFetch = null; });\n"
                + "    return routingFetch;\n"
                + "  }\n"
                + "  function normalizeVersion(v) { return v ? String(v).trim().replace(/^v/i, '').replace(/[^0-9.]/g, '') : ''; }\n"
                + "  function compareVersions(a, b) { const pa = normalizeVersion(a).split('.').filter(Boolean).map(x => parseInt(x, 10) || 0), pb = normalizeVersion(b).split('.').filter(Boolean).map(x => parseInt(x, 10) || 0);\n"
                + "    for (let i = 0; i < Math.max(pa.length, pb.length); i++) { const av = pa[i] || 0, bv = pb[i] || 0; if (av > bv) return 1; if (av < bv) return -1; } return 0; }\n"
                + "  function setState(id, online) {\n"
                + "    if (!online && window.nativeOverrideActive) { return; }\n"
                + "    const pill = el('server-status-', id), card = cardFor(id), start = el('server-start-action-', id);\n"
                + "    if (pill) { pill.style.background = online ? 'var(--okc)' : 'var(--ec)'; pill.style.color = online ? 'var(--onokc)' : 'var(--oec)'; if (pill.textContent !== (online ? 'Online' : 'Offline')) { pill.textContent = online ? 'Online' : 'Offline'; } }\n"
                + "    if (card) { card.classList.toggle('is-online', online); card.classList.toggle('is-offline', !online); }\n"
                + "    if (start) { start.classList.toggle('hidden', online); }\n"
                + "    if (!online) { setText(el('server-tps-', id), 'N/A'); setText(el('server-ram-', id), 'N/A'); }\n"
                + "  }\n"
                + "  function updateMetrics(id, m) {\n"
                + "    const tps = Number(m && m.tps), used = Number(m && m.ramUsed), max = Number(m && m.ramMax);\n"
                + "    if (Number.isFinite(tps) && tps > 0) { setText(el('server-tps-', id), tps.toFixed(2)); }\n"
                + "    if (Number.isFinite(used) && used > 0) { setText(el('server-ram-', id), Number.isFinite(max) && max > 0 ? Math.round(used) + ' / ' + Math.round(max) + ' MB' : Math.round(used) + ' MB'); }\n"
                + "    const v = normalizeVersion(String((m && m.dashVersion) || '').trim()); setText(el('server-dash-version-', id), v || 'Not reported');\n"
                + "    const badge = el('server-dash-update-', id), card = cardFor(id), pkg = ((card && card.getAttribute('data-bridge-package')) || 'DASH').toUpperCase();\n"
                + "    const tag = latest[pkg] || latest.DASH; if (badge) { badge.classList.toggle('hidden', !(tag && v && compareVersions(v, tag) < 0)); }\n"
                + "  }\n"
                + "  function looksOnline(d) { if (!d || typeof d !== 'object') { return false; } return Number(d.tps || 0) > 0 || Number((d.ramUsed ?? d.ramUsage) || 0) > 0 || String(d.status || '').toLowerCase() === 'online' || d.online === true; }\n"
                + "  async function refreshCard(id) {\n"
                + "    if (inFlight.has(id)) { return; } inFlight.add(id);\n"
                + "    const card = cardFor(id); if (card) { card.classList.add('is-refreshing'); }\n"
                + "    const ctl = new AbortController(), t = setTimeout(() => ctl.abort(), 2200);\n"
                + "    try { const r = await fetch('/api/metrics?id=' + encodeURIComponent(id), {credentials: 'same-origin', signal: ctl.signal}); if (!r.ok) { throw new Error(); } const m = await r.json(); updateMetrics(id, m); setState(id, looksOnline(m)); if (window.__ndFail) { window.__ndFail[id] = 0; } }\n"
                + "    catch (e) { window.__ndFail = window.__ndFail || {}; window.__ndFail[id] = (window.__ndFail[id] || 0) + 1; if (window.__ndFail[id] >= 3) { setState(id, false); } } finally { clearTimeout(t); inFlight.delete(id); if (card) { card.classList.remove('is-refreshing'); } }\n"
                + "  }\n"
                + "  function tick() {\n"
                + "    if (document.visibilityState && document.visibilityState !== 'visible') { return; }\n"
                + "    const cards = document.querySelectorAll('article[data-server-id]');\n"
                + "    if (!cards.length) { clearInterval(window.dashboardPollInterval); window.dashboardPollInterval = null; return; }\n"
                + "    cards.forEach((c, i) => { const id = (c.getAttribute('data-server-id') || '').trim(); if (/^\\d+$/.test(id)) { setTimeout(() => refreshCard(id), Math.min(i * 55, 440)); } });\n"
                + "  }\n"
                + "  document.querySelectorAll('a.open-dashboard-link[data-server-id]').forEach(link => link.addEventListener('click', async function (event) {\n"
                + "    const id = String(link.getAttribute('data-server-id') || '').trim(); if (!/^\\d+$/.test(id)) { return; }\n"
                + "    event.preventDefault(); event.stopPropagation();\n"
                + "    const card = cardFor(id), attr = card ? card.getAttribute('data-use-plugin-interface') : null;\n"
                + "    if (attr === 'true') { window.location.href = '/server/plugin-dashboard?id=' + encodeURIComponent(id); return; }\n"
                + "    const table = attr === 'false' ? null : await loadRoutingTable();\n"
                + "    if (table && table[id] === true) { window.location.href = '/server/plugin-dashboard?id=' + encodeURIComponent(id); return; }\n"
                + "    m3.go('/server?id=' + encodeURIComponent(id) + '&native=1');\n"
                + "  }, true));\n"
                + "  tick(); loadRoutingTable();\n"
                + "  window.dashboardPollInterval = setInterval(tick, 2500);\n"
                + "  m3.onLeave(function () { clearInterval(window.dashboardPollInterval); window.dashboardPollInterval = null; });\n"
                + "})();\n"
                + "</script>";
    }

    public static String renderServer(long serverId, DatabaseManager.ServerRecord server) {
        return renderServer(serverId, server, "", true, true, true, false);
    }

    public static String renderServer(long serverId, DatabaseManager.ServerRecord server, String selectedDir) {
        return renderServer(serverId, server, selectedDir, true, true, true, false);
    }

    public static String renderServer(long serverId, DatabaseManager.ServerRecord server, String selectedDir,
            boolean canStart, boolean canFiles, boolean canProperties) {
        return renderServer(serverId, server, selectedDir, canStart, canFiles, canProperties, false);
    }

    public static String renderServer(long serverId, DatabaseManager.ServerRecord server, String selectedDir,
            boolean canStart, boolean canFiles, boolean canProperties, boolean processRunning) {
        return renderServer(serverId, server, selectedDir, canStart, canFiles, canProperties, processRunning, false);
    }

    private static HtmlTemplate.Header serverHeader(DatabaseManager.ServerRecord server, String crumb) {
        return new HtmlTemplate.Header("server", server.name(), crumb, "/");
    }

    public static String renderServer(long serverId, DatabaseManager.ServerRecord server, String selectedDir,
            boolean canStart, boolean canFiles, boolean canProperties, boolean processRunning, boolean showStartupLog) {
        if (server == null) {
            String missing = "<section style=\"background:var(--scl);border-radius:32px;padding:8px\">"
                    + M3.empty("dns", "Server not found", "The requested server record does not exist.") + "</section>";
            return HtmlTemplate.page("Server", "/", missing, new HtmlTemplate.Header("server", "Server not found", "Servers", "/"));
        }

        ServerStateCache.ServerStateSnapshot snapshot = ServerStateCache.getSnapshot(serverId, server);
        boolean socketOnline = isSocketOnline(server.ipAddress(), server.port());
        boolean effectiveOnline = snapshot.online() || socketOnline;
        String layout = "<style>.nd-srv{display:grid;grid-template-columns:minmax(0,1fr) minmax(300px,380px);gap:16px;align-items:start}@media(max-width:1100px){.nd-srv{grid-template-columns:minmax(0,1fr)}}"
                + ".nd-col{display:flex;flex-direction:column;gap:16px;min-width:0}.nd-tile{background:var(--bg);border-radius:16px;padding:12px 14px;min-width:0}"
                + ".nd-tile-k{font-size:12px;font-weight:600;letter-spacing:.5px;color:var(--onv)}.nd-tile-v{font-size:22px;line-height:30px;font-weight:700;font-variant-numeric:tabular-nums;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}</style>";
        if (!effectiveOnline) {
            String stateCard = processRunning ? renderBootingAwaitingSetupSection(serverId) : renderOfflineStartSection(serverId, canStart);
            String bootingScript = processRunning ? renderBootingRefreshScript(serverId) : "";
            String offlineContent = HtmlTemplate.statsHeader(snapshot, serverId) + layout
                    + "<div data-screen-label=\"Server\" class=\"nd-col\">"
                    + ServerToolsPanel.crashBanner() + panelMissing(server)
                    + stateCard
                    + fleetDetail(serverId)
                    + (canProperties ? renderOfflineServerPropertiesEditor(serverId, server) : "")
                    + (canFiles ? renderOfflineFileRescue(serverId, server, selectedDir) : "")
                    + ServerToolsPanel.render(serverId)
                    + "</div>"
                    + bootingScript;
            return HtmlTemplate.page(server.name(), "/server", offlineContent, serverHeader(server, "Server offline · rescue tools"));
        }

        double cpuPercent = Math.max(0.0d, snapshot.cpuUsage());
        String tpsValue = String.format(Locale.ROOT, "%.2f", snapshot.tps());
        String cpuValue = String.format(Locale.ROOT, "%.1f", cpuPercent);
        List<String> players = fetchActivePlayers(server);
        String ramText = snapshot.ramMaxMb() > 0 ? snapshot.ramUsedMb() + " / " + snapshot.ramMaxMb() + " MB" : snapshot.ramUsedMb() + " MB";

        StringBuilder playerItems = new StringBuilder();
        if (players.isEmpty()) {
            playerItems.append("<li style='padding:16px;text-align:center;color:var(--onv);font-size:13px'>No players online.</li>");
        } else {
            for (int i = 0; i < players.size(); i++) {
                String player = players.get(i);
                playerItems.append("<li style='display:flex;align-items:center;gap:12px;padding:8px 12px;border-radius:").append(M3.stackRadius(i, players.size()))
                        .append(";background:var(--bg)'><img data-m3-head='").append(escapeHtml(player)).append("' alt='' style='width:32px;height:32px;border-radius:8px;image-rendering:pixelated;opacity:0;transition:opacity .3s'>")
                        .append("<span style='flex:1;min-width:0;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>").append(escapeHtml(player))
                        .append("</span><span style='width:8px;height:8px;border-radius:4px;background:var(--ok)'></span></li>");
            }
        }
        String startupLogPanel = showStartupLog ? renderBootingAwaitingSetupSection(serverId) : "";
        String startupLogScript = showStartupLog ? renderBootingRefreshScript(serverId, false) : "";

        String content = HtmlTemplate.statsHeader(snapshot, serverId) + layout + ServerToolsPanel.crashBanner() + panelMissing(server)
                + "<div data-screen-label=\"Server\" class=\"nd-srv\"><div class=\"nd-col\">"
                + startupLogPanel
                + M3.section("monitoring", "Performance", "<span style='font-size:12px;color:var(--onv)'>Live from the server process</span>",
                "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(140px,100%),1fr));gap:8px'>"
                        + "<div class='nd-tile'><div class='nd-tile-k'>TPS</div><div class='nd-tile-v' id='metric-tps' style='color:var(--ok)'>" + tpsValue + "</div></div>"
                        + "<div class='nd-tile'><div class='nd-tile-k'>CPU</div><div class='nd-tile-v' id='metric-cpu' style='color:var(--p)'>" + cpuValue + "%</div></div>"
                        + "<div class='nd-tile'><div class='nd-tile-k'>RAM USED</div><div class='nd-tile-v' id='metric-ram-used'>" + snapshot.ramUsedMb() + " MB</div></div>"
                        + "<div class='nd-tile'><div class='nd-tile-k'>RAM MAX</div><div class='nd-tile-v' id='metric-ram-max' style='color:var(--warn)'>" + snapshot.ramMaxMb() + " MB</div></div></div>")
                + "<section style='background:var(--scl0);border-radius:32px;overflow:hidden;display:flex;flex-direction:column'>"
                + "<div style='display:flex;align-items:center;gap:10px;padding:16px 20px'><span class='material-symbols-rounded' style='color:var(--p)'>terminal</span><span style='flex:1;font-size:16px;font-weight:600'>Server console</span>"
                + "<span style='display:flex;align-items:center;gap:6px;font-size:12px;color:var(--ok);font-weight:600'><span style='width:8px;height:8px;border-radius:4px;background:var(--ok);animation:m3pulse 2s infinite'></span>Streaming</span></div>"
                + "<pre id=\"terminal-output\" style=\"margin:0;height:min(520px,60vh);overflow-y:auto;padding:4px 20px 16px;font:13px/22px 'JetBrains Mono',monospace;color:var(--on);white-space:pre-wrap;word-break:break-word\">Loading console logs…</pre>"
                + "<div style='display:flex;gap:8px;padding:12px;border-top:1px solid var(--olv)'>"
                + "<input type=\"text\" id=\"cmd-input\" autocomplete=\"off\" spellcheck=\"false\" placeholder=\"Enter a command…\" style=\"flex:1;min-width:0;height:48px;border-radius:24px;border:0;background:var(--sch);color:var(--on);padding:0 20px;font:14px 'JetBrains Mono',monospace;outline:none\">"
                + "<button id=\"cmd-send\" type=\"button\" aria-label=\"Send command\" style=\"width:48px;height:48px;border-radius:24px;border:0;background:var(--p);color:var(--op);display:grid;place-items:center;cursor:pointer;flex:none\"><span class='material-symbols-rounded'>arrow_forward</span></button></div></section>"
                + "</div><div class=\"nd-col\">"
                + M3.section("info", "Server information", null,
                "<div style='display:flex;flex-direction:column;gap:4px'>"
                        + infoRow("Runner", escapeHtml(server.runnerType()), null, 0)
                        + infoRow("Address", escapeHtml(server.ipAddress()) + ":" + server.port(), null, 1)
                        + infoRow("Version", "Unknown", "detail-info-version", 2)
                        + infoRow("Status", "Online", "detail-status-badge", 3)
                        + infoRow("Uptime", escapeHtml(snapshot.uptime()), "detail-info-uptime", 4)
                        + infoRow("TPS", tpsValue, "detail-info-tps", 5)
                        + infoRow("CPU", cpuValue + "%", "detail-info-cpu", 6)
                        + infoRow("RAM", escapeHtml(ramText), "detail-info-ram", 7)
                        + infoRow("Max RAM", snapshot.ramMaxMb() + " MB", "detail-info-max-ram", 8)
                        + "</div>")
                + M3.section("group", "Active players", "<span id='players-online-count' style='height:24px;padding:0 10px;border-radius:12px;background:var(--sc2);color:var(--osc2);font:600 12px/24px \"JetBrains Mono\",monospace'>" + players.size() + "</span>",
                "<ul id='detail-player-list' style='list-style:none;margin:0;padding:0;display:flex;flex-direction:column;gap:2px'>" + playerItems + "</ul>")
                + "</div></div>"
                + "<div style='margin-top:16px'>" + fleetDetail(serverId) + ServerToolsPanel.render(serverId) + "</div>"
                + startupLogScript
                + renderLiveConsoleScript(serverId, snapshot.ramMaxMb(), "[]", "[]", "[]", detectServerType(server));
        return HtmlTemplate.page(server.name(), "/server", content, serverHeader(server, "Server overview"));
    }

    private static String infoRow(String label, String value, String id, int index) {
        return "<div style='display:flex;align-items:center;justify-content:space-between;gap:12px;padding:10px 14px;border-radius:" + M3.stackRadius(index, 9)
                + ";background:var(--bg);font-size:14px'><span style='color:var(--onv)'>" + label + "</span><span" + (id == null ? "" : " id='" + id + "'")
                + " style='font-weight:600;text-align:right;overflow-wrap:anywhere'>" + value + "</span></div>";
    }

    private static String renderOfflineStartSection(long serverId, boolean canStart) {
        String action = canStart
                ? "<form method='post' action='/server/action' style='margin:0'><input type='hidden' name='server_id' value='" + serverId + "'><input type='hidden' name='action' value='start'>"
                + "<button type='submit' style='height:56px;padding:0 28px;border:0;border-radius:20px;background:var(--p);color:var(--op);font-size:16px;font-weight:600;display:flex;align-items:center;gap:10px;cursor:pointer' style-hover='border-radius:28px'><span class='material-symbols-rounded'>play_arrow</span>Start server</button></form>"
                : "<div style='font-size:13px;opacity:.85'>You do not have permission to start this server.</div>";
        return "<section style='background:var(--ec);color:var(--oec);border-radius:48px 48px 48px 16px;padding:28px 32px;display:flex;align-items:center;gap:20px;flex-wrap:wrap;position:relative;overflow:hidden'>"
                + M3.shapeSvg(1, 260, "var(--e)", "position:absolute;right:-70px;bottom:-110px;pointer-events:none;opacity:.25;animation:m3spin 60s linear infinite")
                + "<div style='flex:1 1 260px;position:relative'><div style='font-size:14px;font-weight:600'>Server status</div><div style='display:flex;align-items:center;gap:12px'><span class='material-symbols-rounded' style='font-size:40px'>power_off</span><span style='font-size:clamp(32px,6vw,48px);line-height:1.1;font-weight:800;font-variation-settings:\"wdth\" 130'>Offline</span></div>"
                + "<div style='font-size:14px;margin-top:6px;opacity:.9'>Repair files or settings below, then start the server.</div></div>"
                + "<div style='position:relative'>" + action + "</div></section>";
    }

    private static String panelMissing(DatabaseManager.ServerRecord server) {
        return dash.pumpkin.PumpkinServer.lacksDash(server.pathToDir())
                ? "<div id='nd-no-dash' style='margin-bottom:16px;display:flex;align-items:center;gap:12px;flex-wrap:wrap;padding:14px 16px;border-radius:20px;background:var(--warnc);color:var(--onwarnc);font-weight:500'>"
                + "<span class='material-symbols-rounded' aria-hidden='true'>extension_off</span><span style='flex:1 1 200px;min-width:0'>This server runs without Dash, the web panel.</span>"
                + M3.button("filled", "download", "Install Dash", "type='button' data-t='panel-install'") + "</div>" : "";
    }

    private static String renderBootingAwaitingSetupSection(long serverId) {
        return "<section style='background:var(--warnc);color:var(--onwarnc);border-radius:32px;overflow:hidden'>"
                + "<div style='display:flex;align-items:center;gap:16px;padding:20px 24px;flex-wrap:wrap'><m3-loader size='44' color='var(--warn)'></m3-loader>"
                + "<div style='flex:1 1 240px'><div style='font-size:18px;font-weight:700'>Starting server</div><div style='font-size:13px;opacity:.9'>NeoDash launched the start command. The log stays open until the server reports online.</div></div>"
                + "<span id='startup-log-state' style='height:28px;padding:0 12px;border-radius:14px;background:var(--bg);color:var(--on);font-size:12px;font-weight:600;display:flex;align-items:center'>Waiting for output…</span></div>"
                + "<pre id='startup-log-output' style='margin:0;height:360px;overflow-y:auto;padding:16px 24px;background:var(--scl0);color:var(--on);font:12.5px/20px \"JetBrains Mono\",monospace;white-space:pre-wrap;word-break:break-word'>Waiting for startup log…</pre></section>";
    }

    private static String renderBootingRefreshScript(long serverId) {
        return renderBootingRefreshScript(serverId, true);
    }

    private static String renderBootingRefreshScript(long serverId, boolean reloadWhenOnlineImmediately) {
        return "<script>(function(){"
                + "const sid=" + serverId + ";const out=document.getElementById('startup-log-output');const state=document.getElementById('startup-log-state');"
                + "let sawStarting=" + (reloadWhenOnlineImmediately ? "true" : "false") + ";"
                + "function esc(v){return String(v).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}"
                + "async function pollStatus(){try{const resp=await fetch('/api/server/'+sid+'/status',{credentials:'same-origin'});if(!resp.ok){return;}const status=await resp.json();"
                + "if(status&&status.online===false){sawStarting=true;if(state){state.textContent='Server is starting…';}}"
                + "if(status&&status.online===true&&(sawStarting||!/[?&]restart=1/.test(location.search))){window.location.href='/server/plugin-dashboard?id='+encodeURIComponent(sid);}}catch(_){}}"
                + "async function pollLog(){try{const resp=await fetch('/api/server/'+sid+'/console/log',{credentials:'same-origin'});if(!resp.ok){if(state){state.textContent='Log unavailable';}return;}"
                + "const data=await resp.json();const lines=Array.isArray(data&&data.lines)?data.lines:[];"
                + "if(out){out.innerHTML=lines.length?lines.map(esc).join('\\n'):'Waiting for startup log…';out.scrollTop=out.scrollHeight;}"
                + "if(state){state.textContent=lines.length?'Streaming startup log':'Waiting for output…';}}catch(_){if(state){state.textContent='Waiting for output…';}}}"
                + "pollStatus();pollLog();m3.every(pollStatus,3000);m3.every(pollLog,1200);"
                + "})();</script>";
    }

    private static String renderOfflineServerPropertiesEditor(long serverId, DatabaseManager.ServerRecord server) {
        Path rootPath;
        try {
            rootPath = Path.of(server.pathToDir()).toAbsolutePath().normalize();
        } catch (Exception ex) {
            return M3.section("tune", "server.properties", null, M3.banner("error", "Unable to resolve the server path.", "err"));
        }
        if (dash.pumpkin.PumpkinServer.is(rootPath)) {
            return M3.section("tune", "pumpkin.toml", null, M3.banner("info", "Pumpkin keeps its settings in pumpkin.toml. Open it in the file manager while the server is stopped.", "info"));
        }
        Path propertiesFile = rootPath.resolve("server.properties").normalize();
        if (!propertiesFile.startsWith(rootPath)) {
            return M3.section("tune", "server.properties", null, M3.banner("error", "Invalid server.properties location.", "err"));
        }
        Map<String, String> properties = loadServerProperties(propertiesFile);
        StringBuilder fields = new StringBuilder();
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            fields.append("<div data-prop=\"").append(escapeHtml(entry.getKey().toLowerCase(Locale.ROOT))).append("\">")
                    .append(M3.field(escapeHtml(entry.getKey()), "<input type='text' name='prop." + escapeHtml(entry.getKey()) + "' value='" + escapeHtml(entry.getValue()) + "' autocomplete='off' spellcheck='false'>", null))
                    .append("</div>");
        }
        if (fields.isEmpty()) {
            fields.append("<div style='grid-column:1/-1;font-size:13px;color:var(--onv)'>No properties found yet. Values saved here are appended to the file.</div>")
                    .append("<div data-prop='motd'>").append(M3.field("motd", "<input type='text' name='prop.motd' value=''>", null)).append("</div>");
        }
        return "<div id='offline-properties'>" + M3.section("tune", "server.properties", "<span style='font:12px \"JetBrains Mono\",monospace;color:var(--onv);max-width:340px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis' title='" + escapeHtml(propertiesFile.toString()) + "'>" + escapeHtml(propertiesFile.toString()) + "</span>",
                "<label style='display:flex;align-items:center;gap:8px;height:44px;padding:0 16px;border-radius:22px;border:1px solid var(--ol);color:var(--onv);max-width:360px;box-sizing:border-box'><span class='material-symbols-rounded' style='font-size:20px'>search</span>"
                        + "<input id='prop-filter' placeholder='Filter properties…' autocomplete='off' style='border:0;background:none;outline:none;color:var(--on);font-size:14px;flex:1;min-width:0;padding:0;box-shadow:none'></label>"
                        + "<form method='post' action='/server/properties/save' style='display:flex;flex-direction:column;gap:16px;margin:0'><input type='hidden' name='server_id' value='" + serverId + "'>"
                        + "<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(240px,100%),1fr));gap:20px 12px;padding-top:8px;max-height:520px;overflow-y:auto'>" + fields + "</div>"
                        + "<div style='display:flex;justify-content:flex-end'>" + M3.button("filled", "save", "Save properties", null) + "</div></form>"
                        + "<script>(function(){var f=document.getElementById('prop-filter');if(!f)return;f.addEventListener('input',function(){var t=f.value.trim().toLowerCase();[].forEach.call(document.querySelectorAll('[data-prop]'),function(r){r.style.display=!t||r.getAttribute('data-prop').indexOf(t)>=0?'':'none';});});})();</script>")
                + "</div>";
    }

    private static Map<String, String> loadServerProperties(Path propertiesFile) {
        Map<String, String> properties = new LinkedHashMap<>();
        if (propertiesFile == null || !Files.isRegularFile(propertiesFile)) {
            return properties;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(propertiesFile, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return properties;
        }
        for (String line : lines) {
            if (line == null) {
                continue;
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int equals = line.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            String key = line.substring(0, equals).trim();
            if (key.isEmpty()) {
                continue;
            }
            String value = line.substring(equals + 1);
            properties.put(key, value);
        }
        return properties;
    }


    private static String renderLiveConsoleScript(long serverId, int ramMaxMb, String labelsJson,
            String cpuHistoryJson, String ramHistoryJson, String serverType) {
        return "<script>\n"
                + "(function() {\n"
                + "  const sid=" + serverId + ";\n"
                + "  const term=document.getElementById('terminal-output'), input=document.getElementById('cmd-input'), btn=document.getElementById('cmd-send');\n"
                + "  if(!term||!input||!btn){return;}\n"
                + "  window.nativeServerData={isNative:false,cpu:0,ram:0,tps:0,maxRam:0};\n"
                + "  function esc(v){return String(v).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}\n"
                + "  function setText(node,value){if(!node)return; if(window.dashSetText){window.dashSetText(node,value);}else{node.textContent=String(value);}}\n"
                + "  function setStatus(online){const b=document.getElementById('detail-status-badge'); if(!b) return; b.textContent=online?'Online':'Offline'; b.style.color=online?'var(--ok)':'var(--e)';}\n"
                + "  function apply(data){\n"
                + "    const tps=Number(data&&data.tps), cpu=Number(data&&data.cpu), ram=Number(data&&(data.ram??data.ramUsed)), maxRam=Number(data&&(data.maxRamObserved??ram));\n"
                + "    window.nativeServerData.maxRam=Math.max(window.nativeServerData.maxRam||0, Number.isFinite(maxRam)?maxRam:0);\n"
                + "    const tpsText=Number.isFinite(tps)&&tps>0?tps.toFixed(2):'N/A', cpuText=Number.isFinite(cpu)&&cpu>=0?cpu.toFixed(1)+'%':'N/A';\n"
                + "    const ramText=Number.isFinite(ram)&&ram>=0?Math.round(ram)+' MB':'N/A', ramMaxText=window.nativeServerData.maxRam>0?Math.round(window.nativeServerData.maxRam)+' MB':'N/A';\n"
                + "    [['metric-tps',tpsText],['metric-cpu',cpuText],['metric-ram-used',ramText],['metric-ram-max',ramMaxText],['detail-info-tps',tpsText],['detail-info-cpu',cpuText],['detail-info-ram',ramText],['detail-info-max-ram',ramMaxText]].forEach(function(p){setText(document.getElementById(p[0]),p[1]);});\n"
                + "    setText(document.getElementById('detail-info-uptime'),'Running');\n"
                + "    setText(document.getElementById('detail-info-version'),(data&&data.version)?String(data.version):'Unknown');\n"
                + "    setText(document.getElementById('players-online-count'),String(Number(data&&data.playerCount||0)));\n"
                + "    const list=document.getElementById('detail-player-list');\n"
                + "    if(list&&Array.isArray(data&&data.players)){const players=data.players;list.innerHTML=players.length?players.map(function(p,i){var r=players.length===1?'20px':i===0?'20px 20px 6px 6px':i===players.length-1?'6px 6px 20px 20px':'6px';return '<li style=\"display:flex;align-items:center;gap:12px;padding:8px 12px;border-radius:'+r+';background:var(--bg)\"><img data-m3-head=\"'+esc(p)+'\" alt=\"\" style=\"width:32px;height:32px;border-radius:8px;image-rendering:pixelated;opacity:0;transition:opacity .3s\"><span style=\"flex:1;min-width:0;font-weight:600\">'+esc(p)+'</span><span style=\"width:8px;height:8px;border-radius:4px;background:var(--ok)\"></span></li>';}).join(''):'<li style=\"padding:16px;text-align:center;color:var(--onv);font-size:13px\">No players online.</li>';if(m3.heads)m3.heads(list);}\n"
                + "  }\n"
                + "  async function pollStatus(){\n"
                + "    try{const r=await fetch('/api/server/'+sid+'/status',{credentials:'same-origin'}); if(!r.ok) return; const d=await r.json();\n"
                + "      if(d&&d.online===true){window.nativeServerData.isNative=true; window.nativeServerData.cpu=Number(d.cpu||0); window.nativeServerData.ram=Number((d.ram??d.ramUsed)||0); window.nativeServerData.tps=Number(d.tps||0); setStatus(true); apply(d);}\n"
                + "      else {window.nativeServerData.isNative=false;}\n"
                + "    }catch(_){ }\n"
                + "  }\n"
                + "  async function pollLogs(){\n"
                + "    try{const r=await fetch('/api/server/'+sid+'/console/log',{credentials:'same-origin'}); if(!r.ok) return; const d=await r.json(); if(d&&Array.isArray(d.lines)){const near=term.scrollHeight-term.scrollTop-term.clientHeight<80;term.innerHTML=d.lines.length?d.lines.map(esc).join('\\n'):'<span style=\"color:var(--onv)\">No console output yet. It appears here as soon as the server writes logs/latest.log.</span>'; if(near)term.scrollTop=term.scrollHeight;}}catch(_){ }\n"
                + "  }\n"
                + "  function sendCmd(){const c=input.value.trim(); if(!c) return; const fd=new URLSearchParams(); fd.append('command',c); fetch('/api/server/'+sid+'/console/command',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:fd.toString(),credentials:'same-origin'}).then(function(){input.value=''; pollLogs();});}\n"
                + "  btn.addEventListener('click',sendCmd);\n"
                + "  input.addEventListener('keydown',function(e){if(e.key==='Enter'){e.preventDefault();sendCmd();}});\n"
                + "  pollStatus(); pollLogs(); m3.every(pollStatus,3000); m3.every(pollLogs,2000);\n"
                + "})();\n"
                + "</script>";
    }

    private static String renderOfflineFileRescue(long serverId, DatabaseManager.ServerRecord server, String selectedDir) {
        Path rootPath;
        try {
            rootPath = Path.of(server.pathToDir()).toAbsolutePath().normalize();
        } catch (Exception ex) {
            return M3.section("folder_managed", "File rescue", null, M3.banner("error", "The configured server path is invalid.", "err"));
        }
        String normalizedDir = selectedDir == null ? "" : selectedDir.trim().replace('\\', '/');
        if (normalizedDir.startsWith("/")) {
            normalizedDir = normalizedDir.substring(1);
        }
        Path currentDirectory = rootPath;
        if (!normalizedDir.isBlank()) {
            Path candidate = rootPath.resolve(normalizedDir).normalize();
            if (candidate.startsWith(rootPath)) {
                currentDirectory = candidate;
            }
        }
        String currentRelative = currentDirectory.equals(rootPath) ? "" : rootPath.relativize(currentDirectory).toString().replace('\\', '/');
        String currentHref = currentRelative.isBlank() ? "/server?id=" + serverId : "/server?id=" + serverId + "&dir=" + encodeQueryValue(currentRelative);

        List<Path> entries = new ArrayList<>();
        String infoMessage = null;
        if (!Files.isDirectory(currentDirectory)) {
            infoMessage = "Server directory is missing or not accessible.";
        } else {
            try (var stream = Files.list(currentDirectory)) {
                stream.sorted(Comparator.<Path, Boolean>comparing(path -> !Files.isDirectory(path))
                                .thenComparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .forEach(entries::add);
            } catch (IOException ex) {
                infoMessage = "Failed to read server directory.";
            }
        }

        // Breadcrumbs
        StringBuilder crumbs = new StringBuilder("<div style='display:flex;align-items:center;gap:4px;flex-wrap:wrap;flex:1;min-width:0'>");
        crumbs.append(crumb("home", "server", "/server?id=" + serverId, currentRelative.isBlank()));
        if (!currentRelative.isBlank()) {
            StringBuilder acc = new StringBuilder();
            String[] parts = currentRelative.split("/");
            for (int i = 0; i < parts.length; i++) {
                if (acc.length() > 0) acc.append('/');
                acc.append(parts[i]);
                crumbs.append("<span class='material-symbols-rounded' style='color:var(--ol);font-size:18px'>chevron_right</span>")
                        .append(crumb("folder", parts[i], "/server?id=" + serverId + "&dir=" + encodeQueryValue(acc.toString()), i == parts.length - 1));
            }
        }
        crumbs.append("</div>");

        StringBuilder rows = new StringBuilder();
        int itemId = 0;
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            String rel = rootPath.relativize(entry).toString().replace('\\', '/');
            boolean directory = Files.isDirectory(entry);
            String size = directory ? "Folder" : formatSize(Files.exists(entry) ? safeSize(entry) : 0L);
            String openHref = directory ? "/server?id=" + serverId + "&dir=" + encodeQueryValue(rel)
                    : isEditableTextFile(name) ? "/server/files/edit?id=" + serverId + "&file=" + encodeQueryValue(rel)
                    : "/server/files/download?id=" + serverId + "&path=" + encodeQueryValue(rel);
            rows.append("<div data-offline-file-row data-open-href='").append(escapeHtml(openHref)).append("' role='link' tabindex='0' aria-label='")
                    .append(escapeHtml((directory ? "Open folder " : isEditableTextFile(name) ? "Edit file " : "Download file ") + name))
                    .append("' style='position:relative;display:flex;align-items:center;gap:12px;padding:8px 8px 8px 12px;border-radius:20px;background:var(--bg);cursor:pointer;transition:background .2s' style-hover='background:var(--sch)'>")
                    .append("<span style='width:40px;height:40px;border-radius:12px;background:").append(directory ? "var(--sc2);color:var(--osc2)" : "var(--sch);color:var(--onv)")
                    .append(";display:grid;place-items:center;flex:none'><span class='material-symbols-rounded' style='font-size:22px;font-variation-settings:\"FILL\" 1'>")
                    .append(directory ? "folder" : offlineFileIcon(name)).append("</span></span>")
                    .append("<span style='flex:1;min-width:0'><span style='display:block;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>").append(escapeHtml(name))
                    .append("</span><span style='display:block;font-size:12px;color:var(--onv)'>").append(escapeHtml(size)).append("</span></span>")
                    .append(renderOfflineFileActions(serverId, currentRelative, rel, name, directory, itemId++))
                    .append("</div>");
        }
        if (rows.length() == 0) {
            rows.append(M3.empty("folder_open", infoMessage == null ? "This folder is empty" : infoMessage, null));
        }

        boolean canUploadHere = Files.isDirectory(currentDirectory);
        String uploadControls = canUploadHere
                ? "<div style='display:flex;align-items:center;gap:6px;flex-wrap:wrap'>"
                + "<label class='m3b' style='height:40px;padding:0 16px;border-radius:20px;background:var(--p);color:var(--op);font-size:13px;font-weight:600;display:flex;align-items:center;gap:6px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:18px'>upload_file</span>Files<input id='offline-file-upload' type='file' hidden multiple></label>"
                + "<label class='m3b' style='height:40px;padding:0 16px;border-radius:20px;background:var(--sc2);color:var(--osc2);font-size:13px;font-weight:600;display:flex;align-items:center;gap:6px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:18px'>drive_folder_upload</span>Folder<input id='offline-folder-upload' type='file' hidden webkitdirectory directory multiple></label>"
                + "<button id='offline-file-refresh' type='button' title='Refresh' aria-label='Refresh' style='width:40px;height:40px;border-radius:20px;border:0;background:var(--sch);color:var(--on);display:grid;place-items:center;cursor:pointer'><span class='material-symbols-rounded' style='font-size:20px'>refresh</span></button>"
                + "</div>"
                : "";

        return "<section id='offline-file-rescue' style='background:var(--scl);border-radius:32px;padding:20px;display:flex;flex-direction:column;gap:12px'>"
                + "<div style='display:flex;align-items:center;gap:10px;flex-wrap:wrap'><span class='material-symbols-rounded' style='color:var(--p)'>folder_managed</span><span style='font-size:16px;font-weight:600'>File rescue</span>"
                + "<span style='font-size:12px;color:var(--onv)'>Edit, upload and repair files while the server is offline</span><span style='flex:1'></span>" + uploadControls + "</div>"
                + "<div style='display:flex;align-items:center;gap:8px;flex-wrap:wrap'>" + crumbs + "<span id='offline-upload-status' style='font-size:12px;color:var(--onv)'></span></div>"
                + "<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(280px,100%),1fr));gap:6px'>" + rows + "</div>"
                + "<script>(function(){"
                + "const ctl=new AbortController();m3.onLeave(function(){ctl.abort();});const sig={signal:ctl.signal};"
                + "const sid='" + serverId + "',currentDir='" + escapeJsLiteral(currentRelative) + "',returnHref='" + escapeJsLiteral(currentHref) + "';"
                + "const fileInput=document.getElementById('offline-file-upload'),folderInput=document.getElementById('offline-folder-upload'),refreshButton=document.getElementById('offline-file-refresh'),status=document.getElementById('offline-upload-status');"
                + "function setStatus(t){if(status)status.textContent=t||'';}"
                + "function cleanPath(v){return String(v||'').replace(/^\\/+/,'').replace(/\\/+$/,'');}"
                + "function joinPath(b,r){b=cleanPath(b);r=cleanPath(r);return b&&r?b+'/'+r:(b||r);}"
                + "function isProtected(p){p=String(p||'').toLowerCase();const base=p.split('/').pop()||p;return base==='session.lock'||base.endsWith('.lock')||base.endsWith('.lck')||base.endsWith('.pid');}"
                + "async function uploadFiles(files,useRelative){if(!files||!files.length)return;let ok=0,skipped=0,failed=0;setStatus('Uploading '+files.length+' file(s)…');"
                + "for(let i=0;i<files.length;i++){const file=files[i];const rel=cleanPath((useRelative&&file.webkitRelativePath)?file.webkitRelativePath:file.name);const target=joinPath(currentDir,rel);"
                + "if(!target||target.includes('..')||isProtected(target)){skipped++;continue;}"
                + "try{const resp=await fetch('/api/files/upload?serverId='+encodeURIComponent(sid)+'&path='+encodeURIComponent(target),{method:'POST',body:file,credentials:'same-origin'});if(resp.ok){ok++;setStatus('Uploaded '+ok+'/'+files.length);}else{failed++;}}catch(_){failed++;}}"
                + "const bits=[];if(ok)bits.push('Uploaded '+ok);if(skipped)bits.push('skipped '+skipped);if(failed)bits.push('failed '+failed);m3.toast(bits.length?bits.join(' · '):'No files uploaded');setStatus('');if(ok>0)m3.reload();}"
                + "if(fileInput)fileInput.addEventListener('change',function(){uploadFiles(fileInput.files,false);},sig);"
                + "if(folderInput)folderInput.addEventListener('change',function(){uploadFiles(folderInput.files,true);},sig);"
                + "if(refreshButton)refreshButton.addEventListener('click',function(){m3.reload();},sig);"
                + "function open(row){const href=row&&row.getAttribute('data-open-href');if(!href)return;if(href.indexOf('/server/files/download')===0){window.location.href=href;}else{m3.go(href);}}"
                + "document.addEventListener('click',function(e){const t=e.target&&e.target.closest?e.target:null;const row=t?t.closest('[data-offline-file-row][data-open-href]'):null;if(!row)return;if(t.closest('a,button,input,label,form,[data-file-menu]'))return;e.preventDefault();open(row);},sig);"
                + "document.addEventListener('keydown',function(e){if(e.key!=='Enter'&&e.key!==' ')return;const row=e.target&&e.target.matches&&e.target.matches('[data-offline-file-row][data-open-href]')?e.target:null;if(!row)return;e.preventDefault();open(row);},sig);"
                + "function closeMenus(except){document.querySelectorAll('[data-file-menu]').forEach(function(m){if(m!==except){m.hidden=true;}});}"
                + "document.addEventListener('click',function(e){const b=e.target.closest('[data-file-menu-btn]');if(b){e.preventDefault();e.stopPropagation();const m=document.getElementById(b.getAttribute('data-file-menu-btn'));closeMenus(m);if(m){m.hidden=!m.hidden;if(!m.hidden&&!m3.reduced())m.animate([{opacity:0,transform:'translateY(-8px) scaleY(.9)'},{opacity:1,transform:'none'}],{duration:220,easing:m3.STD});}return;}"
                + "if(!e.target.closest('[data-file-menu]'))closeMenus();},sig);"
                + "document.addEventListener('click',async function(e){const r=e.target.closest('[data-rename-form]');if(!r)return;e.preventDefault();const form=document.getElementById(r.getAttribute('data-rename-form'));if(!form)return;"
                + "const name=await m3.ask({icon:'drive_file_rename_outline',title:'Rename',input:'line',inputLabel:'New name',value:r.getAttribute('data-current'),cta:'Rename'});if(!name||typeof name!=='string')return;const v=name.trim();"
                + "if(!v||v.indexOf('/')>=0||v.indexOf('\\\\')>=0||v.indexOf('..')>=0){m3.toast('Use a plain file name.');return;}form.querySelector('input[name=new_name]').value=v;form.requestSubmit?form.requestSubmit():form.submit();},sig);"
                + "})();</script>"
                + "</section>";
    }

    private static String crumb(String icon, String label, String href, boolean current) {
        return "<a href='" + href + "' class='m3b' style='height:36px;padding:0 12px;border-radius:18px;background:" + (current ? "var(--sc2)" : "transparent") + ";color:"
                + (current ? "var(--osc2)" : "var(--onv)") + ";font-size:13px;font-weight:600;display:flex;align-items:center;gap:6px'><span class='material-symbols-rounded' style='font-size:18px'>"
                + icon + "</span>" + escapeHtml(label) + "</a>";
    }

    private static String renderOfflineFileActions(long serverId, String currentRelative, String rel, String name, boolean directory, int itemId) {
        String menuId = "offline-file-menu-" + itemId;
        String renameFormId = "offline-file-rename-form-" + itemId;
        String item = "width:100%;min-height:44px;display:flex;align-items:center;gap:12px;border:0;border-radius:14px;background:transparent;color:var(--on);padding:0 14px;font-size:14px;font-weight:500;cursor:pointer;text-align:left;box-sizing:border-box";
        StringBuilder menu = new StringBuilder();
        menu.append("<div style='position:relative;flex:none'>")
                .append("<button type='button' data-file-menu-btn='").append(menuId).append("' title='More actions' aria-label='More actions' style='width:40px;height:40px;border-radius:20px;border:0;background:transparent;color:var(--onv);display:grid;place-items:center;cursor:pointer' style-hover='background:var(--schh)'><span class='material-symbols-rounded' style='font-size:20px'>more_vert</span></button>")
                .append("<div id='").append(menuId).append("' data-file-menu hidden style='position:absolute;right:0;top:44px;z-index:40;min-width:200px;border-radius:20px;background:var(--schh);box-shadow:0 10px 28px rgba(0,0,0,.3);padding:6px;transform-origin:top right'>");
        if (directory) {
            menu.append("<a href='/server?id=").append(serverId).append("&dir=").append(encodeQueryValue(rel)).append("' class='m3b' style='").append(item).append("' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px;color:var(--p)'>folder_open</span>Open</a>");
        } else {
            if (isEditableTextFile(name)) {
                menu.append("<a href='/server/files/edit?id=").append(serverId).append("&file=").append(encodeQueryValue(rel)).append("' class='m3b' style='").append(item).append("' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px;color:var(--p)'>edit_document</span>Edit</a>");
            }
            menu.append("<a href='/server/files/download?id=").append(serverId).append("&path=").append(encodeQueryValue(rel)).append("' download='").append(escapeHtml(name))
                    .append("' data-m3-full class='m3b' style='").append(item).append("' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px;color:var(--ok)'>download</span>Download</a>");
        }
        menu.append("<form id='").append(renameFormId).append("' method='post' action='/server/files/rename' style='margin:0'>")
                .append("<input type='hidden' name='id' value='").append(serverId).append("'><input type='hidden' name='file' value='").append(escapeHtml(rel))
                .append("'><input type='hidden' name='dir' value='").append(escapeHtml(currentRelative)).append("'><input type='hidden' name='new_name' value=''>")
                .append("<button type='button' data-rename-form='").append(renameFormId).append("' data-current='").append(escapeHtml(name)).append("' style='").append(item)
                .append("' style-hover='background:var(--sch)'><span class='material-symbols-rounded' style='font-size:20px;color:var(--warn)'>drive_file_rename_outline</span>Rename</button></form>")
                .append("<form method='post' action='/server/files/delete' style='margin:0' ")
                .append(M3.confirm("delete", (directory ? "Delete the folder " : "Delete ") + name + "?", directory ? "The folder and everything inside it is removed permanently." : "The file is removed permanently.", "Delete", true))
                .append("><input type='hidden' name='id' value='").append(serverId).append("'><input type='hidden' name='file' value='").append(escapeHtml(rel))
                .append("'><input type='hidden' name='dir' value='").append(escapeHtml(currentRelative)).append("'><input type='hidden' name='confirm' value='1'>")
                .append("<button type='submit' style='").append(item).append(";color:var(--e)' style-hover='background:var(--ec);color:var(--oec)'><span class='material-symbols-rounded' style='font-size:20px'>delete</span>Delete</button></form>")
                .append("</div></div>");
        return menu.toString();
    }

    private static String offlineFileIcon(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jar")) return "deployed_code";
        if (lower.endsWith(".zip") || lower.endsWith(".gz") || lower.endsWith(".tar") || lower.endsWith(".7z") || lower.endsWith(".rar")) return "folder_zip";
        if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".gif")) return "image";
        if (lower.endsWith(".log")) return "receipt_long";
        if (lower.endsWith(".sh") || lower.endsWith(".bat") || lower.endsWith(".cmd") || lower.endsWith(".ps1")) return "terminal";
        return "description";
    }

    private static String detectServerType(DatabaseManager.ServerRecord server) {
        if (server == null) {
            return "UNKNOWN";
        }
        String command = server.startCommand() == null ? "" : server.startCommand().toLowerCase(Locale.ROOT);
        if (command.contains("quilt")) {
            return "QUILT";
        }
        if (command.contains("fabric")) {
            return "FABRIC";
        }
        if (command.contains("vanilla") || command.contains("server.jar")) {
            return "VANILLA";
        }
        if (command.contains("paper")) {
            return "PAPER";
        }
        if (command.contains("purpur")) {
            return "PURPUR";
        }
        if (command.contains("spigot")) {
            return "SPIGOT";
        }
        if (command.contains("bukkit")) {
            return "BUKKIT";
        }
        return "UNKNOWN";
    }

    private static String bridgePackageLabel(DatabaseManager.ServerRecord server) {
        if (server == null) {
            return "Dash";
        }
        String combined = (server.name() == null ? "" : server.name()) + " "
                + (server.pathToDir() == null ? "" : server.pathToDir()) + " "
                + (server.startCommand() == null ? "" : server.startCommand());
        String lower = combined.toLowerCase(Locale.ROOT);
        if (lower.contains("neoforge") || lower.contains("forge")) {
            return "ForgeDash";
        }
        if (lower.contains("fabric") || lower.contains("quilt")) {
            return "FabricDash";
        }
        return "Dash";
    }

    private static boolean isSocketOnline(String host, int port) {
        if (port <= 0 || port > 65535) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(resolveProbeHost(host), port), 1000);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String resolveProbeHost(String configuredHost) {
        if (configuredHost == null || configuredHost.isBlank()) {
            return "127.0.0.1";
        }
        String host = configuredHost.trim();
        if (host.regionMatches(true, 0, "http://", 0, 7)) {
            host = host.substring(7);
        } else if (host.regionMatches(true, 0, "https://", 0, 8)) {
            host = host.substring(8);
        }
        int slash = host.indexOf('/');
        if (slash >= 0) {
            host = host.substring(0, slash);
        }
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end > 0) {
                return host.substring(1, end);
            }
        }
        int firstColon = host.indexOf(':');
        int lastColon = host.lastIndexOf(':');
        if (firstColon > 0 && firstColon == lastColon) {
            host = host.substring(0, lastColon);
        }
        return host.isBlank() ? "127.0.0.1" : host;
    }

    private static long safeSize(Path file) {
        try {
            return Files.size(file);
        } catch (IOException ex) {
            return 0L;
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0d;
        if (kb < 1024.0d) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        double mb = kb / 1024.0d;
        if (mb < 1024.0d) {
            return String.format(Locale.ROOT, "%.1f MB", mb);
        }
        return String.format(Locale.ROOT, "%.1f GB", mb / 1024.0d);
    }

    private static boolean isEditableTextFile(String fileName) {
        if (fileName == null) {
            return false;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        if ("session.lock".equals(lower) || lower.endsWith(".lock") || lower.endsWith(".lck")
                || lower.endsWith(".pid")) {
            return false;
        }
        return lower.endsWith(".yml")
                || lower.endsWith(".yaml")
                || lower.endsWith(".properties")
                || lower.endsWith(".json")
                || lower.endsWith(".txt")
                || lower.endsWith(".log")
                || lower.endsWith(".conf")
                || lower.endsWith(".cfg")
                || lower.endsWith(".ini")
                || lower.endsWith(".toml")
                || lower.endsWith(".xml")
                || lower.endsWith(".mcmeta")
                || lower.endsWith(".md")
                || lower.endsWith(".csv")
                || lower.endsWith(".tsv")
                || lower.endsWith(".sh")
                || lower.endsWith(".bat")
                || lower.endsWith(".cmd")
                || lower.endsWith(".ps1")
                || lower.endsWith(".gradle")
                || lower.endsWith(".java")
                || lower.endsWith(".kt")
                || lower.endsWith(".kts")
                || lower.endsWith(".js")
                || lower.endsWith(".ts")
                || lower.endsWith(".html")
                || lower.endsWith(".css")
                || lower.endsWith(".sql");
    }

    private static double estimateCpuPercent(ServerStateCache.ServerStateSnapshot snapshot) {
        if (snapshot == null || !snapshot.online()) {
            return 0.0d;
        }
        double tps = Math.max(0.0d, Math.min(20.0d, snapshot.tps()));
        return Math.max(0.0d, Math.min(100.0d, ((20.0d - tps) / 20.0d) * 100.0d));
    }

    private static String toJsonArray(List<Double> values) {
        if (values == null || values.isEmpty()) {
            return "[]";
        }
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(String.format(Locale.ROOT, "%.2f", values.get(i)));
        }
        out.append(']');
        return out.toString();
    }

    private static String toIndexLabelsJson(int size) {
        int count = Math.max(1, Math.min(size, 30));
        StringBuilder out = new StringBuilder("[");
        for (int i = 1; i <= count; i++) {
            if (i > 1) {
                out.append(',');
            }
            out.append('\"').append(i).append('\"');
        }
        out.append(']');
        return out.toString();
    }

    private static List<String> fetchActivePlayers(DatabaseManager.ServerRecord server) {
        if (server == null) {
            return List.of();
        }
        try {
            BridgeApiClient client = new BridgeApiClient();
            BridgeApiClient.BridgeResponse response = client.get(server, "players").join();
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return List.of();
            }
            return parsePlayerNames(response.body());
        } catch (CompletionException ex) {
            return List.of();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static List<String> parsePlayerNames(String json) {
        if (json == null) {
            return List.of();
        }
        String trimmed = json.trim();
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            return List.of();
        }
        String body = trimmed.substring(1, trimmed.length() - 1).trim();
        if (body.isBlank()) {
            return List.of();
        }

        List<String> names = new ArrayList<>();
        for (String entry : splitTopLevel(body)) {
            String item = entry.trim();
            if (item.startsWith("\"") && item.endsWith("\"") && item.length() >= 2) {
                names.add(unescapeJson(item.substring(1, item.length() - 1)));
                continue;
            }
            if (item.startsWith("{") && item.endsWith("}")) {
                String name = parseNameFromObject(item);
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    private static List<String> splitTopLevel(String body) {
        List<String> entries = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            current.append(c);

            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            } else if (c == ',' && depth == 0) {
                current.setLength(current.length() - 1);
                entries.add(current.toString());
                current.setLength(0);
            }
        }

        if (!current.isEmpty()) {
            entries.add(current.toString());
        }
        return entries;
    }

    private static String parseNameFromObject(String objectJson) {
        Map<String, String> fields = parseFlatJsonObject(objectJson);
        String name = fields.get("name");
        if (name == null || name.isBlank()) {
            name = fields.get("player");
        }
        if (name == null || name.isBlank()) {
            name = fields.get("username");
        }
        return name == null ? "" : name;
    }

    private static Map<String, String> parseFlatJsonObject(String objectJson) {
        java.util.LinkedHashMap<String, String> fields = new java.util.LinkedHashMap<>();
        String inner = objectJson.substring(1, objectJson.length() - 1).trim();
        if (inner.isEmpty()) {
            return fields;
        }
        for (String pair : splitTopLevel(inner)) {
            int idx = indexOfTopLevelColon(pair);
            if (idx <= 0) {
                continue;
            }
            String rawKey = pair.substring(0, idx).trim();
            String rawValue = pair.substring(idx + 1).trim();
            if (rawKey.length() < 2 || !rawKey.startsWith("\"") || !rawKey.endsWith("\"")) {
                continue;
            }
            String key = unescapeJson(rawKey.substring(1, rawKey.length() - 1)).toLowerCase(Locale.ROOT);
            fields.put(key, normalizeJsonValue(rawValue));
        }
        return fields;
    }

    private static int indexOfTopLevelColon(String value) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (c == '{' || c == '[') {
                depth++;
                continue;
            }
            if (c == '}' || c == ']') {
                depth--;
                continue;
            }
            if (c == ':' && depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static String normalizeJsonValue(String rawValue) {
        if (rawValue == null) {
            return "";
        }
        String value = rawValue.trim();
        if (value.isBlank() || "null".equals(value)) {
            return "";
        }
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
            return unescapeJson(value.substring(1, value.length() - 1));
        }
        return value;
    }

    private static String unescapeJson(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                sb.append(c);
                continue;
            }
            char next = value.charAt(++i);
            switch (next) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (i + 4 < value.length()) {
                        String hex = value.substring(i + 1, i + 5);
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                            i += 4;
                        } catch (NumberFormatException ex) {
                            sb.append('u').append(hex);
                            i += 4;
                        }
                    } else {
                        sb.append('u');
                    }
                }
                default -> sb.append(next);
            }
        }
        return sb.toString();
    }

    private static String urlEncodeSegment(String value) {
        if (value == null || value.isBlank()) {
            return "Steve";
        }
        return URLEncoder.encode(value.trim(), StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodeQueryValue(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String normalizeVersionValue(String version) {
        if (version == null) {
            return "";
        }
        String normalized = version.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            normalized = normalized.substring(1);
        }
        normalized = normalized.replaceAll("[^0-9.]", "");
        return normalized;
    }

    private static int compareVersionValues(String current, String latest) {
        String[] currentParts = normalizeVersionValue(current).split("\\.");
        String[] latestParts = normalizeVersionValue(latest).split("\\.");
        int max = Math.max(currentParts.length, latestParts.length);
        for (int i = 0; i < max; i++) {
            int c = i < currentParts.length ? safeParseVersionPart(currentParts[i]) : 0;
            int l = i < latestParts.length ? safeParseVersionPart(latestParts[i]) : 0;
            if (c < l) {
                return -1;
            }
            if (c > l) {
                return 1;
            }
        }
        return 0;
    }

    private static int safeParseVersionPart(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static String escapeJsLiteral(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\")
                .replace("'", "\\'")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("<", "\\x3C")
                .replace(">", "\\x3E")
                .replace("&", "\\x26");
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

    private record ServerLiveData(
            DatabaseManager.ServerRecord server,
            ServerStateCache.ServerStateSnapshot snapshot) {

        private boolean online() {
            return snapshot != null && snapshot.running();
        }

        private boolean panel() {
            return snapshot != null && snapshot.online();
        }
    }
}
