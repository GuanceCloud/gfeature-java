package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Set;

final class RuleValidator {
    private static final Set<String> OPERATORS = Set.of(
            "equals", "not_equals", "starts_with", "ends_with",
            "greater_than", "greater_or_equal", "less_than", "less_or_equal",
            "in", "not_in", "exists");

    private RuleValidator() {}

    static void validateSegment(String key, JsonNode segment) {
        if (!segment.isObject() || key.isEmpty() || !segment.path("key").isTextual()
                || !key.equals(segment.path("key").textValue())) {
            throw SnapshotValidator.invalid("segment key mismatch for " + key);
        }
        JsonNode included = segment.path("included");
        JsonNode excluded = segment.path("excluded");
        JsonNode conditions = segment.path("conditions");
        if (included.isMissingNode() && excluded.isMissingNode() && conditions.isMissingNode()) {
            throw SnapshotValidator.invalid("segment " + key + " has no matching criteria");
        }
        validateStringArray(included, "segment " + key + " included");
        validateStringArray(excluded, "segment " + key + " excluded");
        Set<String> denied = new HashSet<>();
        excluded.forEach(value -> denied.add(value.asText()));
        included.forEach(value -> {
            if (denied.contains(value.asText())) {
                throw SnapshotValidator.invalid("segment " + key + " both includes and excludes " + value.asText());
            }
        });
        validateConditions(conditions, "segment " + key);
    }

    static void validateRules(String flagKey, JsonNode flag, ObjectNode snapshot) {
        JsonNode rules = flag.path("rules");
        if (rules.isMissingNode()) return;
        if (!rules.isArray()) throw SnapshotValidator.invalid("flag " + flagKey + " rules must be an array");
        Set<String> ids = new HashSet<>();
        int index = 0;
        for (JsonNode rule : rules) {
            validateRule(flagKey, index++, flag, rule, snapshot, ids);
        }
    }

    private static void validateRule(
            String flagKey, int index, JsonNode flag, JsonNode rule, ObjectNode snapshot, Set<String> ids) {
        if (!rule.isObject()) throw SnapshotValidator.invalid("flag " + flagKey + " rule " + index + " is invalid");
        if (!rule.path("id").isTextual()) {
            throw SnapshotValidator.invalid("flag " + flagKey + " rule " + index + " has no id");
        }
        String id = rule.path("id").textValue();
        if (id.isEmpty()) throw SnapshotValidator.invalid("flag " + flagKey + " rule " + index + " has no id");
        if (!ids.add(id)) throw SnapshotValidator.invalid("flag " + flagKey + " has duplicate rule id " + id);
        if (rule.has("segment") && !rule.path("segment").isTextual()) {
            throw SnapshotValidator.invalid("flag " + flagKey + " rule " + id + " has invalid segment");
        }
        String segment = rule.path("segment").asText();
        if (!segment.isEmpty() && !snapshot.path("segments").has(segment)) {
            throw SnapshotValidator.invalid("flag " + flagKey + " rule " + id + " references missing segment " + segment);
        }
        validateTimeWindow(rule.get("timeWindow"));
        JsonNode serve = rule.get("serve");
        JsonNode percentage = rule.path("percentage");
        boolean hasServe = serve != null && !serve.isNull();
        boolean hasPercentage = percentage.isArray() && !percentage.isEmpty();
        if (hasServe && hasPercentage) throw SnapshotValidator.invalid("flag " + flagKey + " rule " + id + " has both actions");
        if (!hasServe && !hasPercentage) throw SnapshotValidator.invalid("flag " + flagKey + " rule " + id + " has no action");
        if (hasServe) {
            if (!serve.isObject() || !serve.path("variant").isTextual()
                    || !flag.path("variants").has(serve.path("variant").textValue())) {
                throw SnapshotValidator.invalid("flag " + flagKey + " rule " + id + " has invalid variant");
            }
        }
        validatePercentage(flagKey, id, flag.path("variants"), percentage);
        String label = "flag " + flagKey + " rule " + id;
        validateConditions(rule.path("conditions"), label);
        if (rule.has("matchTrafficBps")) {
            JsonNode exposure = rule.get("matchTrafficBps");
            if (!exposure.canConvertToExactIntegral() || !exposure.canConvertToInt()
                    || exposure.asInt() < 0 || exposure.asInt() > 10000) {
                throw SnapshotValidator.invalid("matchTrafficBps must be an integer between 0 and 10000");
            }
        }
        if (rule.has("conditionGroups")) {
            JsonNode groups = rule.get("conditionGroups");
            if (rule.has("conditions") || !groups.isArray()) {
                throw SnapshotValidator.invalid("conditionGroups must be an array and cannot be combined with conditions");
            }
            for (JsonNode group : groups) {
                if (!group.isArray() || group.isEmpty()) {
                    throw SnapshotValidator.invalid("condition group must be a non-empty array");
                }
                for (JsonNode condition : group) {
                    JsonNode values = condition.get("values");
                    if (values != null && (!values.isArray() || values.isEmpty())) {
                        throw SnapshotValidator.invalid("group condition values must be a non-empty array");
                    }
                    validateCondition(condition);
                }
            }
        }
    }

    private static void validatePercentage(String flagKey, String ruleId, JsonNode variants, JsonNode values) {
        if (values.isMissingNode() || values.isEmpty()) return;
        if (!values.isArray()) throw SnapshotValidator.invalid("percentage must be an array");
        long total = 0;
        for (JsonNode allocation : values) {
            if (!allocation.isObject() || !allocation.path("weight").canConvertToExactIntegral()
                    || !allocation.path("weight").canConvertToInt()) {
                throw SnapshotValidator.invalid("percentage allocation is invalid");
            }
            int weight = allocation.path("weight").asInt();
            if (weight < 0 || weight > 10000) throw SnapshotValidator.invalid("percentage weight must be between 0 and 10000");
            if (!allocation.path("variant").isTextual()
                    || !variants.has(allocation.path("variant").textValue())) {
                throw SnapshotValidator.invalid("percentage references a missing variant");
            }
            total += weight;
        }
        if (total != 10000) {
            throw SnapshotValidator.invalid(
                    "flag " + flagKey + " rule " + ruleId + " percentage total is " + total + ", want 10000");
        }
    }

    private static void validateConditions(JsonNode values, String label) {
        if (values.isMissingNode()) return;
        if (!values.isArray()) throw SnapshotValidator.invalid(label + " conditions must be an array");
        values.forEach(RuleValidator::validateCondition);
    }

    private static void validateCondition(JsonNode condition) {
        if (!condition.isObject() || !condition.path("attribute").isTextual()
                || condition.path("attribute").textValue().isEmpty()) {
            throw SnapshotValidator.invalid("condition attribute is required");
        }
        if (!condition.path("operator").isTextual()) throw SnapshotValidator.invalid("unsupported operator");
        String operator = condition.path("operator").textValue();
        if (!OPERATORS.contains(operator) && !SemVer.OPERATORS.contains(operator)) throw SnapshotValidator.invalid("unsupported operator " + operator);
        JsonNode value = condition.get("value");
        if (SemVer.OPERATORS.contains(operator) && SemVer.parse(condition.path("value").textValue()) == null) {
            throw SnapshotValidator.invalid("operator " + operator + " requires a valid version string");
        }
        if ((operator.equals("equals") || operator.equals("not_equals")) && (value == null || value.isNull())) {
            throw SnapshotValidator.invalid("operator " + operator + " requires value");
        }
        if ((operator.equals("starts_with") || operator.equals("ends_with"))
                && (value == null || !value.isTextual())) {
            throw SnapshotValidator.invalid("operator " + operator + " requires a string value");
        }
        if (Set.of("greater_than", "greater_or_equal", "less_than", "less_or_equal").contains(operator)
                && !SnapshotValidator.isNumber(value)) {
            throw SnapshotValidator.invalid("operator " + operator + " requires a numeric value");
        }
        if ((operator.equals("in") || operator.equals("not_in"))
                && (!condition.path("values").isArray() || condition.path("values").isEmpty())) {
            throw SnapshotValidator.invalid("operator " + operator + " requires values");
        }
        if (value != null && !SnapshotValidator.validJson(value)) {
            throw SnapshotValidator.invalid("condition value is not interoperable JSON");
        }
        if (condition.has("values") && !SnapshotValidator.validJson(condition.path("values"))) {
            throw SnapshotValidator.invalid("condition values are not interoperable JSON");
        }
    }

    private static void validateTimeWindow(JsonNode window) {
        if (window == null || window.isNull()) return;
        if (!window.isObject()) throw SnapshotValidator.invalid("time window must be an object");
        if (window.has("start") && !window.path("start").isTextual()) {
            throw SnapshotValidator.invalid("time window start must be RFC3339");
        }
        if (window.has("end") && !window.path("end").isTextual()) {
            throw SnapshotValidator.invalid("time window end must be RFC3339");
        }
        String startText = window.path("start").asText();
        String endText = window.path("end").asText();
        if (startText.isEmpty() && endText.isEmpty()) throw SnapshotValidator.invalid("time window requires start or end");
        OffsetDateTime start = startText.isEmpty() ? null : SnapshotValidator.parseTime(startText, "time window start");
        OffsetDateTime end = endText.isEmpty() ? null : SnapshotValidator.parseTime(endText, "time window end");
        if (start != null && end != null && !start.isBefore(end)) {
            throw SnapshotValidator.invalid("time window start must be before end");
        }
    }

    private static void validateStringArray(JsonNode values, String label) {
        if (values.isMissingNode()) return;
        if (!values.isArray()) throw SnapshotValidator.invalid(label + " must be an array");
        values.forEach(value -> {
            if (!value.isTextual() || value.textValue().isEmpty()) {
                throw SnapshotValidator.invalid(label + " contains an invalid target key");
            }
        });
    }
}
