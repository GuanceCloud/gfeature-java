package io.gfeature.sdk;

import java.net.URI;
import java.util.Arrays;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.context.Context;
import dev.openfeature.sdk.ProviderEvaluation;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Scope;

final class TelemetryRuntime {
    static final String INSTRUMENTATION_NAME = "io.gfeature.sdk";

    private interface Counter { void add(long value, Attributes attributes); }
    private interface Histogram { void record(double value, Attributes attributes); }

    private final DataKitMetrics direct;
    private final boolean enabled;
    final boolean metricsConfigured;
    private final Attributes base;
    private final EvaluationMetadata metadata;
    private final Tracer tracer;
    private final Counter evaluations;
    private final Histogram evaluationDuration;
    private final Counter refreshes;
    private final Histogram refreshDuration;
    private final Counter healthChecks;
    private final Histogram healthDuration;
    private final Counter sseConnections;
    private final Counter sseEvents;
    private final Counter hookInvocations;
    private final Counter trackingEvents;

    TelemetryRuntime(GFeatureConfig config) {
        enabled = !config.telemetry().disabled();
        metadata = new EvaluationMetadata(config.telemetry().metricMetadataKeys());
        base = Attributes.builder()
                .put("gfeature.project", config.project())
                .put("gfeature.environment", config.environment())
                .put("gfeature.mode", config.mode().wireValue())
                .put("feature_flag.provider.name", "gfeature")
                .build();
        direct = enabled ? DataKitMetrics.configured(System.getenv("GFEATURE_METRICS_EXPORTER"),
                System.getenv("GFEATURE_DATAKIT_METRICS_ENDPOINT")) : null;
        metricsConfigured = enabled && (direct != null || config.telemetry().meterProvider() != null || datawayMetricsConfigured());
        if (!enabled) {
            tracer = null;
            evaluations = refreshes = healthChecks = sseConnections = sseEvents = hookInvocations = trackingEvents = null;
            evaluationDuration = refreshDuration = healthDuration = null;
            return;
        }
        TracerProvider tracerProvider = config.telemetry().tracerProvider() == null
                ? GlobalOpenTelemetry.get().getTracerProvider() : config.telemetry().tracerProvider();
        MeterProvider meterProvider = config.telemetry().meterProvider() == null
                ? GlobalOpenTelemetry.get().getMeterProvider() : config.telemetry().meterProvider();
        tracer = tracerProvider.get(INSTRUMENTATION_NAME);
        Meter meter = direct == null ? meterProvider.get(INSTRUMENTATION_NAME) : null;
        evaluations = counter(meter, "gfeature.evaluations");
        evaluationDuration = histogram(meter, "gfeature.evaluation.duration");
        refreshes = counter(meter, "gfeature.snapshot.refreshes");
        refreshDuration = histogram(meter, "gfeature.snapshot.refresh.duration");
        healthChecks = counter(meter, "gfeature.center.health_checks");
        healthDuration = histogram(meter, "gfeature.center.health_check.duration");
        sseConnections = counter(meter, "gfeature.sse.connections");
        sseEvents = counter(meter, "gfeature.sse.events");
        hookInvocations = counter(meter, "gfeature.hook.invocations");
        trackingEvents = counter(meter, "gfeature.tracking.events");
    }

    private Counter counter(Meter meter, String name) {
        if (direct != null) return (value, labels) -> direct.record(name, value, labels, false);
        var builder = meter.counterBuilder(name);
        if (name.equals("gfeature.evaluations")) builder.setDescription("Feature flag evaluations");
        return builder.build()::add;
    }

    private Histogram histogram(Meter meter, String name) {
        if (direct != null) return (value, labels) -> direct.record(name, value, labels, true);
        return meter.histogramBuilder(name).setUnit("ms").build()::record;
    }

    void flushMetrics() {
        if (direct != null) direct.flush();
    }

    private static boolean datawayMetricsConfigured() {
        if (Boolean.parseBoolean(System.getenv("OTEL_SDK_DISABLED"))) return false;
        String protocol = System.getenv("OTEL_EXPORTER_OTLP_METRICS_PROTOCOL");
        if (protocol == null || protocol.isBlank()) protocol = System.getenv("OTEL_EXPORTER_OTLP_PROTOCOL");
        if (protocol != null && !protocol.isBlank() && !protocol.equals("http/protobuf")) return false;
        if (!includesOtlpMetrics(System.getenv("OTEL_METRICS_EXPORTER"))) return false;
        String endpoint = System.getenv("OTEL_EXPORTER_OTLP_METRICS_ENDPOINT");
        if (endpoint == null || endpoint.isBlank()) {
            String base = System.getenv("OTEL_EXPORTER_OTLP_ENDPOINT");
            if (base == null) return false;
            endpoint = base.replaceFirst("/+$", "") + "/v1/metrics";
        }
        String headers = System.getenv("OTEL_EXPORTER_OTLP_METRICS_HEADERS");
        if (headers == null || headers.isBlank()) headers = System.getenv("OTEL_EXPORTER_OTLP_HEADERS");
        if (headers == null) return false;
        boolean token = false, headless = false;
        for (String entry : headers.split(",")) {
            String[] pair = entry.trim().split("=", 2);
            if (pair.length != 2) continue;
            if ("X-Token".equalsIgnoreCase(pair[0])) token = !pair[1].isBlank();
            if ("To-Headless".equalsIgnoreCase(pair[0])) headless = "true".equals(pair[1]);
        }
        try {
            URI uri = URI.create(endpoint);
            return token && headless && uri.getHost() != null && "/otel/v1/metrics".equals(uri.getPath())
                    && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()));
        } catch (IllegalArgumentException e) { return false; }
    }

    static boolean includesOtlpMetrics(String setting) {
        if (setting == null || setting.isBlank()) return true;
        var exporters = Arrays.stream(setting.split(",")).map(String::trim).toList();
        return exporters.contains("otlp") && !exporters.contains("none");
    }

    boolean enabled() {
        return enabled;
    }

    EvaluationOperation startEvaluation(String flagKey) {
        return startEvaluation(flagKey, java.time.Instant.now(), System.nanoTime());
    }

    EvaluationOperation startEvaluation(String flagKey, java.time.Instant start, long startedNanos) {
        if (!enabled) return new EvaluationOperation(null, Attributes.empty(), 0);
        Attributes attributes = attributes()
                .put("gfeature.flag_key", flagKey)
                .put("feature_flag.key", flagKey)
                .build();
        Span span = tracer.spanBuilder("gfeature.evaluate").setStartTimestamp(start).setAllAttributes(attributes).startSpan();
        return new EvaluationOperation(span, attributes, startedNanos);
    }

    Operation startOperation(String name) {
        if (!enabled) return new Operation(name, null, 0);
        Span span = tracer.spanBuilder(name)
                .setSpanKind(SpanKind.CLIENT)
                .setAllAttributes(base)
                .startSpan();
        return new Operation(name, span, System.nanoTime());
    }

    void recordSseEvent(String eventType) {
        if (!enabled) return;
        String label = "snapshot".equals(eventType) ? "snapshot" : "other";
        Attributes attributes = attributes().put("gfeature.sse.event_type", label).build();
        sseEvents.add(1, attributes);
        Span.current().addEvent("gfeature.sse.event", attributes);
    }

    void recordHook(String stage, String flagKey, Throwable error) {
        if (!enabled) return;
        Attributes attributes = attributes()
                .put("gfeature.hook.stage", stage)
                .put("gfeature.flag_key", flagKey)
                .build();
        hookInvocations.add(1, attributes);
        Span span = Span.current();
        span.addEvent("gfeature.hook." + stage, attributes);
        if (error != null) span.recordException(error);
    }

    void recordTracking(String name, Throwable error) {
        if (!enabled) return;
        Attributes attributes = attributes()
                .put("gfeature.tracking.name", name)
                .put("gfeature.outcome", error == null ? "success" : "error")
                .build();
        trackingEvents.add(1, attributes);
        Span.current().addEvent("gfeature.track", attributes);
    }

    private AttributesBuilder attributes() {
        return Attributes.builder().putAll(base);
    }

    final class EvaluationOperation {
        private final Span span;
        private final Attributes initial;
        private final long started;

        private EvaluationOperation(Span span, Attributes initial, long started) {
            this.span = span;
            this.initial = initial;
            this.started = started;
        }

        Scope makeCurrent() {
            return span == null ? () -> {} : span.makeCurrent();
        }

        void finish(ProviderEvaluation<?> result, Object defaultValue) {
            if (span == null) return;
            String error = result == null ? "GENERAL" : result.getErrorCode() == null ? "" : result.getErrorCode().name();
            String reason = result == null ? "ERROR" : result.getReason();
            String variant = result == null || result.getVariant() == null ? "" : result.getVariant();
            var attributes = Attributes.builder().putAll(initial)
                    .put("gfeature.outcome", error.isEmpty() ? "success" : "error")
                    .put("gfeature.reason", reason)
                    .put("gfeature.error_code", error)
                    .put("feature_flag.result.reason", reason)
                    .put("feature_flag.result.variant", variant)
                    .put("error.type", error);
            if (!error.isEmpty()) {
                if (defaultValue instanceof Boolean value) attributes.put("gfeature.fallback_boolean", value);
                if (result != null && result.getFlagMetadata() != null) {
                    Object key = result.getFlagMetadata().asUnmodifiableMap().get("gfeature.fallback_variant");
                    if (key instanceof String variantKey) attributes.put("gfeature.fallback_variant", variantKey);
                }
            }
            var metrics = attributes.build().toBuilder();
            var event = attributes;
            if (result != null && result.getFlagMetadata() != null) {
                metadata.append(result.getFlagMetadata().asUnmodifiableMap(), metrics, event, !error.isEmpty());
            }
            var metricAttrs = metrics.build();
            var eventAttrs = event.build();
            evaluations.add(1, metricAttrs);
            evaluationDuration.record(elapsedMillis(started), metricAttrs);
            GlobalOpenTelemetry.getOrNoop().getLogsBridge().get(INSTRUMENTATION_NAME)
                    .logRecordBuilder().setBody("gfeature.evaluate").setSeverity(Severity.INFO)
                    .setAllAttributes(eventAttrs).setContext(Context.current().with(span)).emit();
            span.setAllAttributes(eventAttrs);
            if (!error.isEmpty()) span.setStatus(StatusCode.ERROR, result == null ? "evaluation failed" : result.getErrorMessage());
            span.end();
        }
    }

    final class Operation {
        private final String name;
        private final Span span;
        private final long started;

        private Operation(String name, Span span, long started) {
            this.name = name;
            this.span = span;
            this.started = started;
        }

        Scope makeCurrent() {
            return span == null ? () -> {} : span.makeCurrent();
        }

        void finish(Throwable error) {
            if (span == null) return;
            Attributes attributes = attributes().put("gfeature.outcome", error == null ? "success" : "error").build();
            double duration = elapsedMillis(started);
            switch (name) {
                case "gfeature.snapshot.refresh" -> {
                    refreshes.add(1, attributes);
                    refreshDuration.record(duration, attributes);
                }
                case "gfeature.center.health_check" -> {
                    healthChecks.add(1, attributes);
                    healthDuration.record(duration, attributes);
                }
                case "gfeature.sse.connect" -> sseConnections.add(1, attributes);
                default -> { }
            }
            span.setAllAttributes(attributes);
            if (error != null) {
                span.recordException(error);
                span.setStatus(StatusCode.ERROR, error.getMessage());
            }
            span.end();
        }
    }

    private static double elapsedMillis(long started) {
        return (System.nanoTime() - started) / 1_000_000.0;
    }
}
