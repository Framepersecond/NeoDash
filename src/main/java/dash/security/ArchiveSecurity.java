package dash.security;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class ArchiveSecurity {
    private ArchiveSecurity() {
    }

    public static long copyFileAtomically(InputStream input, Path target, long maxBytes) throws IOException {
        if (input == null || target == null || target.getParent() == null || maxBytes < 1) {
            throw new IOException("Invalid archive extraction target.");
        }
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".neodash-extract-", ".tmp");
        long total = 0L;
        try {
            try (OutputStream output = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw new IOException("Archive entry exceeds the extraction limit.");
                    }
                    output.write(buffer, 0, read);
                }
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return total;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}

