package dash.web;

import dash.NeoDash;
import dash.DiscordWebhookManager;
import dash.DiscordWebhookManager.WebhookEntry;

import java.util.List;

/**
 * Web page for managing core plugin settings (config.yml) and Discord webhooks.
 */
public class PluginSettingsPage {

    public static String render(String message) {
        boolean canWrite = HtmlTemplate.can("dash.web.pluginsettings.write");

        int currentPort = NeoDash.getWebPort();
        dash.data.DatabaseManager db = NeoDash.getDatabaseManager();
        String panelUrl = db != null
                ? db.getGlobalSetting("panel_url", System.getProperty("neodash.panel-url", System.getProperty("panel-url", "")))
                : System.getProperty("neodash.panel-url", System.getProperty("panel-url", ""));
        boolean sslEnabled = Boolean.parseBoolean(db != null
                ? db.getGlobalSetting("ssl_enabled", System.getProperty("neodash.ssl-enabled", System.getProperty("ssl-enabled", "false")))
                : System.getProperty("neodash.ssl-enabled", System.getProperty("ssl-enabled", "false")));
        String basePath = db != null
                ? db.getGlobalSetting("base_path", System.getProperty("neodash.base-path", System.getProperty("base-path", "")))
                : System.getProperty("neodash.base-path", System.getProperty("base-path", ""));
        int maxBackups = readIntProperty("neodash.backups.max-backups", 10);

        // -- Webhook section --
        DiscordWebhookManager whMgr = NeoDash.getDiscordWebhookManager();
        List<WebhookEntry> webhooks = whMgr != null ? whMgr.getWebhooks() : List.of();

        StringBuilder webhookRows = new StringBuilder();
        for (int i = 0; i < webhooks.size(); i++) {
            webhookRows.append(webhookRow(String.valueOf(i), webhooks.get(i).url(), webhooks.get(i).events(), canWrite));
        }
        String ro = canWrite ? "" : " readonly";
        String general = M3.section("tune", "Panel", null, Nd.grid(
                Nd.field("Web port", "<input type='number' name='web_port' value='" + currentPort + "' min='1' max='65535'" + ro + ">", "Changing the port needs a restart.")
                        + Nd.field("Max backups", "<input type='number' name='max_backups' value='" + maxBackups + "' min='1' max='100'" + ro + ">", "Older backups are pruned.")
                        + Nd.wide(Nd.field("Panel URL", "<input type='text' name='panel_url' value='" + escapeHtml(panelUrl) + "' placeholder='https://panel.example.com'" + ro + " spellcheck='false'>", "Public base URL used for setup links."))
                        + Nd.wide(Nd.field("Base path", "<input type='text' name='base_path' value='" + escapeHtml(basePath) + "' placeholder='/admin'" + ro + " spellcheck='false'>", "Sub-path behind a reverse proxy; blank when served at the root.")))
                + Nd.toggle("Use the SSL public URL", "Links and SSO use the HTTPS panel URL.", "ssl_enabled", "ssl-enabled-toggle", sslEnabled, canWrite));
        String hooks = M3.section("webhook", "Discord webhooks", M3.chip(webhooks.size() + " configured", "neutral"),
                "<div id='webhook-list' style='display:flex;flex-direction:column;gap:8px'>" + webhookRows + "</div>"
                        + (webhooks.isEmpty() ? "<div id='webhook-empty' style='font-size:13px;color:var(--onv)'>No webhooks yet.</div>" : "")
                        + (canWrite ? "<div>" + M3.button("tonal", "add", "Add webhook", "type='button' id='add-webhook-btn'") + "</div>" : ""));
        String content = "<div data-screen-label=\"Panel settings\" style=\"display:flex;flex-direction:column;gap:16px;max-width:1100px\">"
                + Nd.notice(message, null)
                + "<form method='post' action='/action' id='plugin-settings-form' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                + "<input type='hidden' name='action' value='save_plugin_settings'>"
                + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(440px,100%),1fr));gap:16px;align-items:start'>" + general + hooks + "</div>"
                + (canWrite ? "<div class='m3-savebar' style='display:flex;justify-content:flex-end'>" + M3.button("filled", "save", "Save settings", null) + "</div>" : "")
                + "</form></div>"
                + webhookScript(canWrite)
                + sslScript(canWrite);
        return HtmlTemplate.page("Panel settings", "/plugin-settings", content);
    }

    private static String webhookRow(String index, String url, java.util.Collection<String> events, boolean canWrite) {
        StringBuilder chips = new StringBuilder();
        for (String evt : DiscordWebhookManager.ALL_EVENTS) {
            boolean checked = events != null && events.contains(evt);
            chips.append("<label class='m3-fchip'><input type='checkbox' hidden name='wh_evt_").append(index).append("_").append(evt).append("'")
                    .append(checked ? " checked" : "").append(canWrite ? "" : " disabled").append("><span class='material-symbols-rounded m3-fchip-check'>check</span>")
                    .append(eventLabel(evt)).append("</label>");
        }
        return "<div data-wh-row style='background:var(--bg);border-radius:24px;padding:12px;display:flex;flex-direction:column;gap:10px'>"
                + "<div style='display:flex;gap:8px;align-items:center'><span class='material-symbols-rounded' style='color:var(--p)'>link</span>"
                + "<input type='text' name='wh_url_" + index + "' value='" + escapeHtml(url) + "' placeholder='https://discord.com/api/webhooks/…'" + (canWrite ? "" : " readonly") + " spellcheck='false' style='flex:1;min-width:0;font-family:JetBrains Mono,monospace;font-size:13px'>"
                + (canWrite ? "<button type='button' data-wh-remove title='Remove webhook' aria-label='Remove webhook' style='width:40px;height:40px;border:0;border-radius:20px;background:transparent;color:var(--onv);display:grid;place-items:center;cursor:pointer' style-hover='background:var(--ec);color:var(--oec)'><span class='material-symbols-rounded' style='font-size:20px'>delete</span></button>" : "")
                + "</div><div style='display:flex;flex-wrap:wrap;gap:6px'>" + chips + "</div></div>";
    }

    private static String webhookScript(boolean canWrite) {
        if (!canWrite) return "";
        String template = webhookRow("__IDX__", "", java.util.List.of(), true).replace("\\", "\\\\").replace("'", "\\'");
        return "<script>(function(){var list=document.getElementById('webhook-list'),idx=list?list.querySelectorAll('[data-wh-row]').length:0,tpl='" + template + "';"
                + "if(list)list.addEventListener('click',function(e){var b=e.target.closest('[data-wh-remove]');if(b)b.closest('[data-wh-row]').remove();});"
                + "var add=document.getElementById('add-webhook-btn');if(add)add.addEventListener('click',function(){var box=document.createElement('div');box.innerHTML=tpl.split('__IDX__').join(String(idx++));var row=box.firstElementChild;list.appendChild(row);var empty=document.getElementById('webhook-empty');if(empty)empty.remove();"
                + "if(!m3.reduced()&&row.animate)row.animate([{opacity:0,transform:'translateY(8px)'},{opacity:1,transform:'none'}],{duration:280,easing:m3.EXP});var u=row.querySelector('input[type=text]');if(u)u.focus();});"
                + "var form=document.getElementById('plugin-settings-form');if(form)form.addEventListener('submit',function(){var rows=document.querySelectorAll('[data-wh-row]'),h=document.getElementById('wh-hidden-fields');[].forEach.call(rows,function(r,k){[].forEach.call(r.querySelectorAll('input[name^=\"wh_\"]'),function(i){i.name=i.name.replace(/^wh_(url|evt)_[^_]+/,'wh_$1_'+k);});});"
                + "if(!h){h=document.createElement('div');h.id='wh-hidden-fields';form.appendChild(h);}h.innerHTML='<input type=\"hidden\" name=\"wh_count\" value=\"'+rows.length+'\">';});})();</script>";
    }

    private static String sslScript(boolean canWrite) {
        if (!canWrite) return "";
        return "<script>\n"
                + "(function(){\n"
                + "  var ssl=document.getElementById('ssl-enabled-toggle');\n"
                + "  var panelUrl=document.querySelector('input[name=\"panel_url\"]');\n"
                + "  if(!ssl||!panelUrl)return;\n"
                + "  function sync(){panelUrl.required=ssl.checked;}\n"
                + "  ssl.addEventListener('change',sync);\n"
                + "  sync();\n"
                + "})();\n"
                + "</script>\n";
    }

    private static String eventsJsonArray() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < DiscordWebhookManager.ALL_EVENTS.length; i++) {
            if (i > 0) sb.append(",");
            sb.append("'").append(DiscordWebhookManager.ALL_EVENTS[i]).append("'");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String eventLabelsJsonObj() {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < DiscordWebhookManager.ALL_EVENTS.length; i++) {
            if (i > 0) sb.append(",");
            sb.append("'").append(DiscordWebhookManager.ALL_EVENTS[i]).append("':'")
              .append(eventLabel(DiscordWebhookManager.ALL_EVENTS[i])).append("'");
        }
        sb.append("}");
        return sb.toString();
    }

    private static String eventLabel(String event) {
        return switch (event) {
            case DiscordWebhookManager.EVENT_AUDIT -> "Audit Logs";
            case DiscordWebhookManager.EVENT_CHAT -> "Player Chat";
            case DiscordWebhookManager.EVENT_SERVER_START_STOP -> "Server Start/Stop";
            case DiscordWebhookManager.EVENT_CONSOLE_WARNINGS -> "Console Warnings";
            case DiscordWebhookManager.EVENT_SMART_ALERTS -> "Smart Alerts";
            case DiscordWebhookManager.EVENT_SECURITY -> "Security";
            case DiscordWebhookManager.EVENT_FLEET_WARNING -> "Fleet warnings";
            default -> event;
        };
    }

    private static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static int readIntProperty(String key, int defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }
}
