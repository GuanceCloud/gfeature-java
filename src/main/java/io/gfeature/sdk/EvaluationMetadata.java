package io.gfeature.sdk;

import io.opentelemetry.api.common.AttributesBuilder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class EvaluationMetadata {
    private final Set<String> metricKeys = new HashSet<>(Set.of(
            "gfeature.flag_version", "gfeature.snapshot_revision", "gfeature.source", "gfeature.rule_id"));

    EvaluationMetadata(Collection<String> extra) {
        metricKeys.addAll(extra);
    }

    void append(Map<String, Object> metadata, AttributesBuilder metrics, AttributesBuilder event, boolean error) {
        metadata.forEach((key, value) -> {
            if (error && key.equals("gfeature.fallback_variant")) return;
            String name = attributeName(key);
            put(event, name, value);
            if (metricKeys.contains(key) && !(value instanceof String s && s.getBytes(StandardCharsets.UTF_8).length > 512)) {
                put(metrics, name, value);
            }
        });
    }

    private static void put(AttributesBuilder builder, String key, Object value) {
        if (value instanceof String s) builder.put(key, s);
        else if (value instanceof Boolean b) builder.put(key, b);
        else if (value instanceof Number n) {
            double d = n.doubleValue();
            if (d == n.longValue()) builder.put(key, n.longValue());
            else builder.put(key, d);
        }
    }

    private static String attributeName(String key) {
        return switch (key) {
            case "gfeature.flag_version", "gfeature.snapshot_revision", "gfeature.source", "gfeature.rule_id",
                    "gfeature.override", "gfeature.prerequisite_flag", "gfeature.prerequisite_variant",
                    "gfeature.evaluation_reason", "gfeature.snapshot_age_ms" -> key.replace('.', '_');
            default -> {
                var result = new StringBuilder("gfeature_meta_");
                for (byte raw : key.getBytes(StandardCharsets.UTF_8)) {
                    int b = raw & 255;
                    if ((b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')) result.append((char) b);
                    else result.append('_').append(Character.forDigit(b >>> 4, 16)).append(Character.forDigit(b & 15, 16));
                }
                yield result.toString();
            }
        };
    }
}
