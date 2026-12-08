package io.gfeature.sdk;

import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.FlagEvaluationOptions;
import dev.openfeature.sdk.Hook;
import dev.openfeature.sdk.HookContext;
import dev.openfeature.sdk.ImmutableMetadata;
import dev.openfeature.sdk.Metadata;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.multiprovider.MultiProviderMetadata;
import java.time.Instant;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

/** Per-call ownership of the provider result that reaches the OpenFeature client. */
final class DecisionRead implements Hook<Object> {
    static final String HINT = "io.gfeature.decision";
    private boolean resolving;
    static final ThreadLocal<DecisionRead> ACTIVE = new ThreadLocal<>();
    private record Candidate(TelemetryRuntime telemetry, ProviderEvaluation<?> result) {}
    private final IdentityHashMap<ImmutableMetadata, Candidate> candidates = new IdentityHashMap<>();
    private final String flag;
    private final Instant started = Instant.now();
    private final long startedNanos = System.nanoTime();
    private TelemetryRuntime first;

    // The native MultiProvider exposes the original child metadata to the client's hooks.
    static final class ProviderMetadata implements Metadata {
        private final String name;
        private final TelemetryRuntime telemetry;

        ProviderMetadata(String name, TelemetryRuntime telemetry) {
            this.name = name;
            this.telemetry = telemetry;
        }

        @Override public String getName() { return name; }
    }

    private static TelemetryRuntime firstReporter(Metadata metadata) {
        if (metadata instanceof ProviderMetadata child) return child.telemetry.enabled() ? child.telemetry : null;
        if (metadata instanceof MultiProviderMetadata group && group.getOriginalMetadata() != null) {
            for (var member : group.getOriginalMetadata().values()) {
                var reporter = firstReporter(member);
                if (reporter != null) return reporter;
            }
        }
        return null;
    }

    DecisionRead(String flag) { this.flag = flag; }

    static DecisionRead current(String flag) {
        var read = ACTIVE.get();
        return read != null && read.resolving && read.flag.equals(flag) ? read : null;
    }

    FlagEvaluationOptions options() {
        return FlagEvaluationOptions.builder().hook(this).hookHints(Map.of(HINT, this)).build();
    }

    @Override
    public Optional<EvaluationContext> before(HookContext<Object> context, Map<String, Object> hints) {
        resolving = true;
        return Optional.empty();
    }

    @Override
    public void after(HookContext<Object> context, FlagEvaluationDetails<Object> details, Map<String, Object> hints) {
        resolving = false;
    }

    @Override
    public void error(HookContext<Object> context, Exception error, Map<String, Object> hints) {
        resolving = false;
        if (first == null) first = firstReporter(context.getProviderMetadata());
    }

    void observe(TelemetryRuntime telemetry, ProviderEvaluation<?> result) {
        if (first == null) first = telemetry;
        if (result != null) candidates.put(result.getFlagMetadata(), new Candidate(telemetry, result));
    }

    String finish(FlagEvaluationDetails<?> details, Object fallback) {
        var candidate = candidates.get(details.getFlagMetadata());
        var error = details.getErrorCode();
        var telemetry = candidate == null ? (error == null ? null : first) : candidate.telemetry();
        var metadata = candidate != null && error == candidate.result().getErrorCode()
                ? candidate.result().getFlagMetadata() : ImmutableMetadata.EMPTY;
        if (telemetry != null) {
            var report = ProviderEvaluation.builder().value(error == null ? details.getValue() : fallback)
                    .variant(error == null ? details.getVariant() : null).reason(error == null ? details.getReason() : "ERROR")
                    .errorCode(error).errorMessage(details.getErrorMessage()).flagMetadata(metadata).build();
            telemetry.startEvaluation(flag, started, startedNanos).finish(report, fallback);
        }
        return error == null ? null : metadata.getString("gfeature.fallback_variant");
    }
}
