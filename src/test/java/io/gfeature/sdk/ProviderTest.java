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
import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.ImmutableTrackingEventDetails;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.Value;
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ProviderTest {
    @Test
    void contextNormalizationRejectsUnsafeNumbersAndCycles() {
        assertThrows(IllegalArgumentException.class,
                () -> JsonSupport.jsonCompatible(9_007_199_254_740_992L));
        assertThrows(IllegalArgumentException.class,
                () -> JsonSupport.jsonCompatible(String.valueOf((char) 0xD800)));
        assertThrows(IllegalArgumentException.class,
                () -> Contexts.evaluationMap(Map.of(String.valueOf((char) 0xD800), true)));
        Map<String, Object> circular = new HashMap<>();
        circular.put("self", circular);
        assertThrows(IllegalArgumentException.class, () -> JsonSupport.jsonCompatible(circular));
    }

    @Test
    void contextAndDefaultNormalizationRejectSharedGraphsOverNodeBudget() {
        List<Object> shared = new ArrayList<>();
        shared.add(0);
        for (int level = 0; level < 17; level++) {
            List<Object> parent = new ArrayList<>();
            parent.add(shared);
            parent.add(shared);
            shared = parent;
        }
        List<Object> graph = shared;

        IllegalArgumentException context = assertThrows(IllegalArgumentException.class,
                () -> Contexts.evaluationMap(Map.of("value", graph)));
        assertTrue(context.getMessage().contains("node budget 100000"));
        IllegalArgumentException fallback = assertThrows(IllegalArgumentException.class,
                () -> JsonSupport.runtimeCompatible(graph));
        assertTrue(fallback.getMessage().contains("node budget 100000"));
    }

    @Test
    void shutdownBeforeInitializeIsTerminal() throws Exception {
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test")
                .initialSnapshot(TestData.evaluatorSnapshot())
                .telemetry(TelemetryConfig.disabledConfig()).build());
        assertEquals(ErrorCode.PROVIDER_NOT_READY,
                provider.getBooleanEvaluation("rollout", false, ImmutableContext.EMPTY).getErrorCode());
        provider.shutdown();
        assertEquals(ErrorCode.PROVIDER_NOT_READY,
                provider.getBooleanEvaluation("rollout", false, ImmutableContext.EMPTY).getErrorCode());
        assertThrows(IllegalStateException.class, provider::refresh);
        assertThrows(IllegalStateException.class, provider::checkHealth);
        assertThrows(IllegalStateException.class, () -> provider.updateTrustedSigningKeys(Map.of()));
        provider.track("closed", ImmutableContext.EMPTY, null);
        assertEquals("track", provider.diagnostics().lastErrorOperation());
        assertThrows(ProviderNotReadyError.class, () -> provider.initialize(ImmutableContext.EMPTY));
        assertEquals(ProviderStatus.NOT_READY, provider.diagnostics().state());
    }

    @Test
    void resolvesAllTypesThroughOpenFeature() throws Exception {
        ObjectNode data = TestData.evaluatorSnapshot().root().deepCopy();
        ObjectNode flags = (ObjectNode) data.path("flags");
        ObjectNode text = flags.putObject("text");
        text.put("key", "text").put("type", "string").put("enabled", true).put("offVariant", "value");
        text.putObject("variants").put("value", "hello");
        ObjectNode object = flags.putObject("object");
        object.put("key", "object").put("type", "object").put("enabled", true).put("offVariant", "value");
        object.putObject("variants").putObject("value").put("answer", 42);
        Snapshot snapshot = Snapshot.fromNode(data);
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test").initialSnapshot(snapshot).build());
        assertFalse(provider.getProviderHooks().isEmpty());

        OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
        try {
            api.setProviderAndWait(provider);
            Client client = api.getClient();
            ImmutableContext context = new ImmutableContext("user-3");
            assertTrue(client.getBooleanValue("rollout", false, context));
            assertEquals("hello", client.getStringValue("text", "fallback", context));
            assertEquals(0, client.getIntegerValue("disabled", 99, context));
            assertEquals(0.0, client.getDoubleValue("disabled", 99.0, context));
            assertEquals(0.0, provider.getDoubleEvaluation(
                    "disabled", 9_007_199_254_740_992d, context).getValue());
            Value result = client.getObjectValue("object", Value.objectToValue(Map.of()), context);
            assertEquals(42, result.asStructure().asObjectMap().get("answer"));
            ProviderEvaluation<Value> largeDefault = provider.getObjectEvaluation(
                    "object", Value.objectToValue(Map.of("unsafe", 9_007_199_254_740_992d)), context);
            assertEquals(42, largeDefault.getValue().asStructure().asObjectMap().get("answer"));
            assertNull(largeDefault.getErrorCode());
            assertEquals(ProviderStatus.READY, provider.diagnostics().state());
        } finally {
            api.shutdown();
        }
        assertEquals(ProviderStatus.NOT_READY, provider.diagnostics().state());
    }

    @Test
    void remoteOfrepUsesHealthCheckDynamicTokenAndCodeDefault() throws Exception {
        List<String> tokens = new CopyOnWriteArrayList<>();
        AtomicInteger tokenCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> handleRemote(exchange, tokens));
        server.start();
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                .project("remote").environment("test").mode(Mode.REMOTE_OFREP)
                .tokenSource(() -> "token-" + tokenCalls.incrementAndGet())
                .telemetry(TelemetryConfig.disabledConfig())
                .build());
        try {
            provider.initialize(ImmutableContext.EMPTY);
            ProviderEvaluation<Boolean> resolved = provider.getBooleanEvaluation(
                    "remote", false, new ImmutableContext("user-1"));
            assertTrue(resolved.getValue());
            assertEquals("on", resolved.getVariant());
            ProviderEvaluation<String> codeDefault = provider.getStringEvaluation(
                    "code-default", "fallback", new ImmutableContext("user-1"));
            assertEquals("fallback", codeDefault.getValue());
            assertEquals(null, codeDefault.getErrorCode());
            ProviderEvaluation<Boolean> malformed = provider.getBooleanEvaluation(
                    "malformed-error", false, new ImmutableContext("user-1"));
            assertFalse(malformed.getValue());
            assertEquals(ErrorCode.PARSE_ERROR, malformed.getErrorCode());
            assertEquals(List.of("token-1", "token-2", "token-3", "token-4"), tokens);
        } finally {
            provider.shutdown();
            server.stop(0);
        }
    }

    @Test
    void shutdownWaitsForInFlightStartupHealthCheck() throws Exception {
        CountDownLatch healthStarted = new CountDownLatch(1);
        CountDownLatch releaseHealth = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/healthz", exchange -> {
            healthStarted.countDown();
            try {
                releaseHealth.await(2, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                exchange.close();
            }
        });
        server.start();
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                .project("remote").environment("test").mode(Mode.REMOTE_OFREP)
                .telemetry(TelemetryConfig.disabledConfig()).build());
        AtomicReference<Throwable> initializationFailure = new AtomicReference<>();
        AtomicBoolean closed = new AtomicBoolean();
        CountDownLatch closeStarted = new CountDownLatch(1);
        Thread initializing = new Thread(() -> {
            try {
                provider.initialize(ImmutableContext.EMPTY);
            } catch (Throwable error) {
                initializationFailure.set(error);
            }
        });
        Thread closing = new Thread(() -> {
            closeStarted.countDown();
            provider.shutdown();
            closed.set(true);
        });
        try {
            initializing.start();
            assertTrue(healthStarted.await(1, TimeUnit.SECONDS));
            closing.start();
            assertTrue(closeStarted.await(1, TimeUnit.SECONDS));
            assertFalse(waitFor(closed, 100));
            releaseHealth.countDown();
            initializing.join(2_000);
            closing.join(2_000);
            assertFalse(initializing.isAlive());
            assertFalse(closing.isAlive());
            assertNull(initializationFailure.get());
            assertTrue(closed.get());
        } finally {
            releaseHealth.countDown();
            provider.shutdown();
            server.stop(0);
        }
    }

    @Test
    void trackingPreservesNullContextValuesInAnImmutableCopy() throws Exception {
        java.util.concurrent.atomic.AtomicReference<TrackingEvent> tracked = new java.util.concurrent.atomic.AtomicReference<>();
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test")
                .initialSnapshot(TestData.evaluatorSnapshot())
                .trackingHandler(tracked::set).build());
        try {
            provider.initialize(ImmutableContext.EMPTY);
            provider.track("nullable", new ImmutableContext(
                    "user-1", Map.of("nullable", new Value())), null);
            assertNotNull(tracked.get());
            assertTrue(tracked.get().context().containsKey("nullable"));
            assertNull(tracked.get().context().get("nullable"));
            assertThrows(UnsupportedOperationException.class,
                    () -> tracked.get().context().put("changed", true));
            provider.track("anonymous", new ImmutableContext(
                    null, Map.of("targetingKey", new Value())), null);
            assertEquals("", tracked.get().targetingKey());
            tracked.set(null);
            provider.track("invalid", ImmutableContext.EMPTY,
                    new ImmutableTrackingEventDetails(Double.NaN));
            assertNull(tracked.get());
            assertEquals("track", provider.diagnostics().lastErrorOperation());
        } finally {
            provider.shutdown();
        }
    }

    private static void handleRemote(HttpExchange exchange, List<String> tokens) throws IOException {
        tokens.add(exchange.getRequestHeaders().getFirst("X-Token"));
        byte[] payload;
        int status = 200;
        if (exchange.getRequestURI().getPath().equals("/healthz")) {
            payload = new byte[0];
            status = 204;
        } else if (exchange.getRequestURI().getPath().endsWith("/code-default")) {
            exchange.getRequestBody().readAllBytes();
            payload = "{\"key\":\"code-default\",\"reason\":\"DEFAULT\"}"
                    .getBytes(StandardCharsets.UTF_8);
        } else if (exchange.getRequestURI().getPath().endsWith("/malformed-error")) {
            exchange.getRequestBody().readAllBytes();
            payload = "{\"key\":\"malformed-error\",\"value\":true,\"errorCode\":{\"bad\":1}}"
                    .getBytes(StandardCharsets.UTF_8);
        } else {
            exchange.getRequestBody().readAllBytes();
            payload = ("{\"key\":\"remote\",\"value\":true,\"variant\":\"on\","
                    + "\"reason\":\"TARGETING_MATCH\",\"metadata\":{\"revision\":7}}")
                    .getBytes(StandardCharsets.UTF_8);
        }
        exchange.sendResponseHeaders(status, payload.length);
        if (payload.length > 0) exchange.getResponseBody().write(payload);
        exchange.close();
    }

    private static boolean waitFor(AtomicBoolean value, long milliseconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds);
        while (!value.get() && System.nanoTime() < deadline) Thread.sleep(5);
        return value.get();
    }
}
