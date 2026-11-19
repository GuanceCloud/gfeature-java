package io.gfeature.sdk;

import java.net.http.HttpHeaders;

record HttpResponseData(int status, HttpHeaders headers, byte[] body) {}
