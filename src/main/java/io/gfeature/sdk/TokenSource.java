package io.gfeature.sdk;

/** Supplies a fresh client token for every outbound request. */
@FunctionalInterface
public interface TokenSource {
    String token() throws Exception;
}
