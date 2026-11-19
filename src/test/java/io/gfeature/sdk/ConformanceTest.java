package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ConformanceTest {
    @Test
    void evaluatorV1SharedVectors() throws Exception {
        ObjectNode vectors = TestData.read("testdata/evaluator-v1/vectors.json");
        assertEquals(1, vectors.path("formatVersion").asInt());
        Snapshot snapshot = Snapshot.fromNode((ObjectNode) vectors.path("snapshot"));
        for (JsonNode testCase : vectors.path("cases")) {
            Object defaultValue = JsonSupport.toJava(testCase.get("defaultValue"));
            @SuppressWarnings("unchecked")
            Map<String, Object> context = (Map<String, Object>) JsonSupport.toJava(testCase.path("context"));
            Resolution result = snapshot.evaluateAt(
                    testCase.path("flagKey").asText(), defaultValue, context,
                    Instant.parse(testCase.path("now").asText()));
            JsonNode expected = testCase.path("expected");
            String message = testCase.path("name").asText();
            assertEquals(JsonSupport.toJava(expected.get("value")), result.value(), message);
            assertEquals(expected.has("variant") ? expected.path("variant").asText() : null, result.variant(), message);
            assertEquals(expected.path("reason").asText(), result.reason(), message);
            assertEquals(expected.path("errorCode").asText(""), result.errorCode(), message);
            assertEquals(expected.has("ruleId") ? expected.path("ruleId").asText() : null,
                    result.metadata().get("gfeature.rule_id"), message);
        }
    }

    @Test
    void revisionV1SharedVector() throws Exception {
        ObjectNode vector = TestData.read("testdata/revision-v1/vector.json");
        Snapshot current = Snapshot.fromNode((ObjectNode) vector.path("current"));
        Snapshot next = Snapshot.fromNode((ObjectNode) vector.path("next"));
        assertEquals(JsonSupport.toJava(vector.path("expectedChanged")), RevisionUtils.changedFlags(current, next));
    }

    @Test
    void integrityV1SharedVector() throws Exception {
        ObjectNode vector = TestData.read("testdata/integrity-v1/vector.json");
        byte[] seed = Base64.getDecoder().decode(vector.path("seedBase64").asText());
        byte[] prefix = java.util.HexFormat.of().parseHex("302e020100300506032b657004220420");
        byte[] encoded = Arrays.copyOf(prefix, prefix.length + seed.length);
        System.arraycopy(seed, 0, encoded, prefix.length, seed.length);
        PrivateKey privateKey = KeyFactory.getInstance("Ed25519")
                .generatePrivate(new PKCS8EncodedKeySpec(encoded));
        Snapshot snapshot = Snapshot.fromNode((ObjectNode) vector.path("snapshot"));
        Snapshot sealed = snapshot.seal(vector.path("keyId").asText(), privateKey);
        JsonNode integrity = sealed.root().path("integrity");
        assertEquals(vector.path("expectedChecksum").asText(), integrity.path("checksum").asText());
        assertEquals(vector.path("expectedSignature").asText(), integrity.path("signature").asText());
    }

    @Test
    void signedSnapshotCacheSerializationPreservesOriginalDocument() throws Exception {
        ObjectNode vector = TestData.read("testdata/integrity-v1/cache-roundtrip.json");
        byte[] raw = Base64.getDecoder().decode(vector.path("publicKeyBase64").asText());
        byte[] prefix = java.util.HexFormat.of().parseHex("302a300506032b6570032100");
        byte[] encoded = Arrays.copyOf(prefix, prefix.length + raw.length);
        System.arraycopy(raw, 0, encoded, prefix.length, raw.length);
        PublicKey publicKey = KeyFactory.getInstance("Ed25519")
                .generatePublic(new X509EncodedKeySpec(encoded));
        Map<String, PublicKey> trusted = Map.of(vector.path("keyId").asText(), publicKey);
        Snapshot snapshot = Snapshot.fromNode((ObjectNode) vector.path("snapshot"));
        snapshot.verifyIntegrity(trusted, true);
        byte[] payload = snapshot.toJson();
        ObjectNode serialized = JsonSupport.parseObject(payload);
        assertEquals(0, serialized.path("segments").size());
        assertEquals(0, serialized.path("flags").path("enabled").path("rules").size());
        Snapshot.fromJson(payload).verifyIntegrity(trusted, true);
    }

    @Test
    void signatureVerificationRejectsTampering() throws Exception {
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Snapshot sealed = TestData.evaluatorSnapshot().seal("generated", pair.getPrivate());
        sealed.verifyIntegrity(Map.of("generated", pair.getPublic()), true);

        ObjectNode tamperedData = sealed.root().deepCopy();
        tamperedData.put("revision", sealed.revision() + 1);
        Snapshot tampered = Snapshot.fromNode(tamperedData);
        assertThrows(IllegalArgumentException.class,
                () -> tampered.verifyIntegrity(Map.of("generated", pair.getPublic()), true));
    }

    @Test
    void malformedScalarTypesAreNotCoerced() throws Exception {
        ObjectNode data = TestData.evaluatorSnapshot().root().deepCopy();
        data.put("revision", "42");
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(data));

        ObjectNode flagData = TestData.evaluatorSnapshot().root().deepCopy();
        ((ObjectNode) flagData.path("flags").path("rollout")).put("enabled", "true");
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(flagData));

        ObjectNode generatedAt = TestData.evaluatorSnapshot().root().deepCopy();
        generatedAt.put("generatedAt", 1);
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(generatedAt));

        ObjectNode invalidDate = TestData.evaluatorSnapshot().root().deepCopy();
        invalidDate.put("generatedAt", "2026-02-30T00:00:00Z");
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(invalidDate));

        ObjectNode future = TestData.evaluatorSnapshot().root().deepCopy();
        future.put("generatedAt", Instant.now().plusSeconds(600).toString());
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(future));

        ObjectNode signedWithoutTime = TestData.evaluatorSnapshot().root().deepCopy();
        signedWithoutTime.putObject("integrity").put("signature", "AA==");
        IllegalArgumentException missingTime = assertThrows(
                IllegalArgumentException.class, () -> Snapshot.fromNode(signedWithoutTime));
        assertEquals("signed snapshot requires generated at", missingTime.getMessage());

        ObjectNode revision = TestData.evaluatorSnapshot().root().deepCopy();
        revision.put("revision", BigInteger.ONE.shiftLeft(53));
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(revision));

        ObjectNode unsafeNumber = TestData.evaluatorSnapshot().root().deepCopy();
        ((ObjectNode) unsafeNumber.path("flags").path("disabled").path("variants"))
                .put("one", BigInteger.ONE.shiftLeft(53));
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(unsafeNumber));

        Snapshot sealed = TestData.evaluatorSnapshot().checksum();
        ObjectNode uppercase = sealed.root().deepCopy();
        ObjectNode integrity = (ObjectNode) uppercase.path("integrity");
        integrity.put("checksum", integrity.path("checksum").asText().toUpperCase());
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(uppercase));
    }

    @Test
    void unknownAndDuplicateFieldsAreRejected() throws Exception {
        ObjectNode unknown = TestData.evaluatorSnapshot().root().deepCopy();
        unknown.put("unknown", true);
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(unknown));

        String payload = new String(TestData.evaluatorSnapshot().toJson(), java.nio.charset.StandardCharsets.UTF_8);
        String duplicate = payload.replace(
                "\"project\":\"conformance\"",
                "\"project\":\"other\",\"project\":\"conformance\"");
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromJson(duplicate));

        String nested = "{\"project\":" + "[".repeat(129) + "0" + "]".repeat(129) + "}";
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromJson(nested));
        String invalidUnicode = "{\"project\":\"" + "\\" + "ud800\"}";
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromJson(invalidUnicode));
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromJson(payload + " {}"));
    }

    @Test
    void veryLongPrerequisiteChainStopsAtProtocolDepth() throws Exception {
        ObjectNode source = TestData.evaluatorSnapshot().root().deepCopy();
        ObjectNode flags = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        for (int index = 0; index < 4096; index++) {
            String key = "flag-" + index;
            ObjectNode flag = flags.putObject(key);
            flag.put("key", key);
            flag.put("type", "boolean");
            flag.put("enabled", true);
            flag.put("offVariant", "off");
            flag.putObject("variants").put("off", false);
            if (index + 1 < 4096) {
                ObjectNode prerequisite = flag.putArray("prerequisites").addObject();
                prerequisite.put("flagKey", "flag-" + (index + 1));
                prerequisite.put("variant", "off");
            }
        }
        source.set("flags", flags);
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(source));
    }

    @Test
    void highSharedPrerequisiteDagUsesCompletedMemo() throws Exception {
        ObjectNode source = TestData.evaluatorSnapshot().root().deepCopy();
        ObjectNode flags = JsonSupport.MAPPER.createObjectNode();
        addBooleanFlag(flags, "a-0");
        addBooleanFlag(flags, "b-0");
        for (int level = 1; level <= 28; level++) {
            addBooleanFlag(flags, "a-" + level, "a-" + (level - 1), "b-" + (level - 1));
            addBooleanFlag(flags, "b-" + level, "a-" + (level - 1), "b-" + (level - 1));
        }
        source.set("flags", flags);
        Snapshot snapshot = Snapshot.fromNode(source);

        Resolution result = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> snapshot.evaluate("a-28", false, Map.of()));
        assertEquals(true, result.value());
        assertEquals("on", result.variant());
    }

    @Test
    void programmaticSnapshotRejectsSharedObjectGraphOverNodeBudget() throws Exception {
        ArrayNode shared = JsonSupport.MAPPER.createArrayNode().add(0);
        for (int level = 0; level < 17; level++) {
            ArrayNode parent = JsonSupport.MAPPER.createArrayNode();
            parent.add(shared);
            parent.add(shared);
            shared = parent;
        }
        ObjectNode source = TestData.evaluatorSnapshot().root().deepCopy();
        ObjectNode flag = ((ObjectNode) source.path("flags")).putObject("large-object");
        flag.put("key", "large-object").put("type", "object").put("enabled", true)
                .put("offVariant", "value");
        flag.putObject("variants").set("value", shared);

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class, () -> Snapshot.fromNode(source));
        assertTrue(error.getMessage().contains("JSON"));
    }

    @Test
    void repeatedSegmentRulesMatchTheSegmentOncePerEvaluation() throws Exception {
        ObjectNode source = TestData.evaluatorSnapshot().root().deepCopy();
        ObjectNode segment = ((ObjectNode) source.path("segments")).putObject("heavy");
        segment.put("key", "heavy");
        ArrayNode segmentConditions = segment.putArray("conditions");
        for (int index = 0; index < 100; index++) {
            segmentConditions.addObject().put("attribute", "segment")
                    .put("operator", "equals").put("value", true);
        }
        ObjectNode flags = (ObjectNode) source.path("flags");
        addBooleanFlag(flags, "segment-heavy");
        ArrayNode rules = ((ObjectNode) flags.path("segment-heavy")).putArray("rules");
        for (int index = 0; index < 100; index++) {
            ObjectNode rule = rules.addObject().put("id", "rule-" + index).put("segment", "heavy");
            rule.putArray("conditions").addObject().put("attribute", "rule")
                    .put("operator", "equals").put("value", true);
            rule.putObject("serve").put("variant", "on");
        }
        Snapshot snapshot = Snapshot.fromNode(source);
        AtomicInteger reads = new AtomicInteger();
        Map<String, Object> context = new HashMap<>() {
            @Override
            public Object get(Object key) {
                reads.incrementAndGet();
                return super.get(key);
            }
        };
        context.put("segment", true);
        context.put("rule", false);

        Resolution result = snapshot.evaluate("segment-heavy", false, context);

        assertEquals("on", result.variant());
        assertTrue(reads.get() < 1_000, "segment conditions were scanned more than once");
    }

    private static void addBooleanFlag(ObjectNode flags, String key, String... dependencies) {
        ObjectNode flag = flags.putObject(key);
        flag.put("key", key).put("type", "boolean").put("enabled", true).put("offVariant", "on");
        flag.putObject("variants").put("on", true);
        if (dependencies.length == 0) return;
        ArrayNode prerequisites = flag.putArray("prerequisites");
        for (String dependency : dependencies) {
            prerequisites.addObject().put("flagKey", dependency).put("variant", "on");
        }
    }
}
