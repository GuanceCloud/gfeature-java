package io.gfeature.sdk;

import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.Value;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Contexts {
    private Contexts() {}

    static Map<String, Object> evaluation(EvaluationContext context) {
        if (context == null) return Map.of();
        Map<String, Object> values = new LinkedHashMap<>(context.asObjectMap());
        if (context.getTargetingKey() != null) {
            values.put("targetingKey", context.getTargetingKey());
        }
        return evaluationMap(values);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> evaluationMap(Map<String, Object> values) {
        return (Map<String, Object>) JsonSupport.jsonCompatible(values);
    }

    static Object fromValue(Value value) {
        return fromValue(value, 0, new int[] {SnapshotValidator.MAX_JSON_NODES});
    }

    private static Object fromValue(Value value, int depth, int[] remaining) {
        if (depth > SnapshotValidator.MAX_JSON_DEPTH) {
            throw new IllegalArgumentException("value nesting exceeds depth " + SnapshotValidator.MAX_JSON_DEPTH);
        }
        if (value == null || value.isNull()) {
            consume(remaining);
            return null;
        }
        if (value.isBoolean()) {
            consume(remaining);
            return value.asBoolean();
        }
        if (value.isString()) {
            consume(remaining);
            String text = value.asString();
            if (!SnapshotValidator.validString(text)) {
                throw new IllegalArgumentException("value contains an invalid Unicode string");
            }
            return text;
        }
        if (value.isNumber()) {
            consume(remaining);
            Object number = value.asObject();
            if (!(number instanceof Number numeric) || !Double.isFinite(numeric.doubleValue())) {
                throw new IllegalArgumentException("value contains a non-finite number");
            }
            return number;
        }
        if (value.isInstant()) {
            consume(remaining);
            return value.asInstant().toString();
        }
        if (value.isStructure()) {
            return JsonSupport.runtimeCompatible(value.asStructure().asObjectMap(), depth + 1, remaining);
        }
        if (value.isList()) {
            consume(remaining);
            List<Object> result = new ArrayList<>();
            value.asList().forEach(item -> result.add(fromValue(item, depth + 1, remaining)));
            return result;
        }
        throw new IllegalArgumentException("unsupported OpenFeature value");
    }

    private static void consume(int[] remaining) {
        if (remaining[0] == 0) {
            throw new IllegalArgumentException(
                    "value exceeds JSON node budget " + SnapshotValidator.MAX_JSON_NODES);
        }
        remaining[0]--;
    }
}
