package io.floci.aws.services.route53.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** The CIDR collection and location an IP-based record set answers for. */
@RegisterForReflection
public record CidrRoutingConfig(String collectionId, String locationName) {

    /** The location of the record set that answers when no other location holds the client. */
    public static final String DEFAULT_LOCATION = "*";
}
