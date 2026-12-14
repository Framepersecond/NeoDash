package dash.clone;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/**
 * "Clone server": plans and performs the copy of a managed server folder into a new instance.
 *
 * <p>Everything here is free of panel state so it can be tested on its own: which files are left out (logs, crash
 * reports, caches, the world folders on request, lock files), which free ports the clone gets, the path guard for the
 * target folder, the disk space check, the copy itself (symbolic links are never followed; a link that points outside
 * the source folder is skipped), and the rewrite of the copied configs so the clone gets its own game port, bridge port
 * and bridge secret.</p>
 */
public final class ServerClone {

    /** Top-level folders that are never copied (case-insensitive). */
    public static final Set<String> ALWAYS_EXCLUDED = Set.of("logs", "crash-reports", "cache", ".cache", "debug", ".neodash-tmp");

    /** Files that are never copied anywhere in the tree (case-insensitive). */
    public static final Set<String> EXCLUDED_FILES = Set.of("session.lock", ".neodash-install.lock");

    /** Free space must be at least this factor times the size of the copy. */
    public static final double DISK_FACTOR = 1.1;

    /** Bridge/panel configs the Dash family writes, relative to the server folder. */
    public static final List<String> BRIDGE_CONFIGS = List.of(
            "plugins/Dash/config.yml",
            "plugins/NeoBridge/config.yml",
            "config/Dash/config.yml",
            "config/fabricdash/config.yml",
            "config/FabricDash/config.yml",
            "config/forgedash/config.yml",
            "config/ForgeDash/config.yml");

    /** Launcher files whose absolute source path is rewritten to the clone's folder. */
    public static final List<String> LAUNCHER_FILES = List.of("user_jvm_args.txt", "start.sh", "run.sh", "start.bat", "run.bat",
            "start.command", "variables.txt");

    /** Keys that hold the bridge secret (same set NeoDash's config detection reads). */
    private static final Set<String> SECRET_KEYS = Set.of("secret", "bridge-secret", "bridge_secret", "api-secret", "api_secret");

    private static final SecureRandom RANDOM = new SecureRandom();

    private ServerClone() {
    }

    // ------------------------------------------------------------------ planning

    /** Folder names of the worlds: level-name from server.properties (default "world") plus its nether/end and any top-level folder with a level.dat. */
    public static Set<String> worldNames(Path source) {
        Set<String> names = new LinkedHashSet<>();
        String level = readProperty(source.resolve("server.properties"), "level-name");
        if (level == null || level.isBlank() || level.contains("/") || level.contains("\\") || level.contains("..")) {
            level = "world";
        }
        names.add(level.toLowerCase(Locale.ROOT));
        names.add((level + "_nether").toLowerCase(Locale.ROOT));
        names.add((level + "_the_end").toLowerCase(Locale.ROOT));
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            try (var list = Files.list(source)) {
                list.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(p.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS))
                        .forEach(p -> names.add(p.getFileName().toString().toLowerCase(Locale.ROOT)));
            } catch (IOException ignored) {
            }
        }
        return names;
    }

    /**
     * True when the entry {@code rel} (relative to the source folder, '/' or platform separators) is left out of the copy.
     */
    public static boolean excluded(Path rel, boolean includeWorlds, Set<String> worldNames) {
        if (rel == null || rel.getNameCount() == 0 || rel.toString().isEmpty()) {
            return false;
        }
        String top = rel.getName(0).toString().toLowerCase(Locale.ROOT);
        if (ALWAYS_EXCLUDED.contains(top)) {
            return true;
        }
        if (!includeWorlds && worldNames != null && worldNames.contains(top)) {
            return true;
        }
        String leaf = rel.getFileName().toString().toLowerCase(Locale.ROOT);
        return EXCLUDED_FILES.contains(leaf);
    }

    /**
     * First port from {@code preferred} upwards (wrapping to 1024 after 65535) that is not in {@code used} and that
     * {@code free} accepts (for example "nothing listens on it"); -1 when none is left.
     */
    public static int pickFreePort(int preferred, Set<Integer> used, IntPredicate free) {
        int start = preferred < 1024 || preferred > 65535 ? 25565 : preferred;
        int port = start;
        for (int i = 0; i <= 65535 - 1024; i++) {
            if ((used == null || !used.contains(port)) && (free == null || free.test(port))) {
                return port;
            }
            port = port >= 65535 ? 1024 : port + 1;
            if (port == start) {
                break;
            }
        }
        return -1;
    }

    /** A new random bridge secret (24 bytes, URL-safe Base64 without padding, 32 characters). */
    public static String newSecret() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Path guard for the clone target. Returns null when {@code target} may be created, else a message without host
     * paths. {@code root} is required (inside-root check) only when {@code mustBeInsideRoot} is set.
     */
    public static String targetProblem(Path source, Path target, Path root, boolean mustBeInsideRoot) {
        if (target == null || target.getNameCount() == 0) {
            return "Choose a folder for the copy.";
        }
        Path t = target.toAbsolutePath().normalize();
        Path s = source == null ? null : source.toAbsolutePath().normalize();
        if (target.toString().contains("..")) {
            return "The folder may not contain \"..\".";
        }
        if (Files.exists(t, LinkOption.NOFOLLOW_LINKS)) {
            return "The target folder already exists. Choose a new folder name.";
        }
        if (s != null && (t.startsWith(s) || s.startsWith(t))) {
            return "The copy cannot be placed inside the server it copies (or the other way round).";
        }
        if (mustBeInsideRoot) {
            if (root == null) {
                return "Only the Main-Admin can use folders outside the server root.";
            }
            Path r = root.toAbsolutePath().normalize();
            Path realParent = realExistingAncestor(t);
            Path realRoot = realOrSelf(r);
            if (!t.startsWith(r) || t.equals(r) || realParent == null || !realParent.startsWith(realRoot)) {
                return "Only the Main-Admin can use folders outside the server root.";
            }
        }
        return null;
    }

    /** Null when {@code usable} bytes are enough for a copy of {@code size} bytes (with 10 % headroom), else a message. */
    public static String diskProblem(long size, long usable) {
        double needed = Math.ceil(size * DISK_FACTOR);
        if (usable >= 0 && usable < needed) {
            return "Not enough free disk space: the copy needs " + human((long) needed) + " (size + 10 %), "
                    + human(usable) + " are free.";
        }
        return null;
    }

    public static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double v = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int i = -1;
        do {
            v /= 1024;
            i++;
        } while (v >= 1024 && i < units.length - 1);
        return String.format(Locale.ROOT, "%.1f %s", v, units[i]);
    }

    // ------------------------------------------------------------------ measuring and copying

    /** Size and file count of what a copy would take (same rules as {@link #copy}). */
    public static long[] measure(Path source, boolean includeWorlds) throws IOException {
        Path src = source.toRealPath();
        Set<String> worlds = worldNames(src);
        long[] out = new long[2];
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return !dir.equals(src) && excluded(src.relativize(dir), includeWorlds, worlds) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && !excluded(src.relativize(file), includeWorlds, worlds)) {
                    out[0] += attrs.size();
                    out[1]++;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    /** Result of a copy: files and bytes copied, links recreated and links skipped (pointing outside the source). */
    public record CopyResult(long files, long bytes, int links, int skippedLinks) {
    }

    /**
     * Copies {@code source} to the new folder {@code target}. Symbolic links are never followed: a link that resolves
     * inside the source folder is recreated (pointing at the same place inside the clone), every other link is skipped.
     * {@code progress} receives a line about every 500 files.
     */
    public static CopyResult copy(Path source, Path target, boolean includeWorlds, Consumer<String> progress) throws IOException {
        Path src = source.toRealPath();
        Path dst = target.toAbsolutePath().normalize();
        Set<String> worlds = worldNames(src);
        long[] counts = new long[2];
        int[] links = new int[2];
        Consumer<String> log = progress == null ? s -> { } : progress;
        Files.createDirectories(dst.getParent());
        Files.createDirectory(dst);
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(src)) {
                    return FileVisitResult.CONTINUE;
                }
                Path rel = src.relativize(dir);
                if (excluded(rel, includeWorlds, worlds)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(dst.resolve(rel.toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path rel = src.relativize(file);
                if (excluded(rel, includeWorlds, worlds)) {
                    return FileVisitResult.CONTINUE;
                }
                Path out = dst.resolve(rel.toString()).normalize();
                if (!out.startsWith(dst)) {
                    return FileVisitResult.CONTINUE;
                }
                if (attrs.isSymbolicLink()) {
                    if (copyLink(src, dst, file, out)) links[0]++; else links[1]++;
                    return FileVisitResult.CONTINUE;
                }
                if (!attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE;
                }
                Files.copy(file, out, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                counts[0]++;
                counts[1] += attrs.size();
                if (counts[0] % 500 == 0) {
                    log.accept("Copied " + counts[0] + " files (" + human(counts[1]) + ")...");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                // A file that vanished while copying (a running server rotating a file) is not fatal.
                if (exc instanceof java.nio.file.NoSuchFileException) {
                    return FileVisitResult.CONTINUE;
                }
                throw exc;
            }
        });
        return new CopyResult(counts[0], counts[1], links[0], links[1]);
    }

    /** Recreates a link that stays inside the source folder; returns false (and copies nothing) for every other link. */
    private static boolean copyLink(Path srcRoot, Path dstRoot, Path link, Path out) {
        try {
            Path raw = Files.readSymbolicLink(link);
            Path resolved = (raw.isAbsolute() ? raw : link.getParent().resolve(raw)).normalize();
            Path real;
            try {
                real = resolved.toRealPath();
            } catch (IOException dangling) {
                return false;
            }
            if (!real.startsWith(srcRoot)) {
                return false;
            }
            Path newTarget = raw.isAbsolute() ? dstRoot.resolve(srcRoot.relativize(real).toString()) : raw;
            Files.createSymbolicLink(out, newTarget);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException ex) {
            return false;
        }
    }

    /** Deletes a (partial) clone folder without following links. */
    public static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ rewriting the copy

    /** Sets server-port (and query.port when it equalled the old game port, and rcon.port when given) in server.properties. */
    public static boolean rewriteServerProperties(Path properties, int oldPort, int newPort, Integer newRconPort) throws IOException {
        if (!Files.isRegularFile(properties, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        List<String> lines = new ArrayList<>(Files.readAllLines(properties, StandardCharsets.ISO_8859_1));
        boolean sawPort = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String key = keyOf(line);
            if (key == null) continue;
            String value = line.substring(line.indexOf('=') + 1).trim();
            if (key.equals("server-port")) {
                lines.set(i, "server-port=" + newPort);
                sawPort = true;
            } else if (key.equals("query.port") && (value.equals(String.valueOf(oldPort)) || value.isEmpty())) {
                lines.set(i, "query.port=" + newPort);
            } else if (key.equals("rcon.port") && newRconPort != null) {
                lines.set(i, "rcon.port=" + newRconPort);
            }
        }
        if (!sawPort) {
            lines.add("server-port=" + newPort);
        }
        Files.write(properties, lines, StandardCharsets.ISO_8859_1);
        return true;
    }

    /** Value of a key in a properties file, or null. */
    public static String readProperty(Path properties, String wanted) {
        if (!Files.isRegularFile(properties, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            for (String line : Files.readAllLines(properties, StandardCharsets.ISO_8859_1)) {
                String key = keyOf(line);
                if (wanted.equals(key)) {
                    return line.substring(line.indexOf('=') + 1).trim();
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static String keyOf(String line) {
        if (line == null) return null;
        String t = line.trim();
        if (t.isEmpty() || t.startsWith("#") || t.startsWith("!")) return null;
        int eq = t.indexOf('=');
        return eq <= 0 ? null : t.substring(0, eq).trim();
    }

    /**
     * Rewrites a copied Dash/ForgeDash/FabricDash config: the panel port ("port" at top level and "bridge.port") becomes
     * {@code port}, every bridge secret key gets {@code secret}. A config without a secret gets one in its bridge section.
     */
    public static boolean rewriteBridgeConfig(Path config, int port, String secret) throws IOException {
        if (!Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        String text = Files.readString(config, StandardCharsets.UTF_8);
        String nl = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = new ArrayList<>(List.of(text.split("\r?\n", -1)));
        String section = "";
        int bridgeLine = -1;
        boolean secretSet = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            boolean indented = line.startsWith(" ") || line.startsWith("\t");
            if (!indented) {
                section = "";
                if (trimmed.endsWith(":") && !trimmed.contains(": ")) {
                    section = trimmed.substring(0, trimmed.length() - 1).toLowerCase(Locale.ROOT);
                    if (section.equals("bridge")) bridgeLine = i;
                    continue;
                }
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) continue;
            String key = trimmed.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String indent = line.substring(0, line.indexOf(trimmed));
            boolean bridge = section.equals("bridge");
            if (key.equals("port") && (!indented || bridge)) {
                lines.set(i, indent + trimmed.substring(0, colon) + ": " + port);
            } else if ((!indented || bridge) && SECRET_KEYS.contains(key)) {
                lines.set(i, indent + trimmed.substring(0, colon) + ": \"" + secret + "\"");
                secretSet = true;
            }
        }
        if (!secretSet) {
            if (bridgeLine >= 0) {
                lines.add(bridgeLine + 1, "  secret: \"" + secret + "\"");
            } else {
                int end = lines.size();
                if (end > 0 && lines.get(end - 1).isEmpty()) end--;
                lines.add(end, "bridge:");
                lines.add(end + 1, "  secret: \"" + secret + "\"");
            }
        }
        Files.writeString(config, String.join(nl, lines), StandardCharsets.UTF_8);
        return true;
    }

    /** Replaces the source folder's absolute path by the clone's in the small launcher files (user_jvm_args.txt, start.sh ...). */
    public static int rewriteLauncherPaths(Path clone, Path source, Path target) {
        String from = source.toAbsolutePath().normalize().toString();
        String to = target.toAbsolutePath().normalize().toString();
        int changed = 0;
        for (String name : LAUNCHER_FILES) {
            Path f = clone.resolve(name);
            try {
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.size(f) > 1024 * 1024) continue;
                String text = Files.readString(f, StandardCharsets.UTF_8);
                if (!text.contains(from)) continue;
                Files.writeString(f, text.replace(from, to), StandardCharsets.UTF_8);
                changed++;
            } catch (IOException | RuntimeException ignored) {
            }
        }
        return changed;
    }

    /** Usable bytes on the file store of {@code dir} (or its closest existing parent); -1 when unknown. */
    public static long usableSpace(Path dir) {
        Path p = dir == null ? null : dir.toAbsolutePath().normalize();
        while (p != null && !Files.exists(p)) p = p.getParent();
        if (p == null) return -1;
        try {
            FileStore store = Files.getFileStore(p);
            return store.getUsableSpace();
        } catch (IOException ex) {
            return -1;
        }
    }

    private static Path realExistingAncestor(Path p) {
        Path cur = p.getParent();
        while (cur != null && !Files.exists(cur)) cur = cur.getParent();
        return cur == null ? null : realOrSelf(cur);
    }

    private static Path realOrSelf(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException ex) {
            return p.toAbsolutePath().normalize();
        }
    }
}
