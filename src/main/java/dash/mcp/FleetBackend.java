package dash.mcp;

import java.util.List;
import java.util.Map;

/**
 * What the fleet tools need from the panel. One implementation (inside the admin web server) answers from the panel's
 * own data and the plugin bridge; tests use a fake. Every method that takes an owner must apply the owner's rights
 * <em>now</em> (assignment of the server, console / start-stop capability); callers never pass a server id they did not
 * check through {@link #access}.
 */
public interface FleetBackend {

    /** What a call wants to do with a server. */
    enum Need { VIEW, CONSOLE, CONTROL }

    /** The result of an action: ok flag, one sentence for the caller and optional data. */
    record Outcome(boolean ok, String message, Map<String, Object> data) {
        public static Outcome ok(String message) {
            return new Outcome(true, message, Map.of());
        }

        public static Outcome ok(String message, Map<String, Object> data) {
            return new Outcome(true, message, data);
        }

        public static Outcome fail(String message) {
            return new Outcome(false, message, Map.of());
        }
    }

    /** The panel user exists (a deleted owner kills the token). */
    boolean userExists(String owner);

    boolean isMainAdmin(String owner);

    /**
     * Null when the owner may do {@code need} on the server right now, otherwise one sentence. The sentence is the
     * same for "no such server" and "not yours", so callers cannot probe which ids exist.
     */
    String access(String owner, long serverId, Need need);

    /** One audit line (actor may be empty). */
    void auditEvent(String action, String detail, String actor, String ip);

    /** The servers the owner can access: id, name, online, status, tps, cpu, ramUsedMb, ramMaxMb, uptime. */
    List<Map<String, Object>> listServers(String owner);

    /** One accessible server in detail (already access-checked by the caller). */
    Map<String, Object> serverStatus(long serverId);

    /** Totals over the servers the owner can access. */
    Map<String, Object> fleetSummary(String owner);

    /** Samples of the last {@code minutes}, at most {@code points}: time, tps, cpu, ramMb, players. */
    Map<String, Object> performanceHistory(long serverId, int minutes, int points);

    /** The newest console lines (oldest first), {@code null} when the console is not reachable. */
    List<String> consoleLines(long serverId, int lines);

    /** Online players of a server (names, worlds), or an error outcome when the bridge does not answer. */
    Outcome players(long serverId);

    /** Intelligence diagnosis (and the plugin's Autopilot state when reachable). */
    Outcome diagnosis(long serverId);

    /** Fleet cross-check warnings (A3) the owner may see: only servers the owner can access; read-only. */
    Outcome fleetWarnings(String owner);

    /**
     * Applies the server's guardrails to {@code action} for the owner. Null when the action may go ahead, otherwise
     * the sentence (reason required, dual control approval pending ...). Nothing runs here.
     */
    String guardrail(String owner, long serverId, String action, String reason, Map<String, String> payload);

    /** Sends a console command (already checked for the deny list and the guardrails). */
    Outcome sendCommand(String owner, long serverId, String command, String ip);

    /** Starts, stops or restarts a server the way the panel's own action does (already checked and guardrailed). */
    Outcome serverAction(String owner, long serverId, String action, String ip);
}
