package io.gfeature.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FeatureProvider;
import io.gfeature.sdk.Decision;
import io.gfeature.sdk.Diagnostics;
import io.gfeature.sdk.GFeatureConfig;
import io.gfeature.sdk.GFeatureProvider;
import io.gfeature.sdk.Version;
import org.junit.jupiter.api.Test;

class PublicApiTest {
    @Test
    void providerAndDecisionEntryPointsRemainPublic() throws ReflectiveOperationException {
        assertEquals(1, Version.SNAPSHOT_SCHEMA_VERSION);
        assertEquals(1, Version.EVALUATOR_VERSION);
        assertTrue(FeatureProvider.class.isAssignableFrom(GFeatureProvider.class));
        GFeatureProvider.class.getConstructor(GFeatureConfig.class);
        GFeatureProvider.class.getMethod("initialize", EvaluationContext.class);
        for (String method : new String[]{"refresh", "checkHealth", "shutdown"}) {
            assertEquals(void.class, GFeatureProvider.class.getMethod(method).getReturnType());
        }
        assertEquals(Diagnostics.class, GFeatureProvider.class.getMethod("diagnostics").getReturnType());
        for (String type : new String[]{"Boolean", "String", "Integer", "Double", "Object"}) {
            String name = "get" + type + "Decision";
            Decision.class.getMethod(name, Client.class, String.class, Decision.Default.class);
            Decision.class.getMethod(name, Client.class, String.class, Decision.Default.class, EvaluationContext.class);
        }
    }
}
