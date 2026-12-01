package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class DataWayProjectTest {
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "checkout")
    void optionalProjectUsesTheNormalSnapshotAndCredentialCache(String project, @TempDir Path cache) throws Exception {
        byte[] snapshot = TestData.bytes("testdata/snapshot-integrity/backend-checksum.json");
        var status = new AtomicInteger(200);
        var query = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/gfeature/snapshot", exchange -> {
            try (exchange) {
                query.set(exchange.getRequestURI().getQuery());
                int code = status.get();
                exchange.sendResponseHeaders(code, code == 200 ? snapshot.length : -1);
                if (code == 200) exchange.getResponseBody().write(snapshot);
            }
        });
        server.start();
        var config = GFeatureConfig.builder().endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                .environment("prod").project(project).clientToken("one").cacheDir(cache).disableSse(true);
        try {
            var live = new GFeatureProvider(config.build());
            try {
                live.initialize(ImmutableContext.EMPTY);
                assertEquals((project == null ? "" : "project=checkout&") + "environment=prod&to_headless=true", query.get());
                assertEquals("紧凑", live.getStringEvaluation("layout", "fallback", ImmutableContext.EMPTY).getValue());
                assertEquals(5, live.diagnostics().revision());
            } finally { live.shutdown(); }

            assertRejected(config.environment("other"));
            config.environment("prod");
            status.set(503);
            var offline = new GFeatureProvider(config.build());
            try {
                offline.initialize(ImmutableContext.EMPTY);
                assertEquals(SnapshotSource.CACHE, offline.diagnostics().snapshotSource());
            } finally { offline.shutdown(); }
            assertRejected(config.clientToken("two"));
            status.set(403);
            assertRejected(config.clientToken("one"));
            status.set(503);
            assertRejected(config);
        } finally { server.stop(0); }
    }

    private static void assertRejected(GFeatureConfig.Builder config) {
        var provider = new GFeatureProvider(config.build());
        try {
            assertThrows(ProviderNotReadyError.class, () -> provider.initialize(ImmutableContext.EMPTY));
        } finally { provider.shutdown(); }
    }

    @Test
    void remoteEvaluationSendsOnlyTheConfiguredScope() throws Exception {
        var query = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/gfeature/ofrep/v1/evaluate/flags/hello", exchange -> {
            try (exchange) {
                query.set(exchange.getRequestURI().getQuery());
                byte[] body = "{\"key\":\"hello\",\"value\":\"ok\",\"variant\":\"a\",\"reason\":\"STATIC\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        var config = GFeatureConfig.builder().endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                .environment("prod").clientToken("one").mode(Mode.REMOTE_OFREP).disableRemoteHealthCheck(true);
        try {
            for (String project : new String[] { null, "checkout" }) {
                var provider = new GFeatureProvider(config.project(project).build());
                try {
                    provider.initialize(ImmutableContext.EMPTY);
                    assertEquals("ok", provider.getStringEvaluation("hello", "fallback", ImmutableContext.EMPTY).getValue());
                    assertEquals((project == null ? "" : "project=checkout&") + "environment=prod&to_headless=true", query.get());
                } finally { provider.shutdown(); }
            }
        } finally { server.stop(0); }
        assertThrows(IllegalArgumentException.class, () -> config.project(null).clientToken("").build());
    }
}
