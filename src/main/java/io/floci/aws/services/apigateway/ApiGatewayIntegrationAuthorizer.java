package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides the call an API Gateway integration makes to its backend. An integration without credentials calls as
 * the API Gateway service, so the target's resource policy decides alone. One with a role calls as that role: it
 * has to be in the API's account and trust API Gateway, and its policies and the target's decide together.
 *
 * <p>Only active with IAM enforcement on.
 */
@ApplicationScoped
public class ApiGatewayIntegrationAuthorizer {

    private static final Logger LOG = Logger.getLogger(ApiGatewayIntegrationAuthorizer.class);
    private static final String SERVICE = "apigateway";

    private final EmulatorConfig config;
    private final ServiceCallAuthorizer serviceCalls;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public ApiGatewayIntegrationAuthorizer(EmulatorConfig config, ServiceCallAuthorizer serviceCalls,
                                           ServiceRoleAuthorizer serviceRoles,
                                           RoleResourceAccessAuthorizer roleAccess) {
        this.config = config;
        this.serviceCalls = serviceCalls;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
    }

    /**
     * Whether an integration may make a call.
     *
     * @param credentials the integration's role ARN, or null or blank for none
     * @param action      the IAM action, such as {@code lambda:InvokeFunction}
     * @param resourceArn the target resource, or {@code *} for an action that acts on none
     * @param region      the Region the call is made in, which a role's policies see as
     *                    {@code aws:RequestedRegion}
     * @param sourceArn   the execute-api ARN of the request
     * @param accountId   the account that owns the API
     */
    public boolean mayCall(String credentials, String action, String resourceArn, String region, String sourceArn,
                           String accountId) {
        return mayCall(credentials, action, resourceArn, region, sourceArn, accountId, Map.of());
    }

    /**
     * {@link #mayCall(String, String, String, String, String, String)} with the call's condition keys, such as the
     * {@code aws:RequestTag/<key>} a create carries or the {@code iam:PassedToService} of a role it passes, which the
     * target's resource policy and the role's policies see.
     */
    public boolean mayCall(String credentials, String action, String resourceArn, String region, String sourceArn,
                           String accountId, Map<String, List<String>> conditionKeys) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        if (credentials == null || credentials.isBlank()) {
            return serviceCalls.authorize(SERVICE, action, resourceArn, sourceArn, accountId, conditionKeys)
                    == Decision.ALLOW;
        }
        if (passesCallerThrough(credentials)) {
            return true;
        }
        Optional<String> refusal = serviceRoles.refusal(credentials, accountId, ServicePrincipals.of(SERVICE),
                sourceArn, List.of());
        if (refusal.isEmpty()) {
            refusal = roleAccess.refusal(credentials, action, resourceArn, region, conditionKeys);
        }
        refusal.ifPresent(reason -> LOG.infov("IAM enforcement DENY: API Gateway integration of {0}: {1}",
                sourceArn, reason));
        return refusal.isEmpty();
    }

    /**
     * Whether a call made on a request that carries no caller identity may proceed. Neither a {@code $connect}
     * authorizer nor a WebSocket route's integration has such an identity: an authorizer runs before the caller is
     * known, and a WebSocket frame arrives over a connection no AWS principal signed. The caller-passthrough value
     * names no role to call as there, so it decides nothing, and a resource naming it is left to the target's
     * resource policy as one with no credentials is. A real role is still decided the way {@link #mayCall} decides
     * it, and a REST or HTTP request, which can be SigV4-signed, keeps the passthrough meaning.
     */
    public boolean mayCallWithoutCallerIdentity(String credentials, String action, String resourceArn, String region,
            String sourceArn, String accountId) {
        return mayCallWithoutCallerIdentity(credentials, action, resourceArn, region, sourceArn, accountId, Map.of());
    }

    /**
     * {@link #mayCallWithoutCallerIdentity(String, String, String, String, String, String)} with the call's condition
     * keys, as {@link #mayCall(String, String, String, String, String, String, Map)} takes them.
     */
    public boolean mayCallWithoutCallerIdentity(String credentials, String action, String resourceArn, String region,
            String sourceArn, String accountId, Map<String, List<String>> conditionKeys) {
        return mayCall(passesCallerThrough(credentials) ? null : credentials, action, resourceArn, region, sourceArn,
                accountId, conditionKeys);
    }

    /** Whether the credentials are {@code arn:<partition>:iam::*:user/*}, the caller's identity and not a role. */
    private static boolean passesCallerThrough(String credentials) {
        if (!AwsArnUtils.isArnFor(credentials, "iam")) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(credentials);
        return "*".equals(arn.accountId()) && "user/*".equals(arn.resource());
    }
}
