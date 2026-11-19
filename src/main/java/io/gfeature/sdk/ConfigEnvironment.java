package io.gfeature.sdk;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

final class ConfigEnvironment {
    private ConfigEnvironment() {}

    static GFeatureConfig load(Map<String, String> env) {
        GFeatureConfig.Builder builder = GFeatureConfig.builder()
                .endpoint(env.get("GFEATURE_ENDPOINT"))
                .project(env.get("GFEATURE_PROJECT"))
                .environment(env.get("GFEATURE_ENVIRONMENT"))
                .clientToken(env.get("GFEATURE_CLIENT_TOKEN"))
                .apiKey(env.getOrDefault("GFEATURE_API_KEY", ""))
                .mode(Mode.parse(text(env, "GFEATURE_MODE", Mode.LOCAL_SNAPSHOT.wireValue())))
                .refreshInterval(duration(env, "GFEATURE_REFRESH_INTERVAL", Duration.ofSeconds(30)))
                .timeout(duration(env, "GFEATURE_TIMEOUT", Duration.ofSeconds(2)))
                .maxStale(duration(env, "GFEATURE_MAX_STALE", Duration.ofHours(6)))
                .retryInitial(duration(env, "GFEATURE_RETRY_INITIAL", Duration.ofMillis(500)))
                .retryMax(duration(env, "GFEATURE_RETRY_MAX", Duration.ofSeconds(30)))
                .jitterRatio(decimal(env, "GFEATURE_JITTER_RATIO", 0.2))
                .maxPayloadBytes(integer(env, "GFEATURE_MAX_PAYLOAD_BYTES", 8L << 20))
                .maxSseEventBytes(Math.toIntExact(integer(env, "GFEATURE_MAX_SSE_EVENT_BYTES", 1 << 20)))
                .disableSse(bool(env, "GFEATURE_DISABLE_SSE"))
                .disableRemoteHealthCheck(bool(env, "GFEATURE_DISABLE_REMOTE_HEALTH_CHECK"))
                .requireSignedSnapshots(bool(env, "GFEATURE_REQUIRE_SIGNED_SNAPSHOTS"))
                .telemetry(bool(env, "GFEATURE_DISABLE_TELEMETRY")
                        ? TelemetryConfig.disabledConfig() : TelemetryConfig.DEFAULT);
        String cacheDir = env.get("GFEATURE_CACHE_DIR");
        if (cacheDir != null && !cacheDir.isBlank()) {
            builder.cacheDir(Path.of(cacheDir));
        }
        return builder.build();
    }

    private static Duration duration(Map<String, String> env, String key, Duration fallback) {
        String value = env.get(key);
        return value == null || value.isBlank() ? fallback : Durations.parse(value);
    }

    private static String text(Map<String, String> env, String key, String fallback) {
        String value = env.get(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static long integer(Map<String, String> env, String key, long fallback) {
        String value = env.get(key);
        return value == null || value.isBlank() ? fallback : Long.parseLong(value);
    }

    private static double decimal(Map<String, String> env, String key, double fallback) {
        String value = env.get(key);
        return value == null || value.isBlank() ? fallback : Double.parseDouble(value);
    }

    private static boolean bool(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) {
            return false;
        }
        return switch (value.toLowerCase()) {
            case "1", "true", "yes", "on" -> true;
            case "0", "false", "no", "off" -> false;
            default -> throw new IllegalArgumentException(key + " must be a boolean");
        };
    }
}
