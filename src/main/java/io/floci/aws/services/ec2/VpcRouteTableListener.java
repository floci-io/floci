package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.RouteTable;

/**
 * Listener notified when route tables are updated in EC2 (e.g. routes created, replaced,
 * deleted, or associated).
 */
public interface VpcRouteTableListener {
    void onRouteTableUpdated(String region, RouteTable routeTable);

    /**
     * A target the VPC's routes may go through changed, with no route table changing: an instance came up, went or
     * moved to a new address, or a network interface was attached or detached. EC2 instances learn it through
     * {@link Ec2InstanceRoutes}; this tells the rest.
     */
    default void onVpcTargetsChanged(String accountId, String region, String vpcId) {
    }
}
