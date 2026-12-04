package io.gfeature.sdk;

import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.trace.TracerProvider;
import java.util.Collection;
import java.util.function.Supplier;

/** Application-owned OpenTelemetry providers. The legacy exportedPipelines argument is ignored. */
public record TelemetryConfig(boolean disabled, TracerProvider tracerProvider, MeterProvider meterProvider,
                              Supplier<Collection<String>> exportedPipelines, Collection<String> metricMetadataKeys) {
    public TelemetryConfig {
        metricMetadataKeys = java.util.List.copyOf(metricMetadataKeys);
    }

    public TelemetryConfig(boolean disabled, TracerProvider tracerProvider, MeterProvider meterProvider,
                           Supplier<Collection<String>> exportedPipelines) {
        this(disabled, tracerProvider, meterProvider, exportedPipelines, java.util.List.of());
    }

    public TelemetryConfig(boolean disabled, TracerProvider tracerProvider, MeterProvider meterProvider) {
        this(disabled, tracerProvider, meterProvider, null);
    }

    public static final TelemetryConfig DEFAULT = new TelemetryConfig(false, null, null);

    public static TelemetryConfig disabledConfig() {
        return new TelemetryConfig(true, null, null);
    }
}
