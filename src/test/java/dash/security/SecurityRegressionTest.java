package dash.security;

import java.nio.charset.StandardCharsets;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import dash.AdminWebServer;
import dash.ModrinthServiceTest;
import dash.WebAuth;
import dash.data.DatabaseManager;
import dash.data.IntelligenceManager;
import dash.data.NotificationCenter;
import dash.data.StaffWorkflowManager;
import dash.web.GraphsPage;
import dash.web.GuardrailChallengePage;
import dash.web.HtmlTemplate;
import dash.web.SetupPage;
import dash.web.NotificationSettingsPage;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Properties;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SecurityRegressionTest {
    private SecurityRegressionTest() {
    }

    public static void main(String[] args) throws Exception {
        dash.JavaNeedTest.main(args);
        testSetupTokenIsInvalidatedAfterOneUse();
        testSetupTokenExpires();
        testSetupTokenIsNotRenderedOrWorldReadable();
        testTraversalAndPrefixSiblingAreRejected();
        testSymlinkEscapeIsRejectedWhenSupported();
        testPasswordHashingAndRateLimit();
        testUnauthenticatedRoleAndAdminAuthorization();
        testRoleHierarchyAndGrantRules();
        testPanelFileGuardLayouts();
        dash.ProcessMatchTest.run();
        dash.pumpkin.PumpkinTest.run();
        dash.bridge.PanelProxyTest.runAll();
        testRedactorAndVersionCompareEdgeCases();
        testTitleIsEscapedAndConfigSecretsAreMasked();
        testDiscordWebhookPolicy();
        testPublicDownloadPolicy();
        testGoogleDriveSettingsDoNotEraseStoredSecret();
        testGoogleDriveSettingsValidationAndConnectionReset();
        testNotificationCenterLifecycleAndIsolation();
        testStaffWorkflowSelectionsAndIsolation();
        testGraphSnapshotIsValidJson();
        testPluginDashboardRoutingAndResponseTypes();
        testGuardrailChallengeContract();
        testEnglishAndSpanishInterfaces();
        ModrinthServiceTest.run();
        OperationsWorkflowTest.run();
        IntelligenceWorkflowTest.run();
        FleetMcpTest.run();
        TwoFactorTest.run();
        SessionsTest.run();
        PanelAccessTest.run();
        dash.share.SharedDataTest.run();
        AuditChainTest.run();
        FleetRotationTest.run();
        FleetWatchTest.run();
        ServerCloneTest.run();
        BetaRemovalTest.run();
        BackupDiffUptimeTest.run();
        QolFeaturesTest.run();
        UiPrefsModuleTest.run();
        System.out.println("NeoDash security regression tests passed.");
    }

    private static void testSetupTokenIsInvalidatedAfterOneUse() throws Exception {
        Path directory = Files.createTempDirectory("neodash-token-test");
        try {
            Path tokenFile = directory.resolve("setup.token");
            SetupTokenManager manager = new SetupTokenManager(tokenFile, Duration.ofMinutes(30));
            manager.ensureTokenFile();
            String token = readToken(tokenFile);

            check(!manager.consumeIfValid("invalid-token"), "an invalid token must be rejected");
            check(Files.exists(tokenFile), "an invalid attempt must not consume the real token");
            check(manager.consumeIfValid(token), "the generated token must be accepted once");
            check(!Files.exists(tokenFile), "a consumed token file must be deleted");
            check(!manager.consumeIfValid(token), "a consumed token must not be reusable");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testGuardrailChallengeContract() {
        // The M3 shell runtime owns mutation requests and the reason dialog.
        String scripts = new String(dash.web.BundledM3.runtime(), java.nio.charset.StandardCharsets.UTF_8);
        check(scripts.contains("X-Dash-Reason-Required"),
                "mutation requests must recognize the guardrail reason challenge header");
        check(scripts.contains("body.set('reason',reason)"),
                "a challenged mutation must replay its original payload with the operator reason");
        check(scripts.contains("dashRequestActionReason"),
                "the dashboard must expose a focused operator reason dialog");

        Map<String, String> payload = new java.util.LinkedHashMap<>();
        payload.put("action", "stop");
        payload.put("note", "<script>alert('x')</script>");
        payload.put("password", "challenge-secret-must-not-leak");
        payload.put("return_to", "/server?id=7&tab=controls");
        String html = GuardrailChallengePage.render("Reason is required.", payload);
        check(html.contains("name='action' value='stop'"),
                "the full-page challenge must preserve the guarded action");
        check(html.contains("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;"),
                "replayed challenge parameters must be HTML escaped");
        check(!html.contains("challenge-secret-must-not-leak"),
                "password parameters must never be replayed into the challenge page");
        check(html.contains("href='/server?id=7&amp;tab=controls'"),
                "the challenge cancel link must preserve a safe local return path");

        String unsafe = GuardrailChallengePage.render("Reason is required.",
                Map.of("action", "stop", "return_to", "//example.invalid"));
        check(unsafe.contains("href='/'"), "external challenge return paths must be rejected");
    }

    private static void testSetupTokenExpires() throws Exception {
        Path directory = Files.createTempDirectory("neodash-token-expiry-test");
        try {
            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            Path tokenFile = directory.resolve("setup.token");
            SetupTokenManager manager = new SetupTokenManager(
                    tokenFile, Duration.ofSeconds(5), clock, new SecureRandom());
            manager.ensureTokenFile();
            String token = readToken(tokenFile);
            clock.advance(Duration.ofSeconds(6));

            check(!manager.consumeIfValid(token), "an expired token must be rejected");
            check(!Files.exists(tokenFile), "an expired token file must be deleted");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testSetupTokenIsNotRenderedOrWorldReadable() throws Exception {
        Path directory = Files.createTempDirectory("neodash-token-mode-test");
        try {
            Path tokenFile = directory.resolve("setup.token");
            SetupTokenManager manager = new SetupTokenManager(tokenFile, Duration.ofMinutes(30));
            manager.ensureTokenFile();
            String token = readToken(tokenFile);
            String setupHtml = SetupPage.render(1, null, tokenFile.toString());
            check(!setupHtml.contains(token), "the setup page must never embed the secret token");

            try {
                Set<PosixFilePermission> actual = Files.getPosixFilePermissions(tokenFile);
                Set<PosixFilePermission> expected = EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE);
                check(actual.equals(expected), "the setup token must use POSIX mode 0600");
            } catch (UnsupportedOperationException ignored) {
                // POSIX modes are unavailable on Windows and some mounted filesystems.
            }
        } finally {
            deleteTree(directory);
        }
    }

    private static void testTraversalAndPrefixSiblingAreRejected() throws Exception {
        Path parent = Files.createTempDirectory("neodash-path-test");
        try {
            Path root = Files.createDirectory(parent.resolve("server"));
            Path sibling = Files.createDirectory(parent.resolve("server-evil"));
            Files.writeString(root.resolve("server.properties"), "online-mode=true\n");

            check(PathSecurity.resolveContained(root, "server.properties") != null,
                    "a normal path inside the server root must be accepted");
            check(PathSecurity.resolveContained(root, "../server-evil") == null,
                    "a sibling-prefix traversal must be rejected");
            check(PathSecurity.resolveContained(root, sibling.toString()) == null,
                    "an absolute path must be rejected");
            check(PathSecurity.resolveContained(root, "new/subdirectory/file.txt") != null,
                    "a new path below a safe existing parent must be accepted");
        } finally {
            deleteTree(parent);
        }
    }

    private static void testSymlinkEscapeIsRejectedWhenSupported() throws Exception {
        Path parent = Files.createTempDirectory("neodash-symlink-test");
        try {
            Path root = Files.createDirectory(parent.resolve("server"));
            Path outside = Files.createDirectory(parent.resolve("outside"));
            Path link = root.resolve("external");
            try {
                Files.createSymbolicLink(link, outside);
            } catch (UnsupportedOperationException | java.io.IOException | SecurityException ignored) {
                return;
            }
            check(PathSecurity.resolveContained(root, "external/secret.txt") == null,
                    "a symlink that leaves the server root must be rejected");
        } finally {
            deleteTree(parent);
        }
    }

    private static void testPasswordHashingAndRateLimit() {
        String password = "correct horse battery staple";
        String hash = PasswordHasher.hash(password);
        check(PasswordHasher.verify(password, hash), "PBKDF2 password hashes must verify");
        check(!PasswordHasher.verify("wrong password", hash), "wrong passwords must be rejected");
        check(!PasswordHasher.needsUpgrade(hash), "new password hashes must not require migration");

        LoginRateLimiter limiter = new LoginRateLimiter(2, Duration.ofMinutes(15), Duration.ofMinutes(15));
        String key = "127.0.0.1|admin";
        limiter.recordFailure(key);
        check(limiter.isAllowed(key), "one failed login must remain below the threshold");
        limiter.recordFailure(key);
        check(!limiter.isAllowed(key), "repeated failed logins must be throttled");
        limiter.recordSuccess(key);
        check(limiter.isAllowed(key), "a successful login must clear throttling state");
    }

    private static void testUnauthenticatedRoleAndAdminAuthorization() throws Exception {
        Path directory = Files.createTempDirectory("neodash-auth-test");
        try (DatabaseManager database = new DatabaseManager(directory.resolve("auth.db"))) {
            database.createUser("owner", PasswordHasher.hash("correct horse battery staple"), "ADMIN", true);
            database.createUser("viewer", PasswordHasher.hash("another correct horse battery staple"), "USER", false);
            WebAuth auth = new WebAuth(database);

            check(!auth.userHasPermission(null, "dash.web.settings.write"),
                    "unauthenticated users must have no web permissions");
            check(auth.userHasPermission("viewer", "dash.web.stats.read"),
                    "the normal USER role must retain its explicit read permission");
            check(!auth.userHasPermission("viewer", "dash.web.settings.write"),
                    "the normal USER role must not inherit admin permissions");
            check(auth.userHasPermission("owner", "dash.web.settings.write"),
                    "the main admin must pass privileged permission checks");
            check(auth.authenticate("owner", "correct horse battery staple").isPresent(),
                    "valid admin authentication must succeed");
            check(auth.authenticate("owner", "wrong password").isEmpty(),
                    "invalid admin authentication must fail");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testRoleHierarchyAndGrantRules() throws Exception {
        Path directory = Files.createTempDirectory("neodash-hierarchy-test");
        try (DatabaseManager database = new DatabaseManager(directory.resolve("auth.db"))) {
            database.createUser("owner", PasswordHasher.hash("correct horse battery staple"), "ADMIN", true);
            database.createRole("MGR", 500, Set.of("dash.web.users.manage", "dash.web.permissions.manage"));
            database.createUser("mgr", PasswordHasher.hash("another correct horse battery staple"), "MGR", false);
            database.createUser("viewer", PasswordHasher.hash("yet another correct horse battery"), "USER", false);
            database.createUser("boss", PasswordHasher.hash("one more correct horse battery"), "ADMIN", false);
            WebAuth auth = new WebAuth(database);

            check(auth.checkCanAssignRole("mgr", null, "ADMIN") != null,
                    "a users.manage holder must not create or promote administrators");
            check(auth.checkCanAssignRole("mgr", "mgr", "ADMIN") != null,
                    "nobody may promote themselves");
            check(auth.checkCanAssignRole("mgr", "viewer", "MGR") != null,
                    "a role at the actor's own rank must not be handed out");
            check(auth.checkCanAssignRole("mgr", "viewer", "USER") == null,
                    "a lower role may be assigned to a lower user");
            check(auth.checkCanAssignRole("mgr", "owner", "USER") != null
                            && auth.checkCanAssignRole("mgr", "boss", "USER") != null,
                    "users above the actor must not be modified");
            check(auth.checkCanAssignRole("owner", "viewer", "ADMIN") == null,
                    "the main admin may assign any role");
            check(auth.checkCanManageUser("mgr", "boss") != null && auth.checkCanManageUser("mgr", "owner") != null
                            && auth.checkCanManageUser("mgr", "viewer") == null,
                    "delete/assign must respect the rank");
            check(auth.checkCanManageRole("mgr", "ADMIN") != null && auth.checkCanManageRole("mgr", "MGR") != null
                            && auth.checkCanManageRole("mgr", "USER") == null,
                    "a permissions.manage holder may only edit roles below their own");
            check(auth.checkCanGrantPermissions("mgr", List.of("*")) != null
                            && auth.checkCanGrantPermissions("mgr", List.of("dash.web.settings.write")) != null
                            && auth.checkCanGrantPermissions("mgr", List.of("dash.web.users.manage")) == null
                            && auth.checkCanGrantPermissions("owner", List.of("*")) == null,
                    "only permissions the actor holds may be granted");
            check(WebAuth.isValidUsername("Alex_1.x") && !WebAuth.isValidUsername("a,b")
                            && !WebAuth.isValidUsername("ab") && !WebAuth.isValidUsername("x".repeat(33))
                            && !WebAuth.isValidUsername("a b‮c"),
                    "usernames must use the setup character set");
            check(auth.usernameTaken("OWNER") && !auth.usernameTaken("someone-else"),
                    "username uniqueness must ignore case");
            check(!auth.verifyOwner2faCode("000000"), "the 2FA stub must never accept a code");
            check(!auth.approveBridgeUserSafe("owner", "viewer", "ADMIN").success(),
                    "approving a non-bridge user must fail");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testPanelFileGuardLayouts() throws Exception {
        Path base = Files.createTempDirectory("neodash-guard-test");
        try {
            Path data = Files.createDirectories(base.resolve("data"));
            Path servers = Files.createDirectories(base.resolve("servers/one"));
            Files.writeString(data.resolve("neodash_v2.db"), "x");
            Files.writeString(servers.resolve("server.properties"), "x");
            check(!PanelFileGuard.isPanelData(data, servers, servers.resolve("server.properties")),
                    "a separate server folder must stay usable");
            check(PanelFileGuard.isPanelData(data, base, data.resolve("neodash_v2.db")),
                    "a server folder containing the data root must not reach the databases");
            check(!PanelFileGuard.isPanelData(data, base, base.resolve("servers/one/server.properties")),
                    "other files below a containing server folder stay reachable");
            check(PanelFileGuard.isPanelData(base, base, base.resolve("audit.db"))
                            && PanelFileGuard.isPanelData(base, base, base.resolve("setup.token"))
                            && !PanelFileGuard.isPanelData(base, base, base.resolve("server.properties")),
                    "a server folder equal to the data root hides only the panel's reserved files");
            check(!PanelFileGuard.isPanelData(base, servers, servers.resolve("server.properties")),
                    "the default layout (servers inside the data root) must stay unrestricted");
            check(PanelFileGuard.containsPanelData(data, data) && PanelFileGuard.containsPanelData(data, base)
                            && !PanelFileGuard.containsPanelData(data, servers) && !PanelFileGuard.containsPanelData(data, base.resolve("dat")),
                    "folders around the panel data are recognised");
        } finally {
            deleteTree(base);
        }
    }

    private static void testTitleIsEscapedAndConfigSecretsAreMasked() throws Exception {
        String head = HtmlTemplate.head("x</title><script>alert(1)</script>");
        check(!head.contains("<script>alert(1)") && head.contains("&lt;/title&gt;"),
                "page titles built from server names must be HTML-escaped");

        Path root = Files.createTempDirectory("neodash-config-mask-test");
        try {
            Path data = Files.createDirectories(root.resolve(".intelligence"));
            Files.createDirectories(root.resolve("config"));
            Files.writeString(root.resolve("config/secrets.yml"),
                    "enabled: true\nrcon-password: hunter2\napi-key: abc123\n", StandardCharsets.UTF_8);
            Files.writeString(root.resolve("server.properties"),
                    "server-port=25565\nrcon.password=hunter2\n", StandardCharsets.UTF_8);
            IntelligenceManager manager = new IntelligenceManager(data, root, "TestDash");
            for (String file : List.of("config/secrets.yml", "server.properties")) {
                IntelligenceManager.ConfigDocument document = manager.inspectConfig(file);
                check(!document.fields().isEmpty()
                                && document.fields().stream().noneMatch(f -> f.value().contains("hunter2") || f.value().contains("abc123")),
                        "the config assistant must not expose credential values in " + file);
                check(document.fields().stream().filter(f -> f.key().contains("pass") || f.key().contains("key"))
                                .noneMatch(IntelligenceManager.ConfigField::editable),
                        "masked credential fields must not be editable in " + file);
            }
            check(!manager.updateConfigScalar("server.properties", "rcon.password", "x", "admin").contains("updated"),
                    "credential keys must not be overwritten through the assistant");
        } finally {
            deleteTree(root);
        }
    }

    private static void testRedactorAndVersionCompareEdgeCases() {
        String redacted = dash.ai.AiRedactor.redact("db-pass=hunter2 pwd: letmein "
                + "key sk-proj-abcdefghijklmnopqrstuvwx jdbc:mysql://user:p4ssw0rd@db/x "
                + "ghp_abcdefghijklmnopqrstuvwxyz0123456789 AKIAABCDEFGHIJKLMNOP bypass-mode=true", 2000);
        check(!redacted.contains("hunter2") && !redacted.contains("letmein") && !redacted.contains("sk-proj-abc")
                        && !redacted.contains("p4ssw0rd") && !redacted.contains("ghp_abc") && !redacted.contains("AKIAABC"),
                "the AI redactor must mask short secret keys and well-known credential shapes: " + redacted);
        check(redacted.contains("bypass-mode=true"), "the redactor must not blank keys that merely contain 'pass'");
        check(dash.ManualUpdate.compare("1.2.3", "1.10.0") < 0 && dash.ManualUpdate.compare("99999999999999999999.0", "1.0") > 0
                        && dash.ManualUpdate.compare("2.0", "2.0.0") == 0,
                "version comparison must order numerically and survive absurdly long parts");
    }

    private static void testDiscordWebhookPolicy() {
        check(DiscordWebhookPolicy.isAllowed("https://discord.com/api/webhooks/123/token"),
                "official Discord webhooks must be accepted");
        check(!DiscordWebhookPolicy.isAllowed("https://127.0.0.1/api/webhooks/123/token"),
                "local webhook targets must be rejected");
        check(!DiscordWebhookPolicy.isAllowed("https://discord.com.evil.test/api/webhooks/123/token"),
                "lookalike Discord domains must be rejected");
        check(DiscordWebhookPolicy.isAllowed("https://discord.com/api/v10/webhooks/123/token"),
                "versioned Discord webhook paths must be accepted");
        check(!DiscordWebhookPolicy.isAllowed("https://discord.com/api/v10/channels/123"),
                "other Discord API paths must be rejected");
        check(!DiscordWebhookPolicy.isAllowed("http://discord.com/api/v10/webhooks/123/token"),
                "versioned webhooks must still use HTTPS");
    }

    private static void testPublicDownloadPolicy() throws Exception {
        Path directory = Files.createTempDirectory("neodash-download-policy-test");
        try {
            Path target = directory.resolve("artifact.jar");
            checkDownloadRejected("http://example.com/artifact.jar", target,
                    "unencrypted downloads must be rejected");
            checkDownloadRejected("https://127.0.0.1/artifact.jar", target,
                    "loopback download targets must be rejected");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testGoogleDriveSettingsDoNotEraseStoredSecret() throws Exception {
        Path directory = Files.createTempDirectory("neodash-drive-settings-test");
        try (DatabaseManager database = new DatabaseManager(directory.resolve("settings.db"))) {
            database.setGlobalSetting("cloud-backups.gdrive.client_secret", "stored-secret");
            NotificationSettingsPage.save(database, Map.of(
                    "cloud-backups.gdrive.client_id", "client-id",
                    "cloud-backups.gdrive.client_secret", "",
                    "cloud-backups.path", "neodash/{server}"));
            check("stored-secret".equals(database.getGlobalSetting("cloud-backups.gdrive.client_secret", "")),
                    "a blank OAuth secret field must retain the stored secret");
            check("gdrive".equals(database.getGlobalSetting("cloud-backups.provider", "")),
                    "the implemented cloud provider must remain Google Drive");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testGoogleDriveSettingsValidationAndConnectionReset() throws Exception {
        Path directory = Files.createTempDirectory("neodash-drive-validation-test");
        try (DatabaseManager database = new DatabaseManager(directory.resolve("settings.db"))) {
            database.setGlobalSetting("cloud-backups.gdrive.client_id", "old-client");
            database.setGlobalSetting("cloud-backups.gdrive.client_secret", "old-secret");
            database.setGlobalSetting("cloud-backups.gdrive.connected", "true");
            database.setGlobalSetting("cloud-backups.gdrive.access_token", "access");
            database.setGlobalSetting("cloud-backups.gdrive.refresh_token", "refresh");
            database.setGlobalSetting("cloud-backups.gdrive.expires_at", "9999999999999");

            String invalidOrigin = NotificationSettingsPage.save(database, Map.of(
                    "cloud-backups.gdrive.client_id", "old-client",
                    "cloud-backups.gdrive.redirect_origin", "http://example.com",
                    "cloud-backups.path", "neodash/{server}"));
            check(!invalidOrigin.isBlank(), "a non-local HTTP OAuth origin must be rejected");
            check("true".equals(database.getGlobalSetting("cloud-backups.gdrive.connected", "")),
                    "rejected settings must not disconnect an existing account");

            String invalidPath = NotificationSettingsPage.save(database, Map.of(
                    "cloud-backups.gdrive.client_id", "old-client",
                    "cloud-backups.gdrive.redirect_origin", "https://panel.example.com",
                    "cloud-backups.path", "neodash/../outside"));
            check(!invalidPath.isBlank(), "Drive parent traversal must be rejected");

            String valid = NotificationSettingsPage.save(database, Map.of(
                    "cloud-backups.gdrive.client_id", "new-client",
                    "cloud-backups.gdrive.client_secret", "new-secret",
                    "cloud-backups.gdrive.redirect_origin", "http://localhost:8080",
                    "cloud-backups.path", "neodash/{server}/daily"));
            check(valid.isBlank(), "the implemented OAuth and Drive path options must save");
            check(database.getGlobalSetting("cloud-backups.gdrive.connected", "missing").isBlank(),
                    "changing OAuth credentials must disconnect stale tokens");
            check(database.getGlobalSetting("cloud-backups.gdrive.access_token", "missing").isBlank(),
                    "changing OAuth credentials must clear the access token");
            check("new-secret".equals(database.getGlobalSetting("cloud-backups.gdrive.client_secret", "")),
                    "a supplied OAuth secret must replace the previous value");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testNotificationCenterLifecycleAndIsolation() throws Exception {
        Path directory = Files.createTempDirectory("neodash-notification-center-test");
        try (DatabaseManager database = new DatabaseManager(directory.resolve("notifications.db"))) {
            NotificationCenter center = new NotificationCenter(database);
            NotificationCenter.Notification first = center.add(
                    11L, "Primary", "warning", "Console warning", "One warning", "console:warnings");
            NotificationCenter.Notification other = center.add(
                    22L, "Other", "danger", "Crash detected", "Other crash", "crash:other");
            NotificationCenter.Notification global = center.add(
                    0L, "", "info", "Global notice", "Fleet notice", "fleet:notice");

            check(!center.addWithResult(
                            11L, "Primary", "warn", "Console warning", "One warning", "console:warnings")
                            .created(),
                    "identical active notifications must be deduplicated");
            List<NotificationCenter.Notification> visible = center.listForServers(Set.of(11L), 20);
            check(visible.stream().anyMatch(item -> item.id().equals(first.id())),
                    "a server notification must be visible to that server");
            check(visible.stream().anyMatch(item -> item.id().equals(global.id())),
                    "a global notification must be visible to assigned servers");
            check(visible.stream().noneMatch(item -> item.id().equals(other.id())),
                    "notifications from another server must remain isolated");
            check(center.unreadCountForServers(Set.of(11L)) == 2,
                    "the unread count must include assigned and global notifications only");

            center.markRead(first.id());
            check(center.unreadCountForServers(Set.of(11L)) == 1,
                    "marking one notification read must update the unread count");
            check(center.listForServers(Set.of(11L), 20).stream()
                            .filter(item -> item.id().equals(first.id()))
                            .findFirst().orElseThrow().read(),
                    "a read notification must remain visible until cleared");
            check(!center.addWithResult(
                            11L, "Primary", "warn", "Console warning", "One warning", "console:warnings")
                            .created(),
                    "a read notification signature must stay dismissed");

            center.dismiss(global.id());
            check(center.listForServers(Set.of(11L), 20).stream()
                            .noneMatch(item -> item.id().equals(global.id())),
                    "dismissing a notification must remove it immediately");
            NotificationCenter.Notification changed = center.add(
                    11L, "Primary", "warn", "Console warning", "Two warnings", "console:warnings");
            center.markAllReadForServers(Set.of(11L));
            check(center.unreadCountForServers(Set.of(11L)) == 0,
                    "mark all read must settle every visible unread notification");
            check(center.unreadCountForServers(Set.of(22L)) == 1,
                    "mark all read must not affect another server");

            center.clearReadForServers(Set.of(11L));
            List<NotificationCenter.Notification> remaining = center.list(20);
            check(remaining.stream().noneMatch(item -> item.id().equals(first.id()) || item.id().equals(changed.id())),
                    "clear read must remove read notifications for the selected server");
            check(remaining.stream().anyMatch(item -> item.id().equals(other.id()) && !item.read()),
                    "clear read must preserve unread notifications from another server");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testStaffWorkflowSelectionsAndIsolation() throws Exception {
        Path directory = Files.createTempDirectory("neodash-staff-workflow-test");
        try (DatabaseManager database = new DatabaseManager(directory.resolve("staff.db"))) {
            StaffWorkflowManager manager = new StaffWorkflowManager(database);
            Set<String> categories = Set.of("note", "warning", "watchlist", "praise");
            for (String category : categories) {
                manager.addNote(11L, "Admin", "Player", category, "Note " + category);
            }

            Set<String> types = Set.of("ticket", "player_report", "punishment_review", "ban_appeal");
            Set<String> priorities = Set.of("normal", "high", "urgent", "low");
            StaffWorkflowManager.StaffTicket statusTicket = null;
            for (String type : types) {
                for (String priority : priorities) {
                    StaffWorkflowManager.StaffTicket ticket = manager.createTicket(
                            11L, "Admin", type, priority, "Player", type + " " + priority,
                            "Reproducible details", "Moderator");
                    if (statusTicket == null) {
                        statusTicket = ticket;
                    }
                }
            }
            manager.createTicket(22L, "Other", "ticket", "normal", "", "Other server", "Hidden", "");

            check(statusTicket != null, "a status test ticket must be created");
            String statusTicketId = statusTicket.id();
            for (String status : List.of("open", "in_review", "resolved", "denied")) {
                check(manager.updateTicketStatus(11L, statusTicketId, status),
                        "ticket status " + status + " must be accepted");
                check(status.equals(manager.forServer(11L, 100).tickets().stream()
                                .filter(item -> item.id().equals(statusTicketId))
                                .findFirst().orElseThrow().status()),
                        "ticket status " + status + " must persist");
            }
            check(!manager.updateTicketStatus(11L, statusTicketId, "invented"),
                    "an unknown ticket status must be rejected");
            check(!manager.updateTicketStatus(22L, statusTicketId, "open"),
                    "a ticket must not be mutable through a different server id");

            StaffWorkflowManager.StaffTask task = manager.createTask(
                    11L, "Admin", "Moderator", "Check logs", "Before restart", "2026-07-12");
            for (String status : List.of("open", "doing", "done")) {
                check(manager.updateTaskStatus(11L, task.id(), status),
                        "task status " + status + " must be accepted");
                check(status.equals(manager.forServer(11L, 100).tasks().stream()
                                .filter(item -> item.id().equals(task.id()))
                                .findFirst().orElseThrow().status()),
                        "task status " + status + " must persist");
            }
            check(!manager.updateTaskStatus(11L, task.id(), "invented"),
                    "an unknown task status must be rejected");
            manager.addChat(11L, "Admin", "Status update");

            StaffWorkflowManager.ServerWorkflow workflow = manager.forServer(11L, 100);
            check(new HashSet<>(workflow.notes().stream().map(StaffWorkflowManager.StaffNote::category).toList())
                            .equals(categories),
                    "every visible note category must persist unchanged");
            check(new HashSet<>(workflow.tickets().stream().map(StaffWorkflowManager.StaffTicket::type).toList())
                            .equals(types),
                    "every visible ticket type must persist unchanged");
            check(new HashSet<>(workflow.tickets().stream().map(StaffWorkflowManager.StaffTicket::priority).toList())
                            .equals(priorities),
                    "every visible ticket priority must persist unchanged");
            check(workflow.tickets().stream().noneMatch(item -> item.serverId() == 22L),
                    "staff workflow reads must remain isolated per server");
            check(workflow.chat().size() == 1 && "Status update".equals(workflow.chat().get(0).message()),
                    "staff chat must persist for the selected server");
        } finally {
            deleteTree(directory);
        }
    }

    private static void testGraphSnapshotIsValidJson() {
        String serverName = "Graph \"server\"\n" + (char) 1;
        DatabaseManager.ServerRecord server = new DatabaseManager.ServerRecord(
                0L, serverName, "127.0.0.1", ".", "screen", "", 25565,
                null, false, "", null, "", false);
        String json = GraphsPage.snapshotJson(List.of(server));
        JsonArray parsed = JsonParser.parseString(json).getAsJsonArray();
        check(parsed.size() == 1, "graph export must contain every visible server");
        check(serverName.equals(parsed.get(0).getAsJsonObject().get("name").getAsString()),
                "graph JSON must preserve escaped server names");
        check(!json.contains("\n") && json.indexOf((char) 1) < 0,
                "graph JSON must not contain raw control characters");
    }

    private static void testPluginDashboardRoutingAndResponseTypes() throws Exception {
        Method endpoint = AdminWebServer.class.getDeclaredMethod("pluginDashboardSsoEndpoint", String.class);
        endpoint.setAccessible(true);
        check("http://127.0.0.1:8080/sso".equals(endpoint.invoke(null, "http://127.0.0.1:8080")),
                "the local plugin dashboard route must target /sso");
        check("https://panel.example.com/dash/sso".equals(
                        endpoint.invoke(null, "https://panel.example.com/dash/")),
                "an SSL dashboard path must retain its reverse-proxy prefix");
        check("https://panel.example.com/sso".equals(endpoint.invoke(null, "https://panel.example.com/sso")),
                "an existing /sso suffix must not be duplicated");
        check("https://panel.example.com/sso".equals(endpoint.invoke(null, "https://panel.example.com/SSO")),
                "the case-sensitive plugin route must be normalized to lowercase /sso");
        check("http://[::1]:8080/sso".equals(endpoint.invoke(null, "http://[::1]:8080")),
                "IPv6 plugin dashboard routes must remain valid");
        check("".equals(endpoint.invoke(null, "https://panel.example.com/?unsafe=1")),
                "plugin dashboard base URLs with query strings must be rejected");
        check("".equals(endpoint.invoke(null, "file:///tmp/dashboard")),
                "non-HTTP plugin dashboard URLs must be rejected");

        Method contentType = AdminWebServer.class.getDeclaredMethod("inferredResponseContentType", String.class);
        contentType.setAccessible(true);
        check("text/html; charset=utf-8".equals(contentType.invoke(null, "<!doctype html><html></html>")),
                "HTML errors must render as HTML instead of visible source code");
        check("application/json; charset=utf-8".equals(contentType.invoke(null, "{\"ok\":true}")),
                "JSON API responses must retain a JSON MIME type");
        check("text/plain; charset=utf-8".equals(contentType.invoke(null, "server log")),
                "plain response bodies must use a plain-text MIME type");
    }

    private static void checkDownloadRejected(String url, Path target, String message) throws Exception {
        try {
            SafeHttpDownloads.downloadPublicHttpsJar(url, target);
            throw new AssertionError(message);
        } catch (IOException expected) {
            check(!Files.exists(target), "a rejected download must not create its destination");
        }
    }

    private static String readToken(Path tokenFile) throws Exception {
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(tokenFile)) {
            properties.load(input);
        }
        return properties.getProperty("token");
    }

    private static void testEnglishAndSpanishInterfaces() {
        String options = dash.web.I18n.optionsHtml("es-MX");
        check(options.contains("value=\"en\""), "English must be selectable in every dashboard");
        check(options.contains("value=\"es\" selected"), "Spanish locale variants must select Spanish");
        check(options.contains("value=\"zh-tw\"") && options.contains("value=\"auto\""),
                "the picker must offer Traditional Chinese and the browser-language option");
        check("zh-tw".equals(dash.web.I18n.normalize("zh-Hant-HK")) && "pt".equals(dash.web.I18n.normalize("pt_BR"))
                && "en".equals(dash.web.I18n.normalize("xx")), "language codes must normalize to supported codes");
        check("de".equals(dash.web.I18n.fromAcceptLanguage("fr;q=0.4, de-AT,en;q=0.2"))
                && "de".equals(dash.web.I18n.resolve("auto", null, "de-DE,de;q=0.9"))
                && "ja".equals(dash.web.I18n.resolve("auto", "a=b; dash_lang=ja", "de"))
                && "es".equals(dash.web.I18n.resolve("es", "dash_lang=ja", "de")),
                "language must resolve from the saved choice, then the cookie, then Accept-Language");
        String spanish = dash.web.I18n.translatorScript("es");
        check(spanish.contains("window.__dashLang=\"es\"") && spanish.contains(dash.web.I18n.dictionaryPath("es"))
                && spanish.contains(dash.web.I18n.runtimePath()), "a translated page must load the runtime and its dictionary");
        String pack = new String(dash.web.I18n.dictionaryForPath(dash.web.I18n.dictionaryPath("es")), StandardCharsets.UTF_8);
        check(pack.contains("Estado de entrega"), "Spanish must translate notification delivery health");
        check(pack.contains("Propuestas del agente"), "Spanish must translate agentic proposal controls");
        String english = dash.web.I18n.translatorScript("en-GB");
        check(english.contains("window.__dashLang=\"en\"") && !english.contains("/assets/i18n/"),
                "English locale variants must normalize to English and need no dictionary");
        check(dash.web.I18n.runtime().length > 0, "the language runtime must be bundled");
        for (String code : dash.web.I18n.SUPPORTED.keySet()) {
            if ("en".equals(code)) continue;
            String body = new String(dash.web.I18n.dictionaryForPath(dash.web.I18n.dictionaryPath(code)), StandardCharsets.UTF_8);
            check(body.length() > 1000, "language " + code + " must ship a dictionary");
            checkDictionaryPlaceholders(code, body);
        }
    }

    /** Every {0}-style placeholder of a dictionary key must survive in its translation, or the page would show gaps. */
    private static void checkDictionaryPlaceholders(String code, String javascript) {
        int start = javascript.indexOf('{');
        int end = javascript.lastIndexOf('}');
        String json = javascript.substring(start, end + 1);
        java.util.regex.Matcher entry = java.util.regex.Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\":\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        java.util.regex.Pattern ph = java.util.regex.Pattern.compile("\\{\\d\\}");
        int count = 0;
        while (entry.find()) {
            count++;
            java.util.List<String> a = new java.util.ArrayList<>();
            java.util.List<String> b = new java.util.ArrayList<>();
            java.util.regex.Matcher m = ph.matcher(entry.group(1));
            while (m.find()) a.add(m.group());
            m = ph.matcher(entry.group(2));
            while (m.find()) b.add(m.group());
            java.util.Collections.sort(a);
            java.util.Collections.sort(b);
            check(a.equals(b), code + " translation must keep the placeholders of: " + entry.group(1));
            check(!entry.group(2).isBlank(), code + " translation must not be empty for: " + entry.group(1));
        }
        check(count > 50, "language " + code + " must contain translations");
    }

    private static void deleteTree(Path root) throws Exception {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
