package dash;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** What this machine offers Minecraft servers: Java versions, screen, Docker, memory and disk, with a fix for each gap. */
public final class HostCheck {

    /** state: ok | warn | info. */
    public record Row(String icon, String title, String detail, String state, String fix) {
    }

    private HostCheck() {
    }

    public static List<Row> run(Path serverRoot) {
        List<Row> rows = new ArrayList<>();
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String[][] needs = {{"25", "Minecraft 26.1 and newer"}, {"21", "Minecraft 1.20.5 – 1.21.11"}, {"17", "Minecraft 1.17 – 1.20.4"}, {"8", "Minecraft 1.16.5 and older"}};
        for (String[] need : needs) {
            String found = findJava(Integer.parseInt(need[0]));
            boolean current = need[0].equals("25") || need[0].equals("21");
            if (found != null) rows.add(new Row("coffee", "Java " + need[0], need[1] + " · " + found, "ok", ""));
            else rows.add(new Row("coffee", "Java " + need[0] + (current ? " missing" : " not installed"), need[1] + " cannot start without it.", current ? "warn" : "info",
                    windows ? "Install Temurin " + need[0] + " from adoptium.net." : "NeoDash installs it by itself when you install such a server."));
        }
        if (!windows) {
            rows.add(onPath("screen") ? new Row("terminal", "screen", "Runs servers in the background.", "ok", "")
                    : new Row("terminal", "screen missing", "NeoDash starts servers inside screen sessions.", "warn", "sudo apt install screen"));
            rows.add(onPath("unzip") ? new Row("folder_zip", "unzip", "Needed for zip modpacks.", "ok", "")
                    : new Row("folder_zip", "unzip missing", "Only zip modpacks need it (.mrpack works without).", "info", "sudo apt install unzip"));
        }
        rows.add(onPath("docker") ? new Row("deployed_code", "Docker", "Docker runner available.", "ok", "")
                : new Row("deployed_code", "Docker not installed", "Only needed for servers that run in containers.", "info", ""));
        long totalMb = totalMemoryMb();
        if (totalMb > 0) {
            rows.add(new Row("memory", String.format(Locale.ROOT, "%.1f GB memory", totalMb / 1024.0),
                    totalMb < 4096 ? "Tight for more than one server." : "Room for about " + Math.max(1, (totalMb - 2048) / 4096) + " servers with 4 GB each.",
                    totalMb < 4096 ? "warn" : "ok", ""));
        }
        try {
            Path root = serverRoot == null ? Path.of(".") : serverRoot;
            long freeGb = Files.getFileStore(Files.exists(root) ? root : root.toAbsolutePath().getRoot()).getUsableSpace() / (1024L * 1024L * 1024L);
            rows.add(new Row("hard_drive", freeGb + " GB free disk", "Where servers are installed.", freeGb < 10 ? "warn" : "ok",
                    freeGb < 10 ? "Free some space: worlds and backups grow over time." : ""));
        } catch (Exception ignored) {
            // no disk row
        }
        return rows;
    }

    /** Path of a Java of exactly this major version, or null. */
    public static String findJava(int major) {
        return find(major, false);
    }

    /** Like {@link #findJava} but only a full JDK (with a compiler), which BuildTools needs. */
    public static String findJdk(int major) {
        return find(major, true);
    }

    private static String find(int major, boolean compiler) {
        List<Path> candidates = new ArrayList<>();
        String home = System.getProperty("user.home");
        if (home != null) addJavas(candidates, Path.of(home, ".jdks"), major);
        addJavas(candidates, Path.of("/usr/lib/jvm"), major);
        for (Path candidate : candidates) {
            File f = candidate.toFile();
            File javac = candidate.resolveSibling("javac").toFile();
            if (f.isFile() && f.canExecute() && (!compiler || javac.isFile() && javac.canExecute())) return candidate.toString();
        }
        // Always the full path: start scripts run in a login shell, which may not know the PATH of NeoDash (Docker image).
        String system = systemJavaMajor() == major && (!compiler || onPath("javac")) ? pathOf("java") : null;
        if (system != null) return system;
        File own = new File(System.getProperty("java.home", ""), "bin/java");
        return Runtime.version().feature() == major && own.isFile() && (!compiler || new File(own.getParentFile(), "javac").isFile()) ? own.getPath() : null;
    }

    /** bin/java of every Java below {@code parent} whose folder name says it is this major version, newest first. */
    private static void addJavas(List<Path> out, Path parent, int major) {
        if (!Files.isDirectory(parent)) return;
        try (var dirs = Files.list(parent)) {
            dirs.filter(d -> isJavaFolder(d.getFileName().toString(), major))
                    .sorted((a, b) -> ManualUpdate.compare(b.getFileName().toString().replaceAll("^\\D+", ""), a.getFileName().toString().replaceAll("^\\D+", "")))
                    .forEach(d -> {
                        out.add(d.resolve("bin").resolve("java"));
                        out.add(d.resolve("Contents/Home/bin/java")); // macOS archives
                    });
        } catch (Exception ignored) {
            // no readable folder, no candidates
        }
    }

    /** temurin-21.0.13+2, jdk-17, temurin-8u514-b01, java-21-openjdk-amd64, java-1.8.0-openjdk, temurin-17-jdk. */
    static boolean isJavaFolder(String name, int major) {
        var m = java.util.regex.Pattern.compile("^(?:temurin|jdk|jre|corretto|openjdk|zulu|java|bellsoft-java)-?(?:1\\.)?(\\d+)").matcher(name.toLowerCase(Locale.ROOT));
        return m.find() && Integer.parseInt(m.group(1)) == major;
    }

    private static int systemJavaMajor() {
        try {
            Process process = new ProcessBuilder("java", "-version").redirectErrorStream(true).start();
            String text = new String(process.getInputStream().readAllBytes());
            process.waitFor(5, TimeUnit.SECONDS);
            var m = java.util.regex.Pattern.compile("version \"(?:1\\.)?(\\d+)").matcher(text);
            return m.find() ? Integer.parseInt(m.group(1)) : -1;
        } catch (Exception ex) {
            return -1;
        }
    }

    private static boolean onPath(String tool) {
        return pathOf(tool) != null;
    }

    private static String pathOf(String tool) {
        String path = System.getenv("PATH");
        if (path == null) return null;
        for (String dir : path.split(File.pathSeparator)) {
            for (String name : List.of(tool, tool + ".exe")) {
                File f = new File(dir, name);
                if (f.isFile() && f.canExecute()) return f.getPath();
            }
        }
        return null;
    }

    private static long totalMemoryMb() {
        try {
            if (java.lang.management.ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
                return os.getTotalMemorySize() / (1024L * 1024L);
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }
}
