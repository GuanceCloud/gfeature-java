package io.gfeature.sdk;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapSetter;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

final class HttpTransport {
    private static final TextMapSetter<HttpRequest.Builder> HEADER_SETTER =
            (carrier, key, value) -> carrier.header(key, value);

    private final GFeatureConfig config;
    private final HttpClient client;

    HttpTransport(GFeatureConfig config) {
        this.config = config;
        this.client = config.httpClient() != null
                ? config.httpClient()
                : HttpClient.newBuilder()
                        .connectTimeout(config.timeout())
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    HttpResponseData request(String method, URI uri, byte[] body, Map<String, String> extraHeaders) {
        return request(method, uri, body, extraHeaders, false);
    }

    HttpResponseData snapshot(URI uri, Map<String, String> extraHeaders) {
        return request("GET", uri, null, extraHeaders, true);
    }

    private HttpResponseData request(String method, URI uri, byte[] body, Map<String, String> extraHeaders,
                                     boolean snapshot) {
        byte[] payload = body == null ? new byte[0] : body;
        if (payload.length > config.maxPayloadBytes()) {
            throw new IllegalArgumentException("request exceeds " + config.maxPayloadBytes() + " bytes");
        }
        HttpRequest.Builder builder = baseRequest(uri, extraHeaders).timeout(config.timeout());
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(payload));
        }
        var failureStatus = new AtomicReference<HttpResponse.ResponseInfo>();
        var pending = client.sendAsync(builder.build(), response -> {
            int status = response.statusCode();
            if (!snapshot || status == 200 || status == 304) return new BoundedBodySubscriber(config.maxPayloadBytes());
            failureStatus.set(response);
            return status == 404 ? new BoundedBodySubscriber(Math.min(4096, config.maxPayloadBytes()))
                    : HttpResponse.BodySubscribers.replacing(new byte[0]);
        });
        try {
            var response = pending.get(config.timeout().toNanos(), TimeUnit.NANOSECONDS);
            return new HttpResponseData(response.statusCode(), response.headers(), response.body());
        } catch (TimeoutException error) {
            pending.cancel(true);
            if (failureStatus.get() != null) return failedSnapshotResponse(failureStatus.get());
            throw new IllegalStateException("HTTP request timed out", new HttpTimeoutException("response deadline exceeded"));
        } catch (InterruptedException error) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("HTTP request interrupted", error);
        } catch (ExecutionException error) {
            if (failureStatus.get() != null) return failedSnapshotResponse(failureStatus.get());
            if (error.getCause() instanceof RuntimeException cause) throw cause;
            throw new IllegalStateException("HTTP request failed", error.getCause());
        }
    }

    private static HttpResponseData failedSnapshotResponse(HttpResponse.ResponseInfo response) {
        // A missing, oversized or interrupted error body must not hide a received status.
        return new HttpResponseData(response.statusCode(), response.headers(), new byte[0]);
    }

    StreamResponse openStream(URI uri, Map<String, String> extraHeaders) {
        HttpRequest request = baseRequest(uri, extraHeaders)
                .timeout(config.timeout())
                .GET()
                .build();
        try {
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            return new StreamResponse(response.statusCode(), response.headers(), response.body());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("SSE request interrupted", error);
        } catch (IOException error) {
            throw new IllegalStateException("SSE request failed", error);
        }
    }

    private HttpRequest.Builder baseRequest(URI uri, Map<String, String> extraHeaders) {
        if (!config.clientToken().isEmpty()) {
            String project = config.project().isEmpty() ? "" : "project=" + UriPaths.segment(config.project()) + "&";
            uri = URI.create(uri + "?" + project + "environment=" + UriPaths.segment(config.environment()) + "&to_headless=true");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .header("Accept", "application/json")
                .header("User-Agent", "gfeature-java/" + Version.SDK_VERSION);
        String token = token();
        if (!token.isEmpty()) builder.header("X-Token", token);
        if (extraHeaders != null) extraHeaders.forEach(builder::setHeader);
        if (!config.telemetry().disabled()) {
            GlobalOpenTelemetry.getPropagators().getTextMapPropagator()
                    .inject(Context.current(), builder, HEADER_SETTER);
        }
        return builder;
    }

    private String token() {
        if (!config.clientToken().isEmpty()) return config.clientToken();
        String token;
        try {
            token = config.tokenSource() == null ? config.apiKey() : config.tokenSource().token();
        } catch (Exception error) {
            throw new IllegalStateException("authorization token source failed", error);
        }
        token = token == null ? "" : token;
        if (token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("authorization token contains a newline");
        }
        return token;
    }

}
