package io.gfeature.sdk;

/** Extended runtime status exposed through diagnostics. */
public enum ProviderStatus {
    NOT_READY,
    READY,
    STALE,
    STOPPING
}
