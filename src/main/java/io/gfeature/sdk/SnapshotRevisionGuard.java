package io.gfeature.sdk;

/**
 * Application-owned durable snapshot guard.
 *
 * <p>The implementation must atomically accept and persist a higher revision,
 * idempotently accept the same revision and fingerprint, and reject a lower
 * revision or a different fingerprint at the same revision. The application
 * callback must return within its own bounded operational deadline.</p>
 */
@FunctionalInterface
public interface SnapshotRevisionGuard {
    void checkAndAdvance(SnapshotCheckpoint checkpoint) throws Exception;
}
