import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import io.gfeature.sdk.GFeatureConfig;
import io.gfeature.sdk.GFeatureProvider;

class ReadFlag {
    public static void main(String[] args) throws InterruptedException {
        String flagKey = requiredEnv("FLAG_KEY");
        var context = new ImmutableContext(requiredEnv("TARGETING_KEY"));
        var api = OpenFeatureAPI.createIsolated();
        try {
            api.setProviderAndWait(new GFeatureProvider(GFeatureConfig.fromEnvironment()));
            for (String window : args.length == 0 ? new String[]{"1"} : args) {
                int count = Integer.parseInt(window);
                if (count < 1) throw new IllegalArgumentException("expected a positive evaluation count");
                for (int i = 0; i < count; i++) {
                    var result = api.getClient().getBooleanDetails(flagKey, false, context);
                    if (result.getErrorCode() != null) throw new IllegalStateException(result.getErrorMessage());
                    System.out.printf("%s / %s / %s%n", result.getValue(), result.getVariant(), result.getReason());
                }
                Thread.sleep(1500); // The agent's example export interval is one second.
            }
        } finally {
            api.shutdown();
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + name + " before running ReadFlag");
        return value;
    }
}
