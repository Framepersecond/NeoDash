package dash;

import dash.security.ReleaseAssetVerifier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.logging.Logger;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

public class GithubUpdater {

    public static volatile boolean UPDATE_READY = false;
    public static volatile String LATEST_DASH_VERSION = "unknown";
    public static volatile String LATEST_FABRICDASH_VERSION = "unknown";
    public static volatile String LATEST_FORGEDASH_VERSION = "unknown";
    public static volatile String LATEST_NEODASH_VERSION = "unknown";
    public static volatile boolean UPDATE_AVAILABLE = false;
    /** Epoch millis of the last NeoDash release check that got an answer (0 = none yet); read by the security check. */
    public static volatile long LAST_CHECK_AT = 0L;
    /** Whether the update check is switched on (set by the first check); read by the security check. */
    public static volatile boolean CHECK_ENABLED = true;

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(20);

    private final Logger logger;
    private final Executor executor;
    private final boolean enabled;
    private final String repository;
    private final String token;
    private final String dashToken;
    private volatile long rateLimitBackoffUntilMs;

    public GithubUpdater(Logger logger, Executor executor, boolean enabled, String repository, String token,
            String dashToken) {
        this.logger = logger;
        this.executor = executor;
        this.enabled = enabled;
        this.repository = repository == null ? "" : repository.trim();
        this.token = token == null ? "" : token.trim();
        this.dashToken = dashToken == null ? "" : dashToken.trim();
    }

    public CompletableFuture<Void> checkForUpdates(String currentVersion) {
        return CompletableFuture.runAsync(() -> {
            CHECK_ENABLED = enabled && !repository.isBlank();
            if (!enabled) {
                UPDATE_AVAILABLE = false;
                return;
            }
            if (repository.isBlank()) {
                logger.warning("[Updater] updater.github-repo is not configured. Skipping update check.");
                UPDATE_AVAILABLE = false;
                return;
            }
            try {
                ReleaseFetchResult result = fetchLatestRelease(repository, token);
                JsonObject release = result.release();
                if (release == null) {
                    return;
                }

                String latestTag = release.has("tag_name") ? release.get("tag_name").getAsString() : "";
                String latestVersion = normalizeVersion(latestTag);
                String runningVersion = normalizeVersion(currentVersion);
                LATEST_NEODASH_VERSION = latestVersion.isBlank() ? "unknown" : latestVersion;

                UPDATE_AVAILABLE = isNewerVersion(latestVersion, runningVersion);
                LAST_CHECK_AT = System.currentTimeMillis();
                if (!UPDATE_AVAILABLE) {
                    logger.info("[Updater] NeoDash is up to date (current=" + runningVersion + ", latest=" + latestVersion
                            + ").");
                }
            } catch (Exception ex) {
                logger.warning("[Updater] Update check failed: " + ex.getMessage());
                UPDATE_AVAILABLE = false;
            }
        }, executor);
    }

    public synchronized DownloadResult downloadLatestNeoDashUpdate(String currentVersion) {
        if (!enabled) {
            return new DownloadResult(false, "Updater is disabled.");
        }
        if (repository.isBlank()) {
            return new DownloadResult(false, "updater.github-repo is not configured.");
        }
        try {
            ReleaseFetchResult result = fetchLatestRelease(repository, token);
            JsonObject release = result.release();
            String latestTag = release.has("tag_name") ? release.get("tag_name").getAsString() : "";
            String latestVersion = normalizeVersion(latestTag);
            String runningVersion = normalizeVersion(currentVersion);
            LATEST_NEODASH_VERSION = latestVersion.isBlank() ? "unknown" : latestVersion;
            UPDATE_AVAILABLE = isNewerVersion(latestVersion, runningVersion);

            if (!UPDATE_AVAILABLE) {
                return new DownloadResult(false, "NeoDash is already up to date.");
            }

            AssetInfo asset = findJarAsset(release, "NeoDash", latestVersion);
            if (asset == null || asset.apiUrl().isBlank()) {
                return new DownloadResult(false, "Latest NeoDash release has no matching NeoDash "
                        + latestVersion + " .jar asset to download.");
            }

            Path runningArtifact = resolveRunningArtifactPath();
            if (runningArtifact == null
                    || !runningArtifact.toString().toLowerCase(Locale.ROOT).endsWith(".jar")
                    || !Files.isRegularFile(runningArtifact)) {
                logger.warning("[Updater] Running artifact is not a .jar file (Path: "
                        + (runningArtifact == null ? "unknown" : runningArtifact)
                        + "). Skipping self-replace.");
                return new DownloadResult(false, "Running artifact is not a .jar file.");
            }

            Path tempJar = runningArtifact.getParent().resolve("NeoDash-update.jar");
            String authToken = result.usedAuthenticatedRequest() ? token : "";
            downloadJarAsset(asset.apiUrl(), tempJar, authToken);
            ReleaseAssetVerifier.verifySha256(tempJar, asset.digest());
            validateDownloadedNeoDashJar(tempJar, latestVersion);
            moveReplacing(tempJar, runningArtifact);
            UPDATE_READY = true;
            return new DownloadResult(true, "Update downloaded and applied! Please restart NeoDash.");
        } catch (Exception ex) {
            return new DownloadResult(false, "Download failed: " + ex.getMessage());
        }
    }

    public String getLatestDashVersion() {
        try {
            ReleaseFetchResult result = fetchLatestRelease("Framepersecond/Dash", dashToken);
            JsonObject release = result.release();
            String tag = release != null && release.has("tag_name") && !release.get("tag_name").isJsonNull()
                    ? release.get("tag_name").getAsString()
                    : "";
            String normalized = normalizeVersion(tag);
            LATEST_DASH_VERSION = normalized.isBlank() ? "unknown" : normalized;
        } catch (Exception ex) {
            logger.fine("[Updater] Failed to refresh latest Dash version: " + ex.getMessage());
            LATEST_DASH_VERSION = "unknown";
        }
        return LATEST_DASH_VERSION;
    }

    public String getLatestFabricDashVersion() {
        try {
            ReleaseFetchResult result = fetchLatestRelease("Framepersecond/FabricDash", dashToken);
            JsonObject release = result.release();
            String tag = release != null && release.has("tag_name") && !release.get("tag_name").isJsonNull()
                    ? release.get("tag_name").getAsString()
                    : "";
            String normalized = normalizeVersion(tag);
            LATEST_FABRICDASH_VERSION = normalized.isBlank() ? "unknown" : normalized;
        } catch (Exception ex) {
            logger.fine("[Updater] Failed to refresh latest FabricDash version: " + ex.getMessage());
            LATEST_FABRICDASH_VERSION = "unknown";
        }
        return LATEST_FABRICDASH_VERSION;
    }

    public String getLatestForgeDashVersion() {
        try {
            ReleaseFetchResult result = fetchLatestRelease("Framepersecond/ForgeDash", dashToken);
            JsonObject release = result.release();
            String tag = release != null && release.has("tag_name") && !release.get("tag_name").isJsonNull()
                    ? release.get("tag_name").getAsString()
                    : "";
            String normalized = normalizeVersion(tag);
            LATEST_FORGEDASH_VERSION = normalized.isBlank() ? "unknown" : normalized;
        } catch (Exception ex) {
            logger.fine("[Updater] Failed to refresh latest ForgeDash version: " + ex.getMessage());
            LATEST_FORGEDASH_VERSION = "unknown";
        }
        return LATEST_FORGEDASH_VERSION;
    }

    public static boolean isKnownVersion(String version) {
        if (version == null || version.isBlank()) {
            return false;
        }
        String normalized = normalizeForCompare(version);
        return !normalized.isBlank() && !"unknown".equalsIgnoreCase(version.trim());
    }

    public static boolean isVersionOutdated(String current, String latest) {
        if (!isKnownVersion(current) || !isKnownVersion(latest)) {
            return false;
        }
        return compareVersions(current, latest) < 0;
    }

    public void downloadLatestDashJar(Path destination) {
        if (destination == null) {
            throw new IllegalArgumentException("Destination path is required");
        }

        Path temporary = destination.resolveSibling(destination.getFileName() + ".download");
        try {
            ReleaseFetchResult result = fetchLatestRelease("Framepersecond/Dash", dashToken);
            JsonObject release = result.release();
            AssetInfo asset = findJarAsset(release, "Dash", "");
            if (asset == null || asset.apiUrl().isBlank()) {
                throw new IllegalStateException("Latest Framepersecond/Dash release has no .jar asset");
            }
            String authToken = result.usedAuthenticatedRequest() ? dashToken : "";
            downloadJarAsset(asset.apiUrl(), temporary, authToken);
            ReleaseAssetVerifier.verifySha256(temporary, asset.digest());
            moveReplacing(temporary, destination);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to download latest Dash.jar: " + ex.getMessage(), ex);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
            }
        }
    }

    private void moveReplacing(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private ReleaseFetchResult fetchLatestRelease(String repo, String authToken) throws IOException {
        String endpoint = "https://api.github.com/repos/" + repo + "/releases/latest";
        boolean shouldUseAuth = isConfiguredToken(authToken);
        if (shouldUseAuth) {
            try {
                JsonObject release = requestLatestRelease(endpoint, authToken, true);
                return new ReleaseFetchResult(release, true);
            } catch (HttpStatusException ex) {
                if (ex.statusCode == 401) {
                    logger.warning(
                            "Configured GitHub token is invalid/revoked. Falling back to unauthenticated public API request.");
                    JsonObject fallback = requestLatestRelease(endpoint, "", false);
                    return new ReleaseFetchResult(fallback, false);
                }
                throw ex;
            }
        }
        JsonObject release = requestLatestRelease(endpoint, "", false);
        return new ReleaseFetchResult(release, false);
    }

    private JsonObject requestLatestRelease(String endpoint, String authToken, boolean withAuth) throws IOException {
        long now = System.currentTimeMillis();
        if (now < rateLimitBackoffUntilMs) {
            throw new IOException("GitHub API rate limit active until epoch-second " + (rateLimitBackoffUntilMs / 1000));
        }

        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(endpoint).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout((int) CONNECT_TIMEOUT.toMillis());
            connection.setReadTimeout((int) READ_TIMEOUT.toMillis());
            if (withAuth && isConfiguredToken(authToken)) {
                connection.setRequestProperty("Authorization", "Bearer " + authToken);
            }
            connection.setRequestProperty("Accept", "application/vnd.github.v3+json");
            connection.setRequestProperty("User-Agent", "NeoDash-Updater");

            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                String errorBody = readBody(connection.getErrorStream());
                String remaining = connection.getHeaderField("X-RateLimit-Remaining");
                String reset = connection.getHeaderField("X-RateLimit-Reset");
                HttpStatusException ex = new HttpStatusException(code,
                        "GitHub releases/latest returned HTTP " + code + " (" + safe(errorBody) + ")",
                        remaining, reset);
                if (code == 403 || code == 429) {
                    applyRateLimitBackoff(ex);
                }
                throw ex;
            }

            String body;
            try (InputStream in = connection.getInputStream()) {
                body = readBody(in);
            }
            JsonElement parsed = JsonParser.parseString(body);
            if (!parsed.isJsonObject()) {
                throw new IOException("GitHub releases/latest returned invalid JSON");
            }
            return parsed.getAsJsonObject();
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private String findJarAssetApiUrl(JsonObject release) {
        AssetInfo asset = findJarAsset(release, "", "");
        return asset == null ? null : asset.apiUrl();
    }

    private AssetInfo findJarAsset(JsonObject release, String expectedProduct, String expectedVersion) {
        if (release == null || !release.has("assets") || !release.get("assets").isJsonArray()) {
            return null;
        }

        String product = expectedProduct == null ? "" : expectedProduct.trim().toLowerCase(Locale.ROOT);
        String version = normalizeVersion(expectedVersion);
        boolean requireProduct = !product.isBlank();
        boolean requireVersion = !version.isBlank() && !"0".equals(version);
        JsonArray assets = release.getAsJsonArray("assets");
        for (JsonElement assetElement : assets) {
            if (!assetElement.isJsonObject()) {
                continue;
            }
            JsonObject asset = assetElement.getAsJsonObject();
            String name = asset.has("name") ? asset.get("name").getAsString() : "";
            String lowerName = name.toLowerCase(Locale.ROOT);
            if (!lowerName.endsWith(".jar") || !asset.has("url")) {
                continue;
            }
            if (requireProduct && !lowerName.contains(product)) {
                continue;
            }
            if (requireVersion && !lowerName.contains(version.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String digest = asset.has("digest") && !asset.get("digest").isJsonNull()
                    ? asset.get("digest").getAsString()
                    : "";
            return new AssetInfo(name, asset.get("url").getAsString(), digest);
        }
        return null;
    }

    private void validateDownloadedNeoDashJar(Path jarPath, String expectedVersion) throws IOException {
        String normalizedExpected = normalizeVersion(expectedVersion);
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Manifest manifest = jar.getManifest();
            if (manifest == null) {
                throw new IOException("Downloaded NeoDash jar has no manifest.");
            }
            String mainClass = manifest.getMainAttributes().getValue("Main-Class");
            if (!"dash.NeoDash".equals(mainClass)) {
                throw new IOException("Downloaded jar is not a NeoDash application jar.");
            }
            String implementationVersion = manifest.getMainAttributes().getValue("Implementation-Version");
            if (implementationVersion == null || implementationVersion.isBlank()) {
                throw new IOException("Downloaded NeoDash jar has no Implementation-Version.");
            }
            String normalizedActual = normalizeVersion(implementationVersion);
            if (!normalizedExpected.equals(normalizedActual)) {
                throw new IOException("Downloaded NeoDash jar version " + normalizedActual
                        + " does not match latest release " + normalizedExpected + ".");
            }
        }
    }

    private void downloadJarAsset(String assetApiUrl, Path outputFile) throws IOException {
        downloadJarAsset(assetApiUrl, outputFile, token);
    }

    private void downloadJarAsset(String assetApiUrl, Path outputFile, String authToken) throws IOException {
        if (outputFile.getParent() != null) {
            Files.createDirectories(outputFile.getParent());
        }

        boolean withAuth = isConfiguredToken(authToken);
        try {
            downloadJarAssetOnce(assetApiUrl, outputFile, authToken, withAuth);
        } catch (HttpStatusException ex) {
            if (withAuth && ex.statusCode == 401) {
                logger.warning(
                        "Configured GitHub token is invalid/revoked. Falling back to unauthenticated public API request.");
                downloadJarAssetOnce(assetApiUrl, outputFile, "", false);
                return;
            }
            if (ex.statusCode == 403 || ex.statusCode == 429) {
                applyRateLimitBackoff(ex);
            }
            throw ex;
        }
    }

    private void downloadJarAssetOnce(String assetApiUrl, Path outputFile, String authToken, boolean withAuth)
            throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(assetApiUrl).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout((int) CONNECT_TIMEOUT.toMillis());
            connection.setReadTimeout((int) READ_TIMEOUT.toMillis());
            if (withAuth && isConfiguredToken(authToken)) {
                connection.setRequestProperty("Authorization", "Bearer " + authToken);
            }
            connection.setRequestProperty("Accept", "application/octet-stream");
            connection.setRequestProperty("User-Agent", "NeoDash-Updater");

            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                String errorBody = readBody(connection.getErrorStream());
                String remaining = connection.getHeaderField("X-RateLimit-Remaining");
                String reset = connection.getHeaderField("X-RateLimit-Reset");
                throw new HttpStatusException(code,
                        "GitHub asset download returned HTTP " + code + " (" + safe(errorBody) + ")",
                        remaining, reset);
            }

            try (InputStream in = connection.getInputStream()) {
                Files.copy(in, outputFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private Path resolveRunningArtifactPath() {
        try {
            URL location = GithubUpdater.class.getProtectionDomain().getCodeSource().getLocation();
            if (location == null) {
                return null;
            }
            return Path.of(location.toURI()).toAbsolutePath().normalize();
        } catch (Exception ex) {
            return null;
        }
    }

    private String normalizeVersion(String version) {
        if (version == null) {
            return "0";
        }
        String normalized = version.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            normalized = normalized.substring(1);
        }
        return normalized.isBlank() ? "0" : normalized;
    }

    private static String normalizeForCompare(String version) {
        if (version == null) {
            return "";
        }
        String normalized = version.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            normalized = normalized.substring(1);
        }
        return normalized.replaceAll("[^0-9.]", "");
    }

    private static int compareVersions(String a, String b) {
        String[] aParts = normalizeForCompare(a).split("\\.");
        String[] bParts = normalizeForCompare(b).split("\\.");
        int max = Math.max(aParts.length, bParts.length);
        for (int i = 0; i < max; i++) {
            int av = i < aParts.length ? parseComparablePart(aParts[i]) : 0;
            int bv = i < bParts.length ? parseComparablePart(bParts[i]) : 0;
            if (av < bv) {
                return -1;
            }
            if (av > bv) {
                return 1;
            }
        }
        return 0;
    }

    private static int parseComparablePart(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private boolean isNewerVersion(String latest, String current) {
        String[] latestParts = latest.split("[.-]");
        String[] currentParts = current.split("[.-]");
        int max = Math.max(latestParts.length, currentParts.length);
        for (int i = 0; i < max; i++) {
            int lv = i < latestParts.length ? parseVersionPart(latestParts[i]) : 0;
            int cv = i < currentParts.length ? parseVersionPart(currentParts[i]) : 0;
            if (lv > cv) {
                return true;
            }
            if (lv < cv) {
                return false;
            }
        }
        return false;
    }

    private int parseVersionPart(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        String digits = value.replaceAll("[^0-9]", "");
        if (digits.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private String readBody(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        return new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private String safe(String text) {
        if (text == null || text.isBlank()) {
            return "no details";
        }
        return text.length() > 180 ? text.substring(0, 180) + "..." : text;
    }

    private boolean isConfiguredToken(String candidate) {
        if (candidate == null) {
            return false;
        }
        String value = candidate.trim();
        return !value.isBlank() && !"YOUR_PAT_HERE".equals(value) && !"YOUR_TOKEN_HERE".equals(value);
    }

    private void applyRateLimitBackoff(HttpStatusException ex) {
        if ("0".equals(ex.rateLimitRemaining) || ex.statusCode == 429) {
            long nowMs = System.currentTimeMillis();
            long resetMs = nowMs + 60_000L; // default 60s backoff
            if (ex.rateLimitReset != null && !ex.rateLimitReset.isBlank()) {
                try {
                    resetMs = Long.parseLong(ex.rateLimitReset.trim()) * 1000L;
                } catch (NumberFormatException ignored) {}
            }
            rateLimitBackoffUntilMs = Math.max(rateLimitBackoffUntilMs, resetMs);
            long seconds = Math.max(1L, (rateLimitBackoffUntilMs - nowMs) / 1000L);
            logger.warning("[Updater] GitHub API rate limit hit. Backing off for " + seconds + "s.");
        }
    }

    private record ReleaseFetchResult(JsonObject release, boolean usedAuthenticatedRequest) {
    }

    private record AssetInfo(String name, String apiUrl, String digest) {
    }

    private static final class HttpStatusException extends IOException {
        private final int statusCode;
        private final String rateLimitRemaining;
        private final String rateLimitReset;

        private HttpStatusException(int statusCode, String message) {
            this(statusCode, message, null, null);
        }

        private HttpStatusException(int statusCode, String message, String rateLimitRemaining, String rateLimitReset) {
            super(message);
            this.statusCode = statusCode;
            this.rateLimitRemaining = rateLimitRemaining;
            this.rateLimitReset = rateLimitReset;
        }
    }

    public record DownloadResult(boolean downloaded, String message) {
    }
}
