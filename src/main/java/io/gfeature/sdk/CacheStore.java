package io.gfeature.sdk;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
import java.util.UUID;

final class CacheStore {
    record Entry(Snapshot snapshot, Instant modifiedAt) {}
    enum Mode { OPEN, BLOCKED, EMPTY }
    record Barrier(String generation, Mode mode, long emptyRevision) {}
    static final Barrier OPEN = new Barrier("", Mode.OPEN, 0);

    static final class BarrierChanged extends IllegalStateException {
        BarrierChanged() { super("snapshot cache was invalidated during the request"); }
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T run() throws IOException;
    }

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

    Barrier barrier() {
        if (config.cacheDir() == null || !Files.exists(statePath())) return OPEN;
        if (!Files.isWritable(config.cacheDir())) {
            try {
                return readBarrier();
            } catch (IOException error) {
                throw new IllegalStateException("cannot read snapshot cache barrier", error);
            }
        }
        return locked(this::readBarrier);
    }

    Entry load(Map<String, PublicKey> trustedKeys) {
        if (config.cacheDir() == null) return null;
        Path candidate = existingPath();
        if (candidate == null) return null;
        if (!Files.isWritable(config.cacheDir())) {
            checkedLockPath();
            Barrier state = barrier();
            if (state.mode() != Mode.OPEN) return null;
            Entry entry = readEntry(candidate, trustedKeys);
            return entry.snapshot().revision() > state.emptyRevision() && state.equals(barrier()) ? entry : null;
        }
        return locked(() -> eligibleEntry(readBarrier(), trustedKeys));
    }

    private Entry eligibleEntry(Barrier barrier, Map<String, PublicKey> trustedKeys) throws IOException {
        if (barrier.mode() != Mode.OPEN) return null;
        Entry entry = loadUnlocked(trustedKeys);
        return entry != null && entry.snapshot().revision() > barrier.emptyRevision() ? entry : null;
    }

    private <T> T locked(LockedOperation<T> operation) {
        Path directory = config.cacheDir();
        try {
            if (Files.notExists(directory)) {
                Files.createDirectories(directory);
                setPermissions(directory, "rwxr-x---");
            }
            synchronized (JVM_LOCK) {
                Path lockPath = checkedLockPath();
                try (FileChannel lockChannel = FileChannel.open(
                                lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                        FileLock ignored = lockChannel.lock()) {
                    setPermissions(lockPath, "rw-r-----");
                    return operation.run();
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("cannot access snapshot cache", error);
        }
    }

    private Barrier readBarrier() throws IOException {
        Path state = statePath();
        if (!Files.exists(state)) return OPEN;
        try (InputStream stream = Files.newInputStream(state)) {
            var node = JsonSupport.parseObject(BoundedStreams.read(stream, 1024, "cache invalidation"));
            String generation = node.path("generation").textValue();
            Mode mode = Mode.valueOf(node.path("mode").asText());
            var revisionNode = node.path("emptyRevision");
            long revision = revisionNode.asLong(-1);
            if (generation == null || !UUID.fromString(generation).toString().equals(generation)
                    || !revisionNode.isIntegralNumber() || revision < 0 || revision > SnapshotValidator.MAX_SAFE_INTEGER
                    || (mode == Mode.EMPTY && revision == 0)) {
                throw new IllegalArgumentException("invalid cache invalidation");
            }
            return new Barrier(generation, mode, revision);
        }
    }

    Barrier invalidate(Barrier expected, Mode mode, long emptyRevision, Map<String, PublicKey> trustedKeys) {
        Barrier next = new Barrier(UUID.randomUUID().toString(), mode,
                Math.max(expected.emptyRevision(), emptyRevision));
        if (config.cacheDir() == null) return next;
        return locked(() -> {
            requireBarrier(expected, readBarrier());
            if (mode == Mode.EMPTY) {
                Entry entry = validEntry(expected, trustedKeys);
                if (entry != null && emptyRevision <= entry.snapshot().revision()) {
                    throw new IllegalStateException("empty view revision conflicts with an already cached snapshot");
                }
            }
            writeBarrier(next);
            // The marker is authoritative even if a previous cache cannot be removed.
            Files.deleteIfExists(path());
            return next;
        });
    }

    private void writeBarrier(Barrier barrier) throws IOException {
        var state = JsonSupport.MAPPER.createObjectNode()
                .put("generation", barrier.generation())
                .put("mode", barrier.mode().name())
                .put("emptyRevision", barrier.emptyRevision());
        writeAtomically(statePath(), JsonSupport.write(state), null);
    }

    private static void requireBarrier(Barrier expected, Barrier current) {
        if (!expected.equals(current)) throw new BarrierChanged();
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
        try (FileChannel channel = FileChannel.open(oldLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                FileLock ignored = channel.lock()) {
            return Files.exists(path) ? readEntry(path, trustedKeys) : null;
        }
    }

    private Entry readEntry(Path path, Map<String, PublicKey> trustedKeys) {
        try {
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("cache path must be a regular file");
            }
            if (Files.size(path) > config.maxPayloadBytes()) {
                throw new RejectedCacheException("cache exceeds " + config.maxPayloadBytes() + " bytes");
            }
            byte[] payload;
            try (InputStream stream = Files.newInputStream(path)) {
                payload = BoundedStreams.read(stream, config.maxPayloadBytes(), "cache");
            }
            Snapshot snapshot = Snapshot.fromJson(payload);
            snapshot.verifyDeliveredIntegrity(trustedKeys, config.requireSignedSnapshots());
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
        save(snapshot, trustedKeys, OPEN);
    }

    Barrier save(Snapshot snapshot, Map<String, PublicKey> trustedKeys, Barrier expected) {
        if (config.cacheDir() == null) return expected.mode() == Mode.OPEN ? expected
                : new Barrier(UUID.randomUUID().toString(), Mode.OPEN, expected.emptyRevision());
        validateCandidate(snapshot, trustedKeys);
        byte[] payload = snapshot.toJson();
        if (payload.length > config.maxPayloadBytes()) {
            throw new IllegalArgumentException("snapshot exceeds " + config.maxPayloadBytes() + " bytes");
        }
        return locked(() -> {
            requireBarrier(expected, readBarrier());
            if (snapshot.revision() <= expected.emptyRevision()) {
                throw new IllegalStateException("snapshot is at or below the confirmed empty-view revision");
            }
            Entry current = validEntry(expected, trustedKeys);
            Instant storedAt = null;
            byte[] toWrite = payload;
            if (current != null) {
                if (current.snapshot().revision() == snapshot.revision()
                        && !RevisionUtils.sameRevision(current.snapshot(), snapshot)) {
                    throw new IllegalStateException(
                            "snapshot revision " + snapshot.revision() + " changed immutable content");
                }
                if (current.snapshot().revision() >= snapshot.revision()) {
                    if (Files.exists(path())) return expected;
                    toWrite = current.snapshot().toJson();
                    storedAt = current.modifiedAt();
                }
            }
            writeAtomically(path(), toWrite, storedAt);
            if (expected.mode() == Mode.OPEN) return expected;
            Barrier recovered = new Barrier(UUID.randomUUID().toString(), Mode.OPEN, expected.emptyRevision());
            writeBarrier(recovered);
            return recovered;
        });
    }

    private Entry validEntry(Barrier barrier, Map<String, PublicKey> trustedKeys) throws IOException {
        try {
            return eligibleEntry(barrier, trustedKeys);
        } catch (RejectedCacheException rejected) {
            return null;
        }
    }

    private void validateCandidate(Snapshot snapshot, Map<String, PublicKey> trustedKeys) {
        snapshot.verifyDeliveredIntegrity(trustedKeys, config.requireSignedSnapshots());
        if (!snapshot.project().equals(config.project()) || !snapshot.environment().equals(config.environment())) {
            throw new IllegalArgumentException("snapshot cache scope mismatch");
        }
    }

    private void writeAtomically(Path destination, byte[] payload, Instant storedAt) throws IOException {
        Path temporary = Files.createTempFile(destination.getParent(), ".gfeature-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(payload);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            if (storedAt != null) Files.setLastModifiedTime(temporary, FileTime.from(storedAt));
            setPermissions(temporary, "rw-r-----");
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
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

    private Path statePath() {
        return path().resolveSibling(path().getFileName() + ".state");
    }

    private Path checkedLockPath() {
        Path lock = path().resolveSibling(path().getFileName() + ".lock");
        if (Files.isSymbolicLink(lock)) {
            throw new IllegalStateException("cache lock path must not be a symbolic link");
        }
        return lock;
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
