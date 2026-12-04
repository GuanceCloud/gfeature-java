package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.Attributes;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class DataKitMetricsTest {
    @Test
    void sendsDeltasAndDoesNotReplayFailedWrites() throws Exception {
        var fixture = TestData.read("testdata/datakit-metrics/delta.json");
        var batches = new ArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/write/metric", req -> {
            batches.add(JsonSupport.MAPPER.readTree(req.getRequestBody()));
            req.sendResponseHeaders(503, -1);
            req.close();
        });
        server.start();
        try {
            var meter = DataKitMetrics.configured("datakit", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/write/metric");
            var labels = Attributes.builder().put("feature_flag.result.variant", "blue").build();
            String name = "gfeature.evaluation.duration";
            for (int i = 0; i < fixture.get("windows").size(); i++) {
                int count = fixture.at("/windows/" + i).intValue();
                for (int j = 0; j < count; j++) meter.record("gfeature.evaluations", 1, labels, false);
                if (i == 0) fixture.get("durations").forEach(d -> meter.record(name, d.doubleValue(), labels, true));
                meter.flush();
            }
            meter.flush();
            assertEquals(2, batches.size());
            var buckets = new TreeMap<String,Integer>();
            var summary = new TreeMap<String,Integer>();
            for (int i = 0; i < batches.size(); i++) {
                int total = 0;
                for (var p : batches.get(i)) {
                    assertEquals("otel_service", p.path("measurement").asText());
                    assertEquals("blue", p.at("/tags/feature_flag_result_variant").asText());
                    assertEquals("delta", p.at("/tags/__temporality").asText());
                    var fields = p.get("fields");
                    total += fields.path("gfeature.evaluations").intValue();
                    if (fields.has(name + "_count")) {
                        fixture.get("summary").fieldNames().forEachRemaining(k -> summary.put(k, fields.get(name + "_" + k).intValue()));
                    }
                    if (fields.has(name + "_bucket")) buckets.put(p.at("/tags/le").textValue(), fields.get(name + "_bucket").intValue());
                }
                assertEquals(fixture.at("/windows/" + i).intValue(), total);
            }
            assertEquals(fixture.get("summary"), JsonSupport.MAPPER.valueToTree(summary));
            assertEquals(fixture.get("buckets"), JsonSupport.MAPPER.valueToTree(buckets));
        } finally {
            server.stop(0);
        }
    }
}
