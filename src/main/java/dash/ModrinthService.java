package dash;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ModrinthService {

    private static final String API_BASE = "https://api.modrinth.com/v2";
    private static final String USER_AGENT = "NeoDash/2.5 (https://github.com/Framepersecond/NeoDash)";
    private static final Pattern EXPLICIT_MC_VERSION = Pattern.compile(
            "(?:^|[-_])mc([0-9]+(?:\\.[0-9]+){1,2})(?=[-_+.])",
            Pattern.CASE_INSENSITIVE);

    public String getModpackDownloadUrl(String slug, String mcVersion) {
        return getModpackFile(slug, mcVersion, "latest")
                .map(ModpackFile::downloadUrl)
                .orElseThrow(() -> new IllegalArgumentException("No compatible Modrinth file found for slug: " + slug));
    }

    public Optional<ModpackFile> getModpackFile(String slug, String mcVersion, String preferredVersion) {
        String normalizedSlug = trimToEmpty(slug);
        if (normalizedSlug.isBlank()) {
            return Optional.empty();
        }

        String requestedMcVersion = trimToEmpty(mcVersion);
        String requestedVersion = trimToEmpty(preferredVersion);
        boolean latest = requestedVersion.isBlank() || "latest".equalsIgnoreCase(requestedVersion);

        JsonArray versions = fetchVersions(normalizedSlug);
        for (JsonElement element : versions) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject versionObj = element.getAsJsonObject();
            if (!isVersionCompatible(versionObj, requestedMcVersion)) {
                continue;
            }
            if (!latest) {
                String versionNumber = getString(versionObj, "version_number");
                String versionName = getString(versionObj, "name");
                String lowerRequested = requestedVersion.toLowerCase(Locale.ROOT);
                if (!versionNumber.toLowerCase(Locale.ROOT).contains(lowerRequested)
                        && !versionName.toLowerCase(Locale.ROOT).contains(lowerRequested)) {
                    continue;
                }
            }

            Optional<ModpackFile> file = selectPreferredFile(versionObj);
            if (file.isPresent()) {
                return file;
            }
        }
        return Optional.empty();
    }

    /**
     * Resolves a release JAR for one exact loader and Minecraft version. The
     * Modrinth query is filtered server-side and every result is validated again
     * locally so an incompatible "latest" artifact can never be used as fallback.
     */
    public Optional<ProjectJarFile> getCompatibleProjectJar(String project, String loader,
            String mcVersion, String artifactPrefix) {
        String normalizedProject = trimToEmpty(project);
        String normalizedLoader = trimToEmpty(loader).toLowerCase(Locale.ROOT);
        String normalizedMcVersion = trimToEmpty(mcVersion);
        if (normalizedProject.isBlank() || normalizedLoader.isBlank() || normalizedMcVersion.isBlank()) {
            return Optional.empty();
        }
        JsonArray versions = fetchVersions(normalizedProject, normalizedLoader, normalizedMcVersion);
        return selectCompatibleProjectJar(
                versions, normalizedLoader, normalizedMcVersion, trimToEmpty(artifactPrefix));
    }

    static Optional<ProjectJarFile> selectCompatibleProjectJar(JsonArray versions, String loader,
            String mcVersion, String artifactPrefix) {
        if (versions == null) {
            return Optional.empty();
        }
        List<JsonObject> ordered = new ArrayList<>();
        for (JsonElement element : versions) {
            if (element.isJsonObject()) {
                ordered.add(element.getAsJsonObject());
            }
        }
        ordered.sort(Comparator.comparing(
                (JsonObject version) -> getStringValue(version, "date_published"),
                Comparator.reverseOrder()));

        for (JsonObject version : ordered) {
            if (!"release".equalsIgnoreCase(getStringValue(version, "version_type"))
                    || !arrayContains(version, "loaders", loader)
                    || !arrayContains(version, "game_versions", mcVersion)) {
                continue;
            }
            Optional<ProjectJarFile> file = selectProjectJarFile(version, mcVersion, artifactPrefix);
            if (file.isPresent()) {
                return file;
            }
        }
        return Optional.empty();
    }

    private static Optional<ProjectJarFile> selectProjectJarFile(JsonObject version, String mcVersion,
            String artifactPrefix) {
        if (!version.has("files") || !version.get("files").isJsonArray()) {
            return Optional.empty();
        }
        ProjectJarFile exactPrimary = null;
        ProjectJarFile exactFallback = null;
        ProjectJarFile genericPrimary = null;
        ProjectJarFile genericFallback = null;
        String normalizedPrefix = artifactPrefix.toLowerCase(Locale.ROOT);

        for (JsonElement element : version.getAsJsonArray("files")) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject file = element.getAsJsonObject();
            String filename = getStringValue(file, "filename");
            String lower = filename.toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".jar") || lower.contains("sources") || lower.contains("javadoc")
                    || lower.contains("-dev") || lower.contains("-shadow")) {
                continue;
            }
            if (!normalizedPrefix.isBlank() && !lower.startsWith(normalizedPrefix)) {
                continue;
            }

            Matcher versionMarker = EXPLICIT_MC_VERSION.matcher(lower);
            boolean hasExplicitVersion = versionMarker.find();
            boolean exactVersion = hasExplicitVersion && mcVersion.equalsIgnoreCase(versionMarker.group(1));
            if (hasExplicitVersion && !exactVersion) {
                continue;
            }

            ProjectJarFile candidate = toProjectJarFile(version, file);
            if (candidate == null) {
                continue;
            }
            boolean primary = file.has("primary") && file.get("primary").isJsonPrimitive()
                    && file.get("primary").getAsBoolean();
            if (exactVersion) {
                if (primary) exactPrimary = candidate;
                else if (exactFallback == null) exactFallback = candidate;
            } else {
                if (primary) genericPrimary = candidate;
                else if (genericFallback == null) genericFallback = candidate;
            }
        }
        return Optional.ofNullable(exactPrimary != null ? exactPrimary
                : exactFallback != null ? exactFallback
                : genericPrimary != null ? genericPrimary
                : genericFallback);
    }

    private static ProjectJarFile toProjectJarFile(JsonObject version, JsonObject file) {
        String url = getStringValue(file, "url");
        String filename = getStringValue(file, "filename");
        JsonObject hashes = file.has("hashes") && file.get("hashes").isJsonObject()
                ? file.getAsJsonObject("hashes") : null;
        String sha512 = getStringValue(hashes, "sha512").toLowerCase(Locale.ROOT);
        String sha1 = getStringValue(hashes, "sha1").toLowerCase(Locale.ROOT);
        if (url.isBlank() || filename.isBlank() || !sha512.matches("[a-f0-9]{128}")) {
            return null;
        }
        if (!sha1.isBlank() && !sha1.matches("[a-f0-9]{40}")) {
            return null;
        }
        return new ProjectJarFile(url, filename, getStringValue(version, "version_number"),
                getStringValue(version, "id"), sha512, sha1);
    }

    private static boolean arrayContains(JsonObject object, String key, String expected) {
        if (object == null || !object.has(key) || !object.get(key).isJsonArray()) {
            return false;
        }
        for (JsonElement element : object.getAsJsonArray(key)) {
            if (element.isJsonPrimitive() && expected.equalsIgnoreCase(element.getAsString())) {
                return true;
            }
        }
        return false;
    }

    private JsonArray fetchVersions(String slug) {
        return fetchVersions(slug, null, null);
    }

    private JsonArray fetchVersions(String slug, String loader, String mcVersion) {
        HttpURLConnection connection = null;
        try {
            StringBuilder endpoint = new StringBuilder(API_BASE)
                    .append("/project/")
                    .append(URLEncoder.encode(slug, StandardCharsets.UTF_8))
                    .append("/version");
            if (loader != null && mcVersion != null) {
                endpoint.append("?loaders=")
                        .append(encodeJsonArray(loader))
                        .append("&game_versions=")
                        .append(encodeJsonArray(mcVersion));
            }
            URL url = new URL(endpoint.toString());
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", USER_AGENT);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Modrinth API returned HTTP " + status);
            }
            try (InputStream in = connection.getInputStream()) {
                String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                JsonElement root = JsonParser.parseString(body);
                if (!root.isJsonArray()) {
                    throw new IllegalStateException("Unexpected Modrinth response shape.");
                }
                return root.getAsJsonArray();
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to query Modrinth: " + ex.getMessage(), ex);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String encodeJsonArray(String value) {
        JsonArray values = new JsonArray();
        values.add(value);
        return URLEncoder.encode(values.toString(), StandardCharsets.UTF_8);
    }

    private boolean isVersionCompatible(JsonObject versionObj, String mcVersion) {
        if (mcVersion == null || mcVersion.isBlank()) {
            return true;
        }
        JsonArray gameVersions = versionObj.has("game_versions") && versionObj.get("game_versions").isJsonArray()
                ? versionObj.getAsJsonArray("game_versions")
                : new JsonArray();
        for (JsonElement element : gameVersions) {
            if (mcVersion.equalsIgnoreCase(element.getAsString())) {
                return true;
            }
        }
        return false;
    }

    private Optional<ModpackFile> selectPreferredFile(JsonObject versionObj) {
        if (!versionObj.has("files") || !versionObj.get("files").isJsonArray()) {
            return Optional.empty();
        }
        JsonArray files = versionObj.getAsJsonArray("files");
        ModpackFile fallbackZip = null;

        for (JsonElement fileElement : files) {
            if (!fileElement.isJsonObject()) {
                continue;
            }
            JsonObject fileObj = fileElement.getAsJsonObject();
            String filename = getString(fileObj, "filename");
            String url = getString(fileObj, "url");
            if (filename.isBlank() || url.isBlank()) {
                continue;
            }

            String lower = filename.toLowerCase(Locale.ROOT);
            String versionNumber = getString(versionObj, "version_number");
            if (lower.endsWith(".mrpack")) {
                return Optional.of(new ModpackFile(url, filename, versionNumber, true));
            }
            if (lower.endsWith(".zip") && fallbackZip == null) {
                fallbackZip = new ModpackFile(url, filename, versionNumber, false);
            }
        }

        return Optional.ofNullable(fallbackZip);
    }

    private String getString(JsonObject obj, String key) {
        return getStringValue(obj, key);
    }

    private static String getStringValue(JsonObject obj, String key) {
        if (obj == null || key == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return "";
        }
        JsonElement value = obj.get(key);
        return value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    public record ModpackFile(String downloadUrl, String fileName, String versionLabel, boolean mrpack) {
    }

    public record ProjectJarFile(String downloadUrl, String fileName, String versionLabel,
            String versionId, String sha512, String sha1) {
    }
}
