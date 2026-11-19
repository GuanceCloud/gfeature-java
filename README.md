# GFeature Java Provider

Java 17+ server-side OpenFeature Provider for GFeature.

- [Connect Java to Guance with Beacon or OpenTelemetry](#beacon-and-opentelemetry)
- [Verify in Guance](#verify-the-result)

## Beacon and OpenTelemetry

**Connecting GFeature to Guance requires OpenTelemetry export to DataKit.**
Initialize the OpenTelemetry SDK before registering the GFeature Provider.
The first example starts the SDK in application code and configures both
exporters through environment variables.
[Beacon](#start-with-beacon) can initialize OpenTelemetry at JVM startup.
If your application already initializes OpenTelemetry, reuse its providers
and verify that both exporters point to DataKit.

**Enable Metrics export to see evaluation and tracking counts.** The
Metric exporter sends `gfeature.evaluations` and `gfeature.tracking.events`.
The Trace exporter sends spans such as `gfeature.evaluate`.

### Install the provider and OpenTelemetry SDK

From the repository root, build the Alpha SDK and copy its runtime dependencies:

```sh
mvn -f pom.xml -DskipTests package dependency:copy-dependencies -DincludeScope=runtime
```

Add the OpenTelemetry SDK and OTLP exporter to your application's Maven
dependencies, using the same OpenTelemetry version as the provider. Run this
from the repository root to download those dependencies for the standalone demo:

```sh
otel_demo=$(mktemp -d)
cat > "$otel_demo/pom.xml" <<'EOF'
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>example</groupId>
  <artifactId>gfeature-otlp-demo</artifactId>
  <version>1</version>
  <dependencies>
    <dependency>
      <groupId>io.opentelemetry</groupId>
      <artifactId>opentelemetry-sdk-extension-autoconfigure</artifactId>
      <version>1.64.0</version>
    </dependency>
    <dependency>
      <groupId>io.opentelemetry</groupId>
      <artifactId>opentelemetry-exporter-otlp</artifactId>
      <version>1.64.0</version>
    </dependency>
  </dependencies>
</project>
EOF
mvn -f "$otel_demo/pom.xml" dependency:copy-dependencies -DincludeScope=runtime
```

### Prepare the DataKit receiver

In your target Guance workspace, open **Integrations → DataKit** and run the
generated installation command on the DataKit host. On a standard Linux
installation, copy the OpenTelemetry sample if the receiver is new:

```sh
sudo cp /usr/local/datakit/conf.d/samples/opentelemetry.conf.sample \
  /usr/local/datakit/conf.d/opentelemetry.conf
```

Use the existing `opentelemetry.conf` if the input is already configured.
Check the HTTP routes under `[inputs.opentelemetry.http]`:

```toml
[inputs.opentelemetry.http]
  trace_api = "/otel/v1/traces"
  metric_api = "/otel/v1/metrics"
```

Run `sudo datakit service restart` on the DataKit host. From the Java host or
container, run `curl -fsS http://127.0.0.1:9529/v1/ping`. If DataKit runs
elsewhere, use its reachable address in the ping command and the OTLP
endpoint below. See the [DataKit OpenTelemetry input](https://docs.guance.com/integrations/opentelemetry/)
for container setup.

### Configure the Java application

[Start the local mock](docs/sdk-setup.md#start-the-local-mock) and export its
four `GFEATURE_*` variables in the application terminal. Set the
OpenTelemetry variables in the same terminal. `GFEATURE_ENDPOINT` points
to the flag configuration service. `OTEL_EXPORTER_OTLP_ENDPOINT` points
to DataKit. OpenTelemetry reads these variables at startup. With
`http/protobuf`, the exporters append `/v1/traces` and `/v1/metrics` to the
`/otel` base path.

```sh
export OTEL_SERVICE_NAME=gfeature-java-demo
export OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
export OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:9529/otel
export OTEL_TRACES_EXPORTER=otlp
export OTEL_METRICS_EXPORTER=otlp
export OTEL_LOGS_EXPORTER=none
export OTEL_METRIC_EXPORT_INTERVAL=5000
```

### Read your first flag

Save this as `/tmp/GFeatureQuickstart.java`. The first line of `main`
initializes the OpenTelemetry SDK and both OTLP exporters from the
`OTEL_*` settings, then registers the SDK globally for GFeature.

```java
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.Value;
import io.gfeature.sdk.GFeatureConfig;
import io.gfeature.sdk.GFeatureProvider;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import java.util.Map;

class GFeatureQuickstart {
    public static void main(String[] args) {
        try (var telemetry = AutoConfiguredOpenTelemetrySdk.initialize().getOpenTelemetrySdk()) {
            var api = OpenFeatureAPI.createIsolated();
            try {
                api.setProviderAndWait(new GFeatureProvider(GFeatureConfig.fromEnvironment()));
                var context = new ImmutableContext("user-42", Map.of("plan", new Value("pro")));
                var details = api.getClient().getBooleanDetails("demo.enabled", false, context);
                System.out.printf("%s / %s / %s%n", details.getValue(), details.getVariant(), details.getReason());
            } finally {
                api.shutdown();
            }
        }
    }
}
```

Run from the repository root. Closing the SDK flushes both signals before the
one-shot process exits:

```sh
java -cp "target/classes:target/dependency/*:$otel_demo/target/dependency/*" \
  /tmp/GFeatureQuickstart.java
```

For a long-running service, initialize OpenTelemetry once during startup,
register GFeature once, and close the SDK during graceful shutdown.

### Verify the result

1. Confirm the program prints `true / on / TARGETING_MATCH`. In your own
   service, send a request that reads a flag.
2. In Guance **APM → Traces**, filter by service `gfeature-java-demo` and
   open `gfeature.evaluate` for the flag `demo.enabled`.
3. In a Guance **Metrics** chart, select `otel_service` and check
   `gfeature.evaluations`. DataKit expands the duration histogram into
   fields such as `gfeature.evaluation.duration_count` and
   `gfeature.evaluation.duration_sum`. A running service exports every
   five seconds with the example settings.

If spans arrive and counts are missing, check `OTEL_METRICS_EXPORTER=otlp`
in the JVM environment and confirm DataKit receives POSTs at
`/otel/v1/metrics`. If set, `OTEL_EXPORTER_OTLP_METRICS_ENDPOINT` overrides
the shared endpoint and must include the full metrics path.

### Start with Beacon

Beacon can initialize the global OpenTelemetry SDK and exporters for your
application. For this path, use an entry point without a second SDK. Save the
following as `/tmp/GFeatureBeaconQuickstart.java`:

```java
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.Value;
import io.gfeature.sdk.GFeatureConfig;
import io.gfeature.sdk.GFeatureProvider;
import java.util.Map;

class GFeatureBeaconQuickstart {
    public static void main(String[] args) {
        // Beacon configures the global tracer and meter before main runs.
        var api = OpenFeatureAPI.createIsolated();
        try {
            api.setProviderAndWait(new GFeatureProvider(GFeatureConfig.fromEnvironment()));
            var context = new ImmutableContext("user-42", Map.of("plan", new Value("pro")));
            var details = api.getClient().getBooleanDetails("demo.enabled", false, context);
            System.out.printf("%s / %s / %s%n", details.getValue(), details.getVariant(), details.getReason());
        } finally {
            api.shutdown();
        }
    }
}
```

Compile before launching with the agent. Beacon skips Java source-file
launches such as `java GFeatureBeaconQuickstart.java`. Use the same
`GFEATURE_*` and `OTEL_*` settings from above:

```sh
curl -fL -o /tmp/beacon-javaagent.jar \
  https://github.com/beacon-observability/beacon-java/releases/download/v1.3.5/beacon-javaagent-1.3.5.jar
mkdir -p /tmp/gfeature-java-quickstart
javac -cp 'target/classes:target/dependency/*' \
  -d /tmp/gfeature-java-quickstart /tmp/GFeatureBeaconQuickstart.java
java -javaagent:/tmp/beacon-javaagent.jar \
  -cp '/tmp/gfeature-java-quickstart:target/classes:target/dependency/*' \
  GFeatureBeaconQuickstart
```

If Beacon's startup or export is unclear, rerun with `OTEL_JAVAAGENT_DEBUG=true`
and inspect stderr. See [Beacon for Java](https://docs.guance.com/beacon/java/).

### Start with the upstream OpenTelemetry Java agent

You can also launch the compiled agent example with the upstream Java agent.
Use one agent per JVM:

```sh
curl -fL -o /tmp/opentelemetry-javaagent.jar \
  https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/latest/download/opentelemetry-javaagent.jar
java -javaagent:/tmp/opentelemetry-javaagent.jar \
  -cp '/tmp/gfeature-java-quickstart:target/classes:target/dependency/*' \
  GFeatureBeaconQuickstart
```

See the [OpenTelemetry Java agent setup](https://opentelemetry.io/docs/zero-code/java/agent/getting-started/).

## Configuration

For a published environment, set the same four variables using the
[Guance DataWay settings](docs/sdk-setup.md#connect-through-guance-dataway).
The local build uses the planned Maven coordinates
`io.gfeature:gfeature-openfeature-provider:0.1.0-alpha.1`.

`Mode.LOCAL_SNAPSHOT` evaluates a verified snapshot in-process and supports SSE,
polling, ETag, cache/stale fallback, and manual refresh. `Mode.REMOTE_OFREP`
delegates each evaluation to the center and performs a startup health check by
default.

Every top-level context, object default, and snapshot JSON graph is limited to
100,000 logical value nodes and 128 levels. The limit is checked before copying
or serialization, so cyclic or heavily shared caller-owned graphs fail closed.

### Integrity

Use `trustedSigningKeys` plus `requireSignedSnapshots(true)` to require Ed25519
signatures. Snapshot checksum verification always uses RFC 8785 JCS and SHA-256.

For rollback protection outside the replaceable cache, pass an application
implementation with `.snapshotRevisionGuard(durableGuard)`. Its
`checkAndAdvance(SnapshotCheckpoint)` method must atomically persist a per-scope
high-water mark; guard errors prevent snapshot installation. This option is
local-snapshot only.

### Explicit telemetry providers

Pass application-owned providers when GFeature needs a different telemetry
pipeline from the global one. The application manages exporters and shutdown.

```java
.telemetry(new TelemetryConfig(false, tracerProvider, meterProvider))
```

An application's OpenTelemetry exporters can also send these signals to Datadog
or other backends.
