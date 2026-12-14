package dash.web;

import dash.mcp.McpState;
import dash.mcp.McpTool;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** The page "AI access": MCP endpoint, client snippets, token presets, tool switches, call log and the kill switch. */
public final class AiAccessPage {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    private AiAccessPage() {
    }

    public static String render(McpState state, boolean mainAdmin, boolean mayOperator, String endpoint, List<McpTool> tools,
            String message, String error) {
        boolean on = state.enabled();
        String hero = "<section style=\"background:" + (on ? "var(--pc)" : "var(--sch)") + ";color:" + (on ? "var(--opc)" : "var(--on)")
                + ";border-radius:48px 48px 48px 16px;padding:28px;display:flex;flex-wrap:wrap;align-items:center;gap:20px\">"
                + "<span class=\"material-symbols-rounded\" style=\"font-size:44px\">" + (on ? "auto_awesome" : "power_settings_new") + "</span>"
                + "<div style=\"flex:1 1 260px\"><div style=\"font-size:26px;line-height:32px;font-weight:700\">AI access is " + (on ? "on" : "off") + "</div>"
                + "<div style=\"font-size:14px;opacity:.9\">NeoDash speaks the Model Context Protocol, so an AI assistant you choose can read your fleet and, with the right token, act on it. "
                + "Nothing is sent anywhere by NeoDash itself.</div></div>"
                + (mainAdmin
                        ? "<form method=\"post\" action=\"/ai-access/switch\" class=\"m3-inline\" "
                        + M3.confirm(on ? "power_settings_new" : "auto_awesome", on ? "Switch AI access off?" : "Switch AI access on?",
                                on ? "Every connected assistant loses access immediately." : "Assistants with a valid token can then use the tools below, within their scopes.", on ? "Switch off" : "Switch on", on)
                        + ">" + M3.hidden("enabled", on ? "0" : "1") + M3.button(on ? "danger" : "filled", "power_settings_new", on ? "Switch off" : "Switch on", null) + "</form>"
                        : "") + "</section>";

        String url = M3.esc(endpoint);
        String json = "{\"mcpServers\":{\"neodash\":{\"type\":\"http\",\"url\":\"" + endpoint + "\",\"headers\":{\"Authorization\":\"Bearer <YOUR_TOKEN>\"}}}}";
        String cli = "claude mcp add --transport http neodash " + endpoint + " --header \"Authorization: Bearer <YOUR_TOKEN>\"";
        String curl = "curl -s " + endpoint + " -H \"Authorization: Bearer <YOUR_TOKEN>\" -H \"Content-Type: application/json\" -H \"Accept: application/json, text/event-stream\" "
                + "-d '{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}'";
        String connect = M3.section("link", "Connect an assistant", on ? M3.chip("Endpoint live", "ok") : M3.chip("Switched off", "warn"),
                Nd.field("MCP endpoint", "<input type=\"text\" readonly value=\"" + url + "\" onclick=\"this.select()\">", "Streamable HTTP, JSON-RPC 2.0. Behind a proxy set the public panel URL in Settings so this address is right.")
                        + snippet("JSON clients", json) + snippet("Claude Code", cli) + snippet("curl", curl)
                        + "<div style=\"font-size:13px;color:var(--onv)\"><code>&lt;YOUR_TOKEN&gt;</code> is a placeholder: create a token below. Browser-based clients must have their origin listed further down; desktop and script clients need nothing.</div>");

        String presets = M3.section("key", "Create a token for an assistant", null,
                "<div style=\"font-size:13px;color:var(--onv)\">Start with <b>MCP read-only</b>. Both presets create an ordinary token (see API access), shown once, valid 90 days, and limited to the servers you may use yourself.</div>"
                        + presetForm("readonly", "MCP read-only", "visibility", "Read status, console, players and the diagnosis of your servers.", true)
                        + presetForm("operator", "MCP operator", "manage_accounts", "Also run console commands and start, stop and restart servers (guardrails and approvals still apply).", mayOperator));

        StringBuilder rows = new StringBuilder();
        int i = 0;
        for (McpTool tool : tools) {
            boolean enabled = state.toolEnabled(tool.name());
            String hints = M3.chip(tool.scope().id(), tool.scope().dangerous() ? "warn" : "info") + " "
                    + (tool.readOnly() ? M3.chip("read-only", "ok") : tool.destructive() ? M3.chip("destructive", "err") : M3.chip("changes state", "warn"));
            String sw = mainAdmin
                    ? "<form method=\"post\" action=\"/ai-access/tool\" class=\"m3-inline\">" + M3.hidden("tool", tool.name()) + M3.hidden("enabled", enabled ? "0" : "1")
                    + M3.switchButton(enabled, (enabled ? "Switch off " : "Switch on ") + tool.name(), null, true) + "</form>"
                    : M3.chip(enabled ? "on" : "off", enabled ? "ok" : "neutral");
            rows.append(M3.row(null, "<code>" + M3.esc(tool.name()) + "</code> " + hints, M3.esc(shorten(tool.description())), sw, M3.stackRadius(i++, tools.size())));
        }
        String toolCard = M3.section("construction", "Tools", M3.chip(tools.size() + " tools", "neutral"),
                "<div style=\"font-size:13px;color:var(--onv)\">Switch single tools off here; a switched-off tool disappears for every assistant. Only the main admin can change switches.</div>"
                        + "<div style=\"display:flex;flex-direction:column;gap:2px\">" + rows + "</div>");

        String origins = M3.section("public", "Allowed browser origins", null,
                "<form method=\"post\" action=\"/ai-access/origins\" style=\"display:flex;flex-direction:column;gap:12px;margin:0\">"
                        + Nd.field("Origins", "<textarea name=\"origins\" rows=\"3\" maxlength=\"2000\" spellcheck=\"false\"" + (mainAdmin ? "" : " disabled") + ">"
                                + M3.esc(String.join("\n", state.allowedOrigins())) + "</textarea>",
                                "One per line, for example https://assistant.example. Empty: only the panel's own address and local pages. Protects against pages that try to use your browser.")
                        + (mainAdmin ? Nd.actions(M3.button("tonal", "save", "Save origins", null)) : "") + "</form>");

        StringBuilder log = new StringBuilder();
        List<McpState.CallEntry> calls = state.calls();
        int n = 0;
        for (McpState.CallEntry call : calls) {
            String tone = "ok".equals(call.status()) ? "ok" : "denied".equals(call.status()) ? "warn" : "err";
            log.append(M3.row(null, "<code>" + M3.esc(call.tool()) + "</code> " + M3.chip(call.status(), tone),
                    STAMP.format(Instant.ofEpochMilli(call.time())) + " UTC &middot; " + M3.esc(call.token().isEmpty() ? "no token" : call.token()) + " (" + M3.esc(call.owner()) + ") &middot; "
                            + call.millis() + " ms" + (call.summary().isEmpty() ? "" : " &middot; " + M3.esc(call.summary())),
                    null, M3.stackRadius(n++, calls.size())));
        }
        String logCard = M3.section("history", "Call log", M3.chip("last " + McpState.LOG_SIZE, "neutral"),
                calls.isEmpty() ? M3.empty("history", "No calls yet", "The audit log keeps the full history.")
                        : "<div style=\"display:flex;flex-direction:column;gap:2px\">" + log + "</div>");

        String content = "<div data-screen-label=\"AI access\" style=\"display:flex;flex-direction:column;gap:16px\">" + Nd.notice(message, error) + hero
                + "<div style=\"display:grid;grid-template-columns:repeat(auto-fit,minmax(min(440px,100%),1fr));gap:16px;align-items:start\">"
                + "<div style=\"display:flex;flex-direction:column;gap:16px;min-width:0\">" + connect + presets + origins + "</div>"
                + "<div style=\"display:flex;flex-direction:column;gap:16px;min-width:0\">" + toolCard + "</div></div>" + logCard + "</div>";
        return HtmlTemplate.page("AI access", "/ai-access", content);
    }

    private static String snippet(String title, String code) {
        return "<div><div style=\"font-size:12px;font-weight:600;color:var(--onv);padding:0 4px 4px\">" + M3.esc(title)
                + "</div><pre style=\"margin:0;padding:12px 14px;border-radius:16px;background:var(--bg);font-size:12px;line-height:18px;white-space:pre-wrap;overflow-wrap:anywhere;user-select:all\">"
                + M3.esc(code) + "</pre></div>";
    }

    private static String presetForm(String preset, String title, String icon, String sub, boolean allowed) {
        return "<form method=\"post\" action=\"/api-access/create\" style=\"display:flex;align-items:center;gap:12px;flex-wrap:wrap;margin:0;padding:12px 14px;border-radius:20px;background:var(--bg)\">"
                + M3.hidden("preset", preset)
                + "<span class=\"material-symbols-rounded\" style=\"color:var(--p)\">" + icon + "</span>"
                + "<div style=\"flex:1 1 200px;min-width:0\"><div style=\"font-weight:600\">" + M3.esc(title) + "</div><div style=\"font-size:12px;line-height:16px;color:var(--onv)\">" + M3.esc(sub)
                + (allowed ? "" : " Needs the right dash.web.api.tokens.write or the main admin.") + "</div></div>"
                + "<div style=\"min-width:140px;flex:1 1 140px\">" + M3.field("Token name", "<input type=\"text\" name=\"name\" maxlength=\"64\" required value=\"" + M3.esc(title) + "\">", "var(--bg)") + "</div>"
                + M3.button("tonal", "add", "Create", allowed ? null : "disabled") + "</form>";
    }

    private static String shorten(String text) {
        String t = text == null ? "" : text;
        int dot = t.indexOf(". ");
        String first = dot > 20 ? t.substring(0, dot + 1) : t;
        return first.length() > 220 ? first.substring(0, 217) + "..." : first;
    }
}
