package dash;

import dash.data.DatabaseManager;
import dash.security.PasswordHasher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class WebAuth {

    private final DatabaseManager databaseManager;

    public WebAuth(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public boolean isRegistered() {
        return databaseManager != null && databaseManager.countUsers() > 0;
    }

    public boolean isSetupRequired() {
        return !isRegistered();
    }

    public Optional<AuthResult> authenticate(String username, String password) {
        if (databaseManager == null || username == null || password == null) {
            return Optional.empty();
        }

        Optional<DatabaseManager.UserRecord> user = databaseManager.getUserByUsername(username);
        if (user.isEmpty()) {
            return Optional.empty();
        }

        if (!verifyPassword(password, user.get().passwordHash())) {
            return Optional.empty();
        }
        if (PasswordHasher.needsUpgrade(user.get().passwordHash())) {
            databaseManager.updateUserPasswordHash(user.get().id(), PasswordHasher.hash(password));
        }

        return Optional.of(new AuthResult(true, "ok", user.get().id()));
    }

    public boolean check(String username, String password) {
        return authenticate(username, password).isPresent();
    }

    public Optional<DatabaseManager.UserRecord> getUserById(long userId) {
        if (databaseManager == null) {
            return Optional.empty();
        }
        return databaseManager.getUserById(userId);
    }

    public Optional<DatabaseManager.UserRecord> getUserByUsername(String username) {
        if (databaseManager == null) {
            return Optional.empty();
        }
        return databaseManager.getUserByUsername(username);
    }

    public boolean isMainAdmin(String username) {
        if (username == null || databaseManager == null) {
            return false;
        }
        return databaseManager.getUserByUsername(username)
                .map(DatabaseManager.UserRecord::mainAdmin)
                .orElse(false);
    }

    public boolean userHasPermission(String username, String permission) {
        if (username == null || permission == null) {
            return false;
        }
        if (isMainAdmin(username)) {
            return true;
        }
        Set<String> effective = getEffectivePermissions(username);
        return matchesPermission(effective, permission);
    }

    public Set<String> getEffectivePermissions(String username) {
        if (username == null) {
            return Set.of();
        }
        if (isMainAdmin(username)) {
            return Set.of("dash.web.*", "*");
        }
        if (databaseManager == null) {
            return Set.of();
        }

        Optional<DatabaseManager.UserRecord> user = databaseManager.getUserByUsername(username);
        if (user.isEmpty()) {
            return Set.of();
        }

        LinkedHashSet<String> effective = new LinkedHashSet<>();
        String role = user.get().globalRole();
        if (role != null && !role.isBlank()) {
            Map<String, Set<String>> rolePerms = databaseManager.getRolePermissionsMap();
            Set<String> perms = rolePerms.get(role.toUpperCase());
            if (perms != null) {
                effective.addAll(perms);
            }
        }
        return Set.copyOf(effective);
    }

    private static boolean matchesPermission(Set<String> grants, String requested) {
        if (grants.contains("dash.web.*") || grants.contains("*")) {
            return true;
        }
        for (String grant : grants) {
            if (grant.equalsIgnoreCase(requested)) {
                return true;
            }
            if (grant.endsWith(".*")) {
                String prefix = grant.substring(0, grant.length() - 1);
                if (requested.startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    public Map<String, UserInfo> getUsers() {
        if (databaseManager == null) {
            return Map.of();
        }

        Map<String, UserInfo> users = new LinkedHashMap<>();
        for (DatabaseManager.UserRecord user : databaseManager.listUsers()) {
            users.put(user.username(), new UserInfo(
                    user.username(),
                    user.globalRole(),
                    "N/A",
                    user.mainAdmin(),
                    user.bridgeUser(),
                    user.bridgeApproved()));
        }
        return users;
    }

    public List<String> getRoleNames() {
        if (databaseManager == null) {
            return List.of("ADMIN", "USER");
        }
        List<String> roles = new java.util.ArrayList<>();
        for (DatabaseManager.RoleRecord role : databaseManager.listRoles()) {
            roles.add(role.name());
        }
        if (roles.isEmpty()) {
            return List.of("ADMIN", "USER");
        }
        return roles;
    }

    public Map<String, Integer> getRoleValues() {
        if (databaseManager == null) {
            Map<String, Integer> values = new LinkedHashMap<>();
            values.put("ADMIN", 1000);
            values.put("USER", 100);
            return values;
        }
        Map<String, Integer> values = databaseManager.getRoleValuesMap();
        if (values.isEmpty()) {
            values = new LinkedHashMap<>();
            values.put("ADMIN", 1000);
            values.put("USER", 100);
        }
        return values;
    }

    public Map<String, Set<String>> getRolesWithPermissions() {
        if (databaseManager == null) {
            Map<String, Set<String>> roles = new LinkedHashMap<>();
            roles.put("ADMIN", new LinkedHashSet<>(Set.of("*")));
            roles.put("USER", new LinkedHashSet<>());
            return roles;
        }
        Map<String, Set<String>> roles = databaseManager.getRolePermissionsMap();
        if (roles.isEmpty()) {
            roles.put("ADMIN", new LinkedHashSet<>(Set.of("*")));
            roles.put("USER", new LinkedHashSet<>());
        }
        return roles;
    }

    public int getActorRoleValue(String username) {
        if (username == null || username.isBlank() || databaseManager == null) {
            return 0;
        }
        Optional<DatabaseManager.UserRecord> user = databaseManager.getUserByUsername(username);
        if (user.isEmpty()) {
            return 0;
        }
        if (user.get().mainAdmin()) {
            int highest = 0;
            for (Integer value : getRoleValues().values()) {
                if (value != null) {
                    highest = Math.max(highest, value);
                }
            }
            return highest + 1;
        }
        return getRoleValues().getOrDefault(user.get().globalRole().toUpperCase(), 0);
    }

    /** Message shown when an actor tries to touch a user/role at or above their own rank. */
    public static final String HIERARCHY_MESSAGE =
            "Hierarchy violation: You cannot modify users/roles equal to or higher than your own rank";

    /** Same character set the first-run setup already enforces for the Main-Admin account. */
    public static boolean isValidUsername(String username) {
        return username != null && username.matches("[A-Za-z0-9_.-]{3,32}");
    }

    /** Case-insensitive duplicate check so "ALEX" cannot impersonate "Alex". */
    public boolean usernameTaken(String username) {
        if (username == null || databaseManager == null) {
            return true;
        }
        if (databaseManager.getUserByUsername(username).isPresent()) {
            return true;
        }
        for (DatabaseManager.UserRecord user : databaseManager.listUsers()) {
            if (user.username() != null && user.username().equalsIgnoreCase(username)) {
                return true;
            }
        }
        return false;
    }

    public boolean roleExists(String role) {
        if (role == null || role.isBlank() || databaseManager == null) {
            return false;
        }
        return databaseManager.getRoleValuesMap().containsKey(role.trim().toUpperCase(java.util.Locale.ROOT));
    }

    /** Rank of a role by name; 0 for unknown roles. */
    public int getRoleRank(String role) {
        if (role == null || role.isBlank()) {
            return 0;
        }
        return getRoleValues().getOrDefault(role.trim().toUpperCase(java.util.Locale.ROOT), 0);
    }

    /**
     * Returns null when {@code actor} may put {@code newRole} on a user (or create a user with it), otherwise an
     * error message. Non-main-admins may only assign roles strictly below their own rank and may only touch users
     * strictly below their own rank (this also blocks changing their own role).
     */
    public String checkCanAssignRole(String actor, String targetUsername, String newRole) {
        if (actor == null) {
            return HIERARCHY_MESSAGE;
        }
        if (isMainAdmin(actor)) {
            return null;
        }
        int actorRank = getActorRoleValue(actor);
        if (getRoleRank(newRole) >= actorRank) {
            return HIERARCHY_MESSAGE;
        }
        if (targetUsername != null) {
            if (actor.equalsIgnoreCase(targetUsername) || getActorRoleValue(targetUsername) >= actorRank) {
                return HIERARCHY_MESSAGE;
            }
        }
        return null;
    }

    /** Returns null when {@code actor} may manage (delete, assign servers to) {@code targetUsername}. */
    public String checkCanManageUser(String actor, String targetUsername) {
        if (actor == null) {
            return HIERARCHY_MESSAGE;
        }
        if (isMainAdmin(actor)) {
            return null;
        }
        if (actor.equalsIgnoreCase(targetUsername) || getActorRoleValue(targetUsername) >= getActorRoleValue(actor)) {
            return HIERARCHY_MESSAGE;
        }
        return null;
    }

    /** Returns null when {@code actor} may edit/delete {@code role}; non-main-admins only outranked roles. */
    public String checkCanManageRole(String actor, String role) {
        if (actor == null) {
            return HIERARCHY_MESSAGE;
        }
        if (isMainAdmin(actor)) {
            return null;
        }
        if (getRoleRank(role) >= getActorRoleValue(actor)) {
            return HIERARCHY_MESSAGE;
        }
        return null;
    }

    /** Returns null when the actor holds every listed permission (only held permissions may be granted). */
    public String checkCanGrantPermissions(String actor, java.util.Collection<String> permissions) {
        if (actor == null) {
            return "You can only grant permissions you hold yourself.";
        }
        if (permissions == null || isMainAdmin(actor)) {
            return null;
        }
        for (String permission : permissions) {
            if (permission == null || permission.isBlank()) {
                continue;
            }
            String p = permission.trim();
            if (!p.matches("[A-Za-z0-9_.*-]{1,100}") || !userHasPermission(actor, p)) {
                return "You can only grant permissions you hold yourself.";
            }
        }
        return null;
    }

    public String getCurrentOwner2faCode() {
        return "N/A";
    }

    public int getOwner2faSecondsRemaining() {
        return 0;
    }

    public boolean verifyOwner2faCode(String code) {
        // No second factor exists; never report success for an unchecked code.
        return false;
    }

    // ──────────────────── Bridge SSO ────────────────────

    public record BridgeSsoResult(boolean created, boolean approved, String username, String approvalToken) {
    }

    public BridgeSsoResult getOrCreateBridgeUserForSso(String username) {
        if (username == null || username.isBlank() || databaseManager == null) {
            return new BridgeSsoResult(false, false, null, null);
        }
        String normalized = username.trim();

        Optional<DatabaseManager.UserRecord> existing = databaseManager.getUserByUsername(normalized);
        if (existing.isPresent()) {
            DatabaseManager.UserRecord user = existing.get();
            if (!user.bridgeUser()) {
                return new BridgeSsoResult(false, true, normalized, null);
            }
            return new BridgeSsoResult(false, user.bridgeApproved(), normalized, user.approvalToken());
        }

        String approvalToken = java.util.UUID.randomUUID().toString();
        String randomPassword = java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID();
        String hash = hashPassword(randomPassword);
        long id = databaseManager.createBridgeUser(normalized, hash, "USER", approvalToken);
        return new BridgeSsoResult(id > 0, false, normalized, approvalToken);
    }

    public AuthResult approveBridgeUserSafe(String actor, String username, String role) {
        if (!isMainAdmin(actor)) {
            return new AuthResult(false, "only_main_admin", -1);
        }
        if (databaseManager == null) {
            return new AuthResult(false, "no_database", -1);
        }
        Optional<DatabaseManager.UserRecord> user = databaseManager.getUserByUsername(username);
        if (user.isEmpty()) {
            return new AuthResult(false, "user_not_found", -1);
        }
        if (!user.get().bridgeUser()) {
            return new AuthResult(false, "not_bridge_user", -1);
        }
        if (!roleExists(role)) {
            return new AuthResult(false, "invalid_role", -1);
        }
        role = role.trim().toUpperCase(java.util.Locale.ROOT);
        boolean ok = databaseManager.approveBridgeUser(username, role);
        return ok ? new AuthResult(true, "ok", user.get().id()) : new AuthResult(false, "save_failed", -1);
    }

    public AuthResult denyBridgeUserSafe(String actor, String username) {
        if (!isMainAdmin(actor)) {
            return new AuthResult(false, "only_main_admin", -1);
        }
        if (databaseManager == null) {
            return new AuthResult(false, "no_database", -1);
        }
        Optional<DatabaseManager.UserRecord> user = databaseManager.getUserByUsername(username);
        if (user.isEmpty()) {
            return new AuthResult(false, "user_not_found", -1);
        }
        if (!user.get().bridgeUser()) {
            return new AuthResult(false, "not_bridge_user", -1);
        }
        if (user.get().bridgeApproved()) {
            return new AuthResult(false, "already_approved", -1);
        }
        boolean ok = databaseManager.denyBridgeUser(username);
        return ok ? new AuthResult(true, "ok", -1) : new AuthResult(false, "save_failed", -1);
    }

    public List<UserInfo> getPendingBridgeUsers() {
        if (databaseManager == null) {
            return List.of();
        }
        List<UserInfo> result = new java.util.ArrayList<>();
        for (DatabaseManager.UserRecord user : databaseManager.getPendingBridgeUsers()) {
            result.add(new UserInfo(user.username(), user.globalRole(), "N/A", false, true, false));
        }
        return result;
    }

    public static String hashPassword(String password) {
        return PasswordHasher.hash(password);
    }

    public static boolean verifyPassword(String password, String expectedHash) {
        return PasswordHasher.verify(password, expectedHash);
    }

    public record UserInfo(String username, String role, String linkedPlayer, boolean mainAdmin,
            boolean bridgeUser, boolean bridgeApproved) {
        public UserInfo(String username, String role, String linkedPlayer, boolean mainAdmin) {
            this(username, role, linkedPlayer, mainAdmin, false, false);
        }
    }

    public record AuthResult(boolean success, String message, long userId) {
    }
}
