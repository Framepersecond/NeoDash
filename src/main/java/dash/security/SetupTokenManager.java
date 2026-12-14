package dash.security;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Properties;
import java.util.Set;

public final class SetupTokenManager {
    private static final String TOKEN_KEY = "token";
    private static final String EXPIRES_AT_KEY = "expires_at";
    private static final Set<PosixFilePermission> OWNER_ONLY = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE);

    private final Path tokenFile;
    private final Duration ttl;
    private final Clock clock;
    private final SecureRandom secureRandom;

    public SetupTokenManager(Path tokenFile, Duration ttl) {
        this(tokenFile, ttl, Clock.systemUTC(), new SecureRandom());
    }

    SetupTokenManager(Path tokenFile, Duration ttl, Clock clock, SecureRandom secureRandom) {
        if (tokenFile == null) {
            throw new IllegalArgumentException("tokenFile is required");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        this.tokenFile = tokenFile.toAbsolutePath().normalize();
        this.ttl = ttl;
        this.clock = clock;
        this.secureRandom = secureRandom;
    }

    public Path tokenFile() {
        return tokenFile;
    }

    public synchronized long ensureTokenFile() throws IOException {
        TokenRecord existing = readToken();
        long now = clock.millis();
        if (existing != null && existing.expiresAt() > now) {
            enforceOwnerOnlyPermissions(tokenFile);
            return existing.expiresAt();
        }
        return writeFreshToken(now);
    }

    public synchronized boolean consumeIfValid(String submittedToken) throws IOException {
        if (submittedToken == null || submittedToken.isBlank()) {
            return false;
        }
        TokenRecord stored = readToken();
        if (stored == null) {
            return false;
        }
        if (stored.expiresAt() <= clock.millis()) {
            Files.deleteIfExists(tokenFile);
            return false;
        }
        boolean matches = MessageDigest.isEqual(
                stored.token().getBytes(StandardCharsets.UTF_8),
                submittedToken.trim().getBytes(StandardCharsets.UTF_8));
        if (matches) {
            Files.deleteIfExists(tokenFile);
        }
        return matches;
    }

    public synchronized long regenerate() throws IOException {
        Files.deleteIfExists(tokenFile);
        return writeFreshToken(clock.millis());
    }

    public synchronized void invalidate() throws IOException {
        Files.deleteIfExists(tokenFile);
    }

    private long writeFreshToken(long now) throws IOException {
        Path parent = tokenFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        byte[] random = new byte[32];
        secureRandom.nextBytes(random);
        long expiresAt = Math.addExact(now, ttl.toMillis());

        Properties properties = new Properties();
        properties.setProperty(TOKEN_KEY, Base64.getUrlEncoder().withoutPadding().encodeToString(random));
        properties.setProperty(EXPIRES_AT_KEY, Long.toString(expiresAt));

        String prefix = tokenFile.getFileName() == null ? "setup-token" : tokenFile.getFileName().toString();
        Path temporary = Files.createTempFile(parent, prefix + ".", ".tmp");
        try {
            enforceOwnerOnlyPermissions(temporary);
            try (OutputStream output = Files.newOutputStream(temporary)) {
                properties.store(output, "NeoDash one-time setup token");
            }
            try {
                Files.move(temporary, tokenFile, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, tokenFile, StandardCopyOption.REPLACE_EXISTING);
            }
            enforceOwnerOnlyPermissions(tokenFile);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return expiresAt;
    }

    private TokenRecord readToken() throws IOException {
        if (!Files.isRegularFile(tokenFile)) {
            return null;
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(tokenFile)) {
            properties.load(input);
        }
        String token = properties.getProperty(TOKEN_KEY, "").trim();
        String expiresAtRaw = properties.getProperty(EXPIRES_AT_KEY, "").trim();
        if (token.isBlank() || expiresAtRaw.isBlank()) {
            return null;
        }
        try {
            return new TokenRecord(token, Long.parseLong(expiresAtRaw));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void enforceOwnerOnlyPermissions(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, OWNER_ONLY);
        } catch (UnsupportedOperationException ignored) {
            // Windows and some filesystems do not expose POSIX modes.
        }
    }

    private record TokenRecord(String token, long expiresAt) {
    }
}
