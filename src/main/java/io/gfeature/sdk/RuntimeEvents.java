package io.gfeature.sdk;

import java.util.List;

interface RuntimeEvents {
    void stale(String message);
    void ready(long revision);
    void changed(List<String> flags, long revision);
    void error(String message);
}
