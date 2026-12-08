package io.gfeature.sdk;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.nio.file.Files;
import java.nio.file.Path;

final class TestData {
    private TestData() {}

    static GFeatureConfig.Builder builder() {
        return GFeatureConfig.builder().telemetry(telemetry(null));
    }

    private static final TelemetryConfig METRICS = newMetricsFixture(metric -> {});

    static TelemetryConfig telemetry(TracerProvider tracer) {
        return new TelemetryConfig(false, tracer, METRICS.meterProvider(), METRICS.exportedPipelines());
    }

    static TelemetryConfig newMetricsFixture(Consumer<MetricData> onEvaluations) {
        Set<String> ids = java.util.concurrent.ConcurrentHashMap.newKeySet();
        MetricExporter sink = new MetricExporter() {
            public AggregationTemporality getAggregationTemporality(InstrumentType type) { return AggregationTemporality.CUMULATIVE; }
            public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { ids.clear(); return flush(); }
            public CompletableResultCode export(Collection<MetricData> batch) {
                for (MetricData metric : batch) {
                    if (!metric.getName().equals("gfeature.evaluations")) continue;
                    onEvaluations.accept(metric);
                    for (var point : metric.getLongSumData().getPoints()) {
                        String id = point.getAttributes().get(AttributeKey.stringKey("gfeature.pipeline.id"));
                        if (id != null) ids.add(id);
                    }
                }
                return flush();
            }
        };
        var reader = PeriodicMetricReader.create(sink);
        var meter = SdkMeterProvider.builder().registerMetricReader(reader).build();
        return new TelemetryConfig(false, null, meter, () -> {
            var result = reader.forceFlush().join(2, TimeUnit.SECONDS);
            return result.isSuccess() ? Set.copyOf(ids) : Set.of();
        });
    }

    static ObjectNode read(String relative) throws IOException {
        return JsonSupport.parseObject(bytes(relative));
    }

    static byte[] bytes(String relative) throws IOException {
        Path root = Path.of(System.getProperty("gfeature.root", "."));
        return Files.readAllBytes(root.resolve(relative));
    }

    static Snapshot evaluatorSnapshot() throws IOException {
        return Snapshot.fromNode((ObjectNode) read("testdata/evaluator-v1/vectors.json").path("snapshot"));
    }
}
