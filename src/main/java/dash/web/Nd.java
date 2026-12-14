package dash.web;

/** Small NeoDash-specific building blocks on top of {@link M3} (form rows with hints, switch rows, notices). */
public final class Nd {

    private Nd() {
    }

    /** Outlined field with a hint line below. {@code control} is a raw input/select/textarea element. */
    public static String field(String label, String control, String hint) {
        return "<div style=\"min-width:0\">" + M3.field(label, control, null)
                + (hint == null || hint.isBlank() ? "" : "<div style=\"font-size:12px;line-height:16px;padding:4px 16px 0;color:var(--onv)\">" + hint + "</div>") + "</div>";
    }

    /** Field that spans the whole form grid. */
    public static String wide(String inner) {
        return "<div style=\"grid-column:1/-1;min-width:0\">" + inner + "</div>";
    }

    /** Read-only value shown like a field; the value is still submitted through a hidden input. */
    public static String locked(String label, String name, String value, String hint) {
        return field(label, "<input value=\"" + M3.esc(value) + "\" disabled>", hint)
                + (name == null ? "" : "<input type=\"hidden\" name=\"" + M3.esc(name) + "\" value=\"" + M3.esc(value) + "\">");
    }

    /** Switch row backed by a real checkbox, so plain form posts keep working. */
    public static String toggle(String title, String sub, String name, String id, boolean on, boolean enabled) {
        String boxId = id == null || id.isBlank() ? "nd-cb-" + Integer.toHexString((name + title).hashCode()) : id;
        return "<div style=\"display:flex;align-items:center;gap:12px;padding:12px 14px;border-radius:20px;background:var(--bg)\"><div style=\"flex:1;min-width:0\"><div style=\"font-weight:600\">"
                + M3.esc(title) + "</div>" + (sub == null || sub.isBlank() ? "" : "<div style=\"font-size:12px;line-height:16px;color:var(--onv)\">" + sub + "</div>")
                + "</div><input type=\"checkbox\" id=\"" + boxId + "\" name=\"" + M3.esc(name) + "\" value=\"1\" hidden" + (on ? " checked" : "") + (enabled ? "" : " disabled") + ">"
                + M3.switchButton(on, title, enabled ? "data-m3-checkbox=\"" + boxId + "\"" : "disabled", false) + "</div>";
    }

    /** Message banner for ?message= / ?error= query parameters. */
    public static String notice(String message, String error) {
        if (error != null && !error.isBlank()) {
            return M3.banner("error", M3.esc(error), "err");
        }
        if (message != null && !message.isBlank()) {
            String lower = message.toLowerCase(java.util.Locale.ROOT);
            boolean bad = lower.contains("fail") || lower.contains("error") || lower.contains("invalid") || lower.contains("denied") || lower.contains("not ");
            if (!bad && (lower.contains("disabled") || lower.contains("unavailable") || lower.contains("no access"))) {
                return M3.banner("info", M3.esc(message), "warn");
            }
            return M3.banner(bad ? "error" : "check_circle", M3.esc(message), bad ? "err" : "ok");
        }
        return "";
    }

    /** Two-column responsive form grid. */
    public static String grid(String inner) {
        return "<div style=\"display:grid;grid-template-columns:repeat(auto-fit,minmax(min(260px,100%),1fr));gap:20px 12px;padding-top:8px\">" + inner + "</div>";
    }

    /** Key/value line in a stacked list. */
    public static String kv(String label, String value, int index, int count) {
        return "<div style=\"display:flex;align-items:center;justify-content:space-between;gap:12px;padding:10px 14px;border-radius:" + M3.stackRadius(index, count)
                + ";background:var(--bg);font-size:14px\"><span style=\"color:var(--onv)\">" + label + "</span><span style=\"font-weight:600;text-align:right;overflow-wrap:anywhere\">" + value + "</span></div>";
    }

    /** Right-aligned action row. */
    public static String actions(String inner) {
        return "<div style=\"display:flex;justify-content:flex-end;gap:8px;flex-wrap:wrap;margin-top:4px\">" + inner + "</div>";
    }

    /**
     * Standalone error page in the M3 auth-card style for plain failures (missing parameter, forbidden path, ...).
     * {@code messageHtml} is inserted as-is, so callers escape dynamic parts themselves.
     */
    public static String errorPage(String messageHtml) {
        String content = AuthUi.cardStart("error", "Request failed", "Nothing was changed.")
                + "<div role=\"alert\" style=\"position:relative;display:flex;align-items:flex-start;gap:12px;padding:14px 16px;border-radius:20px;background:var(--ec);color:var(--oec);font-weight:500\">"
                + "<span class=\"material-symbols-rounded\">warning</span><span style=\"min-width:0;overflow-wrap:anywhere\">" + messageHtml + "</span></div>"
                + "<a href=\"javascript:history.length>1?history.back():location.assign('/')\" data-m3-full class=\"m3b\" style=\"position:relative;height:56px;border-radius:28px;background:var(--p);color:var(--op);font-size:16px;font-weight:600;display:flex;align-items:center;justify-content:center;text-decoration:none\">Back</a>"
                + AuthUi.cardEnd();
        return HtmlTemplate.authPage("Request failed", content);
    }

    /** Card body shown while NeoDash restarts itself. */
    public static String restartNotice() {
        return AuthUi.cardStart("restart_alt", "Restarting NeoDash", "Please reload this page in a few seconds.")
                + "<a href=\"/\" data-m3-full class=\"m3b\" style=\"position:relative;height:56px;border-radius:28px;background:var(--p);color:var(--op);font-size:16px;font-weight:600;display:flex;align-items:center;justify-content:center;text-decoration:none\">Reload</a>"
                + AuthUi.cardEnd();
    }
}
