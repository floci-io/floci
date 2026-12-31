package io.floci.aws.services.ec2.model;

import java.util.List;

/**
 * One {@code AvailabilityZoneAddresses} entry of a regional NAT gateway request: the Elastic IPs the
 * gateway uses in one Availability Zone, which is named by its name, its id, or both.
 */
public record NatGatewayZoneAddress(String availabilityZone, String availabilityZoneId, List<String> allocationIds) {

    public NatGatewayZoneAddress {
        allocationIds = allocationIds == null ? List.of() : List.copyOf(allocationIds);
    }
}
