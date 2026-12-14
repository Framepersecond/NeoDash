package dash;

import dash.data.DatabaseManager;
import dash.qol.QolPlatform;
import dash.qol.QolRules;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * NeoDash adapter of the quality-of-life modules: every operation is a console command on one fleet server (the scope is
 * the server id), sent the way the panel sends its own server commands (bridge first, then the local screen session,
 * whose text is escaped by {@code ScreenRunner.escapeStuff}). Player names are checked by the modules
 * ({@code [A-Za-z0-9_.]{1,16}}), texts are free of control characters and go into {@code tellraw} as a JSON string, so
 * nothing a user types can end or add a command. The right needed for a server is the console right of that server
 * (the same check as the fleet console, {@code ensureServerCapability(..., console)}).
 */
final class NeoQolPlatform implements QolPlatform {

    /** Sends a console command to a server (the web server's own command path). */
    interface Commands {
        boolean send(long serverId, String command, String auditAction, String detail);
    }

    private final DatabaseManager database;
    private final Function<String, Optional<DatabaseManager.UserRecord>> users;
    private final Commands commands;

    NeoQolPlatform(DatabaseManager database, Function<String, Optional<DatabaseManager.UserRecord>> users, Commands commands) {
        this.database = database;
        this.users = users;
        this.commands = commands;
    }

    @Override
    public String permissionFor(String action) {
        if (action == null) {
            return null;
        }
        return switch (action) {
            // the fleet has no per-action player rights: the per-server console right (allowsScope) is the real check
            case KICK, WHITELIST_ADD, WHITELIST_REMOVE, MESSAGE -> "dash.web.console.command";
            default -> null;
        };
    }

    @Override
    public List<Scope> scopes(String user) {
        List<Scope> out = new ArrayList<>();
        Optional<DatabaseManager.UserRecord> record = user(user);
        if (record.isEmpty() || database == null) {
            return out;
        }
        try {
            for (DatabaseManager.ServerRecord server : database.getServersForUser(record.get().id())) {
                if (database.hasPermissionForServer(record.get().id(), server.id(), false, true, false)) {
                    out.add(new Scope(String.valueOf(server.id()), server.name()));
                }
            }
        } catch (RuntimeException ex) {
            return List.of();
        }
        return out;
    }

    @Override
    public boolean allowsScope(String user, String scope) {
        if (scope == null || !scope.matches("[0-9]{1,18}") || database == null) {
            return false;
        }
        Optional<DatabaseManager.UserRecord> record = user(user);
        try {
            long serverId = Long.parseLong(scope);
            return record.isPresent() && database.getServerById(serverId).isPresent()
                    && database.hasPermissionForServer(record.get().id(), serverId, false, true, false);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private Optional<DatabaseManager.UserRecord> user(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        try {
            return users.apply(name);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    @Override
    public Result kick(String scope, String player, String reason) {
        String text = reason == null || reason.isBlank() ? "Kicked by an admin" : reason;
        return send(scope, player, "kick " + player + " " + text, "BULK_KICK_COMMAND", "Kick sent to the server");
    }

    @Override
    public Result whitelist(String scope, String player, boolean add) {
        return send(scope, player, "whitelist " + (add ? "add " : "remove ") + player,
                add ? "BULK_WHITELIST_ADD_COMMAND" : "BULK_WHITELIST_REMOVE_COMMAND",
                add ? "Added to the whitelist" : "Removed from the whitelist");
    }

    @Override
    public Result message(String scope, String player, String text) {
        return send(scope, player, QolRules.tellraw(player, "[Staff] " + text), "BULK_MESSAGE_COMMAND", "Message sent to the server");
    }

    @Override
    public Result broadcast(String scope, String text) {
        return send(scope, "@a", QolRules.tellraw("@a", text), "ANNOUNCEMENT_COMMAND", "Sent");
    }

    private Result send(String scope, String target, String command, String auditAction, String okMessage) {
        long serverId;
        try {
            serverId = Long.parseLong(scope == null ? "" : scope);
        } catch (NumberFormatException ex) {
            return Result.fail("Choose a server.");
        }
        if (!"@a".equals(target) && !dash.security.InputRules.isPlayerName(target)) {
            return Result.fail("Invalid player name.");
        }
        if (dash.security.InputRules.hasControlChars(command)) {
            return Result.fail("The text contains control characters.");
        }
        try {
            return commands.send(serverId, command, auditAction, "target=" + target)
                    ? Result.ok(okMessage) : Result.fail("The server did not answer.");
        } catch (RuntimeException ex) {
            return Result.fail("The server did not answer.");
        }
    }
}
