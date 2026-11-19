package io.gfeature.sdk;

/** Provider evaluation mode. */
public enum Mode {
    LOCAL_SNAPSHOT("local_snapshot"),
    REMOTE_OFREP("remote_ofrep");

    private final String wireValue;

    Mode(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static Mode parse(String value) {
        for (Mode mode : values()) {
            if (mode.wireValue.equals(value)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("unsupported provider mode " + value);
    }
}
