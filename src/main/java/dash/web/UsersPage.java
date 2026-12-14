package dash.web;

import dash.WebAuth;
import dash.data.DatabaseManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Users & roles (create, role changes, server assignment, SSO approvals) in the M3 design language. */
public class UsersPage {

    public static String render(long currentUserId, Map<String, WebAuth.UserInfo> users, Iterable<String> roles, Map<String, Integer> roleValues,
            String actorUsername, boolean actorIsMainAdmin, String generatedCode, String message,
            java.util.List<dash.RegistrationApprovalManager.PendingRegistration> pendingRegistrations,
            List<DatabaseManager.ServerRecord> availableServers,
            Map<String, List<DatabaseManager.UserServerAssignment>> assignmentsByUser) {
        return render(currentUserId, users, roles, roleValues, actorUsername, actorIsMainAdmin,
                generatedCode, message, pendingRegistrations, availableServers, assignmentsByUser,
                List.of());
    }

    public static String render(long currentUserId, Map<String, WebAuth.UserInfo> users, Iterable<String> roles, Map<String, Integer> roleValues,
            String actorUsername, boolean actorIsMainAdmin, String generatedCode, String message,
            java.util.List<dash.RegistrationApprovalManager.PendingRegistration> pendingRegistrations,
            List<DatabaseManager.ServerRecord> availableServers,
            Map<String, List<DatabaseManager.UserServerAssignment>> assignmentsByUser,
            List<WebAuth.UserInfo> pendingBridgeUsers) {
        List<String> roleList = new ArrayList<>();
        for (String role : roles) {
            roleList.add(role);
        }
        int highestRoleValue = 0;
        for (Integer value : roleValues.values()) {
            if (value != null) {
                highestRoleValue = Math.max(highestRoleValue, value);
            }
        }
        int actorRoleValue = 0;
        WebAuth.UserInfo actorInfo = users.get(actorUsername);
        if (actorIsMainAdmin) {
            actorRoleValue = highestRoleValue + 1;
        } else if (actorInfo != null) {
            actorRoleValue = roleValues.getOrDefault(actorInfo.role().toUpperCase(Locale.ROOT), 0);
        }
        // Only roles below the actor's own rank are offered (the server enforces the same rule); lowest rank first,
        // and the least privileged role is preselected so a careless submit never creates an administrator.
        List<String> assignableRoles = new ArrayList<>();
        for (String role : roleList) {
            if (actorIsMainAdmin || roleValues.getOrDefault(role.toUpperCase(Locale.ROOT), 0) < actorRoleValue) {
                assignableRoles.add(role);
            }
        }
        final Map<String, Integer> roleRanks = roleValues;
        assignableRoles.sort(java.util.Comparator.comparingInt((String r) -> roleRanks.getOrDefault(r.toUpperCase(Locale.ROOT), 0)));
        StringBuilder createRoleOptions = new StringBuilder();
        for (int i = 0; i < assignableRoles.size(); i++) {
            String role = assignableRoles.get(i);
            createRoleOptions.append("<option value='").append(esc(role)).append("'").append(i == 0 ? " selected" : "")
                    .append(">").append(esc(role)).append("</option>");
        }

        java.util.Set<String> systemControl = new java.util.HashSet<>();
        dash.data.DatabaseManager db = dash.NeoDash.getDatabaseManager();
        if (db != null) {
            for (String name : db.getGlobalSetting("system_control_users", "").split(",")) {
                if (!name.isBlank()) systemControl.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }
        boolean viewerIsMainAdmin = HtmlTemplate.isMainAdmin();
        StringBuilder usersGrid = new StringBuilder();
        int index = 0;
        for (WebAuth.UserInfo user : users.values()) {
            String selectedRole = "MAIN_ADMIN".equalsIgnoreCase(user.role()) ? "ADMIN" : user.role();
            int userRoleValue = user.mainAdmin() ? highestRoleValue + 1 : roleValues.getOrDefault(selectedRole.toUpperCase(Locale.ROOT), 0);
            boolean canManage = actorIsMainAdmin || (!user.mainAdmin() && userRoleValue < actorRoleValue);
            boolean canDelete = canManage && !user.mainAdmin() && !user.username().equals(actorUsername);
            String userName = esc(user.username());
            String dis = canManage ? "" : " disabled";
            String delDis = canDelete ? "" : " disabled";

            StringBuilder perUserRoleOptions = new StringBuilder();
            for (String role : roleList) {
                int candidateValue = roleValues.getOrDefault(role.toUpperCase(Locale.ROOT), 0);
                boolean assignable = actorIsMainAdmin || candidateValue < actorRoleValue;
                perUserRoleOptions.append("<option value='").append(esc(role)).append("'").append(assignable ? "" : " disabled")
                        .append(role.equalsIgnoreCase(selectedRole) ? " selected" : "").append(">").append(esc(role))
                        .append(" (rank ").append(candidateValue).append(")</option>");
            }

            String chips = (user.mainAdmin() ? M3.chip("Main admin", "warn") : M3.chip(user.role(), "neutral"))
                    + (user.bridgeUser() ? (user.bridgeApproved() ? M3.chip("SSO", "ok") : M3.chip("SSO pending", "warn")) : "")
                    + (user.username().equals(actorUsername) ? M3.chip("You", "neutral") : "")
                    + (!user.mainAdmin() && systemControl.contains(user.username().toLowerCase(Locale.ROOT)) ? M3.chip("System control", "primary") : "");

            usersGrid.append("<article style='background:var(--scl);border-radius:32px;padding:20px;display:flex;flex-direction:column;gap:16px;min-width:0'>")
                    .append("<div style='display:flex;align-items:center;gap:14px'>").append(M3.avatar(user.username(), index, 52, 22, 700, null))
                    .append("<div style='flex:1;min-width:0'><div style='font-size:18px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>").append(userName).append("</div>")
                    .append("<div style='display:flex;gap:6px;flex-wrap:wrap;margin-top:4px'>").append(chips).append("</div></div>")
                    .append("<form action='/users/delete' method='post' style='margin:0' ").append(M3.confirm("person_remove", "Delete " + user.username() + "?", "The account and its server assignments are removed.", "Delete", true)).append(">")
                    .append("<input type='hidden' name='username' value='").append(userName).append("'>")
                    .append("<button type='submit' title='Delete user' aria-label='Delete user'").append(delDis)
                    .append(" style='width:48px;height:48px;border:0;border-radius:24px;background:var(--ec);color:var(--oec);display:flex;align-items:center;justify-content:center;cursor:pointer").append(canDelete ? "" : ";opacity:.4;cursor:not-allowed")
                    .append("'><span class='material-symbols-rounded' style='font-size:20px'>delete</span></button></form></div>")
                    .append("<form action='/users/update-role' method='post' style='display:flex;gap:8px;align-items:flex-end;margin:0;flex-wrap:wrap'>")
                    .append("<input type='hidden' name='username' value='").append(userName).append("'>")
                    .append("<div style='flex:1;min-width:180px'>").append(Nd.field("Global role", "<select name='role'" + dis + ">" + perUserRoleOptions + "</select>", null)).append("</div>")
                    .append("<button type='submit'").append(dis).append(" style='height:48px;padding:0 18px;border:0;border-radius:16px;background:var(--sc2);color:var(--osc2);font-weight:600;cursor:pointer").append(canManage ? "" : ";opacity:.4;cursor:not-allowed").append("'>Update</button></form>")
                    .append(serverAssignments(user, canManage, availableServers, assignmentsByUser));
            if (viewerIsMainAdmin && !user.mainAdmin()) {
                boolean on = systemControl.contains(user.username().toLowerCase(Locale.ROOT));
                usersGrid.append("<div style='display:flex;align-items:center;gap:12px;padding:12px 14px;border-radius:20px;background:var(--bg)'>")
                        .append("<span class='material-symbols-rounded' style='color:var(--p)'>power_settings_new</span>")
                        .append("<div style='flex:1;min-width:0'><div style='font-weight:600'>NeoDash system control</div><div style='font-size:12px;color:var(--onv)'>May upload NeoDash updates, restart and stop NeoDash. Only you can change this.</div></div>")
                        .append(M3.switchButton(on, "NeoDash system control for " + user.username(), "data-m3-manual data-nd-sysctl='" + userName + "'", false)).append("</div>");
            }
            if (actorIsMainAdmin && !user.mainAdmin()) {
                usersGrid.append("<form action='/users/transfer-main-admin' method='post' style='margin:0' ")
                        .append(M3.confirm("workspace_premium", "Make " + user.username() + " main admin?", "You become a normal admin. Only one main admin can exist.", "Transfer", true)).append(">")
                        .append("<input type='hidden' name='username' value='").append(userName).append("'>")
                        .append("<button type='submit' style='height:40px;padding:0 16px;border-radius:20px;border:1px solid var(--ol);background:transparent;color:var(--warn);font-weight:600;display:inline-flex;align-items:center;gap:6px;cursor:pointer'><span class='material-symbols-rounded' style='font-size:18px'>workspace_premium</span>Make main admin</button></form>");
            }
            if (!canManage) {
                usersGrid.append("<div style='font-size:12px;color:var(--onv);display:flex;align-items:center;gap:6px'><span class='material-symbols-rounded' style='font-size:16px'>lock</span>You can only manage users below your role rank.</div>");
            }
            usersGrid.append("</article>");
            index++;
        }

        String codeBox = generatedCode == null || generatedCode.isBlank() ? ""
                : M3.banner("key", "Generated invite code: <b style='font-family:JetBrains Mono,monospace'>" + esc(generatedCode) + "</b>", "ok");
        String content = "<div data-screen-label=\"Users\" style=\"display:flex;flex-direction:column;gap:16px;padding-bottom:96px\">"
                + codeBox
                + Nd.notice(isError(message) ? null : message, isError(message) ? message : null)
                + M3.section("person_add", "Create user", null,
                "<form action='/users/create' method='post' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                        + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(220px,100%),1fr));gap:16px'>"
                        + Nd.field("Username", "<input id='create-username' name='username' required autocomplete='off' minlength='3' maxlength='32' pattern='[A-Za-z0-9_.\\-]{3,32}'>", "3-32 characters: letters, digits, . _ -")
                        + Nd.field("Password", "<input id='create-password' type='password' name='password' required autocomplete='new-password' minlength='12' maxlength='256'>", "At least 12 characters.")
                        + Nd.field("Role", "<select id='create-role' name='role'>" + createRoleOptions + "</select>", null)
                        + "</div>" + Nd.actions(M3.button("filled", "person_add", "Create user", null)) + "</form>")
                + pendingBridgeUsers(pendingBridgeUsers, actorIsMainAdmin, roleList)
                + "<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(380px,100%),1fr));gap:16px;align-items:start'>" + usersGrid + "</div>"
                + "</div>"
                + (viewerIsMainAdmin ? "<script>document.querySelectorAll('[data-nd-sysctl]').forEach(function(sw){sw.addEventListener('click',function(){var on=!sw.classList.contains('is-on'),name=sw.getAttribute('data-nd-sysctl');"
                + "var go=function(){var b=new URLSearchParams();b.set('username',name);b.set('enabled',on?'true':'false');fetch('/system/access',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:b.toString()}).then(function(r){return r.json();}).then(function(j){if(!j.success){m3.toast(j.error||'Not allowed');return;}sw.classList.toggle('is-on',on);sw.setAttribute('aria-checked',String(on));m3.toast(on?name+' may now update, restart and stop NeoDash':name+' no longer controls NeoDash');});};"
                + "if(on)m3.ask({icon:'power_settings_new',title:'Trust '+name+' with NeoDash?',body:name+' will be able to install NeoDash updates, restart and stop the whole panel. Other admins cannot grant or remove this.',cta:'Allow'}).then(function(ok){if(ok)go();});else go();});});</script>" : "");
        return HtmlTemplate.page("Users", "/users", content);
    }

    private static boolean isError(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("error") || lower.contains("failed") || lower.contains("cannot") || lower.contains("invalid");
    }

    private static String serverAssignments(WebAuth.UserInfo user, boolean canManage,
            List<DatabaseManager.ServerRecord> availableServers,
            Map<String, List<DatabaseManager.UserServerAssignment>> assignmentsByUser) {
        String dis = canManage ? "" : " disabled";
        StringBuilder options = new StringBuilder();
        for (DatabaseManager.ServerRecord server : availableServers == null ? List.<DatabaseManager.ServerRecord>of() : availableServers) {
            options.append("<option value='").append(server.id()).append("'>").append(esc(server.name())).append(" (#").append(server.id()).append(")</option>");
        }
        if (options.length() == 0) {
            options.append("<option value=''>No servers available</option>");
        }
        List<DatabaseManager.UserServerAssignment> assignments = assignmentsByUser == null ? List.of()
                : assignmentsByUser.getOrDefault(user.username(), List.of());
        StringBuilder assigned = new StringBuilder();
        for (DatabaseManager.UserServerAssignment assignment : assignments) {
            assigned.append("<form action='/users/revoke-server' method='post' style='margin:0;display:inline-flex'>")
                    .append("<input type='hidden' name='username' value='").append(esc(user.username())).append("'>")
                    .append("<input type='hidden' name='server_id' value='").append(assignment.serverId()).append("'>")
                    .append("<span style='min-height:48px;padding:0 0 0 14px;border-radius:24px;background:var(--bg);display:inline-flex;align-items:center;gap:6px;font-size:13px;font-weight:600'>")
                    .append("<span class='material-symbols-rounded' style='font-size:16px;color:var(--p)'>dns</span>").append(esc(assignment.serverName()))
                    .append("<button type='submit' title='Revoke' aria-label='Revoke ").append(esc(assignment.serverName())).append("'").append(dis)
                    .append(" style='width:48px;height:48px;border:0;border-radius:24px;background:transparent;color:var(--onv);display:grid;place-items:center;cursor:pointer'><span class='material-symbols-rounded' style='font-size:16px'>close</span></button></span></form>");
        }
        if (assignments.isEmpty()) {
            assigned.append("<span style='font-size:12px;color:var(--onv)'>No server assignments yet.</span>");
        }
        return "<div style='display:flex;flex-direction:column;gap:10px;padding-top:12px;border-top:1px solid var(--olv)'>"
                + "<div style='font-size:12px;font-weight:600;color:var(--onv)'>Server access</div>"
                + "<div style='display:flex;flex-wrap:wrap;gap:6px'>" + assigned + "</div>"
                + "<form action='/users/assign-server' method='post' style='display:flex;gap:8px;margin:0;flex-wrap:wrap'>"
                + "<input type='hidden' name='username' value='" + esc(user.username()) + "'>"
                + "<select name='server_id'" + dis + " style='flex:1 1 160px;min-width:0;height:48px'>" + options + "</select>"
                + "<button type='submit'" + dis + " style='height:48px;padding:0 16px;border:0;border-radius:24px;background:var(--sc2);color:var(--osc2);font-weight:600;display:inline-flex;align-items:center;gap:6px;cursor:pointer" + (canManage ? "" : ";opacity:.4") + "'><span class='material-symbols-rounded' style='font-size:18px'>add</span>Assign</button>"
                + "</form></div>";
    }

    private static String pendingBridgeUsers(List<WebAuth.UserInfo> pending, boolean actorIsMainAdmin, List<String> roles) {
        if (pending == null || pending.isEmpty() || !actorIsMainAdmin) {
            return "";
        }
        StringBuilder roleOpts = new StringBuilder();
        for (String role : roles) {
            // USER first/preselected is not guaranteed by list order, so mark it explicitly.
            roleOpts.append("<option value='").append(esc(role)).append("'").append("USER".equalsIgnoreCase(role) ? " selected" : "")
                    .append(">").append(esc(role)).append("</option>");
        }
        StringBuilder cards = new StringBuilder();
        int i = 0;
        for (WebAuth.UserInfo user : pending) {
            String name = esc(user.username());
            cards.append("<div style='background:var(--bg);border-radius:24px;padding:16px;display:flex;flex-direction:column;gap:12px'>")
                    .append("<div style='display:flex;align-items:center;gap:12px'>").append(M3.avatar(user.username(), i++, 40, 18, 700, null))
                    .append("<div style='flex:1;font-weight:700'>").append(name).append("</div>").append(M3.chip("SSO pending", "warn")).append("</div>")
                    .append("<div style='display:flex;gap:8px;flex-wrap:wrap;align-items:center'>")
                    .append("<form action='/bridge-users/approve' method='post' style='display:flex;gap:8px;margin:0;flex:1;min-width:220px'>")
                    .append("<input type='hidden' name='username' value='").append(name).append("'>")
                    .append("<select name='role' style='flex:1;min-width:0;height:48px'>").append(roleOpts).append("</select>")
                    .append("<button type='submit' style='height:48px;padding:0 16px;border:0;border-radius:24px;background:var(--p);color:var(--op);font-weight:600;cursor:pointer'>Approve</button></form>")
                    .append("<form action='/bridge-users/deny' method='post' style='margin:0' ").append(M3.confirm("block", "Deny " + user.username() + "?", "The bridge user is removed.", "Deny", true)).append(">")
                    .append("<input type='hidden' name='username' value='").append(name).append("'>")
                    .append("<button type='submit' style='height:48px;padding:0 16px;border-radius:24px;border:1px solid var(--ol);background:transparent;color:var(--e);font-weight:600;cursor:pointer'>Deny</button></form>")
                    .append("</div></div>");
        }
        return M3.section("how_to_reg", "Pending SSO users", M3.chip(String.valueOf(pending.size()), "warn"),
                "<div style='font-size:13px;color:var(--onv)'>These users signed in via SSO from a bridge server and wait for approval.</div>"
                        + "<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(320px,100%),1fr));gap:12px'>" + cards + "</div>");
    }

    private static String esc(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
