package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

/**
 * A role a request names for CloudFormation to assume: a stack operation's {@code RoleARN}, "an IAM role that
 * CloudFormation assumes to create the stack", and a Cloud Control request's {@code RoleArn}, whose handlers are
 * CloudFormation's. The role has to trust CloudFormation, which {@link ServiceRoleAuthorizer} decides with IAM
 * enforcement on.
 */
@ApplicationScoped
public class CloudFormationServiceRole {

    private static final Logger LOG = Logger.getLogger(CloudFormationServiceRole.class);
    /** The service that assumes the role, and makes the calls a stack's operation makes for its caller. */
    public static final String SERVICE = "cloudformation";

    private final ServiceRoleAuthorizer serviceRoles;

    @Inject
    public CloudFormationServiceRole(ServiceRoleAuthorizer serviceRoles) {
        this.serviceRoles = serviceRoles;
    }

    /**
     * Why CloudFormation cannot assume {@code roleArn} for a request of {@code accountId}, or empty when it can, when
     * the request names no role, and with IAM enforcement off.
     */
    public Optional<String> refusal(String roleArn, String accountId) {
        if (roleArn == null || roleArn.isBlank()) {
            return Optional.empty();
        }
        return serviceRoles.refusal(roleArn, accountId, ServicePrincipals.of(SERVICE), null, List.of());
    }

    /**
     * Refuses a stack operation naming a role CloudFormation cannot assume, before the operation changes anything, as
     * AWS's emulator answers it and AWS's evaluation suite records for {@code CreateStack} and {@code RollbackStack}
     * ({@link CfnHandlerRefusals#unassumableRole}). A request naming no role passes.
     *
     * @throws AwsException as the emulator's refusal
     */
    public void requireAssumable(String roleArn, String accountId) {
        refusal(roleArn, accountId).ifPresent(reason -> {
            LOG.infov("IAM enforcement DENY: stack operation role {0}: {1}", roleArn, reason);
            throw CfnHandlerRefusals.unassumableRole(roleArn);
        });
    }
}
