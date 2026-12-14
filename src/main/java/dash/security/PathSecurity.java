package dash.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

public final class PathSecurity {
    private PathSecurity() {
    }

    public static Path resolveContained(Path rootPath, String relativePath) {
        if (rootPath == null) {
            return null;
        }
        String raw = relativePath == null ? "" : relativePath.replace('\\', '/');
        Path relative;
        try {
            relative = Path.of(raw);
        } catch (RuntimeException ignored) {
            return null;
        }
        if (relative.isAbsolute()) {
            return null;
        }
        for (Path segment : relative) {
            if ("..".equals(segment.toString())) {
                return null;
            }
        }

        Path root = rootPath.toAbsolutePath().normalize();
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root)) {
            return null;
        }

        try {
            Path realRoot = root.toRealPath();
            Path nearestExisting = candidate;
            while (nearestExisting != null && !Files.exists(nearestExisting, LinkOption.NOFOLLOW_LINKS)) {
                nearestExisting = nearestExisting.getParent();
            }
            if (nearestExisting == null || !nearestExisting.toRealPath().startsWith(realRoot)) {
                return null;
            }
            return candidate;
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }
}
