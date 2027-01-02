package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Optional;

/**
 * What the role in a rule target's RoleArn is checked for beside its trust: what the EventBridge user guide's page on
 * the roles EventBridge assumes says it needs
 * (https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-events-iam-roles.html), as the generated table gives it
 * ({@link IamAuthorizedActions.RuleTargets#roleActions}). Each need is decided as the same request signed by the role
 * would be, by the role's policies and the resource's own policy, which the guide asks of a bus of another account:
 * "When the target event bus is in another account, the target bus's resource-based policy must allow the sender
 * account." With IAM enforcement off, nothing is refused.
 */
@ApplicationScoped
public class RuleTargetRoles {

    private final EmulatorConfig config;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final PassedRoleLookups passedRoles;

    @Inject
    public RuleTargetRoles(EmulatorConfig config, RoleResourceAccessAuthorizer roleAccess,
                           PassedRoleLookups passedRoles) {
        this.config = config;
        this.roleAccess = roleAccess;
        this.passedRoles = passedRoles;
    }

    /**
     * Why {@code roleArn} may not act on the target {@code targetArn} in {@code region} as the guide says a target of
     * its type needs ("Action: kinesis:PutRecord"), or nothing when it may: for a delivery that does not decide the
     * request it sends ({@link #sentRefusal}).
     */
    public Optional<String> targetRefusal(String roleArn, String targetArn, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        for (String action : IamAuthorizedActions.ruleTargets().actionsOn(targetArn)) {
            Optional<String> refusal = roleAccess.resourceRefusal(roleArn, action, targetArn, region);
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }

    /**
     * Why {@code roleArn} may not send {@code request}, the body of the request a delivery to {@code targetArn} makes
     * as the role (a PutEvents onto a bus, a RunTask in a cluster), in the Region given and in {@code accountId}, the
     * account the delivery acts on the target in, or nothing when it may. It is decided as the same request made
     * directly would be, with the keys it carries and the roles it passes, for each request the guide gives the role
     * of a target of its type ({@link IamAuthorizedActions.RuleTargets#neededFor}): a PutEvents the bus's own policy
     * and the event's source decide, a RunTask on the task definition, in the cluster its {@code ecs:cluster} key
     * holds. A request the request condition key table gives the keys of a forwarded event
     * ({@link IamConditionContextResolver#forwardsEvent}), the PutEvents, takes them too
     * ({@link RoleResourceAccessAuthorizer#forwardedEventRefusal}): {@code events:eventBusInvocation} is {@code true},
     * and the event's source and detail type are its {@code events:SystemMetadata/AwsSource} and
     * {@code events:SystemMetadata/AwsDetailType}.
     */
    public Optional<String> sentRefusal(String roleArn, String targetArn, JsonNode request, String region,
                                        String accountId) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        String partition = AwsArnUtils.parse(targetArn).partition();
        for (IamAuthorizedActions.TargetRoleAction needed : IamAuthorizedActions.ruleTargets().neededFor(targetArn)) {
            if (needed.call() == null) {
                throw new IllegalStateException("The IAM table gives a rule target's role " + needed.action()
                        + " for " + targetArn + ", which authorizes no request of its name");
            }
            // A request onto a bus delivers the event the rule forwards, which takes the keys of a forwarded event.
            SentRequest sent = SentRequest.json(request);
            Optional<String> refusal = IamConditionContextResolver.forwardsEvent(needed.call())
                    ? roleAccess.forwardedEventRefusal(roleArn, needed.call(), Map.of(needed.call(), sent), partition,
                            region, accountId, passedRoles)
                    : roleAccess.requestRefusal(roleArn, needed.call(), sent, partition, region, accountId,
                            passedRoles);
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }
}
