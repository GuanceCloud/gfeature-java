package io.gfeature.sdk;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

final class UriPaths {
    private UriPaths() {}

    static URI append(URI base, String path) {
        return URI.create(base.toString() + path);
    }

    static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
