package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.context.Scope;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

final class OfrepClient {
    private final GFeatureConfig config;
    private final HttpTransport transport;
    private final TelemetryRuntime telemetry;

    OfrepClient(GFeatureConfig config, HttpTransport transport, TelemetryRuntime telemetry) {
        this.config = config;
        this.transport = transport;
        this.telemetry = telemetry;
    }

    void checkHealth() {
        Throwable failure = null;
        TelemetryRuntime.Operation operation = telemetry.startOperation("gfeature.center.health_check");
        try (Scope ignored = operation.makeCurrent()) {
            HttpResponseData response = transport.request(
                    "GET", UriPaths.append(config.endpoint(), "/healthz"), null, Map.of());
            if (response.status() < 200 || response.status() >= 300) {
                throw new IllegalStateException("health endpoint returned HTTP " + response.status());
            }
        } catch (RuntimeException error) {
            failure = error;
            throw error;
        } finally {
            operation.finish(failure);
        }
    }

    Resolution evaluate(String flagKey, Object defaultValue, Map<String, Object> context) {
        if (flagKey == null || flagKey.isEmpty() || ".".equals(flagKey) || "..".equals(flagKey)
                || flagKey.indexOf('\r') >= 0 || flagKey.indexOf('\n') >= 0 || flagKey.indexOf('\0') >= 0) {
            return Resolution.error(defaultValue, "FLAG_NOT_FOUND", "invalid flag key");
        }
        URI uri = UriPaths.append(config.endpoint(), "/ofrep/v1/evaluate/flags/" + UriPaths.segment(flagKey));
        ObjectNode request = JsonSupport.MAPPER.createObjectNode();
        request.set("context", JsonSupport.MAPPER.valueToTree(context));
        HttpResponseData response;
        try {
            response = transport.request("POST", uri, JsonSupport.write(request), Map.of());
        } catch (RuntimeException error) {
            return Resolution.error(defaultValue, "GENERAL", error.getMessage());
        }

        ObjectNode result = null;
        RuntimeException parseError = null;
        try {
            result = JsonSupport.parseObject(response.body());
        } catch (RuntimeException error) {
            parseError = error;
        }
        JsonNode errorCodeNode = result == null ? null : result.get("errorCode");
        if (errorCodeNode != null && (!errorCodeNode.isTextual() || errorCodeNode.textValue().isEmpty())) {
            return remoteFailure(flagKey, defaultValue, result, "PARSE_ERROR", "remote evaluation returned an invalid errorCode");
        }
        String errorCode = errorCodeNode == null ? null : errorCodeNode.textValue();
        if (response.status() < 200 || response.status() >= 300) {
            if (errorCode != null) {
                return remoteFailure(flagKey, defaultValue, result, errorCode, result.path("errorDetails").asText());
            }
            if (response.status() == 404) {
                return Resolution.error(defaultValue, "FLAG_NOT_FOUND", "flag was not found");
            }
            return Resolution.error(defaultValue, "GENERAL",
                    "remote evaluation returned HTTP " + response.status());
        }
        if (parseError != null) return Resolution.error(defaultValue, "PARSE_ERROR", parseError.getMessage());
        if (errorCode != null) {
            return remoteFailure(flagKey, defaultValue, result, errorCode, result.path("errorDetails").asText());
        }
        JsonNode keyNode = result.get("key");
        if (keyNode == null || !keyNode.isTextual() || !flagKey.equals(keyNode.textValue())) {
            return Resolution.error(defaultValue, "PARSE_ERROR", "remote evaluation returned an invalid flag key");
        }
        Map<String, Object> metadata = metadata(result.get("metadata"));
        JsonNode reasonNode = result.get("reason");
        String reason = reasonNode != null && reasonNode.isTextual() ? reasonNode.textValue() : "";
        if (!result.has("value") && (result.hasNonNull("variant")
                || !(reason.isEmpty() || reason.equals("DEFAULT") || reason.equals("UNKNOWN")))) {
            return remoteFailure(flagKey, defaultValue, result, "PARSE_ERROR", "remote evaluation selected a result without a value");
        }
        if (result.has("value") && !SnapshotValidator.validJson(result.get("value"))) {
            return remoteFailure(flagKey, defaultValue, result, "PARSE_ERROR", "remote value is not interoperable JSON");
        }
        Object value = result.has("value") ? JsonSupport.toJava(result.get("value")) : defaultValue;
        return Resolution.success(value, textOrNull(result.get("variant")), reason.isEmpty() ? "UNKNOWN" : reason, metadata);
    }

    private static Resolution remoteFailure(String key, Object fallback, JsonNode response, String code, String message) {
        Resolution result = Resolution.error(fallback, code, message);
        JsonNode version = response.path("metadata").path("gfeature.flag_version");
        if (key.equals(response.path("key").textValue()) && version.isTextual()) {
            result.metadata().put("gfeature.flag_version", version.textValue());
        }
        return result;
    }

    private static Map<String, Object> metadata(JsonNode value) {
        if (value == null || !value.isObject()) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        value.fields().forEachRemaining(entry -> {
            JsonNode item = entry.getValue();
            if (item.isBoolean() || item.isTextual() || SnapshotValidator.isNumber(item)) {
                result.put(entry.getKey(), JsonSupport.toJava(item));
            }
        });
        return result;
    }

    private static String textOrNull(JsonNode value) {
        return value != null && value.isTextual() ? value.textValue() : null;
    }
}
