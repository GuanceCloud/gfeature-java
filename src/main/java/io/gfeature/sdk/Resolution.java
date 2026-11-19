package io.gfeature.sdk;

import java.util.LinkedHashMap;
import java.util.Map;

/** Language-neutral result produced by evaluator v1. */
public final class Resolution {
    private Object value;
    private String variant;
    private String reason;
    private String errorCode;
    private String errorMessage;
    private final Map<String, Object> metadata;

    Resolution(Object value, String variant, String reason, String errorCode,
               String errorMessage, Map<String, Object> metadata) {
        this.value = value;
        this.variant = variant;
        this.reason = reason;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.metadata = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
    }

    static Resolution success(Object value, String variant, String reason, Map<String, Object> metadata) {
        return new Resolution(value, variant, reason, "", "", metadata);
    }

    static Resolution error(Object defaultValue, String code, String message) {
        return new Resolution(defaultValue, null, "ERROR", code, message, Map.of());
    }

    public Object value() { return value; }
    public String variant() { return variant; }
    public String reason() { return reason; }
    public String errorCode() { return errorCode; }
    public String errorMessage() { return errorMessage; }
    public Map<String, Object> metadata() { return metadata; }

    void value(Object value) { this.value = value; }
    void reason(String reason) { this.reason = reason; }
}
