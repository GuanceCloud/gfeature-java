package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import java.util.function.Consumer;

final class SnapshotShape {
    private static final Set<String> SNAPSHOT = Set.of("schemaVersion", "evaluatorVersion", "project", "environment", "revision", "etag", "generatedAt", "segments", "flags", "integrity");
    private static final Set<String> SEGMENT = Set.of("key", "included", "excluded", "conditions");
    private static final Set<String> FLAG = Set.of("key", "type", "enabled", "offVariant", "forcedVariantKey", "variants", "prerequisites", "rules", "metadata");
    private static final Set<String> PREREQUISITE = Set.of("flagKey", "variant");
    private static final Set<String> RULE = Set.of("id", "segment", "timeWindow", "conditions", "conditionGroups", "matchTrafficBps", "serve", "percentage");
    private static final Set<String> WINDOW = Set.of("start", "end");
    private static final Set<String> CONDITION = Set.of("attribute", "operator", "value", "values");
    private static final Set<String> SERVE = Set.of("variant");
    private static final Set<String> ALLOCATION = Set.of("variant", "weight");
    private static final Set<String> INTEGRITY = Set.of("algorithm", "canonicalization", "checksum", "keyId", "signatureAlgorithm", "signature");

    private SnapshotShape() {}

    static void validate(ObjectNode snapshot) {
        allowed(snapshot, SNAPSHOT, "snapshot");
        entries(snapshot.get("segments"), SnapshotShape::segment);
        entries(snapshot.get("flags"), SnapshotShape::flag);
        shape(snapshot.get("integrity"), INTEGRITY, "integrity", null);
    }

    private static void segment(JsonNode value) {
        shape(value, SEGMENT, "segment", item -> conditions(item.get("conditions")));
    }

    private static void flag(JsonNode value) {
        shape(value, FLAG, "flag", item -> {
            list(item.get("prerequisites"), entry -> shape(entry, PREREQUISITE, "prerequisite", null));
            list(item.get("rules"), SnapshotShape::rule);
        });
    }

    private static void rule(JsonNode value) {
        shape(value, RULE, "rule", item -> {
            shape(item.get("timeWindow"), WINDOW, "time window", null);
            conditions(item.get("conditions"));
            if (item.has("conditions") && item.has("conditionGroups")) {
                throw SnapshotValidator.invalid("conditions and conditionGroups cannot be combined");
            }
            list(item.get("conditionGroups"), SnapshotShape::conditions);
            shape(item.get("serve"), SERVE, "serve", null);
            list(item.get("percentage"), entry -> shape(entry, ALLOCATION, "allocation", null));
        });
    }

    private static void conditions(JsonNode value) {
        list(value, entry -> shape(entry, CONDITION, "condition", null));
    }

    private static void entries(JsonNode value, Consumer<JsonNode> visit) {
        if (value != null && value.isObject()) value.elements().forEachRemaining(visit);
    }

    private static void list(JsonNode value, Consumer<JsonNode> visit) {
        if (value != null && value.isArray()) value.elements().forEachRemaining(visit);
    }

    private static void shape(JsonNode value, Set<String> keys, String label, Consumer<JsonNode> visit) {
        if (value == null || !value.isObject()) return;
        allowed((ObjectNode) value, keys, label);
        if (visit != null) visit.accept(value);
    }

    private static void allowed(ObjectNode value, Set<String> keys, String label) {
        value.fieldNames().forEachRemaining(key -> {
            if (!keys.contains(key)) throw new IllegalArgumentException(label + " contains unknown field " + key);
        });
    }
}
