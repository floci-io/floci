package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.ScheduledActionTarget;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

/**
 * Decides whether the IAM role of a scheduled action may pause or resume its cluster. The role has to
 * trust the scheduler principal, and its identity policies, boundary and SCPs have to allow the action
 * of the operation the target runs on the cluster, both as botocore documents the scheduled action
 * ({@link IamAuthorizedActions#scheduledActionTarget}): {@code scheduler.redshift.amazonaws.com}, and
 * {@code redshift:PauseCluster} for a {@code PauseCluster} target. Only active with IAM enforcement on,
 * as for every other API call. The action and the cluster resource come from the same generated tables
 * a direct request to the operation is checked with.
 */
@ApplicationScoped
public class RedshiftScheduledActionAuthorizer {

    /** The namespace of Amazon Redshift, whose scheduled action this decides. */
    private static final String SERVICE = "redshift";
    private static final ScheduledActionTarget SCHEDULED = IamAuthorizedActions.scheduledActionTarget(SERVICE);

    private final ServiceRoleAuthorizer authorizer;
    private final RegionResolver regionResolver;

    @Inject
    public RedshiftScheduledActionAuthorizer(ServiceRoleAuthorizer authorizer, RegionResolver regionResolver) {
        this.authorizer = authorizer;
        this.regionResolver = regionResolver;
    }

    /**
     * Returns why {@code roleArn} may not run the operation of the target member {@code target},
     * {@code PauseCluster} or {@code ResumeCluster}, on the cluster {@code clusterIdentifier} of {@code region}, or
     * nothing when it may. A target botocore does not document a scheduled action running is refused rather than
     * checked on nothing.
     */
    public Optional<String> refusal(String roleArn, String accountId, String region, String target,
                                    String clusterIdentifier) {
        if (!SCHEDULED.targets().containsKey(target)) {
            return Optional.of("The scheduled action's target " + target + " runs no operation a scheduled action "
                    + "runs.");
        }
        String operation = SCHEDULED.operation(target);
        String namedAs = SERVICE + ":" + operation;
        String action = IamAuthorizedActions.actionFor(SERVICE, operation);
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("ClusterIdentifier", clusterIdentifier);
        List<Permission> permissions = RequestResources.ofBody(namedAs, request,
                regionResolver.partitionForRegion(region), region, accountId, null).stream()
                .map(resource -> new Permission(action, resource))
                .toList();
        if (permissions.isEmpty()) {
            return Optional.of("The scheduled action's target names no cluster to run " + action + " on.");
        }
        return authorizer.refusal(roleArn, accountId, SCHEDULED.principal(), null, permissions);
    }
}
