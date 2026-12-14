package dash.fleet;

import dash.fleet.FleetWatchModels.Item;
import dash.mcp.McpJson;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads the installed plugins and mods of a server folder (plugin.yml, paper-plugin.yml, fabric.mod.json, mods.toml): name,
 * version, loader and the SHA-256 of the jar. This is the fallback inventory source when the plugin bridge does not offer an
 * extension list. Hashes are cached by path, size and modification time. Platform free.
 */
public final class InventoryScanner {

    public static final int MAX_JARS = 400;
    public static final long MAX_HASHED_BYTES = 96L * 1024L * 1024L;
    private static final long MAX_METADATA_BYTES = 256L * 1024L;
    private static final Pattern YAML_NAME = Pattern.compile("(?m)^name:\\s*['\"]?([^'\"\\r\\n#]+?)['\"]?\\s*(#.*)?$");
    private static final Pattern YAML_VERSION = Pattern.compile("(?m)^version:\\s*['\"]?([^'\"\\r\\n#]+?)['\"]?\\s*(#.*)?$");
    private static final Pattern TOML_ID = Pattern.compile("(?m)^\\s*modId\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern TOML_VERSION = Pattern.compile("(?m)^\\s*version\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern TOML_NAME = Pattern.compile("(?m)^\\s*displayName\\s*=\\s*[\"']([^\"']+)[\"']");

    private final Map<String, Item> cache = new HashMap<>();

    public synchronized List<Item> scan(Path serverDir) {
        List<Item> out = new ArrayList<>();
        if (serverDir == null) {
            return out;
        }
        scanDir(serverDir.resolve("plugins"), "bukkit", out);
        scanDir(serverDir.resolve("mods"), "", out);
        return out;
    }

    /** True when the folder has a plugins or mods directory at all (an empty inventory is then a real answer). */
    public static boolean hasInventoryDir(Path serverDir) {
        return serverDir != null && (Files.isDirectory(serverDir.resolve("plugins")) || Files.isDirectory(serverDir.resolve("mods")));
    }

    private void scanDir(Path dir, String defaultLoader, List<Item> out) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.jar")) {
            for (Path jar : stream) {
                if (out.size() >= MAX_JARS) {
                    return;
                }
                if (!Files.isRegularFile(jar)) {
                    continue;
                }
                Item item = describe(jar, defaultLoader);
                if (item != null) {
                    out.add(item);
                }
            }
        } catch (IOException | RuntimeException ex) {
            // an unreadable folder gives a partial inventory
        }
    }

    private Item describe(Path jar, String defaultLoader) {
        try {
            long size = Files.size(jar);
            long mtime = Files.getLastModifiedTime(jar).toMillis();
            String cacheKey = jar.toAbsolutePath() + "|" + size + "|" + mtime;
            Item cached = cache.get(cacheKey);
            if (cached != null) {
                return cached;
            }
            String name = "";
            String version = "";
            String loader = defaultLoader;
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                String yml = text(zip, "paper-plugin.yml");
                if (yml.isEmpty()) {
                    yml = text(zip, "plugin.yml");
                }
                String fabric = text(zip, "fabric.mod.json");
                String neo = text(zip, "META-INF/neoforge.mods.toml");
                String forge = text(zip, "META-INF/mods.toml");
                if (!yml.isEmpty()) {
                    name = first(YAML_NAME, yml);
                    version = first(YAML_VERSION, yml);
                    loader = "bukkit";
                } else if (!fabric.isEmpty()) {
                    Map<String, Object> m = McpJson.parseObject(fabric);
                    name = str(m.get("name"));
                    if (name.isEmpty()) {
                        name = str(m.get("id"));
                    }
                    version = str(m.get("version"));
                    loader = "fabric";
                } else if (!neo.isEmpty() || !forge.isEmpty()) {
                    String toml = neo.isEmpty() ? forge : neo;
                    name = first(TOML_NAME, toml);
                    if (name.isEmpty()) {
                        name = first(TOML_ID, toml);
                    }
                    version = first(TOML_VERSION, toml);
                    if (version.startsWith("${")) {
                        version = "";
                    }
                    loader = neo.isEmpty() ? "forge" : "neoforge";
                }
            } catch (IOException | RuntimeException ex) {
                // not a readable jar: still list it by file name, without a version
            }
            String file = jar.getFileName().toString();
            if (name.isEmpty()) {
                name = file.replaceAll("(?i)\\.jar$", "");
            }
            Item item = new Item(name, version, size <= MAX_HASHED_BYTES ? sha256(jar) : "", loader, file);
            if (cache.size() > 2_000) {
                cache.clear();
            }
            cache.put(cacheKey, item);
            return item;
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    private static String text(ZipFile zip, String entryName) throws IOException {
        ZipEntry entry = zip.getEntry(entryName);
        if (entry == null || entry.isDirectory() || entry.getSize() > MAX_METADATA_BYTES) {
            return "";
        }
        try (InputStream in = zip.getInputStream(entry)) {
            return new String(in.readNBytes((int) MAX_METADATA_BYTES), StandardCharsets.UTF_8);
        }
    }

    private static String first(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String str(Object o) {
        return o instanceof String s ? s.trim() : "";
    }

    public static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IOException(ex);
        }
    }
}
