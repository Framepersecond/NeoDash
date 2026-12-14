package dash.api;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The scopes a NeoDash API token can carry (fleet level: every call names a server id).
 *
 * <p>A token's effective rights are always the scope <em>intersected</em> with what its owner may do right now: the
 * owner must still exist, and for every server the owner needs the access (and, for the console and for start, stop
 * and restart, the matching capability) that the panel itself would ask for. A scope never grants more than the owner has.
 * Scopes are additive; anything not listed is denied.
 */
public enum ApiScope {

    READ_STATUS("read:status", Kind.READ,
            "List the servers you can access and read their status, the fleet summary and the performance history.", true,
            List.of()),
    READ_CONSOLE("read:console", Kind.READ,
            "Read the recent console output of a server. Passwords, tokens and addresses are masked.", true,
            List.of()),
    READ_PLAYERS("read:players", Kind.READ,
            "See who is online on a server (names, worlds). IP addresses are never included.", true,
            List.of()),
    READ_INTELLIGENCE("read:intelligence", Kind.READ,
            "Read the Intelligence diagnosis of a server (root cause report, service level, Autopilot state when the plugin answers).", true,
            List.of()),

    WRITE_CONSOLE("write:console", Kind.WRITE,
            "Send console commands to a server you may use the console of. Server control commands (stop, restart, reload,"
                    + " op, deop, ban-ip, pardon-ip, whitelist off and similar) are always refused for tokens.", true,
            List.of()),
    WRITE_SERVERS("write:servers", Kind.WRITE,
            "Start, stop and restart servers you may start and stop. Guardrails and approvals of the panel apply.", true,
            List.of());

    /** How dangerous a scope is; write scopes are restricted when tokens are created. */
    public enum Kind { READ, WRITE, ADMIN }

    private final String id;
    private final Kind kind;
    private final String description;
    private final boolean selectable;
    private final List<String> permissions;

    ApiScope(String id, Kind kind, String description, boolean selectable, List<String> permissions) {
        this.id = id;
        this.kind = kind;
        this.description = description;
        this.selectable = selectable;
        this.permissions = List.copyOf(permissions);
    }

    public String id() {
        return id;
    }

    public Kind kind() {
        return kind;
    }

    /** Always false: NeoDash has no legacy keys (kept so the shared token classes compile unchanged). */
    public boolean legacy() {
        return false;
    }

    public String description() {
        return description;
    }

    public boolean selectable() {
        return selectable;
    }

    public boolean dangerous() {
        return kind != Kind.READ;
    }

    public boolean mainAdminOnly() {
        return kind == Kind.ADMIN;
    }

    /** Global panel permissions the scope implies (none: access follows the server assignments). */
    public List<String> permissions() {
        return permissions;
    }

    public Set<ApiScope> grantedBy() {
        return Set.of(this);
    }

    public static ApiScope fromId(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (ApiScope scope : values()) {
            if (scope.id.equals(normalized)) {
                return scope;
            }
        }
        return null;
    }

    public static List<ApiScope> selectableTokenScopes() {
        return Arrays.stream(values()).filter(scope -> scope.selectable).toList();
    }

    /** Parses a comma- or space-separated scope list; unknown entries are dropped, never widened. */
    public static Set<ApiScope> parse(String raw) {
        Set<ApiScope> parsed = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        for (String part : raw.split("[,\s]+")) {
            ApiScope scope = part.isBlank() ? null : fromId(part);
            if (scope != null) {
                parsed.add(scope);
            }
        }
        return Set.copyOf(parsed);
    }

    public static String join(Set<ApiScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ApiScope scope : values()) {
            if (!scopes.contains(scope)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(scope.id);
        }
        return sb.toString();
    }
}
