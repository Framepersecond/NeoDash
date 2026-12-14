package dash;

import dash.security.ArchiveSecurity;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Manual NeoDash update: an operator uploads a NeoDash jar, it is staged and verified next to the running jar,
 * then swapped in on request. Restart and stop are separate steps so nothing happens by surprise.
 */
public final class ManualUpdate {

    /** A verified jar waiting next to the running artifact. */
    public record Staged(Path path, String version, long size, String sha256, long uploadedAt, String uploadedBy) {
    }

    private static final long MAX_BYTES = 256L * 1024L * 1024L;
    private static volatile Staged staged;

    private ManualUpdate() {
    }

    public static Staged staged() {
        Staged current = staged;
        if (current != null && !Files.isRegularFile(current.path())) {
            staged = null;
            return null;
        }
        return current;
    }

    /** Version of the running NeoDash, from the jar manifest (falls back to "dev"). */
    public static String runningVersion() {
        String version = NeoDash.class.getPackage() == null ? null : NeoDash.class.getPackage().getImplementationVersion();
        return version == null || version.isBlank() ? "dev" : version.trim();
    }

    /** The jar NeoDash runs from, or null when it does not run from a jar (IDE / class folders). */
    public static Path runningJar() {
        try {
            URL location = NeoDash.class.getProtectionDomain().getCodeSource().getLocation();
            if (location == null) return null;
            Path path = Path.of(location.toURI()).toAbsolutePath().normalize();
            return Files.isRegularFile(path) && path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar") ? path : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /** Stores and verifies an uploaded jar. Throws with a readable message when the file is not a NeoDash jar. */
    public static synchronized Staged stage(InputStream body, String uploadedBy) throws IOException {
        Path running = runningJar();
        if (running == null) {
            throw new IOException("NeoDash is not running from a jar file, so it cannot replace itself.");
        }
        Path target = running.resolveSibling("NeoDash-manual-update.jar");
        Files.deleteIfExists(target);
        ArchiveSecurity.copyFileAtomically(body, target, MAX_BYTES);
        try {
            String version = verify(target);
            Staged result = new Staged(target, version, Files.size(target), sha256(target), System.currentTimeMillis(),
                    uploadedBy == null ? "" : uploadedBy);
            staged = result;
            return result;
        } catch (IOException ex) {
            Files.deleteIfExists(target);
            throw ex;
        }
    }

    public static synchronized void discard() throws IOException {
        Staged current = staged;
        staged = null;
        if (current != null) {
            Files.deleteIfExists(current.path());
        }
    }

    /** Replaces the running jar with the staged one (a copy of the old jar is kept as NeoDash-previous.jar). */
    public static synchronized String install() throws IOException {
        Staged current = staged();
        if (current == null) {
            throw new IOException("No uploaded update is waiting. Upload a NeoDash jar first.");
        }
        Path running = runningJar();
        if (running == null) {
            throw new IOException("NeoDash is not running from a jar file, so it cannot replace itself.");
        }
        verify(current.path());
        Files.copy(running, running.resolveSibling("NeoDash-previous.jar"), StandardCopyOption.REPLACE_EXISTING);
        try {
            Files.move(current.path(), running, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(current.path(), running, StandardCopyOption.REPLACE_EXISTING);
        }
        staged = null;
        GithubUpdater.UPDATE_READY = true;
        return current.version();
    }

    static String verify(Path jarPath) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Manifest manifest = jar.getManifest();
            if (manifest == null) {
                throw new IOException("This file has no manifest, so it is not a NeoDash jar.");
            }
            if (!"dash.NeoDash".equals(manifest.getMainAttributes().getValue("Main-Class")) || jar.getEntry("dash/NeoDash.class") == null) {
                throw new IOException("This jar is not NeoDash. Dash, FabricDash and ForgeDash jars belong on the servers, not here.");
            }
            String version = manifest.getMainAttributes().getValue("Implementation-Version");
            if (version == null || version.isBlank()) {
                throw new IOException("This NeoDash jar does not declare its version.");
            }
            if (jar.getEntry("web/dash-m3.js") == null) {
                throw new IOException("This NeoDash jar is incomplete (web assets are missing).");
            }
            return version.trim();
        } catch (java.util.zip.ZipException ex) {
            throw new IOException("The upload is not a valid jar file.");
        }
    }

    private static String sha256(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IOException(ex);
        }
    }

    /** -1 when a is older than b, 0 equal, 1 newer (numeric parts only). */
    public static int compare(String a, String b) {
        String[] x = (a == null ? "" : a.replaceAll("[^0-9.]", "")).split("\\.");
        String[] y = (b == null ? "" : b.replaceAll("[^0-9.]", "")).split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length ? part(x[i]) : 0L;
            long q = i < y.length ? part(y[i]) : 0L;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    /** One numeric version part; absurdly long parts (a crafted version) saturate instead of throwing. */
    private static long part(String digits) {
        if (digits == null || digits.isEmpty()) {
            return 0L;
        }
        if (digits.length() > 15) {
            return Long.MAX_VALUE;
        }
        return Long.parseLong(digits);
    }
}
