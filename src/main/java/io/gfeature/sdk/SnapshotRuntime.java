package io.gfeature.sdk;

import io.opentelemetry.context.Scope;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

final class SnapshotRuntime {
    private static final Pattern WEAK_ENTITY_TAG = Pattern.compile("W/\"[!\\x23-\\x7e\\x80-\\xff]*\"");

    private static String tagForWeakComparison(String tag) {
        return WEAK_ENTITY_TAG.matcher(tag).matches() ? tag.substring(2) : tag;
    }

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
    private boolean empty;
    private long emptyRevision;
    private volatile CacheStore.Barrier cacheBarrier = CacheStore.OPEN;
    private long deliveryGeneration;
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
            initial.verifyIntegrity(trustedKeys, config.requireSignedSnapshots());
            verifyScope(initial);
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
            refreshLock.lock();
            try {
                synchronizeCacheBarrier();
                Snapshot initial = currentSnapshot();
                if (initial != null) guardSnapshot(initial);
                loadCache();
            } finally {
                refreshLock.unlock();
            }
            if (config.endpoint() != null) {
                try {
                    refresh(false);
                } catch (RuntimeException error) {
                    if (!hasUsableView()) {
                        throw new IllegalStateException("initial snapshot refresh failed: " + error.getMessage(), error);
                    }
                }
            }
            if (!hasUsableView()) throw new IllegalStateException("no valid snapshot is available");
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
            } catch (RuntimeException error) {
                if (!(error instanceof CacheStore.BarrierChanged)) markRefreshFailure(error, emitEvents);
                throw error;
            } finally {
                refreshLock.unlock();
            }
        } catch (RuntimeException error) {
            failure = error;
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

    Resolution evaluate(String flagKey, Object defaultValue, Map<String, Object> context, Resolution failure) {
        if (!readyForEvaluation()) {
            return Resolution.error(defaultValue, "PROVIDER_NOT_READY", "provider is not initialized");
        }
        Snapshot current;
        Instant loaded;
        Instant refreshed;
        boolean isStale;
        boolean isEmpty;
        CacheStore.Barrier expected;
        synchronized (stateLock) {
            current = snapshot;
            loaded = loadedAt;
            refreshed = lastRefresh;
            isStale = stale;
            isEmpty = empty;
            expected = cacheBarrier;
        }
        try {
            CacheStore.Barrier durable = cache.barrier();
            if (!expected.equals(durable) && config.cacheDir() != null) {
                if (durable.mode() == CacheStore.Mode.EMPTY
                        && (current == null || durable.emptyRevision() > current.revision())) {
                    return Resolution.error(defaultValue, "FLAG_NOT_FOUND", "published snapshot view is empty");
                }
                return Resolution.error(defaultValue, "PROVIDER_NOT_READY", "snapshot cache was invalidated");
            }
        } catch (RuntimeException error) {
            return Resolution.error(defaultValue, "PROVIDER_NOT_READY", "snapshot cache state is unavailable");
        }
        if (isEmpty) return Resolution.error(defaultValue, "FLAG_NOT_FOUND", "published snapshot view is empty");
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
        Resolution resolution = failure != null ? failure : current.evaluateAt(flagKey, defaultValue, context, now);
        if (resolution.errorCode().isEmpty()) resolution.bindSnapshot(current);
        else current.annotateFallback(flagKey, resolution);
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
            else if (initialized && (snapshot != null || empty || config.mode() == Mode.REMOTE_OFREP)) {
                status = ProviderStatus.READY;
            }
            return new Diagnostics(
                    status, config.mode(), config.project(), config.environment(),
                    snapshot == null ? (empty ? emptyRevision : 0) : snapshot.revision(), snapshot == null ? "" : snapshot.etag(),
                    source, loadedAt, lastRefresh, lastError, lastErrorAt, lastErrorOperation,
                    sseConnected, lastSseEvent);
        }
    }

    void updateTrustedSigningKeys(Map<String, PublicKey> keys) {
        if (closed) throw new IllegalStateException("provider is shut down");
        throw new UnsupportedOperationException("snapshot signing is disabled");
    }

    private void fetchSnapshot(boolean emitEvents) {
        synchronizeCacheBarrier();
        CacheStore.Barrier requestBarrier = cacheBarrier;
        long requestGeneration = deliveryGeneration;
        Snapshot current = currentSnapshot();
        Map<String, String> headers = current != null && !current.etag().isEmpty()
                ? Map.of("If-None-Match", current.etag()) : Map.of();
        URI uri = !config.clientToken().isEmpty() ? UriPaths.append(config.endpoint(), "/snapshot")
                : UriPaths.append(config.endpoint(), "/api/v1/runtime/projects/"
                + UriPaths.segment(config.project()) + "/environments/"
                + UriPaths.segment(config.environment()) + "/snapshot");
        HttpResponseData response = transport.snapshot(uri, headers);
        if (closed) throw new IllegalStateException("provider is shut down");
        requireCurrentRequest(requestBarrier, requestGeneration);
        String responseETag = response.headers().firstValue("ETag").orElse("");
        if (response.status() == 304) {
            if (headers.isEmpty() || (!responseETag.isEmpty() && !tagForWeakComparison(responseETag).equals(tagForWeakComparison(current.etag())))) {
                throw new IllegalStateException("snapshot endpoint returned 304 without a matching conditional request");
            }
            deliveryGeneration++;
            markRefreshSuccess(current.revision(), emitEvents);
            return;
        }
        if (response.status() != 200) {
            long emptyViewRevision = emptyViewRevision(response);
            if (emptyViewRevision > 0) {
                applyEmptyView(current, emptyViewRevision, emitEvents);
                return;
            }
            IllegalStateException failure = new IllegalStateException("snapshot endpoint returned HTTP " + response.status());
            if (response.status() < 500 && response.status() != 408 && response.status() != 429) {
                blockSnapshot(failure);
            }
            throw failure;
        }
        Snapshot candidate = Snapshot.fromJson(response.body());
        if (!responseETag.isEmpty() && !tagForWeakComparison(responseETag).equals(tagForWeakComparison(candidate.etag()))) {
            throw new IllegalStateException("snapshot response ETag does not match the snapshot document");
        }
        if (candidate.revision() <= emptyRevision) {
            throw new IllegalStateException("snapshot is at or below the confirmed empty-view revision");
        }
        Map<String, PublicKey> keys;
        synchronized (stateLock) { keys = trustedKeys; }
        candidate.verifyDeliveredIntegrity(keys, config.requireSignedSnapshots());
        verifyScope(candidate);
        if (current != null && candidate.revision() < current.revision()) {
            throw new IllegalStateException(
                    "snapshot revision regressed from " + current.revision() + " to " + candidate.revision());
        }
        if (current != null && candidate.revision() == current.revision()
                && !RevisionUtils.sameRevision(current, candidate)) {
            throw new IllegalStateException("snapshot revision " + candidate.revision() + " changed immutable content");
        }
        guardSnapshot(candidate);
        requireCurrentRequest(requestBarrier, requestGeneration);
        synchronized (stateLock) {
            if (keys != trustedKeys) {
                keys = trustedKeys;
                candidate.verifyDeliveredIntegrity(keys, config.requireSignedSnapshots());
            }
        }
        try {
            cacheBarrier = cache.save(candidate, keys, requestBarrier);
        } catch (CacheStore.BarrierChanged error) {
            synchronizeCacheBarrier();
            throw error;
        } catch (RuntimeException error) {
            logger.log(Level.WARNING, "gfeature cache write failed", error);
        }
        Snapshot previous;
        boolean wasStale;
        boolean wasEmpty;
        deliveryGeneration++;
        synchronized (stateLock) {
            previous = snapshot;
            wasStale = stale || snapshot == null;
            wasEmpty = empty;
            snapshot = candidate;
            empty = false;
            loadedAt = Instant.now();
            lastRefresh = loadedAt;
            stale = false;
            source = SnapshotSource.ENDPOINT;
            clearErrorLocked("refresh");
        }
        if (emitEvents && wasStale) events.ready(candidate.revision());
        if (emitEvents && previous != null && previous.revision() != candidate.revision()) {
            events.changed(RevisionUtils.changedFlags(previous, candidate), candidate.revision());
        } else if (emitEvents && wasEmpty) {
            events.changed(sortedFlagKeys(candidate), candidate.revision());
        }
    }

    private static long emptyViewRevision(HttpResponseData response) {
        if (response.status() != 404 || response.body().length > 4096) return 0;
        try {
            var body = JsonSupport.parseObject(response.body());
            var revision = body.path("metadata").path("revision");
            if ("VIEW_EMPTY".equals(body.path("errorCode").textValue()) && revision.isIntegralNumber()
                    && revision.asLong() >= 1 && revision.asLong() <= SnapshotValidator.MAX_SAFE_INTEGER) {
                return revision.asLong();
            }
        } catch (IllegalArgumentException ignored) {
            // A malformed response remains an ordinary permanent 404.
        }
        return 0;
    }

    private void applyEmptyView(Snapshot current, long revision, boolean emitEvents) {
        if (revision < emptyRevision || (current != null && revision <= current.revision())) {
            throw new IllegalStateException("empty view revision is older than or conflicts with an applied snapshot");
        }
        boolean recover;
        deliveryGeneration++;
        synchronized (stateLock) {
            recover = stale || (snapshot == null && !empty);
            clearSnapshotLocked();
            emptyRevision = revision;
        }
        if (cacheBarrier.mode() != CacheStore.Mode.EMPTY || revision != cacheBarrier.emptyRevision()) {
            try {
                cacheBarrier = cache.invalidate(cacheBarrier, CacheStore.Mode.EMPTY, revision, trustedKeys);
            } catch (CacheStore.BarrierChanged error) {
                synchronizeCacheBarrier();
                throw error;
            }
        }
        synchronized (stateLock) {
            empty = true;
            lastRefresh = Instant.now();
            source = SnapshotSource.ENDPOINT;
            clearErrorLocked("refresh");
        }
        if (emitEvents && recover) events.ready(revision);
        if (emitEvents && current != null) {
            events.changed(sortedFlagKeys(current), revision);
        }
    }

    private static List<String> sortedFlagKeys(Snapshot value) {
        var keys = new ArrayList<String>();
        value.root().path("flags").fieldNames().forEachRemaining(keys::add);
        keys.sort(String::compareTo);
        return keys;
    }

    private void blockSnapshot(RuntimeException failure) {
        deliveryGeneration++;
        synchronized (stateLock) { clearSnapshotLocked(); }
        if (cacheBarrier.mode() == CacheStore.Mode.BLOCKED) return;
        try {
            cacheBarrier = cache.invalidate(cacheBarrier, CacheStore.Mode.BLOCKED, 0, trustedKeys);
        } catch (RuntimeException error) {
            failure.addSuppressed(error);
        }
    }

    private void requireCurrentRequest(CacheStore.Barrier barrier, long generation) {
        synchronizeCacheBarrier();
        if (generation != deliveryGeneration || !barrier.equals(cacheBarrier)) {
            throw new CacheStore.BarrierChanged();
        }
    }

    long streamGeneration() {
        refreshLock.lock();
        try { return deliveryGeneration; }
        finally { refreshLock.unlock(); }
    }

    void rejectStreamAuthorization(long generation, int status) {
        refreshLock.lock();
        try {
            if (closed) return;
            synchronizeCacheBarrier();
            if (generation != deliveryGeneration) return;
            var failure = new IllegalStateException("SSE endpoint returned HTTP " + status);
            blockSnapshot(failure);
            markRefreshFailure(failure, true);
        } finally {
            refreshLock.unlock();
        }
        if (!closed) refresh();
    }

    private void synchronizeCacheBarrier() {
        if (config.cacheDir() == null) return;
        CacheStore.Barrier next;
        try {
            next = cache.barrier();
            if (next.emptyRevision() < cacheBarrier.emptyRevision()
                    || (!cacheBarrier.generation().isEmpty() && next.generation().isEmpty())) {
                throw new IllegalStateException("snapshot cache invalidation disappeared");
            }
        } catch (RuntimeException error) {
            synchronized (stateLock) { clearSnapshotLocked(); }
            throw error;
        }
        if (next.equals(cacheBarrier)) return;
        deliveryGeneration++;
        synchronized (stateLock) {
            cacheBarrier = next;
            clearSnapshotLocked();
            empty = next.mode() == CacheStore.Mode.EMPTY && next.emptyRevision() >= emptyRevision;
            emptyRevision = Math.max(emptyRevision, next.emptyRevision());
            if (empty) source = SnapshotSource.CACHE;
        }
    }

    private void clearSnapshotLocked() {
        snapshot = null;
        loadedAt = null;
        stale = false;
        empty = false;
        source = SnapshotSource.NONE;
    }

    private boolean hasUsableView() {
        synchronized (stateLock) { return snapshot != null || empty; }
    }

    private void loadCache() {
        refreshLock.lock();
        try {
            CacheStore.Barrier barrier = cacheBarrier;
            long generation = deliveryGeneration;
            CacheStore.Entry entry = cache.load(trustedKeys);
            if (entry == null) return;
            if (currentSnapshot() != null && currentSnapshot().revision() >= entry.snapshot().revision()) return;
            guardSnapshot(entry.snapshot());
            requireCurrentRequest(barrier, generation);
            synchronized (stateLock) {
                if (snapshot != null && snapshot.revision() >= entry.snapshot().revision()) return;
                deliveryGeneration++;
                snapshot = entry.snapshot();
                empty = false;
                loadedAt = entry.modifiedAt();
                source = SnapshotSource.CACHE;
            }
        } catch (RuntimeException error) {
            logger.log(Level.WARNING, "gfeature cache load failed", error);
        } finally {
            refreshLock.unlock();
        }
    }

    private void verifyScope(Snapshot value) {
        if (!config.matchesScope(value)) {
            throw new IllegalArgumentException("snapshot scope mismatch (project " + value.project() + ", environment " + value.environment() + ")");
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
