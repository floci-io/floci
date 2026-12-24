package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides the call an API Gateway integration makes to its backend. An integration without credentials calls as
 * the API Gateway service, so the target's resource policy decides alone. One with a role calls as that role: it
 * has to be in the API's account and trust API Gateway, and its policies and the target's decide together. One that
 * passes the caller through, on a method whose signature was verified, calls as that caller, and the caller's policies
 * and the target's decide together.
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
    private final ResolvedServiceCatalog catalog;
    private final RegionResolver regionResolver;
    private final IamEnforcementFilter iamEnforcement;
    private final IamConditionContextResolver conditions;

    @Inject
    public ApiGatewayIntegrationAuthorizer(EmulatorConfig config, ServiceCallAuthorizer serviceCalls,
                                           ServiceRoleAuthorizer serviceRoles,
                                           RoleResourceAccessAuthorizer roleAccess, ResolvedServiceCatalog catalog,
                                           RegionResolver regionResolver, IamEnforcementFilter iamEnforcement,
                                           IamConditionContextResolver conditions) {
        this.config = config;
        this.serviceCalls = serviceCalls;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.catalog = catalog;
        this.regionResolver = regionResolver;
        this.iamEnforcement = iamEnforcement;
        this.conditions = conditions;
    }

    /**
     * Whether an integration may make a call. One that passes the caller through calls as the caller
     * {@code callerAuthorization} names, with the condition keys {@code resourceArn} gives a direct call
     * ({@link #callerRefusal(String, String, String, String, Map)}).
     *
     * @param credentials the integration's role ARN, or null or blank for none
     * @param action      the IAM action, such as {@code lambda:InvokeFunction}
     * @param resourceArn the target resource, or {@code *} for an action that acts on none
     * @param region      the Region the call is made in, which the policies of a role and of a caller see as
     *                    {@code aws:RequestedRegion}
     * @param sourceArn   the execute-api ARN of the request
     * @param accountId   the account that owns the API
     * @param callerAuthorization the credential an {@code AWS_IAM} method verified the signature of, in the form
     *                            {@link IntegrationCaller#authorization} gives it, or null when the request carries
     *                            no caller identity
     */
    public boolean mayCall(String credentials, String action, String resourceArn, String region, String sourceArn,
                           String accountId, String callerAuthorization) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        boolean passthrough = passesCallerThrough(credentials);
        Optional<String> refusal;
        if (passthrough && callerAuthorization != null) {
            refusal = callerRefusal(callerAuthorization, action, resourceArn, region,
                    conditions.withResourceContext(Map.of(), action, resourceArn));
        } else if (credentials == null || credentials.isBlank() || passthrough) {
            return serviceCalls.authorize(SERVICE, action, resourceArn, sourceArn, accountId) == Decision.ALLOW;
        } else {
            refusal = serviceRoles.refusal(credentials, accountId, ServicePrincipals.of(SERVICE), sourceArn,
                    List.of());
            if (refusal.isEmpty()) {
                refusal = roleAccess.refusal(credentials, action, resourceArn, region, Map.of());
            }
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
     * it.
     */
    public boolean mayCallWithoutCallerIdentity(String credentials, String action, String resourceArn, String region,
            String sourceArn, String accountId) {
        return mayCall(credentials, action, resourceArn, region, sourceArn, accountId, null);
    }

    /**
     * Why an integration may not send {@code request}, the request for {@code action} of {@code service} as an
     * integration URI names it, a JSON request or a Query request's form, on a request that carries no caller identity
     * ({@link #mayCallWithoutCallerIdentity}), or nothing when it may, as {@link #serviceCallRefusal} decides it.
     */
    public Optional<String> serviceRequestRefusal(String credentials, String service, String action,
                                                  SentRequest request, String region, String sourceArn,
                                                  String accountId) {
        return serviceCallRefusal(credentials, service, action, request, region, sourceArn, accountId, null)
                .map(ServiceCallRefusal::reason);
    }

    /**
     * Why an integration may not send {@code request}, the request for {@code action} of {@code service} as an
     * integration URI names it, a JSON request or a Query request's form, or nothing when it may. The action is the
     * service's IAM namespace's ({@code cloudwatch} for the {@code monitoring} endpoint), and the checks are the ones
     * the same request made directly needs, each with the condition keys its resource gives a direct request
     * ({@link RoleResourceAccessAuthorizer#requestRefusalAs}). An integration with a role calls as the role, which
     * has to be one API Gateway can assume first. One without is decided by each target's resource policy, and so is
     * one naming the caller-passthrough value on a request that carries no caller identity; on one whose caller was
     * authenticated that value means the caller's own identity, and each check is asked of that caller
     * ({@link IamEnforcementFilter#authorizeForwardedResource}): its policies and the target's own decide together,
     * and none of the client's connection keys apply to API Gateway's own call, which has the values of one a service
     * makes for the principal ({@link IamConditionContextResolver#putForwardedCallValues}).
     * An operation the IAM tables do not read is refused, since nothing says what it acts on, and so is a request
     * whose checks cannot be put.
     *
     * @param callerAuthorization the credential an {@code AWS_IAM} method verified the signature of, in the form
     *                            {@link IntegrationCaller#authorization} gives it, or null when the request carries
     *                            no caller identity
     */
    public Optional<ServiceCallRefusal> serviceCallRefusal(String credentials, String service, String action,
                                                           SentRequest request, String region, String sourceArn,
                                                           String accountId, String callerAuthorization) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        boolean passthrough = passesCallerThrough(credentials);
        String operation = catalog.canonicalCredentialScope(service) + ":" + action;
        String partition = regionResolver.partitionForRegion(region);
        Optional<ServiceCallRefusal> refusal;
        try {
            if (passthrough && callerAuthorization != null) {
                refusal = callerRefusal(callerAuthorization, operation, request, partition, region, accountId)
                        .map(reason -> new ServiceCallRefusal(false, reason));
            } else if (credentials == null || credentials.isBlank() || passthrough) {
                refusal = resourcePolicyRefusal(operation, request, partition, region, sourceArn, accountId)
                        .map(reason -> new ServiceCallRefusal(false, reason));
            } else {
                Optional<String> assume = serviceRoles.refusal(credentials, accountId, ServicePrincipals.of(SERVICE),
                        sourceArn, List.of());
                refusal = assume.isPresent() ? assume.map(reason -> new ServiceCallRefusal(true, reason))
                        : roleAccess.requestRefusal(credentials, operation, request, partition, region, accountId)
                                .map(reason -> new ServiceCallRefusal(false, reason));
            }
        } catch (IllegalArgumentException e) {
            refusal = Optional.of(new ServiceCallRefusal(false, e.getMessage()));
        }
        refusal.ifPresent(refused -> LOG.infov("IAM enforcement DENY: API Gateway integration of {0}: {1}",
                sourceArn, refused.reason()));
        return refusal;
    }

    /**
     * Why an integration's call to a service was refused.
     *
     * @param roleNotAssumable whether API Gateway could not take on the integration's role at all, so the call was
     *                         never made, rather than the call being one the role or the target may not make
     * @param reason           what refused it
     */
    public record ServiceCallRefusal(boolean roleNotAssumable, String reason) {}

    private Optional<String> callerRefusal(String authorization, String operation, SentRequest request,
                                           String partition, String region, String accountId) {
        return roleAccess.requestRefusalAs(operation, request, partition, region, accountId, (check, context) ->
                callerRefusal(authorization, check.action(), check.resource(), region, context));
    }

    /**
     * Why the caller {@code authorization} names may not have API Gateway make this call for it, or nothing when it
     * may: its policies and the target's own decide together, with the keys in {@code context}, the values of a call a
     * service makes for the principal, and {@code region} as the Region called.
     */
    private Optional<String> callerRefusal(String authorization, String action, String resource, String region,
                                           Map<String, List<String>> context) {
        Map<String, List<String>> forwarded = new HashMap<>(context);
        IamConditionContextResolver.putForwardedCallValues(forwarded);
        try {
            iamEnforcement.authorizeForwardedResource(authorization, action, resource, region, forwarded);
            return Optional.empty();
        } catch (AwsException denied) {
            return Optional.of(denied.getMessage());
        }
    }

    private Optional<String> resourcePolicyRefusal(String operation, SentRequest request, String partition,
                                                   String region, String sourceArn, String accountId) {
        return roleAccess.requestRefusalAs(operation, request, partition, region, accountId, (check, context) ->
                serviceCalls.authorize(SERVICE, check.action(), check.resource(), sourceArn, accountId, context)
                        == Decision.ALLOW ? Optional.empty()
                        : Optional.of("no resource policy allows " + check.action() + " on " + check.resource()));
    }

    /** Whether the credentials are {@code arn:<partition>:iam::*:user/*}, the caller's identity and not a role. */
    static boolean passesCallerThrough(String credentials) {
        if (!AwsArnUtils.isArnFor(credentials, "iam")) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(credentials);
        return "*".equals(arn.accountId()) && "user/*".equals(arn.resource());
    }
}
