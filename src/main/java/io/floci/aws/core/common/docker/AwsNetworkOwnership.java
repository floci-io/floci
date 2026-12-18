package io.floci.aws.core.common.docker;

import io.floci.core.docker.NetworkOwnership;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Map;

/**
 * floci-aws's networks for floci-core's network resolver: those with the owner label, and EC2 VPC networks an older
 * floci-aws made, which carry only the label they had before it ({@link ContainerStorageHelper#NETWORK_LABEL_ALIASES}).
 */
@ApplicationScoped
public class AwsNetworkOwnership implements NetworkOwnership {

    @Override
    public boolean madeByEmulator(Map<String, String> labels) {
        return labels != null && (labels.containsKey(ContainerStorageHelper.OWNER_LABEL)
                || ContainerStorageHelper.NETWORK_LABEL_ALIASES.legacyValue(labels,
                        ContainerStorageHelper.OWNER_LABEL) != null);
    }
}
