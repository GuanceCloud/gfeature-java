# GFeature Java Provider

Java 17+ server-side OpenFeature Provider for GFeature.

Download the v0.6.0 source, then run the commands below from its root.

```sh
git clone --branch v0.6.0 --depth 1 https://github.com/GuanceCloud/gfeature-java.git
cd gfeature-java
```

```sh
mvn -DskipTests install
```

Add `io.gfeature:gfeature-openfeature-provider:0.6.0` to your application's Maven dependencies. Build the SDK in
CI as well if the application uses a separate Maven repository. The runnable
example below uses the SDK checkout directly.

- [Connect Java to Guance with Beacon or OpenTelemetry](#beacon-and-opentelemetry)
- [Verify in Guance](#verify-the-result)

## Connect to DataWay

Replace each placeholder, including the angle brackets, with your own value. In the application shell, set the DataWay base URL, the workspace Client Token and the key of the environment where the flag is published.

```sh
export GFEATURE_ENDPOINT='<DATAWAY_URL>'
export GFEATURE_CLIENT_TOKEN='<CLIENT_TOKEN>'
export GFEATURE_ENVIRONMENT='<ENVIRONMENT_KEY>'
```

For your first read, copy the key of a published **Boolean** flag from Feature Flags and use the stable identifier of the user or subject you want to evaluate.

```sh
export FLAG_KEY='<FLAG_KEY>'
export TARGETING_KEY='<YOUR_TARGETING_KEY>'
```

The read program uses these last two values for the call. In your application, pass the current subject's ID at evaluation time. If a targeting rule uses other attributes, add the corresponding values from your application to the evaluation context.

For rules targeting an application version, pass the version as a string under the attribute key configured in Studio. [Application version targeting](docs/sdk-setup.md#target-users-by-application-version)

Choose the setup that matches your service:

- **New OTel exporter or Beacon agent.** Copy the [DataWay exporter settings](docs/sdk-setup.md#send-telemetry-to-guance) before startup. The commands reuse the URL and token above.
- **Existing metrics pipeline.** Keep a working DataWay OTLP configuration. If your application configures its own exporter or uses a Collector, pass its configured meter provider via the `meterProvider` argument of `TelemetryConfig`.
- **Local DataKit.** Follow the [direct metrics setup](docs/sdk-setup.md#datakit-direct-writes).

## Beacon and OpenTelemetry

For OTel export, initialize the OpenTelemetry SDK before registering the GFeature Provider.
The first example starts the SDK in application code and configures the three signal exporters through environment variables.
[Beacon](#start-with-beacon) can initialize OpenTelemetry at JVM startup.
If your application already initializes OpenTelemetry, reuse its providers
and verify that the exporters point to DataWay.

The log pipeline exports one structured record per evaluation.

### Read your first flag

Apply the [DataWay exporter settings](docs/sdk-setup.md#send-telemetry-to-guance) in the shell that starts the JVM. The supplied `ReadFlag` program reads `FLAG_KEY` and `TARGETING_KEY` from that shell. From the SDK source directory:

```sh
mvn -DskipTests package dependency:copy-dependencies -DincludeScope=runtime
curl -fL -o /tmp/opentelemetry-javaagent.jar \
  https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.34.0/opentelemetry-javaagent.jar
mkdir -p target/examples
javac -cp 'target/classes:target/dependency/*' -d target/examples examples/ReadFlag.java
java -javaagent:/tmp/opentelemetry-javaagent.jar \
  -cp 'target/examples:target/classes:target/dependency/*' ReadFlag
```

The bundled example prints the value, variant and reason. Set `GFEATURE_MODE=remote_ofrep` to try remote evaluation.

### Verify the result

1. Check that the read completed without an evaluation error. Compare the returned value, variant and reason with the published rules for your subject. A successful Boolean result can be `false`.
2. In Metrics, select `otel_service` and inspect `gfeature.evaluations` and `gfeature.evaluation.duration_count`. For delta data, sum points by outcome across the selected interval. Use per-series increases for cumulative data.
3. In Logs, find `gfeature.evaluate` for the same service and flag. Match its trace and span IDs to the evaluation span in APM. Select an always-on sampler for this verification.


### Start OpenTelemetry in application code

Use this alternative when the application itself owns the OTel SDK and exporters.

Run the demo commands from the directory containing the SDK's `pom.xml`
(the Java checkout root, or `java/` in the multi-language repository). Build the
provider and copy its runtime dependencies.

```sh
mvn -DskipTests package dependency:copy-dependencies -DincludeScope=runtime
```

Add the OpenTelemetry SDK and OTLP exporter to your application's Maven
dependencies, using the same OpenTelemetry version as the provider. Run this
from the same directory to download those dependencies for the read program.

```sh
otel_demo=$(mktemp -d)
cat > "$otel_demo/pom.xml" <<'EOF'
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>example</groupId>
  <artifactId>gfeature-otlp-demo</artifactId>
  <version>1</version>
  <properties><otel.version>1.67.0</otel.version></properties>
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
mvn -f "$otel_demo/pom.xml" dependency:copy-dependencies -DincludeScope=runtime
```

### Configure the service

For an agent sending to DataWay, apply the [DataWay exporter settings](docs/sdk-setup.md#send-telemetry-to-guance) before startup. Optionally set `OTEL_SERVICE_NAME` to identify the application.

### Evaluate with the application-owned SDK

Save this as `/tmp/GFeatureQuickstart.java`. The first line of `main`
initializes the OpenTelemetry SDK and the three OTLP exporters from the
`OTEL_*` settings, then registers the SDK globally for GFeature.

```java
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import io.gfeature.sdk.GFeatureConfig;
import io.gfeature.sdk.GFeatureProvider;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;

class GFeatureQuickstart {
    public static void main(String[] args) {
        var flagKey = System.getenv("FLAG_KEY");
        var targetingKey = System.getenv("TARGETING_KEY");
        if (flagKey == null || flagKey.isBlank()) throw new IllegalArgumentException("Set FLAG_KEY to your published Boolean flag key");
        if (targetingKey == null || targetingKey.isBlank()) throw new IllegalArgumentException("Set TARGETING_KEY to the current subject ID");
        try (var telemetry = AutoConfiguredOpenTelemetrySdk.initialize().getOpenTelemetrySdk()) {
            var api = OpenFeatureAPI.createIsolated();
            try {
                api.setProviderAndWait(new GFeatureProvider(GFeatureConfig.fromEnvironment()));
                var context = new ImmutableContext(targetingKey);
                var details = api.getClient().getBooleanDetails(flagKey, false, context);
                if (details.getErrorCode() != null) throw new IllegalStateException(details.getErrorMessage());
                System.out.printf("%s / %s / %s%n", details.getValue(), details.getVariant(), details.getReason());
            } finally {
                api.shutdown();
            }
        }
    }
}
```

Run from the same SDK directory. Closing the SDK flushes all three signals before the
one-shot process exits:

```sh
java -cp "target/classes:target/dependency/*:$otel_demo/target/dependency/*" \
  /tmp/GFeatureQuickstart.java
```

For a long-running service, initialize OpenTelemetry once during startup,
register GFeature once, and close the SDK during graceful shutdown.

### Start with Beacon

Beacon can initialize the global OpenTelemetry SDK and exporters for your
application. For this path, use an entry point without a second SDK. Save the
following as `/tmp/GFeatureBeaconQuickstart.java`:

```java
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import io.gfeature.sdk.GFeatureConfig;
import io.gfeature.sdk.GFeatureProvider;

class GFeatureBeaconQuickstart {
    public static void main(String[] args) {
        var flagKey = System.getenv("FLAG_KEY");
        var targetingKey = System.getenv("TARGETING_KEY");
        if (flagKey == null || flagKey.isBlank()) throw new IllegalArgumentException("Set FLAG_KEY to your published Boolean flag key");
        if (targetingKey == null || targetingKey.isBlank()) throw new IllegalArgumentException("Set TARGETING_KEY to the current subject ID");
        // Beacon configures the global tracer and meter before main runs.
        var api = OpenFeatureAPI.createIsolated();
        try {
            api.setProviderAndWait(new GFeatureProvider(GFeatureConfig.fromEnvironment()));
            var context = new ImmutableContext(targetingKey);
            var details = api.getClient().getBooleanDetails(flagKey, false, context);
            if (details.getErrorCode() != null) throw new IllegalStateException(details.getErrorMessage());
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

### OpenTelemetry fields

The instrumentation scope is `io.gfeature.sdk`. GFeature attaches
`gfeature.project`, `gfeature.environment`, `gfeature.mode`, and
`feature_flag.provider.name` to its metrics and spans. Your application
sets the resource attribute `service.name`, for example via `OTEL_SERVICE_NAME`.

| Signal | OTLP metrics and type | Span, span event or log | Additional metric attributes |
| --- | --- | --- | --- |
| Flag evaluation | `gfeature.evaluations` counter, `gfeature.evaluation.duration` histogram (ms) | `gfeature.evaluate` span and correlated log | All flag evaluation attributes listed below |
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

SDK 0.6.0 adds result metadata to evaluation logs and spans. Metrics can be grouped by flag version and snapshot revision. [Metadata fields and additional metric dimensions](docs/sdk-setup.md#evaluation-metadata)

**Flag evaluation attributes** are present on both evaluation metrics and
the `gfeature.evaluate` span when a resolution is recorded.

| OTLP attributes | Meaning |
| --- | --- |
| `feature_flag.key`, `gfeature.flag_key` | The requested `<FLAG_KEY>` |
| `feature_flag.result.variant` | The returned variant key, or an empty string when unavailable |
| `feature_flag.result.reason`, `gfeature.reason` | The reason reported for this evaluation |
| `gfeature.outcome` | `success` or `error` |
| `gfeature.error_code`, `error.type` | `FLAG_NOT_FOUND` on an applicable error, or an empty string on success |

The snapshot refresh, health check, and SSE connection spans include
`gfeature.outcome`. Failed operations also set the span error status and record
an exception.
The three span events attach to the active span when available and carry the
same attributes as their corresponding counters.

The OTLP receiver stores `gfeature.evaluations` with its metric temporality.
Group by `feature_flag_key` and `feature_flag_result_variant` for evaluation counts.
Dotted attribute names become underscore-separated tags. Instrument names retain
their dots, as in `gfeature.evaluation.duration_count`.

## Primary and backup providers

Register `new GFeatureMultiProvider(primaryConfig, backupConfig)` with
`api.setProviderAndWait`. Registration succeeds when at least one child
initializes. It uses OpenFeature's FirstSuccessfulStrategy for
evaluation and forwards each tracking call to the first ready child with a
tracking handler. With no handler, the first ready child records the SDK metric.

## Local and remote evaluation

Use the [connection settings](#connect-to-dataway) and the same Flag Key and targeting key for both modes.

For the agent example, set `OTEL_JAVAAGENT` to your upstream OTel or Beacon Java agent JAR. Run `mvn -DskipTests package dependency:copy-dependencies` and compile the example with `javac -d . -cp 'target/classes:target/dependency/*' examples/ReadFlag.java`. The [application-owned example](#start-opentelemetry-in-application-code) shows how to start the exporters in your service. Run from the SDK checkout after exporting the flag connection and Metrics settings.

```sh
GFEATURE_MODE=local_snapshot java -javaagent:"$OTEL_JAVAAGENT" -cp '.:target/classes:target/dependency/*' ReadFlag
GFEATURE_MODE=remote_ofrep java -javaagent:"$OTEL_JAVAAGENT" -cp '.:target/classes:target/dependency/*' ReadFlag
```

A successful read prints the value, variant and reason for this subject. Both `true` and `false` are valid Boolean results.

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
