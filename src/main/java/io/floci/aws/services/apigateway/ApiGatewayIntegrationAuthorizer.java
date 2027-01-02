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
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.JsonNodeFactory;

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

    @Inject
    public ApiGatewayIntegrationAuthorizer(EmulatorConfig config, ServiceCallAuthorizer serviceCalls,
                                           ServiceRoleAuthorizer serviceRoles,
                                           RoleResourceAccessAuthorizer roleAccess, ResolvedServiceCatalog catalog,
                                           RegionResolver regionResolver, IamEnforcementFilter iamEnforcement) {
        this.config = config;
        this.serviceCalls = serviceCalls;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.catalog = catalog;
        this.regionResolver = regionResolver;
        this.iamEnforcement = iamEnforcement;
    }

    /**
     * Whether an integration, or a Lambda authorizer, may invoke {@code functionArn}, a function, version or alias, by
     * {@code invokeUri}, the URI it names: the request of the service's REST API the part of the URI after
     * {@code path/} routes to in the generated route table, as the API Gateway guide says that part is "the REST API
     * URI path of the Lambda Invoke action" (and InvokeWithResponseStream's for a streaming URI), with the function in
     * the route's one label. A URI naming the function alone is read as the URI the guide gives for invoking it
     * ({@link IamAuthorizedActions#integrationInvokePath}). The request is decided as {@link #serviceCallRefusal}
     * decides any service's, read in the function's account, where Lambda runs it, which may be another than the
     * API's; a URI routing to no request of the function is refused.
     *
     * @param invokeUri           the integration's or the authorizer's URI, its stage variables resolved
     * @param region              the function's Region, where Lambda authorizes the call
     * @param sourceArn           the execute-api ARN of the request, or the authorizer's
     * @param accountId           the account that owns the API
     * @param callerAuthorization the verified credential of the request's caller, or null when it carries no caller
     *                            identity: a {@code $connect} authorizer runs before the caller is known, and a
     *                            WebSocket frame arrives over a connection no AWS principal signed
     */
    public boolean mayInvokeFunction(String credentials, String invokeUri, String functionArn, String region,
                                     String sourceArn, String accountId, String callerAuthorization) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        String service = AwsArnUtils.parse(functionArn).service();
        Optional<IamActionRegistry.RoutedPath> invoked = invokedPath(invokeUri, service, functionArn)
                .flatMap(path -> IamActionRegistry.pathOperation(catalog.canonicalCredentialScope(service), path))
                .filter(routed -> routed.labels().size() == 1);
        if (invoked.isEmpty()) {
            LOG.infov("IAM enforcement DENY: API Gateway integration of {0}: {1} routes to no request of {2}",
                    sourceArn, invokeUri, functionArn);
            return false;
        }
        SentRequest invoke = SentRequest.json(JsonNodeFactory.instance.objectNode()
                .put(invoked.get().labels().keySet().iterator().next(), functionArn));
        return serviceCallRefusal(credentials, service, invoked.get().operation(), invoke, region, sourceArn,
                accountId, AwsArnUtils.parse(functionArn).accountId(), callerAuthorization).isEmpty();
    }

    /**
     * The REST API path {@code invokeUri} names: the part after {@code path/} of an API Gateway service URI naming
     * {@code service}, or, for a URI naming the function alone, the path of the URI the guide gives for invoking
     * {@code functionArn}. Empty for another service's URI or one naming an action.
     */
    private static Optional<String> invokedPath(String invokeUri, String service, String functionArn) {
        AwsServiceRouter.IntegrationTarget target = AwsServiceRouter.integrationTarget(invokeUri);
        if (target == null) {
            return IamAuthorizedActions.integrationInvokePath(service).map(path -> path.pathOf(functionArn));
        }
        return service.equals(target.service()) && target.path() != null
                ? Optional.of(target.path().startsWith("/") ? target.path() : "/" + target.path())
                : Optional.empty();
    }

    /**
     * Why an integration may not send {@code request}, the request for {@code action} of {@code service} as an
     * integration URI names it, a JSON request or a Query request's form, on a request that carries no caller
     * identity, or nothing when it may, as {@link #serviceCallRefusal} decides it.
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
     * the same request made directly needs, each with the condition keys its resource gives a direct request, and
     * the requests the operation has its service make to another as the caller on what those resources hold
     * (DynamoDB's {@code kms:Decrypt} on a table's customer managed key), and the service-linked roles the request has
     * its service create where the account has none yet ({@link RoleResourceAccessAuthorizer#requestRefusalAs}). An
     * integration with a role calls as the role, which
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
        return serviceCallRefusal(credentials, service, action, request, region, sourceArn, accountId, accountId,
                callerAuthorization);
    }

    /** As the public one, for a request whose names are those of {@code requestAccount}'s resources. */
    private Optional<ServiceCallRefusal> serviceCallRefusal(String credentials, String service, String action,
                                                            SentRequest request, String region, String sourceArn,
                                                            String accountId, String requestAccount,
                                                            String callerAuthorization) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        boolean passthrough = passesCallerThrough(credentials);
        String operation = catalog.canonicalCredentialScope(service) + ":" + action;
        String partition = regionResolver.partitionForRegion(region);
        Optional<ServiceCallRefusal> refusal;
        try {
            if (passthrough && callerAuthorization != null) {
                refusal = callerRefusal(callerAuthorization, operation, request, partition, region, requestAccount)
                        .map(reason -> new ServiceCallRefusal(false, reason));
            } else if (credentials == null || credentials.isBlank() || passthrough) {
                refusal = resourcePolicyRefusal(operation, request, partition, region, sourceArn, accountId,
                        requestAccount)
                        .map(reason -> new ServiceCallRefusal(false, reason));
            } else {
                Optional<String> assume = serviceRoles.refusal(credentials, accountId, ServicePrincipals.of(SERVICE),
                        sourceArn, List.of());
                refusal = assume.isPresent() ? assume.map(reason -> new ServiceCallRefusal(true, reason))
                        : roleAccess.requestRefusal(credentials, operation, request, partition, region, requestAccount)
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

    /**
     * Each check asked of the caller whose credential {@code authorization} is, as a request API Gateway makes for
     * it, and so each request the operation then has its service make to another as that caller, in the Region of
     * its target, with the keys that request has; one on a target the service no longer acts on is refused.
     */
    private Optional<String> callerRefusal(String authorization, String operation, SentRequest request,
                                           String partition, String region, String accountId) {
        return roleAccess.requestRefusalAs(operation, request, partition, region, accountId, (check, context) -> {
            Map<String, List<String>> forwarded = new HashMap<>(context);
            IamConditionContextResolver.putForwardedCallValues(forwarded);
            return forwardedRefusal(authorization, check.action(), check.resource(), region, forwarded);
        }, HeldDecision.unlessUnusable(held ->
                forwardedRefusal(authorization, held.use().action(), held.target(), held.region(), held.context())));
    }

    private Optional<String> forwardedRefusal(String authorization, String action, String resource, String region,
                                              Map<String, List<String>> context) {
        try {
            iamEnforcement.authorizeForwardedResource(authorization, action, resource, region, context);
            return Optional.empty();
        } catch (AwsException denied) {
            return Optional.of(denied.getMessage());
        }
    }

    /**
     * Each check decided by its target's resource policy for API Gateway, and so each request the operation then has
     * its service make to another for the same caller; one on a target the service no longer acts on is refused.
     */
    private Optional<String> resourcePolicyRefusal(String operation, SentRequest request, String partition,
                                                   String region, String sourceArn, String accountId,
                                                   String requestAccount) {
        return roleAccess.requestRefusalAs(operation, request, partition, region, requestAccount, (check, context) ->
                resourcePolicyRefusal(check.action(), check.resource(), sourceArn, accountId, context),
                HeldDecision.unlessUnusable(held -> resourcePolicyRefusal(held.use().action(), held.target(),
                        sourceArn, accountId, held.context())));
    }

    private Optional<String> resourcePolicyRefusal(String action, String resource, String sourceArn,
                                                   String accountId, Map<String, List<String>> context) {
        return serviceCalls.authorize(SERVICE, action, resource, sourceArn, accountId, context) == Decision.ALLOW
                ? Optional.empty() : Optional.of("no resource policy allows " + action + " on " + resource);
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
