package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.ErrorCode;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeliveryTest {
    @Test
    void shutdownWaitsForInFlightRefresh() throws Exception {
        byte[] body = snapshot(1, "snapshot-1", 1).toJson();
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch refreshStarted = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (requests.incrementAndGet() > 1) {
                refreshStarted.countDown();
                try {
                    releaseRefresh.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }
            write(exchange, 200, body, "application/json");
        });
        server.start();
        GFeatureProvider provider = new GFeatureProvider(localConfig(server, null, true));
        AtomicReference<Throwable> refreshFailure = new AtomicReference<>();
        AtomicBoolean closed = new AtomicBoolean();
        CountDownLatch closeStarted = new CountDownLatch(1);
        Thread refresh = new Thread(() -> {
            try {
                provider.refresh();
            } catch (Throwable error) {
                refreshFailure.set(error);
            }
        });
        Thread shutdown = new Thread(() -> {
            closeStarted.countDown();
            provider.shutdown();
            closed.set(true);
        });
        try {
            provider.initialize(ImmutableContext.EMPTY);
            refresh.start();
            assertTrue(refreshStarted.await(1, TimeUnit.SECONDS));
            shutdown.start();
            assertTrue(closeStarted.await(1, TimeUnit.SECONDS));
            Thread.sleep(100);
            assertFalse(closed.get());
            releaseRefresh.countDown();
            refresh.join(2_000);
            shutdown.join(2_000);
            assertTrue(refreshFailure.get() instanceof IllegalStateException);
            assertTrue(closed.get());
        } finally {
            releaseRefresh.countDown();
            provider.shutdown();
            server.stop(0);
        }
    }

    @Test
    void sseEventLimitCountsEmptyDataLines() throws Exception {
        byte[] snapshot = snapshot(1, "snapshot-1", 1).toJson();
        byte[] oversized = "data:\n".repeat(1_025).getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/snapshot")) {
                write(exchange, 200, snapshot, "application/json");
            } else if (exchange.getRequestURI().getPath().endsWith("/events")) {
                write(exchange, 200, oversized, "text/event-stream");
            } else {
                write(exchange, 404, new byte[0], "text/plain");
            }
        });
        server.start();
        GFeatureConfig config = GFeatureConfig.builder()
                .endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                .project("conformance").environment("test")
                .refreshInterval(Duration.ofHours(1))
                .retryInitial(Duration.ofMillis(20)).retryMax(Duration.ofMillis(100))
                .jitterRatio(0).maxSseEventBytes(1_024)
                .telemetry(TelemetryConfig.disabledConfig()).build();
        GFeatureProvider provider = new GFeatureProvider(config);
        try {
            provider.initialize(ImmutableContext.EMPTY);
            await(() -> provider.diagnostics().lastError().contains("SSE event exceeds configured limit"), Duration.ofSeconds(5));
        } finally {
            provider.shutdown();
            server.stop(0);
        }
    }

    @Test
    void ssePushRefreshesSnapshotAndSendsLastEventId() throws Exception {
        Snapshot first = snapshot(1, "snapshot-1", 1);
        Snapshot second = snapshot(2, "snapshot-2", 2);
        AtomicReference<byte[]> current = new AtomicReference<>(first.toJson());
        AtomicReference<String> lastEventId = new AtomicReference<>();
        AtomicBoolean sent = new AtomicBoolean();
        AtomicInteger snapshotRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/snapshot")) {
                snapshotRequests.incrementAndGet();
                write(exchange, 200, current.get(), "application/json");
                return;
            }
            if (path.endsWith("/events")) {
                lastEventId.compareAndSet(null, exchange.getRequestHeaders().getFirst("Last-Event-ID"));
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                if (sent.compareAndSet(false, true)) {
                    current.set(second.toJson());
                    exchange.getResponseBody().write(
                            "id: 2\nevent: snapshot\ndata: {\"revision\":2,\"etag\":\"snapshot-2\"}\n\n"
                                    .getBytes(StandardCharsets.UTF_8));
                } else {
                    exchange.getResponseBody().write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                }
                exchange.close();
                return;
            }
            write(exchange, 404, new byte[0], "text/plain");
        });
        server.start();
        GFeatureProvider provider = new GFeatureProvider(localConfig(server, null, false));
        try {
            provider.initialize(ImmutableContext.EMPTY);
            await(() -> provider.diagnostics().revision() == 2, Duration.ofSeconds(5));
            assertEquals("1", lastEventId.get());
            assertTrue(snapshotRequests.get() >= 2);
            assertNotNull(provider.diagnostics().lastSseEventAt());
            assertEquals(2, provider.getIntegerEvaluation(
                    "disabled", 99, new ImmutableContext("user-1")).getValue());
        } finally {
            provider.shutdown();
            server.stop(0);
        }
    }

    @Test
    void cacheStartsStaleWithoutEndpoint(@TempDir Path cacheDir) throws Exception {
        Snapshot snapshot = snapshot(1, "snapshot-1", 1);
        HttpServer server = snapshotServer(new AtomicReference<>(snapshot.toJson()));
        GFeatureConfig writerConfig = localConfig(server, cacheDir, true);
        GFeatureProvider writer = new GFeatureProvider(writerConfig);
        try {
            writer.initialize(ImmutableContext.EMPTY);
            assertEquals(ProviderStatus.READY, writer.diagnostics().state());
        } finally {
            writer.shutdown();
            server.stop(0);
        }

        GFeatureProvider reader = new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test").cacheDir(writerConfig.cacheDir())
                .telemetry(TelemetryConfig.disabledConfig()).build());
        try {
            reader.initialize(ImmutableContext.EMPTY);
            assertEquals(ProviderStatus.STALE, reader.diagnostics().state());
            assertEquals(SnapshotSource.CACHE, reader.diagnostics().snapshotSource());
            assertEquals("STALE", reader.getIntegerEvaluation(
                    "disabled", 99, new ImmutableContext("user-1")).getReason());
        } finally {
            reader.shutdown();
        }
    }

    @Test
    void futureCacheTimestampFailsClosed(@TempDir Path cacheDir) throws Exception {
        Path cache = cacheDir.resolve("conformance-test.json");
        Files.write(cache, snapshot(1, "snapshot-1", 1).toJson());
        Files.setLastModifiedTime(cache, FileTime.from(Instant.now().plusSeconds(60)));
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test").cacheDir(cacheDir)
                .telemetry(TelemetryConfig.disabledConfig()).build());
        try {
            provider.initialize(ImmutableContext.EMPTY);
            var result = provider.getIntegerEvaluation("disabled", 99, ImmutableContext.EMPTY);
            assertEquals(99, result.getValue());
            assertEquals(ErrorCode.GENERAL, result.getErrorCode());
        } finally {
            provider.shutdown();
        }
    }

    @Test
    void generatedTimePreventsFreshCacheMtimeFromExtendingStaleUse(@TempDir Path cacheDir) throws Exception {
        ObjectNode data = snapshot(1, "snapshot-1", 1).root().deepCopy();
        data.put("generatedAt", Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MICROS).toString());
        Files.write(cacheDir.resolve("conformance-test.json"), Snapshot.fromNode(data).checksum().toJson());
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test").cacheDir(cacheDir)
                .maxStale(Duration.ofSeconds(1))
                .telemetry(TelemetryConfig.disabledConfig()).build());
        try {
            provider.initialize(ImmutableContext.EMPTY);
            var result = provider.getIntegerEvaluation("disabled", 99, ImmutableContext.EMPTY);
            assertEquals(99, result.getValue());
            assertEquals(ErrorCode.GENERAL, result.getErrorCode());
        } finally {
            provider.shutdown();
        }
    }

    @Test
    void deletingAFlagRequiresANewRevision() throws Exception {
        AtomicReference<byte[]> current = new AtomicReference<>(snapshot(1, "snapshot-1", 1).toJson());
        HttpServer server = snapshotServer(current);
        GFeatureProvider provider = new GFeatureProvider(localConfig(server, null, true));
        try {
            provider.initialize(ImmutableContext.EMPTY);
            ObjectNode candidate = snapshot(1, "changed-etag", 1).root().deepCopy();
            ((ObjectNode) candidate.path("flags")).remove("disabled");
            current.set(Snapshot.fromNode(candidate).checksum().toJson());
            assertThrows(IllegalStateException.class, provider::refresh);
            assertEquals(ProviderStatus.STALE, provider.diagnostics().state());
            assertEquals(1, provider.diagnostics().revision());
            var previous = provider.getIntegerEvaluation("disabled", 99, ImmutableContext.EMPTY);
            assertEquals(1, previous.getValue());
            assertEquals("one", previous.getVariant());

            candidate.put("revision", 2).put("etag", "snapshot-2");
            current.set(Snapshot.fromNode(candidate).checksum().toJson());
            provider.refresh();
            var removed = provider.getIntegerEvaluation("disabled", 99, ImmutableContext.EMPTY);
            assertEquals(99, removed.getValue());
            assertNull(removed.getVariant());
            assertEquals(ErrorCode.FLAG_NOT_FOUND, removed.getErrorCode());
        } finally {
            provider.shutdown();
            server.stop(0);
        }
    }

    private static Snapshot snapshot(long revision, String etag, int disabledValue) throws IOException {
        ObjectNode data = TestData.evaluatorSnapshot().root().deepCopy();
        data.put("revision", revision).put("etag", etag);
        ObjectNode disabled = (ObjectNode) data.path("flags").path("disabled");
        disabled.put("offVariant", "one");
        ((ObjectNode) disabled.path("variants")).put("one", disabledValue);
        return Snapshot.fromNode(data).checksum();
    }

    private static GFeatureConfig localConfig(HttpServer server, Path cacheDir, boolean disableSse) {
        GFeatureConfig.Builder builder = GFeatureConfig.builder()
                .endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                .project("conformance").environment("test")
                .disableSse(disableSse)
                .refreshInterval(Duration.ofHours(1))
                .retryInitial(Duration.ofMillis(20))
                .retryMax(Duration.ofMillis(100))
                .jitterRatio(0)
                .timeout(Duration.ofSeconds(1))
                .telemetry(TelemetryConfig.disabledConfig());
        if (cacheDir != null) builder.cacheDir(cacheDir);
        return builder.build();
    }

    private static HttpServer snapshotServer(AtomicReference<byte[]> body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/snapshot")) {
                write(exchange, 200, body.get(), "application/json");
            } else {
                write(exchange, 404, new byte[0], "text/plain");
            }
        });
        server.start();
        return server;
    }

    private static void write(HttpExchange exchange, int status, byte[] body, String contentType) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        if (body.length > 0) exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static void await(Check condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.value() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.value(), "condition did not become true before timeout");
    }

    @FunctionalInterface
    private interface Check {
        boolean value();
    }
}
