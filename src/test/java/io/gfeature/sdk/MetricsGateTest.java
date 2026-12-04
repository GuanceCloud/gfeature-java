package io.gfeature.sdk;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.ImmutableContext;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

class MetricsGateTest {
    @Test
    void recognizesOtlpInMetricsExporterList() {
        for (String setting : List.of("", "console, otlp", "otlp,console")) {
            assertTrue(TelemetryRuntime.includesOtlpMetrics(setting), setting);
        }
        for (String setting : List.of("console", "none,otlp", "my-otlp")) {
            assertFalse(TelemetryRuntime.includesOtlpMetrics(setting), setting);
        }
    }

    @ParameterizedTest @EnumSource(Mode.class)
    void metricsFailureAllowsBothModes(Mode mode) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"key\":\"rollout\",\"value\":true,\"variant\":\"on\",\"reason\":\"STATIC\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        });
        server.start();
        try {
            var config = GFeatureConfig.builder().project("conformance").environment("test").mode(mode);
            if (mode == Mode.LOCAL_SNAPSHOT) config.initialSnapshot(TestData.evaluatorSnapshot());
            else config.endpoint("http://127.0.0.1:" + server.getAddress().getPort()).disableRemoteHealthCheck(true);
            var ctx = new ImmutableContext("user-3");
            for (TelemetryConfig telemetry : List.of(TelemetryConfig.DEFAULT, TelemetryConfig.disabledConfig())) {
                var missing = new GFeatureProvider(config.telemetry(telemetry).build());
                assertThrows(dev.openfeature.sdk.exceptions.ProviderNotReadyError.class, () -> missing.initialize(ctx));
                assertEquals(ErrorCode.PROVIDER_NOT_READY, missing.getBooleanEvaluation("rollout", false, ctx).getErrorCode());
                missing.shutdown();
            }
            var collecting = TestData.telemetry(null);
            var healthy = new AtomicBoolean(true);
            var provider = new GFeatureProvider(config.telemetry(new TelemetryConfig(false, null,
                    collecting.meterProvider(), () -> healthy.get() ? collecting.exportedPipelines().get() : List.of())).build());
            try {
                provider.initialize(ctx);
                assertTrue(provider.getBooleanEvaluation("rollout", false, ctx).getValue());
                healthy.set(false);
                assertTrue(provider.getBooleanEvaluation("rollout", false, ctx).getValue());
                healthy.set(true);
                assertTrue(provider.getBooleanEvaluation("rollout", false, ctx).getValue());
                assertEquals(mode == Mode.REMOTE_OFREP ? 3 : 0, requests.get());
            } finally { provider.shutdown(); }
        } finally { server.stop(0); }
    }
}
