package dash.mcp;

import dash.api.ApiScope;
import dash.api.FleetCommandDenyList;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dash.mcp.JsonSchema.integer;
import static dash.mcp.JsonSchema.object;
import static dash.mcp.JsonSchema.props;
import static dash.mcp.JsonSchema.string;

/**
 * The tool catalog of the NeoDash fleet MCP server (platform free). Every tool that names a server checks, through
 * {@link FleetBackend#access}, that the token's owner may do that on that server <em>now</em> (assignment, console or
 * start/stop capability) before anything is read or done; "no such server" and "not yours" answer identically, so
 * ids cannot be probed. The call pipeline ({@link McpService}) has already checked scope, expiry and owner.
 */
public final class FleetTools {

    static final String NO_SERVER = "Server not found or not accessible.";
    /** The longest console window a call may ask for. */
    static final int MAX_LINES = 200;

    private FleetTools() {
    }

    private static final Map<String, Object> NO_ARGS = object(props());

    private static Map<String, Object> id() {
        return integer("Numeric server id as listed by list_servers.", 1, Long.MAX_VALUE / 2, null);
    }

    private static Map<String, Object> optionalReason() {
        return string("Optional note for the audit log; some guardrails require one.", 1, 200);
    }

    public static List<McpTool> all() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool("list_servers", "List servers",
                "The servers this token's owner can access: id, name, online flag, status, TPS, CPU, memory and uptime. Read-only. Start here; every other tool needs one of these ids.",
                NO_ARGS, true, false, true, ApiScope.READ_STATUS, List.of(),
                (c, a) -> McpResult.okJson(McpJson.obj("servers", new ArrayList<Object>(c.backend().listServers(c.owner()))))));
        tools.add(new McpTool("fleet_summary", "Fleet summary",
                "Totals over the accessible servers: how many are online, average TPS and CPU, memory in use. Read-only.",
                NO_ARGS, true, false, true, ApiScope.READ_STATUS, List.of(),
                (c, a) -> McpResult.okJson(c.backend().fleetSummary(c.owner()))));
        tools.add(new McpTool("server_status", "Server status",
                "Detailed state of one server: online, status, TPS, CPU, memory, uptime, plugin version. Read-only.",
                object(props("id", id()), "id"), true, false, true, ApiScope.READ_STATUS, List.of(),
                (c, a) -> withServer(c, a, FleetBackend.Need.VIEW, id -> McpResult.okJson(c.backend().serverStatus(id)))));
        tools.add(new McpTool("get_performance_history", "Performance history",
                "Recorded samples of one server (oldest first): time in epoch milliseconds, tps, cpu percent, ram in MB, players. Use it to see whether lag is recent or constant. Read-only.",
                object(props("id", id(),
                        "minutes", integer("How far back to look.", 1, 10080, 60L),
                        "points", integer("Maximum number of samples to return.", 1, 240, 60L)), "id"),
                true, false, true, ApiScope.READ_STATUS, List.of(),
                (c, a) -> withServer(c, a, FleetBackend.Need.VIEW, id -> McpResult.okJson(c.backend().performanceHistory(id,
                        (int) number(a, "minutes", 60), (int) number(a, "points", 60))))));
        tools.add(new McpTool("read_console", "Read the console",
                "The newest console lines of one server (oldest first), read through the plugin bridge. Passwords, tokens and addresses are masked. `contains` filters inside the window of `lines`. Read-only.",
                object(props("id", id(),
                        "lines", integer("How many of the newest lines to return.", 1, MAX_LINES, 50L),
                        "contains", string("Only lines containing this text (case-insensitive).", 1, 100)), "id"),
                true, false, true, ApiScope.READ_CONSOLE, List.of(), FleetTools::readConsole));
        tools.add(new McpTool("run_console_command", "Run a console command",
                "Runs one command on one server as its console, in Minecraft syntax without the leading slash. NOT allowed for tokens, whatever the scopes: stop, restart, reload, op, deop, ban-ip, pardon-ip, "
                        + "whitelist off, permission plugins and dash (use start_server, stop_server and restart_server for those). The server's guardrails apply: they can refuse the command or ask for an approval by "
                        + "another operator; then tell the human. The command runs asynchronously: read the effect with read_console afterwards.",
                object(props("id", id(),
                        "command", string("The command without the leading slash, for example: say Backup in 5 minutes", 1, 256),
                        "reason", optionalReason()), "id", "command"),
                false, true, false, ApiScope.WRITE_CONSOLE, List.of(), FleetTools::runCommand));
        tools.add(serverAction("start_server", "Start a server", "start",
                "Starts one stopped server with its configured start command. Affects the players of that server. The server's guardrails apply (reason, maintenance hours, dual control approval).", false));
        tools.add(serverAction("stop_server", "Stop a server", "stop",
                "Stops one server (the panel takes the usual precautions). Disconnects every player on it. The server's guardrails apply (reason, player limit, backup age, maintenance hours, dual control approval): "
                        + "when one asks for another operator's approval, tell the human and do not retry in a loop. Ask the human before calling.", true));
        tools.add(serverAction("restart_server", "Restart a server", "restart",
                "Stops one server and starts it again after a safety backup. Disconnects every player briefly. The server's guardrails apply (reason, player limit, backup age, maintenance hours, dual control approval): "
                        + "when one asks for another operator's approval, tell the human and do not retry in a loop. Ask the human before calling.", true));
        tools.add(new McpTool("get_diagnosis", "Diagnosis",
                "The Intelligence diagnosis of one server: severity, summary, evidence and recommendations of the root cause report, the service level, and the plugin's Autopilot state when the plugin bridge answers. Read-only.",
                object(props("id", id()), "id"), true, false, true, ApiScope.READ_INTELLIGENCE, List.of(),
                (c, a) -> withServer(c, a, FleetBackend.Need.VIEW, id -> outcome(c.backend().diagnosis(id)))));
        tools.add(new McpTool("fleet_warnings", "Fleet warnings",
                "Plugin or mod problems that may spread: when a plugin or mod causes a problem on one server, the other servers that run the same artifact are listed with how exposed they are (already affected, likely affected, check), the evidence, a recommended action as text, snooze state and the history. Only servers this token's owner can access. Read-only; it never changes anything.",
                NO_ARGS, true, false, true, ApiScope.READ_INTELLIGENCE, List.of(),
                (c, a) -> outcome(c.backend().fleetWarnings(c.owner()))));
        tools.add(new McpTool("list_players", "Online players",
                "Who is online on one server (name, world, ping) according to the plugin bridge. IP addresses are never included. Read-only.",
                object(props("id", id()), "id"), true, false, true, ApiScope.READ_PLAYERS, List.of(),
                (c, a) -> withServer(c, a, FleetBackend.Need.VIEW, id -> outcome(c.backend().players(id)))));
        return tools;
    }

    public static List<McpResource> resources() {
        return List.of(
                new McpResource("neodash://fleet/summary", "Fleet summary", "Servers online, average TPS and memory.", "fleet_summary", Map.of()),
                new McpResource("neodash://servers", "Servers", "The servers this token may see.", "list_servers", Map.of()));
    }

    // ------------------------------------------------------------------ helpers

    @FunctionalInterface
    private interface ServerCall {
        McpResult run(long id);
    }

    static long number(Map<String, Object> args, String key, long fallback) {
        Object value = args.get(key);
        return value instanceof Number n ? n.longValue() : fallback;
    }

    private static McpResult withServer(McpToolContext c, Map<String, Object> a, FleetBackend.Need need, ServerCall call) {
        long id = number(a, "id", -1);
        c.note().append("server=").append(id);
        String problem = id <= 0 ? NO_SERVER : c.backend().access(c.owner(), id, need);
        if (problem != null) {
            return McpResult.error(problem);
        }
        return call.run(id);
    }

    private static McpResult outcome(FleetBackend.Outcome outcome) {
        if (!outcome.ok()) {
            return McpResult.error(outcome.message());
        }
        Map<String, Object> data = new LinkedHashMap<>(outcome.data());
        return data.isEmpty() ? McpResult.ok(outcome.message()) : McpResult.okJson(data);
    }

    private static McpResult readConsole(McpToolContext c, Map<String, Object> a) {
        return withServer(c, a, FleetBackend.Need.CONSOLE, id -> {
            int lines = (int) Math.max(1, Math.min(MAX_LINES, number(a, "lines", 50)));
            List<String> raw = c.backend().consoleLines(id, MAX_LINES);
            if (raw == null) {
                return McpResult.error("The console of this server is not reachable (plugin bridge offline).");
            }
            String contains = a.get("contains") instanceof String s ? s.toLowerCase(Locale.ROOT) : "";
            List<Object> out = new ArrayList<>();
            int from = Math.max(0, raw.size() - lines);
            for (String line : raw.subList(from, raw.size())) {
                if (contains.isEmpty() || line.toLowerCase(Locale.ROOT).contains(contains)) {
                    out.add(line);
                }
            }
            return McpResult.okJson(McpJson.obj("server", id, "count", (long) out.size(), "lines", out));
        });
    }

    private static McpResult runCommand(McpToolContext c, Map<String, Object> a) {
        String command = a.get("command") instanceof String s ? s.trim() : "";
        String reason = a.get("reason") instanceof String s ? s.trim() : "";
        return withServer(c, a, FleetBackend.Need.CONSOLE, id -> {
            c.note().append(" cmd=").append(FleetCommandDenyList.rootOf(command)).append(" len=").append(command.length());
            String denied = FleetCommandDenyList.problem(command);
            if (denied != null) {
                return McpResult.error(denied);
            }
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("command", command);
            payload.put("id", Long.toString(id));
            String blocked = c.backend().guardrail(c.owner(), id, "command", reason, payload);
            if (blocked != null) {
                c.note().append(" guardrail");
                return McpResult.error(blocked);
            }
            FleetBackend.Outcome result = c.backend().sendCommand(c.owner(), id, command, c.clientIp());
            return result.ok() ? McpResult.okJson(McpJson.obj("ok", Boolean.TRUE, "server", id, "queued", Boolean.TRUE,
                    "message", result.message() + " Read the effect with read_console."))
                    : McpResult.error(result.message());
        });
    }

    private static McpTool serverAction(String name, String title, String action, String description, boolean destructive) {
        return new McpTool(name, title, description,
                object(props("id", id(), "reason", optionalReason()), "id"),
                false, destructive, false, ApiScope.WRITE_SERVERS, List.of(),
                (c, a) -> withServer(c, a, FleetBackend.Need.CONTROL, id -> {
                    String reason = a.get("reason") instanceof String s ? s.trim() : "";
                    c.note().append(" action=").append(action);
                    Map<String, String> payload = new LinkedHashMap<>();
                    payload.put("action", action);
                    payload.put("id", Long.toString(id));
                    String blocked = c.backend().guardrail(c.owner(), id, action, reason, payload);
                    if (blocked != null) {
                        c.note().append(" guardrail");
                        return McpResult.error(blocked);
                    }
                    FleetBackend.Outcome result = c.backend().serverAction(c.owner(), id, action, c.clientIp());
                    return result.ok() ? McpResult.okJson(McpJson.obj("ok", Boolean.TRUE, "server", id, "action", action,
                            "message", result.message())) : McpResult.error(result.message());
                }));
    }
}
