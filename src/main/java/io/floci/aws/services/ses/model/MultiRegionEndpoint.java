package io.floci.aws.services.ses.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * A multi-region endpoint (global endpoint), created in {@code primaryRegion}. SES shares the sends that name its
 * {@code endpointId} between the two Regions, and Floci runs them all in the primary one.
 */
@RegisterForReflection
public record MultiRegionEndpoint(String endpointName,
                                  String endpointId,
                                  String primaryRegion,
                                  String secondaryRegion,
                                  Instant createdTimestamp,
                                  List<Tag> tags) {

    public MultiRegionEndpoint {
        tags = tags == null ? List.of() : List.copyOf(tags);
    }

    public MultiRegionEndpoint withTags(List<Tag> newTags) {
        return new MultiRegionEndpoint(endpointName, endpointId, primaryRegion, secondaryRegion, createdTimestamp,
                newTags);
    }

    /** The Regions in the order SES lists them, the secondary first. */
    public List<String> regions() {
        return List.of(secondaryRegion, primaryRegion);
    }
}
