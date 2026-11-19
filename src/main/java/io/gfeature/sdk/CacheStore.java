package io.gfeature.sdk;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;

final class CacheStore {
    record Entry(Snapshot snapshot, Instant modifiedAt) {}

    private static final class RejectedCacheException extends IllegalArgumentException {
        RejectedCacheException(String message) {
            super(message);
        }

        RejectedCacheException(IllegalArgumentException cause) {
            super(cause.getMessage(), cause);
        }
    }

    private static final Object JVM_LOCK = new Object();
    private final GFeatureConfig config;

    CacheStore(GFeatureConfig config) {
        this.config = config;
    }

    Entry load(Map<String, PublicKey> trustedKeys) {
        if (config.cacheDir() == null) return null;
        if (existingPath() == null) return null;
        try {
            synchronized (JVM_LOCK) {
                Path lockPath = lockPath();
                try (FileChannel lockChannel = FileChannel.open(
                                lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        FileLock ignored = lockChannel.lock()) {
                    setPermissions(lockPath, "rw-r-----");
                    return loadUnlocked(trustedKeys);
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("cannot load snapshot cache", error);
        }
    }

    private Path existingPath() {
        Path path = path();
        if (Files.exists(path)) return path;
        String old = safe(config.project()) + "-" + safe(config.environment()) + ".json";
        if (old.getBytes(StandardCharsets.UTF_8).length > 255) return null;
        Path legacy = config.cacheDir().resolve(old);
        return Files.exists(legacy) ? legacy : null;
    }

    private Entry loadUnlocked(Map<String, PublicKey> trustedKeys) throws IOException {
        Path path = existingPath();
        if (path == null) return null;
        if (path.equals(path())) return readEntry(path, trustedKeys);
        // A legacy writer can replace both the payload and its timestamp under the old lock.
        Path oldLock = path.resolveSibling(path.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(oldLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock ignored = channel.lock()) {
            return Files.exists(path) ? readEntry(path, trustedKeys) : null;
        }
    }

    private Entry readEntry(Path path, Map<String, PublicKey> trustedKeys) {
        try {
            if (Files.size(path) > config.maxPayloadBytes()) {
                throw new RejectedCacheException("cache exceeds " + config.maxPayloadBytes() + " bytes");
            }
            byte[] payload;
            try (InputStream stream = Files.newInputStream(path)) {
                payload = BoundedStreams.read(stream, config.maxPayloadBytes(), "cache");
            }
            Snapshot snapshot = Snapshot.fromJson(payload);
            snapshot.verifyIntegrity(trustedKeys, config.requireSignedSnapshots());
            if (!snapshot.project().equals(config.project()) || !snapshot.environment().equals(config.environment())) {
                throw new IllegalArgumentException("cache snapshot scope mismatch");
            }
            Instant modifiedAt = Files.getLastModifiedTime(path).toInstant();
            Instant generatedAt = snapshot.generatedAt();
            return new Entry(snapshot, generatedAt != null && generatedAt.isBefore(modifiedAt) ? generatedAt : modifiedAt);
        } catch (RejectedCacheException error) {
            throw error;
        } catch (IllegalArgumentException error) {
            throw new RejectedCacheException(error);
        } catch (IOException error) {
            throw new IllegalStateException("cannot load snapshot cache", error);
        }
    }

    void save(Snapshot snapshot, Map<String, PublicKey> trustedKeys) {
        if (config.cacheDir() == null) return;
        validateCandidate(snapshot, trustedKeys);
        byte[] payload = snapshot.toJson();
        if (payload.length > config.maxPayloadBytes()) {
            throw new IllegalArgumentException("snapshot exceeds " + config.maxPayloadBytes() + " bytes");
        }
        Path directory = config.cacheDir();
        try {
            Files.createDirectories(directory);
            setPermissions(directory, "rwxr-x---");
            synchronized (JVM_LOCK) {
                Path lockPath = lockPath();
                try (FileChannel lockChannel = FileChannel.open(
                                lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        FileLock ignored = lockChannel.lock()) {
                    setPermissions(lockPath, "rw-r-----");
                    Entry current;
                    try {
                        current = loadUnlocked(trustedKeys);
                    } catch (RejectedCacheException rejected) {
                        current = null;
                    }
                    Instant storedAt = null;
                    if (current != null) {
                        if (current.snapshot().revision() == snapshot.revision()
                                && !RevisionUtils.sameRevision(current.snapshot(), snapshot)) {
                            throw new IllegalStateException(
                                    "snapshot revision " + snapshot.revision() + " changed immutable content");
                        }
                        if (current.snapshot().revision() >= snapshot.revision()) {
                            if (Files.exists(path())) return;
                            payload = current.snapshot().toJson();
                            storedAt = current.modifiedAt();
                        }
                    }
                    writeAtomically(directory, payload, storedAt);
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("cannot save snapshot cache", error);
        }
    }

    private void validateCandidate(Snapshot snapshot, Map<String, PublicKey> trustedKeys) {
        snapshot.verifyIntegrity(trustedKeys, config.requireSignedSnapshots());
        if (!snapshot.project().equals(config.project()) || !snapshot.environment().equals(config.environment())) {
            throw new IllegalArgumentException("snapshot cache scope mismatch");
        }
    }

    private void writeAtomically(Path directory, byte[] payload, Instant storedAt) throws IOException {
        Path temporary = Files.createTempFile(directory, ".gfeature-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(payload);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            if (storedAt != null) Files.setLastModifiedTime(temporary, FileTime.from(storedAt));
            setPermissions(temporary, "rw-r-----");
            try {
                Files.move(temporary, path(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, path(), StandardCopyOption.REPLACE_EXISTING);
            }
            temporary = null;
        } finally {
            if (temporary != null) Files.deleteIfExists(temporary);
        }
    }

    private Path path() {
        if (config.project().matches("[a-z0-9]{1,80}") && config.environment().matches("[a-z0-9]{1,80}")) {
            return config.cacheDir().resolve(config.project() + "-" + config.environment() + ".json");
        }
        String scope = config.project().getBytes(StandardCharsets.UTF_8).length + ":" + config.project() + config.environment();
        return config.cacheDir().resolve("java." + scopeDigest(scope) + ".json");
    }

    static String scopeDigest(String scope) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Path lockPath() {
        return path().resolveSibling(path().getFileName() + ".lock");
    }

    private static String safe(String value) {
        return value.replace("..", "_").replace('/', '_').replace('\\', '_');
    }

    private static void setPermissions(Path path, String permissions) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows and non-POSIX filesystems rely on their native ACLs.
        }
    }
}
