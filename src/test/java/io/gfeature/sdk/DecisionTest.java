package io.gfeature.sdk;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.Hook;
import dev.openfeature.sdk.HookContext;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.Value;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DecisionTest {
    @Test
    void localAndRemoteThroughClient() throws Exception {
        for (var mode : List.of(Mode.LOCAL_SNAPSHOT, Mode.REMOTE_OFREP)) {
            var builder = TestData.builder().mode(mode).project("rollout").environment("test");
            if (mode == Mode.LOCAL_SNAPSHOT) {
                builder.initialSnapshot(Snapshot.fromNode(TestData.read("testdata/evaluator-rollout/snapshot.json")));
            } else {
                String endpoint = System.getenv("GFEATURE_TEST_OFREP_ENDPOINT");
                if (endpoint == null) continue;
                builder.endpoint(endpoint);
            }
            var api = OpenFeatureAPI.createIsolated();
            try {
                api.setProviderAndWait(new GFeatureProvider(builder.build()));
                var client = api.getClient();
                var user = new ImmutableContext("user-3");
                var ok = Decision.getStringDecision(client, "version-targeting", new Decision.Default<>("fallback", "safe"), user);
                assertEquals("control", ok.branchKey());
                assertEquals("evaluation", ok.branchSource());
                for (String branch : new String[]{"safe", null}) {
                    var d = Decision.getBooleanDecision(client, "version-targeting", new Decision.Default<>(false, branch), user);
                    assertFalse(d.value());
                    assertNull(d.variant());
                    assertEquals(ErrorCode.TYPE_MISMATCH, d.errorCode());
                    assertEquals(branch, d.branchKey());
                    assertEquals(branch == null ? "none" : "caller", d.branchSource());
                }
                if (mode == Mode.LOCAL_SNAPSHOT) {
                    var invalid = new ImmutableContext("user-3", Map.of("invalid", new Value(Double.NaN)));
                    var result = Decision.getStringDecision(client, "version-targeting", new Decision.Default<>("old"), invalid);
                    assertEquals(ErrorCode.INVALID_CONTEXT, result.errorCode());
                    assertEquals("snapshot", result.branchSource());
                    assertEquals("control", result.branchKey());
                }
                client.addHooks(new Hook<Object>() {
                    @Override
                    public void after(HookContext<Object> context, FlagEvaluationDetails<Object> details, Map<String, Object> hints) {
                        throw new IllegalStateException("application rejected result");
                    }
                });
                var rejected = Decision.getStringDecision(client, "version-targeting", new Decision.Default<>("fallback", "safe"), user);
                assertEquals("fallback", rejected.value());
                assertEquals(ErrorCode.GENERAL, rejected.errorCode());
                assertNull(rejected.variant());
                assertEquals("safe", rejected.branchKey());
                assertEquals("caller", rejected.branchSource());
            } finally { api.shutdown(); }
        }
    }
}
