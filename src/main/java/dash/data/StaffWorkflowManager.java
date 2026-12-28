package dash.data;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public class StaffWorkflowManager {

    private static final String DB_KEY = "maintenance_staff_workflow";
    private static final int MAX_NOTES = 240;
    private static final int MAX_TICKETS = 320;
    private static final int MAX_TASKS = 320;
    private static final int MAX_CHAT_MESSAGES = 240;
    private static final Set<String> NOTE_CATEGORIES = Set.of("note", "warning", "watchlist", "praise");
    private static final Set<String> TICKET_TYPES = Set.of("ticket", "player_report", "punishment_review", "ban_appeal");
    private static final Set<String> PRIORITIES = Set.of("normal", "high", "urgent", "low");
    private static final Set<String> TICKET_STATUSES = Set.of("open", "in_review", "resolved", "denied");
    private static final Set<String> TASK_STATUSES = Set.of("open", "doing", "done");
    private static final Gson GSON = new Gson();
    private static final Type STATE_TYPE = new TypeToken<WorkflowState>() {
    }.getType();

    private final DatabaseManager databaseManager;

    public StaffWorkflowManager(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public synchronized ServerWorkflow forServer(long serverId, int limit) {
        if (serverId <= 0) {
            return ServerWorkflow.empty();
        }
        WorkflowState state = readState();
        int safeLimit = Math.max(1, limit);
        List<StaffNote> notes = filterForServer(state.notes(), serverId, safeLimit);
        List<StaffTicket> tickets = filterForServer(state.tickets(), serverId, safeLimit);
        List<StaffTask> tasks = filterForServer(state.tasks(), serverId, safeLimit);
        List<StaffChatMessage> chat = filterForServer(state.chat(), serverId, safeLimit);
        return new ServerWorkflow(notes, tickets, tasks, chat, stats(serverId, state));
    }

    public synchronized StaffNote addNote(long serverId,
            String author,
            String targetPlayer,
            String category,
            String body) {
        WorkflowState state = readState();
        StaffNote note = new StaffNote(
                UUID.randomUUID().toString(),
                System.currentTimeMillis(),
                serverId,
                author,
                targetPlayer,
                normalizeAllowed(category, NOTE_CATEGORIES, "note"),
                body);
        List<StaffNote> notes = new ArrayList<>(state.notes());
        notes.add(0, note);
        WorkflowState next = state.withNotes(notes);
        trim(next);
        writeState(next);
        return note;
    }

    public synchronized StaffTicket createTicket(long serverId,
            String author,
            String type,
            String priority,
            String targetPlayer,
            String title,
            String body,
            String assignee) {
        WorkflowState state = readState();
        long now = System.currentTimeMillis();
        StaffTicket ticket = new StaffTicket(
                UUID.randomUUID().toString(),
                now,
                now,
                serverId,
                author,
                targetPlayer,
                normalizeAllowed(type, TICKET_TYPES, "ticket"),
                "open",
                normalizeAllowed(priority, PRIORITIES, "normal"),
                title,
                body,
                assignee);
        List<StaffTicket> tickets = new ArrayList<>(state.tickets());
        tickets.add(0, ticket);
        WorkflowState next = state.withTickets(tickets);
        trim(next);
        writeState(next);
        return ticket;
    }

    public synchronized boolean updateTicketStatus(long serverId, String ticketId, String status) {
        String targetId = trim(ticketId);
        String normalizedStatus = normalizeAllowed(status, TICKET_STATUSES, "");
        if (serverId <= 0 || targetId.isBlank()) {
            return false;
        }
        if (normalizedStatus.isBlank()) {
            return false;
        }
        WorkflowState state = readState();
        List<StaffTicket> tickets = new ArrayList<>();
        boolean changed = false;
        long now = System.currentTimeMillis();
        for (StaffTicket ticket : state.tickets()) {
            if (ticket.serverId() == serverId && ticket.id().equals(targetId)) {
                tickets.add(ticket.withStatus(normalizedStatus, now));
                changed = true;
            } else {
                tickets.add(ticket);
            }
        }
        if (!changed) {
            return false;
        }
        WorkflowState next = state.withTickets(tickets);
        trim(next);
        writeState(next);
        return true;
    }

    public synchronized StaffTask createTask(long serverId,
            String author,
            String assignee,
            String title,
            String body,
            String dueAt) {
        WorkflowState state = readState();
        long now = System.currentTimeMillis();
        StaffTask task = new StaffTask(
                UUID.randomUUID().toString(),
                now,
                now,
                serverId,
                author,
                assignee,
                "open",
                title,
                body,
                dueAt);
        List<StaffTask> tasks = new ArrayList<>(state.tasks());
        tasks.add(0, task);
        WorkflowState next = state.withTasks(tasks);
        trim(next);
        writeState(next);
        return task;
    }

    public synchronized boolean updateTaskStatus(long serverId, String taskId, String status) {
        String targetId = trim(taskId);
        String normalizedStatus = normalizeAllowed(status, TASK_STATUSES, "");
        if (serverId <= 0 || targetId.isBlank()) {
            return false;
        }
        if (normalizedStatus.isBlank()) {
            return false;
        }
        WorkflowState state = readState();
        List<StaffTask> tasks = new ArrayList<>();
        boolean changed = false;
        long now = System.currentTimeMillis();
        for (StaffTask task : state.tasks()) {
            if (task.serverId() == serverId && task.id().equals(targetId)) {
                tasks.add(task.withStatus(normalizedStatus, now));
                changed = true;
            } else {
                tasks.add(task);
            }
        }
        if (!changed) {
            return false;
        }
        WorkflowState next = state.withTasks(tasks);
        trim(next);
        writeState(next);
        return true;
    }

    public synchronized StaffChatMessage addChat(long serverId, String author, String message) {
        WorkflowState state = readState();
        StaffChatMessage chat = new StaffChatMessage(
                UUID.randomUUID().toString(),
                System.currentTimeMillis(),
                serverId,
                author,
                message);
        List<StaffChatMessage> messages = new ArrayList<>(state.chat());
        messages.add(0, chat);
        WorkflowState next = state.withChat(messages);
        trim(next);
        writeState(next);
        return chat;
    }

    private WorkflowState readState() {
        if (databaseManager == null) {
            return WorkflowState.empty();
        }
        String json = databaseManager.getGlobalSetting(DB_KEY, "{}");
        try {
            WorkflowState parsed = GSON.fromJson(json, STATE_TYPE);
            if (parsed == null) {
                return WorkflowState.empty();
            }
            WorkflowState safe = parsed.sanitized();
            trim(safe);
            return safe;
        } catch (Exception ignored) {
            return WorkflowState.empty();
        }
    }

    private void writeState(WorkflowState state) {
        if (databaseManager == null) {
            return;
        }
        WorkflowState safe = state == null ? WorkflowState.empty() : state.sanitized();
        trim(safe);
        databaseManager.setGlobalSetting(DB_KEY, GSON.toJson(safe));
    }

    private StaffStats stats(long serverId, WorkflowState state) {
        int openTickets = 0;
        int pendingAppeals = 0;
        int openTasks = 0;
        int notes = 0;
        Set<String> activeStaff = new HashSet<>();
        long since = System.currentTimeMillis() - (7L * 24L * 60L * 60L * 1000L);
        for (StaffTicket ticket : state.tickets()) {
            if (ticket.serverId() != serverId) {
                continue;
            }
            if (!isDone(ticket.status())) {
                openTickets++;
                if ("ban_appeal".equals(ticket.type())) {
                    pendingAppeals++;
                }
            }
            if (ticket.updatedAt() >= since) {
                activeStaff.add(normalizeAuthor(ticket.author()));
                activeStaff.add(normalizeAuthor(ticket.assignee()));
            }
        }
        for (StaffTask task : state.tasks()) {
            if (task.serverId() != serverId) {
                continue;
            }
            if (!isDone(task.status())) {
                openTasks++;
            }
            if (task.updatedAt() >= since) {
                activeStaff.add(normalizeAuthor(task.author()));
                activeStaff.add(normalizeAuthor(task.assignee()));
            }
        }
        for (StaffNote note : state.notes()) {
            if (note.serverId() != serverId) {
                continue;
            }
            notes++;
            if (note.timestamp() >= since) {
                activeStaff.add(normalizeAuthor(note.author()));
            }
        }
        for (StaffChatMessage message : state.chat()) {
            if (message.serverId() == serverId && message.timestamp() >= since) {
                activeStaff.add(normalizeAuthor(message.author()));
            }
        }
        activeStaff.remove("");
        return new StaffStats(openTickets, pendingAppeals, openTasks, notes, activeStaff.size());
    }

    private boolean isDone(String status) {
        String value = normalizeChoice(status, "");
        return "resolved".equals(value) || "denied".equals(value) || "done".equals(value) || "closed".equals(value);
    }

    private <T extends ServerScoped> List<T> filterForServer(List<T> source, long serverId, int limit) {
        List<T> filtered = new ArrayList<>();
        for (T item : source) {
            if (item != null && item.serverId() == serverId) {
                filtered.add(item);
            }
        }
        filtered.sort(Comparator.comparingLong(ServerScoped::sortTimestamp).reversed());
        return List.copyOf(filtered.subList(0, Math.min(limit, filtered.size())));
    }

    private void trim(WorkflowState state) {
        state.notes().sort(Comparator.comparingLong(StaffNote::timestamp).reversed());
        state.tickets().sort(Comparator.comparingLong(StaffTicket::updatedAt).reversed());
        state.tasks().sort(Comparator.comparingLong(StaffTask::updatedAt).reversed());
        state.chat().sort(Comparator.comparingLong(StaffChatMessage::timestamp).reversed());
        dedupeNotes(state.notes());
        dedupeTickets(state.tickets());
        dedupeTasks(state.tasks());
        dedupeChat(state.chat());
        trimTo(state.notes(), MAX_NOTES);
        trimTo(state.tickets(), MAX_TICKETS);
        trimTo(state.tasks(), MAX_TASKS);
        trimTo(state.chat(), MAX_CHAT_MESSAGES);
    }

    private void dedupeNotes(List<StaffNote> notes) {
        Set<String> seen = new HashSet<>();
        notes.removeIf(item -> item == null || !seen.add(item.id()));
    }

    private void dedupeTickets(List<StaffTicket> tickets) {
        Set<String> seen = new HashSet<>();
        tickets.removeIf(item -> item == null || !seen.add(item.id()));
    }

    private void dedupeTasks(List<StaffTask> tasks) {
        Set<String> seen = new HashSet<>();
        tasks.removeIf(item -> item == null || !seen.add(item.id()));
    }

    private void dedupeChat(List<StaffChatMessage> chat) {
        Set<String> seen = new HashSet<>();
        chat.removeIf(item -> item == null || !seen.add(item.id()));
    }

    private <T> void trimTo(List<T> items, int max) {
        while (items.size() > max) {
            items.remove(items.size() - 1);
        }
    }

    private static String normalizeChoice(String value, String fallback) {
        String normalized = trim(value).toLowerCase(Locale.ROOT)
                .replace('-', '_')
                .replace(' ', '_')
                .replaceAll("[^a-z0-9_]", "");
        return normalized.isBlank() ? fallback : normalized;
    }

    private static String normalizeAllowed(String value, Set<String> allowed, String fallback) {
        String normalized = normalizeChoice(value, "");
        return allowed != null && allowed.contains(normalized) ? normalized : fallback;
    }

    private static String normalizeAuthor(String value) {
        return trim(value).toLowerCase(Locale.ROOT);
    }

    private static String cleanText(String value, int maxLength) {
        String cleaned = trim(value).replaceAll("\\s+", " ");
        if (cleaned.length() <= maxLength) {
            return cleaned;
        }
        return cleaned.substring(0, Math.max(0, maxLength));
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private interface ServerScoped {
        long serverId();

        long sortTimestamp();
    }

    private record WorkflowState(
            List<StaffNote> notes,
            List<StaffTicket> tickets,
            List<StaffTask> tasks,
            List<StaffChatMessage> chat) {

        private static WorkflowState empty() {
            return new WorkflowState(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }

        private WorkflowState sanitized() {
            return new WorkflowState(
                    new ArrayList<>(notes == null ? List.of() : notes),
                    new ArrayList<>(tickets == null ? List.of() : tickets),
                    new ArrayList<>(tasks == null ? List.of() : tasks),
                    new ArrayList<>(chat == null ? List.of() : chat));
        }

        private WorkflowState withNotes(List<StaffNote> nextNotes) {
            return new WorkflowState(nextNotes, new ArrayList<>(tickets()), new ArrayList<>(tasks()), new ArrayList<>(chat()));
        }

        private WorkflowState withTickets(List<StaffTicket> nextTickets) {
            return new WorkflowState(new ArrayList<>(notes()), nextTickets, new ArrayList<>(tasks()), new ArrayList<>(chat()));
        }

        private WorkflowState withTasks(List<StaffTask> nextTasks) {
            return new WorkflowState(new ArrayList<>(notes()), new ArrayList<>(tickets()), nextTasks, new ArrayList<>(chat()));
        }

        private WorkflowState withChat(List<StaffChatMessage> nextChat) {
            return new WorkflowState(new ArrayList<>(notes()), new ArrayList<>(tickets()), new ArrayList<>(tasks()), nextChat);
        }
    }

    public record ServerWorkflow(
            List<StaffNote> notes,
            List<StaffTicket> tickets,
            List<StaffTask> tasks,
            List<StaffChatMessage> chat,
            StaffStats stats) {

        public ServerWorkflow {
            notes = notes == null ? List.of() : List.copyOf(notes);
            tickets = tickets == null ? List.of() : List.copyOf(tickets);
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            chat = chat == null ? List.of() : List.copyOf(chat);
            stats = stats == null ? StaffStats.empty() : stats;
        }

        public static ServerWorkflow empty() {
            return new ServerWorkflow(List.of(), List.of(), List.of(), List.of(), StaffStats.empty());
        }
    }

    public record StaffStats(
            int openTickets,
            int pendingAppeals,
            int openTasks,
            int notes,
            int activeStaff) {

        public static StaffStats empty() {
            return new StaffStats(0, 0, 0, 0, 0);
        }
    }

    public record StaffNote(
            String id,
            long timestamp,
            long serverId,
            String author,
            String targetPlayer,
            String category,
            String body) implements ServerScoped {

        public StaffNote {
            id = trim(id);
            author = cleanText(author, 48);
            targetPlayer = cleanText(targetPlayer, 48);
            category = normalizeAllowed(category, NOTE_CATEGORIES, "note");
            body = cleanText(body, 600);
        }

        @Override
        public long sortTimestamp() {
            return timestamp;
        }
    }

    public record StaffTicket(
            String id,
            long timestamp,
            long updatedAt,
            long serverId,
            String author,
            String targetPlayer,
            String type,
            String status,
            String priority,
            String title,
            String body,
            String assignee) implements ServerScoped {

        public StaffTicket {
            id = trim(id);
            author = cleanText(author, 48);
            targetPlayer = cleanText(targetPlayer, 48);
            type = normalizeAllowed(type, TICKET_TYPES, "ticket");
            status = normalizeAllowed(status, TICKET_STATUSES, "open");
            priority = normalizeAllowed(priority, PRIORITIES, "normal");
            title = cleanText(title, 120);
            body = cleanText(body, 800);
            assignee = cleanText(assignee, 48);
        }

        public StaffTicket withStatus(String nextStatus, long nextUpdatedAt) {
            return new StaffTicket(id, timestamp, nextUpdatedAt, serverId, author, targetPlayer,
                    type, nextStatus, priority, title, body, assignee);
        }

        @Override
        public long sortTimestamp() {
            return updatedAt;
        }
    }

    public record StaffTask(
            String id,
            long timestamp,
            long updatedAt,
            long serverId,
            String author,
            String assignee,
            String status,
            String title,
            String body,
            String dueAt) implements ServerScoped {

        public StaffTask {
            id = trim(id);
            author = cleanText(author, 48);
            assignee = cleanText(assignee, 48);
            status = normalizeAllowed(status, TASK_STATUSES, "open");
            title = cleanText(title, 120);
            body = cleanText(body, 800);
            dueAt = cleanText(dueAt, 40);
        }

        public StaffTask withStatus(String nextStatus, long nextUpdatedAt) {
            return new StaffTask(id, timestamp, nextUpdatedAt, serverId, author, assignee,
                    nextStatus, title, body, dueAt);
        }

        @Override
        public long sortTimestamp() {
            return updatedAt;
        }
    }

    public record StaffChatMessage(
            String id,
            long timestamp,
            long serverId,
            String author,
            String message) implements ServerScoped {

        public StaffChatMessage {
            id = trim(id);
            author = cleanText(author, 48);
            message = cleanText(message, 600);
        }

        @Override
        public long sortTimestamp() {
            return timestamp;
        }
    }
}
