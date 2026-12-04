package io.gfeature.sdk;

import io.opentelemetry.api.common.Attributes;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class DataKitMetrics {
    private static final int[] BOUNDS = {1, 5, 10, 25, 50, 100, 250, 500, 1000, 5000};
    private static final System.Logger LOG = System.getLogger(DataKitMetrics.class.getName());
    private static final class Workers {
        static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(2, task -> {
            Thread thread = new Thread(task, "gfeature-datakit");
            thread.setDaemon(true);
            thread.setContextClassLoader(null);
            return thread;
        });
        static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        static {
            TIMER.setRemoveOnCancelPolicy(true);
            TIMER.setKeepAliveTime(20, TimeUnit.SECONDS);
            TIMER.allowCoreThreadTimeOut(true);
        }
    }

    private record Key(String name, Attributes labels) {}
    private record Point(String measurement, Map<String,String> tags, Map<String,Number> fields, long time) {}
    private static final class Series {
        final Map<String,String> tags;
        final long[] buckets;
        long count;
        double sum, min, max;

        Series(Map<String,String> tags, double value, boolean histogram) {
            this.tags = tags;
            buckets = histogram ? new long[BOUNDS.length + 1] : null;
            min = max = value;
        }

        void observe(double value) {
            sum += value;
            if (buckets == null) return;
            count++;
            min = Math.min(min, value);
            max = Math.max(max, value);
            for (int i = 0; i < BOUNDS.length; i++) {
                if (value <= BOUNDS[i]) buckets[i]++;
            }
            buckets[BOUNDS.length]++;
        }

        void append(String name, long time, List<Point> points) {
            if (buckets == null) {
                points.add(new Point("otel_service", tags, Map.of(name, sum), time));
                return;
            }
            points.add(new Point("otel_service", tags, Map.of(name + "_count", count, name + "_sum", sum,
                    name + "_min", min, name + "_max", max), time));
            for (int i = 0; i < buckets.length; i++) {
                var labels = new HashMap<>(tags);
                labels.put("le", i == BOUNDS.length ? "+Inf" : Integer.toString(BOUNDS[i]));
                points.add(new Point("otel_service", labels, Map.of(name + "_bucket", buckets[i]), time));
            }
        }
    }

    private final URI endpoint;
    private final Map<String,String> resource = new HashMap<>();
    private Map<Key,Series> series = new HashMap<>();
    private final Object sending = new Object();
    private ScheduledFuture<?> timer;

    static DataKitMetrics configured(String mode, String url) {
        if (mode == null || mode.isEmpty() || mode.equals("otel")) return null;
        if (!mode.equals("datakit")) throw new IllegalArgumentException("GFEATURE_METRICS_EXPORTER must be otel or datakit");
        URI uri;
        try { uri = URI.create(url == null ? "" : url); }
        catch (IllegalArgumentException e) { uri = URI.create(""); }
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null || !"/v1/write/metric".equals(uri.getRawPath())) {
            throw new IllegalArgumentException("GFEATURE_DATAKIT_METRICS_ENDPOINT must be an HTTP(S) /v1/write/metric URL");
        }
        return new DataKitMetrics(uri);
    }

    private DataKitMetrics(URI endpoint) {
        this.endpoint = endpoint;
        String host;
        try { host = InetAddress.getLocalHost().getHostName(); }
        catch (UnknownHostException e) { host = "localhost"; }
        resource.put("service_instance_id", host + ":" + ProcessHandle.current().pid());
        resource.put("scope_name", TelemetryRuntime.INSTRUMENTATION_NAME);
        resource.put("__temporality", "delta");
        String service = System.getenv("OTEL_SERVICE_NAME");
        if (service != null && !service.isEmpty()) resource.put("service", service);
    }

    synchronized void record(String name, double value, Attributes attrs, boolean histogram) {
        Key key = new Key(name, attrs);
        Series item = series.get(key);
        if (item == null) {
            if (series.size() >= 128) return;
            var tags = new HashMap<>(resource);
            for (var attr : attrs.asMap().entrySet()) {
                String label = attr.getValue().toString();
                if (label.getBytes(StandardCharsets.UTF_8).length > 512) return;
                tags.put(attr.getKey().getKey().replace('.', '_'), label);
            }
            if (histogram) tags.put("unit", "ms");
            item = new Series(tags, value, histogram);
            series.put(key, item);
            if (timer == null) timer = Workers.TIMER.schedule(this::flush, 1, TimeUnit.SECONDS);
        }
        item.observe(value);
    }

    void flush() {
        synchronized (sending) {
            Map<Key,Series> batch;
            synchronized (this) {
                if (timer != null) timer.cancel(false);
                timer = null;
                if (series.isEmpty()) return;
                batch = series;
                series = new HashMap<>();
            }
            Instant now = Instant.now();
            long stamp = now.getEpochSecond() * 1_000_000_000L + now.getNano();
            var points = new ArrayList<Point>();
            batch.forEach((key, value) -> value.append(key.name(), stamp, points));
            try {
                byte[] body = JsonSupport.MAPPER.writeValueAsBytes(points);
                var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(2))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
                var response = Workers.CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
                response.body().close();
                if (response.statusCode() / 100 != 2) LOG.log(System.Logger.Level.WARNING, "DataKit metric batch dropped (HTTP {0})", response.statusCode());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "DataKit metric batch could not be delivered");
            }
        }
    }
}
