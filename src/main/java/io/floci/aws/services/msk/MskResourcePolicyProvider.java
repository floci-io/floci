package io.floci.aws.services.msk;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.msk.model.MskClusterPolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

/**
 * Supplies a cluster's policy, as PutClusterPolicy kept it, to IAM policy evaluation, with the account that owns the
 * cluster, the one in its ARN, and read in that account whatever the caller's. Only a cluster takes a policy (MSK
 * developer guide, "Amazon MSK resource-based policies"), so an ARN naming no cluster Floci holds, a configuration's or
 * a create's with its name open, gets nothing from here; a cluster with no policy is still its account's. A topic or a
 * consumer group of a cluster, which the AMP user guide has the cluster's policy grant actions on, gets the cluster's
 * policy, as attached to the cluster ({@link IamAuthorizedActions#exporterNamedResource}), a group whose ID holds a
 * {@code *} too.
 */
@ApplicationScoped
public class MskResourcePolicyProvider implements ResourcePolicyProvider {

    private final MskService clusters;
    private final ObjectMapper objectMapper;

    @Inject
    public MskResourcePolicyProvider(MskService clusters, ObjectMapper objectMapper) {
        this.clusters = clusters;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "kafka");
        if (parsed.isEmpty()) {
            return List.of();
        }
        // A group's ID may hold a *, as its name in the group's ARN does; a cluster pattern names no cluster.
        String clusterArn = IamAuthorizedActions.exporterNamedResource(resourceArn).orElse(resourceArn);
        if (clusterArn.contains("*") || clusters.getClusterForAccount(parsed.get().accountId(), clusterArn).isEmpty()) {
            return List.of();
        }
        String policy = clusters.clusterPolicyForAccount(parsed.get().accountId(), clusterArn)
                .map(MskClusterPolicy::getPolicy).orElse(null);
        return ResourcePolicyProvider.attached(objectMapper, clusterArn, policy);
    }
}
