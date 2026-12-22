package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Whether a rule may deliver to a target EventBridge reaches through the target's execution role, under IAM
 * enforcement: the role is one of the rule's account that trusts EventBridge for the rule, and the request EventBridge
 * sends is one the role may make directly, its identity policies, permissions boundary and service control policies
 * deciding it and, for a resource of another account, the resource's own policy too
 * ({@link RoleResourceAccessAuthorizer#requestRefusalAs}). The EventBridge user guide gives the role as the target's
 * {@code RoleArn}, says "This execution role must be in the same account as the event bus", and that "EventBridge now
 * requires all new cross account event bus targets to add IAM roles". A refusal is an {@code AccessDeniedException},
 * which a delivery does not retry. With enforcement off every delivery is allowed, as before.
 */
@ApplicationScoped
public class EventBridgeTargetAccess {

    private static final Logger LOG = Logger.getLogger(EventBridgeTargetAccess.class);
    private static final String EVENTS = ServicePrincipals.of("events");

    /** Why the role may not make the request a delivery sends, or nothing when it may. */
    @FunctionalInterface
    interface RoleDecision {
        Optional<String> refusal(String roleArn, String ruleArn, String ruleAccount, String targetArn,
                                 String operation, JsonNode request, String region);
    }

    private final EmulatorConfig config;
    private final RoleDecision decision;

    @Inject
    public EventBridgeTargetAccess(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                                   RoleResourceAccessAuthorizer roleAccess) {
        this(config, iamDecision(Objects.requireNonNull(serviceRoles), Objects.requireNonNull(roleAccess)));
    }

    private EventBridgeTargetAccess(EmulatorConfig config, RoleDecision decision) {
        this.config = Objects.requireNonNull(config);
        this.decision = decision;
    }

    /**
     * The decision for an invoker built with no IAM to decide a role with: under IAM enforcement every delivery
     * through a role is refused, and with enforcement off each is allowed, as with IAM.
     */
    public static EventBridgeTargetAccess withoutIam(EmulatorConfig config) {
        return new EventBridgeTargetAccess(config, (roleArn, ruleArn, ruleAccount, targetArn, operation, request,
                                                    region) -> Optional.of("Nothing decides the role " + roleArn
                + " for " + operation + " here."));
    }

    /**
     * Refuses, under IAM enforcement, a delivery to {@code targetArn} through {@code roleArn} that the role may not make:
     * the request for {@code operation}, as {@code <namespace>:<Operation>}, whose JSON body is {@code request}, sent in
     * {@code region} for the rule {@code ruleArn} of {@code ruleAccount}.
     *
     * @throws AwsException {@code AccessDeniedException} when the role is missing, untrusted or not allowed
     */
    public void requireAllowed(String ruleArn, String ruleAccount, String targetArn, String roleArn,
                               String operation, JsonNode request, String region) {
        if (!enforced()) {
            return;
        }
        if (roleArn == null || roleArn.isBlank()) {
            refuse(ruleArn, targetArn, "The target " + targetArn + " has no RoleArn for EventBridge to deliver with.");
        }
        if (ruleAccount == null || ruleAccount.isBlank()) {
            refuse(ruleArn, targetArn, "No rule account to check the role " + roleArn + " against.");
        }
        if (!inPartition(roleArn, ruleArn, region)) {
            refuse(ruleArn, targetArn, "The role " + roleArn + " is not of the rule's partition.");
        }
        if (!inPartition(targetArn, ruleArn, region)) {
            refuse(ruleArn, targetArn, "The target " + targetArn + " is not of the rule's partition.");
        }
        decision.refusal(roleArn, ruleArn, ruleAccount, targetArn, operation, request, region)
                .ifPresent(reason -> refuse(ruleArn, targetArn, reason));
    }

    /**
     * Refuses, under IAM enforcement, a delivery to {@code targetArn}, a resource of an account other than
     * {@code ruleAccount}, that no execution role can make: {@code reason} says why.
     *
     * @throws AwsException {@code AccessDeniedException} when the target is another account's
     */
    public void requireSameAccount(String ruleArn, String ruleAccount, String targetArn, String reason) {
        if (enforced() && AwsArnUtils.isForeignAccount(AwsArnUtils.parse(targetArn), ruleAccount)) {
            refuse(ruleArn, targetArn, reason);
        }
    }

    /**
     * The decision IAM makes: the role trusts EventBridge for the rule, and each check the same request made directly
     * as the role needs passes, but the one on the rule's account's resource of the target's name when the target is
     * another account's, which the request table also names for a member taking a name or an ARN and which
     * EventBridge never sends to.
     */
    private static RoleDecision iamDecision(ServiceRoleAuthorizer serviceRoles, RoleResourceAccessAuthorizer roleAccess) {
        return (roleArn, ruleArn, ruleAccount, targetArn, operation, request, region) -> {
            Optional<String> untrusted = serviceRoles.refusal(roleArn, ruleAccount, EVENTS, ruleArn, List.of());
            if (untrusted.isPresent()) {
                return untrusted;
            }
            Map<String, List<String>> forwarded = forwardKeys(operation, ruleArn, targetArn);
            // The handler acts on the ARN's account here: a delivery to another account's target sends to that
            // account's resource, never to the rule's account's resource of the same name.
            return roleAccess.requestRefusalAs(operation, SentRequest.json(request), AwsRegions.partitionFor(region),
                    region, ruleAccount, (check, context) -> namesake(check.resource(), targetArn, ruleAccount)
                            ? Optional.empty()
                            : roleAccess.refusal(roleArn, check.action(), check.resource(), region,
                                    withKeys(context, forwarded), request));
        };
    }

    /**
     * The keys a rule's forward of an event to the bus {@code targetArn} carries beside the request's own:
     * {@code events:eventBusInvocation}, which the EventBridge user guide gives as true "when a rule sends an event to a
     * target that is an event bus in another account", and as false for a cross-Region target, since "This key is
     * true only when the rule and the target event bus are in the same Region". None for any other delivery.
     */
    static Map<String, List<String>> forwardKeys(String operation, String ruleArn, String targetArn) {
        if (!"events:PutEvents".equals(operation) || !AwsArnUtils.isArnFor(targetArn, "events")
                || !AwsArnUtils.isArn(ruleArn)) {
            return Map.of();
        }
        boolean sameRegion = AwsArnUtils.parse(ruleArn).region().equals(AwsArnUtils.parse(targetArn).region());
        return Map.of("events:eventBusInvocation", List.of(Boolean.toString(sameRegion)));
    }

    private static Map<String, List<String>> withKeys(Map<String, List<String>> context,
                                                      Map<String, List<String>> keys) {
        if (keys.isEmpty()) {
            return context;
        }
        Map<String, List<String>> merged = new HashMap<>(context);
        merged.putAll(keys);
        return merged;
    }

    /**
     * Whether {@code arn}, a role or a target, is of the partition of the rule {@code ruleArn}, or of {@code region}'s
     * when the delivery names no rule.
     */
    static boolean inPartition(String arn, String ruleArn, String region) {
        if (!AwsArnUtils.isArn(arn)) {
            return false;
        }
        String rulePartition = AwsArnUtils.isArn(ruleArn) ? AwsArnUtils.parse(ruleArn).partition()
                : AwsRegions.partitionFor(region);
        return AwsArnUtils.parse(arn).partition().equals(rulePartition);
    }

    /**
     * Whether {@code resource} is the rule's account's resource of the name of {@code targetArn}, another account's:
     * the same ARN in the rule's account.
     */
    static boolean namesake(String resource, String targetArn, String ruleAccount) {
        if (!AwsArnUtils.isArn(resource) || resource.equals(targetArn)) {
            return false;
        }
        AwsArnUtils.Arn checked = AwsArnUtils.parse(resource);
        AwsArnUtils.Arn target = AwsArnUtils.parse(targetArn);
        return AwsArnUtils.isForeignAccount(target, ruleAccount) && ruleAccount.equals(checked.accountId())
                && checked.partition().equals(target.partition()) && checked.service().equals(target.service())
                && checked.region().equals(target.region()) && checked.resource().equals(target.resource());
    }

    private boolean enforced() {
        return config.services().iam().enforcementEnabled();
    }

    private static void refuse(String ruleArn, String targetArn, String reason) {
        LOG.infov("EventBridge rule {0} may not deliver to {1}: {2}", ruleArn, targetArn, reason);
        throw new AwsException("AccessDeniedException", reason, 403);
    }
}
