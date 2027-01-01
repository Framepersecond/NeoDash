package dash.pumpkin;

import dash.ManualUpdate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** The folder of a Pumpkin server. It has no server jar and no server.properties: everything is in {@code pumpkin.toml}. */
public final class PumpkinServer {
    public static final String TYPE = "PUMPKIN";
    /** First Dash that runs on Pumpkin. */
    public static final String DASH_FROM = "5.5.0";
    /** Test builds carry a Dash that runs on Pumpkin, for as long as no such version is published (see bundle-dash.sh). */
    private static final String BUNDLED_DASH = "/pumpkin/Dash.jar";
    private static final String CONFIG = "pumpkin.toml";
    private static final String JAVA = "networking.java";
    private static final String BEDROCK = "networking.bedrock";
    private static final String MANAGEMENT = "networking.management";
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    private PumpkinServer() {
    }

    public static boolean is(Path root) {
        return root != null && Files.isRegularFile(root.resolve(CONFIG));
    }

    /** Copies the finished files into a new server folder and writes its settings. */
    public static void install(PumpkinBuild.Result build, Path root, int port, int managementPort, int ramMb) throws IOException {
        Path server = root.resolve("pumpkin");
        Files.copy(build.server(), server, StandardCopyOption.REPLACE_EXISTING);
        server.toFile().setExecutable(true, false);
        Path plugins = root.resolve("plugins");
        Path data = plugins.resolve("data").resolve("patchbukkit");
        Files.createDirectories(data);
        Files.copy(build.plugin(), plugins.resolve(PumpkinBuild.library()), StandardCopyOption.REPLACE_EXISTING);
        // counted from plugins/data: plugins go where every other server has them, so all of NeoDash's plugin functions find them
        Files.writeString(data.resolve("patchbukkit.config.toml"), "[plugins]\ndirectory = \"..\"\n\n[jvm]\nmax-heap = \"" + heapMb(ramMb) + "M\"\n",
                StandardCharsets.UTF_8);

        PumpkinToml config = PumpkinToml.parse("");
        // Pumpkin leaves the lines of the plugins out of its own log, so the start script keeps everything it prints
        config.set("logging", "file", "pumpkin.log").set("logging", "color", false);
        config.set("commands", "use_tty", false); // plain lines, as NeoDash types them into the screen session
        config.set(JAVA, "address", "0.0.0.0:" + port);
        config.set(BEDROCK, "enabled", false); // a second open port nobody asked for
        config.set(MANAGEMENT, "enabled", true).set(MANAGEMENT, "address", "127.0.0.1:" + managementPort).set(MANAGEMENT, "secret", secret());
        config.set("telemetry", "enabled", false);
        config.set("update_checker", "enabled", false); // it would tell people to install a version PatchBukkit does not fit
        config.write(root.resolve(CONFIG));
    }

    /** The world lives in the Rust part, so plugins get half of the memory. */
    static int heapMb(int ramMb) {
        return Math.max(512, ramMb / 2);
    }

    /**
     * A plugin that takes Pumpkin down takes Dash down as well, so the script has to help. It leaves a mark before every start and Dash
     * removes it when the server has been up for a minute or stops in order. If the mark is still there, the last start failed, and every
     * jar that Dash has not seen working yet is set aside. Dash shows those and can put them back.
     */
    private static final String GUARD = """
            guard() {
              local good=plugins/Dash/pumpkin-good.txt mark=plugins/Dash/pumpkin-starting jar name
              compgen -G 'plugins/[Dd]ash*.jar' > /dev/null && [ -d plugins/Dash ] || return 0
              if [ -f "$mark" ] && [ -f "$good" ]; then
                for jar in plugins/*.jar; do
                  name="${jar##*/}"
                  case "$name" in [Dd]ash*) continue ;; esac
                  [ -f "$jar" ] || continue
                  grep -Fxq -- "$(wc -c < "$jar" | tr -d ' ') $name" "$good" && continue
                  mkdir -p plugins/set-aside && mv -f -- "$jar" "plugins/set-aside/$name" && echo "[NeoDash] The last start did not succeed, so the new plugin $name was set aside."
                done
              fi
              : > "$mark"
            }
            guard
            """;

    /** Gives the start script of a server from an earlier NeoDash the part above. A script somebody wrote themself stays as it is. */
    public static void refreshStartScript(Path root) {
        try {
            Path script = root.resolve("start.sh");
            if (!is(root) || !Files.isRegularFile(script)) return;
            String text = Files.readString(script, StandardCharsets.UTF_8);
            int at = text.indexOf("mkdir -p logs\n");
            if (at < 0 || text.contains("pumpkin-starting") || !text.contains("\nexec ./pumpkin -Dneodash.server.dir=")) return;
            Files.writeString(script, text.substring(0, at) + GUARD + text.substring(at), StandardCharsets.UTF_8); // keeps the permissions
        } catch (IOException | RuntimeException ignored) {
            // the server starts without it as before
        }
    }

    /** The last start failed for another reason, so the next one leaves the plugins alone. */
    public static void excusePlugins(Path root) {
        try {
            if (is(root)) Files.deleteIfExists(root.resolve("plugins").resolve("Dash").resolve("pumpkin-starting"));
        } catch (IOException ignored) {
            // then they are set aside, and Dash can put them back
        }
    }

    /** Whether the next start sets plugins aside because the last one failed with them. */
    public static boolean blamesPlugins(Path root) {
        Path data = root.resolve("plugins").resolve("Dash");
        if (!is(root) || !Files.isRegularFile(data.resolve("pumpkin-starting")) || !Files.isRegularFile(data.resolve("pumpkin-good.txt"))) return false;
        try (java.util.stream.Stream<Path> files = Files.list(root.resolve("plugins"))) {
            java.util.Set<String> good = new java.util.HashSet<>(Files.readAllLines(data.resolve("pumpkin-good.txt"), StandardCharsets.UTF_8));
            if (!Files.readString(root.resolve("start.sh"), StandardCharsets.UTF_8).contains("pumpkin-starting")) return false;
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".jar") && !name.toLowerCase(java.util.Locale.ROOT).startsWith("dash") && Files.isRegularFile(file)
                        && !good.contains(Files.size(file) + " " + name)) return true;
            }
        } catch (IOException | RuntimeException ex) {
            return false;
        }
        return false;
    }

    public static String startScript(Path root, Path javaHome) {
        String tag = root.toString().replace("\\", "\\\\").replace("\"", "\\\"");
        return "#!/usr/bin/env bash\n"
                + "cd \"$(dirname \"$0\")\"\n"
                + "export JAVA_HOME=\"" + javaHome + "\"\n"
                + GUARD
                + "mkdir -p logs\n[ -f logs/console.log ] && mv logs/console.log logs/console-previous.log\n"
                // The plugins' Java takes over a terminal it finds, and then no command arrives any more: Pumpkin only gets pipes.
                // It ignores the argument, NeoDash finds the process by it.
                + "exec ./pumpkin -Dneodash.server.dir=\"" + tag + "\" < <(exec cat) > >(exec tee logs/console.log) 2>&1\n";
    }

    /** A Pumpkin server that runs without the web panel. */
    public static boolean lacksDash(String folder) {
        try {
            Path root = Path.of(folder);
            if (!is(root)) return false;
            try (java.util.stream.Stream<Path> files = Files.list(root.resolve("plugins"))) {
                return files.map(file -> file.getFileName().toString().toLowerCase(java.util.Locale.ROOT))
                        .noneMatch(name -> name.startsWith("dash") && name.endsWith(".jar"));
            }
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /** The log with everything the server prints. Pumpkin's plugins write a latest.log of their own that misses most of it. */
    public static Path consoleLog(Path root) {
        return root.resolve("logs").resolve(is(root) ? "console.log" : "latest.log");
    }

    /** The port players join on, or {@code fallback}. */
    public static int port(Path root, int fallback) {
        try {
            String address = PumpkinToml.read(root.resolve(CONFIG)).get(JAVA, "address", "");
            return Integer.parseInt(address.substring(address.lastIndexOf(':') + 1));
        } catch (IOException | NumberFormatException ex) {
            return fallback;
        }
    }

    /** Changes the port players join on; the address in front of it stays. */
    public static void setPort(Path root, int port) throws IOException {
        PumpkinToml config = PumpkinToml.read(root.resolve(CONFIG));
        config.set(JAVA, "address", withPort(config.get(JAVA, "address", "0.0.0.0:25565"), port)).write(root.resolve(CONFIG));
    }

    /** A copy of a server gets its own ports and its own password for the management interface. */
    public static void separateCopy(Path root, int port, int managementPort) throws IOException {
        setPort(root, port);
        PumpkinToml config = PumpkinToml.read(root.resolve(CONFIG));
        config.set(MANAGEMENT, "address", withPort(config.get(MANAGEMENT, "address", "127.0.0.1:25585"), managementPort)).set(MANAGEMENT, "secret", secret());
        config.write(root.resolve(CONFIG));
    }

    static String withPort(String address, int port) {
        int colon = address.lastIndexOf(':');
        return (colon < 0 ? address : address.substring(0, colon)) + ":" + port;
    }

    /** Port of the management interface, or -1. */
    public static int managementPort(Path root) {
        try {
            String address = PumpkinToml.read(root.resolve(CONFIG)).get(MANAGEMENT, "address", "");
            return Integer.parseInt(address.substring(address.lastIndexOf(':') + 1));
        } catch (IOException | NumberFormatException ex) {
            return -1;
        }
    }

    /** Version of a Dash jar from its plugin.yml, or "". */
    public static String dashVersion(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (String name : new String[] {"paper-plugin.yml", "plugin.yml"}) {
                ZipEntry entry = zip.getEntry(name);
                if (entry == null) continue;
                Matcher m = Pattern.compile("(?m)^version:\\s*['\"]?([0-9][0-9.]*)").matcher(new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
                if (m.find()) return m.group(1);
            }
        } catch (IOException ex) {
            return "";
        }
        return "";
    }

    /** Older versions of Dash start on Pumpkin, but most of them does not work there. */
    public static boolean dashRuns(String version) {
        return version != null && !version.isBlank() && ManualUpdate.compare(version.replaceFirst("^[vV]", ""), DASH_FROM) >= 0;
    }

    public static boolean bundlesDash() {
        return PumpkinServer.class.getResource(BUNDLED_DASH) != null;
    }

    /** Copies the Dash that is packed into this NeoDash. False when there is none. */
    public static boolean copyBundledDash(Path target) throws IOException {
        try (InputStream in = PumpkinServer.class.getResourceAsStream(BUNDLED_DASH)) {
            if (in == null) return false;
            Files.createDirectories(target.getParent());
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
    }

    /** Where Dash for a Pumpkin server comes from: what the admin chose, then the official release, then the packed one. */
    public static String dashSource(boolean inLibrary, boolean released, boolean bundled) {
        return inLibrary ? "library" : released ? "github" : bundled ? "bundled" : "";
    }

    private static String secret() {
        SecureRandom random = new SecureRandom();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 40; i++) out.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        return out.toString();
    }
}
