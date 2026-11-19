package io.gfeature.sdk;

/** Origin of the currently active local snapshot. */
public enum SnapshotSource {
    NONE(""),
    INITIAL("initial"),
    CACHE("cache"),
    ENDPOINT("endpoint");

    private final String value;

    SnapshotSource(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
