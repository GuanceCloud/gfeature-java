package io.gfeature.sdk;

import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.trace.TracerProvider;

/** Application-owned OpenTelemetry providers for tracing and the default metrics mode. */
public record TelemetryConfig(boolean disabled, TracerProvider tracerProvider, MeterProvider meterProvider) {
    public static final TelemetryConfig DEFAULT = new TelemetryConfig(false, null, null);

    public static TelemetryConfig disabledConfig() {
        return new TelemetryConfig(true, null, null);
    }
}
