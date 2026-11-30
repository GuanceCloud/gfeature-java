package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RevisionGuardTest {
    private static final class MemoryGuard implements SnapshotRevisionGuard {
        private SnapshotCheckpoint checkpoint;
        private RuntimeException failure;

        MemoryGuard() {}

        MemoryGuard(SnapshotCheckpoint checkpoint) {
            this.checkpoint = checkpoint;
        }

        @Override
        public synchronized void checkAndAdvance(SnapshotCheckpoint next) {
            if (failure != null) throw failure;
            if (checkpoint != null && checkpoint.revision() > next.revision()) {
                throw new IllegalStateException("snapshot revision regressed");
            }
            if (checkpoint != null && checkpoint.revision() == next.revision()
                    && !checkpoint.fingerprint().equals(next.fingerprint())) {
                throw new IllegalStateException("snapshot revision changed immutable content");
            }
            if (checkpoint == null || next.revision() > checkpoint.revision()) checkpoint = next;
        }
    }

    @Test
    void checkpointUsesSharedJcsFingerprint() throws Exception {
        ObjectNode vector = TestData.read("testdata/integrity-v1/vector.json");
        Snapshot snapshot = Snapshot.fromNode((ObjectNode) vector.path("snapshot"));
        assertEquals(vector.path("expectedChecksum").asText(), SnapshotCheckpoint.from(snapshot).fingerprint());
    }

    @Test
    void guardBlocksReplayAndStoreFailure() throws Exception {
        Snapshot current = snapshot(8, 8);
        MemoryGuard guard = new MemoryGuard(SnapshotCheckpoint.from(current));
        GFeatureProvider replay = provider(snapshot(7, 7), guard);
        ProviderNotReadyError replayError = assertThrows(
                ProviderNotReadyError.class, () -> replay.initialize(ImmutableContext.EMPTY));
        assertTrue(replayError.getMessage().contains("revision guard"));

        GFeatureProvider conflict = provider(snapshot(8, 80), guard);
        ProviderNotReadyError conflictError = assertThrows(
                ProviderNotReadyError.class, () -> conflict.initialize(ImmutableContext.EMPTY));
        assertTrue(conflictError.getMessage().contains("immutable content"));

        guard.failure = new IllegalStateException("checkpoint store unavailable");
        GFeatureProvider unavailable = provider(current, guard);
        ProviderNotReadyError storeError = assertThrows(
                ProviderNotReadyError.class, () -> unavailable.initialize(ImmutableContext.EMPTY));
        assertTrue(storeError.getMessage().contains("checkpoint store unavailable"));
    }

    @Test
    void guardAdvancesBeforeCacheInstall(@TempDir Path cacheDir) throws Exception {
        Snapshot snapshot = snapshot(4, 4);
        GFeatureConfig cacheConfig = GFeatureConfig.builder()
                .project("conformance").environment("test").cacheDir(cacheDir)
                .telemetry(TelemetryConfig.disabledConfig()).build();
        new CacheStore(cacheConfig).save(snapshot, Map.of());
        MemoryGuard guard = new MemoryGuard();
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test").cacheDir(cacheDir)
                .snapshotRevisionGuard(guard).telemetry(TelemetryConfig.disabledConfig()).build());

        provider.initialize(ImmutableContext.EMPTY);
        assertEquals(4, guard.checkpoint.revision());
        provider.shutdown();
    }

    @Test
    void guardIsRejectedInRemoteMode() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> GFeatureConfig.builder()
                .project("remote").environment("test").endpoint("https://flags.example.test")
                .mode(Mode.REMOTE_OFREP).snapshotRevisionGuard(new MemoryGuard()).build());
        assertTrue(error.getMessage().contains("only supported in local snapshot mode"));
    }

    private static GFeatureProvider provider(Snapshot snapshot, SnapshotRevisionGuard guard) {
        return new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test").initialSnapshot(snapshot)
                .snapshotRevisionGuard(guard).telemetry(TelemetryConfig.disabledConfig()).build());
    }

    private static Snapshot snapshot(long revision, int value) throws Exception {
        ObjectNode data = TestData.evaluatorSnapshot().root().deepCopy();
        data.put("revision", revision).put("etag", "snapshot-" + revision);
        ObjectNode disabled = (ObjectNode) data.path("flags").path("disabled");
        disabled.put("offVariant", "one");
        ((ObjectNode) disabled.path("variants")).put("one", value);
        return Snapshot.fromNode(data).checksum();
    }
}
