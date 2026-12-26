package dash.web;

import dash.FeatureFlags;

public class SettingsPage {

    public static String render(String sessionUser, boolean isMainAdmin, String message, int updateIntervalMinutes) {
        return render(sessionUser, isMainAdmin, message, updateIntervalMinutes, true, "",
                8080, I18n.DEFAULT_LANGUAGE, false);
    }

    public static String render(String sessionUser, boolean isMainAdmin, String message, int updateIntervalMinutes,
            boolean ssoEnabled, String ssoSecret) {
        return render(sessionUser, isMainAdmin, message, updateIntervalMinutes, ssoEnabled, ssoSecret,
                8080, I18n.DEFAULT_LANGUAGE, false);
    }

    public static String render(String sessionUser, boolean isMainAdmin, String message, int updateIntervalMinutes,
            boolean ssoEnabled, String ssoSecret,
            int serverPort, String currentLanguage, boolean isMainAdminAccount) {
        String intervalValue = String.valueOf(Math.max(20, updateIntervalMinutes));
        int sanitizedPort = serverPort < 1 || serverPort > 65535 ? 8080 : serverPort;

        String general = "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(360px,100%),1fr));gap:16px;align-items:start'>"
                + M3.section("update", "Update checks", null,
                "<div style='font-size:13px;color:var(--onv)'>How often NeoDash checks GitHub for NeoDash, Dash, FabricDash and ForgeDash releases. Applies after a restart; <a href='/updates' style='color:var(--p);font-weight:600'>Updates</a> checks immediately.</div>"
                        + "<form method='post' action='/settings' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                        + Nd.field("Interval (minutes)", "<input type='number' name='update_interval_minutes' value='" + intervalValue + "' min='20' max='10080'>", "20 minutes to 7 days (10080).")
                        + Nd.actions(M3.button("tonal", "save", "Save interval", null)) + "</form>")
                + M3.section("lan", "Web port", null,
                "<div style='font-size:13px;color:var(--onv)'>TCP port the NeoDash panel listens on. Takes effect on the next restart.</div>"
                        + "<form method='post' action='/settings' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                        + Nd.field("Port", "<input type='number' name='server_port' value='" + sanitizedPort + "' min='1' max='65535'>", "1 to 65535. Default 8080.")
                        + Nd.actions(M3.button("tonal", "save", "Save port", null)) + "</form>")
                + "</div>";

        String sso = M3.section("key", "SSO & bridge sign-in", null,
                "<div style='font-size:13px;color:var(--onv)'>Users can sign in from Dash, FabricDash and ForgeDash bridge servers. Bridge users are created automatically and need approval. Each server's bridge secret signs the request; an optional global secret is accepted as well.</div>"
                        + "<form method='post' action='/settings' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                        + Nd.toggle("SSO enabled", "Accept signed sign-ins from bridge servers.", "sso_enabled", "nd-sso-enabled", ssoEnabled, true).replace("value=\"1\"", "value=\"true\"")
                        + Nd.field("Global SSO secret (optional)", "<input type='password' name='sso_secret' value='" + (HtmlTemplate.isMainAdmin() ? escapeHtml(ssoSecret == null ? "" : ssoSecret) : "") + "' placeholder='Leave blank to use per-server bridge secrets' autocomplete='new-password' spellcheck='false'" + (HtmlTemplate.isMainAdmin() ? "" : " disabled") + ">", "Checked in addition to each server's bridge secret.")
                        + Nd.actions(M3.button("filled", "save", "Save SSO", null)) + "</form>");

        String language = M3.section("translate", "Language", null,
                "<div style='font-size:13px;color:var(--onv)'>Display language of the panel. Saved to your account.</div>"
                        + Nd.field("Interface language", "<select id='nd-ui-language-select' data-i18n-skip>" + I18n.optionsHtml(currentLanguage) + "</select>", null));

        String[][] tabs = {{"general", "tune", "General"}, {"features", "toggle_on", "Features"}, {"sso", "key", "SSO"}, {"language", "translate", "Language"}};
        StringBuilder tabRow = new StringBuilder("<div class='m3-tabrow' role='tablist' style='display:flex;gap:4px;overflow-x:auto;scrollbar-width:none'>");
        int n = tabs.length + (isMainAdminAccount ? 1 : 0);
        for (int i = 0; i < tabs.length; i++) {
            tabRow.append(tab(tabs[i][0], tabs[i][1], tabs[i][2], i, n));
        }
        if (isMainAdminAccount) {
            tabRow.append(tab("danger", "warning", "Danger zone", tabs.length, n));
        }
        tabRow.append("</div>");

        String content = "<div data-screen-label=\"Settings\" style=\"display:flex;flex-direction:column;gap:16px;max-width:1100px\">"
                + Nd.notice(message, null)
                + tabRow
                + "<div data-st-panel='general' style='display:flex;flex-direction:column;gap:16px'>" + general + hostCheck() + "</div>"
                + "<div data-st-panel='features' hidden>" + featureSection() + "</div>"
                + "<div data-st-panel='sso' hidden>" + sso + "</div>"
                + "<div data-st-panel='language' hidden>" + language + "</div>"
                + (isMainAdminAccount ? "<div data-st-panel='danger' hidden>" + destructionSection(true) + "</div>" : "")
                + "</div>"
                + tabScript()
                + languageScript();
        return HtmlTemplate.page("Settings", "/settings", content);
    }

    private static String hostCheck() {
        java.util.List<dash.HostCheck.Row> rows = dash.HostCheck.run(dash.NeoDash.getServerRoot());
        StringBuilder out = new StringBuilder();
        int warnings = 0;
        for (int i = 0; i < rows.size(); i++) {
            dash.HostCheck.Row r = rows.get(i);
            if ("warn".equals(r.state())) warnings++;
            String color = "ok".equals(r.state()) ? "var(--ok)" : "warn".equals(r.state()) ? "var(--warn)" : "var(--onv)";
            String sub = escapeHtml(r.detail()) + (r.fix().isBlank() ? "" : "<br><span style='font-family:JetBrains Mono,monospace;color:var(--on)'>" + escapeHtml(r.fix()) + "</span>");
            out.append(M3.row(r.icon(), escapeHtml(r.title()), sub,
                    "<span class='material-symbols-rounded' style='color:" + color + "'>" + ("ok".equals(r.state()) ? "check_circle" : "warn".equals(r.state()) ? "warning" : "info") + "</span>",
                    M3.stackRadius(i, rows.size())));
        }
        return M3.section("computer", "This machine", warnings == 0 ? M3.chip("Ready", "ok") : M3.chip(warnings + (warnings == 1 ? " thing to fix" : " things to fix"), "warn"),
                "<div style='font-size:13px;color:var(--onv)'>What NeoDash needs to install and run Minecraft servers here.</div>"
                        + "<div style='display:flex;flex-direction:column;gap:2px'>" + out + "</div>");
    }

    private static String tab(String id, String icon, String label, int index, int count) {
        boolean on = index == 0;
        return "<button type='button' role='tab' data-st-tab='" + id + "' aria-selected='" + on + "' style='height:44px;padding:0 18px;border:0;flex:none;font-size:14px;font-weight:600;display:inline-flex;align-items:center;gap:8px;cursor:pointer;border-radius:"
                + M3.segRadius(index, count, on) + ";background:" + M3.segBg(on) + ";color:" + M3.segFg(on) + "'><span class='material-symbols-rounded' style='font-size:18px'>" + icon + "</span>" + label + "</button>";
    }

    private static String tabScript() {
        return "<script>(function(){var tabs=[].slice.call(document.querySelectorAll('[data-st-tab]'));if(!tabs.length)return;"
                + "function show(id,anim){var ok=tabs.some(function(t){return t.dataset.stTab===id;});if(!ok)id=tabs[0].dataset.stTab;var n=tabs.length;"
                + "tabs.forEach(function(t,i){var on=t.dataset.stTab===id;t.setAttribute('aria-selected',on);t.style.background=on?'var(--p)':'var(--sch)';t.style.color=on?'var(--op)':'var(--onv)';t.style.borderRadius=on||n===1?'20px':i===0?'20px 6px 6px 20px':i===n-1?'6px 20px 20px 6px':'6px';});"
                + "[].forEach.call(document.querySelectorAll('[data-st-panel]'),function(p){var on=p.dataset.stPanel===id;p.hidden=!on;if(on&&anim&&!m3.reduced()&&p.animate)p.animate([{opacity:0,transform:'translateY(8px)'},{opacity:1,transform:'none'}],{duration:280,easing:m3.EXP});});"
                + "try{history.replaceState(history.state,'',location.pathname+location.search+'#'+id);}catch(e){}}"
                + "tabs.forEach(function(t){t.addEventListener('click',function(){show(t.dataset.stTab,true);});});show((location.hash||'').slice(1),false);})();</script>";
    }

    private static String featureSection() {
        String[][] features = {
                {"tickets", "Tickets", "Player reports and staff workflows.", "confirmation_number", ""},
                {"notifications", "Notifications", "Destinations, events and delivery health.", "notifications", ""},
                {"graphs", "Graphs", "Fleet charts, ranges and exports.", "monitoring", ""},
                {"intelligence", "Intelligence", "Investigation, policy and reliability.", "neurology", ""},
                {"maintenance", "Maintenance", "Diagnostics, repair and update tooling.", "build", ""},
                {"guardian", "Guardian", "Protection, cases, recovery and retention.", "shield", ""}};
        StringBuilder rows = new StringBuilder();
        for (String[] f : features) {
            rows.append("<div style='background:var(--bg);border-radius:24px;padding:4px 4px 4px 16px;display:flex;align-items:center;gap:12px'>")
                    .append("<span class='material-symbols-rounded' style='color:var(--p)'>").append(f[3]).append("</span>")
                    .append("<div style='flex:1;min-width:0'>")
                    .append(Nd.toggle(f[1], f[2], "feature_" + f[0], "nd-feature-" + f[0], FeatureFlags.configured(f[0]), true).replace("value=\"1\"", "value=\"true\""))
                    .append("</div></div>");
        }
        return M3.section("toggle_on", "Feature availability", null,
                "<div style='font-size:13px;color:var(--onv)'>Disabled features disappear from the navigation and reject page, action and API access.</div>"
                        + "<form method='post' action='/settings' style='display:flex;flex-direction:column;gap:12px;margin:0'><input type='hidden' name='feature_settings' value='true'>"
                        + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(340px,100%),1fr));gap:8px'>" + rows + "</div>"
                        + Nd.actions(M3.button("filled", "save", "Save features", null)) + "</form>"
                        + "<form id=\"page-setup\" action=\"/settings\" method=\"post\" data-m3-full style=\"margin:20px 0 0;padding:16px;border-radius:24px;background:var(--bg);display:flex;flex-direction:column;gap:12px\" "
                + M3.confirm("restart_alt", "Set up the pages again?", "The menu and the feature switches are set to this selection. Your data and all other settings stay.", "Apply", false) + "><input type='hidden' name='page_setup' value='true'>"
                + "<div><b style=\"display:block;font-size:16px\">Set up the pages again</b><span style=\"display:block;margin-top:2px;font-size:13px;line-height:18px;color:var(--onv)\">Choose which pages the menu shows, like in the first setup. You can change this as often as you like.</span></div>"
                + SetupPage.profileOptions(FeatureFlags.setupProfile())
                + "<div>" + M3.button("filled", "restart_alt", "Apply selection", null) + "</div></form>");
    }

    /** @deprecated Use {@link #render(String, boolean, String, int)} */
    public static String render(String sessionUser, boolean isMainAdmin, String message) {
        return render(sessionUser, isMainAdmin, message, 120);
    }

    private static String languageScript() {
        return "<script>\n"
                + "(function(){\n"
                + "  var sel=document.getElementById('nd-ui-language-select');\n"
                + "  if(!sel)return;\n"
                + "  sel.addEventListener('change',function(){\n"
                + "    var body='language='+encodeURIComponent(sel.value);\n"
                + "    fetch('/api/ui-language',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},credentials:'same-origin',body:body})\n"
                + "      .then(function(r){return r.json().catch(function(){return{success:r.ok};});})\n"
                + "      .then(function(j){\n"
                + "        if(j&&j.success){\n"
                + "          if(window.m3)m3.toast('Language saved');\n"
                + "          setTimeout(function(){location.reload();},350);\n"
                + "        } else {\n"
                + "          if(window.m3)m3.toast('Could not save the language');\n"
                + "        }\n"
                + "      })\n"
                + "      .catch(function(){if(window.m3)m3.toast('Could not save the language');});\n"
                + "  });\n"
                + "})();\n"
                + "</script>\n";
    }

    private static String destructionSection(boolean isMainAdminAccount) {
        if (!isMainAdminAccount) return "";
        return "<section data-i18n-skip style='background:var(--ec);color:var(--oec);border-radius:32px;padding:24px;display:flex;flex-direction:column;gap:16px;max-width:720px'>"
                + "<div style='display:flex;align-items:center;gap:12px'><span class='material-symbols-rounded' style='font-size:28px'>warning</span><div style='font-size:20px;font-weight:700'>Destroy NeoDash</div></div>"
                + "<div style='font-size:14px;line-height:20px'>Wipes users, servers, permissions, audit logs, scheduled tasks and the setup marker. NeoDash exits and runs the setup wizard on the next start. This cannot be undone and is only available to the main admin.</div>"
                + "<form method='post' action='/settings/destruct' style='display:flex;flex-direction:column;gap:16px;margin:0' " + M3.confirm("warning", "Wipe all NeoDash data?", "Everything is deleted and the service restarts into the setup wizard.", "Destroy", true) + ">"
                + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(240px,100%),1fr));gap:16px'>"
                + "<label style='display:flex;flex-direction:column;gap:6px;font-size:12px;font-weight:600'>Main admin password<input type='password' name='password' required autocomplete='current-password' style='height:48px;border-radius:12px;border:1px solid currentColor;background:var(--bg);color:var(--on);padding:0 14px'></label>"
                + "<label style='display:flex;flex-direction:column;gap:6px;font-size:12px;font-weight:600'>Type DESTROY to confirm<input type='text' name='confirm' required pattern='DESTROY' autocomplete='off' style='height:48px;border-radius:12px;border:1px solid currentColor;background:var(--bg);color:var(--on);padding:0 14px'></label></div>"
                + "<div style='display:flex;justify-content:flex-end'><button type='submit' style='height:48px;padding:0 22px;border:0;border-radius:24px;background:var(--e);color:var(--oe);font-weight:700;display:inline-flex;align-items:center;gap:8px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:20px'>delete_forever</span>Destroy NeoDash</button></div>"
                + "</form></section>";
    }

    private static String escapeHtml(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
