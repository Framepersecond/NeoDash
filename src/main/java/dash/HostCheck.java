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
        for (int[] need : new int[][]{{21, 0}, {25, 1}}) {
            String found = findJava(need[0]);
            String purpose = need[0] == 21 ? "Minecraft 1.20.5 – 1.21.11" : "Minecraft 26.1 and newer";
            rows.add(found != null
                    ? new Row("coffee", "Java " + need[0], purpose + " · " + found, "ok", "")
                    : new Row("coffee", "Java " + need[0] + " missing", purpose + " cannot start without it.", "warn",
                    windows ? "Install Temurin " + need[0] + " from adoptium.net." : "sudo apt install openjdk-" + need[0] + "-jre-headless (or Temurin " + need[0] + ")"));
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
        List<Path> candidates = new ArrayList<>();
        String home = System.getProperty("user.home");
        if (home != null) {
            Path jdks = Path.of(home, ".jdks");
            if (Files.isDirectory(jdks)) {
                try (var dirs = Files.list(jdks)) {
                    dirs.filter(d -> d.getFileName().toString().matches("(temurin|jdk|corretto|openjdk|zulu)-?" + major + "[.-].*"))
                            .forEach(d -> candidates.add(d.resolve("bin").resolve("java")));
                } catch (Exception ignored) {
                }
            }
        }
        for (String dir : List.of("/usr/lib/jvm/java-" + major + "-openjdk", "/usr/lib/jvm/java-" + major + "-openjdk-amd64",
                "/usr/lib/jvm/temurin-" + major + "-jdk", "/usr/lib/jvm/temurin-" + major + "-jre", "/usr/lib/jvm/java-" + major + "-temurin")) {
            candidates.add(Path.of(dir, "bin", "java"));
        }
        for (Path candidate : candidates) {
            File f = candidate.toFile();
            if (f.isFile() && f.canExecute()) return candidate.toString();
        }
        int system = systemJavaMajor();
        return system == major ? "java on PATH" : null;
    }

    private static int systemJavaMajor() {
        try {
            Process process = new ProcessBuilder("java", "-version").redirectErrorStream(true).start();
            String text = new String(process.getInputStream().readAllBytes());
            process.waitFor(5, TimeUnit.SECONDS);
            var m = java.util.regex.Pattern.compile("version \"(\\d+)").matcher(text);
            return m.find() ? Integer.parseInt(m.group(1)) : -1;
        } catch (Exception ex) {
            return -1;
        }
    }

    private static boolean onPath(String tool) {
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String dir : path.split(File.pathSeparator)) {
            for (String name : List.of(tool, tool + ".exe")) {
                File f = new File(dir, name);
                if (f.isFile() && f.canExecute()) return true;
            }
        }
        return false;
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
