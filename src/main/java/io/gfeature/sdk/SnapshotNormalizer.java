package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class SnapshotNormalizer {
    private SnapshotNormalizer() {}

    static ObjectNode normalize(ObjectNode source) {
        ObjectNode target = JsonSupport.MAPPER.createObjectNode();
        required(target, source, "schemaVersion", JsonSupport.MAPPER.getNodeFactory().numberNode(0));
        required(target, source, "evaluatorVersion", JsonSupport.MAPPER.getNodeFactory().numberNode(0));
        required(target, source, "project", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        required(target, source, "environment", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        required(target, source, "revision", JsonSupport.MAPPER.getNodeFactory().numberNode(0));
        optionalText(target, source, "etag");
        optionalText(target, source, "generatedAt");
        JsonNode segments = source.get("segments");
        if (segments != null && !segments.isNull()) {
            if (segments.isObject() && !segments.isEmpty()) {
                ObjectNode values = target.putObject("segments");
                segments.fields().forEachRemaining(entry -> values.set(entry.getKey(), segment(entry.getValue())));
            } else if (!segments.isObject()) {
                target.set("segments", segments.deepCopy());
            }
        }
        JsonNode flags = source.get("flags");
        if (flags != null && flags.isObject()) {
            ObjectNode values = target.putObject("flags");
            flags.fields().forEachRemaining(entry -> values.set(entry.getKey(), flag(entry.getValue())));
        } else {
            target.putNull("flags");
        }
        if (source.hasNonNull("integrity")) {
            target.set("integrity", integrity(source.get("integrity")));
        }
        return target;
    }

    private static JsonNode segment(JsonNode source) {
        if (!source.isObject()) return source.deepCopy();
        ObjectNode target = JsonSupport.MAPPER.createObjectNode();
        required(target, source, "key", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        optionalArray(target, source, "included");
        optionalArray(target, source, "excluded");
        normalizeConditions(target, source);
        return target;
    }

    private static JsonNode flag(JsonNode source) {
        if (!source.isObject()) return source.deepCopy();
        ObjectNode target = JsonSupport.MAPPER.createObjectNode();
        required(target, source, "key", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        required(target, source, "type", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        required(target, source, "enabled", JsonSupport.MAPPER.getNodeFactory().booleanNode(false));
        required(target, source, "offVariant", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        target.set("variants", copyOrNull(source.get("variants")));
        if (source.has("forcedVariantKey")) target.set("forcedVariantKey", source.get("forcedVariantKey").deepCopy());
        normalizePrerequisites(target, source);
        JsonNode rules = source.get("rules");
        if (rules != null && !rules.isNull()) {
            if (rules.isArray() && !rules.isEmpty()) {
                ArrayNode values = target.putArray("rules");
                rules.forEach(value -> values.add(rule(value)));
            } else if (!rules.isArray()) {
                target.set("rules", rules.deepCopy());
            }
        }
        JsonNode metadata = source.get("metadata");
        if (metadata != null && !metadata.isNull()) {
            if (!metadata.isObject() || !metadata.isEmpty()) target.set("metadata", metadata.deepCopy());
        }
        return target;
    }

    private static void normalizePrerequisites(ObjectNode target, JsonNode source) {
        JsonNode values = source.get("prerequisites");
        if (values == null || values.isNull()) return;
        if (!values.isArray()) {
            target.set("prerequisites", values.deepCopy());
            return;
        }
        if (values.isEmpty()) return;
        ArrayNode result = target.putArray("prerequisites");
        values.forEach(value -> {
            if (!value.isObject()) {
                result.add(value.deepCopy());
                return;
            }
            ObjectNode item = result.addObject();
            required(item, value, "flagKey", JsonSupport.MAPPER.getNodeFactory().textNode(""));
            required(item, value, "variant", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        });
    }

    private static JsonNode rule(JsonNode source) {
        if (!source.isObject()) return source.deepCopy();
        ObjectNode target = JsonSupport.MAPPER.createObjectNode();
        required(target, source, "id", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        optionalText(target, source, "segment");
        if (source.hasNonNull("timeWindow")) {
            JsonNode window = source.get("timeWindow");
            if (window.isObject()) {
                ObjectNode normalized = target.putObject("timeWindow");
                optionalText(normalized, window, "start");
                optionalText(normalized, window, "end");
            } else {
                target.set("timeWindow", window.deepCopy());
            }
        }
        normalizeConditions(target, source);
        if (source.has("conditionGroups")) target.set("conditionGroups", source.get("conditionGroups").deepCopy());
        if (source.has("matchTrafficBps")) target.set("matchTrafficBps", source.get("matchTrafficBps").deepCopy());
        if (source.hasNonNull("serve")) {
            JsonNode serve = source.get("serve");
            if (serve.isObject()) {
                ObjectNode normalized = target.putObject("serve");
                required(normalized, serve, "variant", JsonSupport.MAPPER.getNodeFactory().textNode(""));
            } else {
                target.set("serve", serve.deepCopy());
            }
        }
        JsonNode percentage = source.get("percentage");
        if (percentage != null && !percentage.isNull()) {
            if (percentage.isArray() && !percentage.isEmpty()) {
                ArrayNode result = target.putArray("percentage");
                percentage.forEach(value -> {
                    if (!value.isObject()) {
                        result.add(value.deepCopy());
                        return;
                    }
                    ObjectNode allocation = result.addObject();
                    required(allocation, value, "variant", JsonSupport.MAPPER.getNodeFactory().textNode(""));
                    required(allocation, value, "weight", JsonSupport.MAPPER.getNodeFactory().numberNode(0));
                });
            } else if (!percentage.isArray()) {
                target.set("percentage", percentage.deepCopy());
            }
        }
        return target;
    }

    private static void normalizeConditions(ObjectNode target, JsonNode source) {
        JsonNode conditions = source.get("conditions");
        if (conditions == null || conditions.isNull()) return;
        if (!conditions.isArray()) {
            target.set("conditions", conditions.deepCopy());
            return;
        }
        if (conditions.isEmpty()) return;
        ArrayNode result = target.putArray("conditions");
        conditions.forEach(value -> {
            if (!value.isObject()) {
                result.add(value.deepCopy());
                return;
            }
            ObjectNode condition = result.addObject();
            required(condition, value, "attribute", JsonSupport.MAPPER.getNodeFactory().textNode(""));
            required(condition, value, "operator", JsonSupport.MAPPER.getNodeFactory().textNode(""));
            if (value.hasNonNull("value")) condition.set("value", value.get("value").deepCopy());
            optionalArray(condition, value, "values");
        });
    }

    private static JsonNode integrity(JsonNode source) {
        if (!source.isObject()) return source.deepCopy();
        ObjectNode target = JsonSupport.MAPPER.createObjectNode();
        required(target, source, "algorithm", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        required(target, source, "canonicalization", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        required(target, source, "checksum", JsonSupport.MAPPER.getNodeFactory().textNode(""));
        optionalText(target, source, "keyId");
        optionalText(target, source, "signatureAlgorithm");
        optionalText(target, source, "signature");
        return target;
    }

    private static void optionalText(ObjectNode target, JsonNode source, String key) {
        JsonNode value = source.get(key);
        if (value != null && !value.isNull() && (!value.isTextual() || !value.textValue().isEmpty())) {
            target.set(key, value.deepCopy());
        }
    }

    private static void optionalArray(ObjectNode target, JsonNode source, String key) {
        JsonNode value = source.get(key);
        if (value != null && !value.isNull() && (!value.isArray() || !value.isEmpty())) {
            target.set(key, value.deepCopy());
        }
    }

    private static void required(ObjectNode target, JsonNode source, String key, JsonNode fallback) {
        JsonNode value = source.get(key);
        target.set(key, value == null || value.isNull() ? fallback : value.deepCopy());
    }

    private static JsonNode copyOrNull(JsonNode value) {
        return value == null ? JsonSupport.MAPPER.nullNode() : value.deepCopy();
    }
}
