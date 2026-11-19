package io.gfeature.sdk;

import java.util.Map;

/** Provider-neutral tracking payload delivered to an application-owned handler. */
public record TrackingEvent(
        String name,
        String targetingKey,
        Map<String, Object> context,
        double value,
        Map<String, Object> attributes) {}
