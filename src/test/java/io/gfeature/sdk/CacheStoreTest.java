package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CacheStoreTest {
    @Test
    void directCachesAreIsolatedByCenterAndCredential(@TempDir Path root) throws Exception {
        var builder = GFeatureConfig.builder().project("conformance").environment("test").cacheDir(root);
        var first = new CacheStore(builder.endpoint("https://one.test").apiKey("first").build());
        first.save(snapshot(3, 1), Map.of());
        assertEquals(3, new CacheStore(builder.endpoint("https://one.test/").build()).load(Map.of()).snapshot().revision());
        assertNull(new CacheStore(builder.endpoint("https://two.test").build()).load(Map.of()));
        assertNull(new CacheStore(builder.endpoint("https://one.test").apiKey("other").build()).load(Map.of()));
    }

    @Test
    void verifiedCandidateRepairsRejectedCache(@TempDir Path cacheDir) throws Exception {
        CacheStore store = new CacheStore(config(cacheDir));
        Path cache = cacheDir.resolve("conformance-test.json");
        Files.writeString(cache, "{not-json");
        byte[] rejected = Files.readAllBytes(cache);

        assertThrows(IllegalArgumentException.class, () -> store.load(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> store.save(snapshotFor("other", 4), Map.of()));
        assertArrayEquals(rejected, Files.readAllBytes(cache));

        store.save(snapshot(4, 4), Map.of());
        assertEquals(4, store.load(Map.of()).snapshot().revision());
    }

    @Test
    void newlyTrustedSignedCandidateRepairsUntrustedCache(@TempDir Path cacheDir) throws Exception {
        CacheStore store = new CacheStore(signedConfig(cacheDir));
        Path cache = cacheDir.resolve("conformance-test.json");
        Files.write(cache, snapshot(3, 3).toJson());
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var trusted = Map.of("primary", keys.getPublic());

        assertThrows(IllegalArgumentException.class, () -> store.load(trusted));
        store.save(snapshot(4, 4).seal("primary", keys.getPrivate()), trusted);

        assertEquals(4, store.load(trusted).snapshot().revision());
    }

    @Test
    void olderAndIdenticalRevisionsDoNotReplaceCache(@TempDir Path cacheDir) throws Exception {
        CacheStore store = new CacheStore(config(cacheDir));
        Snapshot revision3 = snapshot(3, 3);
        store.save(revision3, Map.of());

        Path cache = cacheDir.resolve("conformance-test.json");
        Files.setLastModifiedTime(cache, FileTime.from(Instant.parse("2024-01-01T00:00:00Z")));
        FileTime marker = Files.getLastModifiedTime(cache);
        byte[] expected = Files.readAllBytes(cache);

        store.save(snapshot(2, 2), Map.of());
        Snapshot identical = Snapshot.fromJson(expected);
        assertEquals(store.load(Map.of()).snapshot().root(), identical.root());
        store.save(identical, Map.of());

        assertArrayEquals(expected, Files.readAllBytes(cache));
        assertEquals(marker, Files.getLastModifiedTime(cache));
        assertEquals(3, store.load(Map.of()).snapshot().revision());

        assertThrows(IllegalStateException.class, () -> store.save(snapshot(3, 30), Map.of()));
        assertArrayEquals(expected, Files.readAllBytes(cache));
    }

    @Test
    void concurrentStoresRetainHighestRevision(@TempDir Path cacheDir) throws Exception {
        CacheStore first = new CacheStore(config(cacheDir));
        CacheStore second = new CacheStore(config(cacheDir));
        first.save(snapshot(3, 3), Map.of());
        Snapshot revision2 = snapshot(2, 2);
        Snapshot revision4 = snapshot(4, 4);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService writers = Executors.newFixedThreadPool(2);
        try {
            var older = writers.submit(() -> saveAfter(start, first, revision2));
            var newer = writers.submit(() -> saveAfter(start, second, revision4));
            start.countDown();
            older.get(2, TimeUnit.SECONDS);
            newer.get(2, TimeUnit.SECONDS);
        } finally {
            writers.shutdownNow();
        }
        assertEquals(4, first.load(Map.of()).snapshot().revision());
    }

    @Test
    void scopesWithIdenticalLegacyNamesRetainIndependentRevisions(@TempDir Path cacheDir) throws Exception {
        var first = GFeatureConfig.builder().project("sales-eu").environment("prod").cacheDir(cacheDir).build();
        var second = GFeatureConfig.builder().project("sales").environment("eu-prod").cacheDir(cacheDir).build();
        int revision = 0;
        for (var config : java.util.List.of(first, second)) {
            ObjectNode data = snapshot(++revision, 1).root().deepCopy();
            data.put("project", config.project()).put("environment", config.environment());
            new CacheStore(config).save(Snapshot.fromNode(data), Map.of());
        }
        assertEquals(1, new CacheStore(first).load(Map.of()).snapshot().revision());
        assertEquals(2, new CacheStore(second).load(Map.of()).snapshot().revision());
    }

    private static void saveAfter(CountDownLatch start, CacheStore store, Snapshot snapshot) {
        try {
            start.await();
            store.save(snapshot, Map.of());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        }
    }

    private static GFeatureConfig config(Path cacheDir) {
        return GFeatureConfig.builder()
                .project("conformance").environment("test").cacheDir(cacheDir)
                .telemetry(TelemetryConfig.disabledConfig()).build();
    }

    private static GFeatureConfig signedConfig(Path cacheDir) {
        return GFeatureConfig.builder()
                .project("conformance").environment("test").cacheDir(cacheDir)
                .requireSignedSnapshots(true)
                .telemetry(TelemetryConfig.disabledConfig()).build();
    }

    private static Snapshot snapshot(long revision, int value) throws IOException {
        ObjectNode data = TestData.evaluatorSnapshot().root().deepCopy();
        data.put("revision", revision).put("etag", "snapshot-" + revision);
        ObjectNode disabled = (ObjectNode) data.path("flags").path("disabled");
        disabled.put("offVariant", "one");
        ((ObjectNode) disabled.path("variants")).put("one", value);
        return Snapshot.fromNode(data);
    }

    private static Snapshot snapshotFor(String project, long revision) throws IOException {
        ObjectNode data = TestData.evaluatorSnapshot().root().deepCopy();
        data.put("project", project).put("revision", revision).put("etag", "snapshot-" + revision);
        return Snapshot.fromNode(data);
    }
}
