package io.gfeature.sdk;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.FlagEvaluationOptions;
import dev.openfeature.sdk.Value;
import java.util.function.Function;

/** An application's branch decision from one OpenFeature read. */
public record Decision<T>(T value, String variant, String reason, ErrorCode errorCode, String errorMessage,
                          String branchKey, String branchSource) {
    public record Default<T>(T value, String branch) {
        public Default(T value) { this(value, null); }
    }

    private static <T> Decision<T> read(String key, Default<T> fallback, Function<FlagEvaluationOptions, FlagEvaluationDetails<T>> evaluate) {
        var parent = DecisionRead.ACTIVE.get();
        var read = new DecisionRead(key);
        DecisionRead.ACTIVE.set(read);
        try {
            var details = evaluate.apply(read.options());
            String match = read.finish(details, fallback.value());
            if (details.getErrorCode() == null) {
                String variant = details.getVariant();
                return new Decision<>(details.getValue(), variant, details.getReason(), null, details.getErrorMessage(),
                        variant, variant == null ? "none" : "evaluation");
            }
            String branch = fallback.branch();
            String source = "caller";
            if (branch == null || branch.isEmpty()) {
                branch = match;
                source = branch == null ? "none" : "snapshot";
            }
            return new Decision<>(fallback.value(), null, "ERROR", details.getErrorCode(), details.getErrorMessage(), branch, source);
        } finally {
            if (parent == null) DecisionRead.ACTIVE.remove();
            else DecisionRead.ACTIVE.set(parent);
        }
    }

    public static Decision<Boolean> getBooleanDecision(Client client, String key, Default<Boolean> fallback, EvaluationContext context) {
        return read(key, fallback, options -> client.getBooleanDetails(key, fallback.value(), context, options));
    }

    public static Decision<Boolean> getBooleanDecision(Client client, String key, Default<Boolean> fallback) {
        return getBooleanDecision(client, key, fallback, null);
    }

    public static Decision<String> getStringDecision(Client client, String key, Default<String> fallback, EvaluationContext context) {
        return read(key, fallback, options -> client.getStringDetails(key, fallback.value(), context, options));
    }

    public static Decision<String> getStringDecision(Client client, String key, Default<String> fallback) {
        return getStringDecision(client, key, fallback, null);
    }

    public static Decision<Integer> getIntegerDecision(Client client, String key, Default<Integer> fallback, EvaluationContext context) {
        return read(key, fallback, options -> client.getIntegerDetails(key, fallback.value(), context, options));
    }

    public static Decision<Integer> getIntegerDecision(Client client, String key, Default<Integer> fallback) {
        return getIntegerDecision(client, key, fallback, null);
    }

    public static Decision<Double> getDoubleDecision(Client client, String key, Default<Double> fallback, EvaluationContext context) {
        return read(key, fallback, options -> client.getDoubleDetails(key, fallback.value(), context, options));
    }

    public static Decision<Double> getDoubleDecision(Client client, String key, Default<Double> fallback) {
        return getDoubleDecision(client, key, fallback, null);
    }

    public static Decision<Value> getObjectDecision(Client client, String key, Default<Value> fallback, EvaluationContext context) {
        return read(key, fallback, options -> client.getObjectDetails(key, fallback.value(), context, options));
    }

    public static Decision<Value> getObjectDecision(Client client, String key, Default<Value> fallback) {
        return getObjectDecision(client, key, fallback, null);
    }
}
