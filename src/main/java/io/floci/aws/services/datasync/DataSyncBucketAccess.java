package io.floci.aws.services.datasync;

import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Decides what DataSync may do in a bucket as the role its location names: the role trusts DataSync for the task, and
 * the S3 operation's action on the bucket or object is allowed to the role. Every role is allowed with IAM enforcement
 * off.
 */
@ApplicationScoped
public class DataSyncBucketAccess {

    private static final String DATASYNC_PRINCIPAL = ServicePrincipals.of("datasync");

    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public DataSyncBucketAccess(ServiceRoleAuthorizer serviceRoles, RoleResourceAccessAuthorizer roleAccess) {
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
    }

    /** Why the role may not be used for the task {@code taskArn} at all, or nothing when it may. */
    Optional<String> roleRefusal(String roleArn, String accountId, String taskArn) {
        return serviceRoles.refusal(roleArn, accountId, DATASYNC_PRINCIPAL, taskArn, List.of());
    }

    /** Why the role may not make the S3 {@code operation} on {@code resourceArn}, or nothing when it may. */
    Optional<String> refusal(String roleArn, String operation, String resourceArn, String region) {
        if (!serviceRoles.enforces()) {
            return Optional.empty();
        }
        return roleAccess.resourceRefusal(roleArn, IamAuthorizedActions.actionFor("s3", operation), resourceArn,
                region);
    }
}
