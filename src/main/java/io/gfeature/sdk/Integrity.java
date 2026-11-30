package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import org.erdtman.jcs.JsonCanonicalizer;

final class Integrity {
    private Integrity() {}

    static Snapshot seal(Snapshot snapshot, String keyId, PrivateKey privateKey) {
        String safeKeyId = keyId == null ? "" : keyId;
        if (privateKey != null && safeKeyId.isEmpty()) {
            throw new IllegalArgumentException("private key requires key id");
        }
        if (privateKey == null && !safeKeyId.isEmpty()) {
            throw new IllegalArgumentException("key id requires a private key");
        }
        ObjectNode result = snapshot.root().deepCopy();
        result.remove("integrity");
        if (privateKey != null && !result.hasNonNull("generatedAt")) {
            result.put("generatedAt", Instant.now().truncatedTo(ChronoUnit.MICROS).toString());
        }
        byte[] digest = sha256(canonicalPayload(result));
        ObjectNode integrity = result.putObject("integrity");
        integrity.put("algorithm", "sha256");
        integrity.put("canonicalization", "JCS");
        integrity.put("checksum", HexFormat.of().formatHex(digest));
        if (privateKey != null) {
            integrity.put("keyId", safeKeyId);
            integrity.put("signatureAlgorithm", "ed25519");
            integrity.put("signature", Base64.getEncoder().encodeToString(sign(privateKey, digest)));
        }
        return Snapshot.fromNode(result);
    }

    static void verify(Snapshot snapshot, Map<String, PublicKey> trustedKeys,
            boolean requireSignature, boolean requireIntegrity) {
        JsonNode integrity = snapshot.document().get("integrity");
        if (requireSignature || (trustedKeys != null && !trustedKeys.isEmpty()) || (integrity != null
                && (integrity.has("signature") || integrity.has("keyId") || integrity.has("signatureAlgorithm")))) {
            throw new IllegalArgumentException("snapshot signing is disabled");
        }
        verifyChecksumAndSignature(snapshot, Map.of(), false, requireIntegrity);
    }

    private static void verifyChecksumAndSignature(Snapshot snapshot, Map<String, PublicKey> trustedKeys,
            boolean requireSignature, boolean requireIntegrity) {
        JsonNode integrity = snapshot.document().get("integrity");
        if (integrity == null || integrity.isNull()) {
            if (requireSignature) throw new IllegalArgumentException("snapshot signature is required");
            if (requireIntegrity) throw new IllegalArgumentException("snapshot integrity is required");
            return;
        }
        validateShape(integrity);
        byte[] digest = sha256(canonicalPayload(snapshot.document()));
        byte[] expected = HexFormat.of().parseHex(integrity.path("checksum").asText());
        if (!MessageDigest.isEqual(digest, expected)) {
            throw new IllegalArgumentException("snapshot checksum mismatch");
        }
        String signatureText = integrity.path("signature").asText();
        if (signatureText.isEmpty()) {
            if (requireIntegrity && (integrity.has("signature") || integrity.has("keyId")
                    || integrity.has("signatureAlgorithm"))) {
                throw new IllegalArgumentException("snapshot signature metadata requires a signature");
            }
            if (requireSignature) throw new IllegalArgumentException("snapshot signature is required");
            return;
        }
        String keyId = integrity.path("keyId").asText();
        PublicKey publicKey = trustedKeys == null ? null : trustedKeys.get(keyId);
        if (publicKey == null) {
            throw new IllegalArgumentException("snapshot signing key " + keyId + " is not trusted");
        }
        byte[] signature = Base64.getDecoder().decode(signatureText);
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update(digest);
            if (!verifier.verify(signature)) {
                throw new IllegalArgumentException("snapshot signature verification failed");
            }
        } catch (GeneralSecurityException error) {
            throw new IllegalArgumentException("snapshot signature verification failed", error);
        }
    }

    static String fingerprint(Snapshot snapshot) {
        return HexFormat.of().formatHex(sha256(canonicalPayload(snapshot.document())));
    }

    static void validateShape(JsonNode integrity) {
        if (integrity == null || integrity.isNull()) return;
        if (!integrity.isObject()) throw new IllegalArgumentException("snapshot integrity must be an object");
        if (!integrity.path("algorithm").isTextual()
                || !"sha256".equals(integrity.path("algorithm").textValue())) {
            throw new IllegalArgumentException("unsupported snapshot integrity algorithm");
        }
        if (!integrity.path("canonicalization").isTextual()
                || !"JCS".equals(integrity.path("canonicalization").textValue())) {
            throw new IllegalArgumentException("unsupported snapshot canonicalization");
        }
        try {
            String checksum = integrity.path("checksum").textValue();
            if (!integrity.path("checksum").isTextual()
                    || !checksum.equals(checksum.toLowerCase(Locale.ROOT))
                    || HexFormat.of().parseHex(checksum).length != 32) {
                throw new IllegalArgumentException("snapshot checksum must be a SHA-256 hex digest");
            }
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("snapshot checksum must be a SHA-256 hex digest", error);
        }
        if ((integrity.has("keyId") && !integrity.path("keyId").isTextual())
                || (integrity.has("signatureAlgorithm")
                        && !integrity.path("signatureAlgorithm").isTextual())
                || (integrity.has("signature") && !integrity.path("signature").isTextual())) {
            throw new IllegalArgumentException("snapshot signature metadata must be strings");
        }
        String signature = integrity.path("signature").asText();
        if (signature.isEmpty()) {
            if (!integrity.path("keyId").asText().isEmpty()
                    || !integrity.path("signatureAlgorithm").asText().isEmpty()) {
                throw new IllegalArgumentException("snapshot signature metadata requires a signature");
            }
            return;
        }
        if (integrity.path("keyId").asText().isEmpty()) {
            throw new IllegalArgumentException("signed snapshot requires key id");
        }
        if (!"ed25519".equals(integrity.path("signatureAlgorithm").asText())) {
            throw new IllegalArgumentException("unsupported snapshot signature algorithm");
        }
        try {
            if (Base64.getDecoder().decode(signature).length != 64) {
                throw new IllegalArgumentException("snapshot signature is not valid Ed25519 base64");
            }
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("snapshot signature is not valid Ed25519 base64", error);
        }
    }

    private static byte[] canonicalPayload(ObjectNode snapshot) {
        ObjectNode payload = snapshot.deepCopy();
        payload.remove("integrity");
        try {
            return new JsonCanonicalizer(JsonSupport.write(payload)).getEncodedUTF8();
        } catch (IOException error) {
            throw new IllegalArgumentException("cannot canonicalize snapshot", error);
        }
    }

    private static byte[] sha256(byte[] payload) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(payload);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static byte[] sign(PrivateKey key, byte[] digest) {
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(digest);
            return signer.sign();
        } catch (GeneralSecurityException error) {
            throw new IllegalArgumentException("cannot sign snapshot", error);
        }
    }
}
