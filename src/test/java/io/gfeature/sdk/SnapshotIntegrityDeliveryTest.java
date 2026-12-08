package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotIntegrityDeliveryTest {
    @Test
    void backendChecksumIsRequiredForDeliveryAndCache(@TempDir Path directory) throws Exception {
        byte[] payload = TestData.bytes("testdata/snapshot-integrity/backend-checksum.json");
        var body = new AtomicReference<>(payload);
        String documentTag = "\"snapshot-5-server_snapshot\"";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] response = body.get();
                exchange.getResponseHeaders().set("ETag", "W/" + documentTag);
                if (response != null && response.length == 0) {
                    if (!documentTag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                        exchange.sendResponseHeaders(412, -1);
                        return;
                    }
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                exchange.sendResponseHeaders(response == null ? 503 : 200, response == null ? -1 : response.length);
                if (response != null) exchange.getResponseBody().write(response);
            }
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        Path liveCache = directory.resolve("live");
        GFeatureConfig config = config(liveCache, endpoint).build();
        GFeatureProvider live = new GFeatureProvider(config);
        try {
            live.initialize(ImmutableContext.EMPTY);
            assertEquals("紧凑", live.getStringEvaluation("layout", "fallback", ImmutableContext.EMPTY).getValue());

            body.set(new byte[0]);
            live.refresh();
            assertEquals(5, live.diagnostics().revision());

            ObjectNode original = JsonSupport.parseObject(payload);
            List<ObjectNode> invalid = List.of(
                    original.deepCopy().without("integrity"),
                    original.deepCopy().putNull("integrity"),
                    changeIntegrity(original, "algorithm", "sha512"),
                    changeIntegrity(original, "canonicalization", "jcs"),
                    changeIntegrity(original, "checksum", "A".repeat(64)),
                    changeIntegrity(original, "signature", ""),
                    original.deepCopy().put("revision", 6));
            for (int i = 0; i < invalid.size(); i++) {
                byte[] rejected = JsonSupport.write(invalid.get(i));
                body.set(rejected);
                assertThrows(RuntimeException.class, live::refresh);
                assertEquals(5, live.diagnostics().revision());

                Path invalidCache = Files.createDirectory(directory.resolve("invalid-" + i));
                GFeatureProvider network = new GFeatureProvider(config(invalidCache, endpoint).build());
                try {
                    assertThrows(ProviderNotReadyError.class, () -> network.initialize(ImmutableContext.EMPTY));
                } finally {
                    network.shutdown();
                }
                Files.write(invalidCache.resolve("ws1-prod.json"), rejected);
                GFeatureProvider cached = new GFeatureProvider(config(invalidCache, null).build());
                try {
                    assertThrows(ProviderNotReadyError.class, () -> cached.initialize(ImmutableContext.EMPTY));
                } finally {
                    cached.shutdown();
                }
            }

            live.shutdown();
            body.set(null);
            GFeatureProvider cached = new GFeatureProvider(config);
            try {
                cached.initialize(ImmutableContext.EMPTY);
                assertEquals(SnapshotSource.CACHE, cached.diagnostics().snapshotSource());
                assertEquals(5, cached.diagnostics().revision());
                assertEquals("紧凑", cached.getStringEvaluation("layout", "fallback", ImmutableContext.EMPTY).getValue());
            } finally {
                cached.shutdown();
            }

            body.set(payload);
            assertThrows(IllegalArgumentException.class, () -> config(liveCache, endpoint).requireSignedSnapshots(true).build());
        } finally {
            live.shutdown();
            server.stop(0);
        }
    }

    private static ObjectNode changeIntegrity(ObjectNode source, String key, String value) {
        ObjectNode result = source.deepCopy();
        ((ObjectNode) result.get("integrity")).put(key, value);
        return result;
    }

    private static GFeatureConfig.Builder config(Path cache, String endpoint) {
        var builder = TestData.builder().project("ws1").environment("prod")
                .cacheDir(cache).disableSse(true).refreshInterval(Duration.ofHours(1))
                .retryInitial(Duration.ofHours(1)).retryMax(Duration.ofHours(1))
                .maxStale(Duration.ofDays(3650));
        if (endpoint != null) builder.endpoint(endpoint);
        return builder;
    }
}
