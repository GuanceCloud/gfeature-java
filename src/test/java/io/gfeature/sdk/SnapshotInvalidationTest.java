package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotInvalidationTest {
    @Test
    void permanentFailuresBlockCacheEvenAfterRestart(@TempDir Path cache) throws Exception {
        for (int code : List.of(401, 403, 404)) {
            try (Endpoint remote = new Endpoint()) {
                GFeatureConfig config = remote.config(cache.resolve("http-" + code));
                GFeatureProvider provider = new GFeatureProvider(config);
                try {
                    provider.initialize(ImmutableContext.EMPTY);
                    assertTrue(provider.getBooleanEvaluation("rollout", false, new ImmutableContext("user-3")).getValue());
                    // The 404 error body cannot bypass blocking by exceeding its parsing budget.
                    remote.send(code, code == 404 ? "x".repeat(5000) : "");
                    assertThrows(IllegalStateException.class, provider::refresh);
                    var denied = provider.getBooleanEvaluation("rollout", false, new ImmutableContext("user-3"));
                    assertFalse(denied.getValue());
                    assertEquals(ErrorCode.PROVIDER_NOT_READY, denied.getErrorCode());
                    assertEquals(ProviderStatus.NOT_READY, provider.diagnostics().state());
                    var store = new CacheStore(config);
                    assertNull(store.load(Map.of()));
                    var blocked = store.barrier();
                    assertThrows(IllegalStateException.class, provider::refresh);
                    assertEquals(blocked, store.barrier());
                } finally {
                    provider.shutdown();
                }
                remote.send(503, "");
                GFeatureProvider restarted = new GFeatureProvider(config);
                try {
                    assertThrows(ProviderNotReadyError.class, () -> restarted.initialize(ImmutableContext.EMPTY));
                    assertNull(remote.etag.get());
                    remote.sendSnapshot(7);
                    restarted.initialize(ImmutableContext.EMPTY);
                    assertTrue(restarted.getBooleanEvaluation("rollout", false, new ImmutableContext("user-3")).getValue());
                    assertNotNull(new CacheStore(config).load(Map.of()));
                    for (int transientStatus : List.of(408, 429, 503)) {
                        remote.send(transientStatus, "");
                        assertThrows(IllegalStateException.class, restarted::refresh);
                        var fallback = restarted.getBooleanEvaluation("rollout", false, new ImmutableContext("user-3"));
                        assertTrue(fallback.getValue());
                        assertEquals("STALE", fallback.getReason());
                    }
                } finally {
                    restarted.shutdown();
                }
            }
        }
    }

    @Test
    void emptyViewRevisionIsMonotonicAndDurable(@TempDir Path cache) throws Exception {
        try (Endpoint remote = new Endpoint()) {
            GFeatureConfig config = remote.config(cache);
            GFeatureProvider provider = new GFeatureProvider(config);
            try {
                provider.initialize(ImmutableContext.EMPTY);
                remote.sendEmpty(7);
                assertThrows(IllegalStateException.class, provider::refresh);
                assertEquals(7, provider.diagnostics().revision());
                remote.sendEmpty(8);
                provider.refresh();
                assertEmpty(provider, 8);
                assertNull(new CacheStore(config).load(Map.of()));
                remote.sendSnapshot(8);
                assertThrows(IllegalStateException.class, provider::refresh);
                assertEmpty(provider, 8);
            } finally {
                provider.shutdown();
            }
            remote.send(429, "");
            GFeatureProvider restarted = new GFeatureProvider(config);
            try {
                restarted.initialize(ImmutableContext.EMPTY);
                assertEmpty(restarted, 8);
                remote.sendEmpty(7);
                assertThrows(IllegalStateException.class, restarted::refresh);
                assertEmpty(restarted, 8);
                remote.sendSnapshot(9);
                restarted.refresh();
                assertEquals(9, restarted.diagnostics().revision());
                assertTrue(restarted.getBooleanEvaluation("rollout", false, new ImmutableContext("user-3")).getValue());
            } finally {
                restarted.shutdown();
            }
        }
    }

    @Test
    void evaluationHonorsAnotherProvidersDurableInvalidation(@TempDir Path cache) throws Exception {
        try (Endpoint remote = new Endpoint()) {
            GFeatureConfig config = remote.config(cache);
            GFeatureProvider first = new GFeatureProvider(config);
            GFeatureProvider other = new GFeatureProvider(config);
            try {
                first.initialize(ImmutableContext.EMPTY);
                other.initialize(ImmutableContext.EMPTY);
                remote.send(403, "");
                assertThrows(IllegalStateException.class, other::refresh);
                var result = first.getBooleanEvaluation("rollout", false, new ImmutableContext("user-3"));
                assertFalse(result.getValue());
                assertEquals(ErrorCode.PROVIDER_NOT_READY, result.getErrorCode());
            } finally {
                first.shutdown();
                other.shutdown();
            }
        }
    }

    @Test
    void reentrantGuardCannotRestoreCandidateAfterDenial(@TempDir Path cache) throws Exception {
        try (Endpoint remote = new Endpoint()) {
            var owner = new AtomicReference<GFeatureProvider>();
            GFeatureConfig config = remote.configBuilder(cache)
                    .snapshotRevisionGuard(checkpoint -> {
                        if (checkpoint.revision() == 8) {
                            remote.send(403, "");
                            assertThrows(IllegalStateException.class, owner.get()::refresh);
                        }
                    }).build();
            GFeatureProvider provider = new GFeatureProvider(config);
            owner.set(provider);
            try {
                provider.initialize(ImmutableContext.EMPTY);
                remote.sendSnapshot(8);
                assertThrows(CacheStore.BarrierChanged.class, provider::refresh);
                assertEquals(ErrorCode.PROVIDER_NOT_READY,
                        provider.getBooleanEvaluation("rollout", false, ImmutableContext.EMPTY).getErrorCode());
                assertNull(new CacheStore(config).load(Map.of()));
            } finally {
                provider.shutdown();
            }
        }
    }

    @Test
    void staleStreamAuthorizationFailureCannotOverrideLaterSnapshot(@TempDir Path cache) throws Exception {
        try (Endpoint remote = new Endpoint()) {
            GFeatureConfig config = remote.config(cache);
            SnapshotRuntime runtime = new SnapshotRuntime(config, new TelemetryRuntime(config), new RuntimeEvents() {
                @Override public void stale(String message) {}
                @Override public void ready(long revision) {}
                @Override public void changed(List<String> flags, long revision) {}
                @Override public void error(String message) {}
            });
            try {
                runtime.initialize();
                long obsolete = runtime.streamGeneration();
                remote.sendSnapshot(8);
                runtime.refresh();
                remote.send(503, "");
                runtime.rejectStreamAuthorization(obsolete, 403);
                assertEquals(8, runtime.diagnostics().revision());
                assertThrows(IllegalStateException.class,
                        () -> runtime.rejectStreamAuthorization(runtime.streamGeneration(), 403));
                assertEquals(0, runtime.diagnostics().revision());
                assertNull(new CacheStore(config).load(Map.of()));
            } finally {
                runtime.shutdown();
            }
        }
    }

    @Test
    void mismatchedResponseEtagsCannotConfirmOrInstallSnapshots(@TempDir Path cache) throws Exception {
        try (Endpoint remote = new Endpoint()) {
            GFeatureProvider provider = new GFeatureProvider(remote.config(cache));
            try {
                provider.initialize(ImmutableContext.EMPTY);
                remote.responseETag.set("snapshot-8");
                remote.send(304, "");
                assertThrows(IllegalStateException.class, provider::refresh);
                assertEquals(7, provider.diagnostics().revision());
                remote.responseETag.set("snapshot-9");
                remote.sendSnapshot(8);
                assertThrows(IllegalStateException.class, provider::refresh);
                assertEquals(7, provider.diagnostics().revision());
            } finally {
                provider.shutdown();
            }
        }
    }

    private static void assertEmpty(GFeatureProvider provider, long revision) {
        var details = provider.getBooleanEvaluation("rollout", false, new ImmutableContext("user-3"));
        assertFalse(details.getValue());
        assertEquals(ErrorCode.FLAG_NOT_FOUND, details.getErrorCode());
        assertEquals(revision, provider.diagnostics().revision());
    }

    private static final class Endpoint implements AutoCloseable {
        final AtomicInteger status = new AtomicInteger(200);
        final AtomicReference<byte[]> body = new AtomicReference<>();
        final AtomicReference<String> etag = new AtomicReference<>();
        final AtomicReference<String> responseETag = new AtomicReference<>();
        final HttpServer server;

        Endpoint() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            sendSnapshot(7);
            server.createContext("/", exchange -> {
                etag.set(exchange.getRequestHeaders().getFirst("If-None-Match"));
                byte[] payload = body.get();
                String replyETag = responseETag.get();
                if (replyETag != null) exchange.getResponseHeaders().set("ETag", replyETag);
                int code = status.get();
                exchange.sendResponseHeaders(code, code == 304 ? -1 : payload.length);
                if (code != 304) exchange.getResponseBody().write(payload);
                exchange.close();
            });
            server.start();
        }

        GFeatureConfig config(Path cache) {
            return configBuilder(cache).build();
        }

        GFeatureConfig.Builder configBuilder(Path cache) {
            return GFeatureConfig.builder().project("conformance").environment("test")
                    .endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                    .cacheDir(cache).disableSse(true).refreshInterval(Duration.ofHours(1))
                    .telemetry(TelemetryConfig.disabledConfig());
        }

        void send(int code, String payload) {
            body.set(payload.getBytes(StandardCharsets.UTF_8));
            status.set(code);
        }

        void sendEmpty(long revision) {
            send(404, "{\"errorCode\":\"VIEW_EMPTY\",\"metadata\":{\"revision\":" + revision + "}}");
        }

        void sendSnapshot(long revision) throws Exception {
            var snapshot = TestData.evaluatorSnapshot().root().deepCopy();
            snapshot.put("revision", revision).put("etag", "snapshot-" + revision);
            body.set(Snapshot.fromNode(snapshot).checksum().toJson());
            status.set(200);
        }

        @Override public void close() { server.stop(0); }
    }
}
