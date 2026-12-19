package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;

/**
 * Told when an instance's network namespace comes up (at launch, when it starts again, after a reboot) and when it
 * goes, for setup a service keeps in the instance's own namespace, which a new namespace doesn't have.
 */
public interface Ec2InstanceNetworkListener {

    /**
     * The instance runs in a new namespace, in its container {@link Instance#getDockerContainerId()}.
     *
     * @param flociHost the address the instance reaches Floci at: Floci's address on the instance's VPC network when
     *     Floci is on it, as the instance's link-local IMDS relay dials, else the Docker host
     */
    void instanceNetworkReady(Instance instance, String flociHost);

    /** The instance stopped, so its namespace and what it held are gone. */
    default void instanceNetworkGone(Instance instance) {
    }
}
