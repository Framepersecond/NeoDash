package dash.pumpkin;

import dash.NativeMetricsCollector;
import dash.process.ScreenRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Pumpkin has no server jar, no server.properties and its own console: what NeoDash does differently for it. */
public final class PumpkinTest {
    private PumpkinTest() {
    }

    /** Runs the real start script with a pretended Pumpkin. */
    private static void startGuard(Path dir) throws Exception {
        Path plugins = Files.createDirectories(dir.resolve("plugins"));
        Path data = Files.createDirectories(plugins.resolve("Dash"));
        Files.writeString(dir.resolve("pumpkin.toml"), "");
        Path server = Files.writeString(dir.resolve("pumpkin"), "#!/bin/sh\necho started\n");
        check(server.toFile().setExecutable(true), "executable");
        String script = PumpkinServer.startScript(dir, Path.of("/opt/java"));
        Path file = Files.writeString(dir.resolve("start.sh"), script);
        for (String jar : java.util.List.of("Dash-5.5.0.jar", "old one.jar", "new one.jar")) Files.writeString(plugins.resolve(jar), jar);
        start(dir);
        Path mark = data.resolve("pumpkin-starting");
        check(Files.exists(mark) && Files.readString(dir.resolve("logs/console.log")).contains("started"), "the start is marked");
        start(dir);
        check(!Files.exists(plugins.resolve("set-aside")) && !PumpkinServer.blamesPlugins(dir), "without a list of good jars nothing is moved");
        Files.writeString(data.resolve("pumpkin-good.txt"), "11 old one.jar\n");
        Files.delete(mark);
        check(!PumpkinServer.blamesPlugins(dir), "the last start was fine");
        start(dir);
        check(Files.exists(plugins.resolve("new one.jar")) && PumpkinServer.blamesPlugins(dir), "a new plugin gets its chance");
        PumpkinServer.excusePlugins(dir);
        check(!Files.exists(mark), "another reason was found");
        start(dir);
        start(dir);
        check(Files.exists(plugins.resolve("set-aside/new one.jar")) && !Files.exists(plugins.resolve("new one.jar")), "it is set aside after a failed start");
        check(Files.exists(plugins.resolve("old one.jar")) && Files.exists(plugins.resolve("Dash-5.5.0.jar")) && !PumpkinServer.blamesPlugins(dir), "good plugins and Dash stay");
        Files.delete(plugins.resolve("Dash-5.5.0.jar"));
        Files.writeString(plugins.resolve("third.jar"), "x");
        start(dir);
        check(Files.exists(plugins.resolve("third.jar")), "without Dash nobody removes the mark, so nothing is moved");

        String old = script.substring(0, script.indexOf("guard() {")) + script.substring(script.indexOf("mkdir -p logs\n"));
        Files.writeString(file, old);
        PumpkinServer.refreshStartScript(dir);
        check(Files.readString(file).equals(script), "the script of an earlier NeoDash is completed");
        Files.writeString(file, "#!/bin/sh\nmkdir -p logs\n./pumpkin\n");
        PumpkinServer.refreshStartScript(dir);
        check(Files.readString(file).equals("#!/bin/sh\nmkdir -p logs\n./pumpkin\n"), "a script of the user stays");
    }

    private static void start(Path dir) throws Exception {
        Process p = new ProcessBuilder("bash", dir.resolve("start.sh").toString()).redirectErrorStream(true).start();
        p.getOutputStream().close();
        p.getInputStream().readAllBytes();
        check(p.waitFor() == 0, "the script runs");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("PumpkinTest: " + what);
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("neodash-pumpkin");
        try {
            Files.createDirectories(root.resolve("built"));
            Path server = Files.writeString(root.resolve("built/pumpkin"), "server");
            Path plugin = Files.writeString(root.resolve("built").resolve(PumpkinBuild.library()), "plugin");
            Path dir = Files.createDirectories(root.resolve("my server"));
            check(!PumpkinServer.is(dir), "an empty folder is no Pumpkin server");
            PumpkinServer.install(new PumpkinBuild.Result(server, plugin), dir, 25570, 25590, 4096);
            check(PumpkinServer.is(dir), "installed");
            check(Files.isExecutable(dir.resolve("pumpkin")), "the server can be started");
            check(PumpkinServer.port(dir, 1) == 25570 && PumpkinServer.managementPort(dir) == 25590, "ports");
            PumpkinToml toml = PumpkinToml.read(dir.resolve("pumpkin.toml"));
            String secret = toml.get("networking.management", "secret", "");
            check(secret.length() == 40, "random secret");
            check(toml.get("networking.management", "address", "").startsWith("127.0.0.1:"), "the management interface is only reachable from this machine");
            check(!toml.getBoolean("telemetry", "enabled", true) && !toml.getBoolean("commands", "use_tty", true), "no telemetry, plain console");
            check(Files.readString(dir.resolve("plugins/data/patchbukkit/patchbukkit.config.toml")).contains("max-heap = \"2048M\""), "memory of the plugins");
            check(PumpkinServer.consoleLog(dir).endsWith("logs/console.log") && PumpkinServer.consoleLog(root).endsWith("logs/latest.log"), "log with everything");
            Files.createDirectories(dir.resolve("plugins"));
            Files.deleteIfExists(dir.resolve("plugins/Dash.jar"));
            check(PumpkinServer.lacksDash(dir.toString()), "a server without the panel is recognised");
            Files.writeString(dir.resolve("plugins/dash-5.5.0.jar"), "");
            check(!PumpkinServer.lacksDash(dir.toString()) && !PumpkinServer.lacksDash(root.toString()), "the panel is there, or it is not Pumpkin");
            Files.delete(dir.resolve("plugins/dash-5.5.0.jar"));
            check(ScreenRunner.stopCommandFor(dir).equals("stop"), "plain stop although there is a plugins folder");

            PumpkinServer.setPort(dir, 25571);
            check(PumpkinServer.port(dir, 1) == 25571 && PumpkinServer.managementPort(dir) == 25590, "only the game port changes");
            PumpkinServer.separateCopy(dir, 25572, 25591);
            check(PumpkinServer.port(dir, 1) == 25572 && PumpkinServer.managementPort(dir) == 25591, "ports of a copy");
            check(!PumpkinToml.read(dir.resolve("pumpkin.toml")).get("networking.management", "secret", "").equals(secret), "a copy has its own secret");

            String script = PumpkinServer.startScript(dir, Path.of("/opt/java 25"));
            check(script.contains("export JAVA_HOME=\"/opt/java 25\"\n") && script.contains("exec ./pumpkin -Dneodash.server.dir=\"" + dir + "\""), "start script");
            startGuard(root.resolve("guarded server"));
            check(NativeMetricsCollector.findPidByDirectory(dir.toString()).isEmpty(), "not running");

            check(PumpkinServer.dashRuns("5.5.0") && PumpkinServer.dashRuns("v5.10.1") && !PumpkinServer.dashRuns("5.4.0") && !PumpkinServer.dashRuns(""), "Dash versions");
            Path jar = root.resolve("Dash.jar");
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
                zip.putNextEntry(new ZipEntry("plugin.yml"));
                zip.write("name: Dash\nversion: '5.5.0'\napi-version: '1.21'\n".getBytes());
            }
            check(PumpkinServer.dashVersion(jar).equals("5.5.0"), "version of a jar");
            check(PumpkinServer.dashVersion(server).isEmpty(), "not a jar");
            check(PumpkinServer.dashSource(true, true, true).equals("library") && PumpkinServer.dashSource(false, true, true).equals("github")
                    && PumpkinServer.dashSource(false, false, true).equals("bundled") && PumpkinServer.dashSource(false, false, false).isEmpty(), "where Dash comes from");
            Path packed = root.resolve("packed/Dash.jar");
            check(PumpkinServer.copyBundledDash(packed) == PumpkinServer.bundlesDash() && Files.exists(packed) == PumpkinServer.bundlesDash(), "packed Dash");

            check(PumpkinBuild.jobs(8, 32_768) == 7 && PumpkinBuild.jobs(8, 4096) == 2 && PumpkinBuild.jobs(1, 4096) == 1 && PumpkinBuild.jobs(4, -1) == 2, "compiler processes");
            String joined = PumpkinBuild.joinRoot("[workspace]\nmembers = [\n    \"a\",\n]\n[profile.release]\nlto = true\nstrip = \"debuginfo\"\ncodegen-units = 1\n");
            check(joined.contains("members = [\"pb/rust\",\n    \"a\"") && joined.contains("lto = false"), "workspace");
            check(PumpkinBuild.joinPlugin("pumpkin = { git = \"https://github.com/Pumpkin-MC/Pumpkin.git\", tag = \"0.2.2+26.3-26.60\", package = \"pumpkin-core\" }\n[lib]\n\n[profile.dev]\ndebug = false\n\n[features]\n")
                    .equals("pumpkin = { path = \"../../crates/pumpkin-core\", package = \"pumpkin-core\" }\n[lib]\n\n[features]\n"), "crates of the same workspace");
            boolean refused = false;
            try {
                PumpkinBuild.joinRoot("[workspace]\n");
            } catch (java.io.IOException ex) {
                refused = true;
            }
            check(refused, "unknown sources are refused");
            check(PumpkinTest.class.getResource("/pumpkin/Cargo.lock") != null, "list of dependencies");
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println("PumpkinTest: all checks passed");
    }
}
