package dash.web;

/** First-time setup wizard (main admin, first server) in the M3 login-card style. */
public class SetupPage {

    public static String render(int step, String message, String setupTokenPath) {
        int currentStep = Math.max(1, Math.min(step, 2));
        String content = AuthUi.cardStart(currentStep == 1 ? "shield_person" : "dns", "NeoDash setup",
                currentStep == 1 ? "Create the main admin account." : "Add your first server, or finish and add it later.")
                .replace("max-width:440px", "max-width:560px")
                + progress(currentStep)
                + (message == null || message.isBlank() ? "" : AuthUi.notice("info", message, false))
                + (currentStep == 1 ? adminStep(setupTokenPath) : serverStep())
                + AuthUi.cardEnd();
        return HtmlTemplate.authPage("Setup Wizard", content);
    }

    private static String progress(int step) {
        String[] labels = {"Main admin", "First server"};
        StringBuilder out = new StringBuilder("<div style=\"position:relative;display:flex;gap:8px\">");
        for (int i = 0; i < labels.length; i++) {
            boolean active = i + 1 == step;
            boolean done = i + 1 < step;
            out.append("<div style=\"flex:1;display:flex;align-items:center;gap:8px;padding:8px 12px;border-radius:20px;background:")
                    .append(active ? "var(--pc)" : "var(--scl)").append(";color:").append(active ? "var(--opc)" : "var(--onv)").append("\">")
                    .append("<span style=\"width:24px;height:24px;border-radius:12px;display:grid;place-items:center;font-size:12px;font-weight:700;background:")
                    .append(done ? "var(--ok)" : active ? "var(--p)" : "var(--sch)").append(";color:").append(done || active ? "var(--op)" : "var(--onv)").append("\">")
                    .append(done ? "<span class=\"material-symbols-rounded\" style=\"font-size:16px\">check</span>" : String.valueOf(i + 1))
                    .append("</span><span style=\"font-size:13px;font-weight:600\">").append(labels[i]).append("</span></div>");
        }
        return out.append("</div>").toString();
    }

    private static String adminStep(String setupTokenPath) {
        return "<form method=\"post\" action=\"/setup\" data-m3-full style=\"position:relative;display:flex;flex-direction:column;gap:20px;margin:0\">"
                + "<input type=\"hidden\" name=\"step\" value=\"1\"><input type=\"hidden\" name=\"intent\" value=\"create_admin\">"
                + "<div style=\"font-size:13px;line-height:20px;color:var(--onv);padding:12px 16px;border-radius:16px;background:var(--scl)\">Read the one-time setup token from <code style=\"font-family:'JetBrains Mono',monospace;color:var(--p);overflow-wrap:anywhere\">"
                + M3.esc(setupTokenPath) + "</code>. It expires after 30 minutes and is deleted after use.</div>"
                + AuthUi.field("One-time setup token", "<input type=\"password\" name=\"setup_token\" autocomplete=\"off\">")
                + AuthUi.field("Main admin username", "<input type=\"text\" name=\"admin_username\" required minlength=\"3\" maxlength=\"32\" pattern=\"[A-Za-z0-9_.-]+\" title=\"3-32 letters, numbers, dots, underscores or hyphens\" autocomplete=\"username\" placeholder=\"owner\">")
                + AuthUi.field("Main admin password", "<input type=\"password\" name=\"admin_password\" required minlength=\"12\" maxlength=\"256\" autocomplete=\"new-password\" placeholder=\"At least 12 characters\">")
                + AuthUi.field("Confirm password", "<input type=\"password\" name=\"admin_password_confirm\" required minlength=\"12\" maxlength=\"256\" autocomplete=\"new-password\">")
                + "<div style=\"font-size:12px;color:var(--onv);margin-top:-8px\">12-256 characters. Invalid details never consume the setup token.</div>"
                + profileOptions("normal")
                + primary("Create admin and continue", "arrow_forward")
                + "</form>";
    }

    /** The three page selections; {@code current} is preselected (first setup and "Set up the pages again" in the settings). */
    static String profileOptions(String current) {
        return "<fieldset style=\"border:0;margin:0;padding:0;display:flex;flex-direction:column;gap:8px\"><legend style=\"font-size:12px;font-weight:600;color:var(--onv);margin-bottom:8px\">Feature profile</legend>"
                + profile("minimal", "Light", "Fleet overview, server control, console, files, updates and essential settings.", "minimal".equals(current))
                + profile("normal", "Normal", "Light pages plus tickets, notifications, graphs, groups, users and audit.", "normal".equals(current))
                + profile("full", "Full functionality", "Every advanced fleet and administration workspace.", "full".equals(current))
                + "</fieldset>";
    }

    private static String profile(String value, String title, String description, boolean selected) {
        return "<label style=\"display:flex;gap:12px;align-items:flex-start;padding:12px 16px;border-radius:20px;background:var(--scl);cursor:pointer\" style-hover=\"background:var(--scn)\">"
                + "<input type=\"radio\" name=\"setup_profile\" value=\"" + value + "\"" + (selected ? " checked" : "") + " style=\"width:20px;height:20px;margin-top:2px;accent-color:var(--p)\">"
                + "<span><b>" + title + "</b>" + ("normal".equals(value) ? " <span style=\"font-size:11px;font-weight:600;padding:2px 8px;border-radius:8px;background:var(--pc);color:var(--opc)\">Recommended</span>" : "")
                + "<span style=\"display:block;font-size:12px;color:var(--onv);margin-top:2px\">" + description + "</span></span></label>";
    }

    private static String serverStep() {
        return "<form method=\"post\" action=\"/setup\" data-m3-full style=\"position:relative;display:flex;flex-direction:column;gap:20px;margin:0\">"
                + "<input type=\"hidden\" name=\"step\" value=\"2\"><input type=\"hidden\" name=\"intent\" value=\"create_server\">"
                + AuthUi.field("Server name", "<input type=\"text\" name=\"name\" placeholder=\"My Survival\">")
                + AuthUi.field("Server directory", "<input type=\"text\" name=\"path_to_dir\" placeholder=\"/home/mc/servers/survival\" spellcheck=\"false\">")
                + AuthUi.field("Start command", "<input type=\"text\" name=\"start_command\" placeholder=\"./start.sh\" spellcheck=\"false\">")
                + "<div style=\"display:grid;grid-template-columns:1fr 1fr;gap:16px\">"
                + AuthUi.field("Game port", "<input type=\"text\" name=\"port\" placeholder=\"25565\">")
                + AuthUi.field("Bridge port", "<input type=\"number\" name=\"bridge_port\" placeholder=\"8081\">") + "</div>"
                + AuthUi.field("Server host / IP", "<input type=\"text\" name=\"bridge_host\" placeholder=\"127.0.0.1\">")
                + AuthUi.field("Bridge secret", "<input type=\"password\" name=\"bridge_secret\" autocomplete=\"off\">")
                + "<label style=\"display:flex;gap:12px;align-items:center;padding:12px 16px;border-radius:20px;background:var(--scl);cursor:pointer\"><input type=\"checkbox\" id=\"ssl_enabled_toggle\" name=\"ssl_enabled\" value=\"1\" style=\"width:20px;height:20px;accent-color:var(--p)\"><span><b>Use the public SSL URL</b><span style=\"display:block;font-size:12px;color:var(--onv)\">Needs the host / IP and a public HTTPS panel URL.</span></span></label>"
                + AuthUi.field("Public SSL panel URL", "<input type=\"text\" name=\"public_url\" placeholder=\"https://panel.example.com\">")
                + primary("Add server and finish", "check")
                + "</form>"
                + "<form method=\"post\" action=\"/setup\" style=\"position:relative;margin:0\"><input type=\"hidden\" name=\"step\" value=\"2\"><input type=\"hidden\" name=\"intent\" value=\"finish\">"
                + "<button type=\"submit\" style=\"width:100%;height:56px;border-radius:28px;border:1px solid var(--ol);background:transparent;color:var(--p);font-size:15px;font-weight:600;cursor:pointer\" style-active=\"border-radius:14px\">Finish without a server</button></form>"
                + "<script>(function(){var ssl=document.getElementById('ssl_enabled_toggle'),publicUrl=document.querySelector('input[name=\"public_url\"]'),ip=document.querySelector('input[name=\"bridge_host\"]');"
                + "if(!ssl||!publicUrl||!ip)return;function sync(){publicUrl.required=ssl.checked;ip.required=ssl.checked;}ssl.addEventListener('change',sync);sync();})();</script>";
    }

    private static String primary(String label, String icon) {
        return "<button type=\"submit\" style=\"height:64px;border-radius:32px;border:0;background:var(--p);color:var(--op);font-size:17px;font-weight:600;display:flex;align-items:center;justify-content:center;gap:10px;cursor:pointer\" style-active=\"border-radius:16px\"><span>"
                + M3.esc(label) + "</span><span class=\"material-symbols-rounded\">" + icon + "</span></button>";
    }
}
