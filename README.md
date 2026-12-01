# GFeature Java Provider

Java 17+ server-side OpenFeature Provider for GFeature.

From the Java SDK directory containing `pom.xml`, install the provider into your local Maven repository. The same source supplies the examples below. [Java SDK source](https://github.com/GuanceCloud/gfeature-java)

```sh
mvn -DskipTests install
mvn -q help:evaluate -Dexpression=project.version -DforceStdout
```

Add `io.gfeature:gfeature-openfeature-provider` to your application's
`dependencies` with the version printed by the last command. Build the SDK in
CI as well if the application uses a separate Maven repository. The runnable
example below uses the SDK checkout directly.

- [Connect Java to Guance with Beacon or OpenTelemetry](#beacon-and-opentelemetry)
- [Verify in Guance](#verify-the-result)

## Send metrics to the gfeature measurement

For local snapshot or remote OFREP evaluation, select the DataKit exporter and
set the URL of your DataKit HTTP metric writer before starting the application.

```sh
export GFEATURE_METRICS_EXPORTER=datakit
export GFEATURE_DATAKIT_METRICS_ENDPOINT='<YOUR_DATAKIT_BASE_URL>/v1/write/metric'
# export OTEL_SERVICE_NAME=checkout-api  # Optional service label for filtering metrics.
```

`OTEL_SERVICE_NAME` is optional. When it is unset or empty, metrics still go to
`gfeature` and the writer omits the `service` tag. Set it to your application's
service name to filter by service.

Set the [flag connection variables](#local-and-remote-evaluation) for your flag service or the local mock. The example reads the Boolean flag `demo.enabled` and flushes metrics on shutdown.

From the Java SDK directory containing `pom.xml`, prepare the runtime classpath for the [Java example](examples/ReadFlag.java) using JDK 17 or later.

```sh
mvn -q -DskipTests package dependency:copy-dependencies -DincludeScope=runtime
```

```sh
GFEATURE_MODE=local_snapshot java -cp 'target/classes:target/dependency/*' examples/ReadFlag.java
GFEATURE_MODE=remote_ofrep java -cp 'target/classes:target/dependency/*' examples/ReadFlag.java
```

Group the evaluation count by `gfeature_mode` to see `local_snapshot` and `remote_ofrep` separately.

In Guance Metrics, select **gfeature** and sum **gfeature.evaluations** over the
time window. Filter on `gfeature_outcome=success`, then group by
`feature_flag_result_variant`. Each point contains the increment for that
interval. Duration fields use milliseconds and include cumulative buckets.

The SDK flushes about ten seconds after the first sample in a window and at
provider shutdown. Close the provider before exiting a short-lived process.

Tracing uses the application's OpenTelemetry tracer. To return metric export to the
application's meter, set `GFEATURE_METRICS_EXPORTER=otel`.

## Local and remote evaluation

[Start the local mock](docs/sdk-setup.md#start-the-local-mock) and export its
`GFEATURE_*` connection settings. For a published flag, set the following in your application
shell and substitute its Boolean flag key in the example.

```sh
export GFEATURE_ENDPOINT='<YOUR_DATAWAY_BASE_URL>'
export GFEATURE_CLIENT_TOKEN='<YOUR_WORKSPACE_CLIENT_TOKEN>'
export GFEATURE_ENVIRONMENT='<YOUR_ENVIRONMENT_KEY>'
# export GFEATURE_PROJECT=checkout  # Optional business name.
```

Choose a name such as `checkout` or
`growth-experiment` if you want to label SDK telemetry. The SDK sends
`project` only when configured. Kodo uses the Client Token to select the
workspace, so both settings read the same flags for the same environment and context.

For a direct-center connection, use the project in that center’s snapshot.
The bundled mock uses `demo`.

From the SDK directory containing `pom.xml`, prepare the runtime classpath and save
the following as `ReadFlag.java` in that directory. Use JDK 17 or later.

```sh
mvn -q -DskipTests package dependency:copy-dependencies -DincludeScope=runtime
```

```java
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
```

**Local snapshot.** The provider downloads the snapshot and evaluates the rule in your process.

```sh
GFEATURE_MODE=local_snapshot java -cp 'target/classes:target/dependency/*' ReadFlag.java
```

**Remote OFREP.** The provider sends the flag key and evaluation context to the endpoint for each read.

```sh
GFEATURE_MODE=remote_ofrep java -cp 'target/classes:target/dependency/*' ReadFlag.java
```

With the bundled mock, both runs print `true / on / TARGETING_MATCH`.

## Primary and backup providers

Register `new GFeatureMultiProvider(primaryConfig, backupConfig)` with
`api.setProviderAndWait`. Registration succeeds when at least one child
initializes. It uses OpenFeature's FirstSuccessfulStrategy for
evaluation and forwards each tracking call to the first ready child with a
tracking handler. With no handler, the first ready child records the SDK metric.

## Beacon and OpenTelemetry

**For the default OTel metrics path and for tracing, configure OpenTelemetry.**
Initialize the OpenTelemetry SDK before registering the GFeature Provider.
The first example starts the SDK in application code and configures both
exporters through environment variables.
[Beacon](#start-with-beacon) can initialize OpenTelemetry at JVM startup.
If your application already initializes OpenTelemetry, reuse its providers
and verify that both exporters point to DataKit.

For the Guance checks below, GFeature sends metric deltas directly to DataKit.
The application's OpenTelemetry tracer exports `gfeature.evaluate` spans.

### Install the provider and OpenTelemetry SDK

Run the demo commands from the directory containing the SDK's `pom.xml`
(the Java checkout root, or `java/` in the multi-language repository). Build the
provider and copy its runtime dependencies.

```sh
mvn -DskipTests package dependency:copy-dependencies -DincludeScope=runtime
```

Add the OpenTelemetry SDK and OTLP exporter to your application's Maven
dependencies, using the same OpenTelemetry version as the provider. Run this
from the same directory to download those dependencies for the standalone demo.

```sh
otel_demo=$(mktemp -d)
otel_version=$(mvn -q help:evaluate -Dexpression=opentelemetry.version -DforceStdout)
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
      <version>${otel.version}</version>
    </dependency>
    <dependency>
      <groupId>io.opentelemetry</groupId>
      <artifactId>opentelemetry-exporter-otlp</artifactId>
      <version>${otel.version}</version>
    </dependency>
  </dependencies>
</project>
EOF
mvn -f "$otel_demo/pom.xml" -Dotel.version="$otel_version" dependency:copy-dependencies -DincludeScope=runtime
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
`GFEATURE_*` variables in the application terminal. Set the
OpenTelemetry variables in the same terminal. `GFEATURE_ENDPOINT` points
to the flag configuration service. `OTEL_EXPORTER_OTLP_ENDPOINT` points
to DataKit. OpenTelemetry reads these variables at startup. With
`http/protobuf`, the exporters append `/v1/traces` and `/v1/metrics` to the
`/otel` base path.

```sh
export OTEL_SERVICE_NAME=gfeature-java-demo  # Optional. The APM example below filters by this name.
export GFEATURE_METRICS_EXPORTER=datakit
export GFEATURE_DATAKIT_METRICS_ENDPOINT=http://127.0.0.1:9529/v1/write/metric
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

Run from the same SDK directory. Closing the SDK flushes both signals before the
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
3. In Guance **Metrics**, select the `gfeature` measurement and filter by
   `gfeature_outcome=success`. Sum `gfeature.evaluations`
   over the run and group by `feature_flag_result_variant`. One successful read
   of the demo flag adds one to `on`. For latency, inspect
   the number of timed reads in `gfeature.evaluation.duration_count` and their
   total milliseconds in `gfeature.evaluation.duration_sum`.

If traces arrive but counts are missing, confirm the running service has
`GFEATURE_METRICS_EXPORTER=datakit` and that its DataKit HTTP writer accepts
`POST /v1/write/metric`. Close the GFeature provider before the process exits.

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
beacon_jar_url=$(curl -fsSL https://api.github.com/repos/beacon-observability/beacon-java/releases/latest |
  jq -er '.assets[] | select(.name | startswith("beacon-javaagent-") and endswith(".jar")) | .browser_download_url')
curl -fL -o /tmp/beacon-javaagent.jar "$beacon_jar_url"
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

### OpenTelemetry fields

The instrumentation scope is `io.gfeature.sdk`. GFeature attaches
`gfeature.project`, `gfeature.environment`, `gfeature.mode`, and
`feature_flag.provider.name` to its metrics and spans. Your application
sets the resource attribute `service.name`, for example via `OTEL_SERVICE_NAME`.

| Signal | OTLP metrics and type | OTLP span or span event | Additional metric attributes |
| --- | --- | --- | --- |
| Flag evaluation | `gfeature.evaluations` counter, `gfeature.evaluation.duration` histogram (ms) | `gfeature.evaluate` span | All flag evaluation attributes listed below |
| Snapshot refresh | `gfeature.snapshot.refreshes` counter, `gfeature.snapshot.refresh.duration` histogram (ms) | `gfeature.snapshot.refresh` span | `gfeature.outcome` |
| Center health check | `gfeature.center.health_checks` counter, `gfeature.center.health_check.duration` histogram (ms) | `gfeature.center.health_check` span | `gfeature.outcome` |
| SSE connection | `gfeature.sse.connections` counter | `gfeature.sse.connect` span | `gfeature.outcome` |
| SSE event | `gfeature.sse.events` counter | `gfeature.sse.event` event | `gfeature.sse.event_type` |
| OpenFeature hook | `gfeature.hook.invocations` counter | `gfeature.hook.<stage>` event | `gfeature.hook.stage`, `gfeature.flag_key` |
| `track()` | `gfeature.tracking.events` counter | `gfeature.track` event | `gfeature.tracking.name`, `gfeature.outcome` |

For A/B reporting, repeated evaluations by the same user each increment
`gfeature.evaluations`. Each `track` call that reaches the provider increments
`gfeature.tracking.events` by one with its tracking name and outcome. To count
payments by group or sum revenue, pass the evaluated variant and payment
value to your business analytics through the tracking handler.

**Flag evaluation attributes** are present on both evaluation metrics and
the `gfeature.evaluate` span when a resolution is recorded.

| OTLP attributes | Example value |
| --- | --- |
| `feature_flag.key`, `gfeature.flag_key` | `demo.enabled` |
| `feature_flag.result.variant` | `on`, or an empty string if no variant was returned |
| `feature_flag.result.reason`, `gfeature.reason` | `TARGETING_MATCH` |
| `gfeature.outcome` | `success` or `error` |
| `gfeature.error_code`, `error.type` | `FLAG_NOT_FOUND` on an applicable error, or an empty string on success |

The snapshot refresh, health check, and SSE connection spans include
`gfeature.outcome`. Failed operations also set the span error status and record
an exception.
The three span events attach to the active span when available and carry the
same attributes as their corresponding counters.

The direct writer stores `gfeature.evaluations` in the `gfeature` measurement.
Group by `feature_flag_key` and `feature_flag_result_variant` for evaluation counts.
Dotted attribute names become underscore-separated tags. Instrument names retain
their dots, as in `gfeature.evaluation.duration_count`.

## Configuration

For a published environment, use the
[Guance DataWay settings](docs/sdk-setup.md#connect-through-guance-dataway).
The published source uses the Maven coordinates
`io.gfeature:gfeature-openfeature-provider`.

`Mode.LOCAL_SNAPSHOT` evaluates a verified snapshot in-process and supports SSE,
polling, ETag, cache/stale fallback, and manual refresh. `Mode.REMOTE_OFREP`
delegates each evaluation to the center and performs a startup health check by
default.

The local provider can serve a recently verified snapshot during transient
errors such as HTTP 429 and 5xx. A permanent snapshot response, including
HTTP 401, 403, and a regular 404, blocks that snapshot and invalidates its local
cache. HTTP 404 with `VIEW_EMPTY` establishes an empty view at the reported
revision. With a cache directory, the provider persists this state across
restarts and accepts a non-empty view only at a newer revision.

Every top-level context, object default, and snapshot JSON graph is limited to
100,000 logical value nodes and 128 levels. The limit is checked before copying
or serialization, so cyclic or heavily shared caller-owned graphs fail closed.

### Integrity

The local Provider verifies RFC 8785 JCS/SHA-256 on network and cache reads.
The SDK accepts checksum-only delivery. Signed snapshots, nonempty trust bundles and attempts to enable Ed25519 verification are rejected.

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
