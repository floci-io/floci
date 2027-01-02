package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestOperationResolver.ResolvedOperation;
import io.floci.aws.core.common.auth.BearerTokens;
import io.floci.aws.core.common.auth.BedrockApiKeys;
import io.floci.aws.core.common.auth.SigV4AuthorizationHeader;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4aSignature;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.cloudtrail.S3DataEvents;
import io.floci.aws.services.cloudwatch.metrics.OtlpMetricsController;
import io.floci.aws.services.cloudwatch.metrics.PromQlController;
import io.floci.aws.services.dynamodb.DynamoDbConditionKeys;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.DocumentedAccessDenied;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Companion;
import io.floci.aws.services.iam.IamCloudTrailEvents;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.DecisionRecord;
import io.floci.aws.services.iam.IamPolicyEvaluator.Outcome;
import io.floci.aws.services.iam.IamPolicyEvaluator.PolicyLayer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Refusal;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.IamService.PresignedScope;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.aws.services.iam.PrincipalOrganization;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.ServicePrincipalKeys;
import io.floci.aws.services.iam.StsCloudTrailEvents;
import io.floci.aws.services.iam.TokenCreator;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.s3.S3CloudTrailEvents;
import io.floci.aws.services.s3.S3CloudTrailFilter;
import io.floci.aws.services.s3.S3ControlTagConditionKeys;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ScratchSpace;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.xml.XmlBuilder;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;

/**
 * JAX-RS filter that enforces IAM policies on every incoming request when
 * {@code floci.services.iam.enforcement-enabled = true}
 * ({@code FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true} in the environment).
 *
 * <p>Bypass rules (request is always allowed through):
 * <ul>
 *   <li>Enforcement is disabled (default)</li>
 *   <li>Access key is {@code "test"} (root/admin stand-in)</li>
 *   <li>Access key is a real credential this filter cannot map to policies, such as a session
 *       carrying no role ARN. An access key that exists nowhere or is inactive, an expired
 *       session, and an {@code Authorization} header with no readable credential are rejected,
 *       not bypassed.</li>
 *   <li>The action cannot be resolved (unknown mapping → permissive)</li>
 *   <li>The action is one botocore documents as needing no permission
 *       ({@link IamAuthorizedActions#needsNoPermission}): {@code sts:GetCallerIdentity} and
 *       {@code sts:GetSessionToken}. The key itself is still checked.</li>
 * </ul>
 *
 * <p>Authenticated temporary callers of {@code sts:GetFederationToken} are refused here with
 * the same operation-specific error as the handler, before policy evaluation. A
 * {@code GetSessionToken} session is refused the same way for an operation its credentials cannot
 * reach at all: any IAM operation when no MFA device minted the session, and any STS operation but
 * {@code AssumeRole} and {@code GetCallerIdentity}.
 *
 * <p>Evaluates the caller's identity policies, optional session policy, and optional
 * permissions boundary, as well as applicable resource policies via {@link ResourcePolicyProvider}.
 *
 * <p>Reads the signing credential from either the {@code Authorization} header or, for a
 * presigned URL, the {@code X-Amz-Credential} query parameter - both request shapes get the
 * same policy evaluation. A presigned POST form carries its credential in the multipart body,
 * which is unavailable at this JAX-RS filter stage; that shape is authorized separately via
 * {@link #authorizeAdditionalResource} once {@code S3Controller} has parsed the form fields.
 */
@Provider
@ApplicationScoped
public class IamEnforcementFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(IamEnforcementFilter.class);

    /** AWS's wording for a credential it does not recognise. */
    private static final String INVALID_SECURITY_TOKEN = "The security token included in the request is invalid.";

    /** S3's wording for an access key it does not recognise. */
    private static final String S3_INVALID_ACCESS_KEY_ID =
            "The AWS Access Key Id you provided does not exist in our records.";

    /**
     * AWS's wording for temporary credentials past their expiration, shared with an operation that
     * finds the session gone after this filter has let the request through.
     */
    public static final String EXPIRED_TOKEN = "The security token included in the request has expired.";

    /** S3's wording for the same. */
    private static final String S3_EXPIRED_TOKEN = "The provided token has expired.";

    /** AWS's wording for a signature that does not follow its format. */
    private static final String INCOMPLETE_SIGNATURE = "The request signature does not conform to AWS standards.";
    // The operation the request was matched to ("s3:ListObjectsV2"), which names the CloudTrail event of a denial.
    static final String RESOLVED_OPERATION_PROPERTY = "floci.iam.resolvedOperation";
    // The operation and action the request's route maps to, once a handler asked for them (servedRoute).
    private static final String SERVED_ROUTE_PROPERTY = "floci.iam.servedRoute";
    // Set when the request's key is the bare account-root key, which decidedInOwnAccount reads.
    private static final String ACCOUNT_ROOT_KEY_PROPERTY = "floci.iam.accountRootKey";
    // The resource policies resolved for the request, by credential scope, action and resource.
    private static final String RESOLVED_POLICIES_PROPERTY = "floci.iam.resolvedPolicies";

    /** The request's own error code for a refusal of another service's, while that service's request is checked. */
    private static final String REFUSED_USE_CODE = "floci.iam.refusedUseCode";

    private static final String ACCESS_DENIED = "AccessDeniedException";

    /** The IAM User Guide's "Troubleshoot SigV4" wording for an empty header. */
    private static final String EMPTY_AUTHORIZATION = "Authorization header cannot be empty.";

    /** The same guide's wording for a SigV4 header without its credential. */
    private static final String MISSING_CREDENTIAL = "Authorization header requires 'Credential' parameter.";

    /** AWS's wording for a request that carries no credentials at all. */
    private static final String MISSING_AUTHENTICATION_TOKEN =
            "The request must contain a valid AWS access key ID or X.509 certificate.";

    /** S3 Control's refusal of a caller the account it names does not authorize, which an unsigned one is not. */
    private static final String S3_CONTROL_ANONYMOUS_DENIAL = "Access Denied";

    /**
     * Endpoints AWS serves only to a request signed with Signature Version 4, which CloudWatch's OTLP and PromQL
     * endpoints are: "Requests must be signed with AWS Signature Version 4 using monitoring as the service name".
     */
    private static final Set<Class<?>> SIGV4_ONLY = Set.of(OtlpMetricsController.class, PromQlController.class);

    private final EmulatorConfig config;
    private final AccountResolver accountResolver;
    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final IamActionRegistry actionRegistry;
    private final AwsQueryServiceResolver queryServiceResolver;
    private final ResourceArnBuilder arnBuilder;
    private final RequestContext requestContext;
    private final IamConditionContextResolver conditionContextResolver;
    private final CloudTrailService cloudTrailService;
    private final CurrentVertxRequest currentVertxRequest;
    private final ResolvedServiceCatalog catalog;
    private final Instance<ScpProvider> scpProvider;
    private final SessionAccountLookup sessionAccountLookup;
    private final Instance<ResourcePolicyProvider> resourcePolicyProviders;
    private final Instance<PassedRoleLookup> passedRoleLookups;
    /** The clock {@link IamService} measures session expiry on, so both read the same time. */
    private final Clock clock;
    private final ResourceInfo resourceInfo;
    private final Instance<S3Service> s3ServiceProvider;
    /** The VPC endpoint a request is made through, or null for a filter that routes none. */
    private final RequestEndpoints requestEndpoints;
    private final RequestOperationResolver operationResolver;

    @Inject
    public IamEnforcementFilter(EmulatorConfig config,
                                AccountResolver accountResolver,
                                IamService iamService,
                                IamPolicyEvaluator evaluator,
                                IamActionRegistry actionRegistry,
                                AwsQueryServiceResolver queryServiceResolver,
                                ResourceArnBuilder arnBuilder,
                                RequestContext requestContext,
                                IamConditionContextResolver conditionContextResolver,
                                CloudTrailService cloudTrailService,
                                CurrentVertxRequest currentVertxRequest,
                                ResolvedServiceCatalog catalog,
                                Instance<ScpProvider> scpProvider,
                                SessionAccountLookup sessionAccountLookup,
                                Instance<ResourcePolicyProvider> resourcePolicyProviders,
                                Instance<PassedRoleLookup> passedRoleLookups,
                                Clock clock,
                                @Context ResourceInfo resourceInfo,
                                Instance<S3Service> s3ServiceProvider,
                                RequestEndpoints requestEndpoints) {
        this.config = config;
        this.accountResolver = accountResolver;
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.actionRegistry = actionRegistry;
        this.queryServiceResolver = queryServiceResolver;
        this.arnBuilder = arnBuilder;
        this.requestContext = requestContext;
        this.conditionContextResolver = conditionContextResolver;
        this.cloudTrailService = cloudTrailService;
        this.currentVertxRequest = currentVertxRequest;
        this.catalog = catalog;
        this.scpProvider = scpProvider;
        this.sessionAccountLookup = sessionAccountLookup;
        this.resourcePolicyProviders = resourcePolicyProviders;
        this.passedRoleLookups = passedRoleLookups;
        this.clock = clock;
        this.resourceInfo = resourceInfo;
        this.s3ServiceProvider = s3ServiceProvider;
        this.requestEndpoints = requestEndpoints;
        this.operationResolver =
                new RequestOperationResolver(actionRegistry, queryServiceResolver, arnBuilder, catalog);
    }

    /** Package-private constructor for callers predating s3ServiceProvider. */
    IamEnforcementFilter(EmulatorConfig config,
                         AccountResolver accountResolver,
                         IamService iamService,
                         IamPolicyEvaluator evaluator,
                         IamActionRegistry actionRegistry,
                         AwsQueryServiceResolver queryServiceResolver,
                         ResourceArnBuilder arnBuilder,
                         RequestContext requestContext,
                         IamConditionContextResolver conditionContextResolver,
                         CloudTrailService cloudTrailService,
                         CurrentVertxRequest currentVertxRequest,
                         ResolvedServiceCatalog catalog,
                         Instance<ScpProvider> scpProvider,
                         SessionAccountLookup sessionAccountLookup,
                         Instance<ResourcePolicyProvider> resourcePolicyProviders,
                         Instance<PassedRoleLookup> passedRoleLookups,
                         Clock clock,
                         ResourceInfo resourceInfo) {
        this(config, accountResolver, iamService, evaluator, actionRegistry,
                queryServiceResolver, arnBuilder, requestContext,
                conditionContextResolver, cloudTrailService, currentVertxRequest, catalog,
                scpProvider, sessionAccountLookup, resourcePolicyProviders, passedRoleLookups, clock, resourceInfo,
                null, null);
    }

    /** Package-private constructor for callers predating Query dispatch-aware enforcement. */
    IamEnforcementFilter(EmulatorConfig config,
                         AccountResolver accountResolver,
                         IamService iamService,
                         IamPolicyEvaluator evaluator,
                         IamActionRegistry actionRegistry,
                         ResourceArnBuilder arnBuilder,
                         RequestContext requestContext,
                         IamConditionContextResolver conditionContextResolver,
                         CloudTrailService cloudTrailService,
                         CurrentVertxRequest currentVertxRequest,
                         ResolvedServiceCatalog catalog,
                         Instance<ScpProvider> scpProvider,
                         SessionAccountLookup sessionAccountLookup,
                         Instance<ResourcePolicyProvider> resourcePolicyProviders) {
        this(config, accountResolver, iamService, evaluator, actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext,
                conditionContextResolver, cloudTrailService, currentVertxRequest, catalog,
                scpProvider, sessionAccountLookup, resourcePolicyProviders, null, Clock.systemUTC(), null, null, null);
    }

    /** Package-private constructor for callers predating resourcePolicyProviders. */
    IamEnforcementFilter(EmulatorConfig config,
                         AccountResolver accountResolver,
                         IamService iamService,
                         IamPolicyEvaluator evaluator,
                         IamActionRegistry actionRegistry,
                         ResourceArnBuilder arnBuilder,
                         RequestContext requestContext,
                         IamConditionContextResolver conditionContextResolver,
                         CloudTrailService cloudTrailService,
                         CurrentVertxRequest currentVertxRequest,
                         ResolvedServiceCatalog catalog,
                         Instance<ScpProvider> scpProvider,
                         SessionAccountLookup sessionAccountLookup) {
        this(config, accountResolver, iamService, evaluator, actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext,
                conditionContextResolver, cloudTrailService, currentVertxRequest, catalog,
                scpProvider, sessionAccountLookup, null, null, Clock.systemUTC(), null, null, null);
    }

    /** Package-private constructor for testing with S3Service. */
    IamEnforcementFilter(EmulatorConfig config,
                         AccountResolver accountResolver,
                         IamService iamService,
                         IamPolicyEvaluator evaluator,
                         IamActionRegistry actionRegistry,
                         ResourceArnBuilder arnBuilder,
                         RequestContext requestContext,
                         IamConditionContextResolver conditionContextResolver,
                         CloudTrailService cloudTrailService,
                         CurrentVertxRequest currentVertxRequest,
                         ResolvedServiceCatalog catalog,
                         Instance<ScpProvider> scpProvider,
                         SessionAccountLookup sessionAccountLookup,
                         Instance<ResourcePolicyProvider> resourcePolicyProviders,
                         Instance<S3Service> s3ServiceProvider) {
        this(config, accountResolver, iamService, evaluator, actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext,
                conditionContextResolver, cloudTrailService, currentVertxRequest, catalog,
                scpProvider, sessionAccountLookup, resourcePolicyProviders, null, Clock.systemUTC(), null,
                s3ServiceProvider, null);
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        ProtocolClaim rpcV2Route = operationResolver.rpcV2RouteClaim(ctx, resourceInfo);
        if (rpcV2Route != null) {
            // The claim filter runs before routing and can leave a call this endpoint serves
            // unclaimed, as an unrecognised smithy-protocol value does. Every check below that reads
            // the claim has to see the call that runs: unclaimed, an unsigned one would pass as REST.
            ctx.setProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY, rpcV2Route);
        }

        String auth = ctx.getHeaderString("Authorization");
        boolean emptyHeader = auth != null && auth.isBlank();
        if (auth == null || emptyHeader) {
            auth = requestAuthorization(null, ctx.getUriInfo().getQueryParameters());
        }
        if (resourceInfo != null && SIGV4_ONLY.contains(resourceInfo.getResourceClass())
                && (auth == null || !claimsSigV4(auth))) {
            ctx.abortWith(AwsProtocolClaimFilter.errorResponse(403, "MissingAuthenticationTokenException",
                    "Request is missing Authentication Token"));
            return;
        }
        if (auth == null) {
            if (emptyHeader) {
                // An empty header is not a missing one: "Authorization header cannot be empty" is
                // among the failures the IAM User Guide's "Troubleshoot SigV4" lists.
                refuseUnreadableCredential(ctx, "");
            } else {
                refuseUnsignedManagementCall(ctx);
            }
            return;
        }

        // An Amazon Bedrock API key the account filter read is the credential it stands for, signed for Bedrock, on a
        // route that takes one; anywhere else it is a bearer token like any other.
        BedrockApiKeys.ApiKey apiKey = ctx.getProperty(BedrockApiKeys.PROPERTY) instanceof BedrockApiKeys.ApiKey key
                && apiKeyRoute(ctx) != null ? key : null;
        String akid = apiKey != null ? apiKey.accessKeyId() : accountResolver.extractAccessKeyId(auth);
        if (LEGACY_ACCESS_KEY_ID.equals(akid)) {
            return; // root bypass
        }

        String rawScope = apiKey != null ? BedrockApiKeys.SIGNING_NAME
                : akid == null ? null : extractCredentialScope(auth);
        if (rawScope == null) {
            refuseUnreadableCredential(ctx, auth);
            return;
        }
        // Move a signing name that is no namespace (iotdata, monitoring) to the namespace it is authorized
        // under before anything keyed by scope runs: action routes, ARN building and condition keys all
        // match the namespace, so the name would resolve to no action and be allowed through unchecked.
        String claimedScope = catalog.canonicalCredentialScope(rawScope);
        ResolvedOperation resolvedOperation = operationResolver.resolve(auth, claimedScope, ctx, resourceInfo);
        ctx.setProperty(RESOLVED_OPERATION_PROPERTY, resolvedOperation.operation());
        String credentialScope = resolvedOperation.credentialScope();
        String action = resolvedOperation.action();
        boolean documentedRoute = IamActionRegistry.takenByDocumentedRoute(credentialScope, ctx);
        if (documentedRoute) {
            // Another API's request (Glue's Iceberg REST endpoint takes Apache Iceberg's) carries none of the
            // operation's members in its body, so none is read from it: not its resources, condition keys, tags or
            // roles. Its route may still locate some in its own path or query (S3 Tables' {prefix}).
            IamConditionContextResolver.readNoMembers(ctx);
        }
        if (catalog.servesRestXml(credentialScope)) {
            // A REST-XML service's body is XML or an object's payload, which no JSON reader parses: it stays unread,
            // so an S3 upload streams to storage rather than sitting in memory while its resources are read.
            IamConditionContextResolver.readNoJsonBody(ctx);
        }
        ResolvedOperation unmodeledRoute = action == null ? operationResolver.unmodeledRoute(ctx, resourceInfo) : null;
        if (action == null) {
            if (!"OPTIONS".equalsIgnoreCase(ctx.getMethod())
                    && iamService.presignedScope(akid).isPresent()) {
                ctx.abortWith(accessDeniedForRequest("Unknown", credentialScope, ctx));
                return;
            }
            if (!isRpcCall(ctx) && unmodeledRoute == null) {
                return; // REST route that maps no action → ALLOW, as an unsigned REST request is
            }
        }

        String region = requestRegion();
        String accountId = requestContext.getAccountId() == null
                ? accountResolver.resolve(auth)
                : requestContext.getAccountId();

        // A long-term API key's id stands for the key only where the key itself was presented: a signature
        // naming it carries a key IAM does not hold.
        if (apiKey == null && iamService.isApiKeyId(akid)) {
            LOG.debugv("Rejecting request signed with an API key''s id {0}", loggable(akid));
            ctx.abortWith(unrecognizedClientResponse(credentialScope, ctx));
            return;
        }
        // The key is checked before the action is used: an API call needs a usable key whatever it
        // asks for, even one that needs no permission, such as GetCallerIdentity. A bare 12-digit
        // account-id key is floci's account-root principal, never an IAM user's key.
        boolean accountRootKey = akid.equals(accountId);
        if (!accountRootKey && iamService.isInactiveAccessKey(akid)) {
            LOG.debugv("Rejecting request signed with an inactive access key id {0}", loggable(akid));
            ctx.abortWith(unrecognizedClientResponse(credentialScope, ctx));
            return;
        }
        // Both lookups are asked about one moment, so a session that expires between them is not
        // deleted and then answered as a key that exists nowhere.
        Instant now = clock.instant();
        if (iamService.isExpiredSession(akid, now)) {
            LOG.debugv("Rejecting request signed with an expired session {0}", loggable(akid));
            ctx.abortWith(expiredTokenResponse(credentialScope, ctx));
            return;
        }
        CallerContext caller = iamService.resolveCallerContext(akid, now);
        Optional<ServicePrincipalKeys.Key> serviceKey = iamService.servicePrincipalKey(akid);
        if (caller == null && !accountRootKey && serviceKey.isEmpty() && !iamService.isKnownAccessKey(akid)) {
            // No such credential anywhere. Enforcement is on and the caller is unauthenticated,
            // so allowing it would hand an arbitrary access key id every permission there is.
            LOG.debugv("Rejecting request signed with an unknown access key id {0}", loggable(akid));
            ctx.abortWith(unrecognizedClientResponse(credentialScope, ctx));
            return;
        }
        if (serviceKey.isPresent()) {
            decideServiceCall(ctx, serviceKey.get(), action, credentialScope, resolvedOperation.operation(), region,
                    accountId);
            return;
        }
        if (unmodeledRoute != null) {
            LOG.infov("IAM enforcement DENY: akid={0}, no {1} operation is sent with {2} on this path",
                    loggable(akid), unmodeledRoute.credentialScope(), ctx.getMethod());
            ctx.abortWith(methodNotAllowedRestResponse(catalog.servesRestXml(unmodeledRoute.credentialScope())));
            return;
        }
        if (action == null) {
            return; // unknown action → ALLOW for ordinary credentials (permissive)
        }
        // A request two operations' routes take alike, as one naming two of S3's sub-resources, runs as whichever its
        // handler picks, so it is refused rather than checked as one of them.
        if (!isRpcCall(ctx) && IamActionRegistry.ambiguousRoute(credentialScope, ctx)) {
            LOG.infov("IAM enforcement DENY: akid={0} action={1}, a request two operations'' routes take alike",
                    loggable(akid), action);
            ctx.abortWith(accessDeniedForRequest(action, credentialScope, ctx));
            return;
        }
        if (IamAuthorizedActions.needsNoPermission(action)) {
            return; // no policy decides it, an explicit deny included
        }

        // What a GetSessionToken session may reach is narrower than its policies, and the refusal
        // is the credential's rather than any statement's, as is that of an operation
        // no temporary credential may call. Only IAM and STS actions can earn it, and both services
        // answer in the Query envelope.
        Optional<String> sessionTokenRefusal = iamService.sessionTokenRefusal(akid, action);
        if (sessionTokenRefusal.isPresent()) {
            String sessionCaller = callerArn(iamService.resolveCallerArns(akid).orElse(null), accountId, akid);
            LOG.infov("IAM enforcement DENY: akid={0} caller={1} action={2}, which its session credential cannot"
                    + " call", loggable(akid), loggable(sessionCaller), loggable(action));
            abortIamAware(ctx, queryXmlAccessDenied(sessionTokenRefusal.get()), akid, action, credentialScope,
                    region);
            return;
        }

        // Service control policies from the caller's organization, when the Organizations
        // service is present and SCP enforcement is enabled. Resolved lazily via Instance
        // to avoid a hard IAM → Organizations dependency.
        //
        // Both flags are opt-in, and effectiveScpLevels returns null immediately when SCP enforcement is off.
        List<List<String>> scpLevels = scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(accountId)
                : null;

        boolean accountRootPrincipal = false;
        if (caller == null) {
            if (!accountRootKey) {
                // A real credential this filter cannot map to policies, such as a session Floci mints
                // for its own presigned URLs with no policy to scope it. Denying it would reject an
                // authenticated caller.
                return;
            }
            // A bare 12-digit account-id key is floci's account-root principal: not a registered IAM identity
            // (resolveCallerContext → null), and decided as the account's root, which no identity policy limits but
            // every other policy does. The IAM User Guide: "you can specify the root user as the principal in a
            // resource-based policy or an ACL. [...] the root user is affected by SCPs and RCPs for the account". The
            // policy of a VPC endpoint the request was made through limits it too, the AWS PrivateLink guide giving
            // it control of "which AWS principals can use the endpoint", and a resource of another account is
            // decided across accounts, its own policy having to grant the root (decidedInOwnAccount).
            caller = CallerContext.accountRoot();
            accountRootPrincipal = true;
            ctx.setProperty(ACCOUNT_ROOT_KEY_PROPERTY, Boolean.TRUE);
        }
        if (scpLevels != null) {
            caller = caller.withScpLevels(scpLevels);
        }

        // A request made through an access point is checked on each resource's through it too, which the access
        // point's policy decides (AccessPointRequests#through).
        List<String> resources = AccessPointRequests.through(resolvedOperation.operation(),
                resolveResourceArns(credentialScope, action,
                        targetResources(credentialScope, resolvedOperation.operation(), ctx, region, accountId)),
                requestContext.getS3AccessPointArn());

        boolean restXml = catalog.servesRestXml(credentialScope);
        Optional<PresignedScope> presignedScope = iamService.presignedScope(akid);
        if (presignedScope.isPresent()) {
            PresignedScope scope = presignedScope.get();
            // IAM's resource glob treats * and ? in object keys as patterns. An internal URL
            // credential is narrower: it may authorize only its literal object and action, which the
            // request's resources name as its service reads it (an S3 key keeps the slashes it was
            // sent with, as S3's own reading of it gives them). That
            // action is never a version action: a generated URL signs only its X-Amz-* parameters,
            // so it names no versionId, and PreSignedUrlFilter refuses one appended to it as a
            // signature mismatch before this check.
            if (!scope.action().equals(action) || resources.isEmpty()
                    || resources.stream().anyMatch(resource -> !scope.resourceArn().equals(resource))) {
                ctx.abortWith(accessDeniedForRequest(action, credentialScope, ctx));
                return;
            }
            // An object created with an ACL, tags, a retention period or a legal hold also needs
            // that setting's own action (S3ObjectActions#settingActions), the tags' from the tag-on-create
            // table (TagOnCreate). Generated URLs grant only their object operation (and GetObject for
            // conditional writes), so such an unsigned header must not add permissions to the scoped session.
            List<String> creationActions = new ArrayList<>(
                    S3ObjectActions.settingActions(resolvedOperation.operation(), ctx::getHeaderString));
            TagOnCreate.of(resolvedOperation.operation(), ctx, restXml)
                    .ifPresent(tagging -> creationActions.addAll(tagging.actions()));
            if (!creationActions.isEmpty()) {
                ctx.abortWith(accessDeniedForRequest(creationActions.getFirst(), credentialScope, ctx));
                return;
            }
        }

        // A policy on the encryption keys would refuse this for keys it cannot have: the handler answers it.
        if (conditionContextResolver.namesUploadNotHeld(ctx)) {
            return;
        }

        Map<String, List<String>> conditionContext = conditionContextResolver.resolve(credentialScope, action, ctx);
        // A request naming several resources is authorized once per resource, as on AWS, so a
        // permitted first target cannot carry later targets that the policy does not allow. A request
        // whose entries AWS authorizes one by one (PutEvents) is checked once per entry, with its own keys.
        List<Map<String, List<String>>> remainingTargets = withEntries(
                conditionContextResolver.resolveRemainingTargets(credentialScope, action, ctx),
                conditionContextResolver.entryContexts(action, ctx, conditionContext));

        // aws:PrincipalArn is populated for every principal this filter can identify — IAM users,
        // assumed-role sessions (as the ARN of the role that was assumed, as AWS reports it), and now
        // the synthesized account-root principal above, using AWS's own root ARN shape
        // (arn:aws:iam::<account>:root). Real AWS populates this key for the
        // root user, so a DenyRootUser guardrail keyed on it must fire against floci's account-root
        // stand-in the same way it enforces SCPs against it (the account-root SCP change above);
        // leaving it absent here would have made the two forms of root enforcement inconsistent.
        // The session ARN stays the caller's principal for matching a resource policy's Principal.
        Optional<CallerArns> callerArns = accountRootPrincipal
                ? Optional.of(accountRootArns(accountId))
                : iamService.resolveCallerArns(akid);
        callerArns = callerArns.map(arns -> withPresentedDevice(arns, action, ctx, akid));
        if (callerArns.isPresent()) {
            caller = caller.withPrincipalArn(callerArns.get().callerArn());
            conditionContext = conditionContext == null ? new HashMap<>() : new HashMap<>(conditionContext);
            callerArns.get().putPrincipalKeys(conditionContext);
        }
        List<Companion> companions = companions(resolvedOperation.operation(), documentedRoute, ctx);
        conditionContext = withCarriedValues(companions, action, ctx, conditionContext);
        // Internal transfers bypass customer policies only for a registered session scope in a tagged bucket.
        if (isScratchTransfer(ctx, credentialScope, action, resources, akid, callerArns.orElse(null))) {
            return;
        }
        // A create that carries tags is checked with them where its own action takes them, as the tagging
        // action it also needs is (see TagOnCreate); keys the service's own resolver gives are kept.
        Optional<TagOnCreate.Tagging> tagOnCreate;
        try {
            tagOnCreate = TagOnCreate.of(resolvedOperation.operation(), ctx, restXml);
        } catch (AwsException e) {
            if (!restXml || "s3".equals(credentialScope)) {
                throw e;
            }
            ctx.abortWith(ProtocolErrorResponses.queryXml(e.getErrorCode(), e.getMessage(), e.getHttpStatus()));
            return;
        }
        List<Map<String, List<String>>> requestTags = tagOnCreate.filter(TagOnCreate.Tagging::requestTags)
                .map(TagOnCreate::requestTagContexts).orElse(List.of());
        Map<String, List<String>> ownContext = conditionContext;
        Optional<CallerArns> ownCaller = callerArns;
        Function<List<Map<String, List<String>>>, List<Map<String, List<String>>>> withTargets = tags -> {
            List<Map<String, List<String>>> contexts = IamConditionContextResolver.withRequestTags(ownContext, tags);
            for (Map<String, List<String>> target : remainingTargets) {
                Map<String, List<String>> targetContext = new HashMap<>(target);
                ownCaller.ifPresent(arns -> arns.putPrincipalKeys(targetContext));
                contexts.addAll(IamConditionContextResolver.withRequestTags(
                        withCarriedValues(companions, action, ctx, targetContext), tags));
            }
            return contexts;
        };
        List<Map<String, List<String>>> targetContexts = withTargets.apply(requestTags);

        RequestPrincipal principal = RequestPrincipal.caller(callerArns.orElse(null));
        if (apiKey != null && abortIfApiKeyDenied(ctx, caller, principal, callerArns.orElse(null), apiKey, action,
                credentialScope, region, accountId, akid)) {
            return;
        }
        // An operation AWS authorizes by actions its request's parts each take (KMS's ReEncrypt, kms:ReEncryptFrom on
        // the key it decrypts with and kms:ReEncryptTo on the one it encrypts with; each of a DynamoDB transaction's
        // items and each PartiQL statement, by its own) is checked as each on what the table gives it, with that
        // part's condition keys, not as the operation's own; one naming nothing of any is checked as its own on *,
        // with each action the table checks on the same resources as its own (RequestResources#checkedWith).
        // The operation's own action, where it is one of those, is checked as it would be alone, with the request's
        // tags and carried values, and its resources are the ones the checks after it (the tagging action a create
        // also needs, a companion, a forwarded action) are made on. A part taking a key of whether the parts are
        // checked on the same resource (kms:ReEncryptOnSameKey) has it from the resources of all of them.
        List<String> granted = grantedResources(ctx, caller, principal, action, credentialScope,
                resolvedOperation.operation(), resources, targetContexts, region, accountId, akid);
        if (granted == null) {
            return;
        }
        List<String> checkedOn = granted;
        List<String> actedOn = granted;
        if (RequestResources.checkedByParts(resolvedOperation.operation())) {
            List<RequestResources.Target> targets = arnBuilder.targets(credentialScope, resolvedOperation.operation(),
                    ctx, region, accountId, requestPartition());
            if (targets.isEmpty()) {
                targets = RequestResources.checkedWith(resolvedOperation.operation(), action).stream()
                        .map(checked -> new RequestResources.Target(checked, List.of("*"), null)).toList();
            }
            Set<String> ownResources = new LinkedHashSet<>();
            List<List<String>> partResources = new ArrayList<>();
            for (RequestResources.Target target : targets) {
                partResources.add(resolveResourceArns(credentialScope, target.action(), target.resources()));
            }
            for (int index = 0; index < targets.size(); index++) {
                RequestResources.Target target = targets.get(index);
                List<String> targetResources = partResources.get(index);
                List<Map<String, List<String>>> contexts;
                if (target.action().equals(action) && target.element() == null) {
                    contexts = targetContexts;
                    ownResources.addAll(targetResources);
                } else {
                    Map<String, List<String>> resolved = conditionContextResolver.resolvePart(credentialScope,
                            target.action(), resolvedOperation.operation(), ctx, target.element(), region);
                    Map<String, List<String>> partContext = resolved == null ? new HashMap<>()
                            : new HashMap<>(resolved);
                    callerArns.ifPresent(arns -> arns.putPrincipalKeys(partContext));
                    contexts = List.of(partContext);
                }
                contexts = IamConditionContextResolver.withSameResourceKeys(contexts, target.action(), partResources);
                if (abortIfDenied(ctx, caller, principal, target.action(), action, credentialScope, targetResources,
                        contexts, region, accountId, akid)) {
                    return;
                }
            }
            if (!ownResources.isEmpty()) {
                checkedOn = List.copyOf(ownResources);
            }
            actedOn = Stream.concat(granted.stream(), partResources.stream().flatMap(List::stream)).distinct()
                    .toList();
        } else {
            // Each tag specification's tags on the resources of its type (TagOnCreate#ownChecks).
            List<TagOnCreate.OwnCheck> ownChecks = tagOnCreate.filter(TagOnCreate.Tagging::requestTags)
                    .map(tagging -> TagOnCreate.ownChecks(tagging, resolvedOperation.operation(), requestPartition(),
                            region, accountId, granted, RequestResources.created(resolvedOperation.operation(), ctx,
                                    requestPartition(), region, accountId,
                                    IamActionRegistry.pathLabels(credentialScope, ctx))))
                    .orElse(List.of(new TagOnCreate.OwnCheck(granted, List.of())));
            // Each entry AWS authorizes on its own (PutEvents') is checked on the resources it alone names, with its
            // own keys, so an entry is not checked on the event bus another entry is published to.
            List<List<String>> entryResources = arnBuilder.eachEntryResources(credentialScope,
                    resolvedOperation.operation(), action, ctx, region, accountId, requestPartition());
            for (TagOnCreate.OwnCheck check : ownChecks) {
                List<Map<String, List<String>>> contexts = withTargets.apply(check.requestTags());
                if (entryResources != null && contexts.size() == entryResources.size()) {
                    for (int entry = 0; entry < contexts.size(); entry++) {
                        if (abortIfDenied(ctx, caller, principal, action, credentialScope, entryResources.get(entry),
                                List.of(contexts.get(entry)), region, accountId, akid)) {
                            return;
                        }
                    }
                } else if (abortIfDenied(ctx, caller, principal, action, credentialScope, check.resources(),
                        contexts, region, accountId, akid)) {
                    return;
                }
            }
        }
        // The keys a forwarded call carries are those the request's own resources were decided on, whatever the
        // checks after them are decided on, as the filter's forwarded checks and the deferred ones read them.
        requestContext.settleForwardedConnectionKeys();
        if (abortIfRolePassDenied(ctx, caller, principal, callerArns.orElse(null), action,
                resolvedOperation.operation(), credentialScope, region, regionCalled(action, resources, region),
                accountId, akid)) {
            return;
        }
        if (abortIfConnectorPassDenied(ctx, caller, callerArns.orElse(null), resolvedOperation.operation(),
                region, accountId, akid)) {
            return;
        }
        if (abortIfForwardedDenied(ctx, caller, principal, callerArns.orElse(null), action,
                resolvedOperation.operation(), credentialScope, checkedOn, region, accountId, akid)) {
            return;
        }
        if (abortIfHeldUseDenied(ctx, caller, principal, callerArns.orElse(null), action,
                resolvedOperation.operation(), credentialScope, actedOn, region, accountId, akid)) {
            return;
        }
        if (abortIfNamedUseDenied(ctx, caller, principal, callerArns.orElse(null), action,
                resolvedOperation.operation(), credentialScope, region, accountId, akid)) {
            return;
        }
        if (abortIfLaunchDenied(ctx, caller, principal, callerArns.orElse(null), action,
                resolvedOperation.operation(), credentialScope, region, accountId, akid)) {
            return;
        }
        if (abortIfRoutedDenied(ctx, caller, principal, action, resolvedOperation.operation(), credentialScope,
                targetContexts, region, accountId, akid)) {
            return;
        }
        if (tagOnCreate.isPresent() && abortIfTagOnCreateDenied(ctx, caller, principal, callerArns.orElse(null),
                action, resolvedOperation.operation(), tagOnCreate.get(), ownContext, credentialScope, checkedOn,
                region, accountId, akid)) {
            return;
        }
        // An operation setting a value needs the action the generated table gives it for that as well, on the
        // resources the operation is checked on and with its keys: an AssumeRole passing a SourceIdentity, or made
        // by a session carrying one, needs sts:SetSourceIdentity, since "to specify a source identity, principals
        // (IAM users and roles) must have permissions to sts:SetSourceIdentity", and when chaining it is "required in
        // both the permissions policy of the principal who is assuming the role and in the role trust policy".
        // A caller that is itself a role session needs it of its own permissions as well, a trust policy naming its
        // role not standing in for them, when the table says so (Companion#callerPolicyWhenChained). One the table
        // gives every request of the operation is checked whatever the request sets (Companion#always): a PromQL
        // query needs cloudwatch:ListMetrics beside cloudwatch:GetMetricData. One taking resource types of its own
        // is checked on the resources of those types the operation acts on or else creates (Companion#types): an
        // S3 Tables Iceberg createTable needs s3tables:PutTableData on the table it creates, not on its bucket.
        // A member sent in a header is read from it, to one of the companion's values where it names any
        // (Companion#setIn): an S3 CreateBucket with x-amz-bucket-object-lock-enabled true needs
        // s3:PutBucketObjectLockConfiguration. One needed on a copy's source is checked where the source's read is,
        // and one needed for what a copy carries over from its source where the copy reads the source. One checked on
        // * (Companion#anyResource) is so checked whatever the operation acts on, with the keys the request carries
        // for it: a CodeArtifact GetAuthorizationToken needs sts:GetServiceBearerToken. A member at a path into the
        // body, or a label of the URI, is set when the request gives it a value, one of the companion's values where
        // it names any (Companion#readsPath): a Bedrock organization's storage for openai needs
        // organizations:DescribeOrganization. One checked on what members name (Companion#on) is checked on each ARN
        // of its types the request gives there, and on nothing else: a Rerank needs bedrock:InvokeModel on its
        // reranker model. A key of the OpenAPI definition the request imports is set where the definition gives it
        // (Companion#readsDefinition): an ImportRestApi giving a resource policy needs apigateway:UpdateRestApiPolicy.
        // One a resource's record calls for (Companion#held) is checked on each resource the request acts on whose
        // record, as its service keeps it, holds a value there, or with types on what it holds there of them: a
        // PublishPortal needs apigateway:GetPortalProduct on the products its portal includes. One a flag of the
        // request calls for as well is so checked only where the request sets it: an RDS DeleteDBCluster setting
        // DeleteDBInstances needs rds:DeleteDBInstance on each DB instance its cluster holds. One checked on a key's
        // resource (Companion#keyResource) is checked on what the request names where that key reads it, as the key
        // reads it: a Converse applying a guardrail needs bedrock:ApplyGuardrail on that guardrail. One checked in the
        // Region a value names (Companion#regions) is checked on the operation's resource of its types in that Region,
        // with the keys the request carries for it: a CreateEmailIdentity replicating a parent identity's signing key
        // needs ses:ReplicateEmailIdentityDkimSigningKey on the parent identity, with ses:ReplicaRegion its own Region.
        boolean roleSession = callerArns.map(arns -> CallerArns.TYPE_ASSUMED_ROLE.equals(arns.principalType()))
                .orElse(false);
        for (Companion companion : companions) {
            if (companion.held() != null) {
                List<String> given = companion.member() == null ? List.of()
                        : IamConditionContextResolver.requestValues(credentialScope, companion.member(), ctx);
                if (companion.member() != null && (companion.values().isEmpty() ? given.isEmpty()
                        : !companion.setTo(given))) {
                    continue;
                }
                List<String> heldOn = heldBy(companion, checkedOn, arnBuilder::storedResourceArns);
                if (!heldOn.isEmpty() && (companion.anyResource()
                        ? abortIfAnywhereDenied(ctx, caller, principal, callerArns.orElse(null), companion, action,
                                credentialScope, region, accountId, akid)
                        : abortIfDenied(ctx, caller, principal, companion.action(), action, credentialScope, heldOn,
                                withCompanionKeys(targetContexts, companion, credentialScope, ctx, region), region,
                                accountId, akid))) {
                    return;
                }
                continue;
            }
            if (companion.keyResource() != null) {
                // The resource a key holds the ARN of, where the request names it: the guardrail a Converse applies.
                List<String> keyed = IamConditionContextResolver.placedResourceArns(resolvedOperation.operation(),
                        companion.keyResource(), path -> IamConditionContextResolver.requestValues(credentialScope,
                                path, ctx), requestPartition(), region, accountId);
                if (!keyed.isEmpty() && abortIfDenied(ctx, caller, principal, companion.action(), action,
                        credentialScope, keyed, targetContexts, region, accountId, akid)) {
                    return;
                }
                continue;
            }
            if (companion.member() == null && !companion.always() || companion.source() || companion.copied()) {
                continue;
            }
            boolean sets = companion.always() || (!companion.memberTypes().isEmpty()
                    ? !RequestResources.namedIn(resolvedOperation.operation(), action, companion.memberTypes(),
                            List.of(companion.member()), credentialScope, ctx).isEmpty()
                    : companion.header() != null ? companion.setIn(ctx::getHeaderString)
                    : companion.readsPath() ? companion.givenIn(RequestResources.routedValues(
                            resolvedOperation.operation(), companion.member(), credentialScope, ctx))
                    : companion.readsDefinition() ? PassedRoles.importedDefinitionHolds(resolvedOperation.operation(),
                            companion.member(), ctx, lookupsFor(accountId, region))
                    : !companion.values().isEmpty() ? companion.setTo(IamConditionContextResolver.requestValues(
                            credentialScope, companion.member(), ctx))
                    : IamConditionContextResolver.namesMember(ctx, companion.member()))
                    || (conditionContext != null && companion.carried() != null
                    && conditionContext.containsKey(companion.carried()));
            if (companion.checkedInRegions()) {
                List<String> named = sets ? companion.regionsNamed(RequestResources.routedValues(
                        resolvedOperation.operation(), companion.member(), credentialScope, ctx)) : List.of();
                List<String> own = named.isEmpty() ? List.of() : RequestResources.ofTypes(
                        resolvedOperation.operation(), companion.types(), checkedOn, ctx, requestPartition(), region,
                        accountId, IamActionRegistry.pathLabels(credentialScope, ctx));
                List<Map<String, List<String>>> keyed = named.isEmpty() ? targetContexts
                        : withCompanionKeys(targetContexts, companion, credentialScope, ctx, region);
                for (String where : named) {
                    if (abortIfDenied(ctx, caller, principal, companion.action(), action, credentialScope,
                            RequestResources.inRegion(own, where, requestPartition()), keyed, region, accountId,
                            akid)) {
                        return;
                    }
                }
                continue;
            }
            if (sets && !companion.or().isEmpty() && hasAnother(ctx, caller, principal, callerArns.orElse(null),
                    companion, resolvedOperation.operation(), action, credentialScope, targetContexts, region,
                    accountId)) {
                continue;
            }
            if (companion.anyResource()) {
                if (sets && abortIfAnywhereDenied(ctx, caller, principal, callerArns.orElse(null), companion, action,
                        credentialScope, region, accountId, akid)) {
                    return;
                }
                continue;
            }
            List<String> companionOn = !sets ? checkedOn
                    : !companion.on().isEmpty() ? asStored(RequestResources.namedIn(resolvedOperation.operation(),
                            companion.action(), companion.types(), companion.on(), credentialScope, ctx),
                            companion.types())
                    : companion.types().isEmpty() ? checkedOn
                    : RequestResources.ofTypes(resolvedOperation.operation(), companion.types(), checkedOn, ctx,
                            requestPartition(), region, accountId, IamActionRegistry.pathLabels(credentialScope, ctx));
            if (sets && !companion.on().isEmpty() && companionOn.isEmpty()) {
                // The request names no ARN of the action's types where the companion looks.
                continue;
            }
            if (sets && roleSession && companion.callerPolicyWhenChained()
                    && abortIfOwnPolicyDenies(ctx, caller, companion.action(), credentialScope, companionOn,
                    targetContexts, accountId, akid)) {
                return;
            }
            if (sets && abortIfDenied(ctx, caller, principal, companion.action(), action, credentialScope, companionOn,
                    withCompanionKeys(targetContexts, companion, credentialScope, ctx, region), region, accountId,
                    akid)) {
                return;
            }
            if (sets && companion.forwarded() != null && abortIfHeldForwardedDenied(ctx, caller, principal,
                    callerArns.orElse(null), companion.forwarded(), action, credentialScope, companionOn, region,
                    accountId, akid)) {
                return;
            }
        }

        // A request setting a precondition in a header compares against the object it replaces or
        // deletes, and needs the action the S3 user guide names for that read beside its own
        // (IamAuthorizedActions#headerPreconditionActions): a PutObject, CopyObject or CompleteMultipartUpload
        // carrying If-Match, or a DeleteObject carrying an ETag in it, needs s3:GetObject; If-None-Match
        // and If-Match: * need nothing more, nor does a request lacking what botocore says the operation
        // requires (a POST naming no upload). A delete naming a version needs it too: the guide says the
        // condition is evaluated against the current version only. That read is offered none of the tags the
        // request adds, which the tag-on-create table offers its own action and its tagging actions alone, and,
        // deciding the object's overwrite or deletion, the object's existing tags only where the S3 Control tag
        // condition key table says such a check reads them
        // (S3ControlTagConditionKeys#EXISTING_OBJECT_TAG_ON_OVERWRITE_OR_DELETE). Nor is it offered what the
        // request takes from its upload for its own action alone (withoutUploadKeys).
        for (String needed : IamAuthorizedActions.headerPreconditionActions(resolvedOperation.operation(),
                ctx::getHeaderString, name -> ctx.getUriInfo().getQueryParameters().containsKey(name))) {
            if (abortIfDenied(ctx, caller, principal, needed, action, credentialScope, checkedOn,
                    withoutUploadKeys(withoutObjectTags(targetContexts, resolvedOperation.operation()),
                            resolvedOperation.operation(), action, needed), region, accountId, akid)) {
                return;
            }
        }
        // A retention change or a delete that overrides governance-mode retention takes the action the
        // generated table gives it (IamAuthorizedActions#governanceBypass), which the user guide's permissions
        // table marks conditionally required for those operations: "if you want to delete an object that's
        // protected by governance mode" and to "bypass the governance mode of an Object Lock retention
        // configuration", so the header on a request that overrides no lock asks for nothing more. The decision
        // is recorded for S3Controller, which lets the operation bypass a lock only when this approved it, so a
        // lock set after this check is not bypassed.
        Optional<IamAuthorizedActions.GovernanceBypass> bypass =
                IamAuthorizedActions.governanceBypass(resolvedOperation.operation());
        if (bypass.isPresent() && Boolean.parseBoolean(ctx.getHeaderString(bypass.get().header()))) {
            boolean overrides = conditionContextResolver.s3OverridesGovernanceRetention(ctx);
            if (overrides && abortIfDenied(ctx, caller, principal, bypass.get().action(), action,
                    credentialScope, checkedOn, targetContexts, region, accountId, akid)) {
                return;
            }
            requestContext.setIamGovernanceBypass(overrides);
        }
        // An object created with an ACL set by a grant header, a retention period or a legal hold also
        // needs that setting's own action, which the generated table's companions (above) name no member
        // for; the table gives the headers setting each (S3ObjectActions#settingActionsNamingNoMember). Its
        // tags need the tag-on-create table's.
        // Each is checked with the request's context, which carries its tags and Object Lock settings.
        for (String settingAction : S3ObjectActions.settingActionsNamingNoMember(resolvedOperation.operation(),
                ctx::getHeaderString)) {
            if (abortIfDenied(ctx, caller, principal, settingAction, action, credentialScope, checkedOn,
                    targetContexts, region, accountId, akid)) {
                return;
            }
        }
        // A version choice may need actions beside the one it is checked as, which the generated table gives
        // (IamAuthorizedActions#versionedAlso): a GetObjectAttributes needs s3:GetObjectAttributes beside
        // s3:GetObject, and for a version s3:GetObjectVersionAttributes beside s3:GetObjectVersion, as its API
        // reference says. Each carries the object's tags and the version id, so the read's context serves for it.
        for (String alsoAction : IamAuthorizedActions.versionedAlso(resolvedOperation.operation(),
                ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters())) {
            if (abortIfDenied(ctx, caller, principal, alsoAction, alsoAction, credentialScope, checkedOn,
                    targetContexts, region, accountId, akid)) {
                return;
            }
        }
    }

    private boolean isScratchTransfer(ContainerRequestContext ctx, String credentialScope, String action,
                                      List<String> resources, String akid, CallerArns callerArns) {
        if (!"s3".equals(credentialScope) || akid == null || callerArns == null
                || !CallerArns.TYPE_ASSUMED_ROLE.equals(callerArns.principalType())
                || resources.isEmpty() || s3ServiceProvider == null || !s3ServiceProvider.isResolvable()) {
            return false;
        }
        Optional<String> allowed = iamService.scratchResourceArn(akid);
        if (allowed.isEmpty()) {
            return false;
        }
        // the session's own account must own the bucket: a same-named scratch bucket of another account is out of bounds
        String sessionAccountId = AwsArnUtils.accountOrDefault(callerArns.principalArn(), null);
        for (S3ScratchSpace space : S3ScratchSpace.values()) {
            if (space.permits(action, allowed.get(), resources,
                    ctx.getUriInfo().getQueryParameters().getFirst("prefix"))
                    && s3ServiceProvider.get().isScratchBucket(space.bucketName(), sessionAccountId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refuses a request whose {@code Authorization} header this filter cannot read a credential
     * from: an empty one, one naming no access key (a Bearer token, SigV2, a credential without the
     * SigV4 scheme or without its key, see {@link AccountResolver#extractAccessKeyId}), or a SigV4
     * credential scope missing a part, such as its {@code aws4_request} terminator. With no key or
     * no scope there is nothing to check, so letting it through would skip enforcement, the key
     * checks included, for any action. The IAM User Guide's "Troubleshoot SigV4" lists these
     * failures (an empty header, a missing credential, a header that does not start with an
     * algorithm name) under {@code IncompleteSignatureException}. The other services' common errors
     * call it {@code IncompleteSignature}, and S3's error list {@code AuthorizationHeaderMalformed},
     * or {@code AuthorizationQueryParametersError} for a presigned URL, all 400.
     *
     * <p>Otherwise it is treated as an unsigned request is. An operation AWS serves without
     * credentials is left alone. A REST request is refused when it claims SigV4 and its route maps
     * to an action, and when it does not and its route is one AWS refuses an unsigned request on
     * ({@link #uncredentialedRestRoute}): AppSync, CodeArtifact's package endpoints, Identity
     * Store's SCIM endpoint and API Gateway's authorizers take Bearer and Basic tokens of their own
     * on paths no route of a botocore model takes, so those are left alone. The operations an
     * Amazon Bedrock API key reaches take a Bearer one, which {@link AccountContextFilter} reads as
     * the credential it stands for when it is a usable key ({@link BedrockApiKeys}); one that is not
     * is refused as AWS refuses it, {@code 403 UnrecognizedClientException} (Amazon Bedrock guide:
     * "Confirm that AWS_BEARER_TOKEN_BEDROCK is set and the key hasn't expired"). A SigV4a scope
     * has no region segment; every
     * service takes its region from the signed set (see {@link AccountContextFilter}), and the
     * shared {@link SigV4HeaderSignatureFilter} turns non-S3 ones away when signature validation is on.
     */
    private void refuseUnreadableCredential(ContainerRequestContext ctx, String auth) {
        if (ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                && claim.protocol() != WireProtocol.REST
                && servesWithoutCredentials(claim, ctx)) {
            return;
        }
        boolean bearerToken = BearerTokens.isBearerToken(auth);
        ResolvedOperation apiKeyRoute = bearerToken ? apiKeyRoute(ctx) : null;
        if (apiKeyRoute != null) {
            // A usable key would have been read as its credential: this one is none, or no longer one.
            LOG.debugv("Rejecting a {0} request whose bearer token is no usable API key", ctx.getMethod());
            ctx.abortWith(unrecognizedClientResponse(apiKeyRoute.credentialScope(), ctx));
            return;
        }
        ResolvedOperation routeAuthorization = claimsSigV4(auth) ? operationResolver.restRoute(ctx, resourceInfo)
                : uncredentialedRestRoute(ctx, bearerToken);
        if (routeAuthorization == null && claimsSigV4(auth)) {
            routeAuthorization = operationResolver.unmodeledRoute(ctx, resourceInfo);
        }
        if (routeAuthorization == null && !isRpcCall(ctx)) {
            return;
        }
        LOG.debugv("Rejecting a {0} request whose Authorization header carries no readable credential",
                ctx.getMethod());
        ctx.abortWith(incompleteSignatureResponse(routeAuthorization == null ? null
                : routeAuthorization.credentialScope(), ctx, incompleteSignatureMessage(auth)));
    }

    /**
     * The route of a request that takes an Amazon Bedrock API key as its bearer token: one mapping the request to an
     * operation that takes a bearer token ({@link NoAuthOperations#bearer}) in a namespace the generated table gives
     * the action controlling a key's use for ({@link IamAuthorizedActions#bearerToken}). Null for any other.
     */
    private ResolvedOperation apiKeyRoute(ContainerRequestContext ctx) {
        ResolvedOperation route = operationResolver.restRoute(ctx, resourceInfo);
        if (route == null || route.action() == null
                || IamAuthorizedActions.bearerToken(route.credentialScope()).isEmpty()) {
            return null;
        }
        return actionRegistry.routeModelOperation(route.credentialScope(), ctx)
                .filter(operation -> NoAuthOperations.bearer(operation.model(), operation.operation()))
                .map(operation -> route)
                .orElse(null);
    }

    /**
     * The route of a REST request carrying no SigV4 credential when AWS refuses it: one that maps the request to an
     * action, of a model's operation AWS serves only to a signed request, or one its service's model gives with
     * another method alone ({@link RequestOperationResolver#unmodeledRoute}). Null for a route mapping none, which the
     * API Gateway execute path, Lambda function URLs, CloudFront serving and the other paths unsigned by design
     * are, since no route of a botocore model takes them; for an operation AWS serves without credentials
     * ({@link NoAuthOperations#rest}); for one that takes a bearer token when {@code bearerToken}
     * ({@link NoAuthOperations#bearer}); for S3, which decides an anonymous request itself, from the bucket
     * policy and ACLs, though not for S3 Control, whose routes are signed for S3 too; and for a request a filter
     * already resolved to the account it acts as
     * ({@link AccountContextFilter#PINNED_ACCOUNT_PROPERTY}), as a token Floci minted for its own query engine is
     * on the Glue Iceberg REST endpoint, and a JWT bearer token is on an AgentCore runtime or harness that takes one
     * for its inbound auth.
     */
    private ResolvedOperation uncredentialedRestRoute(ContainerRequestContext ctx, boolean bearerToken) {
        if (ctx.getProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY) != null) {
            return null;
        }
        ResolvedOperation route = operationResolver.restRoute(ctx, resourceInfo);
        if (route == null) {
            return operationResolver.unmodeledRoute(ctx, resourceInfo);
        }
        if (route.action() == null || "s3".equals(route.credentialScope())
                && !IamActionRegistry.isS3ControlRequest(route.credentialScope(), ctx)) {
            return null;
        }
        boolean served = actionRegistry.routeModelOperation(route.credentialScope(), ctx)
                .filter(operation -> NoAuthOperations.rest(operation.model(), operation.operation())
                        || bearerToken && NoAuthOperations.bearer(operation.model(), operation.operation()))
                .isPresent();
        return served ? null : route;
    }

    /**
     * The guide's own wording where it gives one: for an empty header, and for a SigV4 header
     * without its credential. It gives none for the other shapes, which get the common errors' text.
     */
    private static String incompleteSignatureMessage(String auth) {
        if (auth.isEmpty()) {
            return EMPTY_AUTHORIZATION;
        }
        if (auth.startsWith("AWS4-") && !auth.contains("Credential=")) {
            return MISSING_CREDENTIAL;
        }
        return INCOMPLETE_SIGNATURE;
    }

    /**
     * A SigV4 {@code Authorization} header, or the {@code Credential=} string
     * {@link #requestAuthorization} builds from a presigned URL.
     */
    private static boolean claimsSigV4(String auth) {
        return auth.startsWith("AWS4-") || auth.contains("Credential=");
    }

    /**
     * Whether this is a Query, JSON or CBOR call. Only an AWS API client sends one, whereas a REST
     * request may be one of the unsigned-by-design paths this filter also sees.
     */
    private static boolean isRpcCall(ContainerRequestContext ctx) {
        return IamActionRegistry.isQueryRequest(ctx)
                || ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                        && claim.protocol() != WireProtocol.REST;
    }

    /** Floci's account-root principal, which is both the caller and the request's aws:PrincipalArn. */
    /**
     * The caller as this request authenticated it, which for an operation that takes a device includes the device
     * the request itself presents, in the members the STS model documents ({@link IamService#presentedMfaClaim}). AWS
     * "provides two API operations that let users pass MFA information: GetSessionToken and AssumeRole", and a policy
     * on such a call is evaluated against the request carrying the device rather than against the credentials that
     * signed it: "if a policy includes an MFA condition, a request is denied if users have not been MFA
     * authenticated, or if they provide an invalid MFA device identifier or invalid TOTP". The refusal of a claim that
     * fails belongs to the operation, which answers in its own namespace and reads the same claim this leaves on the
     * request.
     */
    private CallerArns withPresentedDevice(CallerArns caller, String action,
                                           ContainerRequestContext ctx, String akid) {
        RequestMfaClaim claim = iamService.presentedMfaClaim(requestContext, akid, action,
                () -> IamConditionContextResolver.formParameters(ctx));
        if (claim == null || claim.authenticatedAt() == null) {
            return caller;
        }
        return caller.withSessionMfa(new CallerArns.SessionMfa(true,
                Math.max(0, Duration.between(claim.authenticatedAt(), clock.instant()).toSeconds())));
    }

    /**
     * The account-root principal this filter stands in for, in the organization its account
     * belongs to. The root user of a member account is a principal of that organization like any
     * other, so the keys that name it are written for this principal as well; the resolved callers
     * beside it carry theirs from the lookup that resolved them.
     */
    private CallerArns accountRootArns(String accountId) {
        String rootArn = AwsArnUtils.Arn.global(requestPartition(), "iam", accountId, "root").toString();
        return CallerArns.accountRoot(rootArn, accountId)
                .withOrganization(iamService.organizationContextOf(accountId).orElse(null));
    }

    /**
     * A request that passes a role to a service also needs {@code iam:PassRole} on that role (see
     * {@link PassedRoles}), checked as the caller with {@code iam:PassedToService} naming the
     * service, when AWS's Service Reference names one, and the keys that say who is calling, which
     * {@code callerArns} writes when it is known. What a request names that holds roles, an instance
     * profile, a launch template or a task definition, is looked up in the request's account, as the
     * service resolves it; one that does not exist passes nothing, and the operation reports it. The roles are
     * read for the request's {@code operation}, which the table of passed roles is keyed by, as AWS's Service
     * Reference lists it: S3's {@code PutBucketReplication} is authorized as {@code s3:PutReplicationConfiguration}.
     * The check is made in {@code calledIn}, the Region the operation is called in ({@link #regionCalled}), whose
     * connection, a role naming no Region, gives the keys it is checked with. A role the operation's service refuses
     * as one its caller's account does not hold ({@link CrossAccountPassRoles}) is not decided here: the service's
     * refusal comes first ({@link CrossAccountPassRoleFilter}).
     * Returns true when the request was aborted.
     */
    private boolean abortIfRolePassDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                          CallerArns callerArns, String action, String operation,
                                          String credentialScope, String region, String calledIn, String accountId,
                                          String akid) {
        for (PassedRoles.PassedRole passed : PassedRoles.of(operation, ctx, lookupsFor(accountId, region))) {
            if (CrossAccountPassRoles.refuses(CrossAccountPassRoles.Passed.ROLE, operation, passed.roleArn(),
                    accountId)) {
                // The operation's service refuses this role before IAM decides on it (CrossAccountPassRoleFilter).
                continue;
            }
            Map<String, List<String>> context = new HashMap<>();
            if (callerArns != null) {
                callerArns.putPrincipalKeys(context);
            }
            if (passed.passedToService() != null) {
                context.put(PassedRoles.passedToServiceKey(), List.of(passed.passedToService()));
            }
            if (abortIfDenied(ctx, caller, principal, PassedRoles.action(), action, credentialScope,
                    List.of(passed.roleArn()), List.of(context), calledIn, accountId, akid)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A request that names a Lambda network connector also needs {@code lambda:PassNetworkConnector} on it (see
     * {@link PassedNetworkConnectors}), checked as the caller on the connector as the request names it, with the
     * keys that say who is calling. A connector has no resource policy. The refusal is Lambda's, which names the
     * policy type that refused it and the ARN of a managed policy or boundary that denies. A connector the request
     * names that Lambda refuses as one its caller's account does not hold ({@link CrossAccountPassRoles}) is not
     * decided here: Lambda's refusal comes first ({@link CrossAccountPassRoleFilter}). Returns true when the request
     * was aborted.
     */
    private boolean abortIfConnectorPassDenied(ContainerRequestContext ctx, CallerContext caller,
                                               CallerArns callerArns, String operation, String region,
                                               String accountId, String akid) {
        String action = PassedNetworkConnectors.action();
        List<String> refused = PassedNetworkConnectors.named(operation, ctx).stream()
                .filter(named -> CrossAccountPassRoles.refuses(CrossAccountPassRoles.Passed.NETWORK_CONNECTOR,
                        operation, named, accountId))
                .toList();
        for (String connector : PassedNetworkConnectors.of(operation, ctx, region)) {
            if (refused.contains(connector)) {
                // Lambda refuses this connector before IAM decides on it (CrossAccountPassRoleFilter).
                continue;
            }
            Map<String, List<String>> context = new HashMap<>();
            if (callerArns != null) {
                callerArns.putPrincipalKeys(context);
            }
            Map<String, List<String>> effectiveContext = IamConditionContextResolver.withGlobalContext(
                    context, connector, region, accountId, accountId);
            IamConditionContextResolver.putConnectionKeys(effectiveContext, requestConnection());
            DecisionRecord decided = evaluator.explain(caller, action, connector, effectiveContext);
            if (decided.decision() != Decision.DENY) {
                continue;
            }
            String user = callerArn(callerArns, accountId, akid);
            LOG.infov("IAM enforcement DENY: akid={0} caller={1} action={2} resource={3}", loggable(akid),
                    loggable(user), loggable(action), loggable(connector));
            String reason = AccessDeniedMessages.reason(decided.refusal(), caller,
                    iamService.heldPolicies(akid).orElse(null), action);
            ctx.abortWith(Response.status(403).type(MediaType.APPLICATION_JSON)
                    .header("X-Amzn-Errortype", "AccessDeniedException")
                    .entity(Map.of("Message", AccessDeniedMessages.notAuthorized(user, action, connector, reason)))
                    .build());
            return true;
        }
        return false;
    }

    /**
     * A request whose service then asks another service, as the caller, to act on what a resource it is checked on
     * holds (see {@link RequestResources#forwarded}) also needs that action on that resource, checked as the caller
     * against the resource's own policy in its own account (a snapshot's KMS key, against its key policy), with
     * the keys every such call holds ({@link IamConditionContextResolver#putForwardedCall}): {@code aws:ViaAWSService}
     * true, as AWS's forward access sessions carry it, the principal of the service making it under each key the IAM
     * user guide says such a call holds it in, and the action's {@code ViaService} key naming the service's endpoint
     * in the request's Region and partition where it takes one; and the keys that say who is calling. One naming what
     * the action's service does not hold (a key since deleted) is refused, as that service refuses it. Returns true
     * when the request was aborted.
     */
    private boolean abortIfForwardedDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                           CallerArns callerArns, String action, String operation,
                                           String credentialScope, List<String> resources, String region,
                                           String accountId, String akid) {
        for (RequestResources.Forwarded forwarded : arnBuilder.forwarded(operation, resources, accountId)) {
            Map<String, List<String>> context = new HashMap<>();
            IamConditionContextResolver.putForwardedCall(context, forwarded.viaService(), forwarded.endpoint(), region,
                    requestPartition());
            if (abortIfForwardedRequestDenied(ctx, caller, principal, callerArns, forwarded, context, action,
                    credentialScope, region, accountId, akid)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks one request a service makes to another as the caller, with the keys {@code context} gives it and those
     * that say who is calling. One naming what the action's service does not hold (a key since deleted) is refused, as
     * that service refuses it whatever the policies say. Returns true when the request was aborted.
     */
    private boolean abortIfForwardedRequestDenied(ContainerRequestContext ctx, CallerContext caller,
                                                  RequestPrincipal principal, CallerArns callerArns,
                                                  RequestResources.Forwarded forwarded,
                                                  Map<String, List<String>> context, String action,
                                                  String credentialScope, String region, String accountId,
                                                  String akid) {
        if (!forwarded.held()) {
            LOG.infov("IAM enforcement DENY: akid={0} caller={1} action={2} resource={3}, which its service does "
                    + "not hold", loggable(akid), loggable(callerArn(callerArns, accountId, akid)),
                    loggable(forwarded.action()), loggable(forwarded.resource()));
            ctx.abortWith(accessDeniedForRequest(forwarded.action(), credentialScope, ctx, forwarded.resource()));
            return true;
        }
        if (callerArns != null) {
            callerArns.putPrincipalKeys(context);
        }
        return abortIfDenied(ctx, caller, principal, forwarded.action(), action, credentialScope,
                List.of(forwarded.resource()), List.of(context), region, accountId, akid);
    }

    /**
     * Each of {@code named}, the ARNs of resources of {@code types} a request gives, as the ARN its service stores the
     * resource under in the account and Region it names, which is what AWS authorizes: a secret named without its
     * random suffix, as the full ARN a policy denies or the secret's own policy is kept under. One its service does
     * not hold, or finds by no other ARN, is kept as given.
     */
    private List<String> asStored(List<String> named, List<String> types) {
        return named.stream().map(resource -> {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
            StoredResourceArns stored = arnBuilder.storedResourceArns(arn.service());
            return stored == null ? resource : types.stream()
                    .flatMap(type -> stored.findInAccount(type, List.of(resource), arn.accountId(), arn.region())
                            .stream())
                    .findFirst().orElse(resource);
        }).distinct().toList();
    }

    /**
     * A request whose companion has its own service ask another, as the caller, to act on what each of
     * {@code resources} holds ({@link Companion#forwarded}) also needs that action there, as
     * {@link #abortIfForwardedDenied} checks what the request's own service asks for: the key a secret is encrypted
     * with, on {@code kms:Decrypt}, through Secrets Manager's endpoint in the secret's Region and with the secret's ARN
     * in the encryption context. A value naming nothing the action's service holds, or something it does not act on (a
     * deleted or disabled key), is refused. Nothing is checked for a resource its service does not hold, which is its
     * handler's to answer, or one that records nothing there (a secret under the AWS managed key). Returns true when
     * the request was aborted.
     */
    private boolean abortIfHeldForwardedDenied(ContainerRequestContext ctx, CallerContext caller,
                                               RequestPrincipal principal, CallerArns callerArns,
                                               IamAuthorizedActions.HeldForwarded forwarded, String action,
                                               String credentialScope, List<String> resources, String region,
                                               String accountId, String akid) {
        IamAuthorizedActions.Forwarded use = forwarded.use();
        StoredResourceArns service = forwardedService(use);
        if (service == null) {
            return false;
        }
        for (String arn : resources) {
            AwsArnUtils.Arn holder = AwsArnUtils.parse(arn);
            StoredResourceArns stored = arnBuilder.storedResourceArns(holder.service());
            if (stored == null) {
                continue;
            }
            Optional<String> named = stored.recorded(arn, forwarded.held());
            if (named.isEmpty()) {
                continue;
            }
            Optional<String> target = service.findInAccount(use.type(), List.of(named.get()), holder.accountId(),
                    holder.region()).filter(service::usable);
            String on = target.orElse(named.get());
            Map<String, List<String>> context = target.isEmpty() ? Map.of()
                    : new HashMap<>(conditionContextResolver.forwardedConditions(use, on, holder.region(),
                            requestPartition(), holder.accountId(),
                            use.context() == null ? null : use.context().request(arn)));
            if (abortIfForwardedRequestDenied(ctx, caller, principal, callerArns, new RequestResources.Forwarded(
                    use.action(), on, use.viaService(), use.endpoint(), target.isPresent()), context, action,
                    credentialScope, region, accountId, akid)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A request whose operation has its service ask another, as the caller, to act on what the record of the resource
     * of a type each of {@code resources} is or lies in holds ({@link IamAuthorizedActions#heldUses}) also needs that
     * action there: a call on a DynamoDB table's items, or an index's, {@code kms:Decrypt} on the customer managed key
     * the table is encrypted under, through DynamoDB's endpoint in the table's Region, with the table's name and
     * account in the encryption context. Each such resource is checked once. Nothing is checked for one its service
     * does not hold or whose record holds nothing there (a table not encrypted under a KMS key), for a value naming
     * nothing the action's service holds, or for a target whose record holds another manager (an AWS managed key),
     * none of which the service decides for its caller. A target the action's service holds but no longer acts on (a
     * disabled key, or one pending deletion) is refused, as DynamoDB refuses a call on a table whose key KMS will not
     * use, whatever the policies say. An operation with errors of its own for the other service's refusals
     * ({@link IamAuthorizedActions.HeldUse#refusals}) answers with those: Kinesis's {@code KMSAccessDeniedException},
     * {@code KMSDisabledException} for a disabled key and {@code KMSNotFoundException} for one KMS holds no longer.
     * Returns true when the request was aborted.
     */
    private boolean abortIfHeldUseDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                         CallerArns callerArns, String action, String operation,
                                         String credentialScope, List<String> resources, String region,
                                         String accountId, String akid) {
        for (IamAuthorizedActions.HeldUse held : IamAuthorizedActions.heldUses(operation)) {
            IamAuthorizedActions.Forwarded use = held.use();
            StoredResourceArns service = forwardedService(use);
            if (service == null) {
                continue;
            }
            Set<RequestResources.Within> holders = new LinkedHashSet<>();
            resources.forEach(resource -> RequestResources.within(resource, held.of()).ifPresent(holders::add));
            for (RequestResources.Within holder : holders) {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(holder.arn());
                Optional<AwsException> refused = arnBuilder.heldRefusal(held, holder);
                if (refused.isPresent()) {
                    ctx.abortWith(refusedUse(ctx, refused.get().getErrorCode(), refused.get().getMessage()));
                    return true;
                }
                Optional<String> target = arnBuilder.heldTarget(held, holder);
                if (target.isEmpty()) {
                    continue;
                }
                boolean usable = service.usable(target.get());
                Map<String, List<String>> context = !usable ? Map.of() : new HashMap<>(conditionContextResolver
                        .forwardedConditions(use, target.get(), arn.region(), requestPartition(), arn.accountId(),
                                held.request(holder)));
                ctx.setProperty(REFUSED_USE_CODE, held.refusals().get(ACCESS_DENIED));
                if (abortIfForwardedRequestDenied(ctx, caller, principal, callerArns, new RequestResources.Forwarded(
                        use.action(), target.get(), use.viaService(), use.endpoint(), usable), context, action,
                        credentialScope, region, accountId, akid)) {
                    return true;
                }
                ctx.removeProperty(REFUSED_USE_CODE);
            }
        }
        return false;
    }

    /**
     * A request naming, in a member of its own ({@link IamAuthorizedActions.Forwarded#named}), a resource its service
     * then asks another service to act on as the caller also needs that action on that resource: a DynamoDB table
     * created, updated, restored or imported under a KMS key its {@code SSESpecification} names needs
     * {@code kms:DescribeKey} and {@code kms:CreateGrant} on the key, through DynamoDB, as the DynamoDB developer guide
     * says, with the keys the request the table gives carries ({@link IamAuthorizedActions.Forwarded#requestSentBy}):
     * the grant's principals, operations and constraint type. A table naming no key takes the AWS managed key where
     * its {@code SSESpecification} is {@code Enabled} ({@link IamAuthorizedActions.ForwardedNamed#in}), and a request
     * made on one manager's keys alone is checked on no other's: DynamoDB's {@code kms:DescribeKey} on a customer
     * managed key, while its {@code kms:CreateGrant} is made as the caller on the AWS managed key too. A key is decided
     * by its own policy as well, so the AWS managed key, whose policy lets the account's principals make the grant
     * through DynamoDB, needs nothing of the caller's own unless a policy denies it. A name the action's service holds
     * nothing under is the operation's own to refuse, so nothing is checked; one it holds but no longer acts on (a
     * disabled key) is refused, as that service refuses it. Returns true when the request was aborted.
     */
    private boolean abortIfNamedUseDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                          CallerArns callerArns, String action, String operation,
                                          String credentialScope, String region, String accountId, String akid) {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded(operation).stream()
                .filter(use -> use.named() != null).toList();
        JsonNode body = uses.isEmpty() ? null : PassedRoles.jsonBody(ctx);
        if (body == null) {
            return false;
        }
        for (IamAuthorizedActions.Forwarded use : uses) {
            StoredResourceArns service = forwardedService(use);
            String named = use.named().in(body);
            if (service == null || named == null || named.isBlank()) {
                continue;
            }
            String account = AwsArnUtils.isArn(named) ? AwsArnUtils.parse(named).accountId() : accountId;
            Optional<String> target = service.findInAccount(use.type(), List.of(named), account, region)
                    .filter(found -> use.named().madeOn(member -> service.recorded(found, member)));
            if (target.isEmpty()) {
                continue;
            }
            boolean usable = service.usable(target.get());
            JsonNode sent = use.requestSentBy(ServicePrincipals.of(use.endpoint() + "." + region), null);
            Map<String, List<String>> context = !usable ? Map.of() : new HashMap<>(conditionContextResolver
                    .forwardedConditions(use, target.get(), region, requestPartition(), accountId, sent));
            if (abortIfForwardedRequestDenied(ctx, caller, principal, callerArns, new RequestResources.Forwarded(
                    use.action(), target.get(), use.viaService(), use.endpoint(), usable), context, action,
                    credentialScope, region, accountId, akid)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A request launching from things it names whose resources AWS checks as another action
     * ({@link RequestResources#launches}) also needs that action on each resource each launch takes from its thing,
     * with the keys a request of that action using the thing gives it ({@link RequestResources#inheritedKeys}):
     * CreateFleet, {@code ec2:RunInstances} on what each config's launch template gives it, with
     * {@code ec2:LaunchTemplate} and {@code ec2:IsLaunchTemplateResource}, as the Service Authorization Reference says
     * ("To specify resource-level permissions for resources specified in a launch template, you must include the
     * resources in the RunInstances action statement"); and on each resource the launch uses beside them, as a request
     * of that action naming the thing would, under the same keys, one it makes on the keys each of its type the launch
     * makes will hold ({@link RequestResources.Launch#made}): a fleet's launch's network interface, the {@code default}
     * security group it takes, and the volumes its image and its template give it. A resource launches of the same
     * thing take alike, under the same keys, is checked once: a fleet config's overrides share its template's key pair,
     * groups and capacity reservation; so is one they use where what each makes holds the same keys. Returns true when
     * the request was aborted.
     */
    private boolean abortIfLaunchDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                        CallerArns callerArns, String action, String operation,
                                        String credentialScope, String region, String accountId, String akid) {
        Set<List<Object>> checked = new HashSet<>();
        for (RequestResources.Launch launch : arnBuilder.launches(credentialScope, operation, ctx, region, accountId,
                requestPartition())) {
            List<String> resources = new ArrayList<>(launch.inheritance().taken());
            resources.addAll(launch.used());
            for (String resource : resources) {
                Map<String, List<String>> context = new HashMap<>(
                        RequestResources.inheritedKeys(launch.action(), resource, launch.inheritance()));
                if (callerArns != null) {
                    callerArns.putPrincipalKeys(context);
                }
                // What one launch makes is its own, checked on the keys it will hold: launches making resources
                // that hold the same keys are checked once, as are those taking the same resource.
                Function<String, List<Object>> made = type -> launch.made().getOrDefault(type, List.of());
                if (!checked.add(List.of(launch.action(), resource, launch.used().contains(resource)
                        ? conditionContextResolver.withMade(action, resource, region, accountId, made,
                                List.of(context))
                        : List.of(context)))) {
                    continue;
                }
                if (abortIfDenied(ctx, caller, principal, launch.action(), action, credentialScope,
                        resolveResourceArns(credentialScope, launch.action(), List.of(resource)), List.of(context),
                        region, accountId, akid, made)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * A request reaching a resource through a thing it names that the thing's route checks as an action of its own
     * ({@link ResourceArnBuilder#routedChecks}) also needs that action on it, with the keys of the request's own check:
     * a request naming one of some models' cross-Region inference profiles, {@code bedrock:InvokeModel} on the
     * account's default project, as each such model's page in the Bedrock user guide says ("Your IAM identity also
     * needs bedrock:InvokeModel on your account's default project ... in addition to the inference profile"). The page
     * names the endpoint, not an API, so a ConverseStream, checked as {@code bedrock:InvokeModelWithResponseStream},
     * needs it too. Returns true when the request was aborted.
     */
    private boolean abortIfRoutedDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                        String action, String operation, String credentialScope,
                                        List<Map<String, List<String>>> targetContexts, String region,
                                        String accountId, String akid) {
        for (RequestResources.Routed routed : arnBuilder.routedChecks(credentialScope, operation, ctx, region,
                accountId, requestPartition())) {
            if (abortIfDenied(ctx, caller, principal, routed.action(), action, credentialScope,
                    resolveResourceArns(credentialScope, routed.action(), List.of(routed.resource())),
                    targetContexts, region, accountId, akid)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A request that tags what it creates also needs the service's tagging actions (see {@link TagOnCreate}), each
     * checked as the caller for each set of tags, under any spelling a handler might read: on the resource a
     * tag specification names, else on the resource a create makes, under a parent its action acts on or of the type
     * it is named after where it names others too, else on the resources the operation is checked on, with the set's tags as {@code aws:RequestTag/<key>} and
     * {@code aws:TagKeys}, the operation as the namespace's {@code CreateAction} key where the tagging action
     * takes one, the values {@code requestContext}, the operation's own action's keys, gives the keys of the request
     * the table says the tagging action takes too ({@link TagOnCreateMembers.Entry#sharedKeys}: {@code sts:TagSession}
     * an AssumeRole's {@code sts:TransitiveTagKeys}), and the keys that say who is calling. Where any one of the
     * actions will do ({@link TagOnCreate.Tagging#anyTagging}), one allowing every set lets the request through, and
     * one refused by all of them is refused as the first action is. A member AWS checks a tagging action of its own
     * for ({@link TagOnCreate.Tagging#scoped}) is checked for that action alone, the same way. An action the tags need
     * as the namespace's tagging operation needs it ({@link TagOnCreate.Tagging#through}) is checked where that
     * operation would check it for the resource tagged: API Gateway v1's {@code apigateway:PUT} on
     * {@code /tags/<the created resource's ARN, URL-encoded>}. Returns true when the request was aborted.
     */
    private boolean abortIfTagOnCreateDenied(ContainerRequestContext ctx, CallerContext caller,
                                             RequestPrincipal principal, CallerArns callerArns, String action,
                                             String operation, TagOnCreate.Tagging tagging,
                                             Map<String, List<String>> requestContext, String credentialScope,
                                             List<String> resources, String region, String accountId, String akid) {
        Denial refused = null;
        for (String tagAction : tagging.actions()) {
            Denial denial = tagOnCreateDenial(ctx, caller, principal, callerArns, action, operation, tagging,
                    tagAction, tagging.checked(), requestContext, credentialScope, resources, region, accountId);
            if (!tagging.anyTagging() && denial != null) {
                refused = denial;
                break;
            }
            if (tagging.anyTagging() && denial == null) {
                refused = null;
                break;
            }
            if (refused == null) {
                refused = denial;
            }
        }
        for (TagOnCreate.Scoped scoped : tagging.scoped()) {
            if (refused != null) {
                break;
            }
            refused = tagOnCreateDenial(ctx, caller, principal, callerArns, action, operation, tagging,
                    scoped.action(), scoped.sets(), requestContext, credentialScope, resources, region, accountId);
        }
        if (refused != null) {
            abortWith(ctx, caller, refused, credentialScope, region, accountId, akid);
            return true;
        }
        return false;
    }

    /** The first of {@code sets} the caller is refused {@code tagAction} for; null where it is allowed all of them. */
    private Denial tagOnCreateDenial(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                     CallerArns callerArns, String action, String operation,
                                     TagOnCreate.Tagging tagging, String tagAction, List<TagOnCreate.TagSet> sets,
                                     Map<String, List<String>> requestContext, String credentialScope,
                                     List<String> resources, String region, String accountId) {
        // An action the tags need as the namespace's tagging operation needs it goes where that operation would check
        // it for what the request creates (RequestResources#taggedThrough), whatever types the action acts on.
        String through = tagging.through().get(tagAction);
        List<String> created = RequestResources.created(operation, through == null ? tagAction : null, ctx,
                requestPartition(), region, accountId, IamActionRegistry.pathLabels(credentialScope, ctx));
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        List<String> sharedKeys = entry == null ? List.of() : entry.sharedKeys().getOrDefault(tagAction, List.of());
        for (TagOnCreate.TagCheck check : TagOnCreate.checks(tagging, operation, tagAction, sets, created, resources,
                requestPartition(), region, accountId)) {
            Map<String, List<String>> context = new HashMap<>(check.context());
            for (String key : sharedKeys) {
                List<String> values = requestContext == null ? null : requestContext.get(key);
                if (values != null) {
                    context.putIfAbsent(key, values);
                }
            }
            if (callerArns != null) {
                callerArns.putPrincipalKeys(context);
            }
            List<String> checkedOn = through == null ? check.resources() : RequestResources.taggedThrough(operation,
                    through, check.resources(), ctx, requestPartition(), region, accountId);
            Denial denial = firstDenial(ctx, caller, principal, tagAction, action, credentialScope, checkedOn,
                    List.of(context), region, accountId, null);
            if (denial != null) {
                return denial;
            }
        }
        return null;
    }

    /**
     * The resources among {@code checkedOn} whose record, as the service holding them keeps it ({@code services}, by
     * namespace, null for one keeping none), holds a value in the member {@code companion} names
     * ({@link Companion#held}), or with {@link Companion#types} the resources of those types the records hold there,
     * by their ARNs or their identifiers ({@link RequestResources#heldOfTypes}): none where the service keeps no such
     * record.
     */
    static List<String> heldBy(Companion companion, List<String> checkedOn,
                               Function<String, StoredResourceArns> services) {
        List<String> found = new ArrayList<>();
        for (String resource : checkedOn) {
            if (!AwsArnUtils.isArn(resource)) {
                continue;
            }
            StoredResourceArns stored = services.apply(AwsArnUtils.parse(resource).service());
            List<String> values = stored == null ? List.of()
                    : stored.recordedValues(resource, List.of(companion.held())).getOrDefault(companion.held(),
                            List.of());
            if (companion.types().isEmpty()) {
                if (!values.isEmpty()) {
                    found.add(resource);
                }
            } else {
                found.addAll(RequestResources.heldOfTypes(companion.action(), companion.types(), values, resource));
            }
        }
        return found.stream().distinct().toList();
    }

    /** What {@link PassedRoles} looks up, in the request's account and Region. */
    private PassedRoles.Lookups lookupsFor(String accountId, String region) {
        return new PassedRoleLookups(iamService, roleLookups()).in(requestPartition(), accountId, region);
    }

    /** The operation {@link #filter} matched the request to, or null for a request it matched none to. */
    static String resolvedOperation(ContainerRequestContext ctx) {
        return ctx.getProperty(RESOLVED_OPERATION_PROPERTY) instanceof String resolved ? resolved : null;
    }

    /**
     * The operation {@link #filter} matched the request this thread is serving to, as {@code <namespace>:<Operation>},
     * for a handler that checks the entries of the request it serves; empty off a request, and for one the filter
     * matched to no operation.
     */
    public Optional<String> servedOperation() {
        ContainerRequestContext ctx = ResteasyRequests.current();
        return ctx == null ? Optional.empty() : Optional.ofNullable(resolvedOperation(ctx));
    }

    /**
     * The operation the REST request this thread is serving is, and the action it is checked as, as the generated route
     * tables map its route ({@link RequestOperationResolver#servedRestRoute}), whether or not an action maps it (S3's
     * {@code DeleteObjects}, checked on each object it names), with IAM enforcement on or off and for an anonymous
     * request alike: for a handler serving several operations on one route, which reads what the generated
     * tables give the one it serves, as S3 does where it decides a request itself. Empty off a request, and for a route
     * they map to no operation.
     */
    public Optional<ResolvedOperation> servedRoute() {
        ContainerRequestContext ctx = ResteasyRequests.current();
        if (ctx == null) {
            return Optional.empty();
        }
        if (ctx.getProperty(SERVED_ROUTE_PROPERTY) instanceof ResolvedOperation asked) {
            return Optional.of(asked);
        }
        ResolvedOperation route = operationResolver.servedRestRoute(ctx, resourceInfo);
        if (route == null) {
            return Optional.empty();
        }
        ctx.setProperty(SERVED_ROUTE_PROPERTY, route);
        return Optional.of(route);
    }

    private Iterable<PassedRoleLookup> roleLookups() {
        return passedRoleLookups == null || passedRoleLookups.isUnsatisfied() ? List.of() : passedRoleLookups;
    }

    /**
     * Evaluates one action against every resource and target context, aborting the request with
     * AccessDenied on the first DENY. Returns true when the request was aborted.
     */
    private boolean abortIfDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                  String action, String credentialScope, List<String> resources,
                                  List<Map<String, List<String>>> targetContexts,
                                  String region, String accountId, String akid) {
        return abortIfDenied(ctx, caller, principal, action, action, credentialScope, resources, targetContexts,
                region, accountId, akid);
    }

    /**
     * Checks the action controlling the use of an Amazon Bedrock API key, which a call made with one needs besides its
     * own ({@link IamAuthorizedActions#bearerToken}): "bedrock:CallWithBearerToken - Controls the use of an API key
     * through the Amazon Bedrock endpoint", with its condition key giving the kind of key ("SHORT_TERM - Specifies
     * short-term Amazon Bedrock API keys in the condition"). The action takes no resource type, so it is checked on
     * {@code *}. Returns true when the request was aborted.
     */
    private boolean abortIfApiKeyDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                        CallerArns callerArns, BedrockApiKeys.ApiKey apiKey, String operationAction,
                                        String credentialScope, String region, String accountId, String akid) {
        Optional<IamAuthorizedActions.BearerToken> bearer = IamAuthorizedActions.bearerToken(credentialScope);
        if (bearer.isEmpty()) {
            return false;
        }
        Map<String, List<String>> context = anyResourceContext(credentialScope, bearer.get().action(), callerArns, ctx);
        context.put(bearer.get().conditionKey(),
                List.of(apiKey.shortTerm() ? bearer.get().shortTerm() : bearer.get().longTerm()));
        return abortIfDenied(ctx, caller, principal, bearer.get().action(), operationAction, credentialScope,
                List.of("*"), List.of(context), region, accountId, akid);
    }

    /**
     * Checks a companion the operation's every request needs on {@code *} ({@link Companion#anyResource}), as
     * {@link #abortIfApiKeyDenied} checks the action controlling an API key's use: with the request's own keys for it,
     * the caller's, and each key the table says the request carries for it ({@link Companion#keys}), from the request's
     * member or as its one value. CodeArtifact's GetAuthorizationToken so needs {@code sts:GetServiceBearerToken} with
     * {@code sts:AWSServiceName} {@code codeartifact.amazonaws.com} and, where the request gives a duration,
     * {@code sts:DurationSeconds}. Returns true when the request was aborted.
     */
    private boolean abortIfAnywhereDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                          CallerArns callerArns, Companion companion, String operationAction,
                                          String credentialScope, String region, String accountId, String akid) {
        Map<String, List<String>> context = anyResourceContext(credentialScope, companion.action(), callerArns, ctx);
        context.putAll(companionKeys(companion, credentialScope, ctx, region));
        return abortIfDenied(ctx, caller, principal, companion.action(), operationAction, credentialScope,
                List.of("*"), List.of(context), region, accountId, akid);
    }

    /**
     * Whether the caller has one of the actions that stand in for {@code companion}'s ({@link Companion#or}), on what
     * the companion is checked on: {@code appsync:SetWebACL} for the association of a web ACL with a GraphQL API.
     */
    private boolean hasAnother(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                               CallerArns callerArns, Companion companion, String operation, String operationAction,
                               String credentialScope, List<Map<String, List<String>>> targetContexts, String region,
                               String accountId) {
        List<String> on = companion.anyResource() ? List.of("*") : RequestResources.namedIn(operation,
                companion.action(), companion.types(), companion.on(), credentialScope, ctx);
        return !on.isEmpty() && companion.or().stream().anyMatch(other -> firstDenial(ctx, caller, principal, other,
                operationAction, credentialScope, on, companion.anyResource()
                        ? List.of(anyResourceContext(credentialScope, other, callerArns, ctx)) : targetContexts,
                region, accountId, null) == null);
    }

    /**
     * The condition keys the request carries for {@code companion} ({@link Companion#keys}), each from its member, as
     * its one value or as the Region it is sent to; a key whose member the request does not give is left out.
     */
    private static Map<String, List<String>> companionKeys(Companion companion, String credentialScope,
                                                           ContainerRequestContext ctx, String region) {
        Map<String, List<String>> keys = new LinkedHashMap<>();
        companion.keys().forEach((key, given) -> {
            List<String> values = given.valuesFor(member -> IamConditionContextResolver.requestValues(credentialScope,
                    member, ctx), region);
            if (!values.isEmpty()) {
                keys.put(key, values);
            }
        });
        return keys;
    }

    /** Each of {@code contexts} with the condition keys the request carries for {@code companion} put in it. */
    private static List<Map<String, List<String>>> withCompanionKeys(List<Map<String, List<String>>> contexts,
                                                                     Companion companion, String credentialScope,
                                                                     ContainerRequestContext ctx, String region) {
        Map<String, List<String>> keys = companionKeys(companion, credentialScope, ctx, region);
        if (keys.isEmpty()) {
            return contexts;
        }
        List<Map<String, List<String>>> keyed = new ArrayList<>();
        for (Map<String, List<String>> context : contexts) {
            Map<String, List<String>> with = context == null ? new HashMap<>() : new HashMap<>(context);
            with.putAll(keys);
            keyed.add(with);
        }
        return keyed;
    }

    /**
     * The context an action checked on {@code *} beside the operation's own starts from: the keys the request carries
     * for it and the caller's principal keys.
     */
    private Map<String, List<String>> anyResourceContext(String credentialScope, String action, CallerArns callerArns,
                                                         ContainerRequestContext ctx) {
        Map<String, List<String>> resolved = conditionContextResolver.resolve(credentialScope, action, ctx);
        Map<String, List<String>> context = resolved == null ? new HashMap<>() : new HashMap<>(resolved);
        if (callerArns != null) {
            callerArns.putPrincipalKeys(context);
        }
        return context;
    }

    /**
     * Checks {@code action} against the caller's own policies alone, its identity-based policies with its boundary,
     * session policy and SCPs, no resource's policy granting it, on each resource with each context. Returns true when
     * the request was aborted.
     */
    private boolean abortIfOwnPolicyDenies(ContainerRequestContext ctx, CallerContext caller, String action,
                                           String credentialScope, List<String> resources,
                                           List<Map<String, List<String>>> targetContexts, String accountId,
                                           String akid) {
        for (String resource : resources) {
            for (Map<String, List<String>> context : targetContexts) {
                DecisionRecord decided = evaluator.explain(caller, action, resource, context);
                if (decided.decision() == Decision.DENY) {
                    LOG.infov("IAM enforcement DENY: akid={0} caller={1} action={2} resource={3}", loggable(akid),
                            loggable(callerArn(caller, accountId, akid)), loggable(action), loggable(resource));
                    ctx.abortWith(accessDeniedForRequest(action, credentialScope, ctx, resource,
                            policyRefusal(ctx, credentialScope, caller, akid, accountId, action, resource, decided)));
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The actions {@code operation} needs beside its own: the generated table's, and, on a route of a model AWS
     * documents on a page of its own, each action the page lists after the operation's, which every request of the
     * route needs (S3 Tables' Iceberg loadTable needs {@code s3tables:GetTableData} on its table).
     */
    private static List<Companion> companions(String operation, boolean documentedRoute, ContainerRequestContext ctx) {
        List<Companion> companions = IamAuthorizedActions.companions(operation);
        List<Companion> routed = documentedRoute ? IamActionRegistry.routeMembers(operation, ctx).companions()
                : List.of();
        if (routed.isEmpty()) {
            return companions;
        }
        List<Companion> withRoute = new ArrayList<>(companions);
        withRoute.addAll(routed);
        return List.copyOf(withRoute);
    }

    /**
     * {@code context} with each value the caller carries that the operation's request would set, where the request
     * does not set it: a chained AssumeRole's source identity is its {@code sts:SourceIdentity} as well as the
     * caller's {@code aws:SourceIdentity}, "both the aws:SourceIdentity and sts:SourceIdentity keys are present in
     * the request context".
     */
    private static Map<String, List<String>> withCarriedValues(List<Companion> companions, String action,
                                                               ContainerRequestContext ctx,
                                                               Map<String, List<String>> context) {
        Map<String, List<String>> carried = context;
        for (Companion companion : companions) {
            List<String> value = carried == null || companion.member() == null || companion.carried() == null ? null
                    : carried.get(companion.carried());
            if (value != null && !value.isEmpty()
                    && !IamConditionContextResolver.namesMember(ctx, companion.member())) {
                carried = IamConditionContextResolver.withCarriedMember(carried, action, companion.member(),
                        value.getFirst());
            }
        }
        return carried;
    }

    /**
     * Checks {@code action}, which may be one the operation needs besides its own. A denial names
     * {@code action}, the permission that is missing, while the CloudTrail event records
     * {@code operationAction}, the operation that was refused.
     */
    private boolean abortIfDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                  String action, String operationAction, String credentialScope,
                                  List<String> resources, List<Map<String, List<String>>> targetContexts,
                                  String region, String accountId, String akid) {
        return abortIfDenied(ctx, caller, principal, action, operationAction, credentialScope, resources,
                targetContexts, region, accountId, akid, null);
    }

    /**
     * As {@link #abortIfDenied(ContainerRequestContext, CallerContext, RequestPrincipal, String, String, String, List,
     * List, String, String, String)}, a resource of a type with its id open ({@code volume/*}) being checked on the
     * keys each resource of the type {@code made} gives will hold (a fleet's launch's, checked as
     * {@code ec2:RunInstances}), in place of those the operation's own request makes; null for those.
     */
    private boolean abortIfDenied(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                                  String action, String operationAction, String credentialScope,
                                  List<String> resources, List<Map<String, List<String>>> targetContexts,
                                  String region, String accountId, String akid, Function<String, List<Object>> made) {
        Denial denial = firstDenial(ctx, caller, principal, action, operationAction, credentialScope, resources,
                targetContexts, region, accountId, made);
        if (denial == null) {
            return false;
        }
        abortWith(ctx, caller, denial, credentialScope, region, accountId, akid);
        return true;
    }

    /** {@code targets} followed by {@code entries}, each context of the two checked as one more. */
    private static List<Map<String, List<String>>> withEntries(List<Map<String, List<String>>> targets,
                                                               List<Map<String, List<String>>> entries) {
        if (entries == null || entries.isEmpty()) {
            return targets;
        }
        List<Map<String, List<String>>> contexts = new ArrayList<>(targets);
        contexts.addAll(entries);
        return contexts;
    }

    /** A check that refused: the action, the resource, the account owning it, and what the evaluator decided. */
    private record Denial(String action, String resource, String resourceOwnerAccountId, DecisionRecord decided) {
    }

    /**
     * The first check of {@code action} on each resource with each context that refuses it, as
     * {@link #abortIfDenied} makes them, the resources {@code made} gives standing for those the operation's request
     * makes where it is not null, or null when every one allows it. Aborts nothing.
     */
    private Denial firstDenial(ContainerRequestContext ctx, CallerContext caller, RequestPrincipal principal,
                               String action, String operationAction, String credentialScope, List<String> resources,
                               List<Map<String, List<String>>> targetContexts, String region, String accountId,
                               Function<String, List<Object>> made) {
        // The targets come first, in request order, and what the operation's own rows give after them.
        long targets = resources.stream().filter(each -> RequestResources.isTarget(operationAction, each)).count();
        for (int resourceIndex = 0; resourceIndex < resources.size(); resourceIndex++) {
            String resource = resources.get(resourceIndex);
            List<ResourcePolicyProvider.ResourcePolicy> resourcePolicies =
                    resolveResourcePolicies(ctx, credentialScope, operationAction, resource);
            String resourceOwnerAccountId = resourceOwner(credentialScope, operationAction, resourcePolicies, resource,
                    accountId);
            List<String> policyDocs = resourcePolicies.stream()
                    .map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                    .filter(doc -> doc != null && !doc.isBlank())
                    .toList();

            ResourceAccountRelationship accountRelationship = resourceOwnerAccountId == null
                    || accountId.equals(resourceOwnerAccountId)
                    || decidedInOwnAccount(isAccountRootKey(ctx), resourcePolicies)
                    ? ResourceAccountRelationship.SAME_ACCOUNT
                    : ResourceAccountRelationship.CROSS_ACCOUNT;
            // The owner's root calls these past the resource's policy, which only the endpoint's policy and the
            // Organizations policies, both still checked below, can refuse it.
            boolean pastPolicy = accountRelationship == ResourceAccountRelationship.SAME_ACCOUNT && principal != null
                    && rootPastPolicy(principal.arn(), action, resource);
            List<String> effectiveResourcePolicies = policyDocs.isEmpty() || pastPolicy ? null : policyDocs;

            List<Map<String, List<String>>> batchContexts = "dynamodb".equals(credentialScope)
                    ? conditionContextResolver.dynamoDbBatchConditionContexts(action, ctx, resource) : null;
            List<Map<String, List<String>>> resourceContexts = targetContexts;
            boolean target = RequestResources.isTarget(operationAction, resource);
            if (target && !"*".equals(resource) && targets == targetContexts.size()) {
                // Generated target lists preserve request order; wildcard targets retain every context.
                resourceContexts = targetContexts.subList(resourceIndex, resourceIndex + 1);
            } else if (!target && RequestResources.hasIndividualTargets(operationAction)) {
                // What it makes besides its targets (CreateFlowLogs' flow log) holds none of their keys.
                resourceContexts = IamConditionContextResolver.withoutTargetKeys(operationAction, targetContexts);
            }
            if (batchContexts != null && !batchContexts.isEmpty()) {
                resourceContexts = new ArrayList<>();
                for (Map<String, List<String>> targetContext : targetContexts) {
                    for (Map<String, List<String>> batchContext : batchContexts) {
                        Map<String, List<String>> entryContext = targetContext == null
                                ? new HashMap<>() : new HashMap<>(targetContext);
                        entryContext.remove(DynamoDbConditionKeys.leadingKeysKey());
                        entryContext.remove(DynamoDbConditionKeys.attributesKey());
                        entryContext.remove(DynamoDbConditionKeys.selectKey());
                        entryContext.putAll(batchContext);
                        resourceContexts.add(entryContext);
                    }
                }
            }
            // Each resource of its type the request makes is checked on the keys it will hold (a launch's volumes).
            Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
            resourceContexts = made == null
                    ? conditionContextResolver.withMadeResources(operationAction, resource, region, accountId, form,
                            resourceContexts)
                    : conditionContextResolver.withMade(operationAction, resource, region, accountId, made,
                            resourceContexts);
            for (Map<String, List<String>> targetContext : resourceContexts) {
                // A key the Service Reference lists on other resource types alone is in none of this one's checks.
                Map<String, List<String>> taggedContext = IamConditionContextResolver.withoutKeysOfOtherTypes(
                        targetContext, action, resource);
                taggedContext = conditionContextResolver.withMadeResourceKeys(operationAction, resource, region,
                        accountId, form, taggedContext);
                if (RequestResources.takesParameters(operationAction) && AwsArnUtils.isArn(resource)) {
                    taggedContext = conditionContextResolver.withInheritedKeys(operationAction, resource, ctx, region,
                            accountId, taggedContext);
                }
                taggedContext = conditionContextResolver.withResourceContext(taggedContext, action, resource);
                // Called in the resource's Region for a service that serves it only there (regionCalled).
                Map<String, List<String>> effectiveContext = IamConditionContextResolver.withGlobalContext(
                        taggedContext, resource, regionCalled(action, resource, region), accountId,
                        resourceOwnerAccountId, action);
                // A resource the request reaches through a thing it names is checked with the keys its route gives
                // (a foundation model an inference profile routes to, in that model's Region): the routes of the
                // request's own operation, which say where its request names the thing, not of the action it is
                // authorized as (StartAsyncInvoke names its model in its body, InvokeModel in its path).
                conditionContextResolver.putRoutedKeys(resolvedOperation(ctx), resource, ctx, region, accountId,
                        effectiveContext);
                // The keys of the access point the request was made through, or of the one the resource names.
                conditionContextResolver.putAccessPointKeys(resolvedOperation(ctx), resource, ctx, effectiveContext);
                // The keys are those of the connection the request's own action is routed on, which a role it passes
                // is checked with too; the endpoint's policy decides only the actions of the endpoint's service. A
                // call the service makes as the caller takes the request's own keys a forwarded call carries.
                boolean forwardedCall = IamConditionContextResolver.isForwardedCall(effectiveContext);
                RequestConnection connection = decidedConnection(requestConnection(), operationAction,
                        regionCalled(operationAction, resource, region), effectiveContext);
                IamConditionContextResolver.putConnectionKeys(effectiveContext, connection, action);
                if (!forwardedCall) {
                    requestContext.decidedOnForwardedConnectionKeys(
                            IamConditionContextResolver.forwardedConnectionKeys(effectiveContext));
                }
                RequestConnection checkedConnection = action.equals(operationAction) ? connection
                        : decidedConnection(requestConnection(), action, regionCalled(action, resource, region),
                                effectiveContext);
                ResourcePolicyDecision resourcePolicyDecision = ResourcePolicyProviders.withGrants(
                        resourcePolicyProviders, evaluator, IamPolicyEvaluator.withRequirement(
                                evaluator.evaluateResourcePolicyFor(effectiveResourcePolicies, principal, action,
                                        resource, effectiveContext), effectiveResourcePolicies != null, action,
                                resource),
                        principal, action, resource, effectiveContext, () -> arnBuilder.readJsonBody(ctx));
                DecisionRecord decided = withEndpointPolicy(evaluator.explain(
                        caller, resourcePolicyDecision, accountRelationship, action, resource, effectiveContext),
                        checkedConnection, principal, action, resource, effectiveContext);
                if (decided.decision() == Decision.DENY) {
                    return new Denial(action, resource, resourceOwnerAccountId, decided);
                }
            }
        }
        return null;
    }

    /**
     * {@code resources} without those a caller needs only one of ({@link RequestResources#oneOf}) that their policies
     * refuse, the values of the ones they allow being left on the request for its handler: an Amazon MWAA login has
     * each Airflow role its caller is allowed. Null when they allow none, the request being aborted.
     */
    private List<String> grantedResources(ContainerRequestContext ctx, CallerContext caller,
                                          RequestPrincipal principal, String action, String credentialScope,
                                          String operation, List<String> resources,
                                          List<Map<String, List<String>>> targetContexts, String region,
                                          String accountId, String akid) {
        Map<String, String> oneOf = RequestResources.oneOf(operation, resources);
        if (oneOf.isEmpty()) {
            return resources;
        }
        Map<String, Denial> denied = new LinkedHashMap<>();
        for (String resource : oneOf.keySet()) {
            Denial denial = firstDenial(ctx, caller, principal, action, action, credentialScope, List.of(resource),
                    targetContexts, region, accountId, null);
            if (denial != null) {
                denied.put(resource, denial);
            }
        }
        if (denied.size() == oneOf.size()) {
            abortWith(ctx, caller, denied.values().iterator().next(), credentialScope, region, accountId, akid);
            return null;
        }
        requestContext.setAuthorizedValues(new AuthorizedValues(oneOf.entrySet().stream()
                .filter(each -> !denied.containsKey(each.getKey())).map(Map.Entry::getValue).toList(),
                List.copyOf(oneOf.values())));
        return resources.stream().filter(resource -> !denied.containsKey(resource)).toList();
    }

    /** Aborts the request with AccessDenied for {@code denial}, naming its action, the permission that is missing. */
    private void abortWith(ContainerRequestContext ctx, CallerContext caller, Denial denial, String credentialScope,
                           String region, String accountId, String akid) {
        String action = denial.action();
        String resource = denial.resource();
        String callerArn = callerArn(caller, accountId, akid);
        LOG.infov("IAM enforcement DENY: akid={0} caller={1} action={2} resource={3}", loggable(akid),
                loggable(callerArn), loggable(action), loggable(resource));
        // S3 answers the refusal with the caller, the resource and the policy that refused it, and
        // CloudTrail records the message S3 answered; S3 Control keeps its own envelope.
        boolean s3Request = "s3".equals(credentialScope)
                && !IamActionRegistry.isS3ControlRequest(credentialScope, ctx);
        String s3Message = null;
        if (s3Request) {
            String reason = refusalReason(denial.decided(), caller, akid, action);
            s3Message = refusalMessage(callerArn, accountId, denial.resourceOwnerAccountId(), action, resource,
                    reason);
            emitS3DenialIfApplicable(akid, resource, ctx, region, s3Message);
        }
        abortIamAware(ctx, s3Message != null
                        ? s3XmlAccessDenied(s3Message, formatS3ResourcePath(resource))
                        : accessDeniedForRequest(action, credentialScope, ctx, resource,
                                policyRefusal(ctx, credentialScope, caller, akid, accountId, action, resource,
                                        denial.decided())),
                akid, action, credentialScope, region);
    }

    /**
     * {@code contexts} for {@code needed}, a read a precondition of {@code operation} needs beside {@code action},
     * without the keys the request condition key table gives {@code operation} from what its upload recorded for
     * {@code action} and not for {@code needed} ({@link IamConditionContextResolver#uploadKeys}): a completion's
     * encryption, which its request does not send, is offered {@code s3:PutObject} only.
     */
    static List<Map<String, List<String>>> withoutUploadKeys(List<Map<String, List<String>>> contexts,
                                                             String operation, String action, String needed) {
        List<String> withheld = new ArrayList<>(IamConditionContextResolver.uploadKeys(operation, action));
        withheld.removeAll(IamConditionContextResolver.uploadKeys(operation, needed));
        if (withheld.isEmpty()) {
            return contexts;
        }
        List<Map<String, List<String>>> stripped = new ArrayList<>();
        for (Map<String, List<String>> context : contexts) {
            if (context == null) {
                stripped.add(null);
                continue;
            }
            Map<String, List<String>> copy = new HashMap<>(context);
            copy.keySet().removeAll(withheld);
            stripped.add(copy.isEmpty() ? null : copy);
        }
        return stripped;
    }

    /**
     * The same contexts for a precondition's read of the object an operation overwrites or deletes: without the tags
     * the request adds, under the keys the tag-on-create table checks {@code operation}'s under
     * ({@link TagOnCreateMembers.RequestTagNames}), and, unless the S3 Control tag condition key table says a check
     * deciding an overwrite or a deletion reads them, without the existing object's tags
     * ({@link S3ControlTagConditionKeys#EXISTING_OBJECT_TAG_PREFIX}); every other key kept.
     */
    private static List<Map<String, List<String>>> withoutObjectTags(
            List<Map<String, List<String>>> targetContexts, String operation) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        TagOnCreateMembers.RequestTagNames added = entry == null ? null : entry.requestTagNames();
        boolean existing = !S3ControlTagConditionKeys.EXISTING_OBJECT_TAG_ON_OVERWRITE_OR_DELETE;
        List<Map<String, List<String>>> stripped = new ArrayList<>();
        for (Map<String, List<String>> targetContext : targetContexts) {
            if (targetContext == null) {
                stripped.add(null);
                continue;
            }
            Map<String, List<String>> copy = new HashMap<>(targetContext);
            copy.keySet().removeIf(key ->
                    existing && key.startsWith(S3ControlTagConditionKeys.EXISTING_OBJECT_TAG_PREFIX)
                            || added != null && (key.startsWith(added.tag()) || key.equals(added.keys())));
            stripped.add(copy.isEmpty() ? null : copy);
        }
        return stripped;
    }

    /**
     * Authorizes a single (action, resource) pair for the caller identified by an
     * Authorization header, following the same identity resolution and bypass rules
     * as {@link #filter}. Callers use this for a secondary resource that never appears
     * in the request URL and so is invisible to {@link ResourceArnBuilder} - such as
     * the CopyObject/UploadPartCopy source object, which arrives only in the
     * {@code x-amz-copy-source} header.
     *
     * <p>Returns normally when the action is allowed, or when enforcement does not
     * apply to this request (enforcement disabled, no Authorization header, root or
     * unknown access key). Throws {@link AwsException} with the same AccessDenied
     * shape as {@link #filter} when the caller's policies deny the action, and with the
     * codes {@link #filter} answers when the access key is inactive or the session has expired.
     *
     * <p>The account used for policy evaluation is always re-resolved from {@code akid} here
     * (see {@link #resolveCredentialAccountId}) rather than trusted from {@link RequestContext},
     * because a presigned POST's credential is invisible to {@code AccountContextFilter} - it
     * arrives only in the multipart body, parsed well after that filter already set the ambient
     * account to the configured default. The resolved account is pushed onto {@link RequestContext}
     * for the duration of this call so that {@link IamService#resolveCallerContext} and
     * {@link IamService#resolveCallerArn}, which both key their per-account lookups off the
     * ambient account, resolve the credential's actual owner instead of the default account.
     *
     * <p>The caller supplies no resource-policy decision here, so this overload resolves the
     * applicable resource policies itself through {@link ResourcePolicyProvider}, exactly as
     * {@link #filter} does for the request's primary resource. Skipping that resolution would
     * make the resource policy invisible on this path and leave a same-account principal that
     * only a resource policy names without any grant at all.
     */
    public void authorizeAdditionalResource(String authorizationHeader, String action, String resource) {
        authorizeAdditionalResource(authorizationHeader, action, resource, null, null);
    }

    /** Whether IAM evaluates requests against their callers' policies. */
    public boolean enforces() {
        return config.services().iam().enforcementEnabled();
    }

    /**
     * Authorizes {@code action} on {@code resource} for the caller signing a request whose route maps no action, which
     * {@link #filter} lets through for its handler to check, as {@link #filter} checks a request's own action: the
     * request has to carry a credential IAM knows, and the caller's policies and the resource's decide together, with
     * the resource's tags and {@code requestConditions} as condition keys. A function URL whose auth type is AWS_IAM is
     * invoked so: "users who need to invoke your Lambda function URL must have the lambda:InvokeFunctionUrl and
     * lambda:InvokeFunction permissions". Nothing is checked with IAM enforcement off.
     *
     * <p>The caller is the one {@code Credential} the signature verifier reads ({@link SigV4AuthorizationHeader}), so a
     * header that names a second credential elsewhere in its text is never evaluated as that other key. The credential
     * has to be scoped to the action's service, as SigV4 requires of a request to that service; a function URL refuses
     * one signed for another service itself, before it asks here. An account's root key is checked as the account's
     * root, as {@link #filter} checks it: a resource reached by its own address, as a function URL is, may be another
     * account's, whose policy then has to allow the root.
     *
     * @throws AwsException when the request carries no readable credential, one scoped to another service or one IAM
     *         does not know, with the codes {@link #filter} answers an inactive key or an expired session with, and as
     *         {@code AccessDenied} when the policies refuse the action
     */
    public void authorizeSignedCaller(String authorizationHeader, String action, String resource,
                                      Map<String, List<String>> requestConditions) {
        signedCallerRefusal(authorizationHeader, action, resource, requestConditions).ifPresent(refusal -> {
            throw new AwsException("AccessDenied", refusal.message(), 403);
        });
    }

    /**
     * A signed caller a policy refused: the ARN AWS's message names the caller by, the end of that message naming the
     * policy type that refused it (null when the decision names none), and the message as this filter words a refusal.
     */
    public record CallerRefusal(String callerArn, String reason, String message) {
    }

    /**
     * As {@link #authorizeSignedCaller}, with a policy's refusal returned rather than thrown, for a handler whose
     * service words the refusal its own way: API Gateway masks the account in the method ARN it names. Empty when the
     * action is allowed or nothing is checked. A request whose credential cannot be checked is still thrown.
     */
    public Optional<CallerRefusal> signedCallerRefusal(String authorizationHeader, String action, String resource,
                                                       Map<String, List<String>> requestConditions) {
        return signedCallerRefusal(authorizationHeader, action, resource, requestConditions, null, null,
                requestConnection());
    }

    /**
     * As {@link #signedCallerRefusal(String, String, String, Map)}, for {@code operation}, one AWS does not model,
     * whose action and whose condition keys, read from its request's {@code members}, are those
     * {@code request-condition-keys.json} gives: Amazon MWAA's check of what a user does in Apache Airflow.
     */
    public Optional<CallerRefusal> signedCallerOperationRefusal(String authorizationHeader, String operation,
                                                                String resource, Map<String, List<String>> members) {
        String action = RequestConditionKeys.authorizedAs(operation);
        return signedCallerRefusal(authorizationHeader, action, resource,
                IamConditionContextResolver.requestConditions(action, members));
    }

    /**
     * As {@link #signedCallerRefusal(String, String, String, Map)}, for a resource of a kind that holds no
     * resource-based policy, whatever policy a resource of another kind under the same ARN holds: an HTTP API's route
     * ("Resource policies aren't currently supported for HTTP APIs", API Gateway developer guide), whose ARN has the
     * form of a REST API method's. No {@link ResourcePolicyProvider} is asked, so the caller's own policies alone allow
     * the action within the account {@code resource} names, and a caller of another account is refused, as on a
     * resource of another account that supplies no policy.
     */
    public Optional<CallerRefusal> signedCallerRefusalWithoutResourcePolicy(
            String authorizationHeader, String action, String resource, Map<String, List<String>> requestConditions) {
        return signedCallerRefusalWithoutResourcePolicy(authorizationHeader, action, resource, requestConditions,
                requestConnection());
    }

    /**
     * As {@link #signedCallerRefusalWithoutResourcePolicy(String, String, String, Map)}, for a call made on
     * {@code connection} rather than on the request being handled: a WebSocket API's {@code $connect}, checked when
     * its client upgrades the connection, before any request is handled.
     */
    public Optional<CallerRefusal> signedCallerRefusalWithoutResourcePolicy(
            String authorizationHeader, String action, String resource, Map<String, List<String>> requestConditions,
            RequestConnection connection) {
        return signedCallerRefusal(authorizationHeader, action, resource, requestConditions,
                ResourcePolicyDecision.NEUTRAL, ResourcePolicyProviders.ownerAccount(List.of(), resource), connection);
    }

    /**
     * The public overloads' check, with {@code resourcePolicyDecision} and {@code resourceOwnerAccountId} given to
     * {@link #additionalResourceRefusal} as they are: both null to resolve the resource's policies through
     * {@link ResourcePolicyProvider}; the call made on {@code connection}.
     */
    private Optional<CallerRefusal> signedCallerRefusal(String authorizationHeader, String action, String resource,
                                                        Map<String, List<String>> requestConditions,
                                                        ResourcePolicyDecision resourcePolicyDecision,
                                                        String resourceOwnerAccountId,
                                                        RequestConnection connection) {
        if (!enforces()) {
            return Optional.empty();
        }
        String credentialScope = action.split(":", 2)[0];
        String signedCredential = signedCredential(authorizationHeader);
        String akid = signedCredential == null ? null : accountResolver.extractAccessKeyId(signedCredential);
        String signedFor = signedCredential == null ? null : extractCredentialScope(signedCredential);
        if (akid == null || signedFor == null) {
            throw new AwsException("MissingAuthenticationTokenException", MISSING_AUTHENTICATION_TOKEN, 403);
        }
        if (!credentialScope.equals(IamAuthorizedActions.namespaceOf(signedFor))) {
            throw new AwsException("InvalidSignatureException",
                    "Credential should be scoped to correct service: '" + credentialScope + "'.", 403);
        }
        if (LEGACY_ACCESS_KEY_ID.equals(akid)) {
            return Optional.empty();
        }
        String accountId = resolveCredentialAccountId(akid, signedCredential);
        if (!akid.equals(accountId) && !iamService.isKnownAccessKey(akid)) {
            throw unrecognizedClientException(credentialScope);
        }
        Map<String, List<String>> conditions = conditionContextResolver.withResourceContext(
                requestConditions == null ? Map.of() : requestConditions, action, resource);
        return additionalResourceRefusal(signedCredential, action, resource, resourcePolicyDecision,
                resourceOwnerAccountId, null, conditions, connection, null);
    }

    /**
     * Checks the action {@code selected}, a value of the request's response selector, stands for on a prospective
     * response item, using the generated resource and key data. A value the table does not give is refused.
     */
    public boolean responseItemAllowed(String authorizationHeader, String operation, String selected, JsonNode body,
                                       Map<String, List<String>> itemValues) {
        RequestResources.ResponseAction response = RequestResources.responseActions(operation).get(selected);
        if (response == null) {
            return false;
        }
        String action = response.action();
        Map<String, List<String>> conditions = new HashMap<>();
        for (String key : response.keys()) {
            List<String> values = itemValues.get(key.substring(key.indexOf(':') + 1));
            if (values != null) {
                if (!ConditionValueReaders.includes(RequestResources.conditionValues(action).path(key), values)) {
                    return false;
                }
                conditions.put(key, values);
            }
        }
        if (!enforces()) {
            return true;
        }
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        List<String> resources = RequestResources.ofBody(action, body, requestPartition(), region,
                requestContext.getAccountId(), null);
        return !resources.isEmpty() && resources.stream().allMatch(resource ->
                signedCallerRefusal(authorizationHeader, action, resource, conditions).isEmpty());
    }

    /**
     * The caller signing {@code authorizationHeader}, as a token issued for its request stands for it later
     * ({@link TokenCreator}): the account root for an account's root key, which acts as the root does in
     * {@link #filter}, and otherwise the identity IAM resolves the key to ({@link IamService#tokenCreator}). The legacy
     * key, which {@link #filter} lets act unchecked, gives {@link TokenCreator#unchecked()}. Empty for a header naming
     * no credential IAM knows, which {@link #filter} has refused before the request's handler runs.
     */
    public Optional<TokenCreator> signedCaller(String authorizationHeader) {
        String signedCredential = signedCredential(authorizationHeader);
        String akid = signedCredential == null ? null : accountResolver.extractAccessKeyId(signedCredential);
        if (akid == null) {
            return Optional.empty();
        }
        if (LEGACY_ACCESS_KEY_ID.equals(akid)) {
            return Optional.of(TokenCreator.unchecked());
        }
        String accountId = resolveCredentialAccountId(akid, signedCredential);
        if (akid.equals(accountId)) {
            return Optional.of(new TokenCreator(accountRootArns(accountId), accountId, null));
        }
        return iamService.tokenCreator(akid, clock.instant());
    }

    /**
     * The header's one {@code Credential} parameter as the signature verifier parses it, alone behind its algorithm, or
     * null for a header that carries none or names it twice.
     */
    public static String signedCredential(String authorizationHeader) {
        for (String algorithm : List.of(AccountResolver.SIGV4_SCHEME, SigV4aSignature.ALGORITHM)) {
            SigV4AuthorizationHeader signed = SigV4AuthorizationHeader.parse(authorizationHeader, algorithm);
            if (signed != null) {
                return signed.credential() == null || signed.credential().isBlank()
                        ? null : algorithm + " Credential=" + signed.credential();
            }
        }
        return null;
    }

    /**
     * What the resource's own policy decides for a caller no credential names, as {@link #allowsAnonymousCaller} reads
     * it, for a handler that tells an explicit deny from a missing allow, and logs any decision but {@code ALLOW} as a
     * refusal. {@code ALLOW} with IAM enforcement off.
     */
    public ResourcePolicyDecision anonymousCallerDecision(String action, String resource,
                                                          Map<String, List<String>> requestConditions) {
        if (!enforces()) {
            return ResourcePolicyDecision.ALLOW;
        }
        String resourcePolicyScope = catalog.canonicalCredentialScope(action.split(":", 2)[0]);
        List<ResourcePolicyProvider.ResourcePolicy> resourcePolicies =
                resolveResourcePolicies(resourcePolicyScope, action, resource);
        List<String> policyDocs = resourcePolicies.stream()
                .map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                .filter(doc -> doc != null && !doc.isBlank())
                .toList();
        String region = requestRegion();
        String calledIn = regionCalled(action, resource, region);
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(
                conditionContextResolver.withResourceContext(
                        requestConditions == null ? Map.of() : requestConditions, action, resource),
                resource, calledIn, null, ResourcePolicyProviders.ownerAccount(resourcePolicies, resource), action);
        RequestConnection connection = routed(requestConnection(), action, calledIn);
        IamConditionContextResolver.putConnectionKeys(context, connection, action);
        ResourcePolicyDecision decided = policyDocs.isEmpty() ? ResourcePolicyDecision.NEUTRAL
                : evaluator.evaluateResourcePolicyFor(policyDocs, RequestPrincipal.anonymous(), action, resource,
                        context);
        Outcome endpoint = endpointRefusal(connection, RequestPrincipal.anonymous(), action, resource, context);
        ResourcePolicyDecision decision = decided == ResourcePolicyDecision.EXPLICIT_DENY || endpoint == null ? decided
                : endpoint == Outcome.EXPLICIT_DENY ? ResourcePolicyDecision.EXPLICIT_DENY
                : ResourcePolicyDecision.NEUTRAL;
        if (decision != ResourcePolicyDecision.ALLOW) {
            LOG.infov("IAM enforcement DENY: anonymous action={0} resource={1}", loggable(action), loggable(resource));
        }
        return decision;
    }

    /**
     * Whether a caller no credential names may take {@code action} on {@code resource}, which only the resource's own
     * policy can allow, with the resource's tags and {@code requestConditions} as condition keys: a function URL whose
     * auth type is NONE is invoked so ("Lambda doesn't use IAM to authenticate requests to your function URL. However,
     * your function must have a resource-based policy that allows lambda:InvokeFunctionUrl and
     * lambda:InvokeFunction"). Always, with IAM enforcement off.
     */
    public boolean allowsAnonymousCaller(String action, String resource, Map<String, List<String>> requestConditions) {
        return anonymousCallerDecision(action, resource, requestConditions) == ResourcePolicyDecision.ALLOW;
    }

    /**
     * Authorizes a secondary resource using an already principal-filtered resource-policy
     * decision. This preserves explicit-deny precedence while allowing either the identity or
     * resource policy to provide the base grant.
     */
    public void authorizeAdditionalResource(
            String authorizationHeader,
            String action,
            String resource,
            ResourcePolicyDecision resourcePolicyDecision) {
        authorizeAdditionalResource(
                authorizationHeader, action, resource, resourcePolicyDecision, null);
    }

    /**
     * Authorizes a secondary resource whose owning account is known. Resource-policy grants
     * crossing an account boundary require a matching identity-policy grant as well.
     *
     * <p>A {@code null} {@code resourcePolicyDecision} means the caller has no decision of its
     * own and the registered {@link ResourcePolicyProvider}s are consulted here instead, under
     * the credential's own account context.
     *
     * <p>The condition context built here never includes per-action, header-derived keys (such as
     * {@code s3:RequestObjectTag/*} from an {@code x-amz-tagging} header) the way {@link #filter}
     * builds for the request's primary resource. A presigned POST's outer HTTP headers are not
     * covered by its signed policy document and do not correspond to what {@code S3Controller}
     * actually applies to the uploaded object, so trusting one here would let an attacker satisfy a
     * tag-scoped grant condition with a header the object is never actually tagged with. Only the
     * caller-identity {@code aws:PrincipalArn} and the server-derived global keys (via {@link
     * IamConditionContextResolver#withGlobalContext}) are safe to add.
     */
    public void authorizeAdditionalResource(
            String authorizationHeader,
            String action,
            String resource,
            ResourcePolicyDecision resourcePolicyDecision,
            String resourceOwnerAccountId) {
        authorizeAdditionalResource(authorizationHeader, action, resource, resourcePolicyDecision,
                resourceOwnerAccountId, null, null, requestConnection());
    }

    /**
     * {@link #authorizeAdditionalResource(String, String, String, ResourcePolicyDecision, String)} for an S3 object
     * the request reads beside its own target, a copy's source, with the tags of the version {@code versionId} names,
     * or the current one, as {@code s3:ExistingObjectTag/<key>} where the action takes the key, and for a version
     * action with the version ({@link IamConditionContextResolver#objectVersionConditions}), as the object's own
     * request carries them, so the version's ACL is the one its grants are read from.
     */
    public void authorizeObjectResource(String authorizationHeader, String action, String resource, String versionId,
                                        ResourcePolicyDecision resourcePolicyDecision, String resourceOwnerAccountId) {
        authorizeObjectResource(authorizationHeader, action, resource, resource, versionId, resourcePolicyDecision,
                resourceOwnerAccountId);
    }

    /**
     * {@link #authorizeObjectResource(String, String, String, String, ResourcePolicyDecision, String)} on
     * {@code resource}, the object {@code object} names or that object through an access point, with the keys of
     * {@code object}'s version and those of the tags {@code resource} has
     * ({@link IamConditionContextResolver#resourceTags}), an access point's for the object through it.
     */
    public void authorizeObjectResource(String authorizationHeader, String action, String resource, String object,
                                        String versionId, ResourcePolicyDecision resourcePolicyDecision,
                                        String resourceOwnerAccountId) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        Map<String, List<String>> tags = conditionContextResolver.resourceTags(action, resource);
        if (tags != null) {
            conditions.putAll(tags);
        }
        Map<String, List<String>> version = conditionContextResolver.objectVersionConditions(action, object, versionId);
        if (version != null) {
            conditions.putAll(version);
        }
        authorizeAdditionalResource(authorizationHeader, action, resource, resourcePolicyDecision,
                resourceOwnerAccountId, null, conditions, requestConnection());
    }

    /**
     * Authorizes a resource a handler reads entry by entry, one of many the request does not name, as {@link #filter}
     * checks one a request names: with the condition keys of the tags its service holds on it ({@code
     * aws:ResourceTag/<key>}, {@code secretsmanager:ResourceTag/<key>}), so a grant or a deny scoped to a tag holds for
     * each entry as it does for a request reading that entry alone. A Secrets Manager batch read checks each secret it
     * returns so.
     */
    public void authorizeEntryResource(String authorizationHeader, String action, String resource) {
        Map<String, List<String>> tags = conditionContextResolver.resourceTags(action, resource);
        authorizeAdditionalResource(authorizationHeader, action, resource, tags == null ? Map.of() : tags);
    }

    /**
     * As {@link #authorizeEntryResource}, with {@code requestConditions} beside the resource's own keys and the
     * policies' refusal returned rather than thrown, for a handler that answers a refused entry in that entry and goes
     * on with the others: a Resource Groups Tagging API write checks the tagging permission of the service owning each
     * resource it names so, with the tags it writes as {@code aws:RequestTag/<key>} and {@code aws:TagKeys}. The
     * resource's keys are read as a request naming it directly reads them: its record's (a network interface's
     * {@code ec2:Vpc}) and its tags as {@code aws:ResourceTag/<key>}, of which the policies have to allow the action
     * with each set the resource may have, the owning service's and those the Resource Groups Tagging API's store
     * keeps ({@link IamConditionContextResolver#withTaggingApiResourceContext}). The caller is the one this filter
     * authorized the request for, looked up by the credential {@code authorizationHeader} names and never verified a
     * second time.
     * An account's root key is decided as its account's root: its identity allows every action, and the resource's own
     * policy and the service control policies still refuse it by an explicit Deny. Empty when the policies allow the
     * action or nothing is checked ({@link #checksCaller}). A key that can no longer be used is thrown.
     */
    public Optional<CallerRefusal> entryRefusal(String authorizationHeader, String action, String resource,
                                                Map<String, List<String>> requestConditions) {
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        for (Map<String, List<String>> conditions : conditionContextResolver.withTaggingApiResourceContext(
                requestConditions == null ? Map.of() : requestConditions, action, resource, region,
                requestContext.getAccountId())) {
            Optional<CallerRefusal> refused = additionalResourceRefusal(authorizationHeader, action, resource, null,
                    null, null, conditions, requestConnection(), null);
            if (refused.isPresent()) {
                return refused;
            }
        }
        return Optional.empty();
    }

    /**
     * Whether IAM evaluates the caller of a request this filter has authorized when a handler checks one of its
     * entries ({@link #entryRefusal}): false with enforcement off, for a request naming no credential, and for the
     * legacy key. An account's root key is evaluated too: its identity allows every action, but a service control
     * policy or the resource's own can still refuse it.
     */
    public boolean checksCaller(String authorizationHeader) {
        if (!enforces() || authorizationHeader == null) {
            return false;
        }
        String akid = accountResolver.extractAccessKeyId(authorizationHeader);
        if (akid == null || LEGACY_ACCESS_KEY_ID.equals(akid) || extractCredentialScope(authorizationHeader) == null) {
            return false;
        }
        String accountId = resolveCredentialAccountId(akid, authorizationHeader);
        Instant now = clock.instant();
        boolean accountRootKey = akid.equals(accountId);
        // A key that can no longer be used is checked, and refused by the check, as additionalResourceRefusal does;
        // resolving its caller would delete an expired session.
        if (unusableKey(akid, accountRootKey, now)) {
            return true;
        }
        String previousAccountId = requestContext.getAccountId();
        requestContext.setAccountId(accountId);
        try {
            return callerOf(akid, accountId, now) != null;
        } finally {
            requestContext.setAccountId(previousAccountId);
        }
    }

    /**
     * Whether a key IAM holds can no longer be used at {@code now}: refused by its signature
     * ({@link #revokedSignatureKey}), or an expired session. {@link #checksCaller} and
     * {@link #additionalResourceRefusal} both ask it, so they treat such a key alike.
     */
    private boolean unusableKey(String akid, boolean accountRootKey, Instant now) {
        return revokedSignatureKey(akid, accountRootKey) || iamService.isExpiredSession(akid, now);
    }

    /**
     * Whether a key other than an account's root key is refused from a signature: an inactive access key, or a
     * long-term API key's credential id, which stands for its user only behind the key's own secret, presented as a
     * bearer token.
     */
    private boolean revokedSignatureKey(String akid, boolean accountRootKey) {
        return !accountRootKey && (iamService.isInactiveAccessKey(akid) || iamService.isApiKeyId(akid));
    }

    /**
     * {@link #authorizeEntryResource} for a request another service sends on with the caller's own credential, such
     * as the S3 read CloudFront makes with the signature a viewer sent: that request reaches the resource from the
     * service, not over the connection being served, so it carries none of this connection's keys
     * ({@link IamConditionContextResolver#putConnectionKeys}). It carries the tags of the object it reads
     * ({@link IamConditionContextResolver#existingObjectTags}), as the object's own request does.
     */
    public void authorizeForwardedEntryResource(String authorizationHeader, String action, String resource) {
        authorizeForwardedEntryResource(authorizationHeader, action, resource, Map.of());
    }

    /**
     * {@link #authorizeForwardedEntryResource(String, String, String)} with the condition keys {@code requestKeys} the
     * service's own request carries, such as {@code aws:ViaAWSService}.
     */
    public void authorizeForwardedEntryResource(String authorizationHeader, String action, String resource,
                                                Map<String, List<String>> requestKeys) {
        Map<String, List<String>> conditions = new LinkedHashMap<>(requestKeys);
        Map<String, List<String>> tags = conditionContextResolver.resourceTags(action, resource);
        if (tags != null) {
            conditions.putAll(tags);
        }
        Map<String, List<String>> objectTags = conditionContextResolver.existingObjectTags(action, resource);
        if (objectTags != null) {
            objectTags.forEach(conditions::putIfAbsent);
        }
        authorizeForwardedResource(authorizationHeader, action, resource, conditions);
    }

    /**
     * {@link #authorizeAdditionalResource(String, String, String, Map)} for a request another service sends on with the
     * caller's own credential, as {@link #authorizeForwardedEntryResource} has it: it carries none of this
     * connection's keys, and no endpoint policy of this connection applies to it. A call made with forward access
     * sessions ({@code requestConditions} holding the values the guide gives one) carries the request's own source
     * address as the request carried it ({@link #decidedConnection}).
     */
    public void authorizeForwardedResource(String authorizationHeader, String action, String resource,
                                           Map<String, List<String>> requestConditions) {
        authorizeForwardedResource(authorizationHeader, action, resource, null, requestConditions);
    }

    /**
     * {@link #authorizeForwardedResource(String, String, String, Map)} for a request the service makes in
     * {@code region}, which can differ from the Region of the request being served: it is the one the condition keys
     * that take the Region called hold. Null for the Region of the request being served.
     */
    public void authorizeForwardedResource(String authorizationHeader, String action, String resource, String region,
                                           Map<String, List<String>> requestConditions) {
        throwRefusal(additionalResourceRefusal(authorizationHeader, action, resource, null, null, null,
                requestConditions, null, region));
    }

    /**
     * Authorizes a secondary resource with the condition keys {@code requestConditions} gives, values its
     * handler reads from the request {@link #filter} has authorized: GetClusterCredentials checks
     * {@code redshift:CreateClusterUser} with the {@code redshift:DbUser} of its own {@code DbUser}, so a
     * policy can scope it to {@code dbuser:<cluster>/${redshift:DbUser}}.
     */
    public void authorizeAdditionalResource(
            String authorizationHeader,
            String action,
            String resource,
            Map<String, List<String>> requestConditions) {
        authorizeAdditionalResource(authorizationHeader, action, resource, null, null, null, requestConditions,
                requestConnection());
    }

    /**
     * Authorizes a request a handler has its service make to another as the caller, which the generated table gives
     * the handler's operation ({@link IamAuthorizedActions#forwarded}), as {@link #abortIfForwardedDenied} checks a
     * snapshot's key: {@code use}'s action on the resource {@code name} names in the action's service, found in the
     * account and Region an ARN names, else in {@code account}, the caller's where it is null, and {@code region},
     * checked as the caller against the resource's own policy with {@code aws:ViaAWSService} true, the action's
     * {@code ViaService} key naming the service's endpoint there, and the request's own source address as the request
     * carried it ({@link #decidedConnection}). An S3 PutObject encrypting with a customer managed
     * key has S3 ask KMS for {@code kms:GenerateDataKey} so, and an AWS managed key is decided by the key policy it
     * holds. Nothing is checked for a name the action's service holds nothing under, which the handler takes as it
     * does with IAM enforcement off; one it holds but no longer acts on
     * (a disabled key) is refused, as that service refuses it. The request also carries the keys its JSON body
     * {@code request} gives, where it has one ({@link IamConditionContextResolver#jsonRequestConditions}): the
     * encryption context S3 sends KMS gives {@code kms:EncryptionContext:aws:s3:arn}. The resource's own keys, its
     * tags among them, are read as a request naming it directly reads them
     * ({@link IamConditionContextResolver#withResourceContext}). Nothing is checked with IAM enforcement off, or for a
     * request naming no credential.
     */
    public void authorizeForwarded(String authorizationHeader, IamAuthorizedActions.Forwarded use, String name,
                                   String account, String region, JsonNode request) {
        Optional<String> target = forwardedTarget(authorizationHeader, use, name, account, region);
        if (target.isEmpty()) {
            return;
        }
        if (!forwardedService(use).usable(target.get())) {
            LOG.infov("IAM enforcement DENY: action={0} resource={1}, which its service does not act on",
                    use.action(), loggable(target.get()));
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
        authorizeAdditionalResource(authorizationHeader, use.action(), target.get(), null, null, null,
                forwardedContext(authorizationHeader, use, target.get(), region, request), null);
    }

    /**
     * As {@link #authorizeForwarded}, with the policies' refusal returned rather than thrown, in the words the action's
     * service refuses its own caller with, for a handler whose service relays them under an error of its own: Step
     * Functions answers a caller KMS refuses with {@code KmsAccessDeniedException} and KMS's message. Empty when the
     * policies allow the request or nothing is checked. Only the policies are read: whether the action's service still
     * acts on the resource, which it answers with another error, is left to the handler.
     */
    public Optional<String> forwardedRefusal(String authorizationHeader, IamAuthorizedActions.Forwarded use,
                                             String name, String account, String region, JsonNode request) {
        return forwardedTarget(authorizationHeader, use, name, account, region).flatMap(target ->
                forwardedRefusal(authorizationHeader, use, target,
                        forwardedContext(authorizationHeader, use, target, region, request)));
    }

    /**
     * As {@link #forwardedRefusal}, for a request no operation of AWS's models describes, which carries the condition
     * keys {@code conditions} gives beside those every forwarded request does: the accept Secrets Manager makes on a
     * replica in another account.
     */
    public Optional<String> forwardedRefusalWith(String authorizationHeader, IamAuthorizedActions.Forwarded use,
                                                 String name, String account, String region,
                                                 Map<String, List<String>> conditions) {
        return forwardedTarget(authorizationHeader, use, name, account, region).flatMap(target -> {
            Map<String, List<String>> context = new HashMap<>(
                    forwardedContext(authorizationHeader, use, target, region, null));
            context.putAll(conditions);
            return forwardedRefusal(authorizationHeader, use, target, context);
        });
    }

    private Optional<String> forwardedRefusal(String authorizationHeader, IamAuthorizedActions.Forwarded use,
                                              String target, Map<String, List<String>> context) {
        return additionalResourceRefusal(authorizationHeader, use.action(), target, null, null, null, context, null,
                null).map(refusal -> AccessDeniedMessages.notAuthorized(refusal.callerArn(), use.action(), target,
                        refusal.reason()));
    }

    /** The service a forwarded request goes to, as it holds its resources; null for one holding none by name. */
    private StoredResourceArns forwardedService(IamAuthorizedActions.Forwarded use) {
        return arnBuilder.forwardedService(use);
    }

    /**
     * The ARN of the resource a forwarded request's policies are checked on ({@link #authorizeForwarded}); empty when
     * nothing is checked.
     */
    private Optional<String> forwardedTarget(String authorizationHeader, IamAuthorizedActions.Forwarded use,
                                             String name, String account, String region) {
        if (!enforces() || authorizationHeader == null || name == null || name.isBlank()) {
            return Optional.empty();
        }
        StoredResourceArns service = forwardedService(use);
        String akid = accountResolver.extractAccessKeyId(authorizationHeader);
        if (service == null || akid == null) {
            return Optional.empty();
        }
        return service.findInAccount(use.type(), List.of(name),
                account != null ? account : resolveCredentialAccountId(akid, authorizationHeader), region);
    }

    /**
     * The condition keys a forwarded request on {@code target} carries ({@link #authorizeForwarded}), a name in it
     * naming a resource of the account of the credential {@code authorizationHeader} signs with.
     */
    private Map<String, List<String>> forwardedContext(String authorizationHeader, IamAuthorizedActions.Forwarded use,
                                                       String target, String region, JsonNode request) {
        return conditionContextResolver.forwardedConditions(use, target, region, requestPartition(),
                resolveCredentialAccountId(accountResolver.extractAccessKeyId(authorizationHeader),
                        authorizationHeader), request);
    }

    /**
     * Authorizes a secondary resource for a request {@link #filter} never sees, such as a WebSocket upgrade,
     * with the condition keys the request carries in the members {@code request-condition-keys.json} names
     * for {@code action}, read through {@code parameter}, and those {@code resource} gives it, its tags among them
     * ({@link IamConditionContextResolver#withResourceContext}).
     */
    public void authorizeRequestParameters(
            String authorizationHeader,
            String action,
            String resource,
            Function<String, String> parameter) {
        Map<String, List<String>> context = conditionContextResolver.withResourceContext(
                IamConditionContextResolver.requestConditions(action, parameter), action, resource);
        authorizeAdditionalResource(authorizationHeader, action, resource, context == null ? Map.of() : context);
    }

    /**
     * Authorizes a browser POST upload, a PostObject, on {@code resource} as the actions the IAM table gives it
     * ({@link IamAuthorizedActions#postObject}: {@code s3:PutObject}).
     * Its credential is only in the form body, so {@link #filter} never sees it, and a denial is
     * recorded in CloudTrail here, under {@code PostObject}, as the denials {@link #filter} refuses
     * are recorded under their operation. AWS's S3 developer guide lists PostObject among "the
     * object-level API actions that are logged as CloudTrail events". The denial is recorded in
     * {@code region}, the one the form's credential names, as a presigned URL's is in the one its
     * query credential names.
     */
    public void authorizePostObject(String authorizationHeader, String resource, String region) {
        authorizePostObject(authorizationHeader, resource, region, null);
    }

    /**
     * {@link #authorizePostObject(String, String, String)} with {@code requestConditions}, the keys the form gives, and
     * each checked resource's own ({@link IamConditionContextResolver#withResourceContext}), as {@link #filter} checks
     * a resource a request names: an access point's tags for the object through it.
     */
    public void authorizePostObject(String authorizationHeader, String resource, String region,
                                    Map<String, List<String>> requestConditions) {
        for (String action : IamAuthorizedActions.postObject()) {
            for (String checked : throughAccessPoint(resource)) {
                authorizeAdditionalResource(authorizationHeader, action, checked, null, null,
                        new DeniedEvent("PostObject", region), postObjectContext(requestConditions, action, checked),
                        requestConnection());
            }
        }
    }

    /**
     * Authorizes the tags a browser POST upload sets, as the tagging action the tag-on-create table gives them, on
     * {@code resource}, recording a denial as {@link #authorizePostObject} does.
     */
    public void authorizePostObjectTagging(String authorizationHeader, String action, String resource, String region,
                                           Map<String, List<String>> requestConditions) {
        for (String checked : throughAccessPoint(resource)) {
            authorizeAdditionalResource(authorizationHeader, action, checked, null, null,
                    new DeniedEvent("PostObject", region), postObjectContext(requestConditions, action, checked),
                    requestConnection());
        }
    }

    /** The keys a browser POST upload's check of {@code action} on {@code resource} carries: the form's and its own. */
    private Map<String, List<String>> postObjectContext(Map<String, List<String>> requestConditions, String action,
                                                        String resource) {
        return conditionContextResolver.withResourceContext(requestConditions == null ? Map.of() : requestConditions,
                action, resource);
    }

    /**
     * The resources a check of {@code resource} for the request is made on: {@code resource} and, for a request made
     * through an access point, first the resource through it ({@link AccessPointRequests#through}).
     */
    private List<String> throughAccessPoint(String resource) {
        return AccessPointRequests.through(requestContext.getS3AccessPointOperation(), List.of(resource),
                requestContext.getS3AccessPointArn());
    }

    /** A CloudTrail record to write when IAM refuses a request: its event name and its Region. */
    private record DeniedEvent(String name, String region) {
    }

    /**
     * Records in CloudTrail, under {@code PostObject} in {@code region}, a browser POST upload to {@code resource} that
     * a check of what S3 asks another service for as its caller refused with {@code refusal}
     * ({@link #authorizeForwarded}), as {@link #authorizePostObject} records the POST's own refusals: no filter sees
     * the form's credential, and no response filter records a POST.
     */
    public void recordPostObjectDenial(String authorizationHeader, String resource, String region,
                                       AwsException refusal) {
        emitS3Denial(accountResolver.extractAccessKeyId(authorizationHeader), "PostObject", Map.of(), null, resource,
                region, refusal.getMessage());
    }

    /**
     * The account that owns the credential {@code authorizationHeader} names, read as {@link #authorizeForwarded}
     * reads its caller's: a browser POST's form credential, which no filter reads.
     */
    public String credentialAccountId(String authorizationHeader) {
        return resolveCredentialAccountId(accountResolver.extractAccessKeyId(authorizationHeader), authorizationHeader);
    }

    /**
     * As the public overloads; a denial is also recorded in CloudTrail when {@code deniedEvent} is given, and
     * {@code requestConditions}, when given, joins the condition context. {@code connection} is the one the checked
     * request arrives on, null for one another service sends on.
     */
    private void authorizeAdditionalResource(
            String authorizationHeader,
            String action,
            String resource,
            ResourcePolicyDecision resourcePolicyDecision,
            String resourceOwnerAccountId,
            DeniedEvent deniedEvent,
            Map<String, List<String>> requestConditions,
            RequestConnection connection) {
        throwRefusal(additionalResourceRefusal(authorizationHeader, action, resource, resourcePolicyDecision,
                resourceOwnerAccountId, deniedEvent, requestConditions, connection, null));
    }

    private static void throwRefusal(Optional<CallerRefusal> refused) {
        refused.ifPresent(refusal -> {
            throw new AwsException("AccessDenied", refusal.message(), 403);
        });
    }

    /**
     * What {@link #authorizeAdditionalResource} throws as {@code AccessDenied}, returned: the policies' refusal of the
     * action, empty when they allow it or nothing is checked. A key that can no longer be used is thrown here too.
     * {@code calledIn} is the Region the checked request is made in, null for that of the request being served.
     */
    private Optional<CallerRefusal> additionalResourceRefusal(
            String authorizationHeader,
            String action,
            String resource,
            ResourcePolicyDecision resourcePolicyDecision,
            String resourceOwnerAccountId,
            DeniedEvent deniedEvent,
            Map<String, List<String>> requestConditions,
            RequestConnection connection,
            String calledIn) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (authorizationHeader == null) {
            return Optional.empty();
        }
        String akid = accountResolver.extractAccessKeyId(authorizationHeader);
        if (akid == null || LEGACY_ACCESS_KEY_ID.equals(akid)) {
            return Optional.empty();
        }
        if (extractCredentialScope(authorizationHeader) == null) {
            return Optional.empty();
        }
        // Refused below in the vocabulary of the action's service, the one serving the request: S3 answers a
        // DeleteObjects signed for s3express, a namespace of its own, with its own codes.
        String credentialScope = action.split(":", 2)[0];

        String accountId = resolveCredentialAccountId(akid, authorizationHeader);
        String previousAccountId = requestContext.getAccountId();
        requestContext.setAccountId(accountId);
        try {
            // A key IAM holds but that can no longer be used is refused here as filter() refuses it,
            // for the requests whose key filter() has not checked: a presigned POST, whose credential
            // is only in the form body, and DeleteObjects, a route no action maps, where filter()
            // returns before its key checks. Otherwise an inactive key would act with its user's
            // policies, and resolveCallerContext would delete an expired session, which would then
            // read as a key that exists nowhere. For a second resource of a request filter() has
            // authorized, the key has already passed these checks.
            boolean accountRootKey = akid.equals(accountId);
            // One moment for both lookups, as in filter(): a session expiring between them would
            // otherwise be deleted and then allowed below as a credential with no context.
            Instant now = clock.instant();
            // A long-term API key's credential id is refused from a signature as filter() refuses it, before an
            // expired session is.
            if (unusableKey(akid, accountRootKey, now)) {
                throw revokedSignatureKey(akid, accountRootKey)
                        ? unrecognizedClientException(credentialScope) : expiredTokenException(credentialScope);
            }

            // No unknown-key rejection here, unlike filter(). For a second resource of a request
            // filter() has authorized (CopyObject's source, RotateSecret's rotation function, the
            // secrets behind SSM GetParameter) the credential is the one filter() evaluated, and
            // filter() refuses an unknown key before the handler runs. Two callers reach here with
            // a key filter() has not checked: a presigned POST, whose credential is only in the
            // form body, and DeleteObjects, where filter() returns before its key checks because
            // no action maps the route. For both, S3 refuses an unknown key itself, under S3 auth
            // enforcement by verifying the signature and under IAM enforcement alone by asking
            // whether IAM holds the key.
            String region = calledIn == null ? requestRegion() : calledIn;
            // A service's key is decided as filter() decides it, by the resource's policy alone.
            Optional<ServicePrincipalKeys.Key> serviceKey = iamService.servicePrincipalKey(akid);
            if (serviceKey.isPresent()) {
                return serviceAllowed(serviceKey.get(), action, resource,
                        requestConditions == null ? Map.of() : requestConditions) ? Optional.empty()
                        : Optional.of(new CallerRefusal(ServiceCallAuthorizer.principalOf(serviceKey.get().service(),
                                serviceKey.get().sourceArn(), resource), null, accessDeniedMessage(action)));
            }
            Caller caller = callerOf(akid, accountId, now);
            if (caller == null) {
                return Optional.empty();
            }

            Map<String, List<String>> conditionContext = null;
            if (caller.arns().isPresent()) {
                conditionContext = new HashMap<>();
                caller.arns().get().putPrincipalKeys(conditionContext);
            }
            if (requestConditions != null && !requestConditions.isEmpty()) {
                if (conditionContext == null) {
                    conditionContext = new HashMap<>();
                }
                conditionContext.putAll(requestConditions);
            }
            // The keys of the access point the resource is read through (a copy's source), or that it names.
            Map<String, List<String>> pointKeys = new HashMap<>();
            conditionContextResolver.putAccessPointKeys(requestContext.getS3AccessPointOperation(), resource, null,
                    pointKeys);
            if (!pointKeys.isEmpty()) {
                if (conditionContext == null) {
                    conditionContext = new HashMap<>();
                }
                conditionContext.putAll(pointKeys);
            }

            Decided decided = decideAs(caller, accountId, region, action, resource, conditionContext,
                    resourcePolicyDecision, resourceOwnerAccountId, connection);
            if (decided.decision() != Decision.DENY) {
                return Optional.empty();
            }
            // The owner and the resource policy decision as the decision resolved them: a presigned POST names
            // neither, and a caller outside the owner's organization is told Access Denied alone.
            String callerArn = callerArn(caller.arns().orElse(null), accountId, akid);
            LOG.infov("IAM enforcement DENY: akid={0} caller={1} action={2} resource={3}", loggable(akid),
                    loggable(callerArn), loggable(action), loggable(resource));
            String reason = refusalReason(decided.explained(), caller.context(), akid, action);
            String denyMessage = refusalMessage(callerArn, accountId, decided.resourceOwnerAccountId(), action,
                    resource, reason);
            if (deniedEvent != null) {
                emitS3Denial(akid, deniedEvent.name(), Map.of(), null, resource, deniedEvent.region(), denyMessage);
            }
            return Optional.of(new CallerRefusal(callerArn, reason, denyMessage));
        } finally {
            requestContext.setAccountId(previousAccountId);
        }
    }

    /**
     * Why the caller of the current request may not have the operation's service run {@code statement} as it, as AWS
     * words the denial of the first request the statement makes that is refused ("User: <caller> is not authorized
     * to perform: <action> on resource: <resource> because no identity-based policy allows the <action> action"). The
     * requests are the IAM table's ({@link RequestResources#statementRequests}), on the resources {@code names}
     * names in the request's partition, Region and account. Each is checked as a forwarded request is, with
     * {@code aws:ViaAWSService} true and the keys that say who is calling, the resource's own policy deciding beside
     * the caller's where its service holds one. Athena runs a DDL statement against the Glue Data Catalog this way and
     * reports a refusal as the query's failure rather than the request's, so the refusal is returned for the service
     * to report. Empty when every request is allowed, IAM enforcement is off, or the request carries no key IAM
     * checks.
     */
    public Optional<String> statementRefusal(String operation, String statement, Map<String, String> names,
                                             boolean partitioned) {
        if (!enforces()) {
            return Optional.empty();
        }
        return serviceRequestRefusal(RequestResources.statementRequests(operation, statement, names, partitioned,
                requestPartition(), requestRegion(), requestContext.getAccountId()));
    }

    /**
     * As {@link #statementRefusal}, for one request the operation's service makes as the caller: Athena writing a
     * statement's result to the caller's output location.
     */
    public Optional<String> serviceRequestRefusal(String action, String resource) {
        return serviceRequestRefusal(action, resource, Map.of());
    }

    /**
     * {@link #serviceRequestRefusal(String, String)}, for a request that carries the condition keys
     * {@code requestKeys} itself, such as the tags of what it creates.
     */
    public Optional<String> serviceRequestRefusal(String action, String resource,
                                                  Map<String, List<String>> requestKeys) {
        return serviceRequestRefusal(List.of(new RequestResources.StatementRequest(action, resource)),
                requestConnection(), requestKeys);
    }

    /**
     * Whether the caller of the current request may have the service of its operation create {@code created}, the
     * service-linked role the operation creates when the account has none yet, as {@code roleArn}: the request the
     * service makes to IAM as the caller ({@code iam:CreateServiceLinkedRole}), decided as
     * {@link #serviceRequestRefusal(String, String, Map)} decides it, with the condition keys its members carry as IAM
     * reads them from a request it receives ({@code iam:AWSServiceName}). The DynamoDB developer guide: "You must
     * configure permissions to allow an IAM entity (such as a user, group, or role) to create, edit, or delete a
     * service-linked role". The request is called via the service creating the role
     * ({@link IamConditionContextResolver#putForwardingService}). Empty when allowed, and with IAM enforcement off;
     * else the refusal's message.
     */
    public Optional<String> createdRoleRefusal(IamAuthorizedActions.CreatedRole created, String roleArn) {
        return serviceRequestRefusal(created.action(), roleArn,
                conditionContextResolver.createdRoleConditions(created));
    }

    /**
     * {@link #serviceRequestRefusal(String, String)} for the caller of the current request, to be asked on any thread
     * and after the request was answered: a query learns some of what it writes only while it runs. The connection the
     * request arrived on still gives the condition keys, through no VPC endpoint, and its source address only as the
     * request carried it ({@link #decidedConnection}). A caller IAM no longer holds
     * by then (a deleted user, key or role, an expired session), or whose access key is no longer active, is refused,
     * as {@link #filter} refuses a request signed with such a key, and as no policy allows a principal that is gone
     * anything: the IAM user guide's forward access sessions page says "The service that receives a subsequent FAS
     * request also checks the permissions of the same IAM principal". The refusal names the caller as the request
     * did.
     */
    public BiFunction<String, String, Optional<String>> serviceRequestCheck() {
        CallerRequestCheck check = callerRequestCheck();
        return (action, resource) -> check.refusal(null, action, resource);
    }

    /**
     * {@link #serviceRequestCheck}, for requests that name the service making them by its endpoint, which each is
     * called via ({@link IamConditionContextResolver#putForwardingService}), none for a null endpoint.
     */
    public CallerRequestCheck callerRequestCheck() {
        if (!enforces()) {
            return CallerRequestCheck.UNCHECKED;
        }
        DeferredCaller caller = deferredCaller();
        return (endpoint, action, resource) -> caller.call(requestContext, () -> {
            Map<String, List<String>> calledVia = new HashMap<>();
            IamConditionContextResolver.putForwardingService(calledVia, endpoint);
            return serviceRequestRefusal(List.of(new RequestResources.StatementRequest(action, resource)),
                    caller.connection(), calledVia, caller.callerArn(), true);
        });
    }

    /**
     * {@link #callerRequestCheck}, for requests carrying condition keys of their own, the tags of what they create
     * ({@code aws:RequestTag}) among them: the calls CloudFormation's resource handlers make as a stack operation's
     * caller, after its request was answered, called via CloudFormation.
     */
    public KeyedRequestCheck keyedRequestCheck() {
        if (!enforces()) {
            return KeyedRequestCheck.UNCHECKED;
        }
        DeferredCaller caller = deferredCaller();
        return (endpoint, action, resource, keys) -> caller.call(requestContext, () -> {
            Map<String, List<String>> context = new HashMap<>(keys);
            IamConditionContextResolver.putForwardingService(context, endpoint);
            return serviceRequestRefusal(List.of(new RequestResources.StatementRequest(action, resource)),
                    caller.connection(), context, caller.callerArn(), true);
        });
    }

    /**
     * {@link #authorizeForwarded} for the caller of the current request, asked as {@link #serviceRequestCheck} asks
     * its checks: on any thread, after the request was answered, a caller IAM no longer holds refused. A request the
     * service of the caller's request makes to another as the caller on what that service holds by {@code name}, read
     * in {@code account} (the caller's where null) and {@code region}, is decided against the policies IAM holds when
     * asked and the resource's own, with the condition keys {@code use} gives it and those its body {@code request}
     * carries ({@link IamConditionContextResolver#forwardedConditions}). Nothing is checked for a name its service
     * holds nothing under, and one it holds but no longer acts on (a disabled key) is refused, as
     * {@link #authorizeForwarded} decides them. It is decided on no connection, as {@link #authorizeForwarded} decides
     * it: the service sends the request, not the caller over the connection its own request arrived on. It carries the
     * request's own source address as the request carried it ({@link #decidedConnection}).
     */
    public ForwardedRequestCheck forwardedRequestCheck() {
        if (!enforces()) {
            return ForwardedRequestCheck.UNCHECKED;
        }
        DeferredCaller caller = deferredCaller();
        return (calledVia, use, name, account, region, request) -> caller.call(requestContext,
                () -> deferredForwardedRefusal(caller, calledVia, use, name, account, region, request));
    }

    /**
     * What the service of the current request's operation checks again of its caller while the operation runs, asked
     * as {@link #serviceRequestCheck} asks its checks: on any thread, after the request was answered, against the
     * policies IAM holds when asked, a caller IAM no longer holds refused. Each is the decision the request had at its
     * start, made again: an action of the operation's on a resource, decided as the caller's own request on the
     * connection the request arrived on, and a request the operation makes to another service on what a resource
     * holds, decided as {@link #abortIfHeldUseDenied} decides it (a table's customer managed key). The DynamoDB
     * developer guide: "DynamoDB checks the caller's permissions again while the operation runs." Unchecked with IAM
     * enforcement off.
     */
    public OperationRecheck operationRecheck() {
        return enforces() ? new DeferredRecheck(deferredCaller()) : OperationRecheck.UNCHECKED;
    }

    /** What {@link #operationRecheck} asks again; each empty when allowed, else the refusal's message. */
    public interface OperationRecheck {

        OperationRecheck UNCHECKED = new OperationRecheck() {
            @Override
            public Optional<String> action(String action, String resource) {
                return Optional.empty();
            }

            @Override
            public Optional<String> held(IamAuthorizedActions.HeldUse held, String resource) {
                return Optional.empty();
            }
        };

        /** The operation's {@code action} on {@code resource}. */
        Optional<String> action(String action, String resource);

        /** The request {@code held} gives the operation on what {@code resource} holds. */
        Optional<String> held(IamAuthorizedActions.HeldUse held, String resource);
    }

    private final class DeferredRecheck implements OperationRecheck {

        private final DeferredCaller caller;

        private DeferredRecheck(DeferredCaller caller) {
            this.caller = caller;
        }

        @Override
        public Optional<String> action(String action, String resource) {
            return caller.call(requestContext, () -> serviceRequestRefusal(
                    List.of(new RequestResources.StatementRequest(action, resource)), caller.connection(), Map.of(),
                    caller.callerArn(), false));
        }

        @Override
        public Optional<String> held(IamAuthorizedActions.HeldUse held, String resource) {
            return caller.call(requestContext, () -> deferredHeldRefusal(caller, held, resource));
        }
    }

    /**
     * {@link #abortIfHeldUseDenied} for one resource, returning the refusal: nothing checked where its service holds no
     * target there, a target it no longer acts on refused in the words the request was, the rest decided as the
     * caller on the connection its request arrived on, as at the start.
     */
    private Optional<String> deferredHeldRefusal(DeferredCaller caller, IamAuthorizedActions.HeldUse held,
                                                 String resource) {
        IamAuthorizedActions.Forwarded use = held.use();
        StoredResourceArns service = forwardedService(use);
        Optional<RequestResources.Within> holder = RequestResources.within(resource, held.of());
        Optional<String> target = service == null || holder.isEmpty() ? Optional.empty()
                : arnBuilder.heldTarget(held, holder.get());
        if (target.isEmpty()) {
            return Optional.empty();
        }
        if (!service.usable(target.get())) {
            LOG.infov("IAM enforcement DENY: action={0} resource={1}, which its service does not act on",
                    use.action(), loggable(target.get()));
            return Optional.of(accessDeniedMessage(use.action()));
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(holder.get().arn());
        return serviceRequestRefusal(List.of(new RequestResources.StatementRequest(use.action(), target.get())),
                caller.connection(), conditionContextResolver.forwardedConditions(use, target.get(), arn.region(),
                        caller.partition(), arn.accountId(), held.request(holder.get())),
                caller.callerArn(), true);
    }

    /** A check of a request a service makes to another as a caller taken earlier ({@link #forwardedRequestCheck}). */
    @FunctionalInterface
    public interface ForwardedRequestCheck {

        /** Checks nothing, as with IAM enforcement off. */
        ForwardedRequestCheck UNCHECKED = (calledVia, use, name, account, region, request) -> Optional.empty();

        /**
         * The refusal of {@code use} on what its service holds by {@code name}; empty where it is allowed.
         * {@code calledVia} is the endpoint of the service whose request has {@code use}'s service make it for the
         * caller, first of the services it is called via ({@link IamConditionContextResolver#putForwardingServices}),
         * null for none.
         */
        Optional<String> refusal(String calledVia, IamAuthorizedActions.Forwarded use, String name, String account,
                                 String region, JsonNode request);
    }

    /** A check of a request a service makes as a caller taken earlier ({@link #callerRequestCheck}). */
    @FunctionalInterface
    public interface CallerRequestCheck {

        /** Checks nothing, as with IAM enforcement off. */
        CallerRequestCheck UNCHECKED = (endpoint, action, resource) -> Optional.empty();

        /**
         * The refusal of {@code action} on {@code resource}, a request the service whose endpoint is {@code endpoint}
         * makes, null for one not named; empty where it is allowed.
         */
        Optional<String> refusal(String endpoint, String action, String resource);
    }

    /** {@link CallerRequestCheck} for a request carrying condition keys of its own ({@link #keyedRequestCheck}). */
    @FunctionalInterface
    public interface KeyedRequestCheck {

        /** Checks nothing, as with IAM enforcement off. */
        KeyedRequestCheck UNCHECKED = (endpoint, action, resource, keys) -> Optional.empty();

        /**
         * The refusal of {@code action} on {@code resource} with the condition keys {@code keys}, a request the service
         * whose endpoint is {@code endpoint} makes; empty where it is allowed.
         */
        Optional<String> refusal(String endpoint, String action, String resource, Map<String, List<String>> keys);
    }

    /**
     * What a check asked after the current request was answered acts as: the request's account, Region, partition,
     * credentials and connection, and the caller's ARN as the request named it.
     */
    private record DeferredCaller(String accountId, String region, String partition, String accessKeyId,
                                  String sessionToken, RequestConnection connection, String callerArn,
                                  Map<String, List<String>> forwardedConnectionKeys) {

        /**
         * {@code body} with the request's credentials in scope ({@link RequestScopes#callAsCaller}), and the request's
         * keys a call a service makes for it carries ({@link RequestContext#callWithForwardedConnectionKeys}).
         */
        <T> T call(RequestContext context, Supplier<T> body) {
            return RequestScopes.callAsCaller(accountId, region, accessKeyId, sessionToken,
                    () -> context.callWithForwardedConnectionKeys(forwardedConnectionKeys, body));
        }
    }

    private DeferredCaller deferredCaller() {
        String accountId = requestContext.getAccountId();
        String accessKeyId = requestContext.getAccessKeyId();
        return new DeferredCaller(accountId, requestRegion(), requestPartition(), accessKeyId,
                requestContext.getSessionToken(), requestConnection(), accessKeyId == null ? null
                        : callerArn(iamService.resolveCallerArns(accessKeyId).orElse(null), accountId, accessKeyId),
                requestContext.getForwardedConnectionKeys());
    }

    private Optional<String> deferredForwardedRefusal(DeferredCaller caller, String calledVia,
                                                      IamAuthorizedActions.Forwarded use, String name, String account,
                                                      String region, JsonNode request) {
        StoredResourceArns service = forwardedService(use);
        if (service == null || name == null || name.isBlank()) {
            return Optional.empty();
        }
        Optional<String> target = service.findInAccount(use.type(), List.of(name),
                account != null ? account : caller.accountId(), region);
        if (target.isEmpty()) {
            return Optional.empty();
        }
        if (!service.usable(target.get())) {
            LOG.infov("IAM enforcement DENY: action={0} resource={1}, which its service does not act on",
                    use.action(), loggable(target.get()));
            return Optional.of("Access Denied");
        }
        Map<String, List<String>> context = new HashMap<>(conditionContextResolver.forwardedConditions(use,
                target.get(), region, caller.partition(), caller.accountId(), request));
        if (calledVia != null) {
            IamConditionContextResolver.putForwardingServices(context, List.of(calledVia, use.endpoint()));
        }
        return serviceRequestRefusal(List.of(new RequestResources.StatementRequest(use.action(), target.get())),
                null, context, caller.callerArn(), true);
    }

    private String requestRegion() {
        return RegionResolver.regionOrDefault(requestContext.getRegion(), config.defaultRegion());
    }

    private Optional<String> serviceRequestRefusal(List<RequestResources.StatementRequest> requests) {
        return serviceRequestRefusal(requests, requestConnection());
    }

    private Optional<String> serviceRequestRefusal(List<RequestResources.StatementRequest> requests,
                                                   RequestConnection connection) {
        return serviceRequestRefusal(requests, connection, Map.of());
    }

    private Optional<String> serviceRequestRefusal(List<RequestResources.StatementRequest> requests,
                                                   RequestConnection connection,
                                                   Map<String, List<String>> requestKeys) {
        return serviceRequestRefusal(requests, connection, requestKeys, null, true);
    }

    /**
     * {@link #serviceRequestRefusal(List, RequestConnection, Map)}, refusing a caller IAM no longer holds, or whose
     * access key is no longer active, as {@code unheldCallerArn} where it is given, for a check asked after the request
     * was answered ({@link #serviceRequestCheck}); null lets one act unchecked, as on the request's own thread, where
     * {@link #filter} has already refused an inactive key. A request not {@code forwarded} is the caller's own, asked
     * again ({@link #operationRecheck}), and carries none of the keys a call a service makes for its caller holds.
     */
    private Optional<String> serviceRequestRefusal(List<RequestResources.StatementRequest> requests,
                                                   RequestConnection connection,
                                                   Map<String, List<String>> requestKeys, String unheldCallerArn,
                                                   boolean forwarded) {
        String akid = requestContext.getAccessKeyId();
        if (!enforces() || akid == null || LEGACY_ACCESS_KEY_ID.equals(akid)) {
            return Optional.empty();
        }
        String accountId = requestContext.getAccountId();
        // A service's key is decided by each resource's policy alone, as filter() decides it.
        Optional<ServicePrincipalKeys.Key> serviceKey = iamService.servicePrincipalKey(akid);
        if (serviceKey.isPresent()) {
            return requests.stream()
                    .filter(request -> !serviceAllowed(serviceKey.get(), request.action(), request.resource(),
                            requestKeys))
                    .findFirst().map(request -> accessDeniedMessage(request.action()));
        }
        boolean deactivated = unheldCallerArn != null && !akid.equals(accountId)
                && iamService.isInactiveAccessKey(akid);
        Caller caller = deactivated ? null : callerOf(akid, accountId, clock.instant());
        if (caller == null) {
            if (unheldCallerArn == null || requests.isEmpty()) {
                return Optional.empty();
            }
            RequestResources.StatementRequest request = requests.getFirst();
            LOG.infov("IAM enforcement DENY: akid={0} caller={1} action={2} resource={3}, a caller IAM no longer holds "
                    + "or whose key is inactive",
                    loggable(akid), loggable(unheldCallerArn), loggable(request.action()),
                    loggable(request.resource()));
            return Optional.of(AccessDeniedMessages.notAuthorized(unheldCallerArn, request.action(),
                    request.resource(), AccessDeniedMessages.PolicyType.IDENTITY_BASED_POLICY.noAllow(
                            request.action())));
        }
        String region = requestRegion();
        for (RequestResources.StatementRequest request : requests) {
            Map<String, List<String>> callContext = new HashMap<>(requestKeys);
            caller.arns().ifPresent(arns -> arns.putPrincipalKeys(callContext));
            if (forwarded) {
                IamConditionContextResolver.putForwardedCallValues(callContext);
            }
            Map<String, List<String>> context = conditionContextResolver.withResourceContext(callContext,
                    request.action(), request.resource());
            Decided decided = decideAs(caller, accountId, region, request.action(), request.resource(), context,
                    null, null, connection);
            if (decided.decision() != Decision.DENY) {
                continue;
            }
            String user = callerArn(caller.arns().orElse(null), accountId, akid);
            LOG.infov("IAM enforcement DENY: akid={0} caller={1} action={2} resource={3}, which its service {4} the "
                    + "caller", loggable(akid), loggable(user), loggable(request.action()),
                    loggable(request.resource()), forwarded ? "makes as" : "checks again for");
            String reason = AccessDeniedMessages.reason(decided.explained().refusal(), caller.context(),
                    iamService.heldPolicies(akid).orElse(null), request.action());
            return Optional.of(AccessDeniedMessages.notAuthorized(user, request.action(), request.resource(), reason));
        }
        return Optional.empty();
    }

    /** The context a key acts with, its service control policies applied, and the ARNs that say who is calling. */
    private record Caller(CallerContext context, Optional<CallerArns> arns, boolean accountRootKey) {
    }

    /**
     * A decision as its record explains it, and the resource's owner as the decision resolved it, which a refusal
     * names.
     */
    private record Decided(DecisionRecord explained, String resourceOwnerAccountId) {

        private Decision decision() {
            return explained.decision();
        }
    }

    /**
     * The access denied message for {@code action} on {@code resource}: the caller, the action, the resource and
     * the policy that refused it, as S3's guide gives them for a caller in the resource's account or organization
     * ("This context includes the type of policy that denied access, the reason for denial, and information about
     * the IAM user or role that requested access to the resource", S3 User Guide, "Troubleshoot access denied (403
     * Forbidden) errors"). Across organizations S3 answers {@code Access Denied} alone: "Cross-account requests
     * outside of the same organization return a generic Access Denied message". {@code reason} names the policy type
     * that refused it, as the decision record gives it ({@link DecisionRecord#refusal}).
     */
    private String refusalMessage(String callerArn, String accountId, String resourceOwnerAccountId, String action,
                                  String resource, String reason) {
        return toldAccessDeniedAlone(accountId, resourceOwnerAccountId, action) ? "Access Denied"
                : AccessDeniedMessages.notAuthorized(callerArn, action, "\"" + resource + "\"", reason);
    }

    /**
     * The end of a refusal's message, naming the policy type that refused {@code caller}'s key as {@code decided}
     * records it.
     */
    private String refusalReason(DecisionRecord decided, CallerContext caller, String akid, String action) {
        return AccessDeniedMessages.reason(decided.refusal(), caller, iamService.heldPolicies(akid).orElse(null),
                action);
    }

    /** Whether S3 tells the caller nothing more: the bucket's owner is outside the caller's organization. */
    private boolean toldAccessDeniedAlone(String accountId, String resourceOwnerAccountId, String action) {
        return action.startsWith("s3:") && resourceOwnerAccountId != null && !resourceOwnerAccountId.equals(accountId)
                && !sameOrganization(accountId, resourceOwnerAccountId);
    }

    /**
     * The access denied message for a request a policy refused: the caller, the action, the resource and the policy
     * type that refused it, as the decision record names it ({@link DecisionRecord#refusal}), in the form the API the
     * request reached words it in ({@link AccessDeniedForms}), and otherwise as most do: "Most access denied error
     * messages appear in the format User: user is not authorized to perform: action on resource: resource because
     * context" (IAM User Guide, "Access denied error message examples").
     */
    private String policyRefusal(ContainerRequestContext ctx, String credentialScope, CallerContext caller,
                                 String akid, String accountId, String action, String resource,
                                 DecisionRecord decided) {
        String callerArn = callerArn(caller, accountId, akid);
        String reason = AccessDeniedMessages.reason(decided.refusal(), caller,
                iamService.heldPolicies(akid).orElse(null), action);
        String operation = resolvedOperation(ctx);
        RequestResources.Api api = operation == null ? null : RequestResources.requestApi(operation, ctx);
        ServiceDescriptor service = ProtocolClaim.serviceOf(ctx);
        return AccessDeniedForms.message(credentialScope, api, service == null ? null : service.externalKey(),
                        RequestResources.queryWire(ctx), callerArn, action, resource, reason)
                .orElseGet(() -> AccessDeniedMessages.notAuthorized(callerArn, action, resource, reason));
    }

    /** Whether both accounts belong to one organization. */
    private boolean sameOrganization(String accountId, String otherAccountId) {
        Optional<String> organization = iamService.organizationContextOf(accountId)
                .map(PrincipalOrganization.OrganizationContext::organizationId);
        return organization.isPresent() && organization.equals(iamService.organizationContextOf(otherAccountId)
                .map(PrincipalOrganization.OrganizationContext::organizationId));
    }

    /** The ARN a refusal names {@code caller} by: its principal's, or {@link #keyUserArn} when it has none. */
    private String callerArn(CallerContext caller, String accountId, String akid) {
        return caller.principalArn() != null ? caller.principalArn() : keyUserArn(accountId, akid);
    }

    /** As {@link #callerArn(CallerContext, String, String)}, for the ARNs IAM resolved for the key, null for none. */
    private String callerArn(CallerArns callerArns, String accountId, String akid) {
        return callerArns != null ? callerArns.callerArn() : keyUserArn(accountId, akid);
    }

    /** The user ARN a message names a caller by when IAM resolves no ARN for its key: the key in the user's place. */
    private String keyUserArn(String accountId, String akid) {
        return AwsArnUtils.Arn.global(requestPartition(), "iam", accountId, "user/" + akid).toString();
    }

    /**
     * The caller {@code akid} acts as in {@code accountId}: the policies IAM holds for it, or, for the account's own
     * root key, which IAM holds none for, an allow of everything its service control policies still limit, as
     * {@link #filter} decides it. Null for a key IAM holds nothing for and has nothing else to check it against.
     */
    private Caller callerOf(String akid, String accountId, Instant now) {
        List<List<String>> scpLevels = scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(accountId) : null;
        boolean accountRootPrincipal = false;
        CallerContext caller = iamService.resolveCallerContext(akid, now);
        if (caller == null) {
            if (!akid.equals(accountId)) {
                return null;
            }
            caller = CallerContext.accountRoot();
            accountRootPrincipal = true;
        }
        if (scpLevels != null) {
            caller = caller.withScpLevels(scpLevels);
        }
        Optional<CallerArns> callerArns = accountRootPrincipal
                ? Optional.of(accountRootArns(accountId))
                : iamService.resolveCallerArns(akid);
        if (callerArns.isPresent()) {
            caller = caller.withPrincipalArn(callerArns.get().callerArn());
        }
        return new Caller(caller, callerArns, accountRootPrincipal);
    }

    /**
     * The account that owns {@code resource}, as {@link ResourcePolicyProviders#ownerAccount} answers, except for
     * another account's resource that no resource-based policy can give {@code action} on, as the vendored
     * {@link ResourcePolicyRequirements#givenByNoPolicy} says ("Systems Manager doesn't support resource-based
     * policies"), and that the service of {@code namespace} acts on in that account (a RAM invitation sent to the
     * caller, an SSM document another account owns), as {@link StoredResourceArns#reachedInItsAccount} looks it up:
     * that account has no policy to judge the request by, its service sharing the resource by its own means, so the
     * request is judged within the caller's account and the handler answers whether it was shared.
     */
    private String resourceOwner(String namespace, String action, List<ResourcePolicyProvider.ResourcePolicy> policies,
                                 String resource, String accountId) {
        boolean noPolicy = policies.stream().map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                .allMatch(document -> document == null || document.isBlank());
        return noPolicy && ResourcePolicyRequirements.givenByNoPolicy(action, resource)
                && arnBuilder.reachedInItsAccount(namespace, resource, accountId)
                ? null : ResourcePolicyProviders.ownerAccount(policies, resource);
    }

    /**
     * Whether {@code principalArn}, if it is the root of the account owning {@code resource}, calls {@code action}
     * past the resource's policy: an operation botocore says the owner's root calls past it
     * ({@link IamAuthorizedActions#rootPastPolicy}), or any on a resource whose service's policies do not restrict its
     * owner's root ({@link ResourcePolicyRequirements#restrictsOwnerRoot}). The caller decides whether that root is
     * the owner's.
     */
    private static boolean rootPastPolicy(String principalArn, String action, String resource) {
        return IamAuthorizedActions.rootPastPolicy(principalArn, action)
                || AwsArnShapes.isAccountRoot(principalArn) && !ResourcePolicyRequirements.restrictsOwnerRoot(resource);
    }

    /**
     * Whether the account's root key, as {@code accountRootKey} says the caller is, is decided within its own account
     * on a resource the providers gave {@code policies} for, whatever account its ARN names: none, no provider
     * holding the resource, so no account has a policy on it to grant or refuse the request, as on one the request
     * makes for another account (IAM's CreateDelegationRequest "Creates a delegation request for a customer's AWS
     * account"), which the root's own side decides.
     */
    private static boolean decidedInOwnAccount(boolean accountRootKey,
                                               List<ResourcePolicyProvider.ResourcePolicy> policies) {
        return accountRootKey && policies.isEmpty();
    }

    /** Whether the request {@code ctx} is signed with the bare account-root key; false for a check made off one. */
    private static boolean isAccountRootKey(ContainerRequestContext ctx) {
        return ctx != null && Boolean.TRUE.equals(ctx.getProperty(ACCOUNT_ROOT_KEY_PROPERTY));
    }

    /** The connection the request being checked arrived on, or null for a check made off a request. */
    private RequestConnection requestConnection() {
        return RequestConnection.ofCurrent(currentVertxRequest);
    }

    /**
     * {@code connection}, made through the VPC endpoint the route of its client sends a request for {@code action}
     * called in {@code region} through ({@link RequestEndpoints#route}); as it is for a filter that routes none.
     */
    private RequestConnection routed(RequestConnection connection, String action, String region) {
        return requestEndpoints == null ? connection : requestEndpoints.route(connection, action, region);
    }

    /**
     * The connection a request for {@code action} called in {@code region} is decided on: {@code connection}
     * {@link #routed}, or, for a call a service makes with forward access sessions ({@code context} holding the values
     * the guide gives one), {@code connection} through no VPC endpoint, as the forward access sessions page says the
     * values a VPC endpoint gives the initial request "are not used in FAS requests"
     * ({@link IamGlobalConditionKeys.ForwardedConnection#NOT_USED}), so the endpoint's policy does not decide it
     * either.
     * Such a call has {@code context} take the request's own value of each key the page says it carries the same
     * value of ({@link RequestContext#getForwardedConnectionKeys}): the address of a request that reached a public
     * endpoint, none of one made through a VPC endpoint.
     */
    private RequestConnection decidedConnection(RequestConnection connection, String action, String region,
                                                Map<String, List<String>> context) {
        if (!IamConditionContextResolver.isForwardedCall(context)) {
            return routed(connection, action, region);
        }
        requestContext.getForwardedConnectionKeys().forEach(context::putIfAbsent);
        return connection == null ? null : connection.through(null);
    }

    /**
     * The Region a request for {@code action} on {@code resource}, signed for {@code region}, is called in, which its
     * connection is routed in and the keys that take the Region called hold: the resource's own for a service that
     * serves a resource only at its Region's endpoint ({@link IamGlobalConditionKeys#calledInResourceRegion}), as S3
     * routes it, so a URL presigned for another Region is made through the endpoint of its bucket's and is called in
     * the bucket's Region; {@code region} otherwise, and when the resource's is not known.
     */
    private String regionCalled(String action, String resource, String region) {
        if (resource == null || !calledInResourceRegion(action)) {
            return region;
        }
        String resourceRegion = ResourcePolicyProviders.resourceRegion(resourcePolicyProviders,
                IamAuthorizedActions.namespaceOf(action.split(":", 2)[0]), resource);
        return resourceRegion == null ? region : resourceRegion;
    }

    /**
     * The Region the request being checked, for {@code action} on {@code resources}, signed for {@code region}, is
     * called in: that of the first of its resources called in another ({@link #regionCalled}), and {@code region}
     * when none is.
     */
    private String regionCalled(String action, List<String> resources, String region) {
        for (String resource : resources) {
            String calledIn = regionCalled(action, resource, region);
            if (!region.equals(calledIn)) {
                return calledIn;
            }
        }
        return region;
    }

    /**
     * Whether {@code action}'s service serves a resource only at the endpoint of the resource's own Region
     * ({@link IamGlobalConditionKeys#calledInResourceRegion}).
     */
    private static boolean calledInResourceRegion(String action) {
        return IamGlobalConditionKeys.calledInResourceRegion(IamAuthorizedActions.namespaceOf(action.split(":", 2)[0]));
    }

    /**
     * {@code decided}, with the policy of the VPC endpoint the request was made through deciding beside the others
     * ({@link #endpointRefusal}): a refusal names the VPC endpoint policy.
     * As decided for a request made through no endpoint, and for one another policy explicitly denies.
     */
    private DecisionRecord withEndpointPolicy(DecisionRecord decided, RequestConnection connection,
                                              RequestPrincipal principal, String action, String resource,
                                              Map<String, List<String>> context) {
        if (decided.outcome() == Outcome.EXPLICIT_DENY) {
            return decided;
        }
        Outcome refused = endpointRefusal(connection, principal, action, resource, context);
        if (refused == null || refused == Outcome.IMPLICIT_DENY && decided.outcome() != Outcome.ALLOW) {
            return decided;
        }
        return new DecisionRecord(refused, PolicyLayer.VPC_ENDPOINT, null,
                new Refusal(refused, PolicyLayer.VPC_ENDPOINT, null));
    }

    /**
     * How the policy of the VPC endpoint the request was made through refuses it ({@link RequestEndpoint#refusal});
     * null when it allows it, or the request was made through no endpoint.
     */
    private Outcome endpointRefusal(RequestConnection connection, RequestPrincipal principal, String action,
                                    String resource, Map<String, List<String>> context) {
        RequestEndpoint endpoint = connection == null ? null : connection.endpoint();
        return endpoint == null ? null : endpoint.refusal(evaluator, principal, action, resource, context);
    }

    /**
     * The decision on {@code action} on {@code resource} for {@code caller}, and the context it was made in: the
     * resource's own policy decides beside the caller's, both having to allow across accounts. Without a
     * {@code resourcePolicyDecision} of the caller's own, the policies are resolved here through
     * {@link ResourcePolicyProvider}, under the account they belong to. The grants on the resource decide beside its
     * policy either way ({@link ResourcePolicyProviders#withGrants}): a copy's source S3 decided the bucket policy of
     * is still shared by its ACL. {@code connection} gives the context its keys
     * ({@link IamConditionContextResolver#putConnectionKeys}), as {@link #decidedConnection} decides it.
     */
    private Decided decideAs(Caller caller, String accountId, String region, String action, String resource,
                             Map<String, List<String>> conditionContext, ResourcePolicyDecision resourcePolicyDecision,
                             String resourceOwnerAccountId, RequestConnection connection) {
        ResourcePolicyDecision effectiveDecision = resourcePolicyDecision;
        String effectiveOwnerAccountId = resourceOwnerAccountId;
        List<String> policyDocs = null;
        boolean inOwnAccount = false;
        if (effectiveDecision == null) {
            // Resource policies belong to the service that owns the resource, which is the action's
            // service, not whichever service the caller signed for. filter() picks them by the route's
            // serving service for the same reason; a credential scoped to another service, s3express
            // included, would otherwise see no bucket policy at all.
            String resourcePolicyScope = catalog.canonicalCredentialScope(action.split(":", 2)[0]);
            List<ResourcePolicyProvider.ResourcePolicy> resourcePolicies = resolveResourcePolicies(
                    resourcePolicyScope, action, resource);
            effectiveOwnerAccountId = resourceOwner(resourcePolicyScope, action, resourcePolicies, resource,
                    accountId);
            inOwnAccount = decidedInOwnAccount(caller.accountRootKey(), resourcePolicies);
            policyDocs = resourcePolicies.stream()
                    .map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                    .filter(doc -> doc != null && !doc.isBlank())
                    .toList();
            // As firstDenial skips it: the owner's root past the resource's policy.
            if ((effectiveOwnerAccountId == null || accountId.equals(effectiveOwnerAccountId))
                    && caller.arns().isPresent()
                    && rootPastPolicy(caller.arns().get().callerArn(), action, resource)) {
                policyDocs = List.of();
            }
        }
        String calledIn = regionCalled(action, resource, region);
        Map<String, List<String>> effectiveContext = IamConditionContextResolver.withGlobalContext(
                conditionContext, resource, calledIn, accountId, effectiveOwnerAccountId, action);
        RequestConnection routedConnection = decidedConnection(connection, action, calledIn, effectiveContext);
        IamConditionContextResolver.putConnectionKeys(effectiveContext, routedConnection, action);
        RequestPrincipal principal = RequestPrincipal.caller(caller.arns().orElse(null));
        ResourcePolicyDecision policyDecision = effectiveDecision != null ? effectiveDecision
                : IamPolicyEvaluator.withRequirement(evaluator.evaluateResourcePolicyFor(
                        policyDocs.isEmpty() ? null : policyDocs, principal, action, resource, effectiveContext),
                        !policyDocs.isEmpty(), action, resource);
        effectiveDecision = ResourcePolicyProviders.withGrants(resourcePolicyProviders, evaluator, policyDecision,
                principal, action, resource, effectiveContext, null);

        ResourceAccountRelationship accountRelationship = effectiveOwnerAccountId == null
                || accountId.equals(effectiveOwnerAccountId) || inOwnAccount
                ? ResourceAccountRelationship.SAME_ACCOUNT
                : ResourceAccountRelationship.CROSS_ACCOUNT;
        return new Decided(withEndpointPolicy(evaluator.explain(caller.context(), effectiveDecision,
                accountRelationship, action, resource, effectiveContext), routedConnection, principal, action,
                resource, effectiveContext), effectiveOwnerAccountId);
    }

    /**
     * Resolves the account that owns {@code akid} directly from the credential, following the
     * same precedence {@link AccountContextFilter} applies to a header or presigned-URL request:
     * a 12-digit access key ID is the account itself, otherwise {@link SessionAccountLookup}
     * looks up the owning account for an IAM or session credential, falling back to the configured
     * default account when neither resolves.
     */
    private String resolveCredentialAccountId(String akid, String authorizationHeader) {
        if (akid != null && !AccountResolver.isAccountId(akid)) {
            Optional<String> credentialAccount = sessionAccountLookup.resolveAccountId(akid);
            if (credentialAccount.isPresent()) {
                return credentialAccount.get();
            }
        }
        return accountResolver.resolve(authorizationHeader);
    }

    /**
     * Best-effort CloudTrail emission for S3 access denials. Without this hook,
     * denied requests get aborted before {@code S3Controller}'s try/catch sees
     * them, so denials would never appear in CloudTrail logs, leaving a major
     * gap vs. real AWS for downstream audit ingestion. A denial is recorded under the data event the
     * request's matched operation is recorded as ({@link S3DataEvents}), and not at all for an operation
     * CloudTrail records no data event for. Failures here never propagate (the deny response is the
     * load-bearing behavior).
     */
    private void emitS3DenialIfApplicable(String akid, String resource, ContainerRequestContext ctx, String region,
                                          String denyMessage) {
        String operation = resolvedOperation(ctx);
        try {
            if (operation == null || !operation.startsWith("s3:")) {
                return;
            }
            // A data event is named as the request's matched operation is recorded ({@link S3DataEvents}).
            Optional<S3DataEvents.Event> data = S3DataEvents.forOperation(operation.substring("s3:".length()));
            if (data.isPresent()) {
                emitS3Denial(akid, data.get().name(), S3CloudTrailEvents.recordedQueryParameters(
                        ctx.getUriInfo().getQueryParameters()),
                        S3CloudTrailEvents.recordedRequestHeaders(data.get().name(), ctx::getHeaderString),
                        resource, region, denyMessage);
                ctx.setProperty(S3CloudTrailFilter.RECORDED_PROPERTY, Boolean.TRUE);
                return;
            }
            // A management event is recorded by S3CloudTrailFilter, from the refusal this filter answers.
            String[] target = parseS3Resource(resource);
            S3CloudTrailEvents.Event event = S3CloudTrailEvents.of(ctx.getMethod(), target[0], target[1],
                    ctx.getUriInfo().getQueryParameters().keySet(), ctx.getHeaderString("x-amz-copy-source"));
            if (event != null && event.category() == S3CloudTrailEvents.Category.MANAGEMENT) {
                ctx.setProperty(S3CloudTrailFilter.DENIAL_MESSAGE_PROPERTY, denyMessage);
            }
        } catch (RuntimeException e) {
            // The request is refused either way; a record that could not be written is logged, not raised.
            LOG.warnv(e, "CloudTrail denial emission failed for {0} on {1}", operation, loggable(resource));
        }
    }

    /**
     * Refuses the request with {@code refusal}, recording an IAM or STS API call as the CloudTrail management
     * event that service records for the calls it runs, with the code, message and request ID the refusal
     * answers with.
     */
    private void abortIamAware(ContainerRequestContext ctx, Response refusal, String akid, String action,
                               String credentialScope, String region) {
        boolean sts = "sts".equals(credentialScope);
        if ("iam".equals(credentialScope) || sts) {
            try {
                MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
                IamConditionContextResolver.formParameters(ctx).forEach(params::putSingle);
                CloudTrailService.ManagementEventInput event = sts
                        ? StsCloudTrailEvents.denied(params, akid, region, currentVertxRequest.getCurrent(), refusal)
                        : IamCloudTrailEvents.denied(params, akid, region, currentVertxRequest.getCurrent(), refusal);
                if (event != null) {
                    cloudTrailService.emitManagementEvent(event);
                }
            } catch (RuntimeException e) {
                // The request is refused either way; a record that could not be written is logged, not raised.
                LOG.warnv(e, "CloudTrail denial emission failed for {0}", action);
            }
        }
        ctx.abortWith(refusal);
    }

    /**
     * Records an S3 request IAM refused as a CloudTrail data event named {@code eventName}, with the request
     * headers its record carries ({@code null} for none).
     */
    private void emitS3Denial(String akid, String eventName, Map<String, String> queryParameters,
                              ObjectNode requestHeaders, String resource, String region, String denyMessage) {
        try {
            String[] bk = parseS3Resource(resource);
            String bucket = bk[0];
            String key = bk[1];

            String userAgent = null;
            String sourceIp = null;
            try {
                var rc = currentVertxRequest.getCurrent();
                if (rc != null) {
                    var req = rc.request();
                    if (req != null) {
                        userAgent = req.getHeader("User-Agent");
                        sourceIp = RequestSourceAddress.of(req);
                    }
                }
            } catch (Exception e) {
                LOG.tracev(e, "CloudTrail: could not extract request context for IAM denial {0} on {1}", eventName,
                        loggable(resource));
            }

            cloudTrailService.emitS3DataEvent(CloudTrailService.S3EventInput.builder()
                    .region(region)
                    .eventName(eventName)
                    .bucketName(bucket)
                    .key(key)
                    .accessKeyId(akid)
                    .sourceIp(sourceIp)
                    .userAgent(userAgent)
                    .errorCode("AccessDenied")
                    .errorMessage(denyMessage)
                    .queryParameters(queryParameters)
                    .requestHeaders(requestHeaders)
                    .eventTimeMillis(System.currentTimeMillis())
                    .build());
        } catch (RuntimeException e) {
            LOG.warnv(e, "CloudTrail denial emission failed for {0} on {1}", eventName, loggable(resource));
        }
    }

    /**
     * Decides a request signed with a key standing for an AWS service acting for one of its resources
     * ({@link ServicePrincipalKeys}) as AWS decides the call the service makes: by each target's resource policy alone,
     * for the service principal, with {@code aws:SourceArn} and {@code aws:SourceAccount} the key's resource
     * ({@link ServiceCallAuthorizer}). The key reaches only the actions the guides give the service on the target's
     * namespace (the generated service grants, {@link IamAuthorizedActions#grantedTo}); any other action, and a request
     * that names no resource, is denied.
     */
    private void decideServiceCall(ContainerRequestContext ctx, ServicePrincipalKeys.Key key, String action,
                                   String credentialScope, String operation, String region, String accountId) {
        List<String> resources = granted(key, action) ? resolveResourceArns(credentialScope, action,
                targetResources(credentialScope, operation, ctx, region, accountId)) : List.of();
        Map<String, List<String>> requestKeys = resources.isEmpty() ? null
                : conditionContextResolver.resolve(credentialScope, action, ctx);
        Map<String, List<String>> keys = requestKeys == null ? Map.of() : requestKeys;
        if (resources.isEmpty() || !resources.stream().allMatch(resource -> serviceAllowed(key, action, resource,
                keys))) {
            ctx.abortWith(accessDeniedForRequest(action == null ? "Unknown" : action, credentialScope, ctx));
        }
    }

    /** Whether the guides give the service {@code key} stands for {@code action} (the generated service grants). */
    private static boolean granted(ServicePrincipalKeys.Key key, String action) {
        return action != null && action.indexOf(':') > 0 && IamAuthorizedActions.grantedTo(key.service(),
                action.substring(0, action.indexOf(':'))).stream().anyMatch(action::equalsIgnoreCase);
    }

    /**
     * Whether the service {@code key} stands for may perform {@code action} on {@code resource}, an action the guides
     * give it ({@link #granted}): the resource's policy decides alone, for the service principal acting for the key's
     * source ({@link ServiceCallAuthorizer}).
     */
    private boolean serviceAllowed(ServicePrincipalKeys.Key key, String action, String resource,
                                   Map<String, List<String>> requestKeys) {
        boolean allowed = granted(key, action) && resource != null
                && new ServiceCallAuthorizer(config, evaluator, resourcePolicyProviders).authorize(key.service(),
                action, resource, key.sourceArn(), key.sourceAccount(), requestKeys) == Decision.ALLOW;
        if (!allowed) {
            LOG.infov("IAM enforcement DENY: {0} acting for {1}, action={2} resource={3}", key.service(),
                    key.sourceArn(), action, loggable(resource));
        }
        return allowed;
    }

    /**
     * The targets of a request, which the table of request resources reads on {@code operation}, the one the request
     * is dispatched as, for a namespace it reads (see {@link RequestResources}).
     */
    private List<String> targetResources(String credentialScope, String operation, ContainerRequestContext ctx,
                                         String region, String accountId) {
        // ARNs the table renders take the request's partition, which a Region Floci does not know cannot be mapped to.
        return arnBuilder.buildResources(credentialScope, operation, ctx, region, accountId, requestPartition());
    }

    /**
     * The partition the request belongs to, for the principals this filter synthesizes. Set by
     * {@link AccountContextFilter}; the deployment partition covers a call that reaches here first.
     */
    private String requestPartition() {
        String partition = requestContext.getPartition();
        return partition != null
                ? partition
                : RegionResolver.effectivePartition(config.defaultRegion(), config.partitions().id());
    }

    /** Returns [bucket, key] (key may be null if the resource is a bucket-level ARN). */
    // Package-private for unit testing.
    static String[] parseS3Resource(String resource) {
        String tail = AwsArnUtils.resourceIfArnFor(resource, "s3").orElse(null);
        if (tail == null || tail.isEmpty() || "*".equals(tail)) {
            return new String[] { null, null };
        }
        int slash = tail.indexOf('/');
        if (slash < 0) {
            return new String[] { tail, null };
        }
        String bucket = tail.substring(0, slash);
        String key = tail.substring(slash + 1);
        return new String[] { bucket, key.isEmpty() ? null : key };
    }

    private String extractCredentialScope(String auth) {
        return SigV4CredentialScope.serviceName(auth).orElse(null);
    }

    /**
     * Presigned URLs (and presigned POST forms, handled separately via
     * {@link #authorizeAdditionalResource}) sign via the {@code X-Amz-Credential} query
     * parameter instead of the {@code Authorization} header, so {@code ctx.getHeaderString}
     * alone misses them and this filter would silently skip IAM identity-policy evaluation for
     * every presigned request. {@link AccountContextFilter} already resolves account/region the
     * same way for the same reason. Synthesizing a {@code Credential=...} string from the query
     * parameter lets every downstream step here - access key extraction, credential scope,
     * action resolution, resource ARNs - run unchanged for both signing styles.
     *
     * <p>Public so that a handler authorizing a secondary resource through
     * {@link #authorizeAdditionalResource} hands it the same caller this filter evaluated, whichever
     * way the request was signed.
     *
     * @return the {@code Authorization} header when it is not blank, else a {@code Credential=...} string built
     *         from {@code X-Amz-Credential}, else {@code null}
     */
    public static String requestAuthorization(String authorizationHeader,
                                              MultivaluedMap<String, String> queryParameters) {
        // A blank header is no credential, as filter() reads it, so a handler checks the caller the filter evaluated.
        if (authorizationHeader != null && !authorizationHeader.isBlank()) {
            return authorizationHeader;
        }
        String credential = queryParameters == null ? null : queryParameters.getFirst("X-Amz-Credential");
        if (credential == null || credential.isBlank()) {
            return null;
        }
        // The scheme makes AccountResolver recognise a credential that did not come from the header.
        return AccountResolver.SIGV4_SCHEME + " Credential=" + credential;
    }

    /**
     * The request's resource ARNs, checked as {@code action}, as the resources are actually named, so that a policy
     * written against a resource living in another partition than the request's still matches it, and one another
     * account holds that the request reaches by its name is judged as that account's
     * ({@link ResourcePolicyProvider#resolveResourceArn(String, String, String)}).
     */
    private List<String> resolveResourceArns(String credentialScope, String action, List<String> resourceArns) {
        if (resourcePolicyProviders == null || resourcePolicyProviders.isUnsatisfied()) {
            return resourceArns;
        }
        List<String> resolved = new ArrayList<>(resourceArns.size());
        for (String resourceArn : resourceArns) {
            String arn = resourceArn;
            for (ResourcePolicyProvider provider : resourcePolicyProviders) {
                arn = provider.resolveResourceArn(credentialScope, action, arn);
            }
            resolved.add(arn);
        }
        return resolved;
    }

    private List<ResourcePolicyProvider.ResourcePolicy> resolveResourcePolicies(
            String credentialScope, String action, String resourceArn) {
        return ResourcePolicyProviders.policiesFor(resourcePolicyProviders, credentialScope, action, resourceArn);
    }

    /**
     * {@link #resolveResourcePolicies(String, String, String)}, resolved once for each credential scope, action and
     * resource of the request {@code ctx}, which holds them: whether an account root's resource is another account's
     * and the check of the request that follows read the same policies. Resolved each time for a check made off a
     * request ({@code ctx} null).
     */
    private List<ResourcePolicyProvider.ResourcePolicy> resolveResourcePolicies(
            ContainerRequestContext ctx, String credentialScope, String action, String resourceArn) {
        if (ctx == null) {
            return resolveResourcePolicies(credentialScope, action, resourceArn);
        }
        Map<List<String>, List<ResourcePolicyProvider.ResourcePolicy>> resolved = new HashMap<>();
        if (ctx.getProperty(RESOLVED_POLICIES_PROPERTY) instanceof ResolvedPolicies held) {
            resolved = held.byRequest();
        } else {
            ctx.setProperty(RESOLVED_POLICIES_PROPERTY, new ResolvedPolicies(resolved));
        }
        return resolved.computeIfAbsent(Arrays.asList(credentialScope, action, resourceArn),
                key -> resolveResourcePolicies(credentialScope, action, resourceArn));
    }

    /** The resource policies a request resolved, by credential scope, action and resource. */
    private record ResolvedPolicies(Map<List<String>, List<ResourcePolicyProvider.ResourcePolicy>> byRequest) {
    }

    /**
     * Builds an Access Denied response in the wire format the calling SDK
     * expects. AWS SDKs hard-fail when they receive the wrong shape: an XML
     * parser blows up on a leading {@code {}, and a JSON parser blows up on
     * {@code <}. Pick the shape from request signals:
     *
     * <ul>
     *   <li>S3 → S3-flavored XML {@code <Error>...</Error>}</li>
     *   <li>{@code application/x-www-form-urlencoded} body → AWS Query
     *       {@code <ErrorResponse>...</ErrorResponse>} (IAM/STS/EC2/SQS/SNS/...), with the code
     *       {@link #queryAccessDeniedCode} gives the service that serves the request</li>
     *   <li>JSON 1.x: JSON with HTTP 400, or 403 for SQS; REST-JSON: JSON with its modelled denial status,
     *       defaulting to HTTP 403</li>
     *   <li>CBOR: the request's own encoding with HTTP 403, from {@link #accessDeniedForRequest},
     *       which has the request to read it from</li>
     * </ul>
     */
    // Package-private for unit testing.
    static Response accessDeniedResponse(String action, String credentialScope, MediaType requestMediaType) {
        return accessDeniedResponse(action, credentialScope, requestMediaType, null);
    }

    static Response accessDeniedResponse(String action, String credentialScope, MediaType requestMediaType, String resourceArn) {
        return accessDeniedResponse(action, credentialScope, requestMediaType, resourceArn, WireProtocol.REST);
    }

    /** The operation's own error for a request another service refused, 400 as its API reference gives each. */
    private static Response refusedUse(ContainerRequestContext ctx, String code, String message) {
        return ProtocolErrorResponses.isCbor(claimedProtocol(ctx))
                ? ProtocolErrorResponses.cbor(ctx, code, message, 400)
                : ProtocolErrorResponses.json(code, message, 400);
    }

    private Response accessDeniedForRequest(String action, String credentialScope, ContainerRequestContext ctx) {
        return accessDeniedForRequest(action, credentialScope, ctx, null);
    }

    private Response accessDeniedForRequest(String action, String credentialScope,
                                                 ContainerRequestContext ctx, String resourceArn) {
        return accessDeniedForRequest(action, credentialScope, ctx, resourceArn, accessDeniedMessage(action));
    }

    /** As above, answering {@code refusal}, such as one naming the policy type that refused the request. */
    private Response accessDeniedForRequest(String action, String credentialScope,
                                                 ContainerRequestContext ctx, String resourceArn, String refusal) {
        String message = AwsSdkActions.accessDeniedMessage(credentialScope, refusal);
        if (ctx.getProperty(REFUSED_USE_CODE) instanceof String code) {
            return refusedUse(ctx, code, message);
        }
        Optional<DocumentedAccessDenied> documented = IamActionRegistry.documentedAccessDenied(credentialScope, ctx);
        if (documented.isPresent()) {
            return ProtocolErrorResponses.wrappedJson(documented.get().errorWrapperMember(), "AccessDeniedException",
                    message, documented.get().status());
        }
        WireProtocol protocol = claimedProtocol(ctx);
        if (ProtocolErrorResponses.isCbor(protocol)) {
            // 403, the status the Kinesis and CloudWatch common errors give AccessDeniedException.
            return ProtocolErrorResponses.cbor(ctx, "AccessDeniedException", message, 403);
        }
        // The route decides the envelope, not the resolved action: a request on an S3 Control
        // route is S3 Control's however its action reads, and only its ErrorResponse wrapper
        // reaches the s3control SDK deserializers (issue #557).
        if (IamActionRegistry.isS3ControlRequest(credentialScope, ctx)) {
            return s3ControlXmlAccessDenied(message);
        }
        boolean restXml = catalog.servesRestXml(credentialScope);
        return accessDeniedResponse(credentialScope, ResteasyRequests.mediaType(ctx), resourceArn, protocol, restXml,
                message, IamActionRegistry.accessDeniedStatus(credentialScope, ctx, 403));
    }

    /**
     * {@code value} as one log line holds it: a resource or a key the caller names can carry control characters, a
     * database user an IAM authentication token signs in as among them, and is logged without them.
     */
    private static String loggable(String value) {
        return SigV4RequestValidator.sanitizeForLog(value);
    }

    /**
     * The refusal of a request for {@code action} that names no caller: the words a request another service makes as
     * the caller is refused with where that service no longer acts on its target (a disabled key).
     */
    public static String accessDeniedMessage(String action) {
        return "User is not authorized to perform: " + action;
    }

    static Response accessDeniedResponse(String action, String credentialScope, MediaType requestMediaType,
                                         String resourceArn, WireProtocol protocol) {
        return accessDeniedResponse(action, credentialScope, requestMediaType, resourceArn, protocol, false);
    }

    private static Response accessDeniedResponse(String action, String credentialScope, MediaType requestMediaType,
                                                 String resourceArn, WireProtocol protocol, boolean restXml) {
        return accessDeniedResponse(credentialScope, requestMediaType, resourceArn, protocol, restXml,
                accessDeniedMessage(action), IamActionRegistry.accessDeniedStatus(credentialScope, 403));
    }

    /**
     * The answer the service of {@code credentialScope} gives a request in {@code protocol} its caller may not make,
     * with {@code message}, as {@link #filter} answers one: what an API Gateway integration gets back from a service
     * it calls as a role that may not make the call.
     */
    public static Response accessDeniedAnswer(String credentialScope, WireProtocol protocol, String message) {
        MediaType mediaType = protocol == WireProtocol.AWS_QUERY
                ? MediaType.APPLICATION_FORM_URLENCODED_TYPE : MediaType.APPLICATION_JSON_TYPE;
        return accessDeniedResponse(credentialScope, mediaType, null, protocol, false,
                AwsSdkActions.accessDeniedMessage(credentialScope, message),
                IamActionRegistry.accessDeniedStatus(credentialScope, 403));
    }

    private static Response accessDeniedResponse(String credentialScope, MediaType requestMediaType,
                                                 String resourceArn, WireProtocol protocol, boolean restXml,
                                                 String message, int restStatus) {
        if ("ec2".equals(credentialScope)) {
            return Ec2ErrorResponses.of("UnauthorizedOperation",
                    "You are not authorized to perform this operation. " + message, 403);
        }
        if ("s3".equals(credentialScope)) {
            String resourcePath = formatS3ResourcePath(resourceArn);
            return s3XmlAccessDenied(message, resourcePath);
        }
        if (restXml || protocol == WireProtocol.AWS_QUERY
                || ProtocolErrorResponses.isFormEncoded(requestMediaType)) {
            return queryXmlError(queryAccessDeniedCode(credentialScope), message);
        }
        return jsonAccessDenied(message, jsonAccessDeniedStatus(credentialScope, protocol, restStatus));
    }

    /**
     * The status the service of {@code credentialScope} refuses a request in the request's protocol with, as
     * {@link #filter} answers one its caller may not make.
     */
    static int accessDeniedStatus(String credentialScope, ContainerRequestContext ctx) {
        return jsonAccessDeniedStatus(credentialScope, claimedProtocol(ctx),
                IamActionRegistry.accessDeniedStatus(credentialScope, ctx, 403));
    }

    /**
     * HTTP 400, or 403 for SQS, for a JSON 1.x request, and {@code restStatus}, the service's modelled denial status,
     * for others.
     */
    private static int jsonAccessDeniedStatus(String credentialScope, WireProtocol protocol, int restStatus) {
        boolean json = protocol == WireProtocol.AWS_JSON_1_0 || protocol == WireProtocol.AWS_JSON_1_1;
        return json ? AwsSdkActions.jsonDeniedStatus(credentialScope) : restStatus;
    }

    /**
     * The code a Query service refuses a request it does not authorize with, whichever action was denied:
     * SNS's {@code AuthorizationError}, a 403 every SNS operation lists ("Indicates that the user has been
     * denied access to the requested resource") and the one SDKs raise as {@code AuthorizationErrorException},
     * and {@code AccessDenied} for every other service.
     */
    private static String queryAccessDeniedCode(String credentialScope) {
        return "sns".equals(credentialScope) ? "AuthorizationError" : "AccessDenied";
    }

    private static String formatS3ResourcePath(String resourceArn) {
        String tail = AwsArnUtils.resourceIfArnFor(resourceArn, "s3").orElse(null);
        if (tail == null || tail.isEmpty() || "*".equals(tail)) {
            return null;
        }
        return "/" + tail;
    }

    private static Response queryXmlAccessDenied(String message) {
        return queryXmlError("AccessDenied", message);
    }

    private static Response queryXmlError(String code, String message) {
        return ProtocolErrorResponses.queryXml(code, message, 403);
    }

    private static Response s3XmlAccessDenied(String message) {
        return s3XmlAccessDenied(message, null);
    }

    private static Response s3XmlError(String code, String message, int status) {
        return ProtocolErrorResponses.s3Xml(code, message, null, status);
    }

    private static Response s3XmlAccessDenied(String message, String resourcePath) {
        return ProtocolErrorResponses.s3Xml("AccessDenied", message, resourcePath, 403);
    }

    /**
     * S3 Control's own access-denied answer, which unlike S3's error body wraps the error in an
     * {@code <ErrorResponse>} the s3control SDK deserializers read (issue #557): the bare
     * {@code <Error>} S3 answers with collapses to {@code UnknownError} there, hiding the message
     * that names the action a caller is missing, which Terraform's AWS provider matches to fall
     * back from {@code ListTagsForResource} to {@code GetBucketTagging}. The same envelope as
     * {@code S3ControlController}'s, and no {@code Resource} element: the ARN a tagging route
     * names is the resource, not a bucket and key.
     */
    private static Response s3ControlXmlAccessDenied(String message) {
        return s3ControlXmlError("AccessDenied", message, 403);
    }

    /** An error in S3 Control's own envelope, as {@link #s3ControlXmlAccessDenied} answers a denial. */
    static Response s3ControlXmlError(String code, String message, int status) {
        String requestId = AwsRequestIds.current();
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("ErrorResponse", AwsNamespaces.S3_CONTROL)
                .start("Error")
                .elem("Code", code)
                .elem("Message", message)
                .elem("RequestId", requestId)
                .end("Error")
                .elem("RequestId", requestId)
                .end("ErrorResponse")
                .build();
        return Response.status(status).type(MediaType.APPLICATION_XML).entity(xml).build();
    }

    /**
     * The response for an access key that exists nowhere, in each protocol's own vocabulary for
     * the same failure. S3 answers with {@code InvalidAccessKeyId}, as
     * {@code S3HeaderSignatureFilter} already does. EC2 answers {@code AuthFailure}
     * in its own error envelope. Other Query services answer with
     * {@code InvalidClientTokenId}: neither code is modelled by sts, iam or sqs, but botocore's
     * own integration tests retry on {@code InvalidClientTokenId} from {@code sts:AssumeRole} and
     * {@code iam:ListGroups} while credentials propagate. JSON services answer with
     * {@code UnrecognizedClientException}, the only place botocore models it (CloudWatch Logs)
     * and what the API Gateway execute path already returns.
     */
    static Response unrecognizedClientResponse(String credentialScope, ContainerRequestContext ctx) {
        if ("ec2".equals(credentialScope)) {
            return Ec2ErrorResponses.authFailure();
        }
        if ("s3".equals(credentialScope)) {
            return s3XmlError("InvalidAccessKeyId", S3_INVALID_ACCESS_KEY_ID, 403);
        }
        return ProtocolErrorResponses.of(claimedProtocol(ctx), ctx, "InvalidClientTokenId",
                "UnrecognizedClientException", INVALID_SECURITY_TOKEN, 403);
    }

    /** {@link #unrecognizedClientResponse} for a caller that renders the error itself. */
    public static AwsException unrecognizedClientException(String credentialScope) {
        return "s3".equals(credentialScope)
                ? new AwsException("InvalidAccessKeyId", S3_INVALID_ACCESS_KEY_ID, 403)
                : new AwsException("UnrecognizedClientException", INVALID_SECURITY_TOKEN, 403);
    }

    /**
     * The response for a session whose temporary credentials have expired. S3's error list names it
     * {@code ExpiredToken}, 400. EC2 names it {@code RequestExpired}. The other services' common errors name it
     * {@code ExpiredTokenException}, 403, under the same name for Query services as for JSON ones.
     */
    static Response expiredTokenResponse(String credentialScope, ContainerRequestContext ctx) {
        if ("ec2".equals(credentialScope)) {
            return Ec2ErrorResponses.of("RequestExpired", EXPIRED_TOKEN, 400);
        }
        if ("s3".equals(credentialScope)) {
            return s3XmlError("ExpiredToken", S3_EXPIRED_TOKEN, 400);
        }
        return ProtocolErrorResponses.of(claimedProtocol(ctx), ctx, "ExpiredTokenException",
                "ExpiredTokenException", EXPIRED_TOKEN, 403);
    }

    /** {@link #expiredTokenResponse} for a caller that renders the error itself. */
    private static AwsException expiredTokenException(String credentialScope) {
        return "s3".equals(credentialScope)
                ? new AwsException("ExpiredToken", S3_EXPIRED_TOKEN, 400)
                : new AwsException("ExpiredTokenException", EXPIRED_TOKEN, 403);
    }

    /**
     * The response for a signature that does not follow AWS's format, from
     * {@link #refuseUnreadableCredential}, for a request of the credential scope its route resolved, or of none.
     * S3 answers with {@code AuthorizationHeaderMalformed} and the wording {@code S3HeaderSignatureFilter} uses for a
     * mal-formed credential, so S3 answers the same whichever check catches it. A presigned URL sends no header: its
     * credential is the {@code X-Amz-Credential} parameter, and S3 answers a mal-formed one with
     * {@code AuthorizationQueryParametersError}. S3 Control answers with S3's code, in its own envelope. Other
     * services answer with {@code IncompleteSignature}, spelled with the {@code Exception} suffix outside Query as the
     * other codes here are, and the {@code message} the caller picked: in a Query {@code ErrorResponse} for a
     * REST-XML service, in JSON for another service's REST route whatever the body's media type, and otherwise in the
     * envelope the request's protocol reads. All 400.
     */
    private Response incompleteSignatureResponse(String credentialScope, ContainerRequestContext ctx, String message) {
        if ("ec2".equals(credentialScope) || Ec2ErrorResponses.isEc2QueryRequest(ctx)) {
            return Ec2ErrorResponses.of("IncompleteSignature", message, 400);
        }
        if ("s3".equals(credentialScope)) {
            String header = ctx.getHeaderString("Authorization");
            boolean presigned = header == null || header.isBlank();
            String code = presigned ? "AuthorizationQueryParametersError" : "AuthorizationHeaderMalformed";
            String malformed = (presigned ? "Error parsing the X-Amz-Credential parameter; "
                    : "The authorization header is malformed; ") + "the Credential is mal-formed; expecting "
                    + "\"<YOUR-AKID>/YYYYMMDD/REGION/SERVICE/aws4_request\".";
            return IamActionRegistry.isS3ControlRequest(credentialScope, ctx)
                    ? s3ControlXmlError(code, malformed, 400) : s3XmlError(code, malformed, 400);
        }
        if (catalog.servesRestXml(credentialScope)) {
            return ProtocolErrorResponses.queryXml("IncompleteSignature", message, 400);
        }
        if (credentialScope != null) {
            return ProtocolErrorResponses.json("IncompleteSignatureException", message, 400);
        }
        return ProtocolErrorResponses.of(claimedProtocol(ctx), ctx, "IncompleteSignature",
                "IncompleteSignatureException", message, 400);
    }

    /**
     * Refuses an unsigned request whose wire shape makes it a management API call. A JSON, CBOR or
     * Query claim exists only for a request carrying {@code X-Amz-Target}, an rpcv2 path or an
     * {@code Action} parameter, and no public data plane speaks any of those, so an unsigned one is
     * an unauthenticated call on a control-plane API.
     *
     * <p>A REST request is refused when its route is one AWS refuses an unsigned request on
     * ({@link #uncredentialedRestRoute}): a route of a botocore model's operation, other than S3's
     * and the operations AWS serves without credentials. S3 Control refuses it as it refuses a caller
     * the account it names does not authorize: 403 {@code AccessDenied}, "Access Denied", in its own
     * envelope. This single filter also sees the API Gateway
     * execute path, Lambda function URLs, CloudFront serving, the Cognito OIDC endpoints and Floci's
     * own health endpoint, all unsigned by design, and no route of a model takes any of them.
     */
    private void refuseUnsignedManagementCall(ContainerRequestContext ctx) {
        if (!(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)) {
            return;
        }
        if (claim.protocol() == WireProtocol.REST) {
            ResolvedOperation route = uncredentialedRestRoute(ctx, false);
            if (route != null) {
                LOG.debugv("Refusing unsigned REST request for {0} under IAM enforcement", route.credentialScope());
                ctx.abortWith(IamActionRegistry.isS3ControlRequest(route.credentialScope(), ctx)
                        ? s3ControlXmlAccessDenied(S3_CONTROL_ANONYMOUS_DENIAL)
                        : missingAuthenticationTokenRestResponse(catalog.servesRestXml(route.credentialScope())));
            }
            return;
        }
        if (servesWithoutCredentials(claim, ctx)) {
            return;
        }
        LOG.debugv("Refusing unsigned {0} request under IAM enforcement", claim.protocol());
        ctx.abortWith(missingAuthenticationTokenResponse(claim.protocol(), ctx));
    }

    /**
     * Whether the operation this request names is one AWS serves without credentials ({@link NoAuthOperations}): a
     * Query request by its {@code Action}, an RPC v2 request by the target its path names
     * ({@link ProtocolClaimer#rpcV2Target}), and any other by its {@code X-Amz-Target}. A request naming its operation
     * by none of them is not one of those, and refusing it is the safe side: an unsigned request whose operation
     * cannot even be read is not one of the public flows.
     */
    private boolean servesWithoutCredentials(ProtocolClaim claim, ContainerRequestContext ctx) {
        if (claim.protocol() == WireProtocol.AWS_QUERY) {
            return NoAuthOperations.query(queryOperation(ctx));
        }
        if (claim.target() == null && claim.protocol() == WireProtocol.RPCV2_CBOR && ctx.getUriInfo() != null) {
            return NoAuthOperations.target(ProtocolClaimer.rpcV2Target(ctx.getUriInfo().getPath()));
        }
        return NoAuthOperations.target(claim.target());
    }

    /**
     * The {@code Action} a Query request names, via the registry so the form body is read and put
     * back the one way this codebase already does it.
     */
    private String queryOperation(ContainerRequestContext ctx) {
        return actionRegistry.queryAction(ctx);
    }

    /**
     * AWS answers a request carrying no credentials with {@code MissingAuthenticationToken} at 403,
     * "The request must contain a valid AWS access key ID or X.509 certificate." The JSON form of
     * the name carries the {@code Exception} suffix, as {@code ApiGatewayExecuteController} already
     * returns for the same failure on its own path.
     */
    static Response missingAuthenticationTokenResponse(WireProtocol protocol, ContainerRequestContext ctx) {
        if (protocol == WireProtocol.AWS_QUERY && Ec2ErrorResponses.isEc2QueryRequest(ctx)) {
            return Ec2ErrorResponses.of("MissingAuthenticationToken", MISSING_AUTHENTICATION_TOKEN, 403);
        }
        return ProtocolErrorResponses.of(protocol, ctx, "MissingAuthenticationToken",
                "MissingAuthenticationTokenException", MISSING_AUTHENTICATION_TOKEN, 403);
    }

    /**
     * How AWS answers an unsigned request on a REST route, as captured against Lambda's and API Gateway's management
     * APIs, which answer in REST-JSON, and Route 53's, which answers in REST-XML: 403, with
     * {@code {"message":"Missing Authentication Token"}} and {@code x-amzn-ErrorType:
     * MissingAuthenticationTokenException}, or with a Query-style {@code ErrorResponse} whose {@code Sender} error
     * is {@code MissingAuthenticationToken}, "Request is missing Authentication Token".
     */
    static Response missingAuthenticationTokenRestResponse(boolean restXml) {
        if (restXml) {
            return ProtocolErrorResponses.queryXml("MissingAuthenticationToken",
                    "Request is missing Authentication Token", 403);
        }
        return ProtocolErrorResponses.restJson("MissingAuthenticationTokenException", "Missing Authentication Token",
                403);
    }

    /**
     * The refusal of a request whose method its service's model does not give on its path, in the words the AWS IoT
     * data plane's model gives {@code MethodNotAllowedException}, a 405: "The specified combination of HTTP verb and
     * URI is not supported." A REST-XML service's error code carries no {@code Exception} suffix, as in
     * {@link #missingAuthenticationTokenRestResponse}.
     */
    private static Response methodNotAllowedRestResponse(boolean restXml) {
        String message = "The specified combination of HTTP verb and URI is not supported.";
        return restXml ? ProtocolErrorResponses.queryXml("MethodNotAllowed", message, 405)
                : ProtocolErrorResponses.restJson("MethodNotAllowedException", message, 405);
    }

    private static WireProtocol claimedProtocol(ContainerRequestContext ctx) {
        return ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                ? claim.protocol() : WireProtocol.REST;
    }

    private static Response jsonAccessDenied(String message, int status) {
        return ProtocolErrorResponses.json("AccessDeniedException", message, status);
    }

}
