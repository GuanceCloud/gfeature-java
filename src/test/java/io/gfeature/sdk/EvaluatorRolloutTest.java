package io.gfeature.sdk;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EvaluatorRolloutTest {
    private static final String FIXTURE = "testdata/evaluator-rollout/";

    @Test
    void rejectsInvalidRolloutFields() throws Exception {
        var source = TestData.read(FIXTURE + "snapshot.json");
        for (JsonNode vector : TestData.read(FIXTURE + "invalid-rules.json").path("cases")) {
            var candidate = source.deepCopy();
            var rule = (ObjectNode) candidate.path("flags").path("omitted-exposure").path("rules").path(0);
            rule.setAll((ObjectNode) vector.path("fields"));
            assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(candidate), vector.path("name").asText());
        }
    }

    @Test
    void evaluatesRolloutVectorsLocallyAndThroughOfrep() throws Exception {
        var source = TestData.read(FIXTURE + "snapshot.json");
        var snapshot = Snapshot.fromNode(source);
        var endpoint = System.getenv("GFEATURE_TEST_OFREP_ENDPOINT");
        OfrepClient remote = null;
        if (endpoint != null && !endpoint.isBlank()) {
            var config = GFeatureConfig.builder().project(snapshot.project()).environment(snapshot.environment())
                    .endpoint(endpoint).mode(Mode.REMOTE_OFREP).build();
            remote = new OfrepClient(config, new HttpTransport(config), new TelemetryRuntime(config));
        }
        for (JsonNode vector : TestData.read(FIXTURE + "vectors.json").path("cases")) {
            String flag = vector.path("flagKey").asText();
            String name = vector.path("name").asText();
            Map<String, Object> context = JsonSupport.MAPPER.convertValue(
                    vector.path("context"), new TypeReference<Map<String, Object>>() {});
            JsonNode expected = vector.path("expected");
            var local = snapshot.evaluate(flag, "fallback", context);
            assertEquals("", local.errorCode(), name);
            assertEquals(expected.path("value").asText(), local.value(), name);
            assertEquals(expected.path("variant").asText(), local.variant(), name);
            assertEquals(expected.path("reason").asText(), local.reason(), name);
            assertEquals(expected.path("ruleId").textValue(), local.metadata().get("gfeature.rule_id"), name);
            assertEquals(expected.has("override") ? Boolean.TRUE : null, local.metadata().get("gfeature.override"), name);
            assertEquals(expected.path("prerequisiteFlag").textValue(), local.metadata().get("gfeature.prerequisite_flag"), name);
            assertEquals(snapshot.revision(), local.metadata().get("gfeature.snapshot_revision"), name);

            if (remote != null && context.containsKey("targetingKey")) {
                var actual = remote.evaluate(flag, "fallback", context);
                assertEquals("", actual.errorCode(), name);
                assertEquals(local.value(), actual.value(), name);
                assertEquals(local.variant(), actual.variant(), name);
                assertEquals(expected.path("ofrepReason").asText(local.reason()), actual.reason(), name);
                for (String key : local.metadata().keySet()) {
                    Object expectedValue = local.metadata().get(key);
                    Object actualValue = actual.metadata().get(key);
                    if (expectedValue instanceof Number number && actualValue instanceof Number wireNumber) {
                        assertEquals(number.longValue(), wireNumber.longValue(), name + " " + key);
                    } else {
                        assertEquals(expectedValue, actualValue, name + " " + key);
                    }
                }
            }
        }
        assertThrows(IllegalArgumentException.class, () -> Snapshot.fromNode(source.deepCopy().put("schemaVersion", 2)));
        assertThrows(IllegalArgumentException.class,
                () -> Snapshot.fromNode(source.deepCopy().put("evaluatorVersion", 2)));
    }
}
