package io.gfeature.sdk;

import java.time.Instant;

/** Credential-free, read-only view of provider runtime state. */
public record Diagnostics(
        ProviderStatus state,
        Mode mode,
        String project,
        String environment,
        long revision,
        String etag,
        SnapshotSource snapshotSource,
        Instant loadedAt,
        Instant lastRefreshAt,
        String lastError,
        Instant lastErrorAt,
        String lastErrorOperation,
        boolean sseConnected,
        Instant lastSseEventAt) {}
