package dash.web;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import dash.data.DatabaseManager;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ServerGroupsPage {

    private static final Gson GSON = new Gson();
    private static final Type GROUP_LIST_TYPE = new TypeToken<List<Group>>() { }.getType();
    private static final String KEY = "server_groups";

    private ServerGroupsPage() {
    }

    public static String render(DatabaseManager db, List<DatabaseManager.ServerRecord> servers, String message) {
        List<Group> groups = load(db);
        StringBuilder groupCards = new StringBuilder();
        int gi = 0;
        for (Group group : groups) {
            String[] tone = tone(group.color());
            groupCards.append("<article style='background:var(--scl);border-radius:32px;padding:20px;display:flex;flex-direction:column;gap:14px'>")
                    .append("<div style='display:flex;align-items:center;gap:14px'>").append(M3.shapeIcon(gi % 7, 52, tone[0], tone[1], "lan", 26, true))
                    .append("<div style='flex:1;min-width:0'><div style='font-size:18px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis'>").append(escape(group.name()))
                    .append("</div><div style='font-size:12px;color:var(--onv)'>").append(group.serverIds().size()).append(group.serverIds().size() == 1 ? " server" : " servers").append("</div></div>")
                    .append("<form method='post' action='/groups/delete' style='margin:0' ").append(M3.confirm("delete", "Delete group " + group.name() + "?", "Servers stay untouched; only the grouping is removed.", "Delete", true)).append("><input type='hidden' name='group_id' value='")
                    .append(escape(group.id())).append("'><button type='submit' title='Delete group' aria-label='Delete group' style='width:48px;height:48px;border:0;border-radius:24px;background:var(--ec);color:var(--oec);display:flex;align-items:center;justify-content:center;cursor:pointer'>")
                    .append("<span class='material-symbols-rounded' style='font-size:20px'>delete</span></button></form></div>")
                    .append("<div style='display:flex;flex-wrap:wrap;gap:6px'>");
            for (Long id : group.serverIds()) {
                String name = servers.stream().filter(s -> s.id() == id).map(DatabaseManager.ServerRecord::name).findFirst().orElse("Server " + id);
                groupCards.append("<a href='/server?id=").append(id).append("' style='text-decoration:none;height:32px;padding:0 14px;border-radius:16px;background:var(--bg);color:var(--on);display:inline-flex;align-items:center;gap:6px;font-size:13px;font-weight:600'>")
                        .append("<span class='material-symbols-rounded' style='font-size:16px;color:var(--p)'>dns</span>").append(escape(name)).append("</a>");
            }
            if (group.serverIds().isEmpty()) {
                groupCards.append("<span style='font-size:13px;color:var(--onv)'>No servers assigned yet.</span>");
            }
            groupCards.append("</div></article>");
            gi++;
        }
        if (groups.isEmpty()) {
            groupCards.append("<div style='grid-column:1/-1;background:var(--scl);border-radius:32px;padding:8px'>")
                    .append(M3.empty("lan", "No groups yet", "Create a group to bundle servers for filters and graph comparison.")).append("</div>");
        }
        String colorSelect = "<select name='color'><option value='cyan'>Cyan</option><option value='emerald'>Emerald</option><option value='amber'>Amber</option><option value='rose'>Rose</option></select>";
        String content = "<div data-screen-label=\"Groups\" style=\"display:flex;flex-direction:column;gap:16px\">"
                + Nd.notice(message, null)
                + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(340px,100%),1fr));gap:16px;align-items:start'>"
                + M3.section("add_circle", "Create group", null,
                "<form method='post' action='/groups/create' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                        + Nd.field("Name", "<input name='name' type='text' required maxlength='48' placeholder='Survival Network'>", null)
                        + Nd.field("Color", colorSelect, null)
                        + Nd.actions(M3.button("filled", "add", "Create", null)) + "</form>")
                + M3.section("link", "Assign server", null,
                groups.isEmpty() ? "<div style='font-size:13px;color:var(--onv)'>Create a group first.</div>"
                        : "<form method='post' action='/groups/assign' style='display:flex;flex-direction:column;gap:16px;margin:0'>"
                        + Nd.field("Group", groupSelect(groups), null)
                        + Nd.field("Server", serverSelect(servers), null)
                        + Nd.actions(M3.button("tonal", "link", "Assign", null)) + "</form>")
                + "</div>"
                + "<div style='display:grid;grid-template-columns:repeat(auto-fill,minmax(min(340px,100%),1fr));gap:16px'>" + groupCards + "</div>"
                + "</div>";
        return HtmlTemplate.page("Groups", "/groups", content);
    }

    private static String[] tone(String color) {
        return switch (color == null ? "" : color) {
            case "emerald" -> new String[]{"var(--okc)", "var(--onokc)"};
            case "amber" -> new String[]{"var(--warnc)", "var(--onwarnc)"};
            case "rose" -> new String[]{"var(--ec)", "var(--oec)"};
            default -> new String[]{"var(--pc)", "var(--opc)"};
        };
    }

    private static final java.util.Set<String> COLORS = java.util.Set.of("cyan", "emerald", "amber", "rose");

    // load-modify-save runs under one class-wide lock so two simultaneous actions cannot overwrite each other.
    public static synchronized String create(DatabaseManager db, String name, String color) {
        if (name == null || name.isBlank()) {
            return "Group name is required.";
        }
        String cleanName = name.trim();
        if (cleanName.length() > 48 || cleanName.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
            return "Group name must be 1-48 characters without control characters.";
        }
        String cleanColor = color == null ? "cyan" : color.trim().toLowerCase(java.util.Locale.ROOT);
        if (!COLORS.contains(cleanColor)) {
            cleanColor = "cyan";
        }
        List<Group> groups = load(db);
        if (groups.size() >= 100) {
            return "Too many groups (limit 100).";
        }
        groups.add(new Group(UUID.randomUUID().toString(), cleanName, cleanColor, new ArrayList<>()));
        save(db, groups);
        return "Group created.";
    }

    public static synchronized String assign(DatabaseManager db, String groupId, long serverId) {
        if (db == null || db.getServerById(serverId).isEmpty()) {
            return "Server not found.";
        }
        List<Group> groups = load(db);
        List<Group> next = new ArrayList<>();
        boolean changed = false;
        for (Group group : groups) {
            if (group.id().equals(groupId)) {
                LinkedHashSet<Long> ids = new LinkedHashSet<>(group.serverIds());
                ids.add(serverId);
                next.add(new Group(group.id(), group.name(), group.color(), new ArrayList<>(ids)));
                changed = true;
            } else {
                next.add(group);
            }
        }
        save(db, next);
        return changed ? "Server assigned." : "Group not found.";
    }

    public static synchronized String delete(DatabaseManager db, String groupId) {
        List<Group> groups = load(db);
        int before = groups.size();
        groups.removeIf(group -> group.id().equals(groupId));
        save(db, groups);
        return groups.size() < before ? "Group deleted." : "Group not found.";
    }

    public static List<Group> load(DatabaseManager db) {
        if (db == null) {
            return new ArrayList<>();
        }
        try {
            List<Group> groups = GSON.fromJson(db.getGlobalSetting(KEY, "[]"), GROUP_LIST_TYPE);
            return groups == null ? new ArrayList<>() : new ArrayList<>(groups);
        } catch (Exception ignored) {
            return new ArrayList<>();
        }
    }

    private static void save(DatabaseManager db, List<Group> groups) {
        if (db != null) {
            db.setGlobalSetting(KEY, GSON.toJson(groups == null ? List.of() : groups));
        }
    }

    private static String groupSelect(List<Group> groups) {
        StringBuilder out = new StringBuilder("<select name='group_id' required>");
        for (Group group : groups) {
            out.append("<option value='").append(escape(group.id())).append("'>").append(escape(group.name())).append("</option>");
        }
        return out.append("</select>").toString();
    }

    private static String serverSelect(List<DatabaseManager.ServerRecord> servers) {
        StringBuilder out = new StringBuilder("<select name='server_id' required>");
        for (DatabaseManager.ServerRecord server : servers) {
            out.append("<option value='").append(server.id()).append("'>").append(escape(server.name())).append("</option>");
        }
        return out.append("</select>").toString();
    }

    private static String escape(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    public record Group(String id, String name, String color, List<Long> serverIds) {
    }
}
