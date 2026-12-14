package dash.web;

import dash.DiscordWebhookManager;
import dash.NeoDash;
import dash.data.DatabaseManager;
import java.net.URI;
import java.util.List;
import java.util.Map;

public final class NotificationSettingsPage {
    private NotificationSettingsPage() {}

    public static String render(DatabaseManager databaseManager, String message) {
        return render(databaseManager, message, "");
    }

    public static String render(DatabaseManager db, String message, String redirectUri) {
        DiscordWebhookManager manager = NeoDash.getDiscordWebhookManager();
        int targets = manager == null ? 0 : manager.getWebhooks().size();
        boolean driveConnected = bool(db, "cloud-backups.gdrive.connected", false);
        boolean hasSecret = !setting(db, "cloud-backups.gdrive.client_secret", "").isBlank();
        boolean anyReady = targets > 0 || driveConnected;

        String hero = "<section style='background:" + (anyReady ? "var(--pc)" : "var(--warnc)") + ";color:" + (anyReady ? "var(--opc)" : "var(--onwarnc)")
                + ";border-radius:48px 48px 48px 16px;padding:28px;display:flex;flex-wrap:wrap;align-items:center;gap:20px;position:relative;overflow:hidden'>"
                + M3.shapeSvg(1, 240, "currentColor", "position:absolute;right:-60px;bottom:-100px;opacity:.08;pointer-events:none;animation:m3spin 60s linear infinite")
                + "<span class='material-symbols-rounded' style='font-size:44px;position:relative'>" + (anyReady ? "notifications_active" : "notifications_off") + "</span>"
                + "<div style='flex:1 1 240px;position:relative'><div style='font-size:26px;line-height:32px;font-weight:700'>" + (anyReady ? "Delivery is ready" : "No external delivery yet") + "</div>"
                + "<div style='font-size:14px;opacity:.9'>Smart alerts always stay in NeoDash; Discord and Google Drive are optional extras.</div></div>"
                + "<div style='display:flex;gap:8px;position:relative;flex-wrap:wrap'>" + metric("Discord", String.valueOf(targets)) + metric("Google Drive", driveConnected ? "Ready" : "Off") + "</div></section>";

        String discord = M3.section("send", "Discord", targets > 0 ? M3.chip(targets + " connected", "ok") : M3.chip("Not set up", "warn"),
                "<div style='font-size:13px;color:var(--onv)'>Audit, lifecycle, console warning and smart-alert deliveries follow each webhook's event subscriptions.</div>"
                        + "<div style='display:flex;gap:8px;flex-wrap:wrap'>" + M3.linkButton("filled", "tune", "Configure webhooks", "/plugin-settings", null)
                        + (targets == 0 ? "" : "<form method='post' action='/notifications/save' style='margin:0'><input type='hidden' name='test_discord' value='1'>" + M3.button("tonal", "send", "Send test", null) + "</form>") + "</div>");

        String driveAction = driveConnected
                ? "<button type='submit' formaction='/cloud/gdrive/disconnect' formmethod='post' data-dash-full-submit style='height:44px;padding:0 18px;border-radius:22px;border:1px solid var(--ol);background:transparent;color:var(--e);font-weight:600;display:inline-flex;align-items:center;gap:6px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:18px'>link_off</span>Disconnect</button>"
                : "<button type='submit' name='connect_gdrive' value='1' data-dash-full-submit style='height:44px;padding:0 18px;border:0;border-radius:22px;background:var(--sc2);color:var(--osc2);font-weight:600;display:inline-flex;align-items:center;gap:6px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:18px'>cloud</span>Save and connect Google</button>";
        String drive = M3.section("cloud", "Google Drive backups", driveConnected ? M3.chip("Connected", "ok") : M3.chip("Not connected", "neutral"),
                "<div style='font-size:13px;color:var(--onv)'>" + (driveConnected ? "Verified backup archives are uploaded automatically." : "Local backups keep working without Drive.") + "</div>"
                        + "<form method='post' action='/notifications/save' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                        + Nd.grid(Nd.wide(Nd.field("OAuth client ID", "<input type='text' name='cloud-backups.gdrive.client_id' maxlength='800' value='" + escape(setting(db, "cloud-backups.gdrive.client_id", "")) + "' spellcheck='false'>", null))
                        + Nd.wide(Nd.field("OAuth client secret", "<input type='password' name='cloud-backups.gdrive.client_secret' maxlength='2048' autocomplete='new-password' placeholder='" + (hasSecret ? "Configured; leave blank to keep" : "Enter client secret") + "'>", null))
                        + Nd.field("Custom OAuth origin", "<input type='text' name='cloud-backups.gdrive.redirect_origin' maxlength='800' value='" + escape(setting(db, "cloud-backups.gdrive.redirect_origin", "")) + "' placeholder='https://panel.example.com' spellcheck='false'>", "HTTPS origin without a path.")
                        + Nd.field("Drive folder", "<input type='text' name='cloud-backups.path' maxlength='800' value='" + escape(setting(db, "cloud-backups.path", "neodash/{server}")) + "' spellcheck='false'>", "{server} becomes the server name.")
                        + (redirectUri == null || redirectUri.isBlank() ? "" : Nd.wide(Nd.field("Google callback URI", "<input type='text' readonly value='" + escape(redirectUri) + "'>", "Add this URI to the OAuth client."))))
                        + Nd.actions(driveAction + M3.button("filled", "save", "Save", null)) + "</form>");

        String health = M3.section("verified", "Delivery guarantees", null,
                M3.row("inbox", "Local notification center", "Smart alerts persist in NeoDash even when external delivery fails.", M3.linkButton("text", null, "Open", "/maintenance", null), M3.stackRadius(0, 3))
                        + M3.row("shield", "Discord", "Validated webhook hosts, strict timeouts, no redirects.", null, M3.stackRadius(1, 3))
                        + M3.row("lock", "Google Drive", "OAuth state validation; only verified local backup archives are uploaded.", null, M3.stackRadius(2, 3)));

        String content = "<div data-screen-label=\"Notifications\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + Nd.notice(message, null) + hero
                + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(440px,100%),1fr));gap:16px;align-items:start'>"
                + "<div style='display:flex;flex-direction:column;gap:16px;min-width:0'>" + discord + health + "</div>" + drive + "</div></div>";
        return HtmlTemplate.page("Notifications", "/notifications", content);
    }

    private static String metric(String label, String value) {
        return "<div style='min-width:110px;padding:12px 16px;border-radius:20px;background:color-mix(in srgb,currentColor 10%,transparent)'><div style='font-size:12px;opacity:.85'>" + label
                + "</div><div style='font-size:22px;font-weight:700'>" + escape(value) + "</div></div>";
    }

    public static String save(DatabaseManager db, Map<String, String> params) {
        if (db == null || params == null) return "Notification settings storage is unavailable.";
        String clientId = params.getOrDefault("cloud-backups.gdrive.client_id", "").trim();
        String origin = params.getOrDefault("cloud-backups.gdrive.redirect_origin", "").trim();
        String path = params.getOrDefault("cloud-backups.path", "neodash/{server}").trim();
        String secret = params.getOrDefault("cloud-backups.gdrive.client_secret", "").trim();
        if (clientId.length() > 512 || secret.length() > 2048) return "Google OAuth credentials exceed the supported length.";
        if (!origin.isBlank() && !validOauthOrigin(origin)) return "Custom OAuth origin must be an HTTPS origin or an HTTP localhost origin without a path.";
        if (!validDrivePath(path)) return "Drive folder path contains an invalid segment or is too long.";
        String previousClientId = db.getGlobalSetting("cloud-backups.gdrive.client_id", "");
        String previousSecret = db.getGlobalSetting("cloud-backups.gdrive.client_secret", "");
        db.setGlobalSetting("cloud-backups.provider", "gdrive");
        db.setGlobalSetting("cloud-backups.gdrive.client_id", clientId);
        db.setGlobalSetting("cloud-backups.gdrive.redirect_origin", origin);
        db.setGlobalSetting("cloud-backups.path", path);
        if (!secret.isBlank()) db.setGlobalSetting("cloud-backups.gdrive.client_secret", secret);
        if ((!previousClientId.isBlank() && !previousClientId.equals(clientId)) || (!secret.isBlank() && !previousSecret.isBlank() && !previousSecret.equals(secret))) {
            for (String key : List.of("cloud-backups.gdrive.connected", "cloud-backups.gdrive.access_token", "cloud-backups.gdrive.refresh_token", "cloud-backups.gdrive.expires_at")) db.setGlobalSetting(key, "");
        }
        return "";
    }

    private static boolean validOauthOrigin(String raw) {
        try {
            URI uri = URI.create(raw);
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null || (uri.getPath() != null && !uri.getPath().isBlank() && !"/".equals(uri.getPath()))) return false;
            if ("https".equalsIgnoreCase(uri.getScheme())) return true;
            String host = uri.getHost();
            return "http".equalsIgnoreCase(uri.getScheme()) && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host));
        } catch (IllegalArgumentException ex) { return false; }
    }

    private static boolean validDrivePath(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 800) return false;
        int count = 0;
        for (String value : raw.replace('\\', '/').split("/+")) {
            String segment = value.trim();
            if (segment.isBlank() || ".".equals(segment) || (!"..".equals(segment) && segment.length() <= 100 && ++count <= 12)) continue;
            return false;
        }
        return count > 0;
    }

    private static String setting(DatabaseManager db, String key, String fallback) { return db == null ? fallback : db.getGlobalSetting(key, fallback); }
    private static boolean bool(DatabaseManager db, String key, boolean fallback) { return Boolean.parseBoolean(setting(db, key, String.valueOf(fallback))); }
    private static String escape(String text) { return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;"); }
}
