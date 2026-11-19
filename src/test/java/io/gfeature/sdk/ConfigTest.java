package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.net.http.HttpClient;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConfigTest {
    @Test
    void environmentDurationsUseCommonUnits() {
        GFeatureConfig config = ConfigEnvironment.load(Map.ofEntries(
                Map.entry("GFEATURE_ENDPOINT", "https://flags.example.test"),
                Map.entry("GFEATURE_PROJECT", "demo"),
                Map.entry("GFEATURE_ENVIRONMENT", "test"),
                Map.entry("GFEATURE_MODE", ""),
                Map.entry("GFEATURE_REFRESH_INTERVAL", "1.5m"),
                Map.entry("GFEATURE_TIMEOUT", "500ms"),
                Map.entry("GFEATURE_MAX_STALE", "6h"),
                Map.entry("GFEATURE_RETRY_INITIAL", "250ms"),
                Map.entry("GFEATURE_RETRY_MAX", "30s")));

        assertEquals(Duration.ofSeconds(90), config.refreshInterval());
        assertEquals(Duration.ofMillis(500), config.timeout());
        assertEquals(Duration.ofHours(6), config.maxStale());
        assertEquals(Duration.ofMillis(250), config.retryInitial());
        assertEquals(Duration.ofSeconds(30), config.retryMax());
    }

    @Test
    void environmentRejectsInvalidDuration() {
        Map<String, String> environment = Map.of(
                "GFEATURE_ENDPOINT", "https://flags.example.test",
                "GFEATURE_PROJECT", "demo",
                "GFEATURE_ENVIRONMENT", "test",
                "GFEATURE_TIMEOUT", "tomorrow");

        assertThrows(IllegalArgumentException.class, () -> ConfigEnvironment.load(environment));
    }

    @Test
    void rejectsEmbeddedCredentialsAndRedirectingClients() {
        assertThrows(IllegalArgumentException.class, () -> GFeatureConfig.builder()
                .endpoint("https://user:secret@flags.example.test")
                .project("demo").environment("test").build());
        HttpClient redirecting = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS).build();
        assertThrows(IllegalArgumentException.class, () -> GFeatureConfig.builder()
                .endpoint("https://flags.example.test")
                .project("demo").environment("test")
                .httpClient(redirecting).build());
    }

    @Test
    void rejectsNonFiniteJitter() {
        assertThrows(IllegalArgumentException.class, () -> GFeatureConfig.builder()
                .endpoint("https://flags.example.test")
                .project("demo").environment("test")
                .jitterRatio(Double.NaN).build());
    }

    @Test
    void removesAllTrailingEndpointSlashes() {
        GFeatureConfig config = GFeatureConfig.builder()
                .endpoint("https://flags.example.test///")
                .project("demo").environment("test").build();
        assertEquals("https://flags.example.test", config.endpoint().toString());
    }
}
