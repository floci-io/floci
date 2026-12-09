package io.floci.aws.services.ec2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A Site-to-Site VPN customer gateway: what AWS knows about the device at the customer's end of a VPN
 * connection. Exactly one of {@code bgpAsn} and {@code bgpAsnExtended} is set. {@code state} is
 * {@code available}, or {@code deleted} once DeleteCustomerGateway has run: AWS keeps describing a deleted
 * gateway by id.
 */
@RegisterForReflection
public record CustomerGateway(
        String customerGatewayId,
        String state,
        String type,
        String ipAddress,
        Integer bgpAsn,
        Long bgpAsnExtended,
        String certificateArn,
        String deviceName) {

    public static final String AVAILABLE = "available";
    public static final String DELETED = "deleted";

    public boolean isDeleted() {
        return DELETED.equals(state);
    }

    public CustomerGateway asDeleted() {
        return new CustomerGateway(customerGatewayId, DELETED, type, ipAddress, bgpAsn, bgpAsnExtended,
                certificateArn, deviceName);
    }
}
