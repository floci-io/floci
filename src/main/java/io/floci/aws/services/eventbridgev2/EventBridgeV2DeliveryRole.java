package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    boolean mayCall(SubscriberV2 subscriber, String action, String resourceArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        String roleArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("RoleArn"));
        AwsArnUtils.Arn owner = AwsArnUtils.parse(subscriber.getArn());
        Optional<String> refusal = serviceRoles.refusal(roleArn, owner.accountId(), ServicePrincipals.of("events"),
                subscriber.getArn(), List.of());
        if (refusal.isEmpty()) {
            refusal = roleAccess.refusal(roleArn, action, resourceArn, owner.region(), Map.of());
        }
        refusal.ifPresent(reason -> LOG.infov("EventBridge V2 subscriber {0} may not call {1}: {2}",
                subscriber.getArn(), resourceArn, reason));
        return refusal.isEmpty();
    }
}
