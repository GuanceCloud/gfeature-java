package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class SnapshotValidator {
    static final int MAX_PREREQUISITE_DEPTH = 64;
    static final int MAX_JSON_DEPTH = 128;
    static final int MAX_JSON_NODES = 100_000;
    static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Pattern RFC3339 = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,6})?(?:Z|[+-]\\d{2}:\\d{2})$");
    private static final Set<String> TYPES = Set.of("boolean", "string", "number", "object");

    private SnapshotValidator() {}

    static void validate(ObjectNode snapshot) {
        if (!validJson(snapshot)) throw invalid("snapshot contains non-interoperable JSON");
        JsonNode schema = snapshot.path("schemaVersion");
        if (!schema.canConvertToExactIntegral() || !schema.canConvertToInt()
                || schema.asInt() != Version.SNAPSHOT_SCHEMA_VERSION) {
            throw invalid("unsupported snapshot schema version " + snapshot.path("schemaVersion"));
        }
        if (!snapshot.path("evaluatorVersion").canConvertToExactIntegral()
                || !snapshot.path("evaluatorVersion").canConvertToInt()
                || snapshot.path("evaluatorVersion").asInt() != Version.EVALUATOR_VERSION) {
            throw invalid("unsupported evaluator version " + snapshot.path("evaluatorVersion"));
        }
        if (!snapshot.path("project").isTextual() || snapshot.path("project").textValue().isEmpty()
                || !snapshot.path("environment").isTextual()
                || snapshot.path("environment").textValue().isEmpty()) {
            throw invalid("project and environment are required");
        }
        if (!snapshot.path("revision").canConvertToExactIntegral() || !snapshot.path("revision").canConvertToLong()
                || snapshot.path("revision").asLong() < 1
                || snapshot.path("revision").asLong() > MAX_SAFE_INTEGER) {
            throw invalid("revision must be a positive interoperable integer");
        }
        JsonNode etagNode = snapshot.get("etag");
        if (etagNode != null) {
            if (!etagNode.isTextual()) throw invalid("etag must be a string");
            String etag = etagNode.textValue();
            if (etag.indexOf('\r') >= 0 || etag.indexOf('\n') >= 0) throw invalid("etag contains a newline");
        }
        if (snapshot.hasNonNull("generatedAt")) {
            if (!snapshot.path("generatedAt").isTextual()) throw invalid("generated at must be RFC3339");
            OffsetDateTime generatedAt = parseTime(snapshot.path("generatedAt").textValue(), "generated at");
            if (generatedAt.isAfter(OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(5))) {
                throw invalid("generated at is too far in the future");
            }
        }
        if (snapshot.path("integrity").path("signature").isTextual()
                && !snapshot.path("integrity").path("signature").textValue().isEmpty()
                && !snapshot.hasNonNull("generatedAt")) {
            throw invalid("signed snapshot requires generated at");
        }
        JsonNode flags = snapshot.get("flags");
        if (flags == null || !flags.isObject() || flags.isEmpty()) {
            throw invalid("snapshot must contain at least one flag");
        }
        JsonNode segments = snapshot.path("segments");
        if (!segments.isMissingNode() && !segments.isObject()) {
            throw invalid("segments must be an object");
        }
        segments.fields().forEachRemaining(entry -> RuleValidator.validateSegment(entry.getKey(), entry.getValue()));
        flags.fields().forEachRemaining(entry -> validateFlag(entry.getKey(), entry.getValue(), snapshot));
        validatePrerequisiteGraph(flags);
        Integrity.validateShape(snapshot.get("integrity"));
    }

    private static void validateFlag(String key, JsonNode flag, ObjectNode snapshot) {
        if (!flag.isObject() || key.isEmpty() || !flag.path("key").isTextual()
                || !key.equals(flag.path("key").textValue())) {
            throw invalid("flag key mismatch for " + key);
        }
        if (!flag.path("type").isTextual()) throw invalid("flag " + key + " has invalid type");
        String type = flag.path("type").textValue();
        if (!TYPES.contains(type)) {
            throw invalid("flag " + key + " has unsupported type " + type);
        }
        JsonNode variants = flag.get("variants");
        if (variants == null || !variants.isObject() || variants.isEmpty()) {
            throw invalid("flag " + key + " has no variants");
        }
        if (!flag.path("enabled").isBoolean()) throw invalid("flag " + key + " enabled must be boolean");
        if (!flag.path("offVariant").isTextual()) throw invalid("flag " + key + " off variant must be a string");
        String offVariant = flag.path("offVariant").textValue();
        if (!variants.has(offVariant)) {
            throw invalid("flag " + key + " references missing off variant " + offVariant);
        }
        if (flag.has("forcedVariantKey")) {
            JsonNode forced = flag.get("forcedVariantKey");
            if (!forced.isTextual() || forced.textValue().isEmpty() || !variants.has(forced.textValue())) {
                throw invalid("forcedVariantKey must reference an existing variant");
            }
        }
        variants.fields().forEachRemaining(entry -> {
            if (!matchesType(entry.getValue(), type)) {
                throw invalid("flag " + key + " variant " + entry.getKey() + " does not match type " + type);
            }
        });
        validatePrerequisites(key, flag.path("prerequisites"), snapshot.path("flags"));
        RuleValidator.validateRules(key, flag, snapshot);
        JsonNode metadata = flag.path("metadata");
        if (!metadata.isMissingNode()) {
            if (!metadata.isObject()) throw invalid("flag " + key + " metadata must be an object");
            metadata.fields().forEachRemaining(entry -> {
                if (!metadataValue(entry.getValue())) {
                    throw invalid("flag " + key + " metadata " + entry.getKey() + " has unsupported value type");
                }
            });
        }
    }

    private static void validatePrerequisites(String flagKey, JsonNode values, JsonNode flags) {
        if (values.isMissingNode()) return;
        if (!values.isArray()) throw invalid("flag " + flagKey + " prerequisites must be an array");
        for (JsonNode prerequisite : values) {
            if (!prerequisite.isObject()) throw invalid("flag " + flagKey + " has an invalid prerequisite");
            if (!prerequisite.path("flagKey").isTextual() || !prerequisite.path("variant").isTextual()) {
                throw invalid("flag " + flagKey + " has an invalid prerequisite");
            }
            String dependencyKey = prerequisite.path("flagKey").textValue();
            JsonNode dependency = flags.get(dependencyKey);
            if (dependency == null) {
                throw invalid("flag " + flagKey + " prerequisite references missing flag " + dependencyKey);
            }
            String variant = prerequisite.path("variant").textValue();
            if (!dependency.path("variants").has(variant)) {
                throw invalid("flag " + flagKey + " prerequisite references missing variant " + variant);
            }
        }
    }

    private static void validatePrerequisiteGraph(JsonNode flags) {
        Map<String, Integer> states = new HashMap<>();
        Map<String, Integer> depths = new HashMap<>();
        Iterator<String> keys = flags.fieldNames();
        while (keys.hasNext()) visit(keys.next(), flags, states, depths, 1);
    }

    private static int visit(
            String key, JsonNode flags, Map<String, Integer> states, Map<String, Integer> depths,
            int pathDepth) {
        if (pathDepth > MAX_PREREQUISITE_DEPTH) {
            throw invalid("flag prerequisite chain at " + key + " exceeds depth " + MAX_PREREQUISITE_DEPTH);
        }
        if (states.getOrDefault(key, 0) == 1) {
            throw invalid("flag prerequisite cycle includes " + key);
        }
        if (states.getOrDefault(key, 0) == 2) return depths.get(key);
        states.put(key, 1);
        int depth = 1;
        for (JsonNode prerequisite : flags.path(key).path("prerequisites")) {
            depth = Math.max(depth, visit(
                    prerequisite.path("flagKey").asText(), flags, states, depths, pathDepth + 1) + 1);
        }
        if (depth > MAX_PREREQUISITE_DEPTH) {
            throw invalid("flag prerequisite chain at " + key + " exceeds depth " + MAX_PREREQUISITE_DEPTH);
        }
        states.put(key, 2);
        depths.put(key, depth);
        return depth;
    }

    static boolean matchesType(JsonNode value, String type) {
        return switch (type) {
            case "boolean" -> value != null && value.isBoolean();
            case "string" -> value != null && value.isTextual();
            case "number" -> isNumber(value);
            case "object" -> value != null && (value.isObject() || value.isArray()) && validJson(value);
            default -> false;
        };
    }

    static boolean matchesType(Object value, String type) {
        return switch (type) {
            case "boolean" -> value instanceof Boolean;
            case "string" -> value instanceof String;
            case "number" -> isNumber(value);
            case "object" -> value instanceof Map<?, ?> || value instanceof Iterable<?>;
            default -> false;
        };
    }

    static boolean matchesRuntimeType(Object value, String type) {
        return switch (type) {
            case "boolean" -> value instanceof Boolean;
            case "string" -> value instanceof String;
            case "number" -> value instanceof Number number && Double.isFinite(number.doubleValue());
            case "object" -> value instanceof Map<?, ?> || value instanceof Iterable<?>;
            default -> false;
        };
    }

    static boolean isNumber(JsonNode value) {
        return value != null && value.isNumber() && interoperable(value.doubleValue());
    }

    static boolean isNumber(Object value) {
        return value instanceof Number number && interoperable(number.doubleValue());
    }

    static boolean validJson(JsonNode value) {
        return validJson(value, 0, new IdentityHashMap<>(), new int[] {MAX_JSON_NODES});
    }

    private static boolean validJson(
            JsonNode value,
            int depth,
            IdentityHashMap<JsonNode, Boolean> active,
            int[] remaining) {
        if (depth > MAX_JSON_DEPTH || remaining[0] == 0) return false;
        remaining[0]--;
        if (value == null || value.isNull() || value.isBoolean()) return true;
        if (value.isTextual()) return validString(value.textValue());
        if (value.isNumber()) return isNumber(value);
        if (!value.isArray() && !value.isObject()) return false;
        if (active.put(value, Boolean.TRUE) != null) return false;
        try {
            if (value.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = value.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    if (!validString(field.getKey())
                            || !validJson(field.getValue(), depth + 1, active, remaining)) return false;
                }
            } else {
                for (JsonNode item : value) {
                    if (!validJson(item, depth + 1, active, remaining)) return false;
                }
            }
            return true;
        } finally {
            active.remove(value);
        }
    }

    static boolean validString(String value) {
        if (value == null) return false;
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isHighSurrogate(current)) {
                if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) return false;
            } else if (Character.isLowSurrogate(current)) {
                return false;
            }
        }
        return true;
    }

    private static boolean interoperable(double value) {
        return Double.isFinite(value)
                && (Math.rint(value) != value || Math.abs(value) <= MAX_SAFE_INTEGER);
    }

    static OffsetDateTime parseTime(String value, String label) {
        if (value == null || !RFC3339.matcher(value).matches()) {
            throw invalid(label + " must be RFC3339 with timezone");
        }
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException error) {
            throw invalid(label + " must be RFC3339", error);
        }
    }

    static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    static IllegalArgumentException invalid(String message, Throwable cause) {
        return new IllegalArgumentException(message, cause);
    }

    private static boolean metadataValue(JsonNode value) {
        return value != null && (value.isBoolean() || value.isTextual() || isNumber(value));
    }
}
