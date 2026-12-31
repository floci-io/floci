package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** What a LaunchInstances request asks for, without the client token it is made under. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record InstanceLaunchRequest(String autoScalingGroupName, int requestedCapacity, List<String> availabilityZones,
                                    List<String> availabilityZoneIds, List<String> subnetIds, String retryStrategy) {
}
