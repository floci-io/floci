package io.floci.aws.services.ec2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A Site-to-Site VPN customer gateway: what AWS knows about the device at the customer's end of a VPN
 * connection. Exactly one of {@code bgpAsn} and {@code bgpAsnExtended} is set.
 */
@RegisterForReflection
public record CustomerGateway(
        String customerGatewayId,
        String type,
        String ipAddress,
        Integer bgpAsn,
        Long bgpAsnExtended,
        String certificateArn,
        String deviceName) {
}
