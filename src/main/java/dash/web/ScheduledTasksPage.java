package dash.web;

import dash.NeoDash;
import dash.data.ScheduledTaskManager;
import dash.data.ScheduledTaskManager.ScheduledTask;

import java.util.List;

/**
 * Renders the Scheduled Tasks management page — list existing tasks, toggle/delete, add new ones.
 */
public class ScheduledTasksPage {

    public static String render(String message) {
        boolean canWrite = HtmlTemplate.can("dash.web.tasks.write");
        ScheduledTaskManager mgr = NeoDash.getScheduledTaskManager();
        List<ScheduledTask> tasks = mgr != null ? mgr.getAllTasks() : List.of();

        StringBuilder cards = new StringBuilder();
        int index = 0;
        for (ScheduledTask task : tasks) {
            boolean running = mgr != null && mgr.isRunning(task.id());
            boolean command = "command".equals(task.taskType());
            cards.append("<article style='background:var(--scl);border-radius:28px;padding:16px 16px 16px 20px;display:flex;align-items:center;gap:14px;flex-wrap:wrap'>")
                    .append(M3.shapeIcon(index++ % 7, 48, task.enabled() ? (command ? "var(--warnc)" : "var(--sc2)") : "var(--schh)", task.enabled() ? (command ? "var(--onwarnc)" : "var(--osc2)") : "var(--onv)", command ? "terminal" : "campaign", 24, true))
                    .append("<div style='flex:1 1 220px;min-width:0'><div style='font:600 14px/20px \"JetBrains Mono\",monospace;overflow-wrap:anywhere'>").append(escapeHtml(truncate(task.payload(), 120))).append("</div>")
                    .append("<div style='display:flex;gap:6px;flex-wrap:wrap;margin-top:6px'>").append(M3.chip("#" + task.id(), "neutral")).append(M3.chip(task.getFormattedType(), command ? "warn" : "info"))
                    .append(M3.chip("every " + task.getFormattedInterval(), "neutral")).append(task.enabled() ? M3.chip("Active", "ok") : M3.chip("Paused", "neutral"))
                    .append(running ? M3.chip("Log only", "primary") : "").append("</div></div>");
            if (canWrite) {
                cards.append("<div style='display:flex;gap:8px;align-items:center'>")
                        .append("<form action='/action' method='post' style='margin:0'><input type='hidden' name='action' value='task_toggle'><input type='hidden' name='task_id' value='").append(task.id())
                        .append("'><input type='hidden' name='enabled' value='").append(!task.enabled()).append("'>")
                        .append(M3.switchButton(task.enabled(), task.enabled() ? "Pause task" : "Resume task", null, true)).append("</form>")
                        .append("<form action='/action' method='post' style='margin:0' ").append(M3.confirm("delete", "Delete task #" + task.id() + " (" + truncate(task.payload(), 48) + ")?", "The schedule stops immediately.", "Delete", true)).append(">")
                        .append("<input type='hidden' name='action' value='task_delete'><input type='hidden' name='task_id' value='").append(task.id()).append("'>")
                        .append("<button type='submit' title='Delete task' aria-label='Delete task' style='width:48px;height:48px;border:0;border-radius:24px;background:transparent;color:var(--onv);display:grid;place-items:center;cursor:pointer' style-hover='background:var(--ec);color:var(--oec)'><span class='material-symbols-rounded' aria-hidden='true' style='font-size:20px'>delete</span></button></form></div>");
            }
            cards.append("</article>");
        }
        if (tasks.isEmpty()) {
            cards.append("<div style='background:var(--scl);border-radius:32px;padding:8px'>").append(M3.empty("schedule", "No scheduled tasks", "Run console commands or broadcasts on a fixed interval.")).append("</div>");
        }
        String addForm = !canWrite ? "" : M3.section("add_circle", "New task", null,
                "<form action='/action' method='post' style='display:flex;flex-direction:column;gap:16px;margin:0'><input type='hidden' name='action' value='task_add'>"
                        + "<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:16px'>"
                        + Nd.field("Type", "<select name='task_type'><option value='command'>Console command</option><option value='broadcast'>Broadcast message</option></select>", null)
                        + Nd.field("Interval (minutes)", "<input type='number' name='interval' required min='1' max='10080' value='60'>", null)
                        + "</div>"
                        + Nd.field("Payload", "<input type='text' name='payload' required maxlength='500' placeholder='say Hello! or save-all' spellcheck='false'>", "Commands run without the leading slash.")
                        + Nd.actions(M3.button("filled", "add", "Create task", null)) + "</form>");
        String content = "<div data-screen-label=\"Scheduled tasks\" style=\"display:grid;grid-template-columns:repeat(auto-fit,minmax(min(420px,100%),1fr));gap:16px;align-items:start\">"
                + "<div style='display:flex;flex-direction:column;gap:12px;min-width:0'>" + Nd.notice(message, null)
                + M3.banner("info", "Scheduled tasks are recorded in the audit log on every interval but are not sent to your servers yet.", "warn")
                + "<div style='display:flex;align-items:center;gap:8px;padding:0 4px'><span style='font-size:16px;font-weight:700;flex:1'>Tasks</span>" + M3.chip(tasks.size() + (tasks.size() == 1 ? " task" : " tasks"), "neutral") + "</div>"
                + cards + "</div>"
                + addForm
                + "</div>";
        return HtmlTemplate.page("Scheduled Tasks", "/scheduled-tasks", content);
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) return "";
        return text.length() > maxLen ? text.substring(0, maxLen) + "…" : text;
    }

    private static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
