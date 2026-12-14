package dash.security;

import dash.clone.ServerClone;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/** Feature 8 "Clone server": port selection, exclude list, secret regeneration, path guard, disk check and the copy. */
final class ServerCloneTest {

    private ServerCloneTest() {
    }

    static void run() throws Exception {
        ports();
        excludes();
        secrets();
        pathGuard();
        disk();
        copyAndRewrite();
        System.out.println("ServerCloneTest: all checks passed");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("ServerCloneTest: " + what);
    }

    private static void ports() {
        check(ServerClone.pickFreePort(25566, Set.of(), p -> true) == 25566, "preferred port when free");
        check(ServerClone.pickFreePort(25566, Set.of(25566, 25567), p -> true) == 25568, "skips ports of registered servers");
        check(ServerClone.pickFreePort(25566, Set.of(), p -> p != 25566) == 25567, "skips ports something listens on");
        check(ServerClone.pickFreePort(65535, Set.of(65535), p -> true) == 1024, "wraps to 1024 after 65535");
        check(ServerClone.pickFreePort(80, Set.of(), p -> true) == 25565, "privileged preferred port falls back to 25565");
        check(ServerClone.pickFreePort(30000, Set.of(), p -> false) == -1, "-1 when nothing is free");
    }

    private static void excludes() {
        Set<String> worlds = Set.of("world", "world_nether", "world_the_end", "lobby");
        check(ServerClone.excluded(Path.of("logs", "latest.log"), true, worlds), "logs never copied");
        check(ServerClone.excluded(Path.of("crash-reports"), true, worlds), "crash reports never copied");
        check(ServerClone.excluded(Path.of("CACHE", "x.jar"), true, worlds), "cache never copied (case-insensitive)");
        check(ServerClone.excluded(Path.of("plugins", "Foo", "session.lock"), true, worlds), "lock files never copied");
        check(!ServerClone.excluded(Path.of("world", "level.dat"), true, worlds), "worlds copied when asked");
        check(ServerClone.excluded(Path.of("world_nether", "level.dat"), false, worlds), "nether left out without worlds");
        check(ServerClone.excluded(Path.of("lobby"), false, worlds), "extra level.dat folder left out without worlds");
        check(!ServerClone.excluded(Path.of("plugins", "logs", "a.txt"), false, worlds), "only top-level logs folder excluded");
        check(!ServerClone.excluded(Path.of("server.properties"), false, worlds), "config copied");
    }

    private static void secrets() {
        String a = ServerClone.newSecret(), b = ServerClone.newSecret();
        check(a.length() == 32 && a.matches("[A-Za-z0-9_-]+"), "secret is 32 URL-safe characters");
        check(!a.equals(b), "every clone gets a different secret");
    }

    private static void pathGuard() throws Exception {
        Path root = Files.createTempDirectory("clone-root");
        try {
            Path src = Files.createDirectories(root.resolve("survival"));
            Path outside = Files.createTempDirectory("clone-outside");
            try {
                check(ServerClone.targetProblem(src, root.resolve("survival-copy"), root, true) == null, "new folder inside root allowed");
                check(ServerClone.targetProblem(src, src, root, false) != null, "existing folder refused");
                check(ServerClone.targetProblem(src, src.resolve("sub"), root, false) != null, "copy inside the source refused");
                check(ServerClone.targetProblem(src, outside.resolve("x"), root, true) != null, "outside the root refused for non-main-admins");
                check(ServerClone.targetProblem(src, outside.resolve("x"), root, false) == null, "Main-Admin may use any new folder");
                check(ServerClone.targetProblem(src, root, root, true) != null, "the root itself refused");
                check(ServerClone.targetProblem(src, Path.of(root + "/a/../../evil"), root, true) != null, "dot-dot refused");
                check(ServerClone.targetProblem(src, root.resolve("deep/nested/copy"), root, true) == null, "nested new folder inside root allowed");
            } finally {
                ServerClone.deleteTree(outside);
            }
        } finally {
            ServerClone.deleteTree(root);
        }
    }

    private static void disk() {
        check(ServerClone.diskProblem(1000, 1100) == null, "exactly size*1.1 is enough");
        check(ServerClone.diskProblem(1000, 1099) != null, "less than size*1.1 refused");
        check(ServerClone.diskProblem(1000, -1) == null, "unknown free space does not block");
    }

    private static void copyAndRewrite() throws Exception {
        Path root = Files.createTempDirectory("clone-copy");
        Path outside = Files.createTempDirectory("clone-secret");
        try {
            Path src = Files.createDirectories(root.resolve("src"));
            Files.writeString(src.resolve("server.properties"), "level-name=world\nserver-port=25565\nquery.port=25565\nenable-rcon=true\nrcon.port=25575\n");
            Files.createDirectories(src.resolve("world"));
            Files.writeString(src.resolve("world/level.dat"), "w");
            Files.createDirectories(src.resolve("logs"));
            Files.writeString(src.resolve("logs/latest.log"), "log");
            Files.createDirectories(src.resolve("plugins/Dash"));
            String cfg = "port: 8081\nbridge:\n  enabled: true\n  secret: \"old-secret\"\nupdater:\n  github-repo: x\n";
            Files.writeString(src.resolve("plugins/Dash/config.yml"), cfg);
            Files.writeString(src.resolve("user_jvm_args.txt"), "-Xmx4G\n-Dneodash.server.dir=\"" + src.toAbsolutePath().normalize() + "\"\n");
            Files.writeString(outside.resolve("secret.txt"), "host secret");
            boolean linked;
            try {
                Files.createSymbolicLink(src.resolve("escape"), outside);
                Files.createSymbolicLink(src.resolve("escape-file"), outside.resolve("secret.txt"));
                linked = true;
            } catch (Exception unsupported) {
                linked = false; // Windows without the symlink privilege
            }

            long[] withWorlds = ServerClone.measure(src, true);
            long[] without = ServerClone.measure(src, false);
            check(withWorlds[1] == without[1] + 1, "measure leaves out the world file when asked");

            Path dst = root.resolve("dst");
            ServerClone.CopyResult r = ServerClone.copy(src, dst, false, null);
            check(Files.isRegularFile(dst.resolve("server.properties")), "config copied");
            check(!Files.exists(dst.resolve("logs")), "logs not copied");
            check(!Files.exists(dst.resolve("world")), "world not copied without worlds");
            if (linked) {
                check(!Files.exists(dst.resolve("escape")) && !Files.exists(dst.resolve("escape-file")), "links out of the source not followed");
                check(r.skippedLinks() == 2, "links out of the source counted as skipped");
            }
            check(r.files() == without[1], "copy count matches measure");

            check(ServerClone.rewriteServerProperties(dst.resolve("server.properties"), 25565, 25570, 25576), "properties rewritten");
            String props = Files.readString(dst.resolve("server.properties"));
            check(props.contains("server-port=25570") && props.contains("query.port=25570") && props.contains("rcon.port=25576"), "new ports in server.properties");

            String secret = ServerClone.newSecret();
            check(ServerClone.rewriteBridgeConfig(dst.resolve("plugins/Dash/config.yml"), 8091, secret), "bridge config rewritten");
            String newCfg = Files.readString(dst.resolve("plugins/Dash/config.yml"), StandardCharsets.UTF_8);
            check(newCfg.contains("port: 8091") && newCfg.contains("secret: \"" + secret + "\"") && !newCfg.contains("old-secret"), "new port and secret in the copy");
            check(newCfg.contains("github-repo: x") && newCfg.contains("enabled: true"), "other keys kept");
            check(Files.readString(src.resolve("plugins/Dash/config.yml")).equals(cfg), "source config untouched");

            Path bare = dst.resolve("bare.yml");
            Files.writeString(bare, "port: 8080\n");
            ServerClone.rewriteBridgeConfig(bare, 8092, secret);
            String bareCfg = Files.readString(bare);
            check(bareCfg.contains("port: 8092") && bareCfg.contains("bridge:") && bareCfg.contains("secret: \"" + secret + "\""), "missing secret added");

            check(ServerClone.rewriteLauncherPaths(dst, src, dst) == 1, "launcher path rewritten");
            check(Files.readString(dst.resolve("user_jvm_args.txt")).contains(dst.toAbsolutePath().normalize().toString()), "clone points at its own folder");

            Path dst2 = root.resolve("dst2");
            ServerClone.copy(src, dst2, true, null);
            check(Files.isRegularFile(dst2.resolve("world/level.dat")), "world copied when asked");
        } finally {
            ServerClone.deleteTree(root);
            ServerClone.deleteTree(outside);
        }
    }
}
