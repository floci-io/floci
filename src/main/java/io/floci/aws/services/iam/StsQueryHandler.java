package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryController;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IdentityPoolTokenKeys;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.OidcIssuerKeyLookup;
import io.floci.aws.core.common.QueryConstraintCheck;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestMfaClaim;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.WebIdentityToken;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.iam.model.DelegationRequest;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.OutboundWebIdentityFederation;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Query-protocol handler for STS (Security Token Service) actions.
 * Receives pre-dispatched calls from {@link AwsQueryController}.
 * All responses use the STS XML namespace {@code https://sts.amazonaws.com/doc/2011-06-15/}.
 */
@ApplicationScoped
public class StsQueryHandler {

    private static final Logger LOG = Logger.getLogger(StsQueryHandler.class);
    private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    /** Where the five task policies the guide names for a privileged session live. */
    private static final String ROOT_TASK_POLICY_PATH = "/root-task/";
    /** "the maximum session duration of 900 seconds (15 minutes)", which is also the default here. */
    private static final int MAX_ROOT_SESSION_SECONDS = 900;
    /** "If not specified, the default duration is 300 seconds (5 minutes)." */
    private static final int DEFAULT_TOKEN_SECONDS = 300;
    /** The session token this emulator has always minted, and the floor a request cannot go under. */
    private static final int SESSION_TOKEN_LENGTH = 200;
    private static final String STS_AUDIENCE = "sts.amazonaws.com"; // partition-literal: web-identity audience; no source outside the commercial partition (P9)

    private final IamService iamService;
    private final AccountResolver accountResolver;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;
    private final AssumeRolePolicyEvaluator trustPolicyEvaluator;
    private final WebIdentityTrustPolicyEvaluator webIdentityTrustEvaluator;
    private final WebIdentityTokenVerifier tokenVerifier;
    private final OidcIssuerKeyLookup oidcIssuerKeys;
    private final IdentityPoolTokenKeys identityPoolKeys;
    private final JwtSignatureVerifier registeredIssuerKeys;
    private final SAMLProviderService samlProviderService;
    private final SAMLTrustPolicyEvaluator samlTrustEvaluator;
    private final DelegationRequestService delegationRequestService;
    private final CentralRootAccess centralRootAccess;
    private final WebIdentityTokenIssuer tokenIssuer;
    private final RequestContext requestContext;
    private final CurrentVertxRequest currentRequest;
    private final Clock clock;

    /** CSPRNG for session secret keys and session tokens; ordinary IDs keep using {@link ThreadLocalRandom}. */
    private final SecureRandom secureRandom = new SecureRandom();

    @Context
    HttpHeaders headers;

    @Context
    UriInfo uriInfo;

    @Inject
    public StsQueryHandler(IamService iamService, AccountResolver accountResolver, RegionResolver regionResolver,
                           EmulatorConfig config, AssumeRolePolicyEvaluator trustPolicyEvaluator,
                           WebIdentityTrustPolicyEvaluator webIdentityTrustEvaluator,
                           WebIdentityTokenVerifier tokenVerifier,
                           OidcIssuerKeyLookup oidcIssuerKeys,
                           IdentityPoolTokenKeys identityPoolKeys,
                           JwtSignatureVerifier registeredIssuerKeys,
                           SAMLProviderService samlProviderService,
                           SAMLTrustPolicyEvaluator samlTrustEvaluator,
                           DelegationRequestService delegationRequestService,
                           CentralRootAccess centralRootAccess,
                           WebIdentityTokenIssuer tokenIssuer,
                           RequestContext requestContext,
                           CurrentVertxRequest currentRequest) {
        this(iamService, accountResolver, regionResolver, config, trustPolicyEvaluator, webIdentityTrustEvaluator,
                tokenVerifier, oidcIssuerKeys, identityPoolKeys, registeredIssuerKeys, samlProviderService,
                samlTrustEvaluator, delegationRequestService, centralRootAccess, tokenIssuer, requestContext,
                currentRequest, Clock.systemUTC());
    }

    StsQueryHandler(IamService iamService, AccountResolver accountResolver, RegionResolver regionResolver,
                    EmulatorConfig config, AssumeRolePolicyEvaluator trustPolicyEvaluator,
                    WebIdentityTrustPolicyEvaluator webIdentityTrustEvaluator,
                    WebIdentityTokenVerifier tokenVerifier,
                    OidcIssuerKeyLookup oidcIssuerKeys,
                    IdentityPoolTokenKeys identityPoolKeys,
                    JwtSignatureVerifier registeredIssuerKeys,
                    SAMLProviderService samlProviderService,
                    SAMLTrustPolicyEvaluator samlTrustEvaluator,
                    DelegationRequestService delegationRequestService,
                    CentralRootAccess centralRootAccess,
                    WebIdentityTokenIssuer tokenIssuer,
                    RequestContext requestContext,
                    CurrentVertxRequest currentRequest,
                    Clock clock) {
        this.iamService = iamService;
        this.accountResolver = accountResolver;
        this.regionResolver = regionResolver;
        this.config = config;
        this.trustPolicyEvaluator = trustPolicyEvaluator;
        this.webIdentityTrustEvaluator = webIdentityTrustEvaluator;
        this.tokenVerifier = tokenVerifier;
        this.oidcIssuerKeys = oidcIssuerKeys;
        this.identityPoolKeys = identityPoolKeys;
        this.registeredIssuerKeys = registeredIssuerKeys;
        this.samlProviderService = samlProviderService;
        this.samlTrustEvaluator = samlTrustEvaluator;
        this.delegationRequestService = delegationRequestService;
        this.centralRootAccess = centralRootAccess;
        this.tokenIssuer = tokenIssuer;
        this.requestContext = requestContext;
        this.currentRequest = currentRequest;
        this.clock = clock;
    }

    public Response handle(String action, MultivaluedMap<String, String> params) {
        LOG.debugv("STS action: {0}", action);

        // A session whose token will not fit is refused before anything is minted, on every
        // operation that carries state into the token it mints.
        if (PACKED_SESSION_OPERATIONS.contains(action)) {
            AssembledSession session = assembledSession(action, params,
                    inheritedTransitiveTags(action));
            if (session.tooLarge()) {
                return session.refusal();
            }
        }

        String iamAction = IamAuthorizedActions.actionFor("sts", action);
        return switch (action) {
            case "AssumeRole"                  -> handleAssumeRole(iamAction, params);
            case "GetCallerIdentity"           -> handleGetCallerIdentity(params);
            case "GetAccessKeyInfo"            -> handleGetAccessKeyInfo(params);
            case "GetSessionToken"             -> handleGetSessionToken(iamAction, params);
            case "AssumeRoleWithWebIdentity"   -> handleAssumeRoleWithWebIdentity(iamAction, params, false);
            case "AssumeRoleWithSAML"          -> handleAssumeRoleWithSAML(iamAction, params);
            case "GetFederationToken"          -> handleGetFederationToken(iamAction, params);
            case "DecodeAuthorizationMessage"  -> handleDecodeAuthorizationMessage(params);
            case "GetDelegatedAccessToken"     -> handleGetDelegatedAccessToken(params);
            case "AssumeRoot"                  -> handleAssumeRoot(iamAction, params);
            case "GetWebIdentityToken"         -> handleGetWebIdentityToken(params);
            default -> AwsQueryResponse.error("UnsupportedOperation",
                    "Operation " + action + " is not supported by STS.", AwsNamespaces.STS, 400);
        };
    }

    private Response handleAssumeRole(String iamAction, MultivaluedMap<String, String> params) {
        Response integerMembers = validateIntegerMembers(params, "DurationSeconds", "MinimumSessionTokenSize");
        if (integerMembers != null) {
            return integerMembers;
        }
        Response validation = validateDeclaredConstraints("AssumeRole", params);
        if (validation != null) {
            return validation;
        }
        Response policyArns = policyArnRefusal("AssumeRole", params, arn -> true);
        if (policyArns != null) {
            return policyArns;
        }
        Response duplicateTags = refuseDuplicateTagKeys(params);
        if (duplicateTags != null) {
            return duplicateTags;
        }
        MfaOutcome mfa = authenticateMfa(params, iamAction, getParam(params, "RoleArn"));
        if (mfa.denial() != null) {
            return mfa.denial();
        }
        String roleArn = getParam(params, "RoleArn");
        String sessionName = getParam(params, "RoleSessionName");
        int durationSeconds = getIntParam(params, "DurationSeconds", 3600);

        String accessKeyId = "ASIA" + randomId(16);
        String secretKey = randomSecret(40);
        String sessionToken = sessionToken(params);
        Instant expiration = clock.instant().plusSeconds(durationSeconds);

        String roleName = roleArn != null && roleArn.contains("/")
                ? roleArn.substring(roleArn.lastIndexOf('/') + 1)
                : "UnknownRole";
        String callerAccountId = regionResolver.getAccountId();
        String accountId = AwsArnUtils.accountOrDefault(roleArn, callerAccountId);

        // What the calling session passes down to this one, which is nothing unless it was itself
        // minted with transitive tags. It is read before the trust policy, which has to permit
        // tagging the session for these as well as for the tags the request passes.
        Map<String, String> inheritedTags = inheritedTransitiveTags("AssumeRole");

        // The source identity the session is minted with: the one the request passes, or the one the calling session
        // carries, which "persists when a role is used to assume another role" and "cannot be changed during the role
        // session". A chained request passing another is refused before the trust policy is read, as AWS refuses it
        // even where the target's trust would not allow the value.
        Optional<IamAuthorizedActions.Companion> sourceIdentityKey = sourceIdentityCompanion();
        String carriedIdentity = sourceIdentityKey
                .map(key -> iamService.callerCarriedKeys(callerAccessKeyId()).get(key.carried()))
                .orElse(null);
        String passedIdentity = getParam(params, SOURCE_IDENTITY);
        if (passedIdentity != null && carriedIdentity != null && !passedIdentity.equals(carriedIdentity)) {
            return AwsQueryResponse.error("ValidationError",
                    "The source identity is already set for this assume role session", AwsNamespaces.STS, 400);
        }
        String sourceIdentity = passedIdentity != null ? passedIdentity : carriedIdentity;

        IamRole role = iamService.findRole(accountId, roleName).orElse(null);
        Response trustDenied = enforceTrustPolicy(iamAction, roleArn, role, accountId, params, mfa, inheritedTags,
                sourceIdentity);
        if (trustDenied != null) {
            return trustDenied;
        }

        Response roleDurationError = validateMaxSessionDuration(durationSeconds, role);
        if (roleDurationError != null) {
            return roleDurationError;
        }

        if (durationSeconds > 3600 && iamService.isRoleSession(callerAccessKeyId(), callerSessionToken(params))) {
            return AwsQueryResponse.error("ValidationError",
                    "The requested DurationSeconds exceeds the 1 hour session limit for roles assumed by role chaining.",
                    AwsNamespaces.STS, 400);
        }

        // The collision is read beside the other rule that turns on the caller being a session,
        // the chaining cap above, and after the role has allowed the assume: nothing published
        // says which of the two refusals AWS reaches first.
        Response collision = refuseInheritedTagCollision(inheritedTags, params);
        if (collision != null) {
            return collision;
        }
        Response missingPolicy = policyArnRefusal("AssumeRole", params,
                arn -> iamService.managedSessionPolicyExists(roleArn, arn));
        if (missingPolicy != null) {
            return missingPolicy;
        }

        String sessionRoleArn = canonicalRoleArn(role, accountId, roleName);
        String assumedRoleArn = assumedRoleArn(sessionRoleArn, accountId, roleName, sessionName);
        String assumedRoleId = assumedRoleId(role, sessionName);

        // Register session so IAM enforcement can resolve the role's policies, RDS/ElastiCache
        // IAM token validation can find the temporary secret key, and account routing can map
        // these temporary credentials to the assumed role's account. The session records the
        // role's own ARN, path included: it is the session's aws:PrincipalArn, and it keeps naming
        // the role that issued the session even if a role of the same name replaces it later.
        String sessionPolicy = getParam(params, "Policy");
        iamService.registerSession(
                accessKeyId, secretKey, sessionToken, sessionRoleArn, expiration, sessionPolicy, callerAccountId,
                sessionName, assumedRoleId);
        iamService.recordManagedSessionPolicies(accessKeyId, managedSessionPolicyArns(params));
        // The tags inherited from the calling session are this session's own from here on, under
        // the ones the request passes, and the keys they came in under stay transitive so the next
        // session in the chain inherits them too: in the guide's chain the second session's
        // inherited tags "continue to be transitive" without the second request naming them.
        Map<String, String> sessionTags = new LinkedHashMap<>(inheritedTags);
        sessionTags.putAll(requestTags(params));
        List<String> transitiveKeys = new ArrayList<>(inheritedTags.keySet());
        transitiveKeys.addAll(transitiveTagKeys(params));
        iamService.recordSessionTags(accessKeyId, sessionTags, transitiveKeys);
        if (mfa.authenticatedAt() != null) {
            iamService.recordAssumedWithMfa(accessKeyId);
        }
        // Its requests carry the source identity as the key the generated table gives it, which a session assumed
        // from this one carries on.
        if (sourceIdentity != null) {
            sourceIdentityKey.ifPresent(key -> iamService.recordCarriedKeys(accessKeyId,
                    Map.of(key.carried(), sourceIdentity)));
        }

        String result = new XmlBuilder()
                .raw(credentialsXml(accessKeyId, secretKey, sessionToken, expiration))
                .start("AssumedRoleUser")
                  .elem("Arn", assumedRoleArn)
                  .elem("AssumedRoleId", assumedRoleId)
                .end("AssumedRoleUser")
                .raw(sessionSizeXml("AssumeRole", assembledSession("AssumeRole", params, inheritedTags)))
                .elem(SOURCE_IDENTITY, sourceIdentity)
                .build();
        return Response.ok(AwsQueryResponse.envelope("AssumeRole", AwsNamespaces.STS, result)).build();
    }

    /**
     * The AssumeRole request member and response member botocore gives a session's source identity, "the source
     * identity specified by the principal that is calling the AssumeRole operation".
     */
    private static final String SOURCE_IDENTITY = "SourceIdentity";

    /**
     * What the generated {@code iam-authorized-actions.json} gives an AssumeRole setting a source identity: the action
     * it needs beside the assume, {@code sts:SetSourceIdentity}, and the key the session's requests then carry the
     * value as, {@code aws:SourceIdentity}. Empty were the file to give none, which leaves the value echoed and
     * carried by no key.
     */
    private static Optional<IamAuthorizedActions.Companion> sourceIdentityCompanion() {
        return IamAuthorizedActions.companions("sts:AssumeRole").stream()
                .filter(companion -> SOURCE_IDENTITY.equals(companion.member()))
                .findFirst();
    }

    /**
     * What the generated {@code iam-authorized-actions.json} gives a federated assume's source identity: the SAML
     * attribute or the token claim carrying it, the key the trust policy reads it as, the action it needs of the trust
     * policy and the key the session's requests carry it as. Empty were the file to give none.
     */
    private static Optional<IamAuthorizedActions.Companion> federatedSourceIdentity(String operation) {
        return IamAuthorizedActions.companions(operation).stream()
                .filter(companion -> (companion.attribute() != null || companion.claim() != null)
                        && !companion.namesEachTag())
                .findFirst();
    }

    /** The trust policy's keys given in full, with the tags an assertion or a token passes as its request tags. */
    private static Map<String, List<String>> withRequestTags(Map<String, List<String>> keys, Map<String, String> tags) {
        if (tags.isEmpty()) {
            return keys;
        }
        Map<String, List<String>> withTags = new LinkedHashMap<>(keys);
        withTags.putAll(IamConditionContextResolver.requestTagKeys(tags));
        return withTags;
    }

    /**
     * The source identity an assertion's attribute or a token's claim carries, {@code carrier} naming which: none where
     * it carries none, and refused with InvalidIdentityToken where it carries several values or one outside
     * botocore's {@code sourceIdentityType}, the shape botocore gives these operations' response member as it does
     * AssumeRole's request member. The two sentences are Floci's own: nothing published says what AWS answers.
     */
    private static String federatedSourceIdentityValue(List<String> values, String carrier) {
        if (values.isEmpty()) {
            return null;
        }
        if (values.size() > 1) {
            throw new AwsException("InvalidIdentityToken", "The " + carrier
                    + " must carry exactly one value: a session takes a single source identity.", 400);
        }
        List<String> violations = StsRequestShapes.valueViolations("AssumeRole", SOURCE_IDENTITY, values.getFirst());
        if (!violations.isEmpty()) {
            throw new AwsException("InvalidIdentityToken", "The " + carrier + " is not a valid source identity: "
                    + String.join("; ", violations), 400);
        }
        return values.getFirst();
    }

    /**
     * The trust policy's keys given in full, with the source identity under the key {@code key} gives it; the keys as
     * they are where there is no source identity or the table gives none.
     */
    private static Map<String, List<String>> withSourceIdentity(Map<String, List<String>> keys,
                                                                IamAuthorizedActions.Companion key,
                                                                String sourceIdentity) {
        if (sourceIdentity == null || key == null) {
            return keys;
        }
        Map<String, List<String>> withIdentity = new LinkedHashMap<>(keys);
        withIdentity.put(key.key(), List.of(sourceIdentity));
        return withIdentity;
    }

    /**
     * Records the source identity a federated session is minted with under the key {@code key} gives its requests,
     * which a session assumed from it carries on: it "persists across chained role sessions". Nothing where there is
     * no source identity or the table gives no key.
     */
    private void recordSourceIdentity(String accessKeyId, IamAuthorizedActions.Companion key,
                                      String sourceIdentity) {
        if (sourceIdentity != null && key != null) {
            iamService.recordCarriedKeys(accessKeyId, Map.of(key.carried(), sourceIdentity));
        }
    }

    /**
     * An AssumeRole naming a session tag key twice, in any case, is refused as AWS refuses it, with
     * {@code InvalidParameterValue} and "Duplicate tag keys found. Please note that Tag keys are case insensitive.",
     * which AWS's own evaluation suite records (behavioral/sts/check_assume_role_duplicate_tag_keys_rejected.py in
     * aws/aws-emulator-evaluation-suite, verified against sandboxed AWS accounts). The keys are read as
     * {@link #requestTags} reads them.
     */
    private static Response refuseDuplicateTagKeys(MultivaluedMap<String, String> params) {
        Set<String> keys = new HashSet<>();
        for (AwsQueryLists.IndexedMember tag : AwsQueryLists.members(params, "Tags", null)) {
            String key = params.getFirst(tag.prefix() + ".Key");
            if (key != null && !keys.add(key.toLowerCase(Locale.ROOT))) {
                return AwsQueryResponse.error("InvalidParameterValue",
                        "Duplicate tag keys found. Please note that Tag keys are case insensitive.",
                        AwsNamespaces.STS, 400);
            }
        }
        return null;
    }

    /**
     * The one limit AWS enforces on a session token, which its refusal names as well. AWS "has
     * replaced the packed policy size and the overall session token size limits with a single
     * token size limit of 4,096 bytes": "the assembled session token must fit within 4,096 bytes",
     * and "the separate packed policy limit, which made failures hard to predict, has been
     * removed".
     */
    private static final int SESSION_TOKEN_LIMIT = 4096;

    /**
     * The operations that carry state into the token they mint and model the refusal for it, which
     * are the same four whose responses still declare the member AWS deprecated, both following
     * from the state: a packed size was what carrying it cost. {@code GetDelegatedAccessToken}
     * declares that member too and states it is not populated, carrying nothing into its token,
     * while {@code GetSessionToken} and {@code AssumeRoot} carry none either and declare neither
     * it nor the refusal.
     */
    private static final Set<String> PACKED_SESSION_OPERATIONS = Set.of(
            "AssumeRole", "AssumeRoleWithSAML", "AssumeRoleWithWebIdentity", "GetFederationToken");

    /**
     * What a request's session token comes to, and what that costs against the limit it is held
     * to.
     *
     * <p>AWS "serializes and compresses your session policies and tags when assembling the token",
     * refuses a token that will not fit with {@code PackedPolicyTooLarge} 400, whose "error
     * message reports the session token size and the maximum allowed size, both in bytes", and
     * reports what a session that does fit consumed: {@code SessionTokenUtilization} is "the
     * percentage of the 4,096-byte limit consumed", and {@code PackedPolicySize} "now reports the
     * same value as SessionTokenUtilization", kept "for backward compatibility" where the API
     * reference calls it deprecated. This emulator refused nothing and published that member as a
     * flat zero on every session, so a caller could neither see what its session cost nor be told
     * it was over.
     *
     * <p>The measure is this emulator's own: the token it will mint for the request, whose length
     * {@code MinimumSessionTokenSize} can ask to be raised, plus the state the request asks to
     * carry into it, in UTF-8 bytes. AWS's assembly is unpublished and its size does not read off
     * the input in either direction, since "compression results vary based on the actual content,
     * not just its length" and "two sets of tags with identical character counts can produce
     * different token sizes", while the one size recorded here ran larger than the bytes going in,
     * 26092 for a request carrying about 19000. So this number will differ from AWS's, and
     * {@code docs/services/iam.md} records the figure that was recorded so a later one can
     * calibrate the reading.
     */
    private record AssembledSession(int bytes) {

        boolean tooLarge() {
            return bytes > SESSION_TOKEN_LIMIT;
        }

        /**
         * The member's own unit, truncated as AWS's own published pairs report it: session tokens
         * of 1428, 1105 and 856 bytes are published as 34, 26 and 20, and the one pair recorded
         * here reports 2532 bytes as 61.
         */
        int utilization() {
            return bytes * 100 / SESSION_TOKEN_LIMIT;
        }

        Response refusal() {
            return AwsQueryResponse.error("PackedPolicyTooLarge",
                    "Serialized token too large for session. Token size of " + bytes
                            + " bytes exceeds the maximum allowed limit of "
                            + SESSION_TOKEN_LIMIT + " bytes.", AwsNamespaces.STS, 400);
        }
    }

    /**
     * What the request's token comes to: the length this emulator will mint for it, and the state
     * it asks to carry, which is the inline document, every policy ARN, and every tag key and
     * value. {@code TransitiveTagKeys} names tags already counted, so it adds nothing of its own,
     * which is what AWS says of its own packing as well: "the transitive status of a session tag
     * does not impact its packed binary size".
     *
     * <p>Each of the three is counted only where the operation declares it, read from the
     * generated request shapes rather than named per operation here: a session tag reaches
     * {@code AssumeRoleWithSAML} inside the assertion rather than as a member of the request, and
     * the two operations that mint a session out of the caller's own credentials declare no state
     * at all, so a parameter STS would ignore cannot be made to cost a caller anything.
     *
     * <p>{@code carriedTags} is for the tags that reach a session other than as a member of its
     * own request: they are state it carries like any other, "session policies and session tags
     * add to the session token size". For the two operations that take their tags from a message
     * they are known only once the assertion or the token has been verified, which is where those
     * read this; for a chained assume they are the tags inherited from the calling session, which
     * the new session carries as its own and so pays for in the same way.
     */
    private AssembledSession assembledSession(String action, MultivaluedMap<String, String> params) {
        return assembledSession(action, params, Map.of());
    }

    private AssembledSession assembledSession(String action, MultivaluedMap<String, String> params,
                                              Map<String, String> carriedTags) {
        StringBuilder state = new StringBuilder();
        if (StsRequestShapes.hasMember(action, "Policy")) {
            String document = params.getFirst("Policy");
            if (document != null) {
                state.append(document);
            }
        }
        if (StsRequestShapes.hasMember(action, "PolicyArns")) {
            managedSessionPolicyArns(params).forEach(state::append);
        }
        if (StsRequestShapes.hasMember(action, "Tags")) {
            requestTags(params).forEach((key, value) -> state.append(key).append(value));
        }
        carriedTags.forEach((key, value) -> state.append(key).append(value));
        return new AssembledSession(sessionTokenLength(params)
                + state.toString().getBytes(StandardCharsets.UTF_8).length);
    }

    /**
     * What the session a request minted cost, as the members that operation's response declares:
     * the token's size in bytes, and that size as the percentage of the limit it consumes.
     *
     * <p>{@code SessionTokenSize} is "the size, in bytes, of the session token returned in the
     * Credentials for this response" and {@code SessionTokenUtilization} "the percentage (0-100)
     * of the maximum allowed session token size that the returned session token consumes", which
     * is word for word what the member they arrived beside was defined as, and the guide tells a
     * caller to read the percentage instead: "the SessionTokenUtilization response element shows
     * what percentage of the size limit the token uses. The PackedPolicySize response element is
     * deprecated." So one number is published twice over where all three are declared, which is
     * what AWS's own example responses carry: 1428 bytes with 34 in both percentage members, 1105
     * with 26, and 856 with 20 on the operation that declares no deprecated member at all. Their
     * order is the published one too, the deprecated member first, then the size, then the
     * percentage.
     *
     * <p>The size is the measure this emulator refuses a session by rather than the length of the
     * string in {@code Credentials}. AWS packs the session's state into the token it hands back,
     * so there the two are one number; this emulator mints an opaque token and keeps the state
     * beside it, and a size read off that string would tell a caller a session cost nothing while
     * the refusal read the same request as over the limit.
     */
    private String sessionSizeXml(String action, MultivaluedMap<String, String> params) {
        return sessionSizeXml(action, assembledSession(action, params));
    }

    /** The same members, for an operation that measured its session itself. */
    private String sessionSizeXml(String action, AssembledSession session) {
        XmlBuilder members = new XmlBuilder();
        if (PACKED_SESSION_OPERATIONS.contains(action)) {
            members.elem("PackedPolicySize", session.utilization());
        }
        return members.elem("SessionTokenSize", session.bytes())
                .elem("SessionTokenUtilization", session.utilization())
                .build();
    }

    /**
     * What a call's MFA parameters authenticated: the instant the device was used, or the denial
     * that answers a device the caller cannot present. Both {@code GetSessionToken} and
     * {@code AssumeRole} take the same pair, {@code SerialNumber} naming "the identification
     * number of the MFA device that is associated with the IAM user who is making the
     * GetSessionToken call" and {@code TokenCode} carrying "the value provided by the MFA device".
     *
     * <p>A call that names neither claims nothing, and takes whatever its own credentials already
     * carry, which is how a session minted behind a device assumes a role that tests for MFA
     * without presenting the device again: "because temporary credentials returned by
     * GetSessionToken include MFA information, you can check for MFA in individual API operations
     * made by the credentials". A call that names either member is a claim of MFA and has to make
     * it good; what answers a claim that fails is the access denied AWS documents for the case,
     * "an incorrect MFA code causes the API to return an access denied error", in the two
     * sentences {@link #mfaRefusal} carries, one for a serial that is not the caller's and one for
     * a code that does not match the device it names.
     *
     * <p>The claim is read through the request's own holder rather than taken here, because the
     * policy for this call was evaluated before the operation ran and had to see the same device,
     * and because a code is spent when it authenticates: one request is one claim. A claim that
     * fails is logged as {@code action} on {@code roleArn}, null for a call naming no role.
     */
    private MfaOutcome authenticateMfa(MultivaluedMap<String, String> params, String action, String roleArn) {
        String serialNumber = getParam(params, "SerialNumber");
        String tokenCode = getParam(params, "TokenCode");
        if (serialNumber == null && tokenCode == null) {
            return new MfaOutcome(iamService.callerMfaAuthenticatedAt(callerAccessKeyId()).orElse(null), null);
        }
        RequestMfaClaim claim =
                iamService.requestMfaClaim(requestContext, callerAccessKeyId(), serialNumber, tokenCode);
        if (claim.failed()) {
            logStsRefusal(callerArn(), null, action, "role", roleArn,
                    mfaFailure(claim.failure(), serialNumber, tokenCode != null));
            return new MfaOutcome(null, AwsQueryResponse.error("AccessDenied",
                    mfaRefusal(claim.failure()), AwsNamespaces.STS, 403));
        }
        return new MfaOutcome(claim.authenticatedAt(), null);
    }

    /**
     * The sentence a failed MFA claim earns, which AWS words by which half of the claim failed.
     * Both are 403 {@code AccessDenied} with a sender fault, both are wholly fixed text, and
     * neither echoes the serial or the code: a caller is told which half to look at and nothing
     * about the values it sent. Recorded on {@code GetSessionToken} against a real account, the
     * serial half on 2026-10-29 and the code half on 2026-11-13, and each carries whitespace AWS
     * itself emits, two spaces inside the first and a trailing space on the second.
     *
     * <p>{@code AssumeRole} takes the same pair through this seam and carries no recording of its
     * own, so it answers the same two sentences, which is a reading rather than a measurement.
     */
    private static String mfaRefusal(RequestMfaClaim.Failure failure) {
        return failure == RequestMfaClaim.Failure.SERIAL
                ? "MultiFactorAuthentication failed, unable to validate MFA code.  "
                        + "Please verify your MFA serial number is valid and associated with this user."
                : "MultiFactorAuthentication failed with invalid MFA one time pass code. ";
    }

    /**
     * What a log line says of a failed MFA claim: the device it named and which half failed, including a half the
     * claim left out. Whether a code was sent is all it is told of the code.
     */
    private static String mfaFailure(RequestMfaClaim.Failure failure, String serialNumber, boolean codeSent) {
        if (failure == RequestMfaClaim.Failure.CODE) {
            return codeSent ? "MFA device " + serialNumber + " refused the code"
                    : "no MFA code for device " + serialNumber;
        }
        return serialNumber == null ? "an MFA code naming no device"
                : "MFA device " + serialNumber + " is not the caller's";
    }

    /** The MFA a call authenticated, or the refusal it earned. */
    private record MfaOutcome(Instant authenticatedAt, Response denial) {
    }

    /**
     * Hands a {@code GetSessionToken} session the device behind it, so its own requests publish the
     * two keys: "because temporary credentials returned by GetSessionToken include MFA
     * information, you can check for MFA in individual API operations made by the credentials".
     *
     * <p>An assumed-role session is not given one, and this is not called there. AWS draws the line
     * itself: "the temporary credentials returned by AssumeRole do not include MFA information in
     * the context, so you cannot check individual API operations for MFA", and "once the user has
     * assumed the role, no further MFA checks are made". The device decides the assume and stops
     * there, but for CloudTrail, which records the session as assumed with MFA
     * ({@link IamService#recordAssumedWithMfa}).
     */
    private void recordIssuedSessionMfa(String sessionAccessKeyId, MfaOutcome mfa) {
        if (mfa.authenticatedAt() != null) {
            iamService.recordSessionMfa(sessionAccessKeyId, mfa.authenticatedAt());
        }
    }

    /**
     * When IAM enforcement is enabled, denies AssumeRole if the target role's trust policy does not
     * permit the caller. Returns {@code null} to allow when enforcement is disabled or the caller is
     * permitted. Roles absent from Floci are always denied.
     *
     * <p>The caller's account is the one the request was resolved to from its credentials, signed
     * in the header or presigned in the query, which for an IAM user or a session is the account
     * that owns the key rather than the default one. A role session is matched as the role that
     * issued it, whose ARN keeps the path the session ARN drops. The trust policy's conditions see
     * the request's keys: the global keys, those of the connection it was sent on,
     * {@code sts:RoleSessionName}, {@code sts:ExternalId} when the caller sends one, and the keys
     * that say who is calling, which the resolved caller writes itself so that a trust policy
     * reads the same principal as any other policy. A credential that resolves to no identity is
     * the account root stand-in, carrying the account id as its {@code aws:userid} and
     * {@code Account} as its {@code aws:PrincipalType}, as that principal does wherever else
     * Floci builds it.
     */
    private Response enforceTrustPolicy(String iamAction, String roleArn, IamRole role, String roleAccountId,
                                        MultivaluedMap<String, String> params, MfaOutcome mfa,
                                        Map<String, String> inheritedTags, String sourceIdentity) {
        String callerAccount = regionResolver.getAccountId();
        IamService.CallerArns caller = iamService.resolveCallerArns(callerAccessKeyId())
                .orElseGet(() -> IamService.CallerArns.accountRoot(
                                regionResolver.buildGlobalArn("iam", callerAccount, "root"), callerAccount)
                        .withOrganization(iamService.organizationContextOf(callerAccount).orElse(null)));
        if (mfa.authenticatedAt() != null) {
            // A device this call presented is this request's own authentication, which is how a
            // long-term key reaches a role whose trust policy "includes a condition that tests for
            // MFA authentication". It rides on the caller rather than onto the context, because the
            // caller is what writes those keys wherever a policy is evaluated: written onto the
            // context, a session that presented a fresh device would still be described by what it
            // was minted with.
            caller = caller.withSessionMfa(new IamService.CallerArns.SessionMfa(true,
                    Math.max(0, Duration.between(mfa.authenticatedAt(), clock.instant()).toSeconds())));
        }
        String callerArn = caller.callerArn();

        if (role == null || !IamService.roleArnMatches(roleArn, role)) {
            logStsRefusal(callerArn, null, iamAction, "role", roleArn, unmatchedRole(role));
            return notAuthorized(callerArn, iamAction, roleArn);
        }
        if (!config.services().iam().enforcementEnabled()) {
            return null;
        }

        Map<String, List<String>> trustContext = IamConditionContextResolver.withGlobalContext(
                null, roleArn, regionResolver.getRegion(), callerAccount, roleAccountId, iamAction);
        putConnectionKeys(trustContext, iamAction);
        // A trust policy reads the tags of its own role as aws:ResourceTag: "you can allow the principal
        // to pass session tags only if the role they assume includes the specified tags".
        trustContext = IamConditionContextResolver.withResourceTags(trustContext,
                IamConditionContextResolver.resourceTagKeys(roleArn, role.getTags()));
        // The keys the request carries, as the generated tables read them: the members the request condition key
        // table gives sts:AssumeRole, its session name, external ID and transitive tag keys (the keys this request
        // names, not the ones it inherits, and none for a request naming none, which the session tags page's own
        // policy example tests with a Null condition on sts:TransitiveTagKeys), and the tags it passes, which the
        // tag-on-create table reads as aws:RequestTag/<key> and aws:TagKeys, once for each set of them it reads, as
        // the caller's own policies are checked. The Service Reference gives the action both keys, and the session
        // tags page has a trust policy reading them: with aws:RequestTag "you can allow the principal to pass the
        // specified session tags, but only with the specified values", and with aws:TagKeys "pass only session tags
        // with the specified tag keys".
        // A source identity the calling session carries on is the request's sts:SourceIdentity as well, "both the
        // aws:SourceIdentity and sts:SourceIdentity keys are present in the request context", the first from the
        // caller's own keys.
        Optional<IamAuthorizedActions.Companion> sourceIdentityKey = sourceIdentityCompanion();
        if (sourceIdentity != null) {
            trustContext = IamConditionContextResolver.withCarriedMember(trustContext, "sts:AssumeRole",
                    SOURCE_IDENTITY, sourceIdentity);
        }
        List<Map<String, List<String>>> trustContexts = IamConditionContextResolver.requestContextsOfForm(
                "sts:AssumeRole", params, trustContext);
        // Setting the source identity needs the trust policy's permission too: "permissions for sts:SetSourceIdentity
        // are required in both the permissions policy of the principal who is assuming the role and in the role trust
        // policy of the target role". It is read before the assume: AWS names sts:SetSourceIdentity when a trust
        // statement allowing both is conditioned on another sts:SourceIdentity, where the assume is not allowed either.
        if (sourceIdentity != null && sourceIdentityKey.isPresent()) {
            String action = sourceIdentityKey.get().action();
            for (Map<String, List<String>> context : trustContexts) {
                if (!trustPolicyEvaluator.allowsCompanion(action, role.getAssumeRolePolicyDocument(), caller,
                        callerAccount, context)) {
                    return trustRefusal(callerArn, action, roleArn);
                }
            }
        }
        for (Map<String, List<String>> context : trustContexts) {
            if (!trustPolicyEvaluator.allows(role.getAssumeRolePolicyDocument(), caller, callerAccount, context)) {
                return trustRefusal(callerArn, IamAuthorizedActions.actionFor("sts", "AssumeRole"), roleArn);
            }
        }
        // A session the request tags needs the trust policy's permission to carry them: "for roles
        // without this permission in the trust policy, the AssumeRole operation fails". The tags
        // the calling session passes down count as much, being session tags of the session this
        // mints: the guide lists "incoming transitive session tags" among the tags a principal
        // carries, and where a base role's tags are passed on by STS "the trust policy must also
        // allow sts:TagSession", the refusal naming that action as this one does.
        if (requestTags(params).isEmpty() && inheritedTags.isEmpty()) {
            return null;
        }
        for (String tagging : IamConditionContextResolver.taggingActions("sts:AssumeRole")) {
            for (Map<String, List<String>> context : trustContexts) {
                if (!trustPolicyEvaluator.allowsCompanion(tagging, role.getAssumeRolePolicyDocument(), caller,
                        callerAccount, context)) {
                    return trustRefusal(callerArn, tagging, roleArn);
                }
            }
        }
        return null;
    }

    /** AssumeRole's refusal of {@code callerArn} by the role's trust policy, for {@code action}, logged. */
    private static Response trustRefusal(String callerArn, String action, String roleArn) {
        logTrustRefusal(callerArn, null, action, roleArn);
        return notAuthorized(callerArn, action, roleArn);
    }

    /** AssumeRole's refusal of {@code callerArn} for {@code action} on {@code roleArn}, naming the caller. */
    private static Response notAuthorized(String callerArn, String action, String roleArn) {
        return AwsQueryResponse.error("AccessDenied",
                AccessDeniedMessages.notAuthorized(callerArn, action, roleArn, null), AwsNamespaces.STS, 403);
    }

    /**
     * AssumeRoleWithWebIdentity's refusal of the subject of the OIDC provider {@code providerArn} by the role's trust
     * policy, for {@code action}, logged.
     */
    private static Response webIdentityTrustRefusal(String providerArn, String subject, String action,
                                                    String roleArn) {
        logTrustRefusal(providerArn, subject, action, roleArn);
        return accessDenied(action, roleArn);
    }

    /**
     * AssumeRoleWithSAML's refusal of the subject of the SAML provider {@code providerArn} by the role's trust policy,
     * for {@code action}, logged.
     */
    private static AwsException samlTrustRefusal(String providerArn, String subject, String action, String roleArn) {
        logTrustRefusal(providerArn, subject, action, roleArn);
        return new AwsException("AccessDenied", federatedRefusal(action, roleArn), 403);
    }

    /**
     * Logs a trust policy's refusal of {@code caller}, an identity provider's {@code subject} when it is not null, at
     * the level the enforcement filter logs a policy's refusal. A web identity or SAML trust policy is read with IAM
     * enforcement off too, so the line does not say enforcement refused it.
     */
    private static void logTrustRefusal(String caller, String subject, String action, String roleArn) {
        String loggedCaller = SigV4RequestValidator.sanitizeForLog(caller);
        String loggedRole = SigV4RequestValidator.sanitizeForLog(roleArn);
        if (subject == null) {
            LOG.infov("IAM trust policy DENY: caller={0} action={1} role={2}", loggedCaller, action, loggedRole);
        } else {
            LOG.infov("IAM trust policy DENY: caller={0} subject={1} action={2} role={3}", loggedCaller,
                    SigV4RequestValidator.sanitizeForLog(subject), action, loggedRole);
        }
    }

    /**
     * Logs a refusal STS makes outside any policy, at the level the enforcement filter logs a policy's refusal: the
     * caller, the subject an identity provider names it by (null for none), the action, what the request names it
     * on, as {@code field=value} (none for a null value), and why. Each of them may carry what the request sent, so
     * each goes through the log sanitizer.
     */
    private static void logStsRefusal(String caller, String subject, String action, String field, String value,
                                      String reason) {
        String loggedCaller = SigV4RequestValidator.sanitizeForLog(caller);
        String named = value == null ? "" : " " + field + "=" + SigV4RequestValidator.sanitizeForLog(value);
        String loggedReason = SigV4RequestValidator.sanitizeForLog(reason);
        if (subject == null) {
            LOG.infov("STS DENY: caller={0} action={1}{2}, {3}", loggedCaller, action, named, loggedReason);
        } else {
            LOG.infov("STS DENY: caller={0} subject={1} action={2}{3}, {4}", loggedCaller,
                    SigV4RequestValidator.sanitizeForLog(subject), action, named, loggedReason);
        }
    }

    /**
     * Why a log line says a request was refused the role its ARN names, given {@code role}, the one the ARN's role name
     * finds (null for none): there is none, or the ARN does not name it, as one with another path does not.
     */
    private static String unmatchedRole(IamRole role) {
        if (role == null) {
            return "which does not exist";
        }
        return "which does not match the role " + (role.getArn() != null ? role.getArn() : role.getRoleName());
    }

    /** The ARN STS names the caller by, as {@code GetCallerIdentity} reports it. */
    private String callerArn() {
        return CallerIdentityArn.of(iamService, regionResolver, callerAccessKeyId(), regionResolver.getAccountId());
    }

    /**
     * The keys the trust policy of {@code roleArn} reads where no AWS credentials sign the request, for {@code action},
     * an assume a SAML assertion or a web identity token authenticates, without those of its connection
     * ({@link #putConnectionKeys}).
     */
    private Map<String, List<String>> federatedRequestKeys(String action, String roleArn, String roleAccountId) {
        return IamConditionContextResolver.federatedRequestContext(roleArn, regionResolver.getRegion(),
                roleAccountId, action);
    }

    /**
     * Adds the keys the connection of the request being served gives it, {@code aws:SecureTransport},
     * {@code aws:SourceIp} and the ones the client sends in a header, read as the enforcement filter reads them for the
     * caller's own policies. AWS has no gateway endpoint for STS, so none is made through one.
     */
    private void putConnectionKeys(Map<String, List<String>> keys, String action) {
        IamConditionContextResolver.putConnectionKeys(keys, RequestConnection.ofCurrent(currentRequest), action);
    }

    private String canonicalRoleArn(IamRole role, String accountId, String roleName) {
        if (role.getArn() != null && AwsArnUtils.isArn(role.getArn())) {
            return role.getArn();
        }
        return regionResolver.buildGlobalArn("iam", accountId,
                "role" + IamService.normalizePath(role.getPath()) + roleName);
    }

    private String callerSessionToken(MultivaluedMap<String, String> params) {
        String token = headers == null ? null : headers.getHeaderString("X-Amz-Security-Token");
        if (token == null && params != null) {
            token = getParam(params, "X-Amz-Security-Token");
        }
        if (token == null && uriInfo != null) {
            token = ResteasyRequests.queryParameters(uriInfo).getFirst("X-Amz-Security-Token");
        }
        return token;
    }

    private Response handleGetCallerIdentity(MultivaluedMap<String, String> params) {
        String accountId = regionResolver.getAccountId();
        String accessKeyId = callerAccessKeyId();
        String sessionToken = callerSessionToken(params);
        String arn = CallerIdentityArn.of(iamService, regionResolver, accessKeyId, accountId);
        String userId = iamService.resolveCallerUserId(accessKeyId, sessionToken).orElse(accountId);
        String result = new XmlBuilder()
                .elem("UserId", userId)
                .elem("Account", accountId)
                .elem("Arn", arn)
                .build();
        return Response.ok(AwsQueryResponse.envelope("GetCallerIdentity", AwsNamespaces.STS, result)).build();
    }

    /**
     * The account an access key id belongs to. AWS answers one member and models no errors at all,
     * and the page is explicit that the key's state is not part of the answer: "This operation does
     * not indicate the state of the access key. The key might be active, inactive, or deleted." So
     * the lookup takes the key whatever state it is in, which is why it is not
     * {@code resolveAccountId}, the authentication path, that answers here.
     *
     * <p>A key Floci does not hold is the one answer the reference leaves open: it models no error
     * for it and says only that "providing a deleted access key might return an error that the key
     * doesn't exist". A capture from a real account answers {@code ValidationError} 400, "Access
     * key ID is not valid.", for an {@code AKIA} and an {@code ASIA} id alike, which settles the
     * shape of the operation as a refusal rather than a decode of the account out of the id.
     * {@code docs/services/sts.md} carries the capture.
     */
    private Response handleGetAccessKeyInfo(MultivaluedMap<String, String> params) {
        Response validation = validateDeclaredConstraints("GetAccessKeyInfo", params);
        if (validation != null) {
            return validation;
        }
        String accessKeyId = getParam(params, "AccessKeyId");
        Optional<String> account = iamService.findAccountForAccessKeyId(accessKeyId);
        if (account.isEmpty()) {
            // Captured from a real account against an AKIA and an ASIA id alike: AWS refuses an id
            // it never issued rather than decoding the account out of it, and the refusal carries
            // neither the id nor a validation-error count.
            return AwsQueryResponse.error("ValidationError",
                    "Access key ID is not valid.", AwsNamespaces.STS, 400);
        }
        String result = new XmlBuilder().elem("Account", account.get()).build();
        return Response.ok(AwsQueryResponse.envelope("GetAccessKeyInfo", AwsNamespaces.STS, result)).build();
    }

    private Response handleGetSessionToken(String iamAction, MultivaluedMap<String, String> params) {
        if (IamService.isTemporaryAccessKey(callerAccessKeyId())) {
            return sessionCredentialRefusal(iamAction, IamService.sessionCredentialRefusal("GetSessionToken"));
        }
        Response integerMembers =
                validateIntegerMembers(params, "DurationSeconds", "MinimumSessionTokenSize");
        if (integerMembers != null) {
            return integerMembers;
        }
        Response validation = validateDeclaredConstraints("GetSessionToken", params);
        if (validation != null) {
            return validation;
        }
        MfaOutcome mfa = authenticateMfa(params, iamAction, null);
        if (mfa.denial() != null) {
            return mfa.denial();
        }
        int durationSeconds = longTermTokenDuration(params);
        String accessKeyId = "ASIA" + randomId(16);
        String secretKey = randomSecret(40);
        String sessionToken = sessionToken(params);
        Instant expiration = clock.instant().plusSeconds(durationSeconds);

        String result = new XmlBuilder()
                .raw(credentialsXml(accessKeyId, secretKey, sessionToken, expiration))
                .raw(sessionSizeXml("GetSessionToken", params))
                .build();
        // No role ARN: the credentials route back to the caller's account and act as the caller.
        iamService.registerIssuedSession(accessKeyId, secretKey, sessionToken, null, expiration, null,
                regionResolver.getAccountId(), callerAccessKeyId());
        recordIssuedSessionMfa(accessKeyId, mfa);
        return Response.ok(AwsQueryResponse.envelope("GetSessionToken", AwsNamespaces.STS, result)).build();
    }

    /**
     * An {@code AssumeRoleWithWebIdentity} an AWS service makes while it serves the request being answered, whose
     * connection is therefore none of its own: the role's trust policy finds no {@code aws:SourceIp}, nor a key a
     * client sends in a header.
     */
    Response assumeRoleWithWebIdentityForService(MultivaluedMap<String, String> params) {
        String action = "AssumeRoleWithWebIdentity";
        return handleAssumeRoleWithWebIdentity(IamAuthorizedActions.actionFor("sts", action), params, true);
    }

    private Response handleAssumeRoleWithWebIdentity(String iamAction, MultivaluedMap<String, String> params,
                                                     boolean byService) {
        Response integerMembers = validateIntegerMembers(params, "DurationSeconds", "MinimumSessionTokenSize");
        if (integerMembers != null) {
            return integerMembers;
        }
        Response validation = validateDeclaredConstraints("AssumeRoleWithWebIdentity", params);
        if (validation != null) {
            return validation;
        }
        Response policyArns = policyArnRefusal("AssumeRoleWithWebIdentity", params, arn -> true);
        if (policyArns != null) {
            return policyArns;
        }
        Response roleArnShape = validateIamRoleArn(getParam(params, "RoleArn"));
        if (roleArnShape != null) {
            return roleArnShape;
        }
        String roleArn = getParam(params, "RoleArn");
        String sessionName = getParam(params, "RoleSessionName");
        String providerId = getParam(params, "ProviderId");
        String webIdentityToken = getParam(params, "WebIdentityToken");
        int durationSeconds = getIntParam(params, "DurationSeconds", 3600);

        String roleName = AwsArnUtils.parse(roleArn).resourceId();
        String callerAccountId = regionResolver.getAccountId();
        String accountId = AwsArnUtils.accountOrDefault(roleArn, callerAccountId);

        WebIdentityOutcome outcome = verifyWebIdentityToken(iamAction, webIdentityToken, roleName, accountId,
                roleArn, sessionName, byService);
        if (outcome.denial() != null) {
            return outcome.denial();
        }
        VerifiedWebIdentity verified = outcome.verified();
        // A token Floci accepts unverified still names and limits its session as a verified one does.
        JsonNode unverifiedClaims = verified != null ? null
                : tokenVerifier.peekClaims(webIdentityToken).orElse(null);
        sessionName = verified != null ? verified.sessionName()
                : webIdentitySessionName(unverifiedClaims, sessionName);
        Integer claimedDuration = verified != null ? verified.sessionDuration()
                : webIdentitySessionDuration(unverifiedClaims);
        if (verified == null) {
            webIdentityRoleAuthorized(unverifiedClaims, roleArn);
        }
        IamRole role = outcome.role();
        if (role == null) {
            role = iamService.findRole(accountId, roleName).orElse(null);
            if (role == null || !IamService.roleArnMatches(roleArn, role)) {
                // A token read unverified names its issuer and subject in claims nothing has checked.
                logStsRefusal(tokenVerifier.peekIssuer(webIdentityToken).orElse("unknown"),
                        unverifiedClaims == null ? null
                                : claimValues(unverifiedClaims.path("sub")).stream().findFirst().orElse(null),
                        iamAction, "role", roleArn, unmatchedRole(role));
                return accessDenied(iamAction, roleArn);
            }
        }

        Response roleDurationError = validateMaxSessionDuration(durationSeconds, role);
        if (roleDurationError != null) {
            return roleDurationError;
        }

        // The token's tags are state its session has to carry, measured here because the
        // pre-dispatch check reads the members a request declares and this operation declares no
        // Tags member: what the token passed is known once it has been verified.
        Map<String, String> carriedTags = verified != null ? verified.principalTags() : Map.of();
        AssembledSession session = assembledSession("AssumeRoleWithWebIdentity", params, carriedTags);
        if (session.tooLarge()) {
            return session.refusal();
        }

        String accessKeyId = "ASIA" + randomId(16);
        String secretKey = randomSecret(40);
        String sessionToken = sessionToken(params);
        // "AWS STS uses the lower of the claim and the duration the request asks for".
        Instant expiration = clock.instant().plusSeconds(claimedDuration == null ? durationSeconds
                : Math.min(durationSeconds, claimedDuration));

        Response missingPolicy = policyArnRefusal("AssumeRoleWithWebIdentity", params,
                arn -> iamService.managedSessionPolicyExists(roleArn, arn));
        if (missingPolicy != null) {
            return missingPolicy;
        }
        String sessionRoleArn = canonicalRoleArn(role, accountId, roleName);
        String assumedRoleArn = assumedRoleArn(sessionRoleArn, accountId, roleName, sessionName);
        String assumedRoleId = assumedRoleId(role, sessionName);

        String provider = verified != null ? verified.issuer()
                : (providerId != null && !providerId.isBlank() ? providerId : "accounts.google.com");
        String audience = verified != null ? verified.audience() : STS_AUDIENCE;
        String subject = verified != null ? verified.subject() : "web-identity-subject";

        String sessionPolicy = getParam(params, "Policy");
        iamService.registerSession(
                accessKeyId, secretKey, sessionToken, sessionRoleArn, expiration, sessionPolicy, callerAccountId,
                sessionName, assumedRoleId);
        iamService.recordManagedSessionPolicies(accessKeyId, managedSessionPolicyArns(params));
        // The token's own claims, this operation declaring no Tags member: a session tag reaches it
        // "in the JSON Web Token (JWT) when you submit the AssumeRoleWithWebIdentity request", and
        // the keys to set as transitive arrive in the same namespace.
        iamService.recordSessionTags(accessKeyId, carriedTags,
                verified != null ? verified.transitiveTagKeys() : List.of());
        String sourceIdentity = verified != null ? verified.sourceIdentity() : null;
        recordSourceIdentity(accessKeyId, federatedSourceIdentity("sts:AssumeRoleWithWebIdentity").orElse(null),
                sourceIdentity);
        iamService.recordWebIdentityKeys(accessKeyId, verified != null ? verified.sessionKeys() : Map.of());
        iamService.recordWebIdentityProvider(accessKeyId,
                webIdentityProvider(verified, provider, sessionRoleArn, accountId));

        String result = new XmlBuilder()
                .raw(credentialsXml(accessKeyId, secretKey, sessionToken, expiration))
                .start("AssumedRoleUser")
                  .elem("Arn", assumedRoleArn)
                  .elem("AssumedRoleId", assumedRoleId)
                .end("AssumedRoleUser")
                .raw(sessionSizeXml("AssumeRoleWithWebIdentity", session))
                .elem("Provider", provider)
                .elem("Audience", audience)
                .elem("SubjectFromWebIdentityToken", subject)
                .elem(SOURCE_IDENTITY, sourceIdentity)
                .build();
        return Response.ok(AwsQueryResponse.envelope("AssumeRoleWithWebIdentity", AwsNamespaces.STS, result)).build();
    }

    /**
     * The identity provider a web identity session's requests are recorded with, in CloudTrail's
     * {@code webIdFederationData.federatedProvider}: "the principal name of the identity provider (for
     * example, www.amazon.com for Login with Amazon or accounts.google.com for Google)", which for a
     * role that trusts an IAM OIDC identity provider is that provider's ARN, as the CloudTrail
     * userIdentity reference's example of such a session records it and as its {@code identityProvider}
     * names one: "if the role trusts an IAM OIDC identity provider, this is the ARN of that provider.
     * Otherwise, this is the issuer name of the web identity federation provider." A token Floci could
     * not verify names the provider the response does.
     */
    private String webIdentityProvider(VerifiedWebIdentity verified, String provider, String roleArn,
                                       String accountId) {
        if (verified == null) {
            return provider;
        }
        String issuerName = stripScheme(verified.issuer());
        if (verified.ofIdentityPool()) {
            return issuerName;
        }
        String oidcProviderArn = AwsArnUtils.Arn.global(
                AwsArnUtils.partitionOrDefault(roleArn, regionResolver.getPartition()),
                "iam", accountId, "oidc-provider/" + issuerName).toString();
        return iamService.findOpenIDConnectProvider(accountId, oidcProviderArn).isPresent()
                ? oidcProviderArn : issuerName;
    }

    private Response validateIamRoleArn(String roleArn) {
        if (!AwsArnUtils.isArn(roleArn)) {
            return AwsQueryResponse.error("ValidationError", "RoleArn must be a valid IAM role ARN.",
                    AwsNamespaces.STS, 400);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(roleArn);
        boolean validRoleArn = arn.partition().matches(AwsArnUtils.PARTITION_REGEX)
                && "iam".equals(arn.service())
                && arn.region().isEmpty()
                && arn.accountId().matches("[0-9]{12}")
                && arn.resource().startsWith("role/")
                && arn.resource().length() > "role/".length();
        if (!validRoleArn) {
            return AwsQueryResponse.error("ValidationError", "RoleArn must be a valid IAM role ARN.",
                    AwsNamespaces.STS, 400);
        }
        return null;
    }

    /** The claims of a token Floci issued and verified, used to fill the response accurately. */
    private record VerifiedWebIdentity(String issuer, String subject, String audience,
                                       Map<String, String> principalTags,
                                       List<String> transitiveTagKeys, String sourceIdentity,
                                       String sessionName, Integer sessionDuration,
                                       Map<String, List<String>> sessionKeys, boolean ofIdentityPool) {}

    private record WebIdentityOutcome(VerifiedWebIdentity verified, IamRole role, Response denial) {

        static WebIdentityOutcome unverifiable() {
            return new WebIdentityOutcome(null, null, null);
        }
        static WebIdentityOutcome allow(VerifiedWebIdentity verified, IamRole role) {
            return new WebIdentityOutcome(verified, role, null);
        }

        static WebIdentityOutcome deny(Response denial) {
            return new WebIdentityOutcome(null, null, denial);
        }
    }

    /**
     * The token's claims as the condition keys the generated {@code iam-authorized-actions.json} reads them as, the IAM
     * User Guide's Default mapping, each named without the issuer's prefix: a key reads its claim, or the claim its row
     * names when that claim has no value ("If no value is set for azp, the aud condition key maps to the aud claim"),
     * and is absent where the token sets neither. The key reading the claims the token's audience is read from, in
     * their order ({@link IamAuthorizedActions.ClaimKey#readsAudience}), holds the one audience the token was accepted
     * for, whatever else the claim lists, as the Service Authorization Reference types the key String, where
     * "multivalued context keys ... use an ArrayOf prefix". Any other key holds its claim's value, or each value of an
     * array, whether or not the audience was read from that claim: {@code oaud} every audience the token's {@code aud}
     * lists, and {@code amr}, which the guide says "is multivalued", each of its values.
     */
    static Map<String, List<String>> claimKeys(JsonNode payload, IamAuthorizedActions.WebIdentityClaims mapping,
                                               String audience) {
        Map<String, List<String>> keys = new LinkedHashMap<>();
        for (IamAuthorizedActions.ClaimKey key : mapping.keys()) {
            String claim = payload.hasNonNull(key.claim()) || key.otherwise() == null ? key.claim() : key.otherwise();
            List<String> values = key.readsAudience(mapping.audience()) ? List.of(audience)
                    : claimValues(payload.path(claim));
            if (!values.isEmpty()) {
                keys.put(key.key(), values);
            }
        }
        return keys;
    }

    /** Those of the token's keys that its session's requests carry on, each under its full name. */
    private static Map<String, List<String>> sessionKeys(String issuerKeyPrefix,
                                                         IamAuthorizedActions.WebIdentityClaims mapping,
                                                         Map<String, List<String>> conditionClaims) {
        Map<String, List<String>> keys = new LinkedHashMap<>();
        mapping.keys().stream()
                .filter(key -> key.session() && conditionClaims.containsKey(key.key()))
                .forEach(key -> keys.put(issuerKeyPrefix + ":" + key.key(), conditionClaims.get(key.key())));
        return keys;
    }

    /** A claim's value, or each value of an array claim, as text; none for a claim missing, null or an object. */
    private static List<String> claimValues(JsonNode claim) {
        if (claim.isArray()) {
            return claim.valueStream().filter(value -> value.isValueNode() && !value.isNull())
                    .map(JsonNodes::asText).toList();
        }
        return claim.isValueNode() && !claim.isNull() ? List.of(JsonNodes.asText(claim)) : List.of();
    }

    /**
     * Inspects {@code token} and decides whether it may assume {@code roleArn} as the session
     * {@code sessionName}, which the trust policy reads as {@code sts:RoleSessionName}. The connection of the request
     * being served is not the call's where a service makes it ({@code byService}).
     */
    private WebIdentityOutcome verifyWebIdentityToken(String iamAction, String token, String roleName,
                                                      String roleAccountId, String roleArn, String sessionName,
                                                      boolean byService) {
        Optional<String> issuer = tokenVerifier.peekIssuer(token);
        if (issuer.isEmpty()) {
            return config.services().iam().enforcementEnabled()
                    ? WebIdentityOutcome.deny(AwsQueryResponse.error("InvalidIdentityToken",
                    "The web identity token does not identify a trusted issuer.", AwsNamespaces.STS, 400))
                    : WebIdentityOutcome.unverifiable();
        }
        Optional<IamRole> role = iamService.findRole(roleAccountId, roleName);
        String issuerKeyPrefix = stripScheme(issuer.get());
        // The provider is an IAM resource of the role's account, so it shares the role's partition.
        String oidcProviderArn = AwsArnUtils.Arn.global(
                AwsArnUtils.partitionOrDefault(role.map(IamRole::getArn).orElse(roleArn),
                        regionResolver.getPartition()),
                "iam", roleAccountId, "oidc-provider/" + issuerKeyPrefix).toString();
        // An identity pool's token is trusted as its issuer's name, which AWS provides, and is for that pool.
        // It is found by the audience, so a token claiming a pool Floci has is never taken unverified.
        Optional<IdentityPoolTokenKeys.PoolKey> poolKey = identityPoolKey(token, issuer.get());
        if (poolKey.isPresent() && poolKey.get().key() == null) {
            return WebIdentityOutcome.deny(AwsQueryResponse.error("InvalidIdentityToken",
                    "The web identity token signature is invalid", AwsNamespaces.STS, 400));
        }
        String federatedPrincipal = poolKey.isPresent() ? issuerKeyPrefix : oidcProviderArn;
        Optional<RSAPublicKey> key = poolKey.map(IdentityPoolTokenKeys.PoolKey::key)
                .or(() -> oidcIssuerKeys.findVerificationKey(issuer.get()));
        List<String> acceptedAudiences = List.of(poolKey.map(IdentityPoolTokenKeys.PoolKey::identityPoolId)
                .orElse(STS_AUDIENCE));
        // IAM stores a provider's URL without its scheme and accepts only https, so only an https
        // issuer names one.
        Optional<OpenIDConnectProvider> provider = key.isPresent() || !config.services().iam().enforcementEnabled()
                || !issuer.get().startsWith("https://")
                ? Optional.empty() : iamService.findOpenIDConnectProvider(roleAccountId, oidcProviderArn);
        if (provider.isPresent()) {
            key = FederatedLoginVerifier.publishedKey(tokenVerifier, registeredIssuerKeys, issuer.get(), token);
            if (key.isEmpty()) {
                return WebIdentityOutcome.deny(AwsQueryResponse.error("InvalidIdentityToken",
                        "Couldn't retrieve verification key from your identity provider, please reference "
                                + "AssumeRoleWithWebIdentity documentation for requirements",
                        AwsNamespaces.STS, 400));
            }
            acceptedAudiences = provider.get().getClientIdList();
        }
        if (key.isEmpty()) {
            return config.services().iam().enforcementEnabled()
                    ? WebIdentityOutcome.deny(AwsQueryResponse.error("InvalidIdentityToken",
                    "The web identity token issuer is not trusted.", AwsNamespaces.STS, 400))
                    : WebIdentityOutcome.unverifiable();
        }

        IamAuthorizedActions.WebIdentityClaims claimKeys = IamAuthorizedActions.webIdentityClaims();
        WebIdentityToken claims;
        try {
            claims = tokenVerifier.verify(token, key.get(), issuer.get(), acceptedAudiences, claimKeys.audience());
        } catch (WebIdentityTokenVerifier.ExpiredTokenException e) {
            LOG.debugv("Rejecting web identity token for role {0}: {1}", roleArn, e.getMessage());
            return WebIdentityOutcome.deny(AwsQueryResponse.error("ExpiredTokenException",
                    "The web identity token that was passed is expired or is not valid. Get a new "
                            + "identity token from the identity provider and then retry the request.",
                    AwsNamespaces.STS, 400));
        } catch (WebIdentityTokenVerifier.InvalidTokenException e) {
            LOG.debugv("Rejecting web identity token for role {0}: {1}", roleArn, e.getMessage());
            return WebIdentityOutcome.deny(AwsQueryResponse.error("InvalidIdentityToken",
                    e.getMessage(), AwsNamespaces.STS, 400));
        }

        // The token's claims name the session the trust policy reads as sts:RoleSessionName, limit it, and list the
        // roles it may assume, which sets the key the trust policy reads as sts:RoleAuthorizedByIdp: each is refused
        // here when the token gives it outside what it takes.
        sessionName = webIdentitySessionName(claims.claims(), sessionName);
        Integer sessionDuration = webIdentitySessionDuration(claims.claims());
        String roleAuthorizedByIdp = webIdentityRoleAuthorized(claims.claims(), roleArn);

        if (role.isEmpty() || !IamService.roleArnMatches(roleArn, role.get())) {
            logStsRefusal(federatedPrincipal, claims.subject(), iamAction, "role", roleArn,
                    unmatchedRole(role.orElse(null)));
            return WebIdentityOutcome.deny(accessDenied(iamAction, roleArn));
        }

        // The audience the token was accepted for, the response's Audience, read from the claim the generated table
        // names first among those the token sets: "AWS STS will use the value in the azp claim as the aud claim".
        // verify() already required it to be one of the accepted audiences.
        String audience = claims.audiences().stream().filter(acceptedAudiences::contains).findFirst()
                .orElse(STS_AUDIENCE);
        Map<String, List<String>> conditionClaims = claimKeys(claims.claims(), claimKeys, audience);

        // The source identity the token sets, which the generated table says it carries in a claim of its own:
        // "include source identity in the https://aws.amazon.com/source_identity namespace in the token". The trust
        // policy reads it as sts:SourceIdentity, beside the role's tags, and has to allow setting it: "trust policies
        // for all roles connected to an identity provider (IdP) must have the sts:SetSourceIdentity permission".
        IamAuthorizedActions.Companion sourceIdentityKey = federatedSourceIdentity("sts:AssumeRoleWithWebIdentity")
                .orElse(null);
        String sourceIdentity = sourceIdentityKey == null ? null
                : tokenSourceIdentity(claims.claims().path(sourceIdentityKey.claim()), sourceIdentityKey.claim());
        // The tags the token passes are request tags of the trust policy too, aws:RequestTag/<key> and aws:TagKeys,
        // as the Service Authorization Reference gives the action, and passing them needs the action the generated
        // table gives the token's tags: "trust policies for all roles connected to the identity provider (IdP)
        // passing tags must have the sts:TagSession permission".
        IamAuthorizedActions.Companion taggingKey = IamAuthorizedActions.sessionTags("sts:AssumeRoleWithWebIdentity")
                .orElse(null);
        Map<String, List<String>> requestKeys = federatedRequestKeys(iamAction, roleArn, roleAccountId);
        if (!byService) {
            putConnectionKeys(requestKeys, iamAction);
        }
        requestKeys.putAll(withRequestTags(withSourceIdentity(roleTagKeys(role.get()), sourceIdentityKey,
                sourceIdentity), claims.principalTags()));
        requestKeys.put(IamAuthorizedActions.webIdentitySession().role().key(), List.of(roleAuthorizedByIdp));
        if (sourceIdentity != null && !webIdentityTrustEvaluator.allowsCompanion(sourceIdentityKey.action(),
                role.get().getAssumeRolePolicyDocument(), federatedPrincipal, issuerKeyPrefix, conditionClaims,
                sessionName, requestKeys)) {
            return WebIdentityOutcome.deny(webIdentityTrustRefusal(federatedPrincipal, claims.subject(),
                    sourceIdentityKey.action(), roleArn));
        }
        if (!webIdentityTrustEvaluator.allows(role.get().getAssumeRolePolicyDocument(), federatedPrincipal,
                issuerKeyPrefix, conditionClaims, sessionName, requestKeys,
                poolKey.map(pool -> crossAccountPoolKeys(pool, roleAccountId, issuerKeyPrefix)).orElse(List.of()))) {
            return WebIdentityOutcome.deny(webIdentityTrustRefusal(federatedPrincipal, claims.subject(),
                    IamAuthorizedActions.actionFor("sts", "AssumeRoleWithWebIdentity"), roleArn));
        }
        if (!claims.principalTags().isEmpty() && taggingKey != null
                && !webIdentityTrustEvaluator.allowsCompanion(taggingKey.action(),
                        role.get().getAssumeRolePolicyDocument(), federatedPrincipal, issuerKeyPrefix, conditionClaims,
                        sessionName, requestKeys)) {
            return WebIdentityOutcome.deny(webIdentityTrustRefusal(federatedPrincipal, claims.subject(),
                    taggingKey.action(), roleArn));
        }

        return WebIdentityOutcome.allow(
                new VerifiedWebIdentity(claims.issuer(), claims.subject(), audience,
                        claims.principalTags(), claims.transitiveTagKeys(), sourceIdentity, sessionName,
                        sessionDuration, sessionKeys(issuerKeyPrefix, claimKeys, conditionClaims),
                        poolKey.isPresent()), role.get());
    }

    private Optional<IdentityPoolTokenKeys.PoolKey> identityPoolKey(String token, String issuer) {
        return tokenVerifier.peekClaims(token).stream()
                .flatMap(claims -> IamAuthorizedActions.webIdentityClaims().audience().stream().map(claims::path))
                .flatMap(claim -> claimValues(claim).stream())
                .flatMap(audience -> identityPoolKeys.findSigningKey(issuer, audience).stream())
                .findFirst();
    }

    /**
     * The condition keys a role has to evaluate one of to be assumed with the token of another account's pool: "If AWS
     * STS determines that the request is cross-account, it checks to see if the role trust policy has an aud condition.
     * The assume-role call fails if no such condition is present in the role trust policy." (Cognito Developer Guide,
     * IAM roles). None in the pool's own account, where "AWS STS doesn't enforce this restriction".
     */
    private static List<String> crossAccountPoolKeys(IdentityPoolTokenKeys.PoolKey pool, String roleAccountId,
                                                     String issuerKeyPrefix) {
        if (roleAccountId.equals(pool.accountId())) {
            return List.of();
        }
        return IamAuthorizedActions.sharedOidcProviderKeys(pool.listedIssuer()).stream()
                .map(key -> issuerKeyPrefix + key.substring(key.lastIndexOf(':'))).toList();
    }

    /**
     * The session a web identity request is named, as the AWS STS API reference gives it beside RoleSessionName:
     * "When the token carries that claim, its value names the session; otherwise the RoleSessionName parameter names
     * it. You must supply one or the other, and if you supply both they must match exactly, including letter case."
     * A claim outside the parameter's constraints, which it "must meet", is refused with the code the generated table
     * gives, and a request naming no session or two with the other. The reference gives no message for either, so the
     * messages are Floci's own.
     */
    private static String webIdentitySessionName(JsonNode tokenClaims, String requested) {
        IamAuthorizedActions.SessionNameClaim naming = IamAuthorizedActions.webIdentitySession().name();
        // A claim the token sets to null is one it carries, and no string.
        JsonNode claim = tokenClaims == null ? null : tokenClaims.get(naming.claim());
        String named = null;
        if (claim != null) {
            named = claim.isString() ? JsonNodes.asText(claim) : null;
            if (named == null || !StsRequestShapes.valueViolations("AssumeRoleWithWebIdentity", naming.member(),
                    named).isEmpty()) {
                throw new AwsException(naming.invalid(), "The token claim " + naming.claim()
                        + " must meet the length and character constraints of " + naming.member() + ".", 400);
            }
        }
        if (named == null && requested == null) {
            throw new AwsException(naming.refused(), "The request names no session: give " + naming.member()
                    + ", or a token carrying the " + naming.claim() + " claim.", 400);
        }
        if (named != null && requested != null && !named.equals(requested)) {
            throw new AwsException(naming.refused(), naming.member() + " must match the token claim "
                    + naming.claim() + " exactly.", 400);
        }
        return named != null ? named : requested;
    }

    /**
     * The seconds a web identity token limits its session to, as the AWS STS API reference gives it beside
     * DurationSeconds: "The session_duration claim must be a whole number of seconds from 900 seconds (15 minutes) to
     * 43200 seconds (12 hours), supplied either as a JSON number or as a numeric string", the bounds and the code a
     * claim outside them is refused with being the generated table's. Null where the token carries no such claim. The
     * reference gives no message for the refusal, so the message is Floci's own.
     */
    private static Integer webIdentitySessionDuration(JsonNode tokenClaims) {
        IamAuthorizedActions.SessionDurationClaim limiting = IamAuthorizedActions.webIdentitySession().duration();
        // A claim the token sets to null is one it carries, and no number.
        JsonNode claim = tokenClaims == null ? null : tokenClaims.get(limiting.claim());
        if (claim == null) {
            return null;
        }
        BigDecimal seconds = claim.isNumber() ? claim.decimalValue()
                : claim.isString() ? decimal(JsonNodes.asText(claim)) : null;
        if (seconds == null || seconds.stripTrailingZeros().scale() > 0
                || seconds.compareTo(BigDecimal.valueOf(limiting.least())) < 0
                || seconds.compareTo(BigDecimal.valueOf(limiting.most())) > 0) {
            throw new AwsException(limiting.invalid(), "The token claim " + limiting.claim()
                    + " must be a whole number of seconds from " + limiting.least() + " to " + limiting.most()
                    + ".", 400);
        }
        return seconds.intValueExact();
    }

    /**
     * The value of the key the roles claim sets, as the AWS STS API reference gives the claim beside RoleArn: "When the
     * token carries that claim, the claim's list of role ARNs must include the value of this parameter. Otherwise, AWS
     * STS returns InvalidIdentityToken". The claim is a JSON array of ARNs or a string of them separated by the
     * generated table's delimiter, as the IAM User Guide gives its two formats; the key is the table's
     * {@code authorized} value where the claim lists {@code roleArn}, and its {@code unclaimed} value where the token
     * carries no such claim. A claim in neither format lists no role. The reference gives no message for the refusal,
     * so the message is Floci's own.
     */
    private static String webIdentityRoleAuthorized(JsonNode tokenClaims, String roleArn) {
        IamAuthorizedActions.SessionRoleClaim authorizing = IamAuthorizedActions.webIdentitySession().role();
        JsonNode claim = tokenClaims == null ? null : tokenClaims.get(authorizing.claim());
        if (claim == null) {
            return authorizing.unclaimed();
        }
        List<String> roles = new ArrayList<>();
        if (claim.isString()) {
            roles.addAll(List.of(JsonNodes.asText(claim).split(Pattern.quote(authorizing.delimiter()), -1)));
        } else if (claim.isArray()) {
            claim.valueStream().filter(JsonNode::isString).forEach(arn -> roles.add(JsonNodes.asText(arn)));
        }
        if (!roles.contains(roleArn)) {
            throw new AwsException(authorizing.invalid(), "The token claim " + authorizing.claim() + " does not list "
                    + "the role " + roleArn + ".", 400);
        }
        return authorizing.authorized();
    }

    /** The number {@code text} spells, or null where it spells none. */
    private static BigDecimal decimal(String text) {
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The source identity a token's {@code claim} carries: none where the token has no such claim, its text where it
     * is a string, and refused with InvalidIdentityToken, in Floci's own sentence, where it is anything else, a session
     * taking a single value.
     */
    private static String tokenSourceIdentity(JsonNode value, String claim) {
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new AwsException("InvalidIdentityToken", "The token claim " + claim
                    + " must be a string: a session takes a single source identity.", 400);
        }
        return federatedSourceIdentityValue(List.of(JsonNodes.asText(value)), "token claim " + claim);
    }

    /**
     * The tags of the role being assumed under the keys the generated table gives its type, as a trust policy reads
     * them on that role; empty for a role with none.
     */
    private static Map<String, List<String>> roleTagKeys(IamRole role) {
        Map<String, List<String>> keys = IamConditionContextResolver.resourceTagKeys(role.getArn(), role.getTags());
        return keys == null ? Map.of() : keys;
    }

    private static String assumedRoleId(IamRole role, String sessionName) {
        String roleId = (role != null && role.getRoleId() != null) ? role.getRoleId() : ("AROA" + randomId(16));
        return roleId + ":" + sessionName;
    }

    /**
     * A session on a role lives in the role's partition, whatever region AssumeRole is signed
     * for. Callers pass the stored role's ARN when the role exists, not the RoleArn the request
     * named, and register the session under the same ARN, so {@link IamService#resolveCallerArn}
     * always agrees with the ARN returned here.
     */
    private String assumedRoleArn(String roleArn, String accountId, String roleName, String sessionName) {
        return AwsArnUtils.Arn.global(AwsArnUtils.partitionOrDefault(roleArn, regionResolver.getPartition()),
                "sts", accountId, "assumed-role/" + roleName + "/" + sessionName).toString();
    }

    /** The refusal this operation answers, for the assume itself or for the tagging it also needs. */
    private static Response accessDenied(String action, String roleArn) {
        return AwsQueryResponse.error("AccessDenied", federatedRefusal(action, roleArn), AwsNamespaces.STS, 403);
    }

    /** The message a federated assume is refused {@code action} on {@code roleArn} with, naming no caller. */
    private static String federatedRefusal(String action, String roleArn) {
        return "Not authorized to perform " + action + " on resource: " + roleArn;
    }

    /**
     * Strips the URL scheme from an issuer. IAM renders an OIDC provider ARN and its condition keys
     * from the host-and-path form ({@code oidc.eks.<region>.amazonaws.com/id/<id>}), not the full URL.
     */
    private static String stripScheme(String issuer) {
        int schemeEnd = issuer.indexOf("://");
        return schemeEnd < 0 ? issuer : issuer.substring(schemeEnd + 3);
    }

    private Response handleAssumeRoleWithSAML(String iamAction, MultivaluedMap<String, String> params) {
        Response integerMembers = validateIntegerMembers(params, "DurationSeconds", "MinimumSessionTokenSize");
        if (integerMembers != null) {
            return integerMembers;
        }
        Response validation = validateDeclaredConstraints("AssumeRoleWithSAML", params);
        if (validation != null) {
            return validation;
        }
        Response policyArns = policyArnRefusal("AssumeRoleWithSAML", params, arn -> true);
        if (policyArns != null) {
            return policyArns;
        }
        String roleArn = getParam(params, "RoleArn");
        String principalArn = getParam(params, "PrincipalArn");
        int durationSeconds = getIntParam(params, "DurationSeconds", 3600);

        var provider = samlProviderService.find(principalArn).orElseThrow(() ->
                new AwsException("InvalidIdentityToken", "The SAML provider is not trusted.", 400));
        SAMLAssertionVerifier.Verified verified;
        try {
            verified = SAMLAssertionVerifier.verify(getParam(params, "SAMLAssertion"), provider, clock.instant());
        } catch (SAMLAssertionVerifier.InvalidAssertionException e) {
            throw new AwsException("InvalidIdentityToken", e.awsMessage(), 400);
        }
        boolean rolePair = verified.roles().stream().anyMatch(pair ->
                roleArn.equals(pair.roleArn()) && principalArn.equals(pair.principalArn()));
        if (!rolePair) {
            throw new AwsException("InvalidIdentityToken",
                    "The SAML assertion does not contain the requested role and principal.", 400);
        }

        String callerAccountId = regionResolver.getAccountId();
        String accountId = AwsArnUtils.accountOrDefault(roleArn, callerAccountId);
        String roleName = roleArn.contains("/") ? roleArn.substring(roleArn.lastIndexOf('/') + 1) : "UnknownRole";
        IamRole role = iamService.findRole(accountId, roleName).orElse(null);
        if (role == null) {
            logStsRefusal(principalArn, verified.subject(), iamAction, "role", roleArn, unmatchedRole(role));
            throw new AwsException("AccessDenied", federatedRefusal(iamAction, roleArn), 403);
        }
        // "AssumeRoleWithSAML will not work on AWS IAM Identity Center managed roles", whatever their trust policy
        // says: only Identity Center gives their sessions, to the users assigned the permission set.
        if (roleName.startsWith(RoleTrustPolicies.identityCenterRolePrefix())) {
            logStsRefusal(principalArn, verified.subject(), iamAction, "role", roleArn,
                    "which IAM Identity Center manages");
            throw new AwsException("AccessDenied", federatedRefusal(iamAction, roleArn), 403);
        }
        Map<String, List<String>> assertionClaims = Map.of(
                "aud", List.of(verified.recipient()),
                "iss", List.of(verified.issuer()),
                "sub", List.of(verified.subject()),
                "namequalifier", List.of(verified.nameQualifier()));
        // The source identity the assertion sets, which the generated table says it carries in an attribute of its
        // own: "to set a SAML attribute for source identity, include the Attribute element with the Name attribute
        // set to https://aws.amazon.com/SAML/Attributes/SourceIdentity". The trust policy reads it as
        // sts:SourceIdentity, beside the role's tags, and has to allow setting it: "trust policies for all roles
        // connected to an identity provider (IdP) must have the sts:SetSourceIdentity permission".
        IamAuthorizedActions.Companion sourceIdentityKey = federatedSourceIdentity("sts:AssumeRoleWithSAML")
                .orElse(null);
        String sourceIdentity = sourceIdentityKey == null ? null : federatedSourceIdentityValue(
                verified.attributes().getOrDefault(sourceIdentityKey.attribute(), List.of()),
                "SAML attribute " + sourceIdentityKey.attribute());
        // The tags the assertion passes are request tags of the trust policy too, aws:RequestTag/<key> and
        // aws:TagKeys, as the Service Authorization Reference gives the action and the IAM user guide's SAML ABAC
        // tutorial's trust policy reads them, and passing them needs the action the generated table gives the
        // assertion's tags: "trust policies for all roles connected to the identity provider (IdP) passing tags must
        // have the sts:TagSession permission".
        IamAuthorizedActions.Companion taggingKey = IamAuthorizedActions.sessionTags("sts:AssumeRoleWithSAML")
                .orElse(null);
        Map<String, List<String>> requestKeys = federatedRequestKeys(iamAction, roleArn, accountId);
        putConnectionKeys(requestKeys, iamAction);
        requestKeys.putAll(withRequestTags(withSourceIdentity(roleTagKeys(role), sourceIdentityKey, sourceIdentity),
                verified.principalTags()));
        if (sourceIdentity != null && !samlTrustEvaluator.allowsCompanion(sourceIdentityKey.action(),
                role.getAssumeRolePolicyDocument(), principalArn, assertionClaims, verified.roleSessionName(),
                requestKeys)) {
            throw samlTrustRefusal(principalArn, verified.subject(), sourceIdentityKey.action(), roleArn);
        }
        if (!samlTrustEvaluator.allows(role.getAssumeRolePolicyDocument(), principalArn, assertionClaims,
                verified.roleSessionName(), requestKeys)) {
            throw samlTrustRefusal(principalArn, verified.subject(),
                    IamAuthorizedActions.actionFor("sts", "AssumeRoleWithSAML"), roleArn);
        }
        if (!verified.principalTags().isEmpty() && taggingKey != null
                && !samlTrustEvaluator.allowsCompanion(taggingKey.action(), role.getAssumeRolePolicyDocument(),
                        principalArn, assertionClaims, verified.roleSessionName(), requestKeys)) {
            throw samlTrustRefusal(principalArn, verified.subject(), taggingKey.action(), roleArn);
        }

        Response roleDurationError = validateMaxSessionDuration(durationSeconds, role);
        if (roleDurationError != null) {
            return roleDurationError;
        }

        String sessionName = verified.roleSessionName();
        // AWS refuses an assertion without the attribute; Floci has always accepted one, naming the
        // session after its subject, and keeps doing so.
        if (sessionName == null) {
            sessionName = verified.subject().replaceAll("[^A-Za-z0-9+=,.@_-]", "_");
            if (sessionName.length() > 64) {
                sessionName = sessionName.substring(0, 64);
            }
        }
        // The assertion's tags are state the token has to carry, and they are known only here:
        // the pre-dispatch check reads the members a request declares, and this operation declares
        // no Tags member, so what the assertion passed is measured once it has been verified.
        AssembledSession session = assembledSession("AssumeRoleWithSAML", params, verified.principalTags());
        if (session.tooLarge()) {
            return session.refusal();
        }
        Response missingPolicy = policyArnRefusal("AssumeRoleWithSAML", params,
                arn -> iamService.managedSessionPolicyExists(getParam(params, "RoleArn"), arn));
        if (missingPolicy != null) {
            return missingPolicy;
        }

        Instant requestedExpiration = clock.instant().plusSeconds(durationSeconds);
        Instant expiration = verified.expiration().isBefore(requestedExpiration) ? verified.expiration() : requestedExpiration;
        String accessKeyId = "ASIA" + randomId(16);
        String secretKey = randomSecret(40);
        String sessionToken = sessionToken(params);
        String sessionRoleArn = canonicalRoleArn(role, accountId, roleName);
        String assumedRoleArn = assumedRoleArn(sessionRoleArn, accountId, roleName, sessionName);
        String assumedRoleId = assumedRoleId(role, sessionName);

        iamService.registerSession(accessKeyId, secretKey, sessionToken, sessionRoleArn, expiration,
                getParam(params, "Policy"), callerAccountId, sessionName, assumedRoleId);
        iamService.recordManagedSessionPolicies(accessKeyId, managedSessionPolicyArns(params));
        // The assertion's own attributes, this operation declaring no Tags member either, the
        // keys to set as transitive arriving as an attribute of their own beside the tags.
        iamService.recordSessionTags(accessKeyId, verified.principalTags(),
                verified.transitiveTagKeys());
        recordSourceIdentity(accessKeyId, sourceIdentityKey, sourceIdentity);
        String result = new XmlBuilder()
                .raw(credentialsXml(accessKeyId, secretKey, sessionToken, expiration))
                .start("AssumedRoleUser").elem("Arn", assumedRoleArn).elem("AssumedRoleId", assumedRoleId).end("AssumedRoleUser")
                .raw(sessionSizeXml("AssumeRoleWithSAML", session)).elem("Issuer", verified.issuer())
                .elem("Audience", "urn:amazon:webservices")
                .elem("NameQualifier", verified.nameQualifier()).elem("SubjectType", verified.subjectType()).elem("Subject", verified.subject())
                .elem(SOURCE_IDENTITY, sourceIdentity).build();
        return Response.ok(AwsQueryResponse.envelope("AssumeRoleWithSAML", AwsNamespaces.STS, result)).build();
    }

    /** The access key that signed this request, in the header or presigned in the query. */
    private String callerAccessKeyId() {
        String authorization = headers == null ? null : headers.getHeaderString("Authorization");
        String auth = IamEnforcementFilter.requestAuthorization(
                authorization == null || authorization.isBlank() ? null : authorization,
                uriInfo == null ? null : ResteasyRequests.queryParameters(uriInfo));
        return auth == null ? null : accountResolver.extractAccessKeyId(auth);
    }

    /** The refusal of a session credential calling {@code action}, which only a long-term key may, logged. */
    private Response sessionCredentialRefusal(String action, String message) {
        logStsRefusal(callerArn(), null, action, null, null, "which a session credential cannot call");
        return AwsQueryResponse.error("AccessDenied", message, AwsNamespaces.STS, 403);
    }

    private int longTermTokenDuration(MultivaluedMap<String, String> params) {
        int requested = getIntParam(params, "DurationSeconds", 43200);
        // Session registration treats an unheld long-term key as Floci's account-root credential.
        return iamService.isKnownAccessKey(callerAccessKeyId()) ? requested : Math.min(requested, 3600);
    }

    private Response handleGetFederationToken(String iamAction, MultivaluedMap<String, String> params) {
        if (IamService.isTemporaryAccessKey(callerAccessKeyId())) {
            return sessionCredentialRefusal(iamAction, IamService.sessionCredentialRefusal("GetFederationToken"));
        }
        Response integerMembers = validateIntegerMembers(params, "DurationSeconds", "MinimumSessionTokenSize");
        if (integerMembers != null) {
            return integerMembers;
        }
        Response validation = validateDeclaredConstraints("GetFederationToken", params);
        if (validation != null) {
            return validation;
        }
        Response policyArns = policyArnRefusal("GetFederationToken", params, arn -> true);
        if (policyArns != null) {
            return policyArns;
        }
        String name = getParam(params, "Name");
        int durationSeconds = longTermTokenDuration(params);
        Response missingPolicy = policyArnRefusal("GetFederationToken", params,
                arn -> iamService.managedSessionPolicyExists(null, arn));
        if (missingPolicy != null) {
            return missingPolicy;
        }

        String accessKeyId = "ASIA" + randomId(16);
        String secretKey = randomSecret(40);
        String sessionToken = sessionToken(params);
        Instant expiration = clock.instant().plusSeconds(durationSeconds);
        String accountId = regionResolver.getAccountId();
        String federatedUserId = accountId + ":" + name;
        String federatedUserArn = regionResolver.buildGlobalArn("sts", accountId, "federated-user/" + name);

        String sessionPolicy = getParam(params, "Policy");
        // The session is scoped by its session policy within the permissions of the caller that
        // minted it, so the caller is recorded with it.
        iamService.registerIssuedSession(accessKeyId, secretKey, sessionToken, federatedUserArn, expiration,
                sessionPolicy, accountId, callerAccessKeyId());
        iamService.recordManagedSessionPolicies(accessKeyId, managedSessionPolicyArns(params));
        // None of them is transitive: this operation declares no TransitiveTagKeys member, and the
        // guide says why, that "you can't set session tags as transitive when you use
        // GetFederationToken, because you can't use the temporary credentials" it returns to
        // assume a role.
        iamService.recordSessionTags(accessKeyId, requestTags(params), List.of());

        String result = new XmlBuilder()
                .raw(credentialsXml(accessKeyId, secretKey, sessionToken, expiration))
                .start("FederatedUser")
                  .elem("FederatedUserId", federatedUserId)
                  .elem("Arn", federatedUserArn)
                .end("FederatedUser")
                .raw(sessionSizeXml("GetFederationToken", params))
                .build();
        return Response.ok(AwsQueryResponse.envelope("GetFederationToken", AwsNamespaces.STS, result)).build();
    }

    /**
     * Exchanges a trade-in token for credentials in the customer's account.
     *
     * <p>The credentials expire at the moment the customer released the token plus the request's
     * {@code SessionDuration}, not at redemption: "the delegation period starts when customer
     * releases the exchange token, not when the product provider redeems it", and "all credentials
     * obtained from the same exchange token expire at the same time". A token can therefore be
     * exchanged repeatedly, each exchange yielding a shorter session than the one before.
     *
     * <p>{@code AssumedPrincipal} is the request's approver rather than its owner. Accepting a
     * request "records the details and the state of the identity that called this API", and "this
     * is the identity that gets mapped to the delegated credential", which the user guide says the
     * same way: the provider obtains the "approver's temporary credentials". The two differ in the
     * case {@code OnlySendByOwner} is for, where the owner could not approve and forwarded the
     * request on. {@code PackedPolicySize} is left out: the model deprecates it and states it is
     * not populated for this operation, which declares neither of the two members that replace it
     * either.
     */
    private Response handleGetDelegatedAccessToken(MultivaluedMap<String, String> params) {
        Response validation = validateDeclaredConstraints("GetDelegatedAccessToken", params);
        if (validation != null) {
            return validation;
        }
        DelegationRequestService.Redeemed redeemed = delegationRequestService.redeem(
                regionResolver.getAccountId(), getParam(params, "TradeInToken"));
        DelegationRequest request = redeemed.request();

        String accessKeyId = "ASIA" + randomId(16);
        String secretKey = randomSecret(40);
        // The operation models no size to ask for, so the token is the length this mints.
        String sessionToken = randomSecret(SESSION_TOKEN_LENGTH);
        // The session acts in the customer's account as the identity that approved the request,
        // bounded by the rendered permission policy wherever the request carries one and by that
        // identity's own permissions either way. The account is the owner's: a request is visible
        // only from the account that claimed it, so the approver is an identity there too. It is
        // registered as a delegated session rather than an issued one, the approver being whatever
        // accepted the request: a role ARN slot is read by name, so an approver named like a role
        // would act with that role's permissions. No issuing key is recorded, the permissions
        // coming from the customer's side of the delegation rather than from the partner key that
        // redeemed the token.
        iamService.registerDelegatedSession(accessKeyId, secretKey, sessionToken, request.getApproverId(),
                redeemed.credentialExpiry(), request.getPermissionPolicy(),
                request.getOwnerAccountId(), request.getRolePermissionRestrictionArns());

        String result = new XmlBuilder()
                .raw(credentialsXml(accessKeyId, secretKey, sessionToken, redeemed.credentialExpiry()))
                .elem("AssumedPrincipal", request.getApproverId())
                .build();
        return Response.ok(AwsQueryResponse.envelope("GetDelegatedAccessToken",
                AwsNamespaces.STS, result)).build();
    }

    /**
     * A privileged session on a member account: "Returns a set of short term credentials you can
     * use to perform privileged tasks on a member account in your organization." The session acts
     * as that account's root user, scoped by the task policy the request names, which is what the
     * guide means by "you must define TaskPolicyArn to scope the session to the privileged action
     * to be performed during the session".
     *
     * <p>Four refusals, each from a published sentence and each {@code AccessDenied} 403 because
     * the operation models only {@code RegionDisabled} and {@code ExpiredToken}: the caller must
     * be the management account or a delegated administrator for IAM, must not be root ("You
     * cannot use root user credentials to call sts:AssumeRoot"), must have {@code RootSessions}
     * enabled for the organization, and the target must be a member account other than the
     * management account, privileged tasks being what the management account does to members. Both
     * credentials this emulator reads as the account root are refused, so the caller is an IAM
     * user or role of that account. The
     * task policy is held to the five AWS publishes for it, by the {@code /root-task/} path of an
     * AWS managed policy rather than by a list of names, and anything else is a
     * {@code ValidationError}: no source gives a code for that one, so it is the shape every other
     * member violation answers here.
     *
     * <p>The global endpoint is refused when the request arrives on it, "The global endpoint is
     * not supported for AssumeRoot. You must send this request to a Regional AWS STS endpoint." A
     * request to a local host carries no such name, so there is nothing to refuse there.
     */
    private Response handleAssumeRoot(String iamAction, MultivaluedMap<String, String> params) {
        if (arrivedOnTheGlobalEndpoint()) {
            return AwsQueryResponse.error("ValidationError", "The global endpoint is not supported for"
                    + " AssumeRoot. You must send this request to a Regional AWS STS endpoint.",
                    AwsNamespaces.STS, 400);
        }
        Response integerMembers = validateIntegerMembers(params, "DurationSeconds", "MinimumSessionTokenSize");
        if (integerMembers != null) {
            return integerMembers;
        }
        Response validation = validateDeclaredConstraints("AssumeRoot", params);
        if (validation != null) {
            return validation;
        }
        String targetPrincipal = getParam(params, "TargetPrincipal");
        String callerAccountId = regionResolver.getAccountId();
        if (rootCredentials(callerAccountId)) {
            return assumeRootRefusal(iamAction, targetPrincipal, "Root user credentials cannot call sts:AssumeRoot."
                    + " Call it as an IAM user or role with the sts:AssumeRoot permission.");
        }
        RootAccessOrganization.Membership organization;
        try {
            organization = centralRootAccess.privilegedSessionOrganization(callerAccountId);
        } catch (AwsException e) {
            if ("AccessDenied".equals(e.getErrorCode())) {
                logAssumeRootRefusal(iamAction, targetPrincipal, e.getMessage());
            }
            throw e;
        }
        String targetAccountId = accountOf(targetPrincipal);
        if (targetAccountId == null || !organization.memberAccountIds().contains(targetAccountId)
                || organization.isManagementAccount(targetAccountId)) {
            return assumeRootRefusal(iamAction, targetPrincipal, "User: " + callerAccountId + " is not authorized to"
                    + " perform: sts:AssumeRoot on " + targetPrincipal + " because it is not a member account"
                    + " of the organization.");
        }
        String taskPolicyArn = getParam(params, "TaskPolicyArn.arn");
        if (!namesARootTaskPolicy(taskPolicyArn)) {
            return AwsQueryResponse.error("ValidationError", "The task policy "
                    + taskPolicyArn + " cannot scope a privileged session. Use one of the AWS managed"
                    + " policies under " + ROOT_TASK_POLICY_PATH + ".", AwsNamespaces.STS, 400);
        }
        IamPolicy taskPolicy = iamService.getPolicy(taskPolicyArn);

        int durationSeconds = getIntParam(params, "DurationSeconds", MAX_ROOT_SESSION_SECONDS);
        Instant expiration = clock.instant().plusSeconds(durationSeconds);
        String accessKeyId = "ASIA" + randomId(16);
        String secretKey = randomSecret(40);
        String sessionToken = sessionToken(params);
        // The session is the member account's root user, bounded by the task policy. The origin is
        // the member account too: the privileged task is performed there, not where it was asked for.
        iamService.registerSession(accessKeyId, secretKey, sessionToken,
                regionResolver.buildGlobalArn("iam", targetAccountId, "root"), expiration,
                taskPolicy.getVersions().get(taskPolicy.getDefaultVersionId()).getDocument(),
                targetAccountId);
        LOG.debugv("Privileged session for {0} opened by {1} under {2}", targetAccountId, callerAccountId,
                taskPolicy.getArn());

        String result = new XmlBuilder()
                .raw(credentialsXml(accessKeyId, secretKey, sessionToken, expiration))
                .raw(sessionSizeXml("AssumeRoot", params))
                .build();
        return Response.ok(AwsQueryResponse.envelope("AssumeRoot", AwsNamespaces.STS, result)).build();
    }

    /**
     * True when the ARN names one of the AWS managed policies a privileged session may be scoped
     * by. The member's own documentation is the list: "You must use one of following Amazon Web
     * Services managed policies to scope root session actions", naming the five that sit under
     * {@code /root-task/}. Whose policy it is counts as much as the path: a customer-managed
     * policy at the same path is the caller's own document, and installing one would leave the
     * session bounded by whatever that document says rather than by a privileged task.
     */
    private static boolean namesARootTaskPolicy(String arn) {
        if (!AwsManagedPolicies.isManagedPolicyArn(arn) || !AwsArnUtils.isArn(arn)) {
            return false;
        }
        return AwsArnUtils.parse(arn).resource().startsWith("policy" + ROOT_TASK_POLICY_PATH);
    }

    /** The account a {@code TargetPrincipal} names, whether it is an account id or a principal ARN. */
    private static String accountOf(String targetPrincipal) {
        if (targetPrincipal.matches("\\d{12}")) {
            return targetPrincipal;
        }
        return AwsArnUtils.isArn(targetPrincipal) ? AwsArnUtils.parse(targetPrincipal).accountId() : null;
    }

    /**
     * Whether the caller signs with root user credentials: "You cannot use root user credentials to
     * call sts:AssumeRoot." Two credentials are the account root here and neither may open a session.
     * One resolves to a root ARN, which is how a privileged session opening another is caught. The
     * other is the bare 12-digit account-id key, which {@code IamEnforcementFilter} reads as "floci's
     * account-root principal, never an IAM user's key": it resolves to no ARN at all, so the first
     * test cannot see it, and refusing it is what leaves the operation to an IAM user or role of the
     * management account, which is the caller AWS asks for.
     */
    private boolean rootCredentials(String callerAccountId) {
        String accessKeyId = callerAccessKeyId();
        boolean accountRootKey = accessKeyId != null && accessKeyId.equals(callerAccountId);
        return accountRootKey || AwsArnShapes.isAccountRoot(iamService.resolveCallerArn(accessKeyId).orElse(null));
    }

    /** AssumeRoot's refusal of the caller for {@code targetPrincipal}, with {@code message}, logged. */
    private Response assumeRootRefusal(String iamAction, String targetPrincipal, String message) {
        logAssumeRootRefusal(iamAction, targetPrincipal, message);
        return AwsQueryResponse.error("AccessDenied", message, AwsNamespaces.STS, 403);
    }

    /** Logs AssumeRoot's refusal of the caller for {@code targetPrincipal}: its message says why. */
    private void logAssumeRootRefusal(String iamAction, String targetPrincipal, String message) {
        logStsRefusal(callerArn(), null, iamAction, "target", targetPrincipal, message);
    }

    /** True when the request arrived on the partition's global STS host rather than a Regional one. */
    private boolean arrivedOnTheGlobalEndpoint() {
        String host = headers == null ? null : headers.getHeaderString(HttpHeaders.HOST);
        if (host == null || host.isBlank()) {
            return false;
        }
        String name = host.split(":", 2)[0];
        return name.equalsIgnoreCase("sts." + AwsRegions.dnsSuffixFor(regionResolver.getRegion()));
    }

    private Response handleDecodeAuthorizationMessage(MultivaluedMap<String, String> params) {
        Response validation = validateDeclaredConstraints("DecodeAuthorizationMessage", params);
        if (validation != null) {
            return validation;
        }
        String encodedMessage = getParam(params, "EncodedMessage");
        String result = new XmlBuilder().elem("DecodedMessage", encodedMessage).build();
        return Response.ok(AwsQueryResponse.envelope("DecodeAuthorizationMessage", AwsNamespaces.STS, result)).build();
    }

    private static Response validateMaxSessionDuration(int durationSeconds, IamRole role) {
        if (durationSeconds > role.getMaxSessionDuration()) {
            return AwsQueryResponse.error("ValidationError",
                    "The requested DurationSeconds exceeds the MaxSessionDuration set for this role.",
                    AwsNamespaces.STS, 400);
        }
        return null;
    }

    /**
     * The constraints the model declares for {@code action}, answered the way this handler answers
     * every other refusal: one {@code ValidationError} naming every violation it found, in the
     * order the model lists the members. A member the request names at all carries a value, so an
     * empty one breaks its minimum length where an absent one is the refusal that names it null,
     * and the member is named as a constraint message spells it, lower camel case with the
     * offending value quoted beside it.
     */
    private static Response validateDeclaredConstraints(String action,
                                                        MultivaluedMap<String, String> params) {
        return validateDeclaredConstraints(action, params, Map.of());
    }

    /** The same, with a constraint the reference documents where the model declares none. */
    private static Response validateDeclaredConstraints(String action,
                                                        MultivaluedMap<String, String> params,
                                                        Map<String, String> documented) {
        List<String> violations = StsRequestShapes.violations(action, params, documented);
        if (violations.isEmpty()) {
            return null;
        }
        return AwsQueryResponse.error("ValidationError", SmithyValidationErrors.message(violations),
                AwsNamespaces.STS, 400);
    }

    /**
     * The members the model declares as numbers, held to being numbers at all. Their ranges are
     * read from the model, which says nothing about a value that is no number: this package answers
     * one with {@code InvalidParameterValue}, which is what {@code DurationSeconds} answered before
     * any of it was read from the model, and a digit string of any width is a number whatever it
     * overflows.
     */
    private static Response validateIntegerMembers(MultivaluedMap<String, String> params,
                                                   String... names) {
        for (String name : names) {
            String value = params.getFirst(name);
            if (value != null && !QueryConstraintCheck.isInteger(value)) {
                return notANumber(name, value);
            }
        }
        return null;
    }

    /**
     * The refusal for a member the protocol cannot read as the number its shape declares, which is
     * {@code InvalidParameterValue} rather than a constraint violation: no range of the model's is
     * what such a value breaks.
     */
    private static Response notANumber(String name, String value) {
        return AwsQueryResponse.error("InvalidParameterValue", "Value " + value + " for parameter "
                + name + " is invalid. Reason: Must be an integer.", AwsNamespaces.STS, 400);
    }

    /**
     * {@code GetWebIdentityToken} answers "a signed JSON Web Token (JWT) that represents the
     * calling Amazon Web Services identity", signed by STS and verifiable "using the verification
     * keys published at the issuer's JWKS endpoint". The issuer is the one IAM mints for the
     * account when outbound web identity federation is enabled, so this reads the state that
     * switch keeps and refuses while it is off, with
     * {@code OutboundWebIdentityFederationDisabledException} rather than IAM's own
     * {@code FeatureDisabled}.
     *
     * <p>The declared constraints are read ahead of all of it, from the model rather than from a
     * check written here: {@code Audience} is 1 to 10 members of 1 to 1000 characters each and
     * required, {@code SigningAlgorithm} is a fixed length of 5 and required,
     * {@code DurationSeconds} is 60 to 3600 and defaults to 300, and {@code Tags} is at most 50
     * tags whose keys and values carry their own lengths and pattern. A member sent empty is a
     * member that is present, so it breaks its length rather than reading as absent. Every
     * violation is reported together, in the order the model lists the members, with the two
     * signing algorithms the reference names reported in that member's own place. A
     * {@code DurationSeconds} that is no number at all is this file's own
     * {@code InvalidParameterValue}, answered before the constraints: the model declares the range,
     * not what counts as a number.
     *
     * <p>Three things here are readings rather than published behaviour, and the docs say so. The
     * model publishes no enum for {@code SigningAlgorithm}, only the fixed length, so a five
     * character value that is neither {@code RS256} nor {@code ES384} is answered with the enum
     * violation this package renders for a value outside a documented set. The global endpoint is
     * refused because the Reference says "The GetWebIdentityToken API is not available on the STS
     * Global endpoint" without giving the refusal, so it borrows the wording AWS publishes for
     * {@code AssumeRoot}, and a request to a local host names no such endpoint and is not
     * refused. {@code JWTPayloadSizeExceededException} is modelled and nothing published says what
     * the maximum payload is, so no size is invented here to refuse.
     *
     * <p>A temporary credential with no live session behind it is refused as expired rather than
     * read as a caller that cannot be identified. {@link IamEnforcementFilter} answers
     * {@code ExpiredTokenException} for one and it never reaches here, but with enforcement off,
     * or in the window between that check and this one, the session lookup comes back empty and
     * the caller would fall to the account root ARN this file hands an unresolvable caller. A
     * token is not a request: its subject is signed and outlives the call, so a session already
     * gone does not get one that speaks for the account. An unknown long-term key keeps the
     * stand-in, which is what {@code GetCallerIdentity} answers it.
     */
    /**
     * The refusals the GetWebIdentityToken reference states for its two subject members, in its own
     * sentences: AWS's answer is a validation error, and no recording gives its text.
     */
    private static final String SCOPE_NEEDS_ORIGIN_IDENTITY = "You can specify Scope only when SubjectMode is"
            + " OriginIdentity and you request exactly one audience.";
    private static final String ORIGIN_IDENTITY_NEEDS_CONTEXT = "To use OriginIdentity, the trusted identity"
            + " propagation context of the calling session must contain the aws:OriginIdentity/Subject key and"
            + " either the aws:OriginIdentity/Issuer key or the aws:OriginIdentity/FederatedProviderArn key.";

    private Response handleGetWebIdentityToken(MultivaluedMap<String, String> params) {
        if (arrivedOnTheGlobalEndpoint()) {
            return AwsQueryResponse.error("ValidationError", "The global endpoint is not supported"
                    + " for GetWebIdentityToken. You must send this request to a Regional AWS STS"
                    + " endpoint.", AwsNamespaces.STS, 400);
        }
        Response integerMembers = validateIntegerMembers(params, "DurationSeconds");
        if (integerMembers != null) {
            return integerMembers;
        }
        Response validation = validateDeclaredConstraints("GetWebIdentityToken", params,
                documentedAlgorithms(params));
        if (validation != null) {
            return validation;
        }
        boolean originIdentity = "OriginIdentity".equals(params.getFirst("SubjectMode"));
        if (params.getFirst("Scope") != null && (!originIdentity || audiences(params).size() != 1)) {
            return AwsQueryResponse.error("ValidationError", SCOPE_NEEDS_ORIGIN_IDENTITY, AwsNamespaces.STS, 400);
        }

        String accessKeyId = callerAccessKeyId();
        Optional<Instant> sessionEnds = accessKeyId == null
                ? Optional.empty()
                : iamService.findSessionExpiration(accessKeyId);
        if (sessionEnds.isEmpty() && IamService.isTemporaryAccessKey(accessKeyId)) {
            return AwsQueryResponse.error("ExpiredTokenException",
                    IamEnforcementFilter.EXPIRED_TOKEN, AwsNamespaces.STS, 403);
        }
        if (originIdentity) {
            // The mode reads the aws:OriginIdentity/Subject key of the calling session's trusted identity
            // propagation context, and no session Floci hands out carries one.
            return AwsQueryResponse.error("ValidationError", ORIGIN_IDENTITY_NEEDS_CONTEXT, AwsNamespaces.STS, 400);
        }

        Optional<OutboundWebIdentityFederation> federation =
                iamService.findEnabledOutboundWebIdentityFederation();
        if (federation.isEmpty()) {
            // AWS's own fixed text for this refusal, which the model cannot supply: it states
            // this error's code and its status and not its message, so a wording taken from the
            // shape describes the error instead of answering with it. The IAM page carries the
            // recording this sentence comes from.
            return AwsQueryResponse.error("OutboundWebIdentityFederationDisabledException",
                    "OutboundWebIdentityFederation is disabled.", AwsNamespaces.STS, 403);
        }
        Instant issuedAt = clock.instant();
        Instant expiration = issuedAt.plusSeconds(
                getIntParam(params, "DurationSeconds", DEFAULT_TOKEN_SECONDS));
        if (sessionEnds.filter(expiration::isAfter).isPresent()) {
            return AwsQueryResponse.error("SessionDurationEscalationException",
                    "The requested token duration would extend the session beyond its original"
                            + " expiration time. You cannot use this operation to extend the"
                            + " lifetime of a session beyond what was granted when the session was"
                            + " originally created.", AwsNamespaces.STS, 403);
        }
        // "For a role session, this is the ARN of the role": the principal's ARN, path included,
        // rather than the assumed-role session ARN
        String subject = iamService.resolvePrincipalArn(accessKeyId).orElseGet(() ->
                regionResolver.buildGlobalArn("iam", regionResolver.getAccountId(), "root"));
        String token = tokenIssuer.mint(
                WebIdentityTokenIssuer.Algorithm.valueOf(params.getFirst("SigningAlgorithm")),
                federation.get().getIssuerIdentifier(), subject, audiences(params),
                new WebIdentityTokenIssuer.CustomClaims(regionResolver.getAccountId(),
                        regionResolver.getRegion(), requestTags(params)),
                issuedAt, expiration);
        LOG.debugv("Issued a web identity token for {0} expiring at {1}", subject, expiration);
        String result = new XmlBuilder()
                .elem("WebIdentityToken", token)
                .elem("Expiration", isoDate(expiration))
                .build();
        return Response.ok(
                AwsQueryResponse.envelope("GetWebIdentityToken", AwsNamespaces.STS, result)).build();
    }

    /**
     * The audiences the request carries, in the order their indexes read, each as it was sent: the
     * model holds every one of them to a minimum length of 1, so by here none is absent.
     */
    private static List<String> audiences(MultivaluedMap<String, String> params) {
        return AwsQueryLists.members(params, "Audience", null).stream()
                .map(member -> Objects.requireNonNullElse(params.getFirst(member.prefix()), ""))
                .toList();
    }

    /**
     * The refusal of the managed session policies {@code operation}'s request names, where AWS's evaluation suite
     * records STS refusing such a request ({@link StsPolicyArnAnswers}); null where it records none. Whether a policy
     * exists is answered by {@code exists}: each handler asks it of every ARN, "it does", before anything else it
     * reads, so only the number and the form of the ARNs are refused there, and asks again of the policies the session
     * is to have once the caller may have it, so a caller the role does not trust learns nothing of its account's
     * policies. Where the suite records it, it records neither order apart.
     */
    private Response policyArnRefusal(String operation, MultivaluedMap<String, String> params,
                                      Predicate<String> exists) {
        OptionalInt limit = StsRequestShapes.policyArnLimit(operation);
        if (limit.isEmpty()) {
            return null;
        }
        return StsPolicyArnAnswers.refusal(operation, managedSessionPolicyArns(params), limit.getAsInt(),
                        exists)
                .map(refusal -> AwsQueryResponse.error(refusal.code(), refusal.message(), AwsNamespaces.STS,
                        refusal.status()))
                .orElse(null);
    }

    /** The ARNs of the managed session policies the request names, whether or not a policy has them. */
    private static List<String> managedSessionPolicyArns(MultivaluedMap<String, String> params) {
        return memberValues(params, "PolicyArns", ".arn");
    }

    /** What each member of {@code list} gives under {@code field}, "" for the member itself, in their order. */
    private static List<String> memberValues(MultivaluedMap<String, String> params, String list, String field) {
        return AwsQueryLists.members(params, list, null).stream()
                .map(member -> params.getFirst(member.prefix() + field))
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * The tags the request's own {@code Tags} member carries, the last value winning for a key
     * sent twice, which is how a Query map's duplicate key resolves elsewhere in this package.
     * {@code Tag} declares both its fields required, so a member reaching here carries them. They
     * are a session's tags where the operation mints one, and a minted token's claims where it
     * mints a token.
     */
    private static Map<String, String> requestTags(MultivaluedMap<String, String> params) {
        Map<String, String> claims = new LinkedHashMap<>();
        for (AwsQueryLists.IndexedMember tag : AwsQueryLists.members(params, "Tags", null)) {
            String key = params.getFirst(tag.prefix() + ".Key");
            String value = params.getFirst(tag.prefix() + ".Value");
            if (key != null && value != null) {
                claims.put(key, value);
            }
        }
        return claims;
    }

    /**
     * The keys the request's own {@code TransitiveTagKeys} member names, in the order their
     * indexes read, each as it was sent: the model holds every one of them to a minimum length of
     * 1, so by here none is absent, and holds the list to 50 members of 128 characters apiece.
     *
     * <p>A key naming no tag of this request selects nothing, there being no tag of that key for a
     * later session to inherit, and nothing published says AWS refuses it.
     */
    private static List<String> transitiveTagKeys(MultivaluedMap<String, String> params) {
        return memberValues(params, "TransitiveTagKeys", "");
    }

    /**
     * The transitive session tags the caller passes down to the session this request mints: "if
     * you used temporary credentials to perform this operation, the new session inherits any
     * transitive session tags from the calling session". A long-term key carries none, and neither
     * does a session that set none transitive, which is AWS's default.
     *
     * <p>Only the operation that declares {@code TransitiveTagKeys} chains them, which is the
     * generated request shapes answering which one that is rather than this naming it: the rule is
     * published on that operation's own {@code Tags} member, and the other operation taking a
     * {@code Tags} member mints a session that "can't" be used to assume a role at all.
     */
    private Map<String, String> inheritedTransitiveTags(String action) {
        if (!StsRequestShapes.hasMember(action, "TransitiveTagKeys")) {
            return Map.of();
        }
        return iamService.callerTransitiveSessionTags(callerAccessKeyId());
    }

    /**
     * The refusal for a session tag whose key the calling session already passes down: "if you
     * pass a session tag with the same key as an inherited tag, the operation fails". The key is
     * matched without regard to case, as a tag key is everywhere else here, so a request passing
     * {@code department} cannot sidestep an inherited {@code Department} either.
     *
     * <p>That it fails is published; what AWS answers is not. The code is the one this operation
     * already gives the other rule that turns on the caller being a session, the chaining cap, and
     * the sentence is this package's own, naming the key as the request spelled it. Taking the
     * request's tag instead would have let a chain quietly drop a tag a policy turns on, which the
     * inheritance exists to carry.
     */
    private static Response refuseInheritedTagCollision(Map<String, String> inheritedTags,
                                                        MultivaluedMap<String, String> params) {
        if (inheritedTags.isEmpty()) {
            return null;
        }
        for (String key : requestTags(params).keySet()) {
            if (inheritedTags.keySet().stream().anyMatch(inherited -> inherited.equalsIgnoreCase(key))) {
                return AwsQueryResponse.error("ValidationError", "Session tag " + key
                        + " cannot be passed because the calling session carries it as a transitive"
                        + " tag.", AwsNamespaces.STS, 400);
            }
        }
        return null;
    }

    /**
     * {@code jwtAlgorithmType} publishes a fixed length of 5 and no enum, and the reference names
     * the two values that length is for, so the value set is documented where the length is
     * declared. It is read against a value the model's own length accepts, and reported in that
     * member's place rather than after the members the model lists below it.
     */
    private static Map<String, String> documentedAlgorithms(MultivaluedMap<String, String> params) {
        String algorithm = params.getFirst("SigningAlgorithm");
        if (algorithm == null || WebIdentityTokenIssuer.Algorithm.names().contains(algorithm)) {
            return Map.of();
        }
        return Map.of("SigningAlgorithm", SmithyValidationErrors.notInEnum(algorithm,
                "signingAlgorithm", WebIdentityTokenIssuer.Algorithm.names()));
    }

    private String credentialsXml(String accessKeyId, String secretKey, String sessionToken, Instant expiration) {
        return new XmlBuilder()
                .start("Credentials")
                  .elem("AccessKeyId", accessKeyId)
                  .elem("SecretAccessKey", secretKey)
                  .elem("SessionToken", sessionToken)
                  .elem("Expiration", isoDate(expiration))
                .end("Credentials")
                .build();
    }

    private String getParam(MultivaluedMap<String, String> params, String name) {
        return params.getFirst(name);
    }

    /**
     * The number as the check that let it through read it. {@link QueryConstraintCheck} takes a
     * Query number with the whitespace around it off, so a padded value satisfies its range, and
     * the read behind it has to take it off too: parsing the value as the request spelled it would
     * throw here and fall back to the default, handing out a session or a token of a length nothing
     * asked for. IAM reads its own `maxItems` the same way.
     */
    private int getIntParam(MultivaluedMap<String, String> params, String name, int defaultValue) {
        String value = params.getFirst(name);
        if (value == null) return defaultValue;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private String isoDate(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant.truncatedTo(ChronoUnit.MILLIS));
    }

    private static String randomId(int length) {
        StringBuilder sb = new StringBuilder(length);
        String upper = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        for (int i = 0; i < length; i++) {
            sb.append(upper.charAt(ThreadLocalRandom.current().nextInt(upper.length())));
        }
        return sb.toString();
    }

    /**
     * The session token for a request, the length {@link #sessionTokenLength} gives it. Every
     * operation that models the member answers it from here, so the floor is written once.
     */
    private String sessionToken(MultivaluedMap<String, String> params) {
        return randomSecret(sessionTokenLength(params));
    }

    /**
     * How long the token for a request will be: the length its {@code MinimumSessionTokenSize}
     * asks for, never under the 200 characters this emulator mints by default, which is what a
     * minimum asks for, and never over the limit a token is held to, so a value outside the 0 to
     * 4096 the model declares is answered by the shape rather than read as a size here.
     */
    private int sessionTokenLength(MultivaluedMap<String, String> params) {
        return Math.max(SESSION_TOKEN_LENGTH,
                Math.min(getIntParam(params, "MinimumSessionTokenSize", 0), SESSION_TOKEN_LIMIT));
    }

    private String randomSecret(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(CHARS.charAt(secureRandom.nextInt(CHARS.length())));
        }
        return sb.toString();
    }
}
