package dash.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Role permission editor (NeoDash fleet rights) in the M3 design language; view/inspect/preview are one right. */
public class PermissionsPage {

    private static final List<String> KNOWN_PERMISSIONS = List.of(
            "*",
            "dash.web.stats.read",
            "dash.web.users.manage",
            "dash.web.permissions.manage",
            "dash.web.audit.read",
            "dash.web.updates.read",
            "dash.web.updates.write",
            "dash.web.settings.write",
            "dash.web.tasks.write",
            "dash.web.staff.read",
            "dash.web.staff.write",
            "dash.web.api.tokens.read",
            "dash.web.api.tokens.write",
            "dash.web.mcp.read",
            "dash.web.fleet.write",
            "dash.web.guardian.read",
            "dash.web.guardian.export",
            "dash.web.guardian.import",
            "dash.web.guardian.cases",
            "dash.web.guardian.notes",
            "dash.web.guardian.filters",
            "dash.web.guardian.rollback",
            "dash.web.guardian.restore",
            "dash.web.guardian.purge",
            "dash.web.guardian.manage");

    /** Rights that are always granted and revoked together with the key (the extra nodes mean the same thing). */
    private static final Map<String, List<String>> LINKED = Map.of(
            "dash.web.guardian.read", List.of("dash.web.guardian.inspect", "dash.web.guardian.preview"));

    private static final Map<String, String> GROUP_LABELS = Map.ofEntries(
            Map.entry("everything", "Everything"), Map.entry("stats", "Fleet dashboard"), Map.entry("users", "Users"),
            Map.entry("permissions", "Permissions"), Map.entry("audit", "Audit log"), Map.entry("updates", "Updates"),
            Map.entry("settings", "Settings"), Map.entry("staff", "Maintenance & tickets"), Map.entry("api", "API access"), Map.entry("mcp", "AI access"), Map.entry("fleet", "Fleet warnings"),
            Map.entry("guardian", "Guardian"), Map.entry("tasks", "Scheduled tasks"));

    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("*", "Full access to everything"),
            Map.entry("dash.web.stats.read", "View servers and live stats"),
            Map.entry("dash.web.users.manage", "Manage users, invites and server access"),
            Map.entry("dash.web.permissions.manage", "Manage ranks and permissions"),
            Map.entry("dash.web.audit.read", "View the audit log"),
            Map.entry("dash.web.updates.read", "View available updates"),
            Map.entry("dash.web.updates.write", "Install updates"),
            Map.entry("dash.web.settings.write", "Change NeoDash settings"),
            Map.entry("dash.web.tasks.write", "Manage scheduled tasks"),
            Map.entry("dash.web.staff.read", "View maintenance and tickets"),
            Map.entry("dash.web.staff.write", "Work on maintenance and tickets"),
            Map.entry("dash.web.api.tokens.read", "Create and manage own API tokens (read scopes)"),
            Map.entry("dash.web.api.tokens.write", "Create API tokens with write scopes"),
            Map.entry("dash.web.mcp.read", "Open AI access (MCP) and see its call log"),
            Map.entry("dash.web.fleet.write", "Snooze fleet warnings and run a fleet check"),
            Map.entry("dash.web.guardian.read", "View and inspect Guardian history"),
            Map.entry("dash.web.guardian.export", "Export Guardian logs as CSV"),
            Map.entry("dash.web.guardian.import", "Import history from CoreProtect"),
            Map.entry("dash.web.guardian.cases", "Create and manage cases"),
            Map.entry("dash.web.guardian.notes", "Keep the player watchlist"),
            Map.entry("dash.web.guardian.filters", "Save searches"),
            Map.entry("dash.web.guardian.rollback", "Roll back changes"),
            Map.entry("dash.web.guardian.restore", "Restore rolled-back changes"),
            Map.entry("dash.web.guardian.purge", "Delete Guardian history"),
            Map.entry("dash.web.guardian.manage", "Manage protected regions and alert rules"));

    public static String render(long currentUserId, Map<String, List<String>> rolePermissions, Map<String, Integer> roleValues,
            String selectedRole, String message, boolean isMainAdmin, int actorRoleValue) {
        rolePermissions = rolePermissions == null ? Map.of() : rolePermissions;
        roleValues = roleValues == null ? Map.of() : roleValues;
        List<String> roles = new ArrayList<>(rolePermissions.keySet());
        roles.sort(String::compareToIgnoreCase);
        if (selectedRole == null || selectedRole.isBlank() || !rolePermissions.containsKey(selectedRole)) {
            selectedRole = roles.isEmpty() ? "" : roles.get(0);
        }
        List<String> activePermissions = rolePermissions.getOrDefault(selectedRole, List.of());
        boolean editingAdminRole = "ADMIN".equalsIgnoreCase(selectedRole);
        int selectedRoleValue = roleValues.getOrDefault(selectedRole == null ? "" : selectedRole.toUpperCase(Locale.ROOT), 0);
        boolean hierarchyReadOnly = !isMainAdmin && selectedRoleValue >= actorRoleValue;
        boolean readOnlyRole = "MAIN_ADMIN".equalsIgnoreCase(selectedRole) || (editingAdminRole && !isMainAdmin) || hierarchyReadOnly;
        String readOnlyReason = "";
        if (editingAdminRole && !isMainAdmin) {
            readOnlyReason = "Only the MAIN_ADMIN account can modify ADMIN role permissions.";
        } else if (hierarchyReadOnly) {
            readOnlyReason = "You can only manage roles below your own level.";
        } else if ("MAIN_ADMIN".equalsIgnoreCase(selectedRole)) {
            readOnlyReason = "MAIN_ADMIN is a system role and is not editable.";
        }

        StringBuilder html = new StringBuilder(24_000);
        html.append("<div data-screen-label=\"Permissions\" style=\"display:grid;grid-template-columns:minmax(260px,320px) minmax(0,1fr);gap:16px;align-items:start\" class=\"perm-layout\">")
                .append("<style>@media(max-width:900px){.perm-layout{grid-template-columns:1fr!important}}.perm-row.is-pending{background:var(--tc)!important;color:var(--otc)}.perm-row.is-pending .perm-state{display:inline-flex!important}</style>");

        // Roles column
        StringBuilder roleList = new StringBuilder("<nav style=\"display:flex;flex-direction:column;gap:2px\">");
        for (String role : roles) {
            boolean active = role.equalsIgnoreCase(selectedRole);
            roleList.append("<a href=\"/permissions?role=").append(M3.esc(java.net.URLEncoder.encode(role, java.nio.charset.StandardCharsets.UTF_8))).append("\" data-m3-soft class=\"m3b\" style=\"min-height:56px;border-radius:28px;padding:8px 16px;display:flex;align-items:center;gap:12px;background:")
                    .append(active ? "var(--sc2)" : "transparent").append(";color:").append(active ? "var(--osc2)" : "var(--on)").append("\"").append(active ? "" : " style-hover=\"background:var(--sch)\"")
                    .append("><span class=\"material-symbols-rounded\" style=\"font-variation-settings:'FILL' ").append(active ? "1" : "0").append("\">badge</span><span style=\"flex:1;min-width:0\"><span style=\"display:block;font-weight:").append(active ? "700" : "600")
                    .append(";overflow-wrap:anywhere\">").append(M3.esc(role)).append("</span><span style=\"display:block;font-size:12px;opacity:.8\">").append(rolePermissions.getOrDefault(role, List.of()).size())
                    .append(" permissions · value ").append(roleValues.getOrDefault(role, 0)).append("</span></span></a>");
        }
        roleList.append("</nav>");
        String presetOptions = "<option value='MODERATOR'>MODERATOR</option>" + (isMainAdmin ? "<option value='ADMIN'>ADMIN</option>" : "");
        html.append("<div style=\"display:flex;flex-direction:column;gap:16px;min-width:0\">")
                .append(M3.section("groups", "Roles", M3.chip(String.valueOf(roles.size()), "neutral"), roleList.toString()))
                .append(M3.section("add_moderator", "Create custom rank", null,
                        "<form id=\"create-role-form\" action=\"/permissions/create\" method=\"post\" style=\"display:flex;flex-direction:column;gap:16px;margin:4px 0 0\">"
                                + M3.field("Rank name", "<input id=\"role-name-input\" name=\"role_name\" required maxlength=\"64\" autocomplete=\"off\" placeholder=\"e.g. BUILDER TEAM\">", null)
                                + "<div id=\"role-name-row\" hidden style=\"font-size:12px;color:var(--onv);margin-top:-8px;padding:0 4px\">Saved as <span id=\"role-name-preview\" style=\"font-family:'JetBrains Mono',monospace;color:var(--on)\">-</span> · <span id=\"role-name-hint\">Enter a rank name.</span></div>"
                                + M3.field("Preset", "<select name=\"preset\">" + presetOptions + "</select>", null)
                                + (isMainAdmin ? "" : "<div style=\"font-size:12px;color:var(--warn)\">Only the MAIN_ADMIN can use the ADMIN preset.</div>")
                                + "<div style=\"display:flex;justify-content:flex-end\">" + M3.button("filled", "add", "Create rank", "id=\"create-role-btn\"") + "</div></form>"))
                .append("</div>");

        // Permissions column
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (String permission : KNOWN_PERMISSIONS) {
            String key = permission.equals("*") ? "everything" : permission.substring("dash.web.".length()).split("\\.")[0];
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(permission);
        }
        StringBuilder shelf = new StringBuilder();
        for (Map.Entry<String, List<String>> group : groups.entrySet()) {
            shelf.append("<div data-perm-group style=\"display:flex;flex-direction:column;gap:2px\"><div style=\"padding:12px 12px 4px;font-size:12px;font-weight:600;letter-spacing:.6px;color:var(--onv);text-transform:uppercase\">")
                    .append(M3.esc(GROUP_LABELS.getOrDefault(group.getKey(), group.getKey()))).append("</div>");
            for (String permission : group.getValue()) {
                boolean on = activePermissions.contains(permission);
                List<String> also = LINKED.getOrDefault(permission, List.of());
                List<String> alsoOn = new ArrayList<>();
                for (String extra : also) if (activePermissions.contains(extra)) alsoOn.add(extra);
                String label = LABELS.getOrDefault(permission, permission);
                shelf.append("<div class=\"perm-row\" data-permission=\"").append(permission).append("\" data-active=\"").append(on)
                        .append("\" data-also=\"").append(String.join(",", also)).append("\" data-also-on=\"").append(String.join(",", alsoOn))
                        .append("\" data-search=\"").append(M3.esc((label + " " + permission + " " + String.join(" ", also)).toLowerCase(Locale.ROOT)))
                        .append("\" style=\"display:flex;align-items:center;gap:12px;padding:8px 12px;border-radius:20px;transition:background .2s\" style-hover=\"background:var(--sch)\">")
                        .append("<span style=\"flex:1;min-width:0\"><span style=\"display:block;font-size:14px;font-weight:600;line-height:20px\">").append(M3.esc(label))
                        .append("</span><span style=\"display:block;font:500 12px/16px 'JetBrains Mono',monospace;color:var(--onv);overflow-wrap:anywhere\">").append(permission)
                        .append(also.isEmpty() ? "" : " + " + also.size() + " linked").append("</span></span>")
                        .append("<span class=\"perm-state\" style=\"display:none;height:22px;padding:0 8px;border-radius:8px;background:var(--otc);color:var(--tc);font-size:12px;font-weight:700;align-items:center\">pending</span>")
                        .append(M3.switchButton(on, "Toggle " + label, readOnlyRole ? "disabled" : "data-m3-manual data-perm-switch", false)).append("</div>");
            }
            shelf.append("</div>");
        }
        String presets = "<div style=\"display:flex;gap:8px;flex-wrap:wrap\">"
                + M3.button("tonal", "visibility", "Guardian read", "type=\"button\" data-guardian-preset=\"read\"" + (readOnlyRole ? " disabled" : ""))
                + M3.button("tonal", "travel_explore", "Guardian investigator", "type=\"button\" data-guardian-preset=\"investigator\"" + (readOnlyRole ? " disabled" : ""))
                + M3.button("tonal", "shield", "Guardian admin", "type=\"button\" data-guardian-preset=\"admin\"" + (readOnlyRole ? " disabled" : ""))
                + "</div>";
        String save = "<form id=\"permissions-form\" action=\"/permissions/update\" method=\"post\" style=\"display:flex;align-items:center;gap:12px;flex-wrap:wrap;margin:0\">"
                + M3.hidden("role", selectedRole) + "<input type=\"hidden\" id=\"add-perms\" name=\"add_permissions\" value=\"\"><input type=\"hidden\" id=\"remove-perms\" name=\"remove_permissions\" value=\"\">"
                + "<span id=\"selection-info\" style=\"flex:1;font-size:13px;color:var(--onv)\">No pending changes</span>"
                + M3.button("text", "undo", "Reset", "type=\"button\" id=\"perm-reset\"" + (readOnlyRole ? " disabled" : ""))
                + M3.button("filled", "save", "Save changes", "id=\"perm-save\"" + (readOnlyRole ? " disabled" : "")) + "</form>";
        html.append("<div style=\"display:flex;flex-direction:column;gap:16px;min-width:0\">")
                .append(M3.section("menu_book", "Permissions · " + M3.esc(selectedRole), M3.chip(activePermissions.size() + " active", "ok") + M3.chip("value " + selectedRoleValue, "neutral"),
                        Nd.notice(message, null) + (readOnlyReason.isBlank() ? "" : M3.banner("lock", M3.esc(readOnlyReason), "warn"))
                                + "<label style=\"display:flex;align-items:center;gap:8px;height:48px;padding:0 16px;border-radius:24px;border:1px solid var(--ol);color:var(--onv);box-sizing:border-box\"><span class=\"material-symbols-rounded\" style=\"font-size:20px\">search</span><input id=\"perm-filter\" type=\"search\" aria-label=\"Filter rights\" placeholder=\"Filter rights…\" autocomplete=\"off\" style=\"border:0;background:none;outline:none;color:var(--on);font-size:15px;flex:1;min-width:0;padding:0;box-shadow:none\"></label>"
                                + presets
                                + "<div id=\"permission-shelf\" style=\"display:grid;grid-template-columns:repeat(auto-fill,minmax(min(340px,100%),1fr));gap:4px 16px;max-height:560px;overflow-y:auto\">" + shelf + "</div>"
                                + "<div id=\"perm-empty\" hidden role=\"status\" style=\"padding:32px;text-align:center;color:var(--onv)\">No rights match this filter.</div>"
                                + save));
        if (selectedRole != null && !selectedRole.isBlank()) {
            boolean systemRole = "ADMIN".equalsIgnoreCase(selectedRole) || "MODERATOR".equalsIgnoreCase(selectedRole);
            boolean canDelete = !readOnlyRole && !systemRole;
            html.append(M3.section("military_tech", "Rank value", null,
                    "<div style=\"font-size:13px;color:var(--onv)\">Higher values outrank lower ones. Operators can only manage ranks below their own value.</div>"
                            + "<form action=\"/permissions/update\" method=\"post\" style=\"display:flex;gap:8px;align-items:center;margin:0;flex-wrap:wrap\">" + M3.hidden("role", selectedRole)
                            + "<div style=\"flex:1;min-width:160px\">" + M3.field("Value", "<input type=\"number\" name=\"value\" min=\"0\" max=\"1000000\" value=\"" + selectedRoleValue + "\"" + (readOnlyRole ? " disabled" : "") + ">", null) + "</div>"
                            + M3.button("tonal", "save", "Update", readOnlyRole ? "disabled" : null) + "</form>"
                            + "<div style=\"display:flex;align-items:center;gap:12px;flex-wrap:wrap\"><span style=\"flex:1;font-size:12px;color:var(--onv)\">" + (systemRole ? "System ranks cannot be deleted." : "") + "</span>"
                            + "<form action=\"/permissions/delete\" method=\"post\" class=\"m3-inline\" " + M3.confirm("delete", "Delete the rank " + selectedRole + "?", "Users with this rank lose its permissions.", "Delete rank", true) + ">"
                            + M3.hidden("role", selectedRole) + M3.button("danger", "delete", "Delete rank", canDelete ? null : "disabled") + "</form>" + "</div>"));
        }
        html.append("</div></div>");
        html.append("<script>(function(){var ro=").append(readOnlyRole).append(",toAdd=new Set(),toRemove=new Set();\n")
                .append("var presets={read:['dash.web.guardian.read','dash.web.guardian.inspect','dash.web.guardian.preview'],investigator:['dash.web.guardian.read','dash.web.guardian.inspect','dash.web.guardian.preview','dash.web.guardian.export','dash.web.guardian.cases','dash.web.guardian.notes','dash.web.guardian.filters'],admin:['dash.web.guardian.read','dash.web.guardian.export','dash.web.guardian.import','dash.web.guardian.inspect','dash.web.guardian.preview','dash.web.guardian.cases','dash.web.guardian.notes','dash.web.guardian.filters','dash.web.guardian.rollback','dash.web.guardian.restore','dash.web.guardian.purge','dash.web.guardian.manage']};\n")
                .append("var rows=[].slice.call(document.querySelectorAll('.perm-row')),info=document.getElementById('selection-info');\n")
                .append("function sync(){rows.forEach(function(r){var p=r.dataset.permission,active=r.dataset.active==='true',on=toAdd.has(p)?true:toRemove.has(p)?false:active,sw=r.querySelector('.m3-switch');sw.classList.toggle('is-on',on);sw.setAttribute('aria-checked',String(on));r.classList.toggle('is-pending',[p].concat((r.dataset.also||'').split(',').filter(Boolean)).some(function(x){return toAdd.has(x)||toRemove.has(x);}));});\n")
                .append(" var n=rows.filter(function(r){return r.classList.contains('is-pending');}).length;info.textContent=n?('Pending: '+n+(n===1?' change':' changes')+' · save to apply'):'No pending changes';info.style.color=n?'var(--t)':'var(--onv)';}\n")
                .append("function one(p,active,want){toAdd.delete(p);toRemove.delete(p);if(want&&!active)toAdd.add(p);if(!want&&active)toRemove.add(p);}\n")
                .append("function flip(p,want){var r=rows.find(function(x){return x.dataset.permission===p;});if(!r)return;one(p,r.dataset.active==='true',want);var on=(r.dataset.alsoOn||'').split(',');(r.dataset.also||'').split(',').filter(Boolean).forEach(function(q){one(q,on.indexOf(q)>=0,want);});}\n")
                .append("rows.forEach(function(r){var sw=r.querySelector('[data-perm-switch]');if(!sw)return;sw.addEventListener('click',function(){var p=r.dataset.permission,active=r.dataset.active==='true',cur=toAdd.has(p)?true:toRemove.has(p)?false:active;flip(p,!cur);sync();});});\n")
                .append("[].forEach.call(document.querySelectorAll('[data-guardian-preset]'),function(b){b.addEventListener('click',function(){if(ro)return;(presets[b.dataset.guardianPreset]||[]).forEach(function(p){flip(p,true);});sync();m3.toast('Preset staged — save to apply');});});\n")
                .append("var reset=document.getElementById('perm-reset');if(reset)reset.addEventListener('click',function(){toAdd.clear();toRemove.clear();sync();});\n")
                .append("var form=document.getElementById('permissions-form');if(form)form.addEventListener('submit',function(){document.getElementById('add-perms').value=Array.from(toAdd).join(',');document.getElementById('remove-perms').value=Array.from(toRemove).join(',');});\n")
                .append("var filter=document.getElementById('perm-filter');if(filter)filter.addEventListener('input',function(){var t=filter.value.trim().toLowerCase();rows.forEach(function(r){r.style.display=!t||(r.dataset.search||r.dataset.permission).indexOf(t)>=0?'':'none';});[].forEach.call(document.querySelectorAll('[data-perm-group]'),function(g){var any=[].some.call(g.querySelectorAll('.perm-row'),function(r){return r.style.display!=='none';});g.style.display=any?'':'none';});var pe=document.getElementById('perm-empty');if(pe)pe.hidden=rows.some(function(r){return r.style.display!=='none';});});\n")
                .append("var input=document.getElementById('role-name-input'),preview=document.getElementById('role-name-preview'),hint=document.getElementById('role-name-hint');\n")
                .append("function norm(v){return (v||'').trim().replace(/\\s+/g,'_').replace(/\\./g,'_').toUpperCase();}\n")
                .append("function prev(){if(!input)return;var n=norm(input.value),row=document.getElementById('role-name-row');if(row)row.hidden=!n;preview.textContent=n||'-';if(!n){hint.textContent='Enter a rank name.';hint.style.color='var(--onv)';}else if(n.length>64){hint.textContent='Too long ('+n.length+'/64).';hint.style.color='var(--e)';}else{hint.textContent='Valid name.';hint.style.color='var(--ok)';}}\n")
                .append("if(input){input.addEventListener('input',prev);prev();}\n")
                .append("sync();})();</script>");
        return HtmlTemplate.page("Permissions", "/permissions", html.toString());
    }
}
