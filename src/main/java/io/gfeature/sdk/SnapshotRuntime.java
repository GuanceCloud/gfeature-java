package io.gfeature.sdk;

import io.opentelemetry.context.Scope;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

final class SnapshotRuntime {
    private final GFeatureConfig config;
    private final TelemetryRuntime telemetry;
    private final RuntimeEvents events;
    private final CacheStore cache;
    private final Object stateLock = new Object();
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final ReentrantLock refreshLock = new ReentrantLock();

    final HttpTransport transport;
    final Logger logger;

    private volatile boolean initialized;
    private volatile boolean stopping;
    private volatile boolean closed;
    private volatile DeliveryWorkers workers;
    private volatile InputStream activeStream;
    private Snapshot snapshot;
    private Instant loadedAt;
    private Instant lastRefresh;
    private SnapshotSource source = SnapshotSource.NONE;
    private boolean stale;
    private String lastError = "";
    private Instant lastErrorAt;
    private String lastErrorOperation = "";
    private boolean sseConnected;
    private Instant lastSseEvent;
    private Instant lastSseConnect;
    private Map<String, PublicKey> trustedKeys;

    SnapshotRuntime(GFeatureConfig config, TelemetryRuntime telemetry, RuntimeEvents events) {
        this.config = config;
        this.telemetry = telemetry;
        this.events = events;
        this.transport = new HttpTransport(config);
        this.cache = new CacheStore(config);
        this.logger = config.logger();
        this.trustedKeys = config.trustedSigningKeys();
        if (config.initialSnapshot() != null) {
            Snapshot initial = config.initialSnapshot();
            verifySnapshot(initial, trustedKeys);
            snapshot = initial;
            loadedAt = Instant.now();
            source = SnapshotSource.INITIAL;
        }
    }

    boolean initialize() {
        lifecycleLock.lock();
        try {
            if (closed) throw new IllegalStateException("provider is shut down");
            if (initialized) return stale();
            stopping = false;
            if (config.mode() == Mode.REMOTE_OFREP) {
                synchronized (stateLock) { lastRefresh = Instant.now(); }
                initialized = true;
                return false;
            }
            Snapshot initial = currentSnapshot();
            if (initial != null) guardSnapshot(initial);
            loadCache();
            if (config.endpoint() != null) {
                try {
                    refresh(false);
                } catch (RuntimeException error) {
                    if (currentSnapshot() == null) {
                        throw new IllegalStateException("initial snapshot refresh failed: " + error.getMessage(), error);
                    }
                }
            }
            if (currentSnapshot() == null) throw new IllegalStateException("no valid snapshot is available");
            synchronized (stateLock) {
                if (lastRefresh == null) lastRefresh = loadedAt == null ? Instant.now() : loadedAt;
                if (config.endpoint() == null && source == SnapshotSource.CACHE) {
                    stale = true;
                    markFailureLocked("refresh", "using cached snapshot without an endpoint");
                }
            }
            initialized = true;
            if (config.endpoint() != null) {
                workers = new DeliveryWorkers(this);
                workers.start();
            }
            return stale();
        } finally {
            lifecycleLock.unlock();
        }
    }

    void shutdown() {
        lifecycleLock.lock();
        try {
            closed = true;
            if (!initialized && workers == null) return;
            stopping = true;
            initialized = false;
            DeliveryWorkers current = workers;
            workers = null;
            if (current != null) current.stop();
            refreshLock.lock();
            try {
                // Wait for caller-owned refresh/trust work to observe closed.
            } finally {
                refreshLock.unlock();
            }
            setSseConnected(false);
            stopping = false;
        } finally {
            lifecycleLock.unlock();
        }
    }

    void refresh() {
        refresh(true);
    }

    void refresh(boolean emitEvents) {
        if (closed) throw new IllegalStateException("provider is shut down");
        if (config.endpoint() == null) throw new IllegalStateException("refresh requires an endpoint");
        Throwable failure = null;
        TelemetryRuntime.Operation operation = telemetry.startOperation("gfeature.snapshot.refresh");
        try (Scope ignored = operation.makeCurrent()) {
            refreshLock.lock();
            try {
                if (closed) throw new IllegalStateException("provider is shut down");
                fetchSnapshot(emitEvents);
            } finally {
                refreshLock.unlock();
            }
        } catch (RuntimeException error) {
            failure = error;
            markRefreshFailure(error, emitEvents);
            throw error;
        } finally {
            operation.finish(failure);
        }
    }

    boolean readyForEvaluation() {
        return initialized && !closed;
    }

    boolean isClosed() {
        return closed;
    }

    Resolution evaluate(String flagKey, Object defaultValue, Map<String, Object> context) {
        if (!readyForEvaluation()) {
            return Resolution.error(defaultValue, "PROVIDER_NOT_READY", "provider is not initialized");
        }
        Snapshot current;
        Instant loaded;
        Instant refreshed;
        boolean isStale;
        synchronized (stateLock) {
            current = snapshot;
            loaded = loadedAt;
            refreshed = lastRefresh;
            isStale = stale;
        }
        if (current == null) {
            return Resolution.error(defaultValue, "PROVIDER_NOT_READY", "provider has no usable snapshot");
        }
        Instant now = Instant.now();
        if (isStale && refreshed != null) {
            Duration age = Duration.between(refreshed, now);
            if (age.isNegative() || age.compareTo(config.maxStale()) > 0) {
                return Resolution.error(defaultValue, "GENERAL", "snapshot exceeded max stale duration");
            }
        }
        Resolution resolution = current.evaluateAt(flagKey, defaultValue, context, now);
        if (isStale && resolution.errorCode().isEmpty()) resolution.reason("STALE");
        if (loaded != null) resolution.metadata().put(
                "gfeature.snapshot_age_ms", Math.max(0, Duration.between(loaded, now).toMillis()));
        return resolution;
    }

    Diagnostics diagnostics() {
        synchronized (stateLock) {
            ProviderStatus status = ProviderStatus.NOT_READY;
            if (stopping) status = ProviderStatus.STOPPING;
            else if (initialized && stale) status = ProviderStatus.STALE;
            else if (initialized) status = ProviderStatus.READY;
            return new Diagnostics(
                    status, config.mode(), config.project(), config.environment(),
                    snapshot == null ? 0 : snapshot.revision(), snapshot == null ? "" : snapshot.etag(),
                    source, loadedAt, lastRefresh, lastError, lastErrorAt, lastErrorOperation,
                    sseConnected, lastSseEvent);
        }
    }

    void updateTrustedSigningKeys(Map<String, PublicKey> keys) {
        if (closed) throw new IllegalStateException("provider is shut down");
        Map<String, PublicKey> candidate = keys == null ? Map.of() : Map.copyOf(keys);
        candidate.forEach((key, value) -> {
            if (key.isBlank() || value == null) throw new IllegalArgumentException("trusted signing key is invalid");
        });
        refreshLock.lock();
        try {
            if (closed) throw new IllegalStateException("provider is shut down");
            Snapshot current = currentSnapshot();
            if (current != null) current.verifyIntegrity(candidate, config.requireSignedSnapshots());
            synchronized (stateLock) { trustedKeys = candidate; }
        } finally {
            refreshLock.unlock();
        }
    }

    private void fetchSnapshot(boolean emitEvents) {
        Snapshot current = currentSnapshot();
        Map<String, String> headers = current != null && !current.etag().isEmpty()
                ? Map.of("If-None-Match", current.etag()) : Map.of();
        URI uri = !config.clientToken().isEmpty() ? UriPaths.append(config.endpoint(), "/snapshot")
                : UriPaths.append(config.endpoint(), "/api/v1/runtime/projects/"
                + UriPaths.segment(config.project()) + "/environments/"
                + UriPaths.segment(config.environment()) + "/snapshot");
        HttpResponseData response = transport.request("GET", uri, null, headers);
        if (closed) throw new IllegalStateException("provider is shut down");
        if (response.status() == 304) {
            if (current == null) throw new IllegalStateException("snapshot endpoint returned 304 without a current snapshot");
            markRefreshSuccess(current.revision(), emitEvents);
            return;
        }
        if (response.status() != 200) {
            throw new IllegalStateException("snapshot endpoint returned HTTP " + response.status());
        }
        Snapshot candidate = Snapshot.fromJson(response.body());
        Map<String, PublicKey> keys;
        synchronized (stateLock) { keys = trustedKeys; }
        verifySnapshot(candidate, keys);
        if (current != null && candidate.revision() < current.revision()) {
            throw new IllegalStateException(
                    "snapshot revision regressed from " + current.revision() + " to " + candidate.revision());
        }
        if (current != null && candidate.revision() == current.revision()
                && !RevisionUtils.sameRevision(current, candidate)) {
            throw new IllegalStateException("snapshot revision " + candidate.revision() + " changed immutable content");
        }
        guardSnapshot(candidate);
        Snapshot previous;
        boolean wasStale;
        synchronized (stateLock) {
            previous = snapshot;
            wasStale = stale;
            snapshot = candidate;
            loadedAt = Instant.now();
            lastRefresh = loadedAt;
            stale = false;
            source = SnapshotSource.ENDPOINT;
            clearErrorLocked("refresh");
        }
        if (emitEvents && wasStale) events.ready(candidate.revision());
        if (emitEvents && previous != null && previous.revision() != candidate.revision()) {
            events.changed(RevisionUtils.changedFlags(previous, candidate), candidate.revision());
        }
        try {
            cache.save(candidate, keys);
        } catch (RuntimeException error) {
            logger.log(Level.WARNING, "gfeature cache write failed", error);
        }
    }

    private void loadCache() {
        refreshLock.lock();
        try {
            CacheStore.Entry entry = cache.load(trustedKeys);
            if (entry == null) return;
            if (currentSnapshot() != null && currentSnapshot().revision() >= entry.snapshot().revision()) return;
            guardSnapshot(entry.snapshot());
            synchronized (stateLock) {
                if (snapshot != null && snapshot.revision() >= entry.snapshot().revision()) return;
                snapshot = entry.snapshot();
                loadedAt = entry.modifiedAt();
                source = SnapshotSource.CACHE;
            }
        } catch (RuntimeException error) {
            logger.log(Level.WARNING, "gfeature cache load failed", error);
        } finally {
            refreshLock.unlock();
        }
    }

    private void verifySnapshot(Snapshot value, Map<String, PublicKey> keys) {
        value.verifyIntegrity(keys, config.requireSignedSnapshots());
        if (!value.project().equals(config.project()) || !value.environment().equals(config.environment())) {
            throw new IllegalArgumentException("snapshot scope is " + value.project() + "/" + value.environment()
                    + ", want " + config.project() + "/" + config.environment());
        }
    }

    private void guardSnapshot(Snapshot value) {
        SnapshotRevisionGuard guard = config.snapshotRevisionGuard();
        if (guard == null) return;
        try {
            guard.checkAndAdvance(SnapshotCheckpoint.from(value));
        } catch (Exception error) {
            throw new IllegalStateException(
                    "snapshot revision guard rejected checkpoint: " + error.getMessage(), error);
        }
    }

    private void markRefreshSuccess(long revision, boolean emitEvents) {
        boolean wasStale;
        synchronized (stateLock) {
            wasStale = stale;
            lastRefresh = Instant.now();
            stale = false;
            source = SnapshotSource.ENDPOINT;
            clearErrorLocked("refresh");
        }
        if (emitEvents && wasStale) events.ready(revision);
    }

    private void markRefreshFailure(RuntimeException error, boolean emitEvents) {
        boolean hadSnapshot;
        boolean wasStale;
        synchronized (stateLock) {
            hadSnapshot = snapshot != null;
            wasStale = stale;
            stale = hadSnapshot;
            markFailureLocked("refresh", error.getMessage());
        }
        logger.log(Level.WARNING, "gfeature snapshot refresh failed", error);
        if (emitEvents && hadSnapshot && !wasStale) events.stale(error.getMessage());
        else if (emitEvents && !hadSnapshot) events.error(error.getMessage());
    }

    void recordError(String operation, Throwable error) {
        synchronized (stateLock) { markFailureLocked(operation, error.getMessage()); }
        logger.log(Level.WARNING, "gfeature operation failed: " + operation, error);
    }

    void clearError(String operation) {
        synchronized (stateLock) { clearErrorLocked(operation); }
    }

    private void markFailureLocked(String operation, String message) {
        lastError = message == null ? "" : message;
        lastErrorAt = Instant.now();
        lastErrorOperation = operation;
    }

    private void clearErrorLocked(String operation) {
        if (lastErrorOperation.equals(operation)) {
            lastError = "";
            lastErrorAt = null;
            lastErrorOperation = "";
        }
    }

    Snapshot currentSnapshot() {
        synchronized (stateLock) { return snapshot; }
    }

    boolean stale() {
        synchronized (stateLock) { return stale; }
    }

    boolean isStopping() { return stopping; }
    GFeatureConfig config() { return config; }
    TelemetryRuntime telemetry() { return telemetry; }

    void setActiveStream(InputStream stream) { activeStream = stream; }

    void closeActiveStream() {
        InputStream stream = activeStream;
        if (stream != null) {
            try { stream.close(); } catch (IOException ignored) {}
        }
    }

    void setSseConnected(boolean connected) {
        synchronized (stateLock) {
            sseConnected = connected;
            if (connected) {
                lastSseConnect = Instant.now();
                clearErrorLocked("sse");
            }
        }
    }

    Instant lastSseConnect() {
        synchronized (stateLock) { return lastSseConnect; }
    }

    void recordSseEvent(String eventType) {
        synchronized (stateLock) { lastSseEvent = Instant.now(); }
        telemetry.recordSseEvent(eventType);
    }
}
