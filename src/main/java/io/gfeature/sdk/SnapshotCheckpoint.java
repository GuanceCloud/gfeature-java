package io.gfeature.sdk;

/** Durable high-water mark passed to an application-owned revision guard. */
public record SnapshotCheckpoint(
        String project,
        String environment,
        long revision,
        String fingerprint) {

    static SnapshotCheckpoint from(Snapshot snapshot) {
        return new SnapshotCheckpoint(
                snapshot.project(), snapshot.environment(), snapshot.revision(), Integrity.fingerprint(snapshot));
    }
}
