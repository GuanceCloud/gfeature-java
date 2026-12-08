package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;

/** Immutable, normalized snapshot implementing schema and evaluator version 1. */
public final class Snapshot {
    private final ObjectNode root;
    private final ObjectNode document;

    private Snapshot(ObjectNode source) {
        if (!SnapshotValidator.validJson(source)) {
            throw new IllegalArgumentException("snapshot exceeds JSON interoperability limits");
        }
        SnapshotShape.validate(source);
        document = source.deepCopy();
        root = SnapshotNormalizer.normalize(source);
        SnapshotValidator.validate(root);
    }

    public static Snapshot fromJson(byte[] payload) {
        return new Snapshot(JsonSupport.parseObject(payload));
    }

    public static Snapshot fromJson(String payload) {
        return fromJson(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static Snapshot fromNode(ObjectNode source) {
        return new Snapshot(source);
    }

    ObjectNode root() {
        return root;
    }

    ObjectNode document() {
        return document;
    }

    public String project() { return root.path("project").asText(); }
    public String environment() { return root.path("environment").asText(); }
    public long revision() { return root.path("revision").asLong(); }
    public String etag() { return root.path("etag").asText(""); }
    Instant generatedAt() {
        return root.path("generatedAt").isTextual() ? Instant.parse(root.path("generatedAt").textValue()) : null;
    }

    public byte[] toJson() {
        return JsonSupport.write(document);
    }

    public Resolution evaluate(String flagKey, Object defaultValue, Map<String, Object> context) {
        return Evaluator.evaluate(root, flagKey, defaultValue, context, Instant.now());
    }

    void annotateFallback(String flagKey, Resolution result) {
        JsonNode flag = root.path("flags").get(flagKey);
        if (!result.errorCode().isEmpty() && flag != null) {
            JsonNode version = flag.path("metadata").path("gfeature.flag_version");
            if (version.isTextual()) result.metadata().put("gfeature.flag_version", version.textValue());
            String match = null;
            for (var entry : flag.path("variants").properties()) {
                if (Matcher.equal(JsonSupport.toJava(entry.getValue()), result.value())) {
                    if (match != null) { match = null; break; }
                    match = entry.getKey();
                }
            }
            if (match != null) result.metadata().put("gfeature.fallback_variant", match);
        }
    }

    public Resolution evaluateAt(
            String flagKey, Object defaultValue, Map<String, Object> context, Instant now) {
        return Evaluator.evaluate(root, flagKey, defaultValue, context, now);
    }

    public void verifyIntegrity(Map<String, PublicKey> trustedKeys, boolean requireSignature) {
        Integrity.verify(this, trustedKeys, requireSignature, false);
    }

    void verifyDeliveredIntegrity(Map<String, PublicKey> trustedKeys, boolean requireSignature) {
        Integrity.verify(this, trustedKeys, requireSignature, true);
    }

    public Snapshot seal(String keyId, PrivateKey privateKey) {
        return Integrity.seal(this, keyId, privateKey);
    }

    public Snapshot checksum() {
        return Integrity.seal(this, "", null);
    }
}
