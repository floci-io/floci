package io.floci.aws.services.lambdaweb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.auth.SigV4HttpRequestAuthenticator;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambdaweb.LambdaWebService.WebFunctionTarget;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;

/**
 * The checks an {@code IamAuth} endpoint makes before a request reaches the function: a SigV4
 * signature for the service {@code lambda} in the endpoint's region, or a SigV4a one whose region
 * set covers it, then {@code lambda:InvokeWebFunctionEndpoint} on the endpoint ARN. The signature
 * is always checked.
 * The policies are evaluated when IAM enforcement is on, as everywhere else in Floci.
 *
 * <p>CloudFront signs for a distribution under an {@code always-amz-auth} origin access control.
 * Floci's CloudFront stands in for that signature with the {@code lambda-web-cloudfront-*} headers,
 * which carry the distribution and a key only this process knows. The function never sees them.
 */
@ApplicationScoped
public class LambdaWebIamAuth {

    private static final String ACTION = IamAuthorizedActions.clientAction("lambda", "webFunctionEndpoint");
    private static final Logger LOG = Logger.getLogger(LambdaWebIamAuth.class);
    private static final String SERVICE = "lambda";
    private static final String CLOUDFRONT_SOURCE_ARN = "lambda-web-cloudfront-source-arn";
    private static final String CLOUDFRONT_KEY = "lambda-web-cloudfront-key";

    private final EmulatorConfig config;
    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final Instance<ScpProvider> scpProvider;
    private final SigV4HttpRequestAuthenticator authenticator;
    private final String cloudFrontKey;

    @Inject
    public LambdaWebIamAuth(EmulatorConfig config, IamService iamService, IamPolicyEvaluator evaluator,
                            Instance<ScpProvider> scpProvider) {
        this.config = config;
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.scpProvider = scpProvider;
        this.authenticator = new SigV4HttpRequestAuthenticator(iamService);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        this.cloudFrontKey = HexFormat.of().formatHex(key);
    }

    /** The headers CloudFront signs an origin request with for {@code distributionArn}. */
    public Map<String, String> cloudFrontSignature(String distributionArn) {
        return Map.of(CLOUDFRONT_SOURCE_ARN, distributionArn, CLOUDFRONT_KEY, cloudFrontKey);
    }

    /**
     * What the checks read from a request, copied on the event loop so a worker can check it, with the connection it
     * arrived on ({@link RequestConnection#of}).
     */
    public record Inbound(String method, String path, String query, MultiMap headers, MultiMap params,
                          RequestConnection connection) {

        static Inbound of(HttpServerRequest request) {
            MultiMap params = MultiMap.caseInsensitiveMultiMap();
            try {
                params.addAll(request.params());
            } catch (IllegalArgumentException e) {
                LOG.debugv("A request to a Lambda Web endpoint has a query that does not decode: {0}", e.getMessage());
            }
            return new Inbound(request.method().name(), request.path(), request.query(),
                    MultiMap.caseInsensitiveMultiMap().addAll(request.headers()), params,
                    RequestConnection.of(request));
        }
    }

    /**
     * Whether the request may invoke the target endpoint. A failure inside Floci, such as in IAM
     * storage, is thrown rather than taken for a refusal. Blocks on IAM storage.
     */
    public boolean allows(Inbound request, WebFunctionTarget target) {
        String distributionArn = cloudFrontSource(request);
        if (distributionArn != null) {
            return authorizeCloudFront(distributionArn, target);
        }
        String accessKeyId = authenticate(request, target.servingRegion());
        return accessKeyId != null && authorize(accessKeyId, request.connection(), target);
    }

    /** The distribution CloudFront signed the request for, or null when it did not sign it. */
    private String cloudFrontSource(Inbound request) {
        String key = request.headers().get(CLOUDFRONT_KEY);
        String distributionArn = request.headers().get(CLOUDFRONT_SOURCE_ARN);
        if (key == null || !AwsArnUtils.isArn(distributionArn) || !MessageDigest.isEqual(
                key.getBytes(StandardCharsets.UTF_8), cloudFrontKey.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        return distributionArn;
    }

    /** CloudFront calls as its service principal, so the function's resource policy decides alone. */
    private boolean authorizeCloudFront(String distributionArn, WebFunctionTarget target) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        String principal = ServicePrincipals.of("cloudfront");
        String endpointArn = target.endpoint().endpointArn;
        Map<String, List<String>> context = resourceContext(target);
        context.putAll(IamConditionContextResolver.serviceCallContext(principal, endpointArn, target.accountId(),
                distributionArn, AwsArnUtils.parse(distributionArn).accountId()));
        // The endpoint ARN names the home region, not the region that serves.
        IamConditionContextResolver.putRegionCalled(context, target.servingRegion());
        String policy = target.function().policy;
        boolean allowed = evaluator.evaluateServicePrincipal(isBlank(policy) ? null : List.of(policy), principal,
                ACTION, endpointArn, context) == Decision.ALLOW;
        if (!allowed) {
            LOG.infov("IAM enforcement DENY: service={0} action={1} resource={2} source={3}",
                    principal, ACTION, endpointArn, distributionArn);
        }
        return allowed;
    }

    /** The access key that signed the request, or null when the signature does not hold. */
    private String authenticate(Inbound request, String region) {
        // Lambda takes this header as the payload hash and never reads the body.
        String payloadHash = request.headers().get("X-Amz-Content-SHA256");
        if (isBlank(payloadHash)) {
            return null;
        }
        return authenticator.authenticate(new SigV4HttpRequestAuthenticator.Request(request.method(),
                signedPath(request.path()), request.query(), request.headers(), request.params(), payloadHash),
                SERVICE, region);
    }

    /**
     * The path as signers sign it, with dot segments resolved and empty segments dropped. Lambda
     * refuses a signature over the path as sent when the two differ.
     */
    static String signedPath(String path) {
        List<String> segments = new ArrayList<>();
        for (String segment : path.split("/")) {
            if (segment.equals("..")) {
                if (!segments.isEmpty()) {
                    segments.removeLast();
                }
            } else if (!segment.isEmpty() && !segment.equals(".")) {
                segments.add(segment);
            }
        }
        String first = path.startsWith("/") ? "/" : "";
        String last = path.endsWith("/") && !segments.isEmpty() ? "/" : "";
        return first + String.join("/", segments) + last;
    }

    private boolean authorize(String accessKeyId, RequestConnection connection, WebFunctionTarget target) {
        if (!config.services().iam().enforcementEnabled() || LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return true;
        }
        Optional<String> callerAccount = iamService.resolveAccountId(accessKeyId);
        if (callerAccount.isEmpty()) {
            return false;
        }
        boolean allowed = RequestScopes.callAs(callerAccount.get(), target.servingRegion(),
                () -> evaluate(accessKeyId, callerAccount.get(), connection, target));
        if (!allowed) {
            LOG.infov("IAM enforcement DENY: akid={0} action={1} resource={2}",
                    SigV4RequestValidator.sanitizeForLog(accessKeyId), ACTION, target.endpoint().endpointArn);
        }
        return allowed;
    }

    /**
     * Within one account the caller's policies or the function's resource policy can allow the
     * call, across accounts both have to, and an explicit deny in either refuses it. The context holds the keys the
     * connection gives the request ({@link IamConditionContextResolver#connectionContext}).
     */
    private boolean evaluate(String accessKeyId, String callerAccount, RequestConnection connection,
                             WebFunctionTarget target) {
        CallerContext caller = iamService.resolveCallerContext(accessKeyId, Instant.now());
        if (caller == null) {
            // A known credential with no policies to evaluate, as the enforcement filter treats it.
            return true;
        }
        List<List<String>> scpLevels = scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(callerAccount) : null;
        if (scpLevels != null) {
            caller = caller.withScpLevels(scpLevels);
        }
        Map<String, List<String>> context = resourceContext(target);
        context.putAll(IamConditionContextResolver.connectionContext(connection));
        Optional<CallerArns> callerArns = iamService.resolveCallerArns(accessKeyId);
        if (callerArns.isPresent()) {
            caller = caller.withPrincipalArn(callerArns.get().callerArn());
            callerArns.get().putPrincipalKeys(context);
        }
        String endpointArn = target.endpoint().endpointArn;
        Map<String, List<String>> effective = IamConditionContextResolver.withGlobalContext(
                context, endpointArn, target.servingRegion(), callerAccount, target.accountId());
        String policy = target.function().policy;
        ResourcePolicyDecision grant = evaluator.evaluateResourcePolicyFor(
                isBlank(policy) ? null : List.of(policy), RequestPrincipal.caller(callerArns.orElse(null)),
                ACTION, endpointArn, effective);
        ResourceAccountRelationship relationship = callerAccount.equals(target.accountId())
                ? ResourceAccountRelationship.SAME_ACCOUNT : ResourceAccountRelationship.CROSS_ACCOUNT;
        return evaluator.evaluateResolvedResourcePolicy(caller, grant, relationship, ACTION, endpointArn, effective)
                != Decision.DENY;
    }

    private static Map<String, List<String>> resourceContext(WebFunctionTarget target) {
        Map<String, List<String>> context = new HashMap<>(
                IamConditionContextResolver.storedContext(ACTION, target.endpoint()));
        String resourceTag = IamGlobalConditionKeys.tagKeyPrefix(ValueSource.RESOURCE_TAG);
        target.function().tags.forEach((key, value) -> context.put(resourceTag + key, List.of(value)));
        return context;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
