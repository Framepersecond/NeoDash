package dash.web;

import java.util.List;

/** Server discovery (scan the machine or one folder, then add what was found) in the M3 design language. */
public class ScanServersPage {

    public record ScannedServer(
            String folderName,
            String directory,
            String serverType,
            String minecraftVersion,
            int port,
            String startCommand,
            String ramMax,
            boolean dashInstalled,
            int dashPort,
            int bridgePort,
            String bridgeSecret,
            boolean alreadyAdded,
            List<String> evidence) {

        public ScannedServer(String folderName, String directory, String serverType, String minecraftVersion, int port, String startCommand,
                String ramMax, boolean dashInstalled, int dashPort, int bridgePort, String bridgeSecret, boolean alreadyAdded) {
            this(folderName, directory, serverType, minecraftVersion, port, startCommand, ramMax, dashInstalled, dashPort, bridgePort, bridgeSecret, alreadyAdded, List.of());
        }
    }

    public static String renderForm(long userId, String message, String error) {
        String content = "<div data-screen-label=\"Scan\" style=\"display:flex;flex-direction:column;gap:16px;max-width:980px\">"
                + Nd.notice(message, error)
                + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(380px,100%),1fr));gap:16px;align-items:start'>"
                + "<section style='background:var(--pc);color:var(--opc);border-radius:48px 48px 48px 16px;padding:28px;display:flex;flex-direction:column;gap:16px;position:relative;overflow:hidden'>"
                + M3.shapeSvg(3, 240, "var(--p)", "position:absolute;right:-60px;bottom:-90px;pointer-events:none;opacity:.25;animation:m3spin 50s linear infinite")
                + "<span class='material-symbols-rounded' style='font-size:40px;position:relative'>travel_explore</span>"
                + "<div style='position:relative'><div style='font-size:24px;line-height:32px;font-weight:700'>Scan this machine</div><div style='font-size:14px;opacity:.9'>Search every drive for Minecraft servers (server.properties or server jars).</div></div>"
                + "<form method='post' action='/scan-servers' style='margin:0;position:relative'><input type='hidden' name='scan_system' value='true'>"
                + "<button type='submit' style='height:52px;padding:0 24px;border:0;border-radius:18px;background:var(--p);color:var(--op);font-size:15px;font-weight:600;display:flex;align-items:center;gap:8px;cursor:pointer' style-hover='border-radius:26px'><span class='material-symbols-rounded'>radar</span>Scan whole system</button></form></section>"
                + M3.section("folder_open", "Scan one folder", null,
                "<div style='font-size:13px;color:var(--onv)'>Recursively search a path for server installations.</div>"
                        + "<form method='post' action='/scan-servers' style='display:flex;flex-direction:column;gap:16px;margin:8px 0 0'>"
                        + M3.field("Directory", "<input type='text' name='scan_dir' required placeholder='/home/mc/servers' spellcheck='false'>", null)
                        + Nd.actions(M3.button("tonal", "search", "Scan directory", null)) + "</form>")
                + "</div></div>";
        return HtmlTemplate.page("Scan for servers", "/scan-servers", content);
    }

    public static String renderResults(long userId, String scanDir, List<ScannedServer> servers, String message, String error, List<String> permissionErrors) {
        StringBuilder cards = new StringBuilder();
        if (servers.isEmpty()) {
            cards.append("<div style='grid-column:1/-1;background:var(--scl);border-radius:32px;padding:8px'>")
                    .append(M3.empty("search_off", "No Minecraft servers found", "The folder needs subfolders with server.properties or a server jar.")).append("</div>");
        }
        for (int i = 0; i < servers.size(); i++) {
            ScannedServer s = servers.get(i);
            String idx = String.valueOf(i);
            String type = s.serverType() != null && !s.serverType().isBlank() ? esc(s.serverType()) : "Unknown type";
            String version = s.minecraftVersion() != null && !s.minecraftVersion().isBlank() ? esc(s.minecraftVersion()) : "Unknown version";
            cards.append("<article style='background:var(--scl);border-radius:32px;padding:20px;display:flex;flex-direction:column;gap:12px'>")
                    .append("<div id='scan-preview-").append(idx).append("' style='display:flex;flex-direction:column;gap:12px'>")
                    .append("<div style='display:flex;align-items:center;gap:12px'>").append(M3.shapeIcon(i % 7, 48, s.alreadyAdded() ? "var(--okc)" : "var(--sc2)", s.alreadyAdded() ? "var(--onokc)" : "var(--osc2)", "dns", 24, true))
                    .append("<div style='flex:1;min-width:0'><div style='font-size:17px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>").append(esc(s.folderName()))
                    .append("</div><div style='font:12px \"JetBrains Mono\",monospace;color:var(--onv);overflow-wrap:anywhere'>").append(esc(s.directory())).append("</div></div>")
                    .append(M3.chip(":" + s.port(), "neutral")).append("</div>")
                    .append("<div style='display:flex;gap:6px;flex-wrap:wrap'>").append(M3.chip(type, "neutral")).append(M3.chip(version, "neutral"))
                    .append(s.dashInstalled() ? M3.chip("Bridge detected", "ok") : M3.chip("No bridge", "neutral"))
                    .append(s.alreadyAdded() ? M3.chip("Already added", "ok") : "").append("</div>");
            if (s.startCommand() != null && !s.startCommand().isBlank()) {
                cards.append("<div style='font:12px \"JetBrains Mono\",monospace;padding:8px 12px;border-radius:14px;background:var(--bg);overflow-wrap:anywhere'>").append(esc(s.startCommand())).append("</div>");
            }
            if (s.evidence() != null && !s.evidence().isEmpty()) {
                cards.append("<div style='font-size:12px;color:var(--onv);display:flex;gap:6px;align-items:flex-start'><span class='material-symbols-rounded' style='font-size:16px'>verified</span><span>Recognised by ")
                        .append(esc(String.join(", ", s.evidence()))).append("</span></div>");
            }
            if (s.ramMax() != null && !s.ramMax().isBlank()) {
                cards.append("<div style='font-size:12px;color:var(--onv)'>RAM ").append(esc(s.ramMax())).append("</div>");
            }
            if (s.alreadyAdded()) {
                cards.append("<div style='height:44px;border-radius:22px;background:var(--bg);color:var(--onv);display:flex;align-items:center;justify-content:center;gap:8px;font-weight:600'><span class='material-symbols-rounded' style='font-size:20px'>check_circle</span>Already in NeoDash</div>");
            } else {
                cards.append("<button type='button' data-scan-open='").append(idx).append("' style='height:44px;border:0;border-radius:22px;background:var(--p);color:var(--op);font-weight:600;display:flex;align-items:center;justify-content:center;gap:8px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:20px'>add</span>Add to NeoDash</button>");
            }
            cards.append("</div>");
            if (!s.alreadyAdded()) {
                cards.append("<div id='scan-form-").append(idx).append("' style='display:none'><form method='post' action='/scan-servers/add' style='display:flex;flex-direction:column;gap:16px;margin:0'>")
                        .append("<input type='hidden' name='scan_dir' value='").append(esc(scanDir)).append("'>")
                        .append(Nd.grid(
                                Nd.wide(Nd.field("Name", "<input type='text' name='name' required placeholder='Enter a name for this server'>", null))
                                        + Nd.wide(Nd.field("Directory", "<input type='text' name='path_to_dir' value='" + esc(s.directory()) + "' spellcheck='false'>", null))
                                        + Nd.field("IP address", "<input type='text' name='ip_address' value='127.0.0.1'>", null)
                                        + Nd.field("Runner", "<select name='runner_type'><option value='SCREEN' selected>Screen</option><option value='DOCKER'>Docker</option></select>", null)
                                        + Nd.wide(Nd.field("Start command", "<input type='text' name='start_command' value='" + esc(s.startCommand() != null ? s.startCommand() : "./start.sh") + "' spellcheck='false'>", null))
                                        + Nd.field("Game port", "<input type='number' name='server_port' min='1' max='65535' value='" + s.port() + "'>", null)
                                        + Nd.field("Panel port", "<input type='number' name='dash_port' min='1' max='65535' value='" + (s.dashPort() > 0 ? s.dashPort() : 8080) + "'>", null)
                                        + Nd.field("Bridge port", "<input type='number' name='bridge_port' min='1' max='65535' value='" + (s.bridgePort() > 0 ? s.bridgePort() : 8081) + "'>", null)
                                        + Nd.field("Bridge secret", "<input type='text' name='bridge_secret' value='" + esc(s.bridgeSecret() != null ? s.bridgeSecret() : "") + "' placeholder='Shared secret'>", null)
                                        + Nd.wide(Nd.field("Public panel URL", "<input type='text' name='public_url' placeholder='https://panel.example.com'>", null))))
                        .append(Nd.toggle("Use the public SSL URL", null, "ssl_enabled", "scan-ssl-" + idx, false, true))
                        .append(Nd.toggle("Use the Dash bridge", null, "use_plugin_interface", "scan-bridge-" + idx, s.dashInstalled(), true))
                        .append(Nd.actions("<button type='button' data-scan-close='" + idx + "' style='height:44px;padding:0 18px;border:0;border-radius:22px;background:transparent;color:var(--p);font-weight:600;cursor:pointer'>Cancel</button>"
                                + M3.button("filled", "add", "Add server", null)))
                        .append("</form></div>");
            }
            cards.append("</article>");
        }
        String where = "/".equals(scanDir) ? "across the whole system" : "in " + esc(scanDir);
        String content = "<div data-screen-label=\"Scan results\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + Nd.notice(message, error)
                + "<div style='display:flex;align-items:center;gap:12px;flex-wrap:wrap'><div style='flex:1;min-width:0;font-size:15px'><b>" + servers.size() + "</b> server" + (servers.size() == 1 ? "" : "s") + " found "
                + "<span style='color:var(--onv)'>" + where + "</span></div>" + M3.linkButton("tonal", "radar", "Scan again", "/scan-servers", null) + "</div>"
                + "<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(360px,100%),1fr));gap:16px;align-items:start'>" + cards + "</div>"
                + permissionErrorsSection(permissionErrors)
                + "</div>"
                + "<script>(function(){document.querySelectorAll('[data-scan-open]').forEach(function(b){b.addEventListener('click',function(){var i=b.getAttribute('data-scan-open');document.getElementById('scan-preview-'+i).style.display='none';var f=document.getElementById('scan-form-'+i);f.style.display='block';if(!m3.reduced()&&f.animate)f.animate([{opacity:0,transform:'translateY(12px)'},{opacity:1,transform:'none'}],{duration:360,easing:m3.EXP});});});"
                + "document.querySelectorAll('[data-scan-close]').forEach(function(b){b.addEventListener('click',function(){var i=b.getAttribute('data-scan-close');document.getElementById('scan-form-'+i).style.display='none';document.getElementById('scan-preview-'+i).style.display='flex';});});})();</script>";
        return HtmlTemplate.page("Scan results", "/scan-servers", content);
    }

    private static String permissionErrorsSection(List<String> errors) {
        if (errors == null || errors.isEmpty()) return "";
        StringBuilder items = new StringBuilder();
        for (String error : errors) {
            items.append("<li style='font:12px \"JetBrains Mono\",monospace;color:var(--onv);padding:6px 4px;overflow-wrap:anywhere'>").append(esc(error)).append("</li>");
        }
        return "<details style='background:var(--scl);border-radius:28px;padding:0 20px'><summary style='list-style:none;cursor:pointer;display:flex;align-items:center;gap:10px;padding:16px 0;font-weight:600'>"
                + "<span class='material-symbols-rounded' style='color:var(--warn)'>lock</span><span style='flex:1'>Skipped " + errors.size() + " unreadable path" + (errors.size() == 1 ? "" : "s")
                + "<span style='display:block;font-size:12px;font-weight:400;color:var(--onv)'>Permission errors only; no readable server was missed.</span></span><span class='material-symbols-rounded'>expand_more</span></summary>"
                + "<ul style='margin:0;padding:0 0 16px;list-style:none;max-height:320px;overflow-y:auto'>" + items + "</ul></details>";
    }

    private static String esc(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
