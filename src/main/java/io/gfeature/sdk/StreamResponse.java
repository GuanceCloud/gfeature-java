package io.gfeature.sdk;

import java.io.InputStream;
import java.net.http.HttpHeaders;

record StreamResponse(int status, HttpHeaders headers, InputStream body) implements AutoCloseable {
    @Override
    public void close() throws java.io.IOException {
        body.close();
    }
}
