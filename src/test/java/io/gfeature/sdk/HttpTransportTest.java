package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HttpTransportTest {
    @Test
    void requestDeadlineIncludesTheResponseBody() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/slow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write('a');
                exchange.getResponseBody().flush();
                release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                exchange.getResponseBody().write('b');
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var config = GFeatureConfig.builder().endpoint(endpoint.toString()).project("demo").environment("test")
                .timeout(Duration.ofMillis(400)).telemetry(TelemetryConfig.disabledConfig()).build();
        try {
            var error = assertThrows(IllegalStateException.class,
                    () -> new HttpTransport(config).request("GET", endpoint.resolve("/slow"), null, Map.of()));
            assertInstanceOf(HttpTimeoutException.class, error.getCause());
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void sseHandshakeUsesConfiguredRequestTimeout() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/events", exchange -> {
            try {
                Thread.sleep(400);
                exchange.sendResponseHeaders(200, 0);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // The timed-out client has already closed the exchange.
            } finally {
                exchange.close();
            }
        });
        server.start();
        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        GFeatureConfig config = GFeatureConfig.builder()
                .endpoint(endpoint.toString())
                .project("demo")
                .environment("test")
                .timeout(Duration.ofMillis(50))
                .telemetry(TelemetryConfig.disabledConfig())
                .build();

        try {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> new HttpTransport(config).openStream(
                            endpoint.resolve("/events"), Map.of()));
            assertInstanceOf(HttpTimeoutException.class, error.getCause());
        } finally {
            server.stop(0);
        }
    }
}
