package io.gfeature.sdk;

/** Handles OpenFeature tracking events without coupling the SDK to an exporter. */
@FunctionalInterface
public interface TrackingHandler {
    void track(TrackingEvent event) throws Exception;
}
