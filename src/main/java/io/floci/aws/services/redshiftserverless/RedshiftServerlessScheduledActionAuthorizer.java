package io.floci.aws.services.redshiftserverless;

import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.ScheduledActionTarget;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Decides whether the execution role of a scheduled action may take its snapshot. The role has to
 * trust the scheduler principal and its identity policies, boundary and SCPs have to allow the action
 * of the operation the target runs on the target, both as botocore documents the scheduled action
 * ({@link IamAuthorizedActions#scheduledActionTarget}): {@code scheduler.redshift.amazonaws.com} and
 * {@code redshift-serverless:CreateSnapshot}. Only active with IAM enforcement on, as for every other
 * API call. A role of another account is refused, because the snapshot would otherwise be taken on
 * the strength of a role the action's account does not own.
 */
@ApplicationScoped
public class RedshiftServerlessScheduledActionAuthorizer {

    /** The namespace of Redshift Serverless, whose scheduled action this decides. */
    private static final String SERVICE = "redshift-serverless";
    private static final ScheduledActionTarget SCHEDULED = IamAuthorizedActions.scheduledActionTarget(SERVICE);
    /** The action of the one operation botocore gives a scheduled action's target. */
    static final String TARGET_ACTION = IamAuthorizedActions.actionFor(SERVICE, SCHEDULED.operation());

    private final ServiceRoleAuthorizer authorizer;

    @Inject
    public RedshiftServerlessScheduledActionAuthorizer(ServiceRoleAuthorizer authorizer) {
        this.authorizer = authorizer;
    }

    /**
     * Returns why {@code roleArn} may not create a snapshot of {@code targetArn}, or nothing when it may.
     *
     * @param accountId the account that owns the action
     */
    public Optional<String> refusal(String roleArn, String accountId, String targetArn) {
        return authorizer.refusal(roleArn, accountId, SCHEDULED.principal(), null,
                List.of(new Permission(TARGET_ACTION, targetArn)));
    }
}
