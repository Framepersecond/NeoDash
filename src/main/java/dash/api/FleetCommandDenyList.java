package dash.api;

import java.util.Locale;
import java.util.Set;

/**
 * Console commands an API token can never send to a server, whatever its scopes or its owner's rights: they stop or
 * restart the server (use the start/stop/restart tools, which go through the guardrails), hand out operator status,
 * edit permission plugins, lift bans by address, switch the whitelist off, reload plugins or manage Dash itself.
 * Wrapping is looked through: {@code execute as @a run stop} is refused like {@code stop}, and a namespace
 * ({@code minecraft:stop}) does not help.
 */
public final class FleetCommandDenyList {

    public static final int MAX_COMMAND_LENGTH = 2000;

    private static final Set<String> DENIED_ROOTS = Set.of(
            "stop", "restart", "end", "shutdown", "reload", "rl", "save-off", "op", "deop",
            "ban-ip", "banip", "pardon-ip", "unbanip", "ipban",
            "plugman", "plugmanx", "lp", "luckperms", "perms", "pex", "permissions", "groupmanager", "manuadd", "manudel",
            "dash", "neodash", "rcon", "function", "attachdebugger");

    private FleetCommandDenyList() {
    }

    /** First word without slash and namespace, lower case. */
    public static String rootOf(String command) {
        if (command == null) {
            return "";
        }
        String text = command.trim();
        while (text.startsWith("/")) {
            text = text.substring(1).trim();
        }
        int space = text.indexOf(' ');
        String first = space < 0 ? text : text.substring(0, space);
        int colon = first.lastIndexOf(':');
        if (colon >= 0) {
            first = first.substring(colon + 1);
        }
        return first.toLowerCase(Locale.ROOT);
    }

    /** Null when the command may be sent through a token, otherwise the sentence for the caller. */
    public static String problem(String command) {
        if (command == null || command.isBlank()) {
            return "Command is empty.";
        }
        if (command.length() > MAX_COMMAND_LENGTH) {
            return "Command is too long (limit " + MAX_COMMAND_LENGTH + " characters).";
        }
        for (int i = 0; i < command.length(); i++) {
            if (Character.isISOControl(command.charAt(i))) {
                return "Command contains control characters.";
            }
        }
        for (String candidate : FleetCommandDenyList.commandCandidates(command)) {
            String root = FleetCommandDenyList.rootOf(candidate);
            if (DENIED_ROOTS.contains(root)) {
                return "The command \"" + root + "\" is not available through the API.";
            }
            if ("whitelist".equals(root)) {
                String verb = FleetCommandDenyList.whitelistVerb(candidate);
                if ("off".equals(verb) || "reload".equals(verb)) {
                    return "\"whitelist " + verb + "\" is not available through the API.";
                }
            }
        }
        return null;
    }
    /**
     * The command itself plus every command a wrapper could run. For {@code execute} and {@code return} the text after
     * EVERY " run " keyword is a candidate, not only the first one, so a " run " hidden inside a quoted selector
     * ({@code execute unless entity @e[name=" run "] run op x}) cannot hide the real wrapped command. Function calls
     * inside a wrapper ({@code execute if function ns:f}) are candidates as well.
     */
    public static java.util.List<String> commandCandidates(String command) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String text = command == null ? "" : command.trim();
        out.add(text);
        String root = rootOf(text);
        if (!"execute".equals(root) && !"return".equals(root)) {
            return out;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (int i = lower.indexOf(" run "); i >= 0; i = lower.indexOf(" run ", i + 1)) {
            String next = text.substring(i + 5).trim();
            if (!next.isEmpty()) {
                out.add(next);
            }
        }
        for (int i = lower.indexOf(" function "); i >= 0; i = lower.indexOf(" function ", i + 1)) {
            out.add(text.substring(i + 1).trim());
        }
        return out;
    }

    private static String whitelistVerb(String candidate) {
        String lower = candidate.toLowerCase(Locale.ROOT);
        String rest = lower.substring(lower.indexOf("whitelist") + "whitelist".length()).trim();
        return rest.isEmpty() ? "" : rest.split("\\s+")[0];
    }
}
