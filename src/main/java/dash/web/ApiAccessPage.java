package dash.web;

import dash.api.ApiKey;
import dash.api.ApiKeyStore;
import dash.api.ApiScope;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The page "API access": own API tokens (the main admin sees everyone's), creation, revoke and rotate. */
public final class ApiAccessPage {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);

    private ApiAccessPage() {
    }

    /** What the signed-in user may pick in the creation form. */
    public interface Picker {
        boolean mayPick(ApiScope scope);
    }

    public static String render(String user, boolean mainAdmin, boolean mayCreate, List<ApiKey> tokens, Picker picker,
            String message, String error) {
        long now = System.currentTimeMillis();
        StringBuilder list = new StringBuilder();
        int index = 0;
        for (ApiKey key : tokens) {
            list.append(tokenRow(key, now, mainAdmin, user, index++, tokens.size()));
        }
        String listBody = tokens.isEmpty()
                ? M3.empty("key", "No API tokens yet", "Create one below to let a tool or an AI assistant use NeoDash.")
                : "<div style=\"display:flex;flex-direction:column;gap:2px\">" + list + "</div>";
        String tokensCard = M3.section("key", mainAdmin ? "All API tokens" : "Your API tokens",
                M3.chip(tokens.size() + (tokens.size() == 1 ? " token" : " tokens"), "neutral"),
                "<div style=\"font-size:13px;color:var(--onv)\">A token acts as its owner and can never do more than the owner may do right now: the scopes are intersected with the owner's servers and rights. "
                        + "Only a hash is stored, so a lost token cannot be shown again: rotate it instead.</div>" + listBody);

        StringBuilder scopes = new StringBuilder();
        for (ApiScope scope : ApiScope.selectableTokenScopes()) {
            boolean allowed = picker.mayPick(scope);
            String id = "scope-" + scope.id().replace(':', '-');
            scopes.append("<div style=\"display:flex;align-items:center;gap:12px;padding:12px 14px;border-radius:20px;background:var(--bg)\"><div style=\"flex:1;min-width:0\"><div style=\"font-weight:600\">")
                    .append(M3.esc(scope.id())).append(scope.dangerous() ? " " + M3.chip("changes things", "warn") : "")
                    .append("</div><div style=\"font-size:12px;line-height:16px;color:var(--onv)\">").append(M3.esc(allowed ? scope.description()
                            : scope.description() + " (needs the right dash.web.api.tokens.write or the main admin)")).append("</div></div>")
                    .append("<input type=\"checkbox\" id=\"").append(id).append("\" name=\"scope\" value=\"").append(M3.esc(scope.id())).append("\" hidden")
                    .append(allowed ? "" : " disabled").append(">")
                    .append(M3.switchButton(false, scope.id(), allowed ? "data-m3-checkbox=\"" + id + "\"" : "disabled", false)).append("</div>");
        }
        String form = "<form method=\"post\" action=\"/api-access/create\" style=\"display:flex;flex-direction:column;gap:16px;margin:0\">"
                + Nd.grid(Nd.field("Token name", "<input type=\"text\" name=\"name\" maxlength=\"64\" required placeholder=\"CI dashboard\">", "Letters, digits, spaces and . _ - @ : + ( ).")
                + Nd.field("Expires after (days)", "<input type=\"text\" name=\"ttl\" maxlength=\"6\" placeholder=\"90\" inputmode=\"numeric\">",
                        mainAdmin ? "1 to 365; write never for no expiry." : "1 to 365, default 90.")
                + Nd.field("Allowed addresses", "<input type=\"text\" name=\"sources\" maxlength=\"400\" placeholder=\"any\" spellcheck=\"false\">", "Optional: IPs or CIDR blocks, comma separated.")
                + Nd.field("Rate limit per minute", "<input type=\"text\" name=\"rate\" maxlength=\"5\" placeholder=\"120\" inputmode=\"numeric\">", "Optional, 1 to 3000."))
                + "<div style=\"display:flex;flex-direction:column;gap:8px\">" + scopes + "</div>"
                + Nd.actions(M3.button("filled", "add", "Create token", null)) + "</form>";
        String createCard = mayCreate
                ? M3.section("add_circle", "Create a token", null, form)
                : M3.section("lock", "Create a token", null, M3.banner("info", "You may view tokens but not create them. Ask an administrator for the right dash.web.api.tokens.read.", "warn"));

        String content = "<div data-screen-label=\"API access\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + Nd.notice(message, error)
                + "<div style=\"display:grid;grid-template-columns:repeat(auto-fit,minmax(min(440px,100%),1fr));gap:16px;align-items:start\">"
                + tokensCard + createCard + "</div></div>";
        return HtmlTemplate.page("API access", "/api-access", content);
    }

    private static String tokenRow(ApiKey key, long now, boolean mainAdmin, String user, int index, int count) {
        boolean usable = key.isUsable(now);
        String state = key.revoked() ? M3.chip("Revoked", "err") : key.isExpired(now) ? M3.chip("Expired", "warn") : M3.chip("Active", "ok");
        List<String> scopeChips = new ArrayList<>();
        for (String id : ApiScope.join(key.scopes()).split(",")) {
            if (!id.isBlank()) {
                scopeChips.add(M3.chip(id, id.startsWith("write:") ? "warn" : "info"));
            }
        }
        String expires = key.expiresAtEpochMillis() == 0 ? "never" : STAMP.format(Instant.ofEpochMilli(key.expiresAtEpochMillis())) + " UTC";
        String used = key.lastUsedAtEpochMillis() == 0 ? "never used"
                : "used " + STAMP.format(Instant.ofEpochMilli(key.lastUsedAtEpochMillis())) + " UTC" + (key.lastUsedIp().isEmpty() ? "" : " from " + M3.esc(key.lastUsedIp()));
        String sub = "<code>" + M3.esc(key.displayPrefix()) + "...</code> &middot; "
                + (mainAdmin ? "owner " + M3.esc(key.owner()) + " &middot; " : "") + "expires " + expires + " &middot; " + used
                + (key.allowedSources().isEmpty() ? "" : " &middot; from " + M3.esc(String.join(", ", key.allowedSources())))
                + (key.rateLimitPerMinute() > 0 ? " &middot; " + key.rateLimitPerMinute() + "/min" : "")
                + "<div style=\"display:flex;gap:6px;flex-wrap:wrap;margin-top:6px\">" + String.join("", scopeChips) + "</div>";
        StringBuilder actions = new StringBuilder("<div style=\"display:flex;gap:6px;flex:none\">");
        if (usable && key.owner().equalsIgnoreCase(user)) {
            actions.append("<form method=\"post\" action=\"/api-access/rotate\" class=\"m3-inline\" ")
                    .append(M3.confirm("autorenew", "Rotate " + key.label() + "?", "A new secret is shown once. The old one stops working immediately.", "Rotate", false)).append(">")
                    .append(M3.hidden("id", key.id())).append(M3.button("tonal", "autorenew", "Rotate", null)).append("</form>");
        }
        if (usable) {
            actions.append("<form method=\"post\" action=\"/api-access/revoke\" class=\"m3-inline\" ")
                    .append(M3.confirm("block", "Revoke " + key.label() + "?", "Everything using this token loses access immediately.", "Revoke", true)).append(">")
                    .append(M3.hidden("id", key.id())).append(M3.button("danger", "block", "Revoke", null)).append("</form>");
        }
        actions.append("</div>");
        return M3.row("key", M3.esc(key.label()) + " " + state, sub, actions.toString(), M3.stackRadius(index, count));
    }

    /** The one-time display of a new or rotated token. */
    public static String secret(ApiKey key, String token, boolean rotated) {
        String body = M3.banner("warning", "Copy this token now. It is shown once and only its hash is stored.", "warn")
                + "<div style=\"padding:16px;border-radius:16px;background:var(--bg);font-family:ui-monospace,Consolas,monospace;font-size:14px;overflow-wrap:anywhere;user-select:all\" id=\"nd-token\">"
                + M3.esc(token) + "</div>"
                + Nd.actions(M3.button("tonal", "content_copy", "Copy", "type=\"button\" onclick=\"navigator.clipboard&&navigator.clipboard.writeText(document.getElementById('nd-token').textContent)\"")
                        + M3.linkButton("filled", "check", "Done", "/api-access", null))
                + "<div style=\"font-size:13px;color:var(--onv)\">Use it as <code>Authorization: Bearer ...</code>. Name: " + M3.esc(key.label())
                + " &middot; scopes: " + M3.esc(ApiScope.join(key.scopes())) + " &middot; expires: "
                + (key.expiresAtEpochMillis() == 0 ? "never" : STAMP.format(Instant.ofEpochMilli(key.expiresAtEpochMillis())) + " UTC") + "</div>";
        return HtmlTemplate.page(rotated ? "Token rotated" : "Token created", "/api-access",
                "<div style=\"display:flex;flex-direction:column;gap:16px\">" + M3.section("key", rotated ? "Token rotated" : "Token created", null, body) + "</div>");
    }

    /** Scopes of the two presets on the "AI access" page. */
    public static Set<String> presetScopes(String preset) {
        return "operator".equals(preset)
                ? Set.of("read:status", "read:console", "read:players", "read:intelligence", "write:console", "write:servers")
                : Set.of("read:status", "read:console", "read:players", "read:intelligence");
    }

    static String tokenCount(ApiKeyStore store, String owner) {
        return Integer.toString(store.activeCountFor(owner));
    }
}
