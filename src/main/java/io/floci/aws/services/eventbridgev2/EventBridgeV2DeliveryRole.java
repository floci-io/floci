package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

@ApplicationScoped
public class EventBridgeV2DeliveryRole {

    private static final Logger LOG = Logger.getLogger(EventBridgeV2DeliveryRole.class);

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public EventBridgeV2DeliveryRole(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                                     RoleResourceAccessAuthorizer roleAccess) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
    }

    /**
     * Whether the role may make a call, and when it may not, whether EventBridge may assume it at all and the access
     * denied message of the refusal.
     */
    record Access(Outcome outcome, String refusal) {

        static final Access ALLOWED = new Access(Outcome.ALLOWED, null);

        enum Outcome {
            ALLOWED, ROLE_NOT_TRUSTED, REQUEST_REFUSED
        }
    }

    /**
     * Whether the subscriber's delivery role may send {@code request}, the JSON request for {@code operation} as
     * {@code <namespace>:<Operation>}: the role trusts EventBridge for the subscriber, and the same request made
     * directly as the role in the subscriber's account and Region is allowed
     * ({@link RoleResourceAccessAuthorizer#requestRefusal}).
     */
    boolean mayCall(SubscriberV2 subscriber, String operation, JsonNode request) {
        return mayCall(subscriber, operation, request, AwsArnUtils.parse(subscriber.getArn()).region());
    }

    /** As {@link #mayCall(SubscriberV2, String, JsonNode)}, with the request made in {@code region}. */
    boolean mayCall(SubscriberV2 subscriber, String operation, JsonNode request, String region) {
        return access(subscriber, operation, request, region, false).outcome() == Access.Outcome.ALLOWED;
    }

    /** As {@link #mayCall(SubscriberV2, String, JsonNode, String)}, with the condition keys the request carries. */
    boolean mayCallWithRequestKeys(SubscriberV2 subscriber, String operation, JsonNode request, String region) {
        return access(subscriber, operation, request, region, true).outcome() == Access.Outcome.ALLOWED;
    }

    /** As {@link #mayCall(SubscriberV2, String, JsonNode)}, telling a role EventBridge may not assume from a refused request. */
    Access access(SubscriberV2 subscriber, String operation, JsonNode request) {
        return access(subscriber, operation, request, AwsArnUtils.parse(subscriber.getArn()).region(), false);
    }

    /**
     * Whether the subscriber's delivery role may perform {@code action} on {@code resourceArn}: the role trusts
     * EventBridge for the subscriber, and the action on the resource, with the condition keys the resource gives it,
     * is allowed to the role in the subscriber's Region ({@link RoleResourceAccessAuthorizer#resourceRefusal}). For
     * what the EventBridge user guide gives as an action the role needs on a resource and names no call for, as it
     * does the dead-letter queue's ({@link IamAuthorizedActions#subscriberDelivery}).
     */
    boolean mayPerform(SubscriberV2 subscriber, String action, String resourceArn) {
        return decide(subscriber, action, (roleArn, owner) -> roleAccess.resourceRefusal(roleArn, action, resourceArn,
                owner.region())).outcome() == Access.Outcome.ALLOWED;
    }

    private Access access(SubscriberV2 subscriber, String operation, JsonNode request, String region,
                          boolean requestKeys) {
        return decide(subscriber, operation, (roleArn, owner) -> requestKeys
                ? roleAccess.requestRefusal(roleArn, operation, SentRequest.json(request), owner.partition(), region,
                        owner.accountId(), null)
                : roleAccess.requestRefusal(roleArn, operation, SentRequest.json(request), owner.partition(),
                        region, owner.accountId()));
    }

    /**
     * Whether the subscriber's delivery role may make {@code call}: the role trusts EventBridge for the subscriber,
     * and {@code refusalOf}, given the role's ARN and the subscriber's, gives no refusal.
     */
    private Access decide(SubscriberV2 subscriber, String call,
                          BiFunction<String, AwsArnUtils.Arn, Optional<String>> refusalOf) {
        if (!config.services().iam().enforcementEnabled()) {
            return Access.ALLOWED;
        }
        String roleArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("RoleArn"));
        AwsArnUtils.Arn owner = AwsArnUtils.parse(subscriber.getArn());
        Optional<String> refusal = serviceRoles.refusal(roleArn, owner.accountId(), ServicePrincipals.of("events"),
                subscriber.getArn(), List.of());
        Access.Outcome outcome = Access.Outcome.ROLE_NOT_TRUSTED;
        if (refusal.isEmpty()) {
            refusal = refusalOf.apply(roleArn, owner);
            outcome = Access.Outcome.REQUEST_REFUSED;
        }
        if (refusal.isEmpty()) {
            return Access.ALLOWED;
        }
        LOG.infov("EventBridge V2 subscriber {0} may not call {1}: {2}", subscriber.getArn(), call, refusal.get());
        return new Access(outcome, refusal.get());
    }
}
