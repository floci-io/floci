package io.floci.aws.services.efs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/** An endpoint of a mount session, with the token a client presents to it. */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@RegisterForReflection
public record MountSessionEndpoint(String availabilityZoneId, String ipv4Address, String ipv6Address, int port,
                                   String mountToken, long issuedAt) {
}
