package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class Matcher {
    private Matcher() {}

    static boolean segment(JsonNode segment, Map<String, Object> context) {
        Object target = context.get("targetingKey");
        String targetingKey = target instanceof String value ? value : "";
        for (JsonNode value : segment.path("excluded")) {
            if (!targetingKey.isEmpty() && targetingKey.equals(value.asText())) return false;
        }
        for (JsonNode value : segment.path("included")) {
            if (!targetingKey.isEmpty() && targetingKey.equals(value.asText())) return true;
        }
        JsonNode conditions = segment.path("conditions");
        return conditions.isArray() && !conditions.isEmpty()
                ? conditions(conditions, context)
                : segment.path("included").isEmpty();
    }

    static boolean window(JsonNode window, Instant now) {
        if (window == null || window.isNull() || window.isMissingNode()) return true;
        String start = window.path("start").asText();
        if (!start.isEmpty() && now.isBefore(SnapshotValidator.parseTime(start, "time window start").toInstant())) {
            return false;
        }
        String end = window.path("end").asText();
        return end.isEmpty() || now.isBefore(SnapshotValidator.parseTime(end, "time window end").toInstant());
    }

    static boolean conditions(JsonNode conditions, Map<String, Object> context) {
        for (JsonNode condition : conditions) {
            if (!condition(condition, context)) return false;
        }
        return true;
    }

    private static boolean condition(JsonNode condition, Map<String, Object> context) {
        String attribute = condition.path("attribute").asText();
        String operator = condition.path("operator").asText();
        boolean exists = context.containsKey(attribute) && context.get(attribute) != null;
        if (operator.equals("exists")) return exists;
        if (!exists) return false;
        Object left = context.get(attribute);
        Object right = JsonSupport.toJava(condition.get("value"));
        if (SemVer.OPERATORS.contains(operator)) return SemVer.matches(operator, left, right);
        if (isNumericOperator(operator)
                && (!SnapshotValidator.isNumber(left) || !SnapshotValidator.isNumber(right))) {
            return false;
        }
        return switch (operator) {
            case "equals" -> equal(left, right);
            case "not_equals" -> !equal(left, right);
            case "in" -> contains(condition.path("values"), left);
            case "not_in" -> !contains(condition.path("values"), left);
            case "starts_with" -> left instanceof String text && right instanceof String prefix
                    && text.startsWith(prefix);
            case "ends_with" -> left instanceof String text && right instanceof String suffix
                    && text.endsWith(suffix);
            case "greater_than" -> compare(left, right) > 0;
            case "greater_or_equal" -> compare(left, right) >= 0;
            case "less_than" -> compare(left, right) < 0;
            case "less_or_equal" -> compare(left, right) <= 0;
            default -> false;
        };
    }

    private static boolean contains(JsonNode values, Object target) {
        for (JsonNode value : values) {
            if (equal(target, JsonSupport.toJava(value))) return true;
        }
        return false;
    }

    private static boolean equal(Object left, Object right) {
        if (SnapshotValidator.isNumber(left) && SnapshotValidator.isNumber(right)) {
            return ((Number) left).doubleValue() == ((Number) right).doubleValue();
        }
        if (left instanceof List<?> a && right instanceof List<?> b) {
            if (a.size() != b.size()) return false;
            for (int i = 0; i < a.size(); i++) {
                if (!equal(a.get(i), b.get(i))) return false;
            }
            return true;
        }
        if (left instanceof Map<?, ?> a && right instanceof Map<?, ?> b) {
            if (!a.keySet().equals(b.keySet())) return false;
            for (Object key : a.keySet()) {
                if (!equal(a.get(key), b.get(key))) return false;
            }
            return true;
        }
        return Objects.equals(left, right);
    }

    private static int compare(Object left, Object right) {
        double a = ((Number) left).doubleValue();
        double b = ((Number) right).doubleValue();
        return a == b ? 0 : Double.compare(a, b);
    }

    private static boolean isNumericOperator(String operator) {
        return operator.equals("greater_than") || operator.equals("greater_or_equal")
                || operator.equals("less_than") || operator.equals("less_or_equal");
    }

    static boolean ruleMatches(JsonNode rule, Map<String, Object> context) {
        JsonNode groups = rule.path("conditionGroups");
        if (groups.isEmpty()) return conditions(rule.path("conditions"), context);
        for (JsonNode group : groups) {
            if (conditions(group, context)) return true;
        }
        return false;
    }

    static boolean inRollout(String flagKey, String targetingKey, int exposure) {
        return exposure == 10000 || (exposure > 0 && !targetingKey.isEmpty()
                && bucket(flagKey + ":exposure:" + targetingKey) < exposure);
    }

    private static long bucket(String input) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
        long prefix = ByteBuffer.wrap(digest).getLong();
        return Long.remainderUnsigned(prefix, 10000);
    }

    static String split(String flagKey, String targetingKey, JsonNode allocations) {
        long bucket = bucket(flagKey + ":" + targetingKey);
        int total = 0;
        for (JsonNode allocation : allocations) {
            total += allocation.path("weight").asInt();
            if (bucket < total) return allocation.path("variant").asText();
        }
        return allocations.get(allocations.size() - 1).path("variant").asText();
    }
}
