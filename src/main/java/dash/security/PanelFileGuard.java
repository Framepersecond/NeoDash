package dash.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Keeps NeoDash's own data out of reach of the web file manager.
 *
 * <p>The panel keeps password hashes, sessions' backing data, bridge secrets and every database in its data root.
 * The file manager works on a whole server folder, so when a server folder is the data root or contains it, an
 * account that only has the files permission could otherwise download those files or overwrite them (for example to
 * plant its own admin). Administrators configure the panel through its own pages, never through the file manager.
 *
 * <p>Layouts: a server folder strictly inside the data root (the default, data root = working directory and servers
 * in subfolders) never touches panel data; a server folder equal to the data root exposes only the panel's reserved
 * top-level files; a server folder that contains the data root must not reach anything below it.
 */
public final class PanelFileGuard {
    private PanelFileGuard() {
    }

    /** True when {@code candidate} (inside {@code serverRoot}) is panel data that the file manager must not touch. */
    public static boolean isPanelData(Path dataRoot, Path serverRoot, Path candidate) {
        if (dataRoot == null || serverRoot == null || candidate == null) {
            return false;
        }
        Path data = real(dataRoot);
        Path root = real(serverRoot);
        Path target = real(candidate);
        if (data == null || root == null || target == null) {
            // Cannot prove the path is outside the panel data: refuse it.
            return true;
        }
        if (root.equals(data)) {
            Path parent = target.getParent();
            return parent != null && parent.equals(data) && reservedName(target.getFileName());
        }
        if (root.startsWith(data)) {
            return false;
        }
        if (data.startsWith(root)) {
            return target.startsWith(data);
        }
        return false;
    }

    /** True when {@code folder} is the panel's data folder or one of its parents. */
    public static boolean containsPanelData(Path dataRoot, Path folder) {
        if (dataRoot == null || folder == null) {
            return false;
        }
        Path data = real(dataRoot);
        Path target = real(folder);
        return data == null || target == null || data.startsWith(target);
    }

    private static boolean reservedName(Path fileName) {
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".db") || name.endsWith(".db-wal") || name.endsWith(".db-shm")
                || name.endsWith(".db-journal") || name.equals("setup.token") || name.equals("setup.completed")
                || name.equals("config.yml");
    }

    /** Real path of the nearest existing ancestor plus the remaining (not yet existing) segments. */
    private static Path real(Path path) {
        try {
            Path absolute = path.toAbsolutePath().normalize();
            Path existing = absolute;
            while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                existing = existing.getParent();
            }
            if (existing == null) {
                return absolute;
            }
            Path resolved = existing.toRealPath();
            return resolved.resolve(existing.relativize(absolute)).normalize();
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }
}
