package dash.rotation;

import dash.api.ApiKey;
import dash.api.ApiKeyStore;
import dash.feature.FeatureHost;
import dash.feature.FeatureModule;
import dash.feature.FeatureRequest;
import dash.feature.FeatureResponse;
import dash.web.M3;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * "Secret rotation" for NeoDash (main admin only): a guided rotation of the bridge secret of each linked server
 * (generate, write on the server and in NeoDash, test, roll back when the test fails), re-entering Discord webhook URLs
 * with a test message before they are saved, and a reminder for API tokens older than {@value #TOKEN_AGE_DAYS} days.
 * Secrets are never shown; audit entries carry fingerprints and masked URLs only. The admin password is out of scope.
 * A Dash panel that starts its own rotation uses the peer endpoints of NeoDash (not part of this page).
 */
public final class FleetRotationModule implements FeatureModule {
    public static final String ID = "secret-rotation";
    public static final String PERMISSION = "dash.web.settings.write";
    public static final int TOKEN_AGE_DAYS = 90;
    static final String PAGE = "/secret-rotation";
    public static final String KEY_TEST_FAIL = "features.secret-rotation.test-fail-after-push";
    public static final String KEY_TEST_WEBHOOK_BASE = "features.secret-rotation.test-webhook-base";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final WebhookStore.Sender sender;
    private final LongSupplier clock;
    private final Limiter wizardLimiter;
    private final Limiter webhookLimiter;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile FeatureHost host;
    private volatile ApiKeyStore tokens;

    public FleetRotationModule() {
        this(new WebhookStore.HttpSender(), System::currentTimeMillis);
    }

    public FleetRotationModule(WebhookStore.Sender sender, LongSupplier clock) {
        this.sender = sender;
        this.clock = clock;
        this.wizardLimiter = new Limiter(10, 10 * 60_000L, clock);
        this.webhookLimiter = new Limiter(15, 10 * 60_000L, clock);
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Secret rotation";
    }

    @Override
    public void onEnable(FeatureHost host) {
        this.host = host;
        try {
            this.tokens = ApiKeyStore.forFile(host.dataDir().resolve("api-tokens.txt"));
        } catch (RuntimeException ex) {
            host.warn("Secret rotation: the API token list is not available", ex);
        }
    }

    @Override
    public List<Route> routes() {
        return List.of(
                Route.get(PAGE, PERMISSION, this::page).adminOnly(),
                Route.post(PAGE + "/bridge-check", PERMISSION, this::bridgeCheck).adminOnly(),
                Route.post(PAGE + "/bridge-rotate", PERMISSION, this::bridgeRotate).adminOnly(),
                Route.post(PAGE + "/webhook", PERMISSION, this::webhook).adminOnly());
    }

    @Override
    public List<NavItem> navItems() {
        return List.of(NavItem.of("Secret rotation", PAGE, "key", PERMISSION).inGroup("Admin"));
    }

    @Override
    public List<String> translations() {
        return TEXTS;
    }

    // ------------------------------------------------------------------ bridge secrets

    private static long serverId(FeatureRequest r) {
        try {
            return Long.parseLong(r.form("server_id") == null ? "" : r.form("server_id").trim());
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    private FeatureResponse bridgeCheck(FeatureRequest r) {
        FleetRotationBackend backend = FleetRotationBackend.Holder.current();
        long id = serverId(r);
        FleetRotationBackend.ServerRow row = backend == null ? null : backend.server(id);
        if (row == null) {
            return back("unknown", true);
        }
        if (!wizardLimiter.allow()) {
            return back("rate", true);
        }
        FleetRotationBackend.Probe probe = backend.probe(id);
        host.audit("BRIDGE_CONNECTION_CHECKED", "server=" + id + " result=" + probe + " fingerprint=" + row.fingerprint(),
                r.user(), r.clientIp());
        boolean good = probe == FleetRotationBackend.Probe.OK || probe == FleetRotationBackend.Probe.OFFLINE_AGREE;
        return back("check_" + probe.name().toLowerCase(java.util.Locale.ROOT), !good);
    }

    private FeatureResponse bridgeRotate(FeatureRequest r) {
        if (!"ROTATE".equals(r.form("confirm") == null ? "" : r.form("confirm").trim())) {
            return back("confirm", true);
        }
        FleetRotationBackend backend = FleetRotationBackend.Holder.current();
        long id = serverId(r);
        if (backend == null || backend.server(id) == null) {
            return back("unknown", true);
        }
        if (!wizardLimiter.allow()) {
            host.audit("BRIDGE_ROTATION_REFUSED", "server=" + id + " reason=rate_limit", r.user(), r.clientIp());
            return back("rate", true);
        }
        if (!running.compareAndSet(false, true)) {
            return back("busy", true);
        }
        try {
            host.audit("BRIDGE_ROTATION_STARTED", "server=" + id + " old_fingerprint=" + backend.server(id).fingerprint(),
                    r.user(), r.clientIp());
            FleetRotation.Outcome out = new FleetRotation(backend, SecretTools::newSecret,
                    () -> host.configBoolean(KEY_TEST_FAIL, false)).rotate(id);
            for (FleetRotation.Step step : out.steps()) {
                host.audit("BRIDGE_ROTATION_STEP", "server=" + id + " step=\"" + step.name() + "\" ok=" + step.ok(), r.user(), r.clientIp());
            }
            String result = out.success() ? "DONE" : out.rolledBack() ? "ROLLED_BACK" : out.changed() ? "INCOMPLETE" : "FAILED";
            host.audit("BRIDGE_ROTATION_" + result, "server=" + id + " old_fingerprint=" + out.oldFingerprint()
                    + " new_fingerprint=" + out.newFingerprint(), r.user(), r.clientIp());
            if (out.success()) {
                host.notifyStaff("Bridge secret rotated", "The bridge secret of server #" + id + " was rotated by " + r.user()
                        + " (new fingerprint " + out.newFingerprint() + ").", FeatureHost.Severity.INFO);
            } else if (out.changed() || out.rolledBack()) {
                host.notifyStaff("Bridge secret rotation did not finish", out.headline(), FeatureHost.Severity.WARNING);
            }
            return FeatureResponse.page("Bridge secret rotation", resultPage(out));
        } finally {
            running.set(false);
        }
    }

    private static String resultPage(FleetRotation.Outcome out) {
        StringBuilder b = new StringBuilder("<div style=\"display:flex;flex-direction:column;gap:16px;max-width:820px\">");
        b.append(out.success() ? M3.banner("check_circle", M3.esc(out.headline()), "ok")
                : out.rolledBack() ? M3.banner("undo", M3.esc(out.headline()), "warn")
                : M3.banner("error", M3.esc(out.headline()), "err"));
        StringBuilder rows = new StringBuilder();
        for (FleetRotation.Step s : out.steps()) {
            rows.append(M3.row(s.ok() ? "check_circle" : "cancel", M3.esc(s.name()), M3.esc(s.detail()),
                    M3.chip(s.ok() ? "OK" : "Failed", s.ok() ? "ok" : "err"), null));
        }
        b.append(M3.section("list_alt", "What happened", null, rows.toString()));
        b.append("<div>").append(M3.linkButton("filled", "arrow_back", "Back to secret rotation", PAGE, null)).append("</div></div>");
        return b.toString();
    }

    // ------------------------------------------------------------------ webhooks

    private FeatureResponse webhook(FeatureRequest r) {
        WebhookStore store = WebhookStore.Holder.current();
        if (store == null) {
            return back("whunavailable", true);
        }
        int index;
        try {
            index = Integer.parseInt(r.form("index") == null ? "" : r.form("index").trim());
        } catch (NumberFormatException ex) {
            return back("whunknown", true);
        }
        List<WebhookStore.Hook> hooks = store.list();
        if (index < 0 || index >= hooks.size()) {
            return back("whunknown", true);
        }
        String url = r.form("new_url") == null ? "" : r.form("new_url").trim();
        String masked = SecretTools.maskWebhook(hooks.get(index).url());
        String problem = SecretTools.webhookProblem(url);
        if (problem != null) {
            host.audit("WEBHOOK_ROTATION_REFUSED", "webhook=" + masked + " reason=invalid_url", r.user(), r.clientIp());
            return back("whinvalid", true);
        }
        if (!webhookLimiter.allow()) {
            return back("rate", true);
        }
        boolean saveMode = "save".equals(r.form("mode"));
        boolean override = "1".equals(r.form("override"));
        int status;
        boolean ok;
        try {
            status = sender.send(url, "{\"content\":\"NeoDash secret rotation: this is a test message. If you can read it, the new webhook works.\","
                    + "\"allowed_mentions\":{\"parse\":[]}}", host.configString(KEY_TEST_WEBHOOK_BASE, ""));
            ok = status >= 200 && status < 300;
        } catch (java.io.IOException | RuntimeException ex) {
            status = 0;
            ok = false;
        }
        host.audit("WEBHOOK_ROTATION_TEST", "webhook=" + SecretTools.maskWebhook(url) + " ok=" + ok + " status=" + status, r.user(), r.clientIp());
        if (!saveMode) {
            return back(ok ? "whtestok" : "whtestfail", !ok);
        }
        if (!ok && !override) {
            return back("whnotsaved", true);
        }
        if (!store.replaceUrl(index, url)) {
            return back("whsavefail", true);
        }
        host.audit("WEBHOOK_ROTATION_SAVED", "old=" + masked + " new=" + SecretTools.maskWebhook(url) + (ok ? "" : " override=true"), r.user(), r.clientIp());
        return back(ok ? "whsaved" : "whsavedoverride", !ok);
    }

    // ------------------------------------------------------------------ page

    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("confirm", "Type ROTATE exactly to confirm. Nothing was changed."),
            Map.entry("rate", "Too many attempts in a short time. Wait a few minutes and try again."),
            Map.entry("busy", "A rotation is already running."),
            Map.entry("unknown", "That server does not exist any more."),
            Map.entry("check_ok", "The bridge accepted the stored secret."),
            Map.entry("check_rejected", "The bridge answered but rejected the secret NeoDash stores."),
            Map.entry("check_unreachable", "The bridge did not answer."),
            Map.entry("check_offline_agree", "The server is stopped; its config and NeoDash hold the same secret."),
            Map.entry("check_offline_differ", "The server is stopped and its config holds a different secret than NeoDash."),
            Map.entry("whunavailable", "Webhooks are not available right now."),
            Map.entry("whunknown", "That webhook does not exist any more."),
            Map.entry("whinvalid", "Only Discord webhook URLs (https://discord.com/api/webhooks/<id>/<token>) are accepted. Nothing was changed."),
            Map.entry("whtestok", "The test message was delivered. The URL was not saved (test only)."),
            Map.entry("whtestfail", "The test message could not be delivered. The URL was not saved."),
            Map.entry("whnotsaved", "The test message could not be delivered, so the new URL was not saved. Tick the override box to save it anyway."),
            Map.entry("whsaved", "The test message was delivered and the new webhook URL is saved."),
            Map.entry("whsavedoverride", "The test message failed, but the new webhook URL was saved because you chose the override."),
            Map.entry("whsavefail", "The webhook URL could not be saved. See the server log."));

    private FeatureResponse page(FeatureRequest r) {
        FeatureHost h = host;
        if (h == null) {
            return FeatureResponse.page("Secret rotation", M3.banner("info", "This page is not available right now.", "info"));
        }
        StringBuilder html = new StringBuilder("<div style=\"display:flex;flex-direction:column;gap:16px\">");
        String code = r.query("m");
        if (code != null && MESSAGES.containsKey(code)) {
            boolean err = r.query("e") != null;
            html.append(M3.banner(err ? "error" : "check_circle", M3.esc(MESSAGES.get(code)), err ? "err" : "ok"));
        }
        html.append(bridgeSection());
        html.append(webhookSection());
        html.append(tokenSection());
        return FeatureResponse.page("Secret rotation", html.append("</div>").toString());
    }

    private String bridgeSection() {
        FleetRotationBackend backend = FleetRotationBackend.Holder.current();
        List<FleetRotationBackend.ServerRow> rows = backend == null ? List.of() : backend.servers();
        StringBuilder b = new StringBuilder();
        b.append("<div style=\"color:var(--onv);font-size:14px\">Every linked server shares a bridge secret with NeoDash. Rotating it writes a new secret on the server and in NeoDash, tests the link and puts the old secret back if the test fails. The new secret is never shown. A Dash panel can also start the rotation itself; both ways use the same endpoints.</div>");
        if (rows.isEmpty()) {
            b.append(M3.empty("dns", "No servers", "Add a server to NeoDash first."));
        }
        for (FleetRotationBackend.ServerRow row : rows) {
            String chip = !row.hasSecret() ? M3.chip("No secret", "warn") : row.rotatable() ? M3.chip("Secret set", "ok") : M3.chip("Not rotatable", "neutral");
            b.append(M3.row("dns", M3.esc(row.name()) + " &middot; #" + row.id(),
                    "Fingerprint " + M3.esc(row.fingerprint()) + (row.note().isEmpty() ? "" : " &middot; " + M3.esc(row.note())), chip, null));
            if (row.hasSecret()) {
                b.append("<div style=\"padding:0 14px 8px;display:flex;gap:8px;flex-wrap:wrap;align-items:end\">")
                        .append("<form action=\"" + PAGE + "/bridge-check\" method=\"post\" style=\"margin:0\">")
                        .append(M3.hidden("server_id", String.valueOf(row.id())))
                        .append(M3.button("outline", "network_check", "Check connection", null)).append("</form>");
                if (row.rotatable()) {
                    b.append("<form action=\"" + PAGE + "/bridge-rotate\" method=\"post\" style=\"display:flex;gap:8px;flex-wrap:wrap;align-items:end;margin:0\">")
                            .append(M3.hidden("server_id", String.valueOf(row.id())))
                            .append(M3.field("Type ROTATE to confirm", "<input name=\"confirm\" autocomplete=\"off\" spellcheck=\"false\" required>", "var(--scl)"))
                            .append(M3.button("filled", "autorenew", "Rotate", M3.confirm("autorenew", "Rotate the bridge secret of " + row.name() + "?",
                                    "The server and NeoDash are updated and the link is tested. If the test fails, both sides are rolled back.", "Rotate", true)))
                            .append("</form>");
                }
                b.append("</div>");
            }
        }
        b.append("<div style=\"font-size:13px;color:var(--onv)\">The admin password and the setup token are not part of this page.</div>");
        return M3.section("key", "Bridge secrets", M3.chip(rows.size() + (rows.size() == 1 ? " server" : " servers"), "neutral"), b.toString());
    }

    private String webhookSection() {
        WebhookStore store = WebhookStore.Holder.current();
        StringBuilder b = new StringBuilder();
        b.append("<div style=\"color:var(--onv);font-size:14px\">Create a new webhook in Discord, delete the old one there, and enter the new URL here. A test message is sent first; the URL is saved only if Discord accepts it.</div>");
        List<WebhookStore.Hook> hooks = store == null ? List.of() : store.list();
        if (hooks.isEmpty()) {
            b.append(M3.empty("webhook", "No webhooks configured", "Add a webhook in the bridge settings first."));
        }
        for (int i = 0; i < hooks.size(); i++) {
            WebhookStore.Hook hook = hooks.get(i);
            StringBuilder form = new StringBuilder("<form action=\"" + PAGE + "/webhook\" method=\"post\" style=\"display:flex;flex-direction:column;gap:10px;margin:0\">")
                    .append(M3.hidden("index", String.valueOf(i)))
                    .append(M3.field("New webhook URL", "<input name=\"new_url\" type=\"password\" autocomplete=\"off\" spellcheck=\"false\" placeholder=\"https://discord.com/api/webhooks/...\" required>", "var(--bg)"))
                    .append("<label style=\"display:flex;gap:8px;align-items:center;font-size:13px\"><input type=\"checkbox\" name=\"override\" value=\"1\"> Save even if the test message fails</label>")
                    .append("<div style=\"display:flex;gap:8px;flex-wrap:wrap\">")
                    .append(M3.button("outline", "send", "Send test only", "name=\"mode\" value=\"test\""))
                    .append(M3.button("filled", "save", "Test and save", "name=\"mode\" value=\"save\""))
                    .append("</div></form>");
            b.append(M3.row("webhook", "Webhook " + (i + 1), M3.esc(SecretTools.maskWebhook(hook.url()))
                    + (hook.events().isEmpty() ? "" : " &middot; " + M3.esc(String.join(", ", hook.events()))), null, null))
                    .append("<div style=\"padding:0 14px 8px\">").append(form).append("</div>");
        }
        return M3.section("webhook", "Discord webhooks", M3.chip(hooks.size() + (hooks.size() == 1 ? " webhook" : " webhooks"), "neutral"), b.toString());
    }

    private String tokenSection() {
        StringBuilder b = new StringBuilder();
        b.append("<div style=\"color:var(--onv);font-size:14px\">API tokens are rotated on the API access page: Rotate gives the same token a new secret and the old one stops working at once. Tokens older than ")
                .append(TOKEN_AGE_DAYS).append(" days are marked here.</div>");
        ApiKeyStore store = tokens;
        long now = clock.getAsLong();
        int old = 0;
        int total = 0;
        if (store != null) {
            for (ApiKey key : store.list()) {
                if (!key.isToken() || key.revoked()) {
                    continue;
                }
                total++;
                long days = Math.max(0, (now - key.createdAtEpochMillis()) / 86_400_000L);
                boolean stale = days >= TOKEN_AGE_DAYS;
                if (stale) {
                    old++;
                }
                b.append(M3.row("key", M3.esc(key.label()), "Owner " + M3.esc(key.owner()) + " &middot; " + days + (days == 1 ? " day" : " days") + " old &middot; created or rotated "
                        + M3.esc(STAMP.format(Instant.ofEpochMilli(key.createdAtEpochMillis()))),
                        stale ? M3.chip("Rotation recommended", "warn") : M3.chip("Recent", "ok"), null));
            }
        }
        if (total == 0) {
            b.append(M3.empty("key_off", "No active tokens", null));
        }
        b.append("<div>").append(M3.linkButton("tonal", "open_in_new", "Open API access", "/api-access", null)).append("</div>");
        return M3.section("vpn_key", "API tokens", old > 0 ? M3.chip(old + " to rotate", "warn") : null, b.toString());
    }

    private static FeatureResponse back(String code, boolean error) {
        return FeatureResponse.redirect(PAGE + "?m=" + code + (error ? "&e=1" : ""));
    }

    // ------------------------------------------------------------------ rate limit

    /** At most {@code max} calls per window; thread-safe. */
    static final class Limiter {
        private final int max;
        private final long windowMillis;
        private final LongSupplier clock;
        private final ArrayDeque<Long> hits = new ArrayDeque<>();

        Limiter(int max, long windowMillis, LongSupplier clock) {
            this.max = max;
            this.windowMillis = windowMillis;
            this.clock = clock;
        }

        synchronized boolean allow() {
            long now = clock.getAsLong();
            while (!hits.isEmpty() && now - hits.peekFirst() >= windowMillis) {
                hits.pollFirst();
            }
            if (hits.size() >= max) {
                return false;
            }
            hits.addLast(now);
            return true;
        }
    }

    // ------------------------------------------------------------------ texts for the translation run

    private static final List<String> TEXTS = new ArrayList<>(List.of(
            "Secret rotation", "Bridge secrets", "Discord webhooks", "API tokens", "No servers", "Add a server to NeoDash first.",
            "No secret", "Secret set", "Not rotatable", "Check connection", "Rotate", "Type ROTATE to confirm",
            "What happened", "OK", "Failed", "Back to secret rotation",
            "New webhook URL", "Save even if the test message fails", "Send test only", "Test and save", "No webhooks configured",
            "Add a webhook in the bridge settings first.", "Recent", "Rotation recommended", "Open API access", "No active tokens",
            "Every linked server shares a bridge secret with NeoDash. Rotating it writes a new secret on the server and in NeoDash, tests the link and puts the old secret back if the test fails. The new secret is never shown. A Dash panel can also start the rotation itself; both ways use the same endpoints.",
            "The admin password and the setup token are not part of this page.",
            "Create a new webhook in Discord, delete the old one there, and enter the new URL here. A test message is sent first; the URL is saved only if Discord accepts it.",
            "The server and NeoDash are updated and the link is tested. If the test fails, both sides are rolled back.",
            "This page is not available right now.", "N server(s)", "N webhook(s)", "N to rotate", "Webhook N", "N day(s) old"));

    static {
        TEXTS.addAll(MESSAGES.values());
    }
}
