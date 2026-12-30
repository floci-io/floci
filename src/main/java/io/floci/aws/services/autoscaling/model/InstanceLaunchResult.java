package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/** The answer of a LaunchInstances request, kept so a repeat of its client token gets it again. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record InstanceLaunchResult(InstanceLaunchRequest request, Instant requestedAt, List<Launched> instances,
                                   List<Failed> errors) {

    /** A request that is being carried out and has no answer yet. */
    public static InstanceLaunchResult started(InstanceLaunchRequest request, Instant requestedAt) {
        return new InstanceLaunchResult(request, requestedAt, null, null);
    }

    public boolean answered() {
        return instances != null;
    }

    /** Where instances were placed, or were meant to be, and what they are. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Placed(String instanceType, String marketType, String subnetId, String availabilityZone,
                         String availabilityZoneId) {
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Launched(Placed placed, List<String> instanceIds) {
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Failed(Placed placed, String errorCode, String errorMessage) {
    }
}
