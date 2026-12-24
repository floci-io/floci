package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Role resolution and S3 authorization shared by {@code COPY}, {@code UNLOAD}, and Redshift
 * Spectrum: validates an {@code IAM_ROLE} ARN against the cluster and Redshift's trust policy,
 * mints a short-lived session, and evaluates the role's identity policy for one S3 action.
 *
 * <p>Extracted from {@link S3CopySimulator} so the Spectrum package shares one implementation.
 */
public final class RedshiftRoleAccess {

    private static final String SQLSTATE_INSUFFICIENT_PRIVILEGE = "42501";
    private static final String SQLSTATE_INTERNAL = "XX000";
    /** Amazon Redshift allows chaining up to 10 IAM roles in a single comma-separated {@code IAM_ROLE} value. */
    public static final int MAX_ROLE_CHAIN_LENGTH = 10;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String UPPER_ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String SECRET_CHARACTERS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    /** COPY/UNLOAD is synchronous end-to-end; this only needs to outlive one statement. */
    private static final Duration ROLE_SESSION_TTL = Duration.ofMinutes(5);
    /** Spectrum streams rows lazily and authorizes each object as it is read, so one query can outlive a COPY. */
    public static final Duration STREAMING_ROLE_SESSION_TTL = Duration.ofMinutes(30);

    // S3Service's signed-request authorization only checks the bucket's resource policy: for a
    // genuine HTTP request the identity-policy gate already happened upstream in
    // IamEnforcementFilter before the request ever reached S3Service. This in-process call never
    // goes through that filter, so the role's identity policy is evaluated here explicitly.
    // Stateless (only needs an ObjectMapper), so a local instance avoids threading a new
    // dependency through the whole proxy chain for this one check.
    private static final IamPolicyEvaluator ROLE_POLICY_EVALUATOR = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
    private static final AssumeRolePolicyEvaluator ROLE_TRUST_POLICY_EVALUATOR =
            new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), ROLE_POLICY_EVALUATOR);

    private RedshiftRoleAccess() {
    }

    public record RoleSession(String accessKeyId, String secretAccessKey, String sessionToken,
                              String terminalRoleArn) {
        public RoleSession(String accessKeyId, String secretAccessKey, String sessionToken) {
            this(accessKeyId, secretAccessKey, sessionToken, null);
        }

        // Do not print secret and token to logs via the default toString
        @Override
        public String toString() {
            return "RoleSession[accessKeyId=" + accessKeyId + "]";
        }
    }

    /**
     * Parsed sequence of 1 to {@link #MAX_ROLE_CHAIN_LENGTH} IAM role ARNs separated by commas with no whitespace.
     */
    public record RoleChain(List<String> roleArns) {
        public RoleChain {
            if (roleArns == null || roleArns.isEmpty() || roleArns.size() > MAX_ROLE_CHAIN_LENGTH) {
                throw new IllegalArgumentException(
                        "Role chain must contain between 1 and " + MAX_ROLE_CHAIN_LENGTH + " roles");
            }
            roleArns = List.copyOf(roleArns);
        }

        public static RoleChain parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                        "IAM Role '" + raw + "' could not be assumed: malformed ARN", null);
            }
            String[] segments = segments(raw);
            if (segments.length > MAX_ROLE_CHAIN_LENGTH) {
                throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                        "IAM Role chain exceeds maximum of " + MAX_ROLE_CHAIN_LENGTH + " roles", null);
            }
            List<String> roles = new ArrayList<>(segments.length);
            for (String segment : segments) {
                if (segment.isEmpty() || !segment.equals(segment.trim())) {
                    throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                            "IAM Role '" + raw + "' could not be assumed: malformed ARN", null);
                }
                AwsArnUtils.Arn parsed;
                try {
                    parsed = AwsArnUtils.parse(segment);
                } catch (IllegalArgumentException e) {
                    throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                            "IAM Role '" + segment + "' could not be assumed: malformed ARN", e);
                }
                if (!AwsArnShapes.isIamRole(parsed)) {
                    throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                            "IAM Role '" + segment + "' could not be assumed: not an IAM role ARN", null);
                }
                roles.add(segment);
            }
            return new RoleChain(roles);
        }

        public String first() {
            return roleArns.get(0);
        }

        public String terminal() {
            return roleArns.get(roleArns.size() - 1);
        }

        public int size() {
            return roleArns.size();
        }

        public boolean isChained() {
            return roleArns.size() > 1;
        }

        /** Returns the last ARN in a comma-separated chain, or {@code raw} itself when not chained. */
        public static String terminalRoleArn(String raw) {
            if (raw == null) {
                return null;
            }
            String[] segments = segments(raw);
            return segments[segments.length - 1];
        }

        private static String[] segments(String raw) {
            return raw.split(",", -1);
        }
    }

    /**
     * Validates the role ARN (or comma-separated role chain), its account and trust policies hop by hop,
     * then mints a short-lived session for the terminal role.
     */
    public static RoleSession resolveRoleSession(String iamRoleArn, IamService iamService,
                                          String clusterAccountId, List<String> associatedRoleArns) {
        return resolveRoleSession(iamRoleArn, iamService, clusterAccountId, associatedRoleArns, ROLE_SESSION_TTL);
    }

    public static RoleSession resolveRoleSession(String iamRoleArn, IamService iamService,
                                          String clusterAccountId, List<String> associatedRoleArns,
                                          Duration sessionTtl) {
        RoleChain chain = RoleChain.parse(iamRoleArn);
        String firstRoleArn = chain.first();
        AwsArnUtils.Arn firstParsed = AwsArnUtils.parse(firstRoleArn);
        if (clusterAccountId != null && !clusterAccountId.equals(firstParsed.accountId())) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + firstRoleArn
                            + "' could not be assumed: cross-account role ARNs must be chained from a cluster "
                            + "account role", null);
        }
        if (clusterAccountId != null && associatedRoleArns != null && !associatedRoleArns.contains(firstRoleArn)) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + firstRoleArn
                            + "' could not be assumed: role is not associated with the Redshift cluster", null);
        }
        // The path counts, as STS AssumeRole takes it: an ARN naming the role under another path names no role,
        // so the iam:PassRole check on the ARN the cluster was given covers the role assumed here.
        Optional<IamRole> firstRole = findRole(firstRoleArn, iamService);
        if (firstRole.isEmpty()) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + firstRoleArn + "' could not be assumed: role does not exist", null);
        }
        if (clusterAccountId != null
                && !ROLE_TRUST_POLICY_EVALUATOR.allowsService(
                        firstRole.get().getAssumeRolePolicyDocument(), ServicePrincipals.of("redshift"))) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + firstRoleArn + "' could not be assumed: trust policy does not allow "
                            + ServicePrincipals.of("redshift"),
                    null);
        }

        for (int i = 0; i < chain.size() - 1; i++) {
            verifyChainHop(chain.roleArns().get(i), chain.roleArns().get(i + 1), iamService);
        }

        String terminalRoleArn = chain.terminal();
        AwsArnUtils.Arn terminalParsed = AwsArnUtils.parse(terminalRoleArn);
        String accessKeyId = "ASIA" + randomString(UPPER_ALPHANUMERIC, 16);
        // A session token is required: IamService.findSecretKey(accessKeyId, sessionToken) treats a
        // null token on either side as a non-match, so a tokenless session can never be recognised
        // as a known access key and every signed authorization call would fail closed.
        String sessionToken = randomString(SECRET_CHARACTERS, 200);
        String secretAccessKey = randomString(SECRET_CHARACTERS, 40);
        iamService.registerSessionForAccount(terminalParsed.accountId(), accessKeyId,
                secretAccessKey, sessionToken, terminalRoleArn,
                Instant.now().plus(sessionTtl), null);
        return new RoleSession(accessKeyId, secretAccessKey, sessionToken, terminalRoleArn);
    }

    private static void verifyChainHop(String sourceRoleArn, String targetRoleArn, IamService iamService) {
        AwsArnUtils.Arn sourceArn = AwsArnUtils.parse(sourceRoleArn);
        AwsArnUtils.Arn targetArn = AwsArnUtils.parse(targetRoleArn);
        if (!sourceArn.partition().equals(targetArn.partition())) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + targetRoleArn + "' could not be assumed by '" + sourceRoleArn
                            + "': cannot assume role across partitions", null);
        }
        Optional<IamRole> sourceRole = findRole(sourceRoleArn, iamService);
        if (sourceRole.isEmpty()) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + sourceRoleArn + "' could not be assumed: role does not exist", null);
        }
        Optional<IamRole> targetRole = findRole(targetRoleArn, iamService);
        if (targetRole.isEmpty()) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + targetRoleArn + "' could not be assumed: role does not exist", null);
        }
        // The caller and request context RoleAssumptionAuthorizer gives a role assuming another. The proxy knows no
        // Region the assumption is called in, so the context has no aws:RequestedRegion.
        CallerArns sourceCaller = RoleResourceAccessAuthorizer.serviceSession(sourceRole.get(), iamService);
        Map<String, List<String>> assumeContext = new LinkedHashMap<>(IamConditionContextResolver.withResourceTags(
                IamConditionContextResolver.withGlobalContext(Map.of(), targetRoleArn, null,
                        sourceArn.accountId(), targetArn.accountId()),
                IamConditionContextResolver.resourceTagKeys(targetRoleArn, targetRole.get().getTags())));
        sourceCaller.putPrincipalKeys(assumeContext);

        AssumeRolePolicyEvaluator.TrustDecision trust = ROLE_TRUST_POLICY_EVALUATOR.decide(
                targetRole.get().getAssumeRolePolicyDocument(), sourceCaller, sourceArn.accountId(), assumeContext);
        if (trust != AssumeRolePolicyEvaluator.TrustDecision.ALLOW
                && trust != AssumeRolePolicyEvaluator.TrustDecision.ALLOW_ACCOUNT) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + targetRoleArn + "' could not be assumed by '" + sourceRoleArn
                            + "': trust policy does not allow sts:AssumeRole", null);
        }

        CallerContext sourceContext;
        try {
            sourceContext = iamService.resolvePrincipalContext(sourceRoleArn);
        } catch (AwsException e) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + sourceRoleArn + "' could not assume '" + targetRoleArn + "': " + e.getMessage(), e);
        }
        List<List<String>> sourceScps = iamService.effectiveScpLevels(sourceArn.accountId());
        CallerContext cappedSource = sourceScps == null ? sourceContext : sourceContext.withScpLevels(sourceScps);
        ResourcePolicyDecision trustDecision = trust == AssumeRolePolicyEvaluator.TrustDecision.ALLOW
                ? ResourcePolicyDecision.ALLOW : ResourcePolicyDecision.ALLOW_ACCOUNT;
        ResourceAccountRelationship relationship = sourceArn.accountId().equals(targetArn.accountId())
                ? ResourceAccountRelationship.SAME_ACCOUNT : ResourceAccountRelationship.CROSS_ACCOUNT;
        if (ROLE_POLICY_EVALUATOR.evaluateResolvedResourcePolicy(cappedSource, trustDecision, relationship,
                "sts:AssumeRole", targetRoleArn, assumeContext) != IamPolicyEvaluator.Decision.ALLOW) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + sourceRoleArn + "' is not authorized to perform sts:AssumeRole on '"
                            + targetRoleArn + "'", null);
        }
    }

    /**
     * Mints an ephemeral session owned by {@code accountId} for an internal DuckDB staging transfer.
     * Using a dedicated session per transfer lets IAM user keys work when auth is enforced and keeps
     * concurrent transfers from overwriting each other's scratch prefix.
     */
    static RoleSession mintStagingSession(IamService iamService, String accountId, String partition) {
        String accessKeyId = "ASIA" + randomString(UPPER_ALPHANUMERIC, 16);
        String sessionToken = randomString(SECRET_CHARACTERS, 200);
        String secretAccessKey = randomString(SECRET_CHARACTERS, 40);
        String stagingRoleArn = AwsArnUtils.Arn.global(
                partition, "iam", accountId, "role/floci-internal-redshift-staging").toString();
        iamService.registerSessionForAccount(accountId, accessKeyId, secretAccessKey, sessionToken,
                stagingRoleArn, Instant.now().plus(ROLE_SESSION_TTL), null);
        return new RoleSession(accessKeyId, secretAccessKey, sessionToken);
    }

    /**
     * Looks up the role {@code iamRoleArn} names, honouring its path through {@link IamService#roleArnMatches}.
     */
    public static Optional<IamRole> findRole(String iamRoleArn, IamService iamService) {
        if (iamRoleArn == null || !AwsArnUtils.isArn(iamRoleArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(iamRoleArn);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!"iam".equals(parsed.service()) || !parsed.resource().startsWith("role/")) {
            return Optional.empty();
        }
        String roleName = parsed.resource().substring(parsed.resource().lastIndexOf('/') + 1);
        return iamService.findRole(parsed.accountId(), roleName)
                .filter(found -> IamService.roleArnMatches(iamRoleArn, found));
    }

    /** Returns whether {@code iamRoleArn} names a role IAM knows. */
    public static boolean roleExists(String iamRoleArn, IamService iamService) {
        return findRole(iamRoleArn, iamService).isPresent();
    }

    /**
     * Accepts the keys a {@code COPY} names only when IAM knows them: the secret must match and a
     * temporary key must come with its issued token, so an expired or invented key fails here
     * instead of reading S3 anonymously. The session is not registered, so there is nothing to release.
     */
    public static RoleSession resolveKeySession(CopyStatementParser.AccessKeys keys, IamService iamService) {
        Optional<String> secret = iamService.findSecretKey(keys.accessKeyId(), keys.sessionToken());
        if (secret.isEmpty()) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                    "S3ServiceException: The AWS Access Key Id you provided does not exist in our records, "
                            + "or the session has expired", null);
        }
        boolean secretMatches = MessageDigest.isEqual(
                secret.get().getBytes(StandardCharsets.UTF_8), keys.secretAccessKey().getBytes(StandardCharsets.UTF_8));
        if (!secretMatches) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                    "S3ServiceException: The request signature we calculated does not match the signature "
                            + "you provided", null);
        }
        return new RoleSession(keys.accessKeyId(), keys.secretAccessKey(), keys.sessionToken());
    }

    /**
     * Evaluates the identity policy of whoever {@code session} belongs to: the role when COPY named
     * one, otherwise the principal behind the access key.
     */
    public static void authorizeSessionAction(S3Service s3, IamService iamService, RoleSession session,
                                              String roleArn, String action, String resourceArn) {
        authorizeSessionAction(s3, iamService, session, roleArn, action, resourceArn, Map.of());
    }

    /**
     * @param conditionContext the condition keys the request itself offers, such as {@code s3:prefix}; for an
     *                         access key the keys that say who is calling are added, so a policy that matches
     *                         on {@code aws:PrincipalArn} sees the same principal as on a signed request
     */
    public static void authorizeSessionAction(S3Service s3, IamService iamService, RoleSession session,
                                              String roleArn, String action, String resourceArn,
                                              Map<String, List<String>> conditionContext) {
        if (roleArn != null) {
            authorizeRoleAction(s3, iamService, roleArn, action, resourceArn, conditionContext);
            return;
        }
        if (!s3.checksAccess()) {
            return;
        }
        CallerContext caller = iamService.resolveCallerContext(session.accessKeyId());
        if (caller == null) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "S3 access denied for access key '" + session.accessKeyId() + "': " + action + " on "
                            + resourceArn, null);
        }
        Map<String, List<String>> context = new HashMap<>(conditionContext);
        context.putAll(s3.principalRequestContext(action, resourceArn));
        Optional<CallerArns> callerArns = iamService.resolveCallerArns(session.accessKeyId());
        callerArns.ifPresent(arns -> arns.putPrincipalKeys(context));
        String accountId = iamService.findAccountForAccessKeyId(session.accessKeyId()).orElse(null);
        if (!allowedUnderOrganizationPolicies(s3, iamService, caller, RequestPrincipal.caller(callerArns.orElse(null)),
                accountId, action, resourceArn, context)) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "S3 access denied for access key '" + session.accessKeyId() + "': " + action + " on "
                            + resourceArn, null);
        }
    }

    public static void releaseRoleSession(RoleSession roleSession, String iamRoleArn, IamService iamService) {
        if (roleSession == null || (iamRoleArn == null && roleSession.terminalRoleArn() == null)) {
            return;
        }
        String effectiveRoleArn = roleSession.terminalRoleArn() != null
                ? roleSession.terminalRoleArn() : RoleChain.terminalRoleArn(iamRoleArn);
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(effectiveRoleArn);
        iamService.unregisterSession(parsed.accountId(), roleSession.accessKeyId());
    }

    /**
     * Evaluates the role's identity-based policy for one S3 action, skipped entirely when neither
     * {@code FLOCI_SERVICES_S3_ENFORCE_AUTH} nor IAM enforcement is on (matching the anonymous path's behavior).
     */
    public static void authorizeRoleAction(S3Service s3, IamService iamService, String roleArn,
                                    String action, String resourceArn) {
        authorizeRoleAction(s3, iamService, roleArn, action, resourceArn, Map.of());
    }

    public static void authorizeRoleAction(S3Service s3, IamService iamService, String roleArn,
                                    String action, String resourceArn, Map<String, List<String>> conditionContext) {
        if (!s3.checksAccess()) {
            return;
        }
        String effectiveRoleArn = RoleChain.terminalRoleArn(roleArn);
        CallerContext caller;
        try {
            caller = iamService.resolvePrincipalContext(effectiveRoleArn);
        } catch (AwsException e) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + effectiveRoleArn + "' could not be assumed: " + e.getMessage(), e);
        }
        String accountId = AwsArnUtils.parse(effectiveRoleArn).accountId();
        Map<String, List<String>> context = new HashMap<>(conditionContext);
        context.putAll(s3.principalRequestContext(action, resourceArn));
        new CallerArns(effectiveRoleArn, effectiveRoleArn)
                .withOrganization(iamService.organizationContextOf(accountId).orElse(null))
                .putPrincipalKeys(context);
        if (!allowedUnderOrganizationPolicies(s3, iamService, caller, RequestPrincipal.iam(effectiveRoleArn),
                accountId, action, resourceArn, context)) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "S3 access denied for IAM Role '" + effectiveRoleArn + "': " + action + " on " + resourceArn, null);
        }
    }

    /**
     * Identity, session and boundary policies as {@code simulatePrincipalPolicy} reads them, plus the
     * service control policies of the principal's account, which that simulation leaves out. Within the
     * bucket owner's account the bucket policy grants on its own, as the identity policies do, so it joins
     * them; across accounts the principal's own policies have to allow the call, and S3 checks the bucket
     * policy and ACLs itself afterwards. {@code context} is the one S3 evaluates the request against
     * ({@link S3Service#principalRequestContext}), with the principal's keys.
     */
    private static boolean allowedUnderOrganizationPolicies(S3Service s3, IamService iamService, CallerContext caller,
                                                            RequestPrincipal principal, String accountId,
                                                            String action, String resourceArn,
                                                            Map<String, List<String>> context) {
        List<List<String>> scpLevels = accountId == null ? null : iamService.effectiveScpLevels(accountId);
        CallerContext capped = scpLevels == null ? caller : caller.withScpLevels(scpLevels);
        Optional<String> bucketPolicy = accountId == null ? Optional.empty()
                : s3.policyOfBucketOwnedBy(S3ResourceArns.bucketOf(resourceArn), accountId);
        ResourcePolicyDecision bucketDecision = bucketPolicy
                .map(policy -> ROLE_POLICY_EVALUATOR.evaluateResourcePolicyFor(List.of(policy), principal, action,
                        resourceArn, context))
                .orElse(ResourcePolicyDecision.NEUTRAL);
        return ROLE_POLICY_EVALUATOR.evaluateResolvedResourcePolicy(capped, bucketDecision,
                ResourceAccountRelationship.SAME_ACCOUNT, action, resourceArn, context)
                == IamPolicyEvaluator.Decision.ALLOW;
    }

    /**
     * Authorizes {@code s3:ListBucket} as the role's signed session: the identity policy first, then
     * the bucket policy through the signed-request path COPY uses, so a bucket-policy deny applies
     * even when the identity policy allows the action. {@code prefix} feeds the {@code s3:prefix}
     * condition key an identity policy may use to constrain the listing.
     */
    public static void authorizeRoleList(S3Service s3, IamService iamService, RoleSession roleSession,
                                         String roleArn, String bucket, String prefix) {
        authorizeRoleAction(s3, iamService, roleArn, "s3:ListBucket", bucketArn(roleArn, bucket),
                S3ConditionKeys.listing(prefix));
        try {
            s3.authorizeSignedListBucket(roleSession.accessKeyId(), roleSession.sessionToken(), bucket, prefix);
        } catch (AwsException e) {
            throw signedAccessFailure(e, "s3://" + bucket);
        }
    }

    /** {@code s3:GetObject} counterpart of {@link #authorizeRoleList}. */
    public static void authorizeRoleRead(S3Service s3, IamService iamService, RoleSession roleSession,
                                         String roleArn, String bucket, String key) {
        authorizeRoleAction(s3, iamService, roleArn, "s3:GetObject", objectArn(roleArn, bucket, key));
        try {
            s3.authorizeSignedGetObject(roleSession.accessKeyId(), roleSession.sessionToken(), bucket, key);
        } catch (AwsException e) {
            throw signedAccessFailure(e, "s3://" + bucket + "/" + key);
        }
    }

    /** A bucket that does not exist is not an access denial, and reporting it as one hides the real cause. */
    private static S3CopySimulator.S3TransferException signedAccessFailure(AwsException e, String target) {
        if ("NoSuchBucket".equals(e.getErrorCode())) {
            return new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                    "S3 bucket does not exist for " + target, e);
        }
        return new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                "S3 access denied for " + target, e);
    }

    /** The bucket and object ARNs live in the role's partition: a China role authorizes China buckets. */
    public static String bucketArn(String roleArn, String bucket) {
        return S3ResourceArns.bucket(AwsArnUtils.parse(RoleChain.terminalRoleArn(roleArn)).partition(), bucket);
    }

    public static String objectArn(String roleArn, String bucket, String key) {
        return S3ResourceArns.object(AwsArnUtils.parse(RoleChain.terminalRoleArn(roleArn)).partition(), bucket, key);
    }

    private static String randomString(String characters, int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(characters.charAt(SECURE_RANDOM.nextInt(characters.length())));
        }
        return value.toString();
    }
}
