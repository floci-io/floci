package io.floci.aws.services.rum.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

/** An event an app monitor collected, in the form {@code GetAppMonitorData} returns it. */
@RegisterForReflection
public record RumEvent(String monitorId, long timestampMillis, JsonNode event) {
}
