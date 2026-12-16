package io.gfeature.sdk;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.EventProvider;
import dev.openfeature.sdk.Hook;
import dev.openfeature.sdk.Metadata;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.ProviderEventDetails;
import dev.openfeature.sdk.ProviderState;
import dev.openfeature.sdk.TrackingEventDetails;
import dev.openfeature.sdk.Value;
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;
import io.opentelemetry.context.Scope;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.concurrent.locks.ReentrantLock;

/** OpenFeature Provider backed by local GFeature snapshots or remote OFREP. */
public final class GFeatureProvider extends EventProvider {
    private final Metadata metadata;

    private final GFeatureConfig config;
    private static final String METRICS_UNAVAILABLE = "configure OpenTelemetry Metrics by passing TelemetryConfig(false, tracerProvider, meterProvider), configure the DataWay OTLP endpoint and headers, or select the DataKit metrics writer";
    private final TelemetryRuntime telemetry;
    private final SnapshotRuntime runtime;
    private final OfrepClient ofrep;
    private final Hook<?> hook;
    private final ReentrantLock operationLock = new ReentrantLock();

    public GFeatureProvider(GFeatureConfig config) {
        this(config, "gfeature");
    }

    GFeatureProvider(GFeatureConfig config, String name) {
        this.config = config;
        telemetry = new TelemetryRuntime(config);
        metadata = new DecisionRead.ProviderMetadata(name, telemetry);
        hook = telemetry.enabled() ? new TelemetryHook(telemetry) : null;
        RuntimeEvents events = new RuntimeEvents() {
            @Override public void stale(String message) { emitStale(message); }
            @Override public void ready(long revision) { emitReady(revision); }
            @Override public void changed(List<String> flags, long revision) { emitChanged(flags, revision); }
            @Override public void error(String message) { emitError(message); }
        };
        runtime = new SnapshotRuntime(config, telemetry, events);
        ofrep = new OfrepClient(config, runtime.transport, telemetry);
    }

    @Override
    public Metadata getMetadata() {
        return metadata;
    }

    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public List<Hook> getProviderHooks() {
        if (hook == null) return List.of();
        List<Hook> hooks = new ArrayList<>(1);
        hooks.add((Hook) hook);
        return hooks;
    }

    @Override
    public void initialize(EvaluationContext evaluationContext) {
        operationLock.lock();
        try {
            if (!telemetry.metricsConfigured) throw new IllegalStateException(METRICS_UNAVAILABLE);
            if (runtime.readyForEvaluation()) return;
            if (config.mode() == Mode.REMOTE_OFREP && !config.disableRemoteHealthCheck()) {
                checkHealth();
            }
            runtime.initialize();
            runtime.clearError("init");
        } catch (RuntimeException error) {
            runtime.recordError("init", error);
            throw new ProviderNotReadyError(error.getMessage(), error);
        } finally {
            operationLock.unlock();
        }
    }

    @Override
    public void shutdown() {
        operationLock.lock();
        try {
            runtime.shutdown();
            telemetry.flushMetrics();
        } finally {
            try {
                super.shutdown();
            } finally {
                operationLock.unlock();
            }
        }
    }

    @Override
    public ProviderEvaluation<Boolean> getBooleanEvaluation(
            String key, Boolean defaultValue, EvaluationContext context) {
        return evaluate(key, defaultValue, () -> {
            Resolution resolution = resolve(key, defaultValue, context);
            if (resolution.errorCode().isEmpty() && !(resolution.value() instanceof Boolean)) {
                resolution = resolution.typeError(key, defaultValue, "resolved value is not boolean");
            }
            Boolean value = resolution.errorCode().isEmpty() ? (Boolean) resolution.value() : defaultValue;
            return OpenFeatureAdapter.evaluation(value, resolution);
        });
    }

    @Override
    public ProviderEvaluation<String> getStringEvaluation(
            String key, String defaultValue, EvaluationContext context) {
        return evaluate(key, defaultValue, () -> {
            Resolution resolution = resolve(key, defaultValue, context);
            if (resolution.errorCode().isEmpty() && !(resolution.value() instanceof String)) {
                resolution = resolution.typeError(key, defaultValue, "resolved value is not string");
            }
            String value = resolution.errorCode().isEmpty() ? (String) resolution.value() : defaultValue;
            return OpenFeatureAdapter.evaluation(value, resolution);
        });
    }

    @Override
    public ProviderEvaluation<Integer> getIntegerEvaluation(
            String key, Integer defaultValue, EvaluationContext context) {
        return evaluate(key, defaultValue, () -> {
            Resolution resolution = resolve(key, defaultValue, context);
            if (resolution.errorCode().isEmpty()) {
                Object value = resolution.value();
                if (!(value instanceof Number number)
                        || !Double.isFinite(number.doubleValue())
                        || number.doubleValue() != Math.rint(number.doubleValue())
                        || number.doubleValue() < Integer.MIN_VALUE
                        || number.doubleValue() > Integer.MAX_VALUE) {
                    resolution = resolution.typeError(key, defaultValue, "resolved value is not an integer");
                } else {
                    resolution.value(number.intValue());
                }
            }
            Integer result = resolution.errorCode().isEmpty() ? (Integer) resolution.value() : defaultValue;
            return OpenFeatureAdapter.evaluation(result, resolution);
        });
    }

    @Override
    public ProviderEvaluation<Double> getDoubleEvaluation(
            String key, Double defaultValue, EvaluationContext context) {
        return evaluate(key, defaultValue, () -> {
            Resolution resolution = resolve(key, defaultValue, context);
            if (resolution.errorCode().isEmpty()) {
                Object value = resolution.value();
                if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
                    resolution = resolution.typeError(key, defaultValue, "resolved value is not a number");
                } else {
                    resolution.value(number.doubleValue());
                }
            }
            Double result = resolution.errorCode().isEmpty() ? (Double) resolution.value() : defaultValue;
            return OpenFeatureAdapter.evaluation(result, resolution);
        });
    }

    @Override
    public ProviderEvaluation<Value> getObjectEvaluation(
            String key, Value defaultValue, EvaluationContext context) {
        return evaluate(key, defaultValue, () -> {
            Object defaultObject;
            try {
                defaultObject = Contexts.fromValue(defaultValue);
            } catch (RuntimeException error) {
                return OpenFeatureAdapter.evaluation(defaultValue,
                        Resolution.error(defaultValue, "TYPE_MISMATCH", "default object value is invalid"));
            }
            Resolution resolution = resolve(key, defaultObject, context);
            if (!resolution.errorCode().isEmpty()) {
                return OpenFeatureAdapter.evaluation(defaultValue, resolution);
            }
            if (!(resolution.value() instanceof Map<?, ?>) && !(resolution.value() instanceof List<?>)) {
                resolution = resolution.typeError(key, defaultObject, "resolved value is not an object");
                return OpenFeatureAdapter.evaluation(defaultValue, resolution);
            }
            Value value;
            try {
                value = Value.objectToValue(resolution.value());
            } catch (RuntimeException error) {
                resolution = resolution.typeError(key, defaultObject, "resolved object value is invalid");
                value = defaultValue;
            }
            return OpenFeatureAdapter.evaluation(value, resolution);
        });
    }

    boolean readyForTracking() { return runtime.readyForEvaluation(); }

    boolean hasTrackingHandler() { return config.trackingHandler() != null; }

    @Override
    public void track(String eventName, EvaluationContext evaluationContext, TrackingEventDetails details) {
        if (!runtime.readyForEvaluation()) {
            IllegalStateException error = new IllegalStateException("provider is not initialized");
            runtime.recordError("track", error);
            telemetry.recordTracking(eventName, error);
            return;
        }
        Map<String, Object> context;
        Map<String, Object> attributes;
        double value;
        try {
            context = Contexts.evaluation(evaluationContext);
            attributes = details == null ? Map.of() : Contexts.evaluationMap(details.asObjectMap());
            value = details == null ? 0 : details.getValue().map(Number::doubleValue).orElse(0.0);
            if (!Double.isFinite(value)) throw new IllegalArgumentException("tracking value must be finite");
        } catch (RuntimeException error) {
            runtime.recordError("track", error);
            telemetry.recordTracking(eventName, error);
            return;
        }
        Object targeting = context.get("targetingKey");
        TrackingEvent event = new TrackingEvent(
                eventName, targeting instanceof String text ? text : "",
                Collections.unmodifiableMap(new LinkedHashMap<>(context)), value,
                Collections.unmodifiableMap(new LinkedHashMap<>(attributes)));
        Throwable failure = null;
        if (config.trackingHandler() != null) {
            try {
                config.trackingHandler().track(event);
            } catch (Exception error) {
                failure = error;
                runtime.recordError("track", error);
            }
        }
        if (failure == null) runtime.clearError("track");
        telemetry.recordTracking(eventName, failure);
    }

    /** Immediately fetch and verify the local-snapshot endpoint. */
    public void refresh() {
        if (config.mode() != Mode.LOCAL_SNAPSHOT) {
            throw new IllegalStateException("refresh is only available in local snapshot mode");
        }
        runtime.refresh();
    }

    /** Probe the configured center health endpoint. */
    public void checkHealth() {
        operationLock.lock();
        try {
            if (runtime.isClosed()) throw new IllegalStateException("provider is shut down");
            if (config.endpoint() == null) throw new IllegalStateException("health check requires an endpoint");
            ofrep.checkHealth();
            runtime.clearError("health");
        } catch (RuntimeException error) {
            runtime.recordError("health", error);
            throw error;
        } finally {
            operationLock.unlock();
        }
    }

    public Diagnostics diagnostics() {
        return runtime.diagnostics();
    }

    /** @deprecated SDK 1.x accepts checksum-only delivery. Signing is disabled. */
    @Deprecated(since = "1.0.0")
    public void updateTrustedSigningKeys(Map<String, PublicKey> keys) {
        runtime.updateTrustedSigningKeys(keys);
    }

    @Override
    @Deprecated
    public ProviderState getState() {
        return switch (runtime.diagnostics().state()) {
            case READY -> ProviderState.READY;
            case STALE -> ProviderState.STALE;
            case NOT_READY, STOPPING -> ProviderState.NOT_READY;
        };
    }

    private Resolution resolve(String key, Object defaultValue, EvaluationContext evaluationContext) {
        Map<String, Object> context;
        try {
            context = Contexts.evaluation(evaluationContext);
        } catch (RuntimeException error) {
            Resolution failure = Resolution.error(defaultValue, "INVALID_CONTEXT", error.getMessage());
            if (config.mode() != Mode.REMOTE_OFREP) runtime.evaluate(key, defaultValue, Map.of(), failure);
            return failure;
        }
        return !runtime.readyForEvaluation()
                ? Resolution.error(defaultValue, "PROVIDER_NOT_READY", "provider is not initialized")
                : config.mode() == Mode.REMOTE_OFREP
                ? ofrep.evaluate(key, defaultValue, context)
                : runtime.evaluate(key, defaultValue, context, null);
    }

    private <T> ProviderEvaluation<T> evaluate(String key, T defaultValue, Supplier<ProviderEvaluation<T>> evaluation) {
        var read = DecisionRead.current(key);
        if (read != null) {
            var result = evaluation.get();
            read.observe(telemetry, result);
            return result;
        }
        TelemetryRuntime.EvaluationOperation operation = telemetry.startEvaluation(key);
        ProviderEvaluation<T> result = null;
        try (Scope ignored = operation.makeCurrent()) {
            result = evaluation.get();
            return result;
        } finally {
            operation.finish(result, defaultValue);
        }
    }

    private void emitStale(String message) {
        emitProviderStale(ProviderEventDetails.builder()
                .message(message).errorCode(ErrorCode.GENERAL).build());
    }

    private void emitReady(long revision) {
        emitProviderReady(ProviderEventDetails.builder()
                .message("gfeature snapshot refresh recovered")
                .eventMetadata(OpenFeatureAdapter.metadata(Map.of("revision", revision))).build());
    }

    private void emitChanged(List<String> flags, long revision) {
        emitProviderConfigurationChanged(ProviderEventDetails.builder()
                .flagsChanged(flags).message("gfeature snapshot changed")
                .eventMetadata(OpenFeatureAdapter.metadata(Map.of("revision", revision))).build());
    }

    private void emitError(String message) {
        emitProviderError(ProviderEventDetails.builder()
                .message(message).errorCode(ErrorCode.PROVIDER_NOT_READY).build());
    }
}
