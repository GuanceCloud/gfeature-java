package io.gfeature.sdk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class JsonSupport {
    static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(SnapshotValidator.MAX_JSON_DEPTH).build())
            .build())
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final DateTimeFormatter CONTEXT_INSTANT = new DateTimeFormatterBuilder().appendInstant(-1).toFormatter();

    private JsonSupport() {}

    static ObjectNode parseObject(byte[] payload) {
        try {
            JsonNode node = MAPPER.readTree(payload);
            if (!(node instanceof ObjectNode object)) {
                throw new IllegalArgumentException("JSON payload must be an object");
            }
            if (!SnapshotValidator.validJson(object)) {
                throw new IllegalArgumentException("JSON payload contains a non-interoperable value");
            }
            return object;
        } catch (IOException error) {
            throw new IllegalArgumentException("payload is not valid JSON", error);
        }
    }

    static byte[] write(JsonNode node) {
        if (!SnapshotValidator.validJson(node)) {
            throw new IllegalArgumentException("JSON exceeds interoperability limits");
        }
        try {
            return MAPPER.writeValueAsBytes(node);
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("cannot encode JSON", error);
        }
    }

    static Object toJava(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        if (node.isIntegralNumber()) {
            if (node.canConvertToInt()) return node.intValue();
            return node.doubleValue();
        }
        if (node.isFloatingPointNumber()) {
            return node.doubleValue();
        }
        if (node.isArray()) {
            List<Object> values = new ArrayList<>(node.size());
            node.forEach(value -> values.add(toJava(value)));
            return values;
        }
        if (node.isObject()) {
            Map<String, Object> values = new LinkedHashMap<>();
            node.fields().forEachRemaining(entry -> values.put(entry.getKey(), toJava(entry.getValue())));
            return values;
        }
        throw new IllegalArgumentException("unsupported JSON value");
    }

    static Object jsonCompatible(Object value) {
        return jsonCompatible(value, 0);
    }

    static Object jsonCompatible(Object value, int depth) {
        return jsonCompatible(value, depth, new IdentityHashMap<>(), new int[] {SnapshotValidator.MAX_JSON_NODES});
    }

    static Object runtimeCompatible(Object value) {
        return runtimeCompatible(value, 0);
    }

    static Object runtimeCompatible(Object value, int depth) {
        return runtimeCompatible(value, depth, new int[] {SnapshotValidator.MAX_JSON_NODES});
    }

    static Object runtimeCompatible(Object value, int depth, int[] remaining) {
        return runtimeCompatible(value, depth, new IdentityHashMap<>(), remaining);
    }

    private static Object runtimeCompatible(
            Object value,
            int depth,
            IdentityHashMap<Object, Boolean> active,
            int[] remaining) {
        if (depth > SnapshotValidator.MAX_JSON_DEPTH) {
            throw new IllegalArgumentException("default nesting exceeds depth " + SnapshotValidator.MAX_JSON_DEPTH);
        }
        consume(remaining, "default");
        if (value == null || value instanceof Boolean) return value;
        if (value instanceof String text) {
            if (!SnapshotValidator.validString(text)) {
                throw new IllegalArgumentException("default contains an invalid Unicode string");
            }
            return text;
        }
        if (value instanceof Number number) {
            if (!Double.isFinite(number.doubleValue())) {
                throw new IllegalArgumentException("default contains a non-finite number");
            }
            return value;
        }
        if (value instanceof Instant instant) return instant.toString();
        if (value instanceof Map<?, ?> map) {
            enter(value, active);
            Map<String, Object> result = new LinkedHashMap<>();
            try {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key) || !SnapshotValidator.validString(key)) {
                        throw new IllegalArgumentException("default object keys must be strings");
                    }
                    result.put(key, runtimeCompatible(entry.getValue(), depth + 1, active, remaining));
                }
                return result;
            } finally {
                active.remove(value);
            }
        }
        if (value instanceof Iterable<?> iterable) {
            enter(value, active);
            List<Object> result = new ArrayList<>();
            try {
                for (Object item : iterable) {
                    result.add(runtimeCompatible(item, depth + 1, active, remaining));
                }
                return result;
            } finally {
                active.remove(value);
            }
        }
        throw new IllegalArgumentException("unsupported default value " + value.getClass().getName());
    }

    private static Object jsonCompatible(
            Object value,
            int depth,
            IdentityHashMap<Object, Boolean> active,
            int[] remaining) {
        if (depth > SnapshotValidator.MAX_JSON_DEPTH) {
            throw new IllegalArgumentException("context nesting exceeds depth " + SnapshotValidator.MAX_JSON_DEPTH);
        }
        consume(remaining, "context");
        if (value == null || value instanceof Boolean) {
            return value;
        }
        if (value instanceof String text) {
            if (!SnapshotValidator.validString(text)) {
                throw new IllegalArgumentException("context contains an invalid Unicode string");
            }
            return text;
        }
        if (value instanceof Integer || value instanceof Double) {
            if (!SnapshotValidator.isNumber(value)) {
                throw new IllegalArgumentException("numeric context value is not interoperable");
            }
            return value;
        }
        if (value instanceof Number number) {
            double result = number.doubleValue();
            if (!SnapshotValidator.isNumber(number)) {
                throw new IllegalArgumentException("numeric context value is not interoperable");
            }
            return result;
        }
        if (value instanceof Instant instant) {
            return CONTEXT_INSTANT.format(instant);
        }
        if (value instanceof Map<?, ?> map) {
            enter(value, active);
            Map<String, Object> result = new LinkedHashMap<>();
            try {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key) || !SnapshotValidator.validString(key)) {
                        throw new IllegalArgumentException("context object keys must be strings");
                    }
                    result.put(key, jsonCompatible(entry.getValue(), depth + 1, active, remaining));
                }
                return result;
            } finally {
                active.remove(value);
            }
        }
        if (value instanceof Iterable<?> iterable) {
            enter(value, active);
            List<Object> result = new ArrayList<>();
            try {
                for (Object item : iterable) {
                    result.add(jsonCompatible(item, depth + 1, active, remaining));
                }
                return result;
            } finally {
                active.remove(value);
            }
        }
        throw new IllegalArgumentException("unsupported context value " + value.getClass().getName());
    }

    private static void enter(Object value, IdentityHashMap<Object, Boolean> active) {
        if (active.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("context contains a circular value");
        }
    }

    private static void consume(int[] remaining, String label) {
        if (remaining[0] == 0) {
            throw new IllegalArgumentException(
                    label + " exceeds JSON node budget " + SnapshotValidator.MAX_JSON_NODES);
        }
        remaining[0]--;
    }
}
