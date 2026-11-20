package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openfeature.sdk.Client;
import static io.opentelemetry.api.common.AttributeKey.stringKey;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class TelemetryTest {
    @Test
    void injectedTracerReceivesEvaluationAndRemainsApplicationOwned() throws Exception {
        CollectingExporter exporter = new CollectingExporter();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        var snapshot = (ObjectNode) TestData.read("testdata/evaluator-v1/vectors.json").path("snapshot");
        ((ObjectNode) snapshot.at("/flags/disabled/variants")).put("zero", 0.5);
        GFeatureProvider provider = new GFeatureProvider(GFeatureConfig.builder()
                .project("conformance").environment("test")
                .initialSnapshot(Snapshot.fromNode(snapshot))
                .telemetry(new TelemetryConfig(false, tracerProvider, null))
                .build());
        OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
        try {
            api.setProviderAndWait(provider);
            Client client = api.getClient();
            assertTrue(client.getBooleanValue("rollout", false, new ImmutableContext("user-3")));
            assertEquals(42, client.getIntegerValue("disabled", 42));
        } finally {
            api.shutdown();
        }

        SpanData evaluation = exporter.spans.stream()
                .filter(span -> span.getName().equals("gfeature.evaluate"))
                .findFirst().orElseThrow();
        assertEquals("rollout", evaluation.getAttributes().get(
                io.opentelemetry.api.common.AttributeKey.stringKey("gfeature.flag_key")));

        var mismatch = exporter.spans.stream()
                .filter(span -> span.getName().equals("gfeature.evaluate"))
                .filter(span -> "disabled".equals(span.getAttributes().get(stringKey("gfeature.flag_key"))))
                .findFirst().orElseThrow();
        assertEquals("error", mismatch.getAttributes().get(stringKey("gfeature.outcome")));
        assertEquals("TYPE_MISMATCH", mismatch.getAttributes().get(stringKey("gfeature.error_code")));

        tracerProvider.get("application").spanBuilder("after-provider-shutdown").startSpan().end();
        assertTrue(exporter.spans.stream().anyMatch(span -> span.getName().equals("after-provider-shutdown")));
        tracerProvider.shutdown().join(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static final class CollectingExporter implements SpanExporter {
        private final List<SpanData> spans = new CopyOnWriteArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> values) {
            spans.addAll(values);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
