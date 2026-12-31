package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The check API Gateway makes before it runs a REST API method or an HTTP API route, or connects a client to a
 * WebSocket API, with IAM enforcement on: the action the generated authorized-actions table gives calling an API under
 * IAM authorization ({@link IamAuthorizedActions#executeApiInvocation}, {@code execute-api:Invoke}) on the method's
 * ARN, which names the stage, the request's verb and its path, or on the route's ARN in the format the table gives a
 * WebSocket route ({@link IamAuthorizedActions#executeApiWebSocketRoute}), with the keys the request's connection gives
 * it, as {@link IamEnforcementFilter} adds them to every check from the generated global condition keys table: the
 * caller's address as {@code aws:SourceIp} among them. On an {@code AWS_IAM} method the signing caller's own policies
 * and the REST API's resource policy, where it has one, decide together, as for any resource of the caller's account
 * or another's: with no resource policy, a caller of the API's account needs its own policies' allow, and a caller of
 * another account is refused. An HTTP API route and a WebSocket API's route are always checked so, as neither API
 * holds a resource policy. A method that authenticates nobody is called by an anonymous principal, which only the
 * API's policy can allow, and which an API without a policy lets through. A call to a WebSocket API's
 * {@code @connections} API is checked for the action the table gives that API
 * ({@link IamAuthorizedActions#executeApiConnections}, {@code execute-api:ManageConnections}) on the ARN of the call
 * in the REST format, the signing caller's own policies alone deciding. Nothing is checked with IAM enforcement off.
 *
 * <p>A refusal is worded as API Gateway words it: the caller, the action and the method's ARN with all but the last
 * four digits of its account masked, then the policy type that refused it.
 */
@ApplicationScoped
public class ExecuteApiResourcePolicy {

    private static final Logger LOG = Logger.getLogger(ExecuteApiResourcePolicy.class);
    private static final String ANONYMOUS = "anonymous";
    private static final String ACCOUNT_MASK = "********";
    private static final int ACCOUNT_DIGITS_SHOWN = 4;

    private final IamEnforcementFilter iamEnforcement;
    private final ApiGatewayService apiGatewayService;

    @Inject
    public ExecuteApiResourcePolicy(IamEnforcementFilter iamEnforcement, ApiGatewayService apiGatewayService) {
        this.iamEnforcement = iamEnforcement;
        this.apiGatewayService = apiGatewayService;
    }

    /**
     * The message the call to {@code methodArn} is refused with, or null when it may run. {@code verifiedCaller} is
     * the credential the method's signature check verified, as {@link IamEnforcementFilter#requestAuthorization}
     * words one ({@code AWS4-HMAC-SHA256 Credential=...}), and null for a method that authenticates nobody, whose
     * caller is anonymous, signed or not. It is the caller checked: the request may name another in a header no
     * signature covers. A failure inside Floci is thrown rather than taken for a refusal.
     */
    public String refusal(String methodArn, String verifiedCaller) {
        if (!iamEnforcement.enforces()) {
            return null;
        }
        AwsArnUtils.Arn method = AwsArnUtils.parse(methodArn);
        String apiId = method.resource().split("/", 2)[0];
        String invoke = IamAuthorizedActions.executeApiInvocation();
        if (verifiedCaller == null) {
            if (apiGatewayService.findRestApiPolicy(method.accountId(), method.region(), apiId).isEmpty()) {
                return null;
            }
            ResourcePolicyDecision decision = iamEnforcement.anonymousCallerDecision(invoke, methodArn, Map.of());
            if (decision == ResourcePolicyDecision.ALLOW) {
                return null;
            }
            return AccessDeniedMessages.notAuthorized(ANONYMOUS, invoke, masked(method),
                    decision == ResourcePolicyDecision.EXPLICIT_DENY ? PolicyType.RESOURCE_BASED_POLICY.explicitDeny()
                            : PolicyType.RESOURCE_BASED_POLICY.noAllow(invoke));
        }
        return callerRefusal(method, methodArn, invoke, () ->
                iamEnforcement.signedCallerRefusal(verifiedCaller, invoke, methodArn, Map.of()));
    }

    /**
     * The message the call to an HTTP API route, {@code routeArn}, is refused with, or null when it may run.
     * {@code verifiedCaller} is the credential the route's signature check verified, as for {@link #refusal}. An HTTP
     * API holds no resource policy ("Resource policies aren't currently supported for HTTP APIs"), so the caller's own
     * policies alone decide, within the API's account, and a REST API's policy is never read for the route, even one
     * a REST API with the same id holds: the route's ARN has the form of a method's.
     */
    public String routeRefusal(String routeArn, String verifiedCaller) {
        if (!iamEnforcement.enforces()) {
            return null;
        }
        String invoke = IamAuthorizedActions.executeApiInvocation();
        return callerRefusal(AwsArnUtils.parse(routeArn), routeArn, invoke, () ->
                iamEnforcement.signedCallerRefusalWithoutResourcePolicy(verifiedCaller, invoke, routeArn, Map.of()));
    }

    /**
     * The message a WebSocket API's route refuses a client's connection with, or null when it may connect.
     * {@code verifiedCaller} is the credential the connection's signature check verified, as for {@link #refusal},
     * and {@code upgrade} the connection the client asks to upgrade, whose keys the check reads, as no request is
     * being handled. The route is checked on its ARN in the format the generated authorized-actions table gives a
     * WebSocket route ({@link #webSocketRouteArn}), in the API's {@code partition}, {@code region} and
     * {@code accountId}. A WebSocket API holds no resource policy (the developer guide controls access to one with
     * IAM policies, tags and Lambda authorizers), so the caller's own policies alone decide, within the API's account,
     * and a REST API's policy is never read for the route, even one a REST API with the same id holds.
     */
    public String webSocketRouteRefusal(String partition, String region, String accountId, String apiId,
                                        String stageName, String routeKey, String verifiedCaller,
                                        RequestConnection upgrade) {
        if (!iamEnforcement.enforces()) {
            return null;
        }
        Optional<String> routeArn = webSocketRouteArn(partition, region, accountId, apiId, stageName, routeKey);
        if (routeArn.isEmpty()) {
            return "The generated IAM tables give a WebSocket route an ARN format naming other than its API, stage "
                    + "and key.";
        }
        String invoke = IamAuthorizedActions.executeApiInvocation();
        return callerRefusal(AwsArnUtils.parse(routeArn.get()), routeArn.get(), invoke, () -> iamEnforcement
                .signedCallerRefusalWithoutResourcePolicy(verifiedCaller, invoke, routeArn.get(), Map.of(), upgrade));
    }

    /**
     * The ARN of a WebSocket API's route, in the format the generated authorized-actions table gives one
     * ({@link IamAuthorizedActions#executeApiWebSocketRoute}, the developer guide's
     * {@code arn:aws:execute-api:region:account-id:api-id/stage-name/route-key}): the API, its stage and the route's
     * key, in the API's partition, Region and account. Empty unless the table's format names each of the three and
     * nothing else past the partition, Region and account: a format Floci cannot fill whole names no route.
     */
    static Optional<String> webSocketRouteArn(String partition, String region, String accountId, String apiId,
                                              String stageName, String routeKey) {
        String format = IamAuthorizedActions.executeApiWebSocketRoute();
        Map<String, String> route = Map.of("ApiId", apiId, "StageName", stageName, "RouteKey", routeKey);
        if (!route.keySet().stream().allMatch(variable -> format.contains("${" + variable + "}"))) {
            return Optional.empty();
        }
        return RequestResources.namedArn(format, route, partition, region, accountId);
    }

    /** Whether calls are checked at all: with IAM enforcement off, none is. */
    public boolean enforces() {
        return iamEnforcement.enforces();
    }

    /**
     * The message a call to a WebSocket API's {@code @connections} API is refused with, or null when it may run.
     * {@code verifiedCaller} is the credential the call's signature check verified, as for {@link #refusal}: the
     * developer guide says these requests use IAM authorization. The call is checked for the action the table gives
     * that API on the call's ARN in the format it gives ({@link #connectionsArn}): the API, the stage, the request's
     * {@code method} and its {@code resourcePath} after the stage ({@code @connections/<id>}), in the API's
     * {@code partition}, {@code region} and {@code accountId}. A WebSocket API holds no resource policy, so the
     * caller's own policies alone decide, within the API's account.
     */
    public String connectionsRefusal(String partition, String region, String accountId, String apiId,
                                     String stageName, String method, String resourcePath, String verifiedCaller) {
        if (!iamEnforcement.enforces()) {
            return null;
        }
        Optional<String> callArn = connectionsArn(partition, region, accountId, apiId, stageName, method,
                resourcePath);
        if (callArn.isEmpty()) {
            return "The generated IAM tables give the @connections API an ARN format naming other than its API, "
                    + "stage, method and path.";
        }
        String manage = IamAuthorizedActions.executeApiConnections().action();
        return callerRefusal(AwsArnUtils.parse(callArn.get()), callArn.get(), manage, () -> iamEnforcement
                .signedCallerRefusalWithoutResourcePolicy(verifiedCaller, manage, callArn.get(), Map.of()));
    }

    /**
     * The ARN of a call to a WebSocket API's {@code @connections} API, in the format the generated authorized-actions
     * table gives that API ({@link IamAuthorizedActions#executeApiConnections}, the Service Reference's format of
     * REST APIs, {@code ...:${ApiId}/${Stage}/${Method}/${ApiSpecificResourcePath}}, which the developer guide says
     * the {@code @connections} API uses): the API, the stage, the request's method and its path after the stage, in
     * the API's partition, Region and account. Empty unless the table's format names each of the four and nothing
     * else past the partition, Region and account: a format Floci cannot fill whole names no call.
     */
    static Optional<String> connectionsArn(String partition, String region, String accountId, String apiId,
                                           String stageName, String method, String resourcePath) {
        String format = IamAuthorizedActions.executeApiConnections().resource();
        Map<String, String> call = Map.of("ApiId", apiId, "Stage", stageName, "Method", method,
                "ApiSpecificResourcePath", resourcePath);
        if (!call.keySet().stream().allMatch(variable -> format.contains("${" + variable + "}"))) {
            return Optional.empty();
        }
        return RequestResources.namedArn(format, call, partition, region, accountId);
    }

    /**
     * The refusal {@code check} answers for {@code invoke} on {@code arn}, worded as API Gateway words it, or null when
     * it allows the call. A failure inside Floci is thrown rather than taken for a refusal.
     */
    private static String callerRefusal(AwsArnUtils.Arn parsed, String arn, String invoke,
                                        Supplier<Optional<CallerRefusal>> check) {
        Optional<CallerRefusal> refused;
        try {
            refused = check.get();
        } catch (AwsException e) {
            if (e.getHttpStatus() >= 500) {
                throw e;
            }
            LOG.debugv("API {0} could not check the caller of {1}: {2}", parsed.resource().split("/", 2)[0], arn,
                    e.getErrorCode());
            return e.getMessage();
        }
        return refused.map(refusal -> AccessDeniedMessages.notAuthorized(refusal.callerArn(), invoke, masked(parsed),
                refusal.reason())).orElse(null);
    }

    /** The ARN as API Gateway shows it to a refused caller, the last four digits of its account alone readable. */
    private static String masked(AwsArnUtils.Arn arn) {
        String account = arn.accountId();
        String shown = account.substring(Math.max(0, account.length() - ACCOUNT_DIGITS_SHOWN));
        return new AwsArnUtils.Arn(arn.partition(), arn.service(), arn.region(), ACCOUNT_MASK + shown, arn.resource())
                .toString();
    }
}
