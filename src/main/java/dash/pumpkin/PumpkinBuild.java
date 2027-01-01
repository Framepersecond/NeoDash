package dash.pumpkin;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiles Pumpkin (a Minecraft server written in Rust) and PatchBukkit (runs Paper plugins on it) on this machine.
 *
 * <p>The published binaries of the two do not fit together, a plugin has to come out of the same compiler run as the server.
 * So both are built from fixed commits, with a fixed Rust version and a fixed list of dependencies (all with checksums).
 * Rust and every download live in the work folder, which is deleted afterwards: nothing is installed on the machine. The two
 * finished files are kept and used for every further server.
 */
public final class PumpkinBuild {
    public static final String MINECRAFT = "26.3";
    public static final int JAVA = 25;
    /** Free disk space the first build needs, in GB. */
    public static final int DISK_GB = 8;
    private static final int MEMORY_MB = 5500; // measured: the Java part takes 3.2 GB, the compiler up to 4 GB
    private static final String RUST = "1.101.0";
    private static final String RUSTUP = "1.29.4";
    /** Folder name of the finished files: a new value builds again. */
    private static final String VERSION = "0.2.2-" + MINECRAFT + "-1";
    private static final String PUMPKIN_REPO = "https://github.com/Pumpkin-MC/Pumpkin.git";
    private static final String PUMPKIN_COMMIT = "eda69440e6369c5f8a05c3f69fc809c40dab93a6";
    private static final String BUKKIT_REPO = "https://github.com/Pumpkin-MC/PatchBukkit.git";
    private static final String BUKKIT_COMMIT = "d6b55cfcb4ffbaa0edd3ca06e895aead71ce9c78";
    /** Official SHA-256 of the Rust installer for every system the build supports. */
    private static final Map<String, String> RUSTUP_SHA256 = Map.of(
            "aarch64-apple-darwin", "217d1f3386b158fa54c14e234bf59b060abfb955d511e2603e94ace0467796f8",
            "x86_64-apple-darwin", "f97e49b1b02ec47930267463c8f1167971e1cef8b664ef98eabb891cdd420d40",
            "x86_64-unknown-linux-gnu", "dd881cd289f588cae10e098b675fe77e2dc66cba7246a2ef2381f33a0f363c13",
            "aarch64-unknown-linux-gnu", "62688ed6e38d7331725d3d7d6029811188350be85d74f07f6edf22929a8a9125");
    private static final Pattern GIT_CRATE = Pattern.compile("git = \"https://github\\.com/Pumpkin-MC/Pumpkin\\.git\", tag = \"[^\"]+\", package = \"([^\"]+)\"");

    /** The two files a server needs. */
    public record Result(Path server, Path plugin) {
    }

    private final Path home;
    private final List<String> log;

    private PumpkinBuild(Path dataRoot, List<String> log) {
        this.home = dataRoot.toAbsolutePath().normalize().resolve("pumpkin");
        this.log = log;
    }

    /** True when the finished files are there, so a new server takes seconds instead of minutes. */
    public static boolean ready(Path dataRoot) {
        return new PumpkinBuild(dataRoot, List.of()).finished() != null;
    }

    /** What keeps this machine from building Pumpkin, or "" when everything is there. */
    public static String missing(Path dataRoot) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return "Pumpkin can only be installed on Linux and macOS.";
        if (Files.exists(Path.of("/etc/alpine-release"))) return "Pumpkin cannot be built on Alpine Linux, which the NeoDash Docker image uses.";
        if (target() == null) return "Pumpkin cannot be built for this processor.";
        if (ready(dataRoot)) return "";
        String install = os.contains("mac") ? "xcode-select --install" : "sudo apt install git build-essential";
        // on a Mac without the developer tools git and cc exist, but only open a window that asks to install them
        if (os.contains("mac") && !succeeds("xcode-select", "-p")) return "Building Pumpkin needs git and a C compiler. Install them with: " + install;
        if (!succeeds("git", "--version") || !succeeds("cc", "--version")) return "Building Pumpkin needs git and a C compiler. Install them with: " + install;
        long memory = memoryMb();
        if (memory > 0 && memory < MEMORY_MB) return "Building Pumpkin needs at least 6 GB of memory.";
        try {
            Path at = dataRoot.toAbsolutePath();
            while (at != null && !Files.exists(at)) at = at.getParent();
            if (at != null && Files.getFileStore(at).getUsableSpace() < DISK_GB * 1024L * 1024L * 1024L) {
                return "Building Pumpkin needs " + DISK_GB + " GB of free disk space. Most of it is freed again afterwards.";
            }
        } catch (IOException ignored) {
            // unknown: the build itself will tell
        }
        return "";
    }

    /** The finished files, compiled first when they are not there yet. One build at a time for the whole panel. */
    public static Result provide(Path dataRoot, String javaBinary, List<String> log) throws IOException {
        synchronized (PumpkinBuild.class) {
            PumpkinBuild build = new PumpkinBuild(dataRoot, log);
            Result done = build.finished();
            if (done != null) {
                build.say("Using the Pumpkin that was already built on this machine.");
                return done;
            }
            String missing = missing(dataRoot);
            if (!missing.isEmpty()) throw new IOException(missing);
            return build.run(Path.of(javaBinary));
        }
    }

    private Result finished() {
        Path dir = home.resolve(VERSION);
        Result r = new Result(dir.resolve("pumpkin"), dir.resolve(library()));
        return Files.isRegularFile(r.server()) && Files.isRegularFile(r.plugin()) ? r : null;
    }

    private Result run(Path javaBinary) throws IOException {
        Path work = home.resolve("work");
        deleteTree(work); // left over from a build that was interrupted
        Files.createDirectories(work);
        try {
            say("Building Pumpkin on this machine. This happens once and takes several minutes, longer on small servers.");
            Path src = work.resolve("src");
            Path bukkit = src.resolve("pb");
            say("Downloading the source code of Pumpkin...");
            checkout(PUMPKIN_REPO, PUMPKIN_COMMIT, src);
            say("Downloading the source code of PatchBukkit...");
            checkout(BUKKIT_REPO, BUKKIT_COMMIT, bukkit);
            joinWorkspaces(src);

            Path javaHome = javaHome(javaBinary.toString());
            say("Building the Java part of PatchBukkit...");
            exec(bukkit.resolve("java"), Map.of("JAVA_HOME", javaHome.toString(), "GRADLE_USER_HOME", work.resolve("gradle").toString()),
                    List.of("bash", "./gradlew", "jar", "--no-daemon", "--console=plain"), null);

            Map<String, String> rust = installRust(work);
            say("Compiling Pumpkin...");
            int jobs = jobs(Runtime.getRuntime().availableProcessors(), memoryMb());
            exec(src, rust, List.of("nice", "-n", "10", work.resolve("cargo/bin/cargo").toString(), "build", "--release", "--locked",
                    "-p", "pumpkin", "-p", "patchbukkit", "-j", String.valueOf(jobs)), new Progress());

            Path out = src.resolve("target/release");
            Path fresh = work.resolve("done");
            Files.createDirectories(fresh);
            Files.move(out.resolve("pumpkin"), fresh.resolve("pumpkin"));
            Files.move(out.resolve(library()), fresh.resolve(library()));
            Path target = home.resolve(VERSION);
            deleteTree(target);
            Files.move(fresh, target, StandardCopyOption.ATOMIC_MOVE);
            say("Pumpkin was built.");
            return finished();
        } finally {
            say("Removing the build files...");
            deleteTree(work); // about 5 GB
        }
    }

    /** Exactly one commit; git checks that the content belongs to its id. */
    private void checkout(String repo, String commit, Path dir) throws IOException {
        Files.createDirectories(dir);
        Map<String, String> env = Map.of("GIT_TERMINAL_PROMPT", "0");
        exec(dir, env, List.of("git", "init", "-q", "."), null);
        exec(dir, env, List.of("git", "fetch", "-q", "--depth", "1", repo, commit), null);
        exec(dir, env, List.of("git", "-c", "advice.detachedHead=false", "checkout", "-q", commit), null);
    }

    /** Puts PatchBukkit into Pumpkin's workspace, so both come out of one compiler run with the same settings. */
    static void joinWorkspaces(Path src) throws IOException {
        Path root = src.resolve("Cargo.toml");
        Files.writeString(root, joinRoot(Files.readString(root)));
        Path plugin = src.resolve("pb/rust/Cargo.toml");
        Files.writeString(plugin, joinPlugin(Files.readString(plugin)));
        Files.deleteIfExists(src.resolve("pb/rust/Cargo.lock"));
        try (InputStream in = PumpkinBuild.class.getResourceAsStream("/pumpkin/Cargo.lock")) {
            if (in == null) throw new IOException("The list of Pumpkin's dependencies is missing in this NeoDash.");
            Files.copy(in, src.resolve("Cargo.lock"), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static String joinRoot(String toml) throws IOException {
        String out = replaceOnce(toml, "members = [", "members = [\"pb/rust\",");
        // the last few percent of speed would cost several times the build time and memory
        return replaceOnce(out, "[profile.release]\nlto = true\nstrip = \"debuginfo\"\ncodegen-units = 1\n",
                "[profile.release]\nlto = false\nstrip = \"debuginfo\"\ncodegen-units = 16\n");
    }

    static String joinPlugin(String toml) throws IOException {
        String out = GIT_CRATE.matcher(toml).replaceAll("path = \"../../crates/$1\", package = \"$1\"");
        if (out.equals(toml)) throw new IOException("The source code of PatchBukkit looks different than expected.");
        return out.replaceAll("\n\\[profile\\.[^\\[]*", "\n");
    }

    private static String replaceOnce(String text, String from, String to) throws IOException {
        int at = text.indexOf(from);
        if (at < 0) throw new IOException("The source code of Pumpkin looks different than expected.");
        return text.substring(0, at) + to + text.substring(at + from.length());
    }

    /** Rust only for this build, inside the work folder. Returns the environment the compiler needs. */
    private Map<String, String> installRust(Path work) throws IOException {
        String target = target();
        say("Downloading Rust " + RUST + " (checksum verified)...");
        Path installer = work.resolve("rustup-init");
        String url = "https://static.rust-lang.org/rustup/archive/" + RUSTUP + "/" + target + "/rustup-init";
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()) {
            HttpResponse<Path> response = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(10)).build(),
                    HttpResponse.BodyHandlers.ofFile(installer));
            if (response.statusCode() != 200) throw new IOException("Rust could not be downloaded (HTTP " + response.statusCode() + ").");
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(installer)));
            if (!sha.equals(RUSTUP_SHA256.get(target))) throw new IOException("The Rust installer failed its SHA-256 verification.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("The Pumpkin build was interrupted.", ex);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IOException(ex);
        }
        installer.toFile().setExecutable(true);
        Map<String, String> env = Map.of("RUSTUP_HOME", work.resolve("rustup").toString(), "CARGO_HOME", work.resolve("cargo").toString(),
                "RUSTUP_TOOLCHAIN", RUST, "RUST_MIN_STACK", "33554432", "CARGO_TERM_COLOR", "never",
                "PATH", work.resolve("cargo/bin") + File.pathSeparator + System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        exec(work, env, List.of(installer.toString(), "-y", "--no-modify-path", "--profile", "minimal", "--default-toolchain", RUST), null);
        return env;
    }

    /** Every compiler process may need about 2 GB; more of them than fit would get the build killed. */
    static int jobs(int cores, long memoryMb) {
        int byMemory = memoryMb <= 0 ? 2 : (int) Math.max(1, memoryMb / 2048);
        return Math.max(1, Math.min(Math.max(1, cores - 1), byMemory));
    }

    /** Turns the thousand lines of the compiler into one line that counts up. */
    private final class Progress {
        private int parts;
        private int line = -1;

        void accept(String text) {
            Matcher m = Pattern.compile("^\\s*Compiling (\\S+) ").matcher(text);
            if (!m.find()) return;
            String now = "Compiling Pumpkin: part " + ++parts + " (" + m.group(1) + ")";
            if (line < 0) {
                line = log.size();
                log.add(now);
            } else {
                log.set(line, now);
            }
        }
    }

    private void exec(Path dir, Map<String, String> env, List<String> command, Progress progress) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        builder.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        builder.environment().putAll(env);
        Deque<String> tail = new ArrayDeque<>();
        Process process = builder.start();
        Thread hook = new Thread(() -> kill(process));
        try {
            Runtime.getRuntime().addShutdownHook(hook);
            try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.isBlank()) continue;
                    if (progress != null) progress.accept(line);
                    tail.addLast(line.strip());
                    if (tail.size() > 60) tail.removeFirst();
                }
            }
            int exit = process.waitFor();
            if (exit != 0) throw failure(command, exit, new ArrayList<>(tail));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("The Pumpkin build was interrupted.", ex);
        } finally {
            kill(process);
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // NeoDash is ending, the hook does the rest
            }
        }
    }

    private static void kill(Process process) {
        if (!process.isAlive()) return;
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
    }

    private IOException failure(List<String> command, int exit, List<String> tail) {
        for (String line : tail.subList(Math.max(0, tail.size() - 25), tail.size())) say("  " + line);
        String reason = tail.stream().filter(l -> l.startsWith("error") || l.startsWith("fatal:")).findFirst().orElse(tail.isEmpty() ? "no output" : tail.getLast());
        String all = String.join("\n", tail);
        if (all.contains("signal: 9") || exit == 137) return new IOException("The Pumpkin build ran out of memory. Stop other servers and try again.");
        if (all.contains("No space left on device")) return new IOException("Building Pumpkin needs " + DISK_GB + " GB of free disk space. Most of it is freed again afterwards.");
        if (all.contains("Could not resolve host") || all.contains("failed to download") || all.contains("UnknownHostException")) {
            return new IOException("The Pumpkin build could not reach the internet. Try again later.");
        }
        String name = Path.of(command.getFirst().equals("nice") ? command.get(3) : command.getFirst()).getFileName().toString();
        return new IOException("The Pumpkin build failed (" + name + ", exit code " + exit + "): " + (reason.length() > 300 ? reason.substring(0, 300) + "…" : reason));
    }

    private void say(String line) {
        log.add(line);
    }

    /** Home folder of a java binary. Asked from Java itself, because /usr/bin/java is often only a link or a launcher. */
    public static Path javaHome(String javaBinary) throws IOException {
        Process p = new ProcessBuilder(javaBinary, "-XshowSettings:properties", "-version").redirectErrorStream(true).start();
        Matcher m = Pattern.compile("(?m)^\\s*java\\.home = (.+?)\\s*$").matcher(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        if (!m.find()) throw new IOException("Java could not be started: " + javaBinary);
        return Path.of(m.group(1));
    }

    private static boolean succeeds(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(15, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException ex) {
            return false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String target() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String cpu = arch.contains("aarch64") || arch.contains("arm64") ? "aarch64" : arch.contains("amd64") || arch.contains("x86_64") ? "x86_64" : null;
        if (cpu == null) return null;
        return cpu + (mac() ? "-apple-darwin" : "-unknown-linux-gnu");
    }

    private static boolean mac() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    static String library() {
        return mac() ? "libpatchbukkit.dylib" : "libpatchbukkit.so";
    }

    private static long memoryMb() {
        return java.lang.management.ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os
                ? os.getTotalMemorySize() / (1024L * 1024L) : -1;
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException | java.io.UncheckedIOException ignored) {
            // the next build tries again
        }
    }
}
