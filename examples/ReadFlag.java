import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.Value;
import io.gfeature.sdk.GFeatureConfig;
import io.gfeature.sdk.GFeatureProvider;
import java.util.Map;

class ReadFlag {
    public static void main(String[] args) {
        var api = OpenFeatureAPI.createIsolated();
        try {
            api.setProviderAndWait(new GFeatureProvider(GFeatureConfig.fromEnvironment()));
            var context = new ImmutableContext("user-42", Map.of("plan", new Value("pro")));
            var result = api.getClient().getBooleanDetails("demo.enabled", false, context);
            System.out.printf("%s / %s / %s%n", result.getValue(), result.getVariant(), result.getReason());
        } finally {
            api.shutdown();
        }
    }
}
