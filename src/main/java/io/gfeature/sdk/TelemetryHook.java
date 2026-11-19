package io.gfeature.sdk;

import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.Hook;
import dev.openfeature.sdk.HookContext;
import java.util.Map;
import java.util.Optional;

final class TelemetryHook implements Hook<Object> {
    private final TelemetryRuntime telemetry;

    TelemetryHook(TelemetryRuntime telemetry) {
        this.telemetry = telemetry;
    }

    @Override
    public Optional<EvaluationContext> before(HookContext<Object> context, Map<String, Object> hints) {
        telemetry.recordHook("before", context.getFlagKey(), null);
        return Optional.empty();
    }

    @Override
    public void after(
            HookContext<Object> context, FlagEvaluationDetails<Object> details, Map<String, Object> hints) {
        telemetry.recordHook("after", context.getFlagKey(), null);
    }

    @Override
    public void error(HookContext<Object> context, Exception error, Map<String, Object> hints) {
        telemetry.recordHook("error", context.getFlagKey(), error);
    }

    @Override
    public void finallyAfter(
            HookContext<Object> context, FlagEvaluationDetails<Object> details, Map<String, Object> hints) {
        telemetry.recordHook("finally", context.getFlagKey(), null);
    }
}
