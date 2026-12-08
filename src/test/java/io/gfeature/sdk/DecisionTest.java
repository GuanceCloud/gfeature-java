package io.gfeature.sdk;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.Hook;
import dev.openfeature.sdk.HookContext;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.ImmutableTrackingEventDetails;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.Value;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.junit.jupiter.api.Assertions.*;

class DecisionTest {
    @Test
    void compositeCountsFailoverAndEarlyFailureOnce() throws Exception {
        var primaryMetrics = new AtomicReference<MetricData>();
        var backupMetrics = new AtomicReference<MetricData>();
        var primaryTelemetry = TestData.newMetricsFixture(primaryMetrics::set);
        var backupTelemetry = TestData.newMetricsFixture(backupMetrics::set);
        var snapshot = TestData.read("testdata/evaluator-rollout/snapshot.json");
        var subset = snapshot.deepCopy();
        subset.withObject("/flags").remove("version-targeting");
        var events = new ArrayList<TrackingEvent>();
        var builder = TestData.builder().project("rollout").environment("test").trackingHandler(events::add);
        var primary = builder.initialSnapshot(Snapshot.fromNode(subset)).telemetry(primaryTelemetry).build();
        var backup = builder.initialSnapshot(Snapshot.fromNode(snapshot)).telemetry(backupTelemetry).build();
        var api = OpenFeatureAPI.createIsolated();
        try (var pm = (SdkMeterProvider) primaryTelemetry.meterProvider();
             var bm = (SdkMeterProvider) backupTelemetry.meterProvider()) {
            try {
                api.setProviderAndWait(new GFeatureMultiProvider(primary, backup));
                var client = api.getClient();
                var buyer = new ImmutableContext("buyer");
                var fallback = new Decision.Default<>("default", "safe");
                var ok = Decision.getStringDecision(client, "version-targeting", fallback, buyer);
                assertEquals("control", ok.variant());
                client.track("exposure", buyer, new ImmutableTrackingEventDetails(1, Map.of("variant", new Value(ok.variant()))));

                client.addHooks(new Hook<Object>() {
                    @Override public Optional<EvaluationContext> before(HookContext<Object> context, Map<String, Object> hints) {
                        throw new IllegalArgumentException("invalid business context");
                    }
                });
                var rejected = Decision.getStringDecision(client, "version-targeting", fallback, buyer);
                assertEquals(ErrorCode.GENERAL, rejected.errorCode());
                assertEquals("default", rejected.value());
                assertEquals("safe", rejected.branchKey());
                assertEquals("caller", rejected.branchSource());
                assertNull(rejected.variant());
                client.track("paid", buyer, new ImmutableTrackingEventDetails(19));
                assertEquals(List.of("exposure", "paid"), events.stream().map(TrackingEvent::name).toList());
                assertEquals(Map.of("variant", "control"), events.get(0).attributes());
                assertEquals(Map.of(), events.get(1).attributes());

                pm.forceFlush().join(5, TimeUnit.SECONDS);
                bm.forceFlush().join(5, TimeUnit.SECONDS);
                assertEquals(Map.of("error", 1L), counts(primaryMetrics.get()));
                assertEquals(Map.of("success", 1L), counts(backupMetrics.get()));
            } finally { api.shutdown(); }
        }
    }

    private static Map<String, Long> counts(MetricData evaluations) {
        var result = new HashMap<String, Long>();
        if (evaluations != null) {
            for (var point : evaluations.getLongSumData().getPoints()) {
                if ("version-targeting".equals(point.getAttributes().get(stringKey("gfeature.flag_key")))) {
                    result.merge(point.getAttributes().get(stringKey("gfeature.outcome")), point.getValue(), Long::sum);
                }
            }
        }
        return result;
    }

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
