package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/** Why and when an instance refresh began to roll back, and how far it had come by then. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record InstanceRefreshRollback(String reason, Instant startTime, Integer percentageComplete,
                                      Integer instancesToUpdate) {
}
