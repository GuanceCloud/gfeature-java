package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class Evaluator {
    private Evaluator() {}

    static Resolution evaluate(
            ObjectNode snapshot,
            String flagKey,
            Object defaultValue,
            Map<String, Object> context,
            Instant now) {
        Map<String, Object> safeContext = context == null ? Map.of() : context;
        return evaluateFlag(snapshot, flagKey, defaultValue, safeContext, now,
                new HashSet<>(), new HashMap<>(), new HashMap<>());
    }

    private static Resolution evaluateFlag(
            ObjectNode snapshot,
            String flagKey,
            Object defaultValue,
            Map<String, Object> context,
            Instant now,
            Set<String> visiting,
            Map<String, Resolution> memo,
            Map<String, Boolean> segmentMemo) {
        JsonNode flag = snapshot.path("flags").get(flagKey);
        if (flag == null) {
            return Resolution.error(defaultValue, "FLAG_NOT_FOUND", "flag " + flagKey + " was not found");
        }
        String type = flag.path("type").asText();
        if (!SnapshotValidator.matchesRuntimeType(defaultValue, type)) {
            return Resolution.error(
                    defaultValue, "TYPE_MISMATCH", "default value for " + flagKey + " does not match " + type);
        }
        if (visiting.contains(flagKey)) {
            return Resolution.error(defaultValue, "PARSE_ERROR", "flag prerequisite cycle reached " + flagKey);
        }
        if (visiting.size() >= SnapshotValidator.MAX_PREREQUISITE_DEPTH) {
            return Resolution.error(defaultValue, "PARSE_ERROR",
                    "flag prerequisite chain exceeds depth " + SnapshotValidator.MAX_PREREQUISITE_DEPTH);
        }
        Resolution cached = memo.get(flagKey);
        if (cached != null) return cached;
        if (!flag.path("enabled").asBoolean()) {
            return remember(memo, flagKey,
                    variant(snapshot, flag, flag.path("offVariant").asText(), "DISABLED", ""));
        }

        if (flag.has("forcedVariantKey")) {
            Resolution result = variant(snapshot, flag, flag.path("forcedVariantKey").asText(), "STATIC", "");
            if (result.errorCode().isEmpty()) result.metadata().put("gfeature.override", true);
            return remember(memo, flagKey, result);
        }

        visiting.add(flagKey);
        try {
            for (JsonNode prerequisite : flag.path("prerequisites")) {
                String dependencyKey = prerequisite.path("flagKey").asText();
                JsonNode dependency = snapshot.path("flags").get(dependencyKey);
                if (dependency == null) {
                    return remember(memo, flagKey, Resolution.error(defaultValue, "PARSE_ERROR",
                            "prerequisite flag " + dependencyKey + " is missing"));
                }
                Object dependencyDefault = JsonSupport.toJava(
                        dependency.path("variants").get(dependency.path("offVariant").asText()));
                Resolution result = evaluateFlag(
                        snapshot, dependencyKey, dependencyDefault, context, now,
                        visiting, memo, segmentMemo);
                if (!result.errorCode().isEmpty()
                        || !prerequisite.path("variant").asText().equals(result.variant())) {
                    Resolution resolution = variant(
                            snapshot, flag, flag.path("offVariant").asText(), "PREREQUISITE_FAILED", "");
                    resolution.metadata().put("gfeature.prerequisite_flag", dependencyKey);
                    resolution.metadata().put("gfeature.prerequisite_variant", prerequisite.path("variant").asText());
                    return remember(memo, flagKey, resolution);
                }
            }

            String targetingKey = context.get("targetingKey") instanceof String key ? key : "";
            for (JsonNode rule : flag.path("rules")) {
                if (!Matcher.window(rule.get("timeWindow"), now)) continue;
                String segmentKey = rule.path("segment").asText();
                if (!segmentKey.isEmpty()
                        && !segmentMemo.computeIfAbsent(segmentKey, key -> Matcher.segment(
                                snapshot.path("segments").path(key), context))) continue;
                if (!Matcher.ruleMatches(rule, context)) continue;
                if (!Matcher.inRollout(flagKey, targetingKey, rule.path("matchTrafficBps").asInt(10000))) continue;
                if (rule.hasNonNull("serve")) {
                    return remember(memo, flagKey,
                            variant(snapshot, flag, rule.path("serve").path("variant").asText(),
                                    "TARGETING_MATCH", rule.path("id").asText()));
                }
                JsonNode percentage = rule.path("percentage");
                if (percentage.isArray() && !percentage.isEmpty() && !targetingKey.isEmpty()) {
                    return remember(memo, flagKey,
                            variant(snapshot, flag, Matcher.split(flagKey, targetingKey, percentage),
                                    "SPLIT", rule.path("id").asText()));
                }
            }
            return remember(memo, flagKey,
                    variant(snapshot, flag, flag.path("offVariant").asText(), "DEFAULT", ""));
        } finally {
            visiting.remove(flagKey);
        }
    }

    private static Resolution remember(Map<String, Resolution> memo, String flagKey, Resolution result) {
        memo.put(flagKey, result);
        return result;
    }

    private static Resolution variant(
            ObjectNode snapshot, JsonNode flag, String variant, String reason, String ruleId) {
        JsonNode value = flag.path("variants").get(variant);
        if (value == null) {
            return Resolution.error(null, "PARSE_ERROR",
                    "variant " + variant + " is missing from flag " + flag.path("key").asText());
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        flag.path("metadata").fields().forEachRemaining(
                entry -> metadata.put(entry.getKey(), JsonSupport.toJava(entry.getValue())));
        metadata.put("gfeature.snapshot_revision", snapshot.path("revision").asLong());
        metadata.put("gfeature.source", "snapshot");
        if (!ruleId.isEmpty()) metadata.put("gfeature.rule_id", ruleId);
        return Resolution.success(JsonSupport.toJava(value), variant, reason, metadata);
    }
}
