package io.floci.aws.services.scheduler.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;
import java.util.TreeMap;

/** EventBridge Scheduler {@code Target.EventBridgePutRawEventsParameters}. */
@RegisterForReflection
public record EventBridgePutRawEventsParameters(Map<String, String> metadata) {

    public EventBridgePutRawEventsParameters {
        metadata = metadata == null ? Map.of() : new TreeMap<>(metadata);
    }
}
