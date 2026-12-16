package io.gfeature.sdk;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

/** Immutable provider configuration. Construct it with {@link #builder()}. */
public final class GFeatureConfig {
    private final URI endpoint;
    private final String project;
    private final String environment;
    private final String apiKey;
    private final String clientToken;
    private final TokenSource tokenSource;
    private final Mode mode;
    private final HttpClient httpClient;
    private final Logger logger;
    private final Duration refreshInterval;
    private final Duration timeout;
    private final Duration maxStale;
    private final long maxPayloadBytes;
    private final int maxSseEventBytes;
    private final Duration retryInitial;
    private final Duration retryMax;
    private final double jitterRatio;
    private final Path cacheDir;
    private final Snapshot initialSnapshot;
    private final boolean disableSse;
    private final boolean disableRemoteHealthCheck;
    private final Map<String, PublicKey> trustedSigningKeys;
    private final boolean requireSignedSnapshots;
    private final SnapshotRevisionGuard snapshotRevisionGuard;
    private final TrackingHandler trackingHandler;
    private final TelemetryConfig telemetry;

    private GFeatureConfig(Builder builder) {
        clientToken = Objects.requireNonNullElse(builder.clientToken, "");
        URI base = normalizeEndpoint(builder.endpoint);
        if (!clientToken.isEmpty()) {
            if (base == null || builder.tokenSource != null
                    || (builder.apiKey != null && !builder.apiKey.isEmpty()) || clientToken.contains("\r") || clientToken.contains("\n")) {
                throw new IllegalArgumentException("invalid or conflicting DataWay configuration");
            }
        }
        endpoint = clientToken.isEmpty() ? base : UriPaths.append(base, "/v1/gfeature");
        apiKey = Objects.requireNonNullElse(builder.apiKey, "");
        tokenSource = builder.tokenSource;
        mode = Objects.requireNonNullElse(builder.mode, Mode.LOCAL_SNAPSHOT);
        httpClient = builder.httpClient;
        logger = Objects.requireNonNullElseGet(builder.logger, () -> Logger.getLogger("io.gfeature.sdk"));
        refreshInterval = positive(builder.refreshInterval, "refresh interval");
        timeout = positive(builder.timeout, "timeout");
        maxStale = positive(builder.maxStale, "max stale");
        maxPayloadBytes = builder.maxPayloadBytes;
        maxSseEventBytes = builder.maxSseEventBytes;
        retryInitial = positive(builder.retryInitial, "retry initial");
        retryMax = positive(builder.retryMax, "retry max");
        jitterRatio = builder.jitterRatio;
        if (builder.cacheDir != null && endpoint != null) {
            String prefix = clientToken.isEmpty() ? "direct-" : "dataway-";
            String credential = clientToken.isEmpty() ? apiKey : clientToken;
            cacheDir = builder.cacheDir.resolve(prefix + CacheStore.scopeDigest(base + "\0" + credential));
        } else {
            cacheDir = builder.cacheDir;
        }
        initialSnapshot = builder.initialSnapshot;
        disableSse = builder.disableSse;
        disableRemoteHealthCheck = builder.disableRemoteHealthCheck;
        if (builder.requireSignedSnapshots || !builder.trustedSigningKeys.isEmpty()) {
            throw new IllegalArgumentException("snapshot signing is disabled");
        }
        trustedSigningKeys = Map.copyOf(builder.trustedSigningKeys);
        requireSignedSnapshots = builder.requireSignedSnapshots;
        snapshotRevisionGuard = builder.snapshotRevisionGuard;
        trackingHandler = builder.trackingHandler;
        telemetry = Objects.requireNonNullElse(builder.telemetry, TelemetryConfig.DEFAULT);
        project = !clientToken.isEmpty() && (builder.project == null || builder.project.isEmpty())
                ? "" : requireText(builder.project, "project");
        environment = requireText(builder.environment, "environment");
        validate();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static GFeatureConfig fromEnvironment() {
        return ConfigEnvironment.load(System.getenv());
    }

    private void validate() {
        if (apiKey.indexOf('\r') >= 0 || apiKey.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("apiKey contains a newline");
        }
        if (retryMax.compareTo(retryInitial) < 0) {
            throw new IllegalArgumentException("retry max must be at least retry initial");
        }
        if (!Double.isFinite(jitterRatio) || jitterRatio < 0 || jitterRatio > 1) {
            throw new IllegalArgumentException("jitter ratio must be between 0 and 1");
        }
        if (maxPayloadBytes < 1024 || maxPayloadBytes > (1L << 30)) {
            throw new IllegalArgumentException("max payload bytes must be between 1 KiB and 1 GiB");
        }
        if (maxSseEventBytes < 1024 || maxSseEventBytes > (16 << 20)) {
            throw new IllegalArgumentException("max SSE event bytes must be between 1 KiB and 16 MiB");
        }
        if (mode == Mode.REMOTE_OFREP && endpoint == null) {
            throw new IllegalArgumentException("remote OFREP mode requires endpoint");
        }
        if (mode == Mode.REMOTE_OFREP && snapshotRevisionGuard != null) {
            throw new IllegalArgumentException("snapshot revision guard is only supported in local snapshot mode");
        }
        if (mode == Mode.LOCAL_SNAPSHOT && endpoint == null && initialSnapshot == null && cacheDir == null) {
            throw new IllegalArgumentException(
                    "local snapshot mode requires endpoint, initial snapshot, or cache directory");
        }
        if (httpClient != null && httpClient.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException("HTTP client must disable redirects");
        }
    }

    private static URI normalizeEndpoint(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.replaceFirst("/+$", "");
        URI endpoint = URI.create(normalized);
        if (!endpoint.isAbsolute() || endpoint.getHost() == null) {
            throw new IllegalArgumentException("endpoint must be an absolute HTTP URI");
        }
        if (endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null) {
            throw new IllegalArgumentException("endpoint must not contain credentials, a query, or a fragment");
        }
        if (!"http".equalsIgnoreCase(endpoint.getScheme()) && !"https".equalsIgnoreCase(endpoint.getScheme())) {
            throw new IllegalArgumentException("endpoint must use http or https");
        }
        return endpoint;
    }

    private static Duration positive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        if (".".equals(value) || "..".equals(value) || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(name + " must not be a dot segment or contain control characters");
        }
        return value;
    }

    boolean matchesScope(Snapshot snapshot) {
        return environment.equals(snapshot.environment()) && (!clientToken.isEmpty() || project.equals(snapshot.project()));
    }

    public URI endpoint() { return endpoint; }
    public String project() { return project; }

    public String environment() { return environment; }
    public String clientToken() { return clientToken; }
    public String apiKey() { return apiKey; }
    public TokenSource tokenSource() { return tokenSource; }
    public Mode mode() { return mode; }
    public HttpClient httpClient() { return httpClient; }
    public Logger logger() { return logger; }
    public Duration refreshInterval() { return refreshInterval; }
    public Duration timeout() { return timeout; }
    public Duration maxStale() { return maxStale; }
    public long maxPayloadBytes() { return maxPayloadBytes; }
    public int maxSseEventBytes() { return maxSseEventBytes; }
    public Duration retryInitial() { return retryInitial; }
    public Duration retryMax() { return retryMax; }
    public double jitterRatio() { return jitterRatio; }
    public Path cacheDir() { return cacheDir; }
    public Snapshot initialSnapshot() { return initialSnapshot; }
    public boolean disableSse() { return disableSse; }
    public boolean disableRemoteHealthCheck() { return disableRemoteHealthCheck; }
    /** @deprecated SDK 1.x accepts checksum-only delivery. Signing is disabled. */
    @Deprecated(since = "1.0.0")
    public Map<String, PublicKey> trustedSigningKeys() { return trustedSigningKeys; }
    /** @deprecated SDK 1.x accepts checksum-only delivery. Signing is disabled. */
    @Deprecated(since = "1.0.0")
    public boolean requireSignedSnapshots() { return requireSignedSnapshots; }
    public SnapshotRevisionGuard snapshotRevisionGuard() { return snapshotRevisionGuard; }
    public TrackingHandler trackingHandler() { return trackingHandler; }
    public TelemetryConfig telemetry() { return telemetry; }

    public static final class Builder {
        private String endpoint;
        private String project;
        private String environment;
        private String clientToken;
        private String apiKey = "";
        private TokenSource tokenSource;
        private Mode mode = Mode.LOCAL_SNAPSHOT;
        private HttpClient httpClient;
        private Logger logger;
        private Duration refreshInterval = Duration.ofSeconds(30);
        private Duration timeout = Duration.ofSeconds(2);
        private Duration maxStale = Duration.ofHours(6);
        private long maxPayloadBytes = 8L << 20;
        private int maxSseEventBytes = 1 << 20;
        private Duration retryInitial = Duration.ofMillis(500);
        private Duration retryMax = Duration.ofSeconds(30);
        private double jitterRatio = 0.2;
        private Path cacheDir;
        private Snapshot initialSnapshot;
        private boolean disableSse;
        private boolean disableRemoteHealthCheck;
        private Map<String, PublicKey> trustedSigningKeys = Map.of();
        private boolean requireSignedSnapshots;
        private SnapshotRevisionGuard snapshotRevisionGuard;
        private TrackingHandler trackingHandler;
        private TelemetryConfig telemetry = TelemetryConfig.DEFAULT;

        public Builder endpoint(String value) { endpoint = value; return this; }
        public Builder project(String value) { project = value; return this; }
        public Builder environment(String value) { environment = value; return this; }
        public Builder clientToken(String value) { clientToken = value; return this; }
        public Builder apiKey(String value) { apiKey = value; return this; }
        public Builder tokenSource(TokenSource value) { tokenSource = value; return this; }
        public Builder mode(Mode value) { mode = value; return this; }
        public Builder httpClient(HttpClient value) { httpClient = value; return this; }
        public Builder logger(Logger value) { logger = value; return this; }
        public Builder refreshInterval(Duration value) { refreshInterval = value; return this; }
        public Builder timeout(Duration value) { timeout = value; return this; }
        public Builder maxStale(Duration value) { maxStale = value; return this; }
        public Builder maxPayloadBytes(long value) { maxPayloadBytes = value; return this; }
        public Builder maxSseEventBytes(int value) { maxSseEventBytes = value; return this; }
        public Builder retryInitial(Duration value) { retryInitial = value; return this; }
        public Builder retryMax(Duration value) { retryMax = value; return this; }
        public Builder jitterRatio(double value) { jitterRatio = value; return this; }
        public Builder cacheDir(Path value) { cacheDir = value; return this; }
        public Builder initialSnapshot(Snapshot value) { initialSnapshot = value; return this; }
        public Builder disableSse(boolean value) { disableSse = value; return this; }
        public Builder disableRemoteHealthCheck(boolean value) { disableRemoteHealthCheck = value; return this; }
        /** @deprecated SDK 1.x accepts checksum-only delivery. Signing is disabled. */
        @Deprecated(since = "1.0.0")
        public Builder trustedSigningKeys(Map<String, PublicKey> value) {
            trustedSigningKeys = value == null ? Map.of() : value;
            return this;
        }
        /** @deprecated SDK 1.x accepts checksum-only delivery. Signing is disabled. */
        @Deprecated(since = "1.0.0")
        public Builder requireSignedSnapshots(boolean value) { requireSignedSnapshots = value; return this; }
        public Builder snapshotRevisionGuard(SnapshotRevisionGuard value) { snapshotRevisionGuard = value; return this; }
        public Builder trackingHandler(TrackingHandler value) { trackingHandler = value; return this; }
        public Builder telemetry(TelemetryConfig value) { telemetry = value; return this; }
        public GFeatureConfig build() { return new GFeatureConfig(this); }
    }
}
