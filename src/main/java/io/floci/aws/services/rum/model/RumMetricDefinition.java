package io.floci.aws.services.rum.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

/** A metric an app monitor sends to a destination, {@code definition} holding the members the request gave. */
@RegisterForReflection
public record RumMetricDefinition(String id, JsonNode definition) {
}
