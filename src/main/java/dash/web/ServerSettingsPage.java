package dash.web;

import dash.data.DatabaseManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Per-server settings and offline permissions in the "Dash M3 Expressive v2" design language. */
public class ServerSettingsPage {

    public static String render(long currentUserId, long serverId, DatabaseManager.ServerRecord server, boolean success, String errorMessage,
            List<DatabaseManager.ServerUserPermissionView> userPermissions, boolean canEditRuntime) {
        if (server == null) {
            return notFound("Server Settings", "/server/settings");
        }
        String runnerType = server.runnerType() == null ? "SCREEN" : server.runnerType().trim().toUpperCase();
        String bridgePortValue = server.bridgeApiPort() == null ? "" : String.valueOf(server.bridgeApiPort());
        String dashPortValue = server.dashPort() == null ? "8080" : String.valueOf(server.dashPort());
        String bridgeSecretValue = canEditRuntime && server.bridgeSecret() != null ? server.bridgeSecret() : "";
        String publicUrlValue = server.publicUrl() == null ? "" : server.publicUrl();

        StringBuilder notices = new StringBuilder();
        if (errorMessage != null && !errorMessage.isBlank()) {
            notices.append(M3.banner("error", escapeHtml(errorMessage), "err"));
        } else if (success) {
            notices.append(M3.banner("check_circle", "Server settings saved.", "ok"));
        }
        try {
            Path propertiesPath = Path.of(server.pathToDir()).resolve("server.properties").toAbsolutePath().normalize();
            if (!Files.exists(propertiesPath)) {
                notices.append(M3.banner("info", "server.properties does not exist yet. NeoDash uses defaults until the first boot creates it.", "info"));
            }
        } catch (Exception ignored) {
            notices.append(M3.banner("info", "The server.properties path is not readable yet. Showing default values.", "info"));
        }
        if (!canEditRuntime) {
            notices.append(M3.banner("lock", "Host path, runner, start command and bridge secret are Main-Admin-only because they control what runs on this host.", "info"));
        }

        String runner = canEditRuntime
                ? Nd.field("Runner", "<select name='runner_type'><option value='DOCKER'" + ("DOCKER".equals(runnerType) ? " selected" : "") + ">Docker</option><option value='SCREEN'"
                + ("SCREEN".equals(runnerType) ? " selected" : "") + ">Screen</option></select>", "How NeoDash starts and stops this server.")
                : Nd.locked("Runner", "runner_type", runnerType, "Main-Admin-only runtime setting.");
        String path = canEditRuntime
                ? Nd.field("Server directory", "<input type='text' name='path_to_dir' required value='" + escapeHtml(server.pathToDir()) + "' spellcheck='false'>", "Absolute server root on this host.")
                : Nd.locked("Server directory", "path_to_dir", server.pathToDir(), "Absolute server root on this host.");
        String start = canEditRuntime
                ? Nd.field("Start command", "<input type='text' name='start_command' required value='" + escapeHtml(server.startCommand()) + "' spellcheck='false'>", "Container id (Docker) or startup command (Screen). Do not call screen yourself.")
                : Nd.locked("Start command", "start_command", server.startCommand(), "Container id (Docker) or startup command (Screen).");
        String secret = "<div style='grid-column:1/-1;position:relative'>"
                + M3.field("Bridge secret", "<input type='password' id='bridge_secret_input' name='bridge_secret' value='" + escapeHtml(bridgeSecretValue) + "' autocomplete='off'"
                + (canEditRuntime ? "" : " disabled") + " placeholder='" + (canEditRuntime ? "Shared secret from the Dash bridge config" : "Hidden · Main-Admin-only") + "'>", null)
                + (canEditRuntime ? "" : "<input type='hidden' name='bridge_secret' value=''>")
                + "<div id='bridge_secret_hint' style='font-size:12px;line-height:16px;padding:4px 16px 0;color:var(--onv)'>Signs SSO redirects to Dash, FabricDash and ForgeDash.</div></div>";

        String form = "<form method='post' action='/server/settings?id=" + serverId + "' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                + "<input type='hidden' name='id' value='" + serverId + "'><input type='hidden' name='server_id' value='" + serverId + "'>"
                + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(440px,100%),1fr));gap:16px;align-items:start'>"
                + M3.section("badge", "Identity", null, Nd.grid(
                Nd.field("Name", "<input type='text' name='name' required value='" + escapeHtml(server.name()) + "'>", "Shown on the server cards.")
                        + Nd.field("IP address", "<input type='text' name='ip_address' required value='" + escapeHtml(server.ipAddress()) + "'>", "Host where the bridge is reachable.")
                        + Nd.field("Game port", "<input type='number' name='port' required value='" + server.port() + "'>", "Minecraft server port.")
                        + Nd.field("Panel port", "<input type='number' name='dash_port' required value='" + escapeHtml(dashPortValue) + "'>", "Dash / FabricDash / ForgeDash web + SSO port.")))
                + M3.section("terminal", "Runtime", null, Nd.grid(path + runner + Nd.wide(start)))
                + M3.section("hub", "Bridge & SSO", null, Nd.grid(
                Nd.field("Bridge API port", "<input type='number' name='bridge_api_port' value='" + escapeHtml(bridgePortValue) + "'>", "Optional bridge HTTP API port.")
                        + Nd.field("Public panel URL", "<input type='text' name='public_url' value='" + escapeHtml(publicUrlValue) + "' placeholder='https://panel.example.com'>", "Browser-facing HTTPS URL of the server's panel.")
                        + secret)
                + "<div style='display:flex;flex-direction:column;gap:8px'>"
                + Nd.toggle("Use the public SSL URL", "SSO opens the public HTTPS panel URL instead of http://server-ip:port.", "ssl_enabled", "ssl_enabled_toggle", server.sslEnabled(), true)
                + Nd.toggle("Open the bridge panel", "The server card opens the Dash / FabricDash / ForgeDash UI. Off keeps NeoDash's native server page.", "use_plugin_interface", "use_plugin_interface_toggle", server.usePluginInterface(), true)
                + "</div>")
                + "</div>"
                + "<div class='m3-savebar' style='position:sticky;bottom:16px;display:flex;justify-content:flex-end;z-index:5;pointer-events:none'><div style='pointer-events:auto;box-shadow:0 6px 20px rgba(0,0,0,.3);border-radius:16px'>"
                + M3.button("filled", "save", "Save settings", null) + "</div></div></form>";

        String script = "<script>(function(){"
                + "var secretInput=document.getElementById('bridge_secret_input'),sslToggle=document.getElementById('ssl_enabled_toggle'),publicUrl=document.querySelector('input[name=\"public_url\"]'),serverIp=document.querySelector('input[name=\"ip_address\"]'),hint=document.getElementById('bridge_secret_hint');"
                + "function syncSsl(){if(!sslToggle||!publicUrl||!serverIp)return;publicUrl.required=sslToggle.checked;serverIp.required=sslToggle.checked;}"
                + "if(sslToggle){sslToggle.addEventListener('change',syncSsl);syncSsl();}"
                + "if(!secretInput)return;"
                + "function checkSecret(){var secret=secretInput.value.trim();if(!secret){return;}"
                + "fetch('/api/check-bridge-secret',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:'server_id=" + serverId + "&secret='+encodeURIComponent(secret)}).then(function(r){return r.json();}).then(function(d){if(!hint)return;"
                + "if(d.matches){hint.textContent='Secret matches the bridge config';hint.style.color='var(--ok)';}else{hint.textContent='Secret does not match the bridge config';hint.style.color='var(--warn)';}}).catch(function(){});}"
                + "secretInput.addEventListener('change',checkSecret);secretInput.addEventListener('blur',checkSecret);"
                + "})();</script>";

        String content = HtmlTemplate.serverBar(serverId)
                + "<div data-screen-label=\"Server settings\" style=\"display:flex;flex-direction:column;gap:16px\">" + notices
                + (HtmlTemplate.can("dash.web.permissions.manage")
                ? "<div>" + M3.linkButton("tonal", "admin_panel_settings", "Who can manage this server", "/server/permissions?id=" + serverId, null) + "</div>" : "")
                + form + "</div>" + script;
        return HtmlTemplate.page("Server Settings", "/server/settings", content,
                new HtmlTemplate.Header("server-settings", server.name(), "Server settings", "/"));
    }

    public static String renderPermissions(long currentUserId, long serverId, DatabaseManager.ServerRecord server,
            boolean success, String errorMessage, List<DatabaseManager.ServerUserPermissionView> userPermissions) {
        if (server == null) {
            return notFound("Server Permissions", "/server/permissions");
        }
        StringBuilder notices = new StringBuilder();
        if (errorMessage != null && !errorMessage.isBlank()) {
            notices.append(M3.banner("error", escapeHtml(errorMessage), "err"));
        } else if (success) {
            notices.append(M3.banner("check_circle", "Server permissions saved.", "ok"));
        }
        StringBuilder cards = new StringBuilder();
        if (userPermissions == null || userPermissions.isEmpty()) {
            cards.append("<section style='background:var(--scl);border-radius:32px;padding:8px'>").append(M3.empty("group_off", "No users yet", "Create users first, then grant them access here.")).append("</section>");
        } else {
            cards.append("<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(360px,100%),1fr));gap:16px'>");
            for (DatabaseManager.ServerUserPermissionView view : userPermissions) {
                long id = view.userId();
                cards.append("<section style='background:var(--scl);border-radius:28px;padding:16px;display:flex;flex-direction:column;gap:8px'>")
                        .append("<div style='display:flex;align-items:center;gap:12px;padding:0 4px 4px'>").append(M3.avatar(view.username(), (int) id, 40, 16, 700, null))
                        .append("<div style='flex:1;min-width:0'><div style='font-weight:650'>").append(escapeHtml(view.username())).append("</div><div style='font-size:12px;color:var(--onv)'>")
                        .append(escapeHtml(view.globalRole())).append("</div></div>").append(view.mainAdmin() ? M3.chip("Main admin", "ok") : "").append("</div>")
                        .append(Nd.toggle("Start the server", "Start it from NeoDash while it is offline.", "perm_start_" + id, null, view.canStart(), true))
                        .append(Nd.toggle("Files", "Browse, edit, upload and delete server files.", "perm_files_" + id, null, view.canFiles(), true))
                        .append(Nd.toggle("server.properties", "Edit the Minecraft server properties.", "perm_props_" + id, null, view.canProperties(), true))
                        .append(Nd.toggle("Server settings", "Change ports, bridge and SSO settings of this server.", "perm_settings_" + id, null, view.canServerSettings(), true))
                        .append("</section>");
            }
            cards.append("</div>");
        }
        String content = HtmlTemplate.serverBar(serverId)
                + "<div data-screen-label=\"Server permissions\" style=\"display:flex;flex-direction:column;gap:16px\">" + notices
                + "<p style='margin:0 4px;font-size:14px;color:var(--onv)'>Offline rights per user for " + escapeHtml(server.name()) + ". Global roles still apply on top.</p>"
                + "<form method='post' action='/server/permissions?id=" + serverId + "' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                + "<input type='hidden' name='id' value='" + serverId + "'><input type='hidden' name='server_id' value='" + serverId + "'>"
                + cards
                + "<div class='m3-savebar' style='position:sticky;bottom:16px;display:flex;justify-content:flex-end;z-index:5;pointer-events:none'><div style='pointer-events:auto;box-shadow:0 6px 20px rgba(0,0,0,.3);border-radius:16px'>"
                + M3.button("filled", "save", "Save permissions", null) + "</div></div></form></div>";
        return HtmlTemplate.page("Server Permissions", "/server/permissions", content,
                new HtmlTemplate.Header("server-permissions", server.name(), "Server permissions", "/"));
    }

    private static String notFound(String title, String path) {
        return HtmlTemplate.page(title, path, "<section style='background:var(--scl);border-radius:32px;padding:8px'>" + M3.empty("dns", "Server not found", "It may have been removed from NeoDash.") + "</section>",
                new HtmlTemplate.Header("server", title, "Servers", "/"));
    }

    private static String escapeHtml(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
