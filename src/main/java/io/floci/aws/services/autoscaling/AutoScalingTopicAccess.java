package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Whether Auto Scaling may publish to a topic. It publishes as the group's service-linked role, whose policy allows
 * the action the generated table gives ({@code sns:Publish}), so a topic of another account needs a policy that lets
 * that role in. Everything is allowed while IAM enforcement is off.
 */
@ApplicationScoped
public class AutoScalingTopicAccess {

    private static final String PRINCIPAL = ServicePrincipals.of("autoscaling");
    /** The action the service-linked role publishes a group's notifications with, as the generated table gives it. */
    private static final String PUBLISH = IamAuthorizedActions.serviceRoleNotification(PRINCIPAL)
            .orElseThrow(() -> new IllegalStateException("The generated table gives " + PRINCIPAL
                    + " no action its service-linked role publishes notifications with"))
            .action();

    private final EmulatorConfig config;
    private final IamService iam;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public AutoScalingTopicAccess(EmulatorConfig config, IamService iam, RoleResourceAccessAuthorizer roleAccess) {
        this.config = config;
        this.iam = iam;
        this.roleAccess = roleAccess;
    }

    /**
     * Decides for the account of the current request.
     *
     * @param serviceLinkedRoleArn the role the group names, or null for the account's default one, which Auto Scaling
     *                             creates when it is missing
     */
    boolean mayPublish(String serviceLinkedRoleArn, String topicArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        String roleArn = serviceLinkedRoleArn != null ? serviceLinkedRoleArn
                : iam.ensureServiceLinkedRole(PRINCIPAL, null, null).getArn();
        return roleAccess.resourceRefusal(roleArn, PUBLISH, topicArn,
                AwsArnUtils.parse(topicArn).region()).isEmpty();
    }
}
