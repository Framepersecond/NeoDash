package dash.security;

import dash.api.ApiKeyStore;
import dash.api.ApiScope;
import dash.feature.FeatureHost;
import dash.feature.FeatureModule;
import dash.feature.FeatureRequest;
import dash.feature.FeatureResponse;
import dash.rotation.FleetRotation;
import dash.rotation.FleetRotationBackend;
import dash.rotation.FleetRotationModule;
import dash.rotation.SecretTools;
import dash.rotation.WebhookStore;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Wave 2 / H4 for NeoDash: the per-server bridge secret rotation state machine and the rotation page. */
final class FleetRotationTest {
    private static final String OLD = "OldSecretOldSecretOldSecretOldSecret_12345";
    private static final String HOOK = "https://discord.com/api/webhooks/123456789012345678/AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd";
    private static final String HOOK2 = "https://discord.com/api/webhooks/987654321098765432/ZyXwVuTsRqPoNmLkJiHgFeDcBa9876543210_-wxyz";

    private FleetRotationTest() {
    }

    static void run() throws Exception {
        machine();
        module();
        System.out.println("FleetRotationTest: all checks passed");
    }

    /** NeoDash and the server: one secret each; the fake can fail writes and tests on demand. */
    private static final class FakeBackend implements FleetRotationBackend {
        String neodash = OLD;
        String server = OLD;
        boolean online = true;
        boolean rotatable = true;
        boolean failWrite;
        boolean failWriteOnRollback;
        boolean serverRejects;
        int writes;

        @Override
        public List<ServerRow> servers() {
            return List.of(server(1));
        }

        @Override
        public ServerRow server(long id) {
            if (id != 1) {
                return null;
            }
            return new ServerRow(1, "Survival", !neodash.isEmpty(), SecretTools.fingerprint(neodash), rotatable, rotatable ? "" : "remote");
        }

        @Override
        public String currentSecret(long id) {
            return neodash;
        }

        @Override
        public Applied apply(long id, String next) {
            writes++;
            boolean rollback = next.equals(OLD);
            if (failWrite && !rollback || failWriteOnRollback && rollback) {
                return Applied.failed("write refused");
            }
            neodash = next;
            server = next;
            return new Applied(true, online ? "live" : "offline", "");
        }

        @Override
        public Probe probe(long id) {
            if (!online) {
                return neodash.equals(server) ? Probe.OFFLINE_AGREE : Probe.OFFLINE_DIFFER;
            }
            if (serverRejects && !neodash.equals(OLD)) {
                return Probe.REJECTED;
            }
            return neodash.equals(server) ? Probe.OK : Probe.REJECTED;
        }
    }

    private static void machine() {
        FakeBackend b = new FakeBackend();
        FleetRotation.Outcome out = new FleetRotation(b, SecretTools::newSecret, null).rotate(1);
        check(out.success() && out.changed() && !b.neodash.equals(OLD) && b.neodash.equals(b.server), "rotation: both sides new and equal");
        check(out.steps().stream().allMatch(FleetRotation.Step::ok) && out.steps().size() == 3, "three green steps");
        check(!out.oldFingerprint().equals(out.newFingerprint()) && out.oldFingerprint().length() == 16, "fingerprints differ, 16 hex");
        final String newSecret = b.neodash;
        check(out.steps().stream().noneMatch(s -> s.detail().contains(newSecret) || s.name().contains(OLD) || s.detail().contains(OLD))
                && !out.headline().contains(newSecret), "report holds no secret");

        // offline server: the secrets agree in config and record, reported as such
        b = new FakeBackend();
        b.online = false;
        out = new FleetRotation(b, SecretTools::newSecret, null).rotate(1);
        check(out.success() && out.headline().contains("stopped"), "offline rotation succeeds with a note");

        // failed test -> rolled back and verified
        b = new FakeBackend();
        out = new FleetRotation(b, SecretTools::newSecret, () -> true).rotate(1);
        check(!out.success() && out.rolledBack() && !out.changed() && b.neodash.equals(OLD) && b.server.equals(OLD), "forced test failure rolls back to the old secret");
        check(out.headline().contains("old secret was put back"), "headline says rolled back");

        // write refused: nothing changed
        b = new FakeBackend();
        b.failWrite = true;
        out = new FleetRotation(b, SecretTools::newSecret, null).rotate(1);
        check(!out.success() && !out.changed() && b.neodash.equals(OLD) && b.writes == 1, "refused write changes nothing");

        // rollback itself fails: reported as not finished, changed
        b = new FakeBackend();
        b.failWriteOnRollback = true;
        out = new FleetRotation(b, SecretTools::newSecret, () -> true).rotate(1);
        check(!out.success() && !out.rolledBack() && out.changed() && out.headline().contains("rollback did not work"), "failed rollback is reported");

        // rotatable false, unknown server, bad current secret, bad generator
        b = new FakeBackend();
        b.rotatable = false;
        out = new FleetRotation(b, SecretTools::newSecret, null).rotate(1);
        check(!out.success() && b.writes == 0 && out.headline().equals("remote"), "not rotatable: nothing written");
        check(!new FleetRotation(new FakeBackend(), SecretTools::newSecret, null).rotate(7).success(), "unknown server");
        b = new FakeBackend();
        b.neodash = "short";
        check(!new FleetRotation(b, SecretTools::newSecret, null).rotate(1).success() && b.writes == 0, "invalid current secret");
        b = new FakeBackend();
        check(!new FleetRotation(b, () -> "bad", null).rotate(1).success() && b.writes == 0, "invalid generated secret");
        check(!new FleetRotation(b, () -> OLD, null).rotate(1).success() && b.writes == 0, "same secret refused");
        check(SecretTools.fingerprint("abc").equals("ba7816bf8f01cfea"), "fingerprint vector");
    }

    private static void module() throws Exception {
        Path dir = Files.createTempDirectory("neodash-rotation-test");
        FakeHooks hooks = new FakeHooks();
        try {
            Map<String, Object> config = new LinkedHashMap<>();
            List<String> audit = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            FeatureHost host = host(dir, config, audit, notes);
            FakeBackend backend = new FakeBackend();
            FleetRotationBackend.Holder.install(backend);
            List<String> sent = new ArrayList<>();
            boolean[] webhookOk = {true};
            WebhookStore.Sender sender = (url, json, base) -> {
                sent.add(url + "|" + base);
                if (!webhookOk[0]) {
                    throw new java.io.IOException("down");
                }
                return 204;
            };
            AtomicLong clock = new AtomicLong(System.currentTimeMillis());
            ApiKeyStore tokens = ApiKeyStore.forFile(dir.resolve("api-tokens.txt"));
            tokens.issueToken(new ApiKeyStore.TokenRequest("root", "Old script", Set.of(ApiScope.READ_STATUS), 365, List.of(), 0));
            FleetRotationModule module = new FleetRotationModule(sender, clock::get);
            module.onEnable(host);
            hooks.list.add(new WebhookStore.Hook(HOOK, List.of("audit", "security")));
            WebhookStore.Holder.install(hooks);

            check(module.navItems().size() == 1 && module.navItems().get(0).path().equals("/secret-rotation"), "nav entry");
            check(module.routes().stream().allMatch(FeatureModule.Route::mainAdminOnly), "every route is main-admin-only");
            check(module.routes().stream().allMatch(r -> r.permission().equals("dash.web.settings.write")), "permission");

            String html = call(module, "GET", "/secret-rotation", Map.of(), Map.of()).body();
            check(html.contains("Survival") && html.contains(SecretTools.fingerprint(OLD)) && html.contains("Rotate"), "page lists the server with its fingerprint");
            check(!html.contains(OLD) && !html.contains("AbCdEfGhIjKl"), "page shows no secret and no webhook token");
            check(html.contains("webhooks/123456") && html.contains("audit, security"), "masked webhook with events");
            clock.addAndGet(100L * 86_400_000L);
            html = call(module, "GET", "/secret-rotation", Map.of(), Map.of()).body();
            check(html.contains("Old script") && html.contains("Rotation recommended") && html.contains("/api-access"), "token older than 90 days is flagged");
            clock.addAndGet(-100L * 86_400_000L);

            FeatureResponse r = call(module, "POST", "/secret-rotation/bridge-check", Map.of(), Map.of("server_id", "1"));
            check(r.body().contains("m=check_ok") && !r.body().contains("e=1"), "check ok");
            backend.server = "OtherOtherOtherOtherOtherOtherOther1";
            r = call(module, "POST", "/secret-rotation/bridge-check", Map.of(), Map.of("server_id", "1"));
            check(r.body().contains("m=check_rejected") && r.body().contains("e=1"), "check rejected");
            backend.server = OLD;
            check(call(module, "POST", "/secret-rotation/bridge-check", Map.of(), Map.of("server_id", "9")).body().contains("m=unknown"), "unknown server on check");
            check(audit.stream().anyMatch(s -> s.startsWith("BRIDGE_CONNECTION_CHECKED|")), "check audited");

            r = call(module, "POST", "/secret-rotation/bridge-rotate", Map.of(), Map.of("server_id", "1", "confirm", "rotate"));
            check(r.body().contains("m=confirm") && backend.writes == 0, "wrong confirmation does nothing");
            config.put(FleetRotationModule.KEY_TEST_FAIL, true);
            r = call(module, "POST", "/secret-rotation/bridge-rotate", Map.of(), Map.of("server_id", "1", "confirm", "ROTATE"));
            check(r.status() == 200 && r.body().contains("old secret was put back") && backend.neodash.equals(OLD) && backend.server.equals(OLD), "rollback through the page");
            config.remove(FleetRotationModule.KEY_TEST_FAIL);
            check(audit.stream().anyMatch(s -> s.startsWith("BRIDGE_ROTATION_ROLLED_BACK|")) && audit.stream().anyMatch(s -> s.startsWith("BRIDGE_ROTATION_STARTED|")), "rollback audited");
            r = call(module, "POST", "/secret-rotation/bridge-rotate", Map.of(), Map.of("server_id", "1", "confirm", "ROTATE"));
            String fresh = backend.neodash;
            check(r.status() == 200 && !fresh.equals(OLD) && fresh.equals(backend.server) && r.body().contains("connection works"), "rotation through the page");
            check(!r.body().contains(fresh) && !r.body().contains(OLD), "the page never shows a secret");
            check(audit.stream().anyMatch(s -> s.startsWith("BRIDGE_ROTATION_DONE|")), "success audited");
            check(audit.stream().noneMatch(s -> s.contains(fresh) || s.contains(OLD)) && notes.stream().noneMatch(s -> s.contains(fresh) || s.contains(OLD)),
                    "audit and notifications hold no secret");
            check(call(module, "POST", "/secret-rotation/bridge-rotate", Map.of(), Map.of("server_id", "9", "confirm", "ROTATE")).body().contains("m=unknown"), "unknown server on rotate");

            int refused = 0;
            for (int i = 0; i < 14; i++) {
                if (call(module, "POST", "/secret-rotation/bridge-check", Map.of(), Map.of("server_id", "1")).body().contains("m=rate")) {
                    refused++;
                }
            }
            check(refused >= 3, "the wizard is rate limited");
            clock.addAndGet(11 * 60_000L);
            check(!call(module, "POST", "/secret-rotation/bridge-check", Map.of(), Map.of("server_id", "1")).body().contains("m=rate"), "the limit is a window");

            check(call(module, "POST", "/secret-rotation/webhook", Map.of(), Map.of("index", "0", "new_url", "https://evil.example/api/webhooks/1/2", "mode", "save"))
                    .body().contains("m=whinvalid") && sent.isEmpty() && hooks.list.get(0).url().equals(HOOK), "invalid URL rejected before anything is sent");
            r = call(module, "POST", "/secret-rotation/webhook", Map.of(), Map.of("index", "0", "new_url", HOOK2, "mode", "test"));
            check(r.body().contains("m=whtestok") && hooks.list.get(0).url().equals(HOOK) && sent.size() == 1, "test only does not save");
            webhookOk[0] = false;
            r = call(module, "POST", "/secret-rotation/webhook", Map.of(), Map.of("index", "0", "new_url", HOOK2, "mode", "save"));
            check(r.body().contains("m=whnotsaved") && hooks.list.get(0).url().equals(HOOK), "failed test: not saved");
            r = call(module, "POST", "/secret-rotation/webhook", Map.of(), Map.of("index", "0", "new_url", HOOK2, "mode", "save", "override", "1"));
            check(r.body().contains("m=whsavedoverride") && hooks.list.get(0).url().equals(HOOK2) && hooks.list.get(0).events().equals(List.of("audit", "security")), "override saves and keeps the events");
            webhookOk[0] = true;
            r = call(module, "POST", "/secret-rotation/webhook", Map.of(), Map.of("index", "0", "new_url", HOOK, "mode", "save"));
            check(r.body().contains("m=whsaved") && hooks.list.get(0).url().equals(HOOK), "successful test saves");
            check(audit.stream().noneMatch(s -> s.contains("AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd") || s.contains("ZyXwVuTsRqPoNmLkJiHgFeDcBa9876543210_-wxyz")),
                    "audit never contains a webhook token");
            WebhookStore.Holder.uninstall(hooks);
            check(call(module, "POST", "/secret-rotation/webhook", Map.of(), Map.of("index", "0", "new_url", HOOK2, "mode", "save")).body().contains("m=whunavailable"), "no store: unavailable");
            FleetRotationBackend.Holder.uninstall(backend);
            check(call(module, "GET", "/secret-rotation", Map.of(), Map.of()).body().contains("No servers"), "page without backend");
        } finally {
            WebhookStore.Holder.uninstall(hooks);
            try (var walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static final class FakeHooks implements WebhookStore {
        final List<Hook> list = new ArrayList<>();

        @Override
        public List<Hook> list() {
            return new ArrayList<>(list);
        }

        @Override
        public boolean replaceUrl(int index, String newUrl) {
            if (index < 0 || index >= list.size()) {
                return false;
            }
            list.set(index, new Hook(newUrl, list.get(index).events()));
            return true;
        }
    }

    private static FeatureHost host(Path dir, Map<String, Object> config, List<String> audit, List<String> notes) {
        return (FeatureHost) Proxy.newProxyInstance(FleetRotationTest.class.getClassLoader(), new Class<?>[] {FeatureHost.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "configString" -> {
                    Object v = config.get((String) args[0]);
                    return v == null ? args[1] : String.valueOf(v);
                }
                case "configBoolean" -> {
                    Object v = config.get((String) args[0]);
                    return v == null ? args[1] : Boolean.valueOf(String.valueOf(v));
                }
                case "configSet" -> {
                    config.put((String) args[0], args[1]);
                    return null;
                }
                case "dataDir" -> {
                    return dir;
                }
                case "audit" -> {
                    audit.add(args[0] + "|" + args[1] + "|" + args[2]);
                    return null;
                }
                case "notifyStaff" -> {
                    notes.add(args[0] + "|" + args[1]);
                    return null;
                }
                case "isMainAdmin" -> {
                    return "root".equalsIgnoreCase(String.valueOf(args[0]));
                }
                default -> {
                }
            }
            Class<?> type = method.getReturnType();
            if (type == boolean.class) {
                return false;
            }
            if (type == int.class || type == long.class) {
                return 0;
            }
            return null;
        });
    }

    private static FeatureResponse call(FleetRotationModule m, String method, String path, Map<String, String> query, Map<String, String> form) throws Exception {
        FeatureRequest request = new FeatureRequest(method, path, query, form, "", Map.of(), "root", "198.51.100.1", true, null, "");
        for (FeatureModule.Route route : m.routes()) {
            if (route.path().equals(path) && route.methods().contains(method)) {
                return route.handler().handle(request);
            }
        }
        throw new AssertionError("no route " + method + " " + path);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("FleetRotationTest: " + message);
        }
    }
}
