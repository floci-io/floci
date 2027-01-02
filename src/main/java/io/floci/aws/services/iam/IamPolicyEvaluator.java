package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.AwsServiceNamespaces;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.PolicySource;
import io.floci.aws.services.iam.model.PolicyStatement;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Evaluates IAM policy documents against a requested action and resource.
 *
 * <p>Implements the AWS policy evaluation logic across Phases 1-4:
 * <ul>
 *   <li>Phase 1: identity-based policies (inline + attached + groups)</li>
 *   <li>Phase 2: resource-based policies (same-account grant semantics)</li>
 *   <li>Phase 3: session policies + permission boundaries</li>
 *   <li>Phase 4: condition operators, NotAction, NotResource</li>
 * </ul>
 *
 * <p>Evaluation algorithm (AWS order of precedence):
 * <ol>
 *   <li>Explicit Deny in ANY policy → DENY</li>
 *   <li>identityAllow OR resourceAllow</li>
 *   <li>AND (no session policy OR sessionAllow)</li>
 *   <li>AND (no boundary OR boundaryAllow)</li>
 *   <li>→ ALLOW</li>
 *   <li>Otherwise → DENY (implicit)</li>
 * </ol>
 */
@ApplicationScoped
public class IamPolicyEvaluator {

    /** An account's root principal ({@code arn:<partition>:iam::<account>:root}) in any partition. */
    private static final Pattern ROOT_PRINCIPAL_ARN =
            Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::\\d{12}:root");

    /**
     * The verb of the stand-in action a wildcard is probed with in
     * {@link #servicesAllowedByScpLevels}. Any string no real action spells out will do, since it
     * stands for "some other action this pattern covers". Lowercase, because action patterns are
     * lowercased at parse time and matched case-sensitively from there on.
     */
    private static final String ANY_ACTION = "flociprobedaction";

    public enum Decision { ALLOW, DENY }

    public enum ResourcePolicyDecision {
        ALLOW,
        /**
         * An Allow that names the caller itself, an IAM user or a session principal, rather than the role a session
         * assumed or the account. Within the account the IAM User Guide ("Policy evaluation logic") says it grants
         * directly: "If a resource-based policy grants permission directly to the IAM user or the session principal
         * that is making the request, then an implicit deny in an identity-based policy, a permissions boundary, or a
         * session policy does not impact the final decision."
         */
        ALLOW_DIRECT,
        /**
         * An Allow that names the caller only through its account: an account ID, the account's
         * root ARN or, in an S3 bucket policy, its canonical user ID. That "delegates authority to
         * the account" (IAM User Guide, "AWS account principals"), so across accounts it is the
         * owner's half of the grant, while within the account it grants nothing on its own and the
         * caller's identity-based policies have to allow the request.
         */
        ALLOW_ACCOUNT,
        EXPLICIT_DENY,
        NEUTRAL,
        /**
         * The policy of a resource whose own policy must allow a request ({@link ResourcePolicyRequirements}), which
         * allows it neither for the caller nor for the caller's account: identity policies cannot grant it within the
         * account either ("Without permission from the key policy, IAM policies that allow permissions have no
         * effect", for a KMS key). {@link #withRequirement} gives it on the enforcement path only, as AWS's policy
         * simulator still reads such a policy as any other.
         */
        MISSING_REQUIRED_ALLOW,
        /**
         * A grant on the resource that allows the request to the caller ({@link ResourcePolicyProviders#withGrants}).
         * It allows the request as a policy naming the caller does, and across accounts without the caller's own
         * policies too, which a KMS key's grants stand in for: users and roles in another account "cannot use the KMS
         * key until you attach IAM policies that delegate those permissions, or use grants to manage access to the
         * KMS key". An explicit Deny in any policy still refuses it ("a caller can be denied access by an explicit
         * DENY statement [...] in the key policy, IAM policy, or grant").
         */
        GRANT
    }

    /** What a request came to: allowed, denied by an explicit Deny, or denied for want of an Allow. */
    public enum Outcome { ALLOW, EXPLICIT_DENY, IMPLICIT_DENY }

    /**
     * The policy family that decided a request. {@link #VPC_ENDPOINT}, the policy of the VPC endpoint a request was
     * made through, decides only on the enforcement path, beside what this evaluator decided.
     */
    public enum PolicyLayer { IDENTITY, RESOURCE, SESSION, PERMISSIONS_BOUNDARY, SERVICE_CONTROL, VPC_ENDPOINT }

    /**
     * The statement that decided a request.
     *
     * @param layer     the policy family it sits in
     * @param level     the SCP level, or -1 outside {@link PolicyLayer#SERVICE_CONTROL}
     * @param document  its document's index in that layer's list (SCP: within the level; session and
     *                  boundary: 0); -1 for {@link PolicyLayer#RESOURCE}, which the simulator matches separately
     * @param statement its index in the document's {@code Statement} (0 for a single object); -1 for
     *                  {@link PolicyLayer#RESOURCE}
     * @param sid       its {@code Sid}, or null
     */
    public record DecidingStatement(PolicyLayer layer, int level, int document, int statement, String sid) {
    }

    /**
     * Why a request was decided as it was. {@code statement} is null for an implicit deny, which no
     * statement caused. {@code refusal} is what an access denied message names for a refused request,
     * null for an allowed one.
     */
    public record DecisionRecord(Outcome outcome, PolicyLayer layer, DecidingStatement statement, Refusal refusal) {

        public DecisionRecord(Outcome outcome, PolicyLayer layer, DecidingStatement statement) {
            this(outcome, layer, statement, null);
        }

        public Decision decision() {
            return outcome == Outcome.ALLOW ? Decision.ALLOW : Decision.DENY;
        }
    }

    /**
     * The policy family an access denied message names, and how it refused: by an explicit deny, whose
     * statement it gives, or by the allow it lacks, when {@code statement} is null.
     */
    public record Refusal(Outcome outcome, PolicyLayer layer, DecidingStatement statement) {

        private static Refusal explicitDeny(DecidingStatement statement) {
            return new Refusal(Outcome.EXPLICIT_DENY, statement.layer(), statement);
        }

        private static Refusal noAllow(PolicyLayer layer) {
            return new Refusal(Outcome.IMPLICIT_DENY, layer, null);
        }
    }

    /** How a resource policy statement's principal names a caller: itself, only its account, or not at all. */
    private enum PrincipalMatch { NONE, ACCOUNT, CALLER }

    public enum ResourceAccountRelationship {
        SAME_ACCOUNT,
        CROSS_ACCOUNT
    }

    public enum SimulationDecision {
        ALLOWED("allowed"),
        EXPLICIT_DENY("explicitDeny"),
        IMPLICIT_DENY("implicitDeny");

        private final String awsValue;

        SimulationDecision(String awsValue) {
            this.awsValue = awsValue;
        }

        private static SimulationDecision from(Outcome outcome) {
            return switch (outcome) {
                case ALLOW -> ALLOWED;
                case EXPLICIT_DENY -> EXPLICIT_DENY;
                case IMPLICIT_DENY -> IMPLICIT_DENY;
            };
        }

        public String awsValue() {
            return awsValue;
        }
    }

    /**
     * A statement a simulation reports, by the policy it came from and the place it sits in that
     * policy's text. The source names nothing for a document nothing names, and the span is null
     * for one whose text was not read.
     */
    public record MatchedStatement(PolicySource source, PolicyStatementPositions.Span span) {
    }

    /**
     * What a simulation answers for one action on one resource.
     *
     * @param decision                     the simulated decision
     * @param matchedStatements            in document order, with identity statements first, then resource statements
     * @param missingContextValues         the context keys it wanted and had no value for
     * @param allowedByOrganizations       whether the organization levels allowed it, or null when
     *                                     the simulation was handed none
     * @param allowedByPermissionsBoundary whether the permissions boundary allowed it, or null when
     *                                     there is no boundary in the simulation
     * @param decisionDetails              decisions by policy type for a cross-account simulation,
     *                                     or null when same-account or blocked by the SCP walk
     */
    public record SimulationReport(SimulationDecision decision, List<MatchedStatement> matchedStatements,
                                   List<String> missingContextValues, Boolean allowedByOrganizations,
                                   Boolean allowedByPermissionsBoundary,
                                   Map<String, SimulationDecision> decisionDetails) {
    }

    private static final Logger LOG = Logger.getLogger(IamPolicyEvaluator.class);

    // Parsing is a pure function of the document text, so entries never go stale. The bound
    // only guards against growth from many distinct session policies.
    static final int MAX_CACHED_DOCUMENTS = 2048;

    private static final Pattern EPOCH_SECONDS = Pattern.compile("-?\\d+");
    private static final Pattern YEAR_MONTH = Pattern.compile("\\d{4}-\\d{2}");

    // Matches an IAM policy variable such as ${aws:username} inside a Resource pattern or a
    // Condition value. Stops at the first ',' or '}' so a default value (${key, 'default'}),
    // whose default may itself contain '{{' / '}}' placeholder markers, doesn't get swept into
    // the captured key name.
    private static final Pattern POLICY_VARIABLE = Pattern.compile("\\$\\{\\s*([^,}]+?)\\s*[,}]");

    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, CachedDocument> cachedDocuments = new ConcurrentHashMap<>();
    /** The same, for documents read as identity-based policies, each incomplete ARN in them completed. */
    private final ConcurrentHashMap<String, CachedDocument> completedDocuments = new ConcurrentHashMap<>();

    @Inject
    public IamPolicyEvaluator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Full evaluation including resource policies, session policy, boundary, and conditions.
     *
     * @param caller        identity context (identity policies, optional session policy, optional boundary)
     * @param resourcePolicies resource-based policy documents (Phase 2); may be null or empty
     * @param action        IAM action, e.g. "s3:GetObject"
     * @param resource      resource ARN, e.g. "arn:aws:s3:::my-bucket/key"
     * @param conditionCtx  condition context key -> values; may be null or empty
     * @return {@link Decision#ALLOW} or {@link Decision#DENY}
     */
    public Decision evaluate(CallerContext caller,
                             List<String> resourcePolicies,
                             String action,
                             String resource,
                             Map<String, List<String>> conditionCtx) {
        String principalArn = caller != null ? caller.principalArn() : null;
        ResourcePolicyDecision resourceDecision = evaluateResourcePolicy(
                resourcePolicies, principalArn, action, resource, conditionCtx);
        return evaluateResolvedResourcePolicy(
                caller, resourceDecision, ResourceAccountRelationship.SAME_ACCOUNT, action, resource, conditionCtx);
    }

    /**
     * Evaluates an already principal-filtered resource-policy decision together with the
     * caller's identity policies and permission ceilings.
     */
    public Decision evaluateResolvedResourcePolicy(
            CallerContext caller,
            ResourcePolicyDecision resourcePolicyDecision,
            String action,
            String resource,
            Map<String, List<String>> conditionCtx) {
        return evaluateResolvedResourcePolicy(
                caller,
                resourcePolicyDecision,
                ResourceAccountRelationship.SAME_ACCOUNT,
                action,
                resource,
                conditionCtx);
    }

    /**
     * Evaluates a principal-filtered resource policy with the caller/resource account relationship.
     * Cross-account access requires both identity and resource policy allows. A same-account resource
     * policy that directly names an IAM user ARN is not limited by an implicit permissions-boundary
     * deny, although every explicit deny still wins. A same-account Allow that names only the
     * caller's account ({@link ResourcePolicyDecision#ALLOW_ACCOUNT}) grants nothing on its own.
     */
    public Decision evaluateResolvedResourcePolicy(
            CallerContext caller,
            ResourcePolicyDecision resourcePolicyDecision,
            ResourceAccountRelationship accountRelationship,
            String action,
            String resource,
            Map<String, List<String>> conditionCtx) {
        return explain(caller, resourcePolicyDecision, accountRelationship, action, resource, conditionCtx)
                .decision();
    }

    /**
     * Evaluates exactly as {@link #evaluateResolvedResourcePolicy} does and names what decided it:
     * the outcome, the policy family and, for an explicit deny or an identity allow, the statement.
     * An explicit deny names the first one in the order SCP levels, identity, resource, session,
     * boundary. An implicit deny names the first layer that stops the request: SCP levels,
     * identity (or resource), boundary, session.
     */
    public DecisionRecord explain(
            CallerContext caller,
            ResourcePolicyDecision resourcePolicyDecision,
            ResourceAccountRelationship accountRelationship,
            String action,
            String resource,
            Map<String, List<String>> conditionCtx) {
        Map<String, List<String>> ctx = normalizeConditionContext(conditionCtx);
        String loweredAction = lowercase(action);
        return decide(simulatedPolicies(caller, loweredAction, resource, ctx), resourcePolicyDecision,
                accountRelationship, loweredAction, resource, ctx);
    }

    /** As {@link #explain} for a resource with no policy of its own, as {@link #evaluate} decides it. */
    public DecisionRecord explain(CallerContext caller, String action, String resource,
                                  Map<String, List<String>> conditionCtx) {
        return explain(caller, ResourcePolicyDecision.NEUTRAL, ResourceAccountRelationship.SAME_ACCOUNT, action,
                resource, conditionCtx);
    }

    /**
     * The decision over documents parsed and organization levels walked once by the caller, with what an access
     * denied message names when it is a refusal.
     */
    private DecisionRecord decide(SimulatedPolicies policies, ResourcePolicyDecision resourcePolicyDecision,
                                  ResourceAccountRelationship accountRelationship, String loweredAction,
                                  String resource, Map<String, List<String>> ctx) {
        DecisionRecord decided = decideOutcome(policies, resourcePolicyDecision, accountRelationship, loweredAction,
                resource, ctx);
        return decided.outcome() == Outcome.ALLOW ? decided
                : new DecisionRecord(decided.outcome(), decided.layer(), decided.statement(),
                        refusal(policies, decided, resourcePolicyDecision, accountRelationship, loweredAction,
                                resource, ctx));
    }

    /**
     * What an access denied message names for a refused request: the first policy family that refuses it, by its
     * explicit deny or by the allow it lacks, in the order AWS was recorded naming them for
     * {@code lambda:PassNetworkConnector} (#6699): the organization levels, identity policies, the permissions
     * boundary, then the session policy. So identity policies with no allow are named before an explicit deny in the
     * boundary, which the decision itself puts first. A resource policy's explicit deny is named before the rest, and
     * its missing allow across accounts after them, as S3 names them (S3 User Guide, "Troubleshoot access denied (403
     * Forbidden) errors").
     */
    private Refusal refusal(SimulatedPolicies policies, DecisionRecord decided,
                            ResourcePolicyDecision resourcePolicyDecision,
                            ResourceAccountRelationship accountRelationship, String loweredAction, String resource,
                            Map<String, List<String>> ctx) {
        ResourcePolicyDecision resolvedDecision = resourcePolicyDecision == null
                ? ResourcePolicyDecision.NEUTRAL : resourcePolicyDecision;
        if (resolvedDecision == ResourcePolicyDecision.EXPLICIT_DENY) {
            return Refusal.explicitDeny(resourceStatement());
        }
        boolean directSameAccountGrant = grantsDirectlyWithinTheAccount(resolvedDecision, accountRelationship);
        if (policies.scp().refusal() != null) {
            return policies.scp().refusal();
        }
        DecidingStatement identityDeny = firstMatch(PolicyLayer.IDENTITY, -1, policies.identity(), true,
                loweredAction, resource, ctx);
        if (identityDeny != null) {
            return Refusal.explicitDeny(identityDeny);
        }
        if (!directSameAccountGrant && firstMatch(PolicyLayer.IDENTITY, -1, policies.identity(), false,
                loweredAction, resource, ctx) == null) {
            return Refusal.noAllow(PolicyLayer.IDENTITY);
        }
        if (policies.boundary() != null) {
            DecidingStatement boundaryDeny = firstMatch(PolicyLayer.PERMISSIONS_BOUNDARY, -1, policies.boundary(),
                    true, loweredAction, resource, ctx);
            if (boundaryDeny != null) {
                return Refusal.explicitDeny(boundaryDeny);
            }
            if (!directSameAccountGrant && firstMatch(PolicyLayer.PERMISSIONS_BOUNDARY, -1,
                    policies.boundary(), false, loweredAction, resource, ctx) == null) {
                return Refusal.noAllow(PolicyLayer.PERMISSIONS_BOUNDARY);
            }
        }
        if (policies.session() != null) {
            DecidingStatement sessionDeny = firstMatch(PolicyLayer.SESSION, -1, policies.session(), true,
                    loweredAction, resource, ctx);
            if (sessionDeny != null) {
                return Refusal.explicitDeny(sessionDeny);
            }
            if (!directSameAccountGrant && firstMatch(PolicyLayer.SESSION, -1, policies.session(), false,
                    loweredAction, resource, ctx) == null) {
                return Refusal.noAllow(PolicyLayer.SESSION);
            }
        }
        // What is left is the decision's own: a resource policy that grants nothing across accounts.
        return new Refusal(decided.outcome(), decided.layer(), decided.statement());
    }

    private DecisionRecord decideOutcome(SimulatedPolicies policies, ResourcePolicyDecision resourcePolicyDecision,
                                         ResourceAccountRelationship accountRelationship, String loweredAction,
                                         String resource, Map<String, List<String>> ctx) {
        List<CachedDocument> identityDocs = policies.identity();
        List<CachedDocument> sessionDocs = policies.session();
        List<CachedDocument> boundaryDocs = policies.boundary();
        ScpWalk scp = policies.scp();
        ResourcePolicyDecision resolvedDecision = resourcePolicyDecision == null
                ? ResourcePolicyDecision.NEUTRAL : resourcePolicyDecision;
        ResourceAccountRelationship relationship = accountRelationship == null
                ? ResourceAccountRelationship.CROSS_ACCOUNT : accountRelationship;
        boolean resourceAllow = resolvedDecision == ResourcePolicyDecision.ALLOW
                || resolvedDecision == ResourcePolicyDecision.ALLOW_DIRECT
                || resolvedDecision == ResourcePolicyDecision.GRANT
                || resolvedDecision == ResourcePolicyDecision.ALLOW_ACCOUNT
                        && relationship == ResourceAccountRelationship.CROSS_ACCOUNT;

        // 1. Explicit deny in ANY policy → DENY, whatever else would have been decided.
        DecidingStatement deny = scp.firstDeny();
        if (deny == null) {
            deny = firstMatch(PolicyLayer.IDENTITY, -1, identityDocs, true, loweredAction, resource, ctx);
        }
        if (deny == null && resolvedDecision == ResourcePolicyDecision.EXPLICIT_DENY) {
            deny = resourceStatement();
        }
        if (deny == null && sessionDocs != null) {
            deny = firstMatch(PolicyLayer.SESSION, -1, sessionDocs, true, loweredAction, resource, ctx);
        }
        if (deny == null && boundaryDocs != null) {
            deny = firstMatch(PolicyLayer.PERMISSIONS_BOUNDARY, -1, boundaryDocs, true, loweredAction, resource, ctx);
        }
        if (deny != null) {
            return new DecisionRecord(Outcome.EXPLICIT_DENY, deny.layer(), deny);
        }

        // 2. Service control policies gate everything: the action must be allowed at EVERY
        //    organization level and explicitly denied at none, before identity policies are
        //    even consulted. An empty level means FullAWSAccess semantics and is skipped;
        //    a level holding an unparseable document denies.
        if (!scp.allows()) {
            return implicitDeny(PolicyLayer.SERVICE_CONTROL);
        }

        // 3. Base grant: same-account access needs either policy family; cross-account access
        //    needs both the caller's identity policy and the resource owner's policy, or a grant.
        DecidingStatement identityAllow =
                firstMatch(PolicyLayer.IDENTITY, -1, identityDocs, false, loweredAction, resource, ctx);
        if (relationship == ResourceAccountRelationship.CROSS_ACCOUNT) {
            if (identityAllow == null && resolvedDecision != ResourcePolicyDecision.GRANT) {
                return implicitDeny(PolicyLayer.IDENTITY);
            }
            if (!resourceAllow) {
                return implicitDeny(PolicyLayer.RESOURCE);
            }
        } else if (identityAllow == null && !resourceAllow) {
            return implicitDeny(PolicyLayer.IDENTITY);
        } else if (resolvedDecision == ResourcePolicyDecision.MISSING_REQUIRED_ALLOW) {
            return implicitDeny(PolicyLayer.RESOURCE);
        }

        // 4. A same-account resource policy that names the caller itself, an IAM user or a session
        //    principal, grants directly to it. Neither its boundary's implicit deny nor its session
        //    policy's caps the grant; explicit denies were already handled above. Other grants
        //    remain limited by the boundary and session policy intersection. AWS checks the
        //    boundary ahead of the session policy, so a request both lack is stopped at the boundary.
        boolean directSameAccountGrant = grantsDirectlyWithinTheAccount(resolvedDecision, relationship);
        boolean boundaryAllows = boundaryDocs == null
                || firstMatch(PolicyLayer.PERMISSIONS_BOUNDARY, -1, boundaryDocs, false,
                        loweredAction, resource, ctx) != null;
        if (!directSameAccountGrant && !boundaryAllows) {
            return implicitDeny(PolicyLayer.PERMISSIONS_BOUNDARY);
        }

        // 5. Session policy (if present) must also allow (intersection)
        boolean sessionAllows = sessionDocs == null
                || firstMatch(PolicyLayer.SESSION, -1, sessionDocs, false, loweredAction, resource, ctx) != null;
        if (!directSameAccountGrant && !sessionAllows) {
            return implicitDeny(PolicyLayer.SESSION);
        }

        // 6. Allowed: the identity statement that granted it, or the resource policy alone. A direct
        //    grant the boundary or the session policy does not allow is the resource policy's,
        //    whatever identity said.
        DecidingStatement granting = identityAllow != null && boundaryAllows && sessionAllows
                ? identityAllow : resourceStatement();
        return new DecisionRecord(Outcome.ALLOW, granting.layer(), granting);
    }

    /**
     * Whether {@code decision} grants to the caller itself within its own account, which no implicit deny in an
     * identity-based policy, a permissions boundary or a session policy limits
     * ({@link ResourcePolicyDecision#ALLOW_DIRECT}). An unknown relationship is taken as across accounts, where it
     * does not.
     */
    private static boolean grantsDirectlyWithinTheAccount(ResourcePolicyDecision decision,
                                                          ResourceAccountRelationship relationship) {
        return decision == ResourcePolicyDecision.ALLOW_DIRECT
                && relationship == ResourceAccountRelationship.SAME_ACCOUNT;
    }

    private static DecisionRecord implicitDeny(PolicyLayer layer) {
        return new DecisionRecord(Outcome.IMPLICIT_DENY, layer, null);
    }

    /** Marks a resource policy decision whose statement positions are resolved by the simulator. */
    private static DecidingStatement resourceStatement() {
        return new DecidingStatement(PolicyLayer.RESOURCE, -1, -1, -1, null);
    }

    /**
     * Evaluates a resource-based policy standalone for an IAM caller identified by its ARN. With no
     * ARN, the request's {@code aws:PrincipalArn} stands in for it, which is IAM-only too: the key
     * names IAM users, roles, federated users and the account root, never a service.
     */
    public ResourcePolicyDecision evaluateResourcePolicy(
            List<String> resourcePolicies,
            String principalArn,
            String action,
            String resource,
            Map<String, List<String>> conditionCtx) {
        String callerArn = principalArn;
        if (callerArn == null) {
            List<String> principalArns = normalizeConditionContext(conditionCtx)
                    .get(IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ARN).toLowerCase(Locale.ROOT));
            if (principalArns != null && !principalArns.isEmpty()) {
                callerArn = principalArns.getFirst();
            }
        }
        RequestPrincipal principal = callerArn == null
                ? RequestPrincipal.anonymous()
                : RequestPrincipal.iam(callerArn);
        return evaluateResourcePolicyFor(resourcePolicies, principal, action, resource, conditionCtx);
    }

    /**
     * Evaluates a resource-based policy standalone for a typed caller. Each principal type in the
     * policy matches only the callers it can name: {@code AWS} an IAM identity, {@code Service} a
     * service by its exact name, {@code "*"} anyone. Named apart from the String form so a call
     * passing a literal null caller to that one stays unambiguous.
     */
    public ResourcePolicyDecision evaluateResourcePolicyFor(
            List<String> resourcePolicies,
            RequestPrincipal principal,
            String action,
            String resource,
            Map<String, List<String>> conditionCtx) {
        if (resourcePolicies == null || resourcePolicies.isEmpty()) {
            return ResourcePolicyDecision.NEUTRAL;
        }
        Map<String, List<String>> ctx = resourcePolicyContext(conditionCtx, resource);
        String loweredAction = lowercase(action);
        List<PolicyStatement> stmts = parseAll(resourcePolicies);
        if (firstResourceExplicitDeny(stmts, principal, loweredAction, resource, ctx) >= 0) {
            return ResourcePolicyDecision.EXPLICIT_DENY;
        }
        if (anyResourceDirectAllow(stmts, principal, loweredAction, resource, ctx, null)) {
            return ResourcePolicyDecision.ALLOW_DIRECT;
        }
        return switch (strongestResourceAllow(stmts, principal, loweredAction, resource, ctx, null, false)) {
            case CALLER -> ResourcePolicyDecision.ALLOW;
            case ACCOUNT -> ResourcePolicyDecision.ALLOW_ACCOUNT;
            case NONE -> ResourcePolicyDecision.NEUTRAL;
        };
    }

    /**
     * {@code decision}, made on {@code resource}'s own policy, as the enforcement path takes it: a policy that allows
     * the request neither for the caller nor for its account is {@link ResourcePolicyDecision#MISSING_REQUIRED_ALLOW}
     * on a resource whose policy must allow {@code action} ({@link ResourcePolicyRequirements}). A resource with no
     * policy ({@code hasPolicy} false), a KMS key that does not exist among them, is left to its service to answer.
     */
    public static ResourcePolicyDecision withRequirement(ResourcePolicyDecision decision, boolean hasPolicy,
                                                         String action, String resource) {
        return decision == ResourcePolicyDecision.NEUTRAL && hasPolicy
                && ResourcePolicyRequirements.requires(action, resource)
                ? ResourcePolicyDecision.MISSING_REQUIRED_ALLOW : decision;
    }

    /**
     * Decides a call an AWS service makes on its own behalf, such as SNS delivering to a queue. The
     * resource policy decides alone: a service principal carries no identity, session or boundary
     * policy, and SCPs apply only to the IAM users and roles of an organization's accounts. An
     * explicit Deny denies, an Allow allows, and a policy that says nothing denies.
     */
    public Decision evaluateServicePrincipal(
            List<String> resourcePolicies,
            String servicePrincipal,
            String action,
            String resource,
            Map<String, List<String>> conditionCtx) {
        ResourcePolicyDecision decision = evaluateResourcePolicyFor(
                resourcePolicies, RequestPrincipal.service(servicePrincipal), action, resource, conditionCtx);
        return decision == ResourcePolicyDecision.ALLOW ? Decision.ALLOW : Decision.DENY;
    }

    /**
     * Convenience overload: identity policies only, no conditions.
     * Backward-compatible with Phase 1 callers.
     */
    public Decision evaluate(List<String> policyDocuments, String action, String resource) {
        return evaluate(CallerContext.of(policyDocuments), null, action, resource, null);
    }

    /**
     * Evaluates a standalone set of policy documents — used by SimulateCustomPolicy.
     */
    public Decision simulateCustomPolicy(List<String> policyDocuments,
                                          String action,
                                          String resource,
                                          Map<String, List<String>> conditionCtx) {
        return evaluate(CallerContext.of(policyDocuments), null, action, resource, conditionCtx);
    }

    public SimulationDecision simulatePrincipalPolicy(CallerContext caller,
                                                      String action,
                                                      String resource,
                                                      Map<String, List<String>> conditionCtx) {
        DecisionRecord record = explain(caller, ResourcePolicyDecision.NEUTRAL,
                ResourceAccountRelationship.SAME_ACCOUNT, action, resource, conditionCtx);
        return SimulationDecision.from(record.outcome());
    }

    /**
     * The whole of what a simulation answers for one action on one resource: the decision, the
     * statements that decided it, the context keys it wanted and had no value for, and the effect
     * of the two policy types a result reports on their own.
     *
     * <p>The decision is the walk a live request takes, in its order: an explicit deny anywhere
     * decides, then the organization levels gate, then the identity policies have to allow, and
     * the session policy and the permissions boundary have to allow beside them.
     */
    public SimulationReport simulate(CallerContext caller,
                                     String action,
                                     String resource,
                                     Map<String, List<String>> conditionCtx) {
        return simulate(caller, null, action, resource, conditionCtx);
    }

    record SimulatedResourcePolicy(String document, String callerArn, String callerAccount,
                                   String defaultOwnerAccount) {
        ResourceAccountRelationship relationship(String resource) {
            String ownerAccount = AwsArnUtils.accountOrDefault(resource, defaultOwnerAccount);
            return RoleResourceAccessAuthorizer.relationship(callerAccount, ownerAccount);
        }
    }

    /**
     * A resource policy the call supplies is evaluated for {@code CallerArn}, which defaults to
     * the source user's ARN. Each resource ARN identifies its owner account or takes the account
     * specified by {@code ResourceOwner}, which defaults to the caller's account. Across accounts
     * both the identity policies and the resource policy must allow access. An identity-only
     * simulation uses the same-account decision rules.
     */
    SimulationReport simulate(CallerContext caller,
                              SimulatedResourcePolicy resourcePolicy,
                              String action,
                              String resource,
                              Map<String, List<String>> conditionCtx) {
        Map<String, List<String>> ctx = normalizeConditionContext(conditionCtx);
        String loweredAction = lowercase(action);
        SimulatedPolicies policies = simulatedPolicies(caller, loweredAction, resource, ctx);
        // A boundary the simulation applies counts as the principal's own: a Deny's NotPrincipal never
        // spares a principal that has one, as on the enforcement path.
        RequestPrincipal resourcePrincipal = resourcePolicy == null ? null
                : new RequestPrincipal(RequestPrincipal.Type.IAM, resourcePolicy.callerArn(), null, null,
                        policies.boundary() != null);
        ResourcePolicyDecision resourceDecision = resourcePolicy == null
                ? ResourcePolicyDecision.NEUTRAL
                : evaluateResourcePolicyFor(List.of(resourcePolicy.document()), resourcePrincipal, action, resource, ctx);
        ResourceAccountRelationship relationship = resourcePolicy == null
                ? ResourceAccountRelationship.SAME_ACCOUNT : resourcePolicy.relationship(resource);
        DecisionRecord record = decide(policies, resourceDecision, relationship, loweredAction, resource, ctx);
        SimulationDecision decision = SimulationDecision.from(record.outcome());
        List<CachedDocument> boundary = policies.boundary();
        SimulationDecision boundaryDecision = boundary == null ? null
                : simulationPolicyDecision(boundary, loweredAction, resource, ctx);
        Map<String, SimulationDecision> decisionDetails = null;
        if (relationship == ResourceAccountRelationship.CROSS_ACCOUNT && policies.scp().allows()) {
            decisionDetails = crossAccountDecisionDetails(
                    simulationPolicyDecision(policies.identity(), loweredAction, resource, ctx),
                    resourceDecision, boundaryDecision);
        }
        List<MatchedStatement> matched = new ArrayList<>();
        if (record.layer() == PolicyLayer.IDENTITY
                || (record.layer() == PolicyLayer.SERVICE_CONTROL && decision == SimulationDecision.EXPLICIT_DENY)) {
            matched.addAll(matchedStatements(decision, caller, policies.identity(), loweredAction, resource, ctx));
        }
        CachedDocument resourceDoc = resourcePolicy == null ? null : parseDocument(resourcePolicy.document());
        if (resourceDoc != null) {
            matched.addAll(matchedResourceStatements(record, resourceDoc, resourcePrincipal, relationship,
                    boundaryDecision, loweredAction, resource, ctx));
        }
        return new SimulationReport(decision, List.copyOf(matched),
                missingContextValues(policies, resourceDoc == null
                        ? List.of() : List.of(resourceDoc), loweredAction, resource, ctx),
                caller.scpLevels() == null
                        ? null : policies.scp().firstDeny() == null && policies.scp().allows(),
                boundaryDecision == null ? null : boundaryDecision == SimulationDecision.ALLOWED,
                decisionDetails);
    }

    private static Map<String, SimulationDecision> crossAccountDecisionDetails(
            SimulationDecision identityDecision, ResourcePolicyDecision resourceDecision,
            SimulationDecision boundaryDecision) {
        Map<String, SimulationDecision> details = new LinkedHashMap<>();
        details.put("IAM Policy", identityDecision);
        details.put("Resource Policy", switch (resourceDecision) {
            case EXPLICIT_DENY -> SimulationDecision.EXPLICIT_DENY;
            case ALLOW, ALLOW_DIRECT, ALLOW_ACCOUNT, GRANT -> SimulationDecision.ALLOWED;
            case NEUTRAL, MISSING_REQUIRED_ALLOW -> SimulationDecision.IMPLICIT_DENY;
        });
        if (boundaryDecision != null) {
            details.put("Permissions Boundary Policy", boundaryDecision);
        }
        return details;
    }

    /**
     * The documents a decision reads, live or simulated, parsed and kept per document so a statement can be
     * located, with what the organization levels said about the request beside them.
     */
    private record SimulatedPolicies(List<CachedDocument> identity, List<CachedDocument> session,
                                     List<CachedDocument> boundary, ScpWalk scp) {
    }

    private SimulatedPolicies simulatedPolicies(CallerContext caller, String action, String resource,
                                                Map<String, List<String>> ctx) {
        // Organization levels gate a simulation the way they gate the call it stands for: the
        // action must be allowed at every level and explicitly denied at none, before the input
        // policies are consulted. explain and simulate both decide over this one parse and walk, so
        // a simulation cannot answer differently from the request it models.
        // An identity-based policy completes an incomplete ARN it holds, a managed policy being one wherever it is
        // read (IamIncompleteArns): the identity policies, the managed session policies and the boundary, which is a
        // managed policy. The inline session policy is no identity-based policy, and keeps what it wrote.
        boolean managed = IamIncompleteArns.managedPoliciesIdentityBased();
        return new SimulatedPolicies(
                parseEach(caller.identityPolicies(), true),
                caller.sessionPolicyDocuments().isEmpty() ? null : sessionDocuments(caller, managed),
                caller.boundaryPolicyDocument() == null
                        ? null : parseEach(List.of(caller.boundaryPolicyDocument()), managed),
                scpWalk(caller.scpLevels(), action, resource, ctx));
    }

    /** The session's managed policies, then its inline one, the order {@link CallerContext#sessionPolicyDocuments}. */
    private List<CachedDocument> sessionDocuments(CallerContext caller, boolean managed) {
        List<CachedDocument> documents = new ArrayList<>(parseEach(caller.managedSessionPolicyDocuments(), managed));
        if (caller.sessionPolicyDocument() != null) {
            documents.add(parseDocument(caller.sessionPolicyDocument(), false));
        }
        return documents;
    }

    /** Whether any statement of these documents denies (or allows) the request. */
    private boolean anyMatch(List<CachedDocument> documents, boolean deny, String action, String resource,
                             Map<String, List<String>> ctx) {
        for (CachedDocument document : documents) {
            if (indexOfMatch(document.statements(), deny, action, resource, ctx) >= 0) {
                return true;
            }
        }
        return false;
    }

    private SimulationDecision simulationPolicyDecision(List<CachedDocument> documents, String action,
                                                        String resource, Map<String, List<String>> ctx) {
        if (anyMatch(documents, true, action, resource, ctx)) {
            return SimulationDecision.EXPLICIT_DENY;
        }
        return anyMatch(documents, false, action, resource, ctx)
                ? SimulationDecision.ALLOWED : SimulationDecision.IMPLICIT_DENY;
    }

    /**
     * The statements a result reports as having decided this scenario: "a list of the statements in
     * the input policies that determine the result", where "even if multiple statements allow the
     * operation on the resource, if only one statement denies that operation, then the explicit
     * deny overrides any allow. In addition, the deny statement is the only entry included in the
     * result". An allow reports every statement that contributed to the grant. An explicit deny
     * reports the first matching identity deny, even when an SCP also denies the action, or the
     * resource deny when the resource policy decided it. An implicit deny reports no identity
     * statements. Only a cross-account implicit deny lists matching resource grants, and only
     * in the resource-specific result.
     *
     * <p>Only the identity policies are read here. AWS says of this member that it "doesn't include
     * statements from service control policies (SCPs)" and that "only statements from
     * identity-based and resource-based policies appear here", so an explicit deny from an SCP,
     * session policy or permissions boundary alone leaves the member empty, and the
     * boundary's own effect is reported by {@code PermissionsBoundaryDecisionDetail} instead, which
     * is what AWS's own same-account example shows for a boundary that allowed the action.
     */
    private List<MatchedStatement> matchedStatements(SimulationDecision decision, CallerContext caller,
                                                     List<CachedDocument> identityDocs, String action,
                                                     String resource, Map<String, List<String>> ctx) {
        if (decision == SimulationDecision.IMPLICIT_DENY) {
            return List.of();
        }
        boolean deny = decision == SimulationDecision.EXPLICIT_DENY;
        List<MatchedStatement> matched = new ArrayList<>();
        for (int document = 0; document < identityDocs.size(); document++) {
            CachedDocument parsed = identityDocs.get(document);
            List<PolicyStatement> statements = parsed.statements();
            for (int statement = 0; statement < statements.size(); statement++) {
                PolicyStatement stmt = statements.get(statement);
                if ((deny ? stmt.isDeny() : stmt.isAllow())
                        && matchesStatement(stmt, action, resource, ctx)) {
                    matched.add(new MatchedStatement(caller.identityPolicySource(document),
                            parsed.positionOf(statement)));
                    if (deny) {
                        return List.copyOf(matched);
                    }
                }
            }
        }
        return List.copyOf(matched);
    }

    private List<MatchedStatement> matchedResourceStatements(DecisionRecord record, CachedDocument document,
            RequestPrincipal principal, ResourceAccountRelationship relationship, SimulationDecision boundaryDecision,
            String action, String resource, Map<String, List<String>> requestCtx) {
        Map<String, List<String>> ctx = resourcePolicyContext(requestCtx, resource);
        PolicySource source = PolicySource.resource();
        if (record.outcome() == Outcome.EXPLICIT_DENY && record.layer() == PolicyLayer.RESOURCE) {
            int index = firstResourceExplicitDeny(document.statements(), principal, action, resource, ctx);
            if (index < 0) {
                throw new IllegalStateException("Resource policy denied the simulation without a matching deny statement");
            }
            return List.of(new MatchedStatement(source, document.positionOf(index)));
        }
        boolean crossAccount = relationship == ResourceAccountRelationship.CROSS_ACCOUNT;
        boolean implicitDeny = record.outcome() == Outcome.IMPLICIT_DENY;
        boolean resourceGranted = record.outcome() == Outcome.ALLOW && (crossAccount || record.layer() == PolicyLayer.RESOURCE);
        if ((implicitDeny && crossAccount) || resourceGranted) {
            List<Integer> indexes = new ArrayList<>();
            if (!implicitDeny && boundaryDecision == SimulationDecision.IMPLICIT_DENY) {
                anyResourceDirectAllow(document.statements(), principal, action, resource, ctx, indexes);
            } else {
                strongestResourceAllow(document.statements(), principal, action, resource, ctx, indexes, crossAccount);
            }
            return indexes.stream()
                    .map(index -> new MatchedStatement(source, document.positionOf(index)))
                    .toList();
        }
        return List.of();
    }

    /**
     * The context keys this scenario wanted and the request had no value for: "a list of context
     * keys that are required by the included input policies but that were not provided by one of
     * the input parameters".
     *
     * <p>A key is wanted when a statement the evaluation reaches for this action names it: the
     * variables its resources are written with, which a value has to resolve before the resource
     * can be compared at all, and, for a statement whose resources do match, the keys its
     * conditions compare. A statement the action does not match is reached by nothing and wants
     * nothing, which is what gives the per-resource lists a meaning of their own.
     *
     * <p>Whichever element the statement writes its resources with is read, {@code Resource} or
     * {@code NotResource}: {@link #matchesResource} takes its patterns from either and resolves
     * their variables either way, so a value supplied for one of them can change the answer, which
     * is what the member is for. An excluding pattern whose variable has no value excludes nothing
     * and one carrying a value excludes what it names, which the enforcement cases pin.
     *
     * <p>The organization levels are left out: AWS says the member "doesn't include context keys
     * referenced by service control policies (SCPs)" and that a key "referenced only by an SCP" is
     * not returned, the decision still being answered. A key the context carries with no values at
     * all counts as provided, an empty set being a value and not an absence.
     *
     * <p>A variable only counts under a document version that gives {@code ${...}} meaning. Under
     * the older version the text is literal and names no key, so nothing is missing for it.
     *
     * <p>A key an operator answers for without a value is not one the policy requires, so it is
     * not reported. An {@code ...IfExists} operator publishes exactly that: "if the key is not
     * present, evaluate the condition element as true", and {@code Null} asking for absence,
     * {@code "key": "true"}, is satisfied by the absence itself. The two the evaluation already
     * reads the same way follow: {@code ForAllValues} holds vacuously over no values, and a
     * negated operator holds against a key that matches nothing. {@code Null} asking for presence,
     * {@code "key": "false"}, does require the key, and reports it.
     */
    private List<String> missingContextValues(SimulatedPolicies policies, List<CachedDocument> resourcePolicy,
                                              String action, String resource, Map<String, List<String>> ctx) {
        Map<String, String> missing = new LinkedHashMap<>();
        for (List<CachedDocument> layer : List.of(policies.identity(), resourcePolicy,
                policies.session() == null ? List.<CachedDocument>of() : policies.session(),
                policies.boundary() == null ? List.<CachedDocument>of() : policies.boundary())) {
            for (CachedDocument document : layer) {
                for (PolicyStatement statement : document.statements()) {
                    collectMissingContextValues(statement, action, resource, ctx, missing);
                }
            }
        }
        return List.copyOf(missing.values());
    }

    private void collectMissingContextValues(PolicyStatement statement, String action, String resource,
                                             Map<String, List<String>> ctx, Map<String, String> missing) {
        if (!matchesAction(statement, action)) {
            return;
        }
        boolean variables = policyVariables(statement);
        List<String> resourceKeys = new ArrayList<>();
        if (variables) {
            collectPolicyVariableKeys(statement.getResources() != null
                    ? statement.getResources() : statement.getNotResources(), resourceKeys);
        }
        boolean resourceUnresolved = addMissing(resourceKeys, ctx, missing);
        if (!resourceUnresolved && !matchesResource(statement, action, resource, ctx)) {
            return;
        }
        List<String> conditionKeys = new ArrayList<>();
        collectRequiredConditionKeys(statement, variables, conditionKeys);
        addMissing(conditionKeys, ctx, missing);
    }

    /**
     * The keys a statement's conditions require a value for, which is every key its operators
     * would fail on rather than answer for when the request carries none. Same walk as
     * {@link #collectConditionKeys}, which keeps reporting every key referenced, that being what
     * the two context-key operations answer with.
     */
    private void collectRequiredConditionKeys(PolicyStatement stmt, boolean variables, List<String> keys) {
        Map<String, Map<String, List<String>>> conditions = stmt.getConditions();
        if (conditions == null) {
            return;
        }
        for (Map.Entry<String, Map<String, List<String>>> block : conditions.entrySet()) {
            ParsedOperator parsed = parseOperator(block.getKey());
            for (Map.Entry<String, List<String>> entry : block.getValue().entrySet()) {
                if (absenceAnswered(parsed, entry.getValue())) {
                    continue;
                }
                keys.add(entry.getKey());
                if (variables) {
                    collectPolicyVariableKeys(entry.getValue(), keys);
                }
            }
        }
    }

    /**
     * Whether this operator answers for a key the request carries no value for, which is the same
     * reading {@link #keyHolds} applies when it meets one: an {@code ...IfExists}
     * suffix, a {@code Null} asking for absence, a {@code ForAllValues} quantifier, and a negated
     * operator a missing key cannot match.
     */
    private static boolean absenceAnswered(ParsedOperator parsed, List<String> condValues) {
        if ("Null".equalsIgnoreCase(parsed.baseOp())) {
            return condValues.stream().anyMatch("true"::equalsIgnoreCase);
        }
        return parsed.ifExists()
                || parsed.quantifier() == SetQuantifier.FOR_ALL_VALUES
                || parsed.quantifier() == SetQuantifier.NONE && isNegatedOperator(parsed.baseOp());
    }

    /** Records every key the context has no entry for, keeping the spelling the policy used. */
    private static boolean addMissing(List<String> referenced, Map<String, List<String>> ctx,
                                      Map<String, String> missing) {
        boolean any = false;
        for (String key : referenced) {
            String lowered = lowercase(key);
            if (!ctx.containsKey(lowered)) {
                missing.putIfAbsent(lowered, key);
                any = true;
            }
        }
        return any;
    }

    /**
     * Returns the context keys referenced across the given policy documents: every Condition
     * operator's key names, every {@code ${...}} policy variable named in a Resource entry, and
     * every one named in a Condition value (AWS documents policy variables as usable only in
     * the Resource element and in Condition values, never in NotResource, Action or Principal).
     * AWS's own primary example for this response is a Resource-embedded variable:
     * {@code ${aws:username}} inside a Resource ARN.
     *
     * <p>The three single-character escapes ({@code ${*}}, {@code ${?}}, {@code ${$}}) are
     * literal-character substitutions, not context-key references, and are excluded. A default
     * value ({@code ${key, 'default'}}) is stripped so only {@code key} is reported.
     *
     * <p>Not sorted and not de-duplicated: AWS's own documented example response for
     * GetContextKeysForPrincipalPolicy repeats a key that is referenced by more than one
     * statement, so this returns them in statement order exactly as found, matching that
     * observed behavior rather than imposing an artificial, AWS-inconsistent cleanup.
     *
     * <p>A document that fails to parse contributes no keys, matching {@link #parseAll}'s
     * handling elsewhere in this class.
     */
    public List<String> contextKeysReferencedIn(List<String> policyDocuments) {
        List<String> keys = new ArrayList<>();
        for (PolicyStatement stmt : parseAll(policyDocuments)) {
            collectConditionKeys(stmt, true, keys);
            collectPolicyVariableKeys(stmt.getResources(), keys);
        }
        return keys;
    }

    /**
     * Every context key a statement's conditions name: each operator's key, and the
     * {@code ${...}} variables named in its values when {@code variables} says the document's
     * version gives them meaning. In the order the document writes them, not de-duplicated, which
     * is what the two context-key operations answer with.
     */
    private void collectConditionKeys(PolicyStatement stmt, boolean variables, List<String> keys) {
        Map<String, Map<String, List<String>>> conditions = stmt.getConditions();
        if (conditions == null) {
            return;
        }
        for (Map<String, List<String>> byContextKey : conditions.values()) {
            for (Map.Entry<String, List<String>> entry : byContextKey.entrySet()) {
                keys.add(entry.getKey());
                if (variables) {
                    collectPolicyVariableKeys(entry.getValue(), keys);
                }
            }
        }
    }

    /**
     * Whether {@code policyDocument} lets its holder reach any action in {@code serviceNamespace},
     * backing {@code ListPoliciesGrantingServiceAccess}.
     *
     * <p>Only {@code Allow} statements grant, and only the permissions-policy logic is applied:
     * AWS documents that this operation ignores resource-based policies, ACLs, Organizations
     * policies, permissions boundaries and trust policies. Resources and conditions are not
     * consulted either, because the question is which policies could grant the service at all,
     * not whether a specific call would be authorized.
     *
     * <p>A document that fails to parse grants nothing, matching {@link #parseAll} elsewhere here.
     */
    public boolean grantsServiceAccess(String policyDocument, String serviceNamespace) {
        if (policyDocument == null || serviceNamespace == null || serviceNamespace.isBlank()) {
            return false;
        }
        for (PolicyStatement stmt : parseAll(List.of(policyDocument))) {
            if (stmt.isAllow() && reachesNamespace(stmt.getActions(), stmt.getNotActions(), serviceNamespace)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a policy statement, an Allow's or a Deny's, reaches an action in {@code serviceNamespace}, its
     * {@code Action} and {@code NotAction} elements read as the evaluator reads them ({@link #reachesNamespace}).
     */
    public static boolean statementReachesNamespace(JsonNode statement, String serviceNamespace) {
        List<String> actions = lowercaseAll(patternValues(statement.get("Action")));
        List<String> notActions = lowercaseAll(patternValues(statement.get("NotAction")));
        return reachesNamespace(actions.isEmpty() ? null : actions, notActions.isEmpty() ? null : notActions,
                serviceNamespace);
    }

    /**
     * Whether a statement's {@code actions}, or its {@code notActions} when it has no {@code Action} element (null),
     * reach an action in {@code serviceNamespace}: an action pattern whose service part matches the namespace, or a
     * NotAction list that does not carve out all of it, since a NotAction statement covers everything the list does not
     * remove.
     */
    private static boolean reachesNamespace(List<String> actions, List<String> notActions, String serviceNamespace) {
        if (actions != null) {
            return actions.stream().anyMatch(pattern -> actionPatternReaches(pattern, serviceNamespace));
        }
        return notActions != null && !excludesEntirely(notActions, serviceNamespace);
    }

    /**
     * The service namespaces {@code policyDocuments} grant, backing the service list in
     * {@code GetServiceLastAccessedDetails}.
     *
     * <p>AWS lists a service the entity could reach even when it was never used, so the list comes
     * from the same permissions-policy logic as {@link #grantsServiceAccess}. A grant that names no
     * namespace is expanded against {@link AwsServiceNamespaces}: {@code Action: "*"} yields every
     * published namespace, a globbed prefix such as {@code s3*} yields the ones it matches, and an
     * {@code Allow} with {@code NotAction} yields everything the list does not carve out entirely.
     *
     * <p>A namespace written out literally is kept whether or not the vendored catalog knows it, so
     * a catalog that has fallen behind an AWS launch still reports a service the policy names
     * outright; only wildcard expansion depends on the catalog being current.
     *
     * <p>A document that fails to parse grants nothing, matching {@link #parseAll} elsewhere here.
     */
    public List<String> servicesGrantedBy(List<String> policyDocuments) {
        Set<String> granted = new TreeSet<>();
        for (PolicyStatement stmt : parseAll(policyDocuments)) {
            if (!stmt.isAllow()) {
                continue;
            }
            if (stmt.getNotActions() != null) {
                for (String namespace : AwsServiceNamespaces.all()) {
                    if (!excludesEntirely(stmt.getNotActions(), namespace)) {
                        granted.add(namespace);
                    }
                }
                continue;
            }
            if (stmt.getActions() == null) {
                continue;
            }
            for (String pattern : stmt.getActions()) {
                collectGrantedNamespaces(pattern, granted);
            }
        }
        return List.copyOf(granted);
    }

    /** Adds whatever one action pattern's service part denotes: a name, a glob, or everything. */
    private static void collectGrantedNamespaces(String pattern, Set<String> granted) {
        if ("*".equals(pattern)) {
            granted.addAll(AwsServiceNamespaces.all());
            return;
        }
        int colon = pattern == null ? -1 : pattern.indexOf(':');
        if (colon < 0) {
            // Not "service:Action" and not "*"; IAM would reject it, so it grants nothing.
            return;
        }
        String namespace = pattern.substring(0, colon);
        if (namespace.indexOf('*') < 0 && namespace.indexOf('?') < 0) {
            granted.add(namespace);
            return;
        }
        for (String candidate : AwsServiceNamespaces.all()) {
            if (globMatches(namespace, candidate)) {
                granted.add(candidate);
            }
        }
    }

    /** An action pattern reaches a namespace when its service part matches, whatever the verb is. */
    private static boolean actionPatternReaches(String pattern, String serviceNamespace) {
        if ("*".equals(pattern)) {
            return true;
        }
        int colon = pattern == null ? -1 : pattern.indexOf(':');
        if (colon < 0) {
            // Not "service:Action" and not "*"; IAM would reject it, so it grants nothing here.
            return false;
        }
        return globMatches(pattern.substring(0, colon), serviceNamespace);
    }

    /** True only if the NotAction list removes every action in the namespace, not merely some. */
    private static boolean excludesEntirely(List<String> notActions, String serviceNamespace) {
        for (String pattern : notActions) {
            if ("*".equals(pattern)) {
                return true;
            }
            int colon = pattern == null ? -1 : pattern.indexOf(':');
            if (colon >= 0 && "*".equals(pattern.substring(colon + 1))
                    && globMatches(pattern.substring(0, colon), serviceNamespace)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The service namespaces an SCP chain leaves reachable, backing the service list in
     * {@code GetOrganizationsAccessReport}.
     *
     * <p>Level conventions are {@link #scpWalk}'s. A {@code null} chain means SCPs do not apply
     * and every published namespace is reachable, which is the management account's case. A level
     * with no document constrains nothing, since AWS keeps FullAWSAccess attached to every target,
     * and a level carrying a document that fails to parse leaves nothing reachable, because the
     * ceiling cannot tell what an unreadable guardrail would have said.
     *
     * <p>Attached SCPs are a union within a level and the levels are intersected. The question is
     * service-level, but it cannot be answered a namespace at a time: a service is reachable only
     * while some action in it survives the whole chain. Two levels allowing single disjoint
     * actions, {@code s3:GetObject} under {@code s3:PutObject}, leave no S3 action at all, and a
     * {@code Deny} on the one action a level allows leaves none either, so neither reports S3.
     * What a namespace-wide reading got right stays right: an SCP denying {@code s3:DeleteBucket}
     * alone keeps S3 on the list, because every other S3 action is still reachable.
     *
     * <p>This is not {@link #scpWalk} asked once per namespace. That question needs a concrete
     * action, and a request action of {@code s3:*} would not match a statement naming
     * {@code s3:GetObject}, because a pattern globs against a request value and never the other
     * way round. The survivors are found by probing instead, with the actions the policies
     * themselves name and one stand-in action per wildcard.
     */
    public List<String> servicesAllowedByScpLevels(List<List<String>> scpLevels) {
        if (scpLevels == null) {
            return List.copyOf(new TreeSet<>(AwsServiceNamespaces.all()));
        }
        Set<String> reachable = null;
        List<List<PolicyStatement>> allowLevels = new ArrayList<>();
        List<PolicyStatement> denials = new ArrayList<>();
        for (List<String> level : scpLevels) {
            ParsedDocuments parsed = parseAllTracked(level);
            if (parsed.anyFailed()) {
                return List.of();
            }
            if (parsed.statements().isEmpty()) {
                continue;
            }
            Set<String> levelAllows = new TreeSet<>(servicesGrantedBy(level));
            if (reachable == null) {
                reachable = levelAllows;
            } else {
                reachable.retainAll(levelAllows);
            }
            List<PolicyStatement> allows = new ArrayList<>();
            for (PolicyStatement stmt : parsed.statements()) {
                if (stmt.isDeny()) {
                    denials.add(stmt);
                } else if (stmt.isAllow()) {
                    allows.add(stmt);
                }
            }
            allowLevels.add(allows);
        }
        if (reachable == null) {
            return List.copyOf(new TreeSet<>(AwsServiceNamespaces.all()));
        }
        // The namespace pass above is the cheap half of the answer and only ever too generous, so
        // what survives it is then asked the question that needs an action.
        reachable.removeIf(namespace -> !anyActionSurvives(allowLevels, denials, namespace));
        return List.copyOf(reachable);
    }

    /**
     * Whether any action in the namespace is allowed by every level and denied by none.
     *
     * <p>The actions worth asking about are the ones the policies name, plus a stand-in for each
     * wildcard: {@code s3:Get*} is probed as an action starting with {@code Get} that nothing else
     * spells out, which is what makes a deny on {@code s3:GetObject} leave the service reachable
     * while a deny on {@code s3:Get*} does not. A pattern whose wildcard is not its last character
     * cannot be probed this way, since the stand-in for {@code s3:*Object} misses the
     * {@code s3:GetObject} that {@code s3:Get*} would allow. Such a pattern leaves the namespace
     * on the list rather than off it, keeping the imprecision on the side the namespace pass was
     * already on.
     */
    private boolean anyActionSurvives(List<List<PolicyStatement>> allowLevels,
                                      List<PolicyStatement> denials, String serviceNamespace) {
        Set<String> probes = new LinkedHashSet<>();
        probes.add(serviceNamespace + ":" + ANY_ACTION);
        boolean decidable = true;
        for (List<PolicyStatement> level : allowLevels) {
            for (PolicyStatement stmt : level) {
                decidable = collectProbes(stmt.getActions(), serviceNamespace, probes) && decidable;
                decidable = collectProbes(stmt.getNotActions(), serviceNamespace, probes) && decidable;
            }
        }
        for (PolicyStatement stmt : denials) {
            decidable = collectProbes(stmt.getActions(), serviceNamespace, probes) && decidable;
            decidable = collectProbes(stmt.getNotActions(), serviceNamespace, probes) && decidable;
        }
        for (String action : probes) {
            if (allowedByEveryLevel(allowLevels, action) && !deniedByAny(denials, action)) {
                return true;
            }
        }
        return !decidable;
    }

    /**
     * Adds one probe action per pattern that reaches the namespace, and reports whether every
     * pattern seen was one a probe decides exactly.
     */
    private static boolean collectProbes(List<String> patterns, String serviceNamespace,
                                         Set<String> probes) {
        if (patterns == null) {
            return true;
        }
        boolean decidable = true;
        for (String pattern : patterns) {
            if (!actionPatternReaches(pattern, serviceNamespace)) {
                continue;
            }
            int colon = pattern.indexOf(':');
            String verb = colon < 0 ? "*" : pattern.substring(colon + 1);
            int star = verb.indexOf('*');
            if (verb.indexOf('?') >= 0 || (star >= 0 && star != verb.length() - 1)) {
                decidable = false;
            }
            probes.add(serviceNamespace + ":" + verb.replace("*", ANY_ACTION).replace("?", "a"));
        }
        return decidable;
    }

    /** Whether one action clears the ceiling at every level, each level being a union. */
    private boolean allowedByEveryLevel(List<List<PolicyStatement>> allowLevels, String action) {
        for (List<PolicyStatement> level : allowLevels) {
            boolean allowed = false;
            for (PolicyStatement stmt : level) {
                if (permits(stmt, action)) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether an {@code Allow} covers the action. Resources and conditions are left out of the
     * allow side, as everywhere else in this answer: narrowing a grant to one bucket still leaves
     * the service reachable.
     */
    private boolean permits(PolicyStatement stmt, String action) {
        if (stmt.getNotActions() != null) {
            return !matchesAny(stmt.getNotActions(), action);
        }
        return stmt.getActions() != null && matchesAny(stmt.getActions(), action);
    }

    /**
     * Whether a {@code Deny} that bites on every request covers the action. A deny carrying a
     * {@code Condition}, or scoped to particular resources, is not one of those: the
     * region-restricting {@code Deny} on {@code *} that most organizations carry would otherwise
     * empty the report, and a deny on one bucket would drop S3 while every other bucket is still
     * there.
     */
    private boolean deniedByAny(List<PolicyStatement> denials, String action) {
        for (PolicyStatement stmt : denials) {
            if (!deniesEveryRequest(stmt)) {
                continue;
            }
            if (stmt.getNotActions() != null) {
                if (!matchesAny(stmt.getNotActions(), action)) {
                    return true;
                }
            } else if (stmt.getActions() != null && matchesAny(stmt.getActions(), action)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a {@code Deny} applies to every request, rather than to some of them. A statement
     * reaches through whichever resource element it names, so one that names neither reaches no
     * request at all: {@link #matchesResource} answers no for it, and this answers the same way
     * rather than reading the absence as every resource. Taking an entry that is no string for no
     * value is what leaves that shape, so the two readings have to agree, or a report would drop a
     * service over a {@code Deny} that the decision it reports never applies.
     */
    private static boolean deniesEveryRequest(PolicyStatement stmt) {
        if (stmt.getConditions() != null && !stmt.getConditions().isEmpty()) {
            return false;
        }
        if (stmt.getNotResources() != null && !stmt.getNotResources().isEmpty()) {
            return false;
        }
        List<String> resources = stmt.getResources();
        return resources != null && resources.contains("*");
    }

    /** Appends the key name inside every {@code ${key}} policy variable found in {@code values}. */
    private void collectPolicyVariableKeys(List<String> values, List<String> keys) {
        if (values == null) {
            return;
        }
        for (String value : values) {
            Matcher matcher = POLICY_VARIABLE.matcher(value);
            while (matcher.find()) {
                String key = matcher.group(1).trim();
                if (!key.equals("*") && !key.equals("?") && !key.equals("$")) {
                    keys.add(key);
                }
            }
        }
    }

    /**
     * SCP evaluation, in one pass over the levels: at every organization level the action must be
     * explicitly allowed and not explicitly denied. {@code null} levels mean SCPs don't apply; a
     * level with no documents at all (defensive: the last SCP on a target can't be detached) is
     * FullAWSAccess semantics and passes. The result carries the first explicit Deny (level,
     * document, statement order) as well, since an explicit Deny decides ahead of every other
     * layer.
     *
     * <p>A level containing a document that fails to parse denies. The ceiling cannot tell
     * what an unreadable guardrail would have said, and every target also carries
     * FullAWSAccess, so skipping the bad document would silently leave the level allowing
     * everything the operator meant to forbid. The Deny lookup alone skips such a document.</p>
     */
    private ScpWalk scpWalk(List<List<String>> scpLevels, String action, String resource,
                            Map<String, List<String>> ctx) {
        if (scpLevels == null) {
            return new ScpWalk(null, true, null);
        }
        boolean allows = true;
        Refusal refusal = null;
        for (int level = 0; level < scpLevels.size(); level++) {
            ParsedDocuments parsed = parseAllTracked(scpLevels.get(level));
            DecidingStatement deny = firstMatch(PolicyLayer.SERVICE_CONTROL, level, parsed.documents(), true,
                    action, resource, ctx);
            if (deny != null) {
                return new ScpWalk(deny, false, refusal != null ? refusal : Refusal.explicitDeny(deny));
            }
            if (!allows) {
                continue;
            }
            List<PolicyStatement> levelStmts = parsed.statements();
            if (parsed.anyFailed()
                    || (!levelStmts.isEmpty() && !anyExplicitAllow(levelStmts, action, resource, ctx))) {
                allows = false;
                refusal = Refusal.noAllow(PolicyLayer.SERVICE_CONTROL);
            }
        }
        return new ScpWalk(null, allows, refusal);
    }

    /**
     * What {@link #scpWalk} found: the first explicit Deny or null, whether every level passes, and the first level
     * that refuses, by its explicit deny or the allow it lacks, which an access denied message names; null when none
     * does.
     */
    private record ScpWalk(DecidingStatement firstDeny, boolean allows, Refusal refusal) {
    }

    // -----------------------------------------------------------------------
    // Statement matching
    // -----------------------------------------------------------------------

    /**
     * Lower-cases keys and copies the value lists, dropping null keys, null lists and null
     * members. An empty list is preserved: an empty set is not the same thing as an absent
     * key — AWS's set operators give it its own semantics (ForAllValues matches vacuously,
     * ForAnyValue does not match).
     */
    /**
     * The context the policy of {@code resource} is evaluated in: the request's, without the keys read on it for
     * identity policies alone ({@link IamConditionContextResolver#identityPolicyKeys}), which AWS gives such a policy
     * no value for, as the KMS developer guide says of a key policy, {@code kms:ResourceAliases} ("IAM policies only")
     * and {@code aws:ResourceTag/tag-key} ("It isn't supported in key policies").
     */
    private Map<String, List<String>> resourcePolicyContext(Map<String, List<String>> conditionCtx, String resource) {
        Map<String, List<String>> ctx = normalizeConditionContext(conditionCtx);
        Predicate<String> identityOnly = IamConditionContextResolver.identityPolicyKeys(resource);
        if (ctx.keySet().stream().noneMatch(identityOnly)) {
            return ctx;
        }
        Map<String, List<String>> kept = new LinkedHashMap<>(ctx);
        kept.keySet().removeIf(identityOnly);
        return kept;
    }

    /**
     * The request context as a statement reads it: each key in lowercase, as condition key names are not case
     * sensitive. A key the request spells more than one way with different values, as KMS keeps the encryption
     * context pairs {@code Stage} and {@code stage} apart, holds each spelling's values ({@link Spellings}).
     */
    private Map<String, List<String>> normalizeConditionContext(Map<String, List<String>> conditionCtx) {
        if (conditionCtx == null || conditionCtx.isEmpty()) {
            return Map.of();
        }
        Map<String, List<List<String>>> spellings = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : conditionCtx.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            List<List<String>> spelled = spellings.computeIfAbsent(entry.getKey().toLowerCase(Locale.ROOT),
                    key -> new ArrayList<>());
            // A context normalized once already holds a key's spellings in one entry.
            for (List<String> spelling : Spellings.of(entry.getValue())) {
                List<String> values = spelling.stream()
                        .filter(Objects::nonNull)
                        .toList();
                if (!spelled.contains(values)) {
                    spelled.add(values);
                }
            }
        }
        Map<String, List<String>> normalized = new LinkedHashMap<>();
        spellings.forEach((key, spelled) ->
                normalized.put(key, spelled.size() == 1 ? spelled.getFirst() : new Spellings(spelled)));
        return normalized;
    }

    /**
     * The values of a condition key the request spells more than one way, each spelling's apart. The IAM User Guide
     * says a tag condition "matches a resource tag key named either TagKey1 or tagkey1, but not both", without saying
     * which, so {@link #matchesConditions} reads every spelling, and a statement holds only where it holds
     * whichever one is read: an Allow's condition for every spelling, a Deny's for some spelling that meets every
     * comparison of the key. As a list it holds the first spelling's values, which is what the context's other readers
     * (a policy variable, a key's presence) see.
     */
    private static final class Spellings extends AbstractList<String> {
        private final List<List<String>> spellings;

        private Spellings(List<List<String>> spellings) {
            this.spellings = List.copyOf(spellings);
        }

        /** Each spelling's values {@code values} holds, or {@code values} alone, null included, if it holds one. */
        private static List<List<String>> of(List<String> values) {
            return values instanceof Spellings spelled ? spelled.spellings : Collections.singletonList(values);
        }

        @Override
        public String get(int index) {
            return spellings.getFirst().get(index);
        }

        @Override
        public int size() {
            return spellings.getFirst().size();
        }
    }

    /**
     * The first statement, in document then statement order, whose Effect is Deny (or Allow) and
     * which matches the request, or null. The matching loop is {@link #indexOfMatch}.
     */
    private DecidingStatement firstMatch(PolicyLayer layer, int level, List<CachedDocument> documents,
                                         boolean deny, String action, String resource,
                                         Map<String, List<String>> ctx) {
        for (int d = 0; d < documents.size(); d++) {
            List<PolicyStatement> stmts = documents.get(d).statements();
            int s = indexOfMatch(stmts, deny, action, resource, ctx);
            if (s >= 0) {
                return new DecidingStatement(layer, level, d, s, stmts.get(s).getSid());
            }
        }
        return null;
    }

    /**
     * The index of the first statement whose Effect is Deny (or Allow) and which matches the
     * request, or -1. The one loop behind {@link #firstMatch}, {@link #anyExplicitDeny} and
     * {@link #anyExplicitAllow}.
     */
    private int indexOfMatch(List<PolicyStatement> stmts, boolean deny, String action, String resource,
                             Map<String, List<String>> ctx) {
        for (int i = 0; i < stmts.size(); i++) {
            PolicyStatement stmt = stmts.get(i);
            if ((deny ? stmt.isDeny() : stmt.isAllow()) && matchesStatement(stmt, action, resource, ctx)) {
                return i;
            }
        }
        return -1;
    }

    private boolean anyExplicitDeny(List<PolicyStatement> stmts, String action, String resource,
                                     Map<String, List<String>> ctx) {
        return indexOfMatch(stmts, true, action, resource, ctx) >= 0;
    }

    private boolean anyExplicitAllow(List<PolicyStatement> stmts, String action, String resource,
                                      Map<String, List<String>> ctx) {
        return indexOfMatch(stmts, false, action, resource, ctx) >= 0;
    }

    private int firstResourceExplicitDeny(List<PolicyStatement> stmts, RequestPrincipal principal,
                                         String action, String resource, Map<String, List<String>> ctx) {
        for (int index = 0; index < stmts.size(); index++) {
            PolicyStatement stmt = stmts.get(index);
            if (stmt.isDeny() && resourceStatementMatch(stmt, principal, action, resource, ctx) != PrincipalMatch.NONE) {
                return index;
            }
        }
        return -1;
    }

    /** How closely the closest matching Allow names the caller. */
    private PrincipalMatch strongestResourceAllow(List<PolicyStatement> stmts, RequestPrincipal principal,
                                                  String action, String resource, Map<String, List<String>> ctx,
                                                  List<Integer> indexes, boolean includeAccountGrants) {
        PrincipalMatch strongest = PrincipalMatch.NONE;
        for (int index = 0; index < stmts.size(); index++) {
            PolicyStatement stmt = stmts.get(index);
            if (!stmt.isAllow()) {
                continue;
            }
            PrincipalMatch match = resourceStatementMatch(stmt, principal, action, resource, ctx);
            if (indexes != null && (match == PrincipalMatch.CALLER
                    || (includeAccountGrants && match == PrincipalMatch.ACCOUNT))) {
                indexes.add(index);
            }
            if (match == PrincipalMatch.CALLER && indexes == null) {
                return match;
            }
            if (match.compareTo(strongest) > 0) {
                strongest = match;
            }
        }
        return strongest;
    }

    private boolean anyResourceDirectAllow(List<PolicyStatement> stmts, RequestPrincipal principal,
                                                 String action, String resource, Map<String, List<String>> ctx,
                                                 List<Integer> indexes) {
        for (int index = 0; index < stmts.size(); index++) {
            PolicyStatement stmt = stmts.get(index);
            if (stmt.isAllow() && matchesDirectGrantStatement(stmt, principal, action, resource, ctx)) {
                if (indexes == null) {
                    return true;
                }
                indexes.add(index);
            }
        }
        return indexes != null && !indexes.isEmpty();
    }

    /**
     * Whether an Allow grants to the caller itself: an IAM user, or a session principal, which the IAM User Guide says
     * "include IAM role sessions or an AWS STS federated user principals", a role session a service assumed included,
     * which carries its role's ARN beside a session ARN with no session name. The statement names the caller's own ARN,
     * or its Principal is a wildcard and its {@code aws:PrincipalArn} condition names the caller's principal ARN, which
     * for a role session is its role's ARN ("Identity-based policy types, such as permissions boundaries or session
     * policies, do not limit permissions granted using the aws:PrincipalArn condition key with a wildcard(*) in the
     * Principal element"). A statement naming a role's ARN as its Principal grants through the role, and
     * "Resource-based policies that grant permissions to an IAM role ARN are limited by an implicit deny in a
     * permissions boundary or session policy".
     */
    private boolean matchesDirectGrantStatement(PolicyStatement stmt, RequestPrincipal principal,
                                                String action, String resource, Map<String, List<String>> ctx) {
        if (principal.type() != RequestPrincipal.Type.IAM || !AwsArnUtils.isArn(principal.arn())) {
            return false;
        }
        AwsArnUtils.Arn caller = AwsArnUtils.parse(principal.arn());
        if (principal.roleArn() == null && !AwsArnShapes.isIamUser(caller)
                && !AwsArnShapes.isSessionPrincipal(caller)) {
            return false;
        }
        String callerArn = principal.arn();
        String principalArn = principal.roleArn() != null
                ? principal.roleArn() : AwsArnShapes.assumedRoleToRoleArn(callerArn).orElse(callerArn);
        if (stmt.getPrincipals() == null) {
            return false;
        }
        boolean directMatch = false;
        for (Map.Entry<String, List<String>> entry : stmt.getPrincipals().entrySet()) {
            String type = entry.getKey();
            List<String> patterns = entry.getValue();
            if (patterns == null || patterns.isEmpty()) {
                continue;
            }
            if ("AWS".equalsIgnoreCase(type) || "*".equals(type)) {
                for (String pattern : patterns) {
                    if (pattern.equals(callerArn)) {
                        directMatch = true;
                        break;
                    }
                    if ("*".equals(pattern) && conditionDirectlyMatchesPrincipalArn(stmt.getConditions(), principalArn)) {
                        directMatch = true;
                        break;
                    }
                }
            }
            if (directMatch) {
                break;
            }
        }
        if (!directMatch) {
            return false;
        }
        return matchesAction(stmt, action)
                && matchesResource(stmt, action, resource, ctx)
                && matchesConditions(stmt.getConditions(), ctx, policyVariables(stmt), stmt.isDeny());
    }

    private boolean conditionDirectlyMatchesPrincipalArn(Map<String, Map<String, List<String>>> conditions, String principalArn) {
        if (conditions == null || conditions.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, Map<String, List<String>>> opEntry : conditions.entrySet()) {
            String op = opEntry.getKey();
            if ("StringEquals".equalsIgnoreCase(op) || "ArnEquals".equalsIgnoreCase(op)) {
                Map<String, List<String>> fieldMap = opEntry.getValue();
                if (fieldMap != null) {
                    for (Map.Entry<String, List<String>> field : fieldMap.entrySet()) {
                        if (IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ARN).equalsIgnoreCase(field.getKey())) {
                            List<String> values = field.getValue();
                            if (values != null && values.contains(principalArn)) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    private PrincipalMatch resourceStatementMatch(PolicyStatement stmt, RequestPrincipal principal,
                                                  String action, String resource, Map<String, List<String>> ctx) {
        // A resource-policy statement with no Principal matches nothing (per AWS specification)
        if (stmt.getPrincipals() == null && stmt.getNotPrincipals() == null) {
            return PrincipalMatch.NONE;
        }
        PrincipalMatch match = principalMatch(stmt, principal);
        if (match == PrincipalMatch.NONE
                || !matchesAction(stmt, action)
                || !matchesResource(stmt, action, resource, ctx)
                || !matchesConditions(stmt.getConditions(), ctx, policyVariables(stmt), stmt.isDeny())) {
            return PrincipalMatch.NONE;
        }
        return match;
    }

    /**
     * A {@code NotPrincipal} statement applies to every caller it does not spare. A {@code
     * Principal} the statement carries decides it instead, naming nobody included, and an element
     * that names nobody carves nobody out, so the statement covers no caller.
     */
    private PrincipalMatch principalMatch(PolicyStatement stmt, RequestPrincipal principal) {
        Map<String, List<String>> principals = stmt.getPrincipals();
        if (principals != null) {
            return matchAnyPrincipal(principals, principal);
        }
        Map<String, List<String>> notPrincipals = stmt.getNotPrincipals();
        if (notPrincipals == null || notPrincipals.isEmpty()) {
            return PrincipalMatch.NONE;
        }
        boolean spared = stmt.isDeny()
                ? sparedFromDeny(notPrincipals, principal)
                : matchAnyPrincipal(notPrincipals, principal) != PrincipalMatch.NONE;
        return spared ? PrincipalMatch.NONE : PrincipalMatch.CALLER;
    }

    /**
     * Whether a Deny's {@code NotPrincipal} spares the caller. The IAM User Guide ("AWS JSON policy
     * elements: NotPrincipal") says it "will always deny any IAM principal that has a permissions
     * boundary policy attached, regardless of the values specified", and that AWS may check the
     * caller's account before the caller, so a list naming a user or role without its account "might
     * deny access to the entire account". Floci takes that reading: an IAM caller is spared only when
     * the list names its account and the caller itself, user, role or role session, or only its
     * account when the caller is the account root. Anyone else is spared when the list names it.
     */
    private boolean sparedFromDeny(Map<String, List<String>> notPrincipals, RequestPrincipal principal) {
        if (principal.type() != RequestPrincipal.Type.IAM || principal.arn() == null) {
            return matchAnyPrincipal(notPrincipals, principal) != PrincipalMatch.NONE;
        }
        if (principal.permissionsBoundary()) {
            return false;
        }
        boolean accountNamed = false;
        boolean callerNamed = false;
        for (Map.Entry<String, List<String>> entry : notPrincipals.entrySet()) {
            List<String> patterns = entry.getValue() == null ? List.of() : entry.getValue();
            for (String pattern : patterns) {
                PrincipalMatch match = matchAnyPrincipal(Map.of(entry.getKey(), List.of(pattern)), principal);
                if (match == PrincipalMatch.CALLER && "*".equals(pattern)) {
                    return true;
                }
                accountNamed |= match == PrincipalMatch.ACCOUNT;
                callerNamed |= match == PrincipalMatch.CALLER;
            }
        }
        return accountNamed && (callerNamed || ROOT_PRINCIPAL_ARN.matcher(principal.arn()).matches());
    }

    /**
     * Matches a statement's {@code Principal} (or {@code NotPrincipal}) map against a typed caller.
     * {@code "*"} matches anyone. {@code {"AWS": "*"}} matches IAM identities and services alike,
     * which policies AWS writes itself rely on (an FIS Deny pausing DynamoDB replication names the
     * replication service that way), and an anonymous caller too: the IAM User Guide says "For
     * anonymous users, the following elements are equivalent", {@code "Principal": "*"} and
     * {@code "Principal" : { "AWS" : "*" }}. Any other {@code AWS} entry names IAM identities only, and a
     * role session matches the role it assumed through that role's own ARN, path included.
     * {@code Service} names one service exactly; {@code {"Service": "*"}} is not a form AWS accepts
     * and matches nothing. {@code CanonicalUser}, which S3 bucket policies accept, names an account
     * by its S3 canonical user ID, the 64-hex value S3 reports as owner and ACL grantee, and matches
     * the IAM identities of that account as an account principal does. The account ID itself still
     * matches, for policies written when Floci reported the account as the canonical ID.
     * {@code Federated} and any other type name callers this evaluator never sees, and so match
     * nothing, rather than being compared with an IAM ARN. An entry naming the caller itself wins
     * over one naming only its account.
     */
    private PrincipalMatch matchAnyPrincipal(Map<String, List<String>> principals, RequestPrincipal principal) {
        PrincipalMatch strongest = PrincipalMatch.NONE;
        for (Map.Entry<String, List<String>> entry : principals.entrySet()) {
            String type = entry.getKey();
            List<String> patterns = entry.getValue();
            if (patterns == null || patterns.isEmpty()) {
                continue;
            }
            if ("*".equals(type)) {
                for (String pattern : patterns) {
                    if ("*".equals(pattern)) {
                        return PrincipalMatch.CALLER;
                    }
                    if (principal.type() == RequestPrincipal.Type.IAM && principal.arn() != null
                            && globMatches(pattern, principal.arn())) {
                        return PrincipalMatch.CALLER;
                    }
                }
            } else if ("AWS".equalsIgnoreCase(type)) {
                if (patterns.contains("*")) {
                    return PrincipalMatch.CALLER;
                }
                if (principal.type() == RequestPrincipal.Type.IAM && principal.arn() != null) {
                    PrincipalMatch match = matchAwsPrincipal(patterns, principal);
                    if (match == PrincipalMatch.CALLER) {
                        return match;
                    }
                    if (match == PrincipalMatch.ACCOUNT) {
                        strongest = match;
                    }
                }
            } else if ("Service".equalsIgnoreCase(type)) {
                if (principal.type() == RequestPrincipal.Type.SERVICE && principal.servicePrincipal() != null) {
                    for (String pattern : patterns) {
                        if (!"*".equals(pattern) && principal.isService(pattern)) {
                            return PrincipalMatch.CALLER;
                        }
                    }
                }
            } else if ("CanonicalUser".equalsIgnoreCase(type)) {
                if (principal.type() == RequestPrincipal.Type.IAM && principal.arn() != null) {
                    String accountId = extractAccountId(principal.arn());
                    if (accountId != null && (patterns.contains(AwsCanonicalUserId.forAccount(accountId))
                            || patterns.contains(accountId))) {
                        strongest = PrincipalMatch.ACCOUNT;
                    }
                }
            }
        }
        return strongest;
    }

    private PrincipalMatch matchAwsPrincipal(List<String> patterns, RequestPrincipal principal) {
        String principalArn = principal.arn();
        String accountId = extractAccountId(principalArn);
        String roleArn = principal.roleArn() != null
                ? principal.roleArn()
                : AwsArnShapes.assumedRoleToRoleArn(principalArn).orElse(null);
        PrincipalMatch strongest = PrincipalMatch.NONE;
        for (String pattern : patterns) {
            if (pattern.matches("\\d{12}")) {
                if (pattern.equals(accountId)) {
                    strongest = PrincipalMatch.ACCOUNT;
                }
            } else if (ROOT_PRINCIPAL_ARN.matcher(pattern).matches()) {
                // An account id is scoped to its partition: arn:aws-cn:iam::123:root names
                // the China account 123, which is not the commercial account 123.
                AwsArnUtils.Arn root = AwsArnUtils.parse(pattern);
                if (root.accountId().equals(accountId)
                        && root.partition().equals(AwsArnUtils.parse(principalArn).partition())) {
                    strongest = PrincipalMatch.ACCOUNT;
                }
            } else if (globMatches(pattern, principalArn)) {
                return PrincipalMatch.CALLER;
            } else if (roleArn != null && globMatches(pattern, roleArn)) {
                return PrincipalMatch.CALLER;
            }
        }
        return strongest;
    }

    private static String extractAccountId(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return null;
        }
        String account = AwsArnUtils.parse(arn).accountId();
        return account.matches("\\d{12}") ? account : null;
    }

    private boolean matchesStatement(PolicyStatement stmt, String action, String resource,
                                      Map<String, List<String>> ctx) {
        return matchesAction(stmt, action)
                && matchesResource(stmt, action, resource, ctx)
                && matchesConditions(stmt.getConditions(), ctx, policyVariables(stmt), stmt.isDeny());
    }

    /** Whether this statement's document declares the version that gives {@code ${...}} meaning. */
    private static boolean policyVariables(PolicyStatement stmt) {
        return PolicyVariableResolver.enabledFor(stmt.getVersion());
    }

    /** Action: matches if any Action pattern matches; NotAction: matches if NO pattern matches. */
    private boolean matchesAction(PolicyStatement stmt, String action) {
        if (stmt.getActions() != null) {
            return matchesAny(stmt.getActions(), action);
        }
        if (stmt.getNotActions() != null) {
            return !matchesAny(stmt.getNotActions(), action);
        }
        return false;
    }

    /** Resource: matches if any Resource pattern matches; NotResource: matches if NO pattern matches. */
    private boolean matchesResource(PolicyStatement stmt, String action, String resource,
                                     Map<String, List<String>> ctx) {
        List<String> patterns = stmt.getResources() != null ? stmt.getResources() : stmt.getNotResources();
        if (patterns == null) {
            return false;
        }
        // Matched inside each statement, so a denial, NotResource and a caller's ceilings keep their precedence.
        boolean matched = matchesAnyResource(patterns, resource, ctx, policyVariables(stmt))
                || RequestResources.otherPolicyArn(action, resource)
                .filter(other -> matchesAnyResource(patterns, other, ctx, policyVariables(stmt))).isPresent();
        return stmt.getResources() != null ? matched : !matched;
    }

    /**
     * Glob over the Resource or NotResource patterns, with each pattern's policy variables
     * resolved first. A pattern holding a variable with no value matches nothing, which the user
     * guide states for both elements: "the resource that includes a policy variable with no value
     * will not match any resource". In NotResource that reads the other way round, since a
     * pattern matching no resource excludes none, so the statement covers every resource.
     */
    private boolean matchesAnyResource(List<String> patterns, String resource,
                                        Map<String, List<String>> ctx, boolean policyVariables) {
        if (!policyVariables) {
            return matchesAny(patterns, resource);
        }
        if (resource == null) {
            return false;
        }
        for (String pattern : patterns) {
            String resolved = PolicyVariableResolver.resolveResourcePattern(pattern, ctx).orElse(null);
            if (resolved != null && globMatchesHelper(resolved, resource, true)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Case-sensitive glob over the given patterns. Action names are case-insensitive on AWS, so
     * both sides arrive lowercased: the patterns at parse time and the request action once per
     * evaluation. Resource ARNs are case-sensitive on AWS and are compared as written.
     */
    private boolean matchesAny(List<String> patterns, String value) {
        if (patterns == null || value == null) {
            return false;
        }
        for (String pattern : patterns) {
            if (globMatchesHelper(pattern, value)) {
                return true;
            }
        }
        return false;
    }

    private static String lowercase(String value) {
        return value == null ? null : value.toLowerCase();
    }

    // -----------------------------------------------------------------------
    // Condition evaluation (Phase 4)
    // -----------------------------------------------------------------------

    /**
     * Evaluates the {@code Condition} element of the statement {@code statement} against a request context, with the
     * same operator semantics as every other policy this class reads, reading its {@code Effect} as they do
     * ({@link Spellings}). For policies this class
     * does not match statements for itself: trust policies carry no {@code Resource} element, so
     * {@link AssumeRolePolicyEvaluator} matches their principal and action and asks here for the
     * condition. {@code policyVersion} is that document's own {@code Version} element, since a
     * {@code ${...}} is only a policy variable under the version that introduced them.
     */
    boolean conditionMatches(JsonNode statement, Map<String, List<String>> conditionCtx,
                             String policyVersion) {
        return matchesConditions(parseConditions(statement.get("Condition")), normalizeConditionContext(conditionCtx),
                PolicyVariableResolver.enabledFor(policyVersion), TrustPolicyStatements.denies(statement));
    }

    /**
     * Evaluates all condition blocks. AND between blocks, OR within each block's value list.
     * Returns true if ALL blocks pass (or there are no conditions); a block whose operator Floci does not evaluate
     * never passes. {@code deny} says the statement is a Deny, which decides how a key the request spells more than
     * one way is read ({@link Spellings}): every comparison of a key, across all its blocks, reads the same spelling,
     * an Allow's holding for every spelling and a Deny's for at least one.
     */
    private boolean matchesConditions(Map<String, Map<String, List<String>>> conditions,
                                       Map<String, List<String>> ctx, boolean policyVariables, boolean deny) {
        if (conditions == null || conditions.isEmpty()) {
            return true;
        }
        Map<String, List<KeyComparison>> comparisonsByKey = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, List<String>>> block : conditions.entrySet()) {
            if (!isSupportedConditionOperator(block.getKey())) {
                return false;
            }
            ParsedOperator parsed = parseOperator(block.getKey());
            boolean substitute = policyVariables && VARIABLE_CONDITION_OPERATORS.contains(parsed.baseOp());
            block.getValue().forEach((key, condValues) -> comparisonsByKey
                    .computeIfAbsent(key.toLowerCase(Locale.ROOT), lowered -> new ArrayList<>())
                    .add(new KeyComparison(parsed, condValues, substitute)));
        }
        for (Map.Entry<String, List<KeyComparison>> key : comparisonsByKey.entrySet()) {
            Predicate<List<String>> holds = ctxValues -> key.getValue().stream().allMatch(comparison ->
                    keyHolds(comparison.parsed(), comparison.condValues(), ctxValues, ctx, comparison.substitute()));
            List<List<String>> spellings = Spellings.of(ctx.get(key.getKey()));
            if (deny ? spellings.stream().noneMatch(holds) : !spellings.stream().allMatch(holds)) {
                return false;
            }
        }
        return true;
    }

    /** One operator's comparison of one condition key, {@code substitute} saying its values take policy variables. */
    private record KeyComparison(ParsedOperator parsed, List<String> condValues, boolean substitute) {}

    /**
     * AWS set-operator quantifier. {@code ForAllValues:} requires every value the request
     * carries for the key to match the policy; {@code ForAnyValue:} requires at least one.
     */
    private enum SetQuantifier { NONE, FOR_ALL_VALUES, FOR_ANY_VALUE }

    /** Known IAM base names, and whether this evaluator implements them. */
    private static final Map<String, Boolean> CONDITION_OPERATORS = Map.ofEntries(
            Map.entry("StringEquals", true), Map.entry("StringNotEquals", true),
            Map.entry("StringEqualsIgnoreCase", true), Map.entry("StringNotEqualsIgnoreCase", true),
            Map.entry("StringLike", true), Map.entry("StringNotLike", true),
            Map.entry("ArnEquals", true), Map.entry("ArnLike", true),
            Map.entry("ArnNotEquals", true), Map.entry("ArnNotLike", true), Map.entry("Bool", true),
            Map.entry("NumericEquals", true), Map.entry("NumericNotEquals", true),
            Map.entry("NumericLessThan", true), Map.entry("NumericLessThanEquals", true),
            Map.entry("NumericGreaterThan", true), Map.entry("NumericGreaterThanEquals", true),
            Map.entry("DateEquals", true), Map.entry("DateNotEquals", true),
            Map.entry("DateLessThan", true), Map.entry("DateLessThanEquals", true),
            Map.entry("DateGreaterThan", true), Map.entry("DateGreaterThanEquals", true),
            Map.entry("IpAddress", true), Map.entry("NotIpAddress", true),
            Map.entry("Null", true), Map.entry("BinaryEquals", true));

    /**
     * The operators a policy variable may be used with: "Conditions support variables when you
     * use string operators or ARN operators", and not Numeric, Date, Boolean, Binary, IP Address
     * or Null. With one of those, a {@code ${...}} is the text it is written as.
     */
    private static final Set<String> VARIABLE_CONDITION_OPERATORS = Set.of(
            "StringEquals", "StringNotEquals", "StringEqualsIgnoreCase", "StringNotEqualsIgnoreCase",
            "StringLike", "StringNotLike", "ArnEquals", "ArnNotEquals", "ArnLike", "ArnNotLike");

    private record ParsedOperator(SetQuantifier quantifier, String baseOp, boolean ifExists) {}

    /**
     * Splits a condition operator into its set quantifier, base operator and IfExists flag.
     * The prefix match is case-sensitive on exactly AWS's own spelling, so a mis-cased
     * "forallvalues:" stays an unknown operator instead of silently behaving like the
     * real quantifier. The IfExists strip runs on what is left, so
     * "ForAnyValue:StringEqualsIfExists" composes correctly.
     */
    private static ParsedOperator parseOperator(String operator) {
        SetQuantifier quantifier = SetQuantifier.NONE;
        String rest = operator;
        if (rest.startsWith("ForAllValues:")) {
            quantifier = SetQuantifier.FOR_ALL_VALUES;
            rest = rest.substring("ForAllValues:".length());
        } else if (rest.startsWith("ForAnyValue:")) {
            quantifier = SetQuantifier.FOR_ANY_VALUE;
            rest = rest.substring("ForAnyValue:".length());
        }
        boolean ifExists = rest.endsWith("IfExists");
        String baseOp = ifExists ? rest.substring(0, rest.length() - "IfExists".length()) : rest;
        return new ParsedOperator(quantifier, baseOp, ifExists);
    }

    /**
     * Returns whether {@link #evaluate} understands a condition operator, including its
     * {@code ForAllValues:}/{@code ForAnyValue:} prefix and {@code IfExists} suffix. An unknown
     * operator never matches, which silently disables a Deny, so callers that must fail closed
     * on a malformed policy check this first.
     */
    public static boolean isSupportedConditionOperator(String operator) {
        ParsedOperator parsed = parseOperator(operator);
        if ("Null".equals(parsed.baseOp())) {
            return !parsed.ifExists() && parsed.quantifier() == SetQuantifier.NONE;
        }
        return Boolean.TRUE.equals(CONDITION_OPERATORS.get(parsed.baseOp()));
    }

    /** Recognizes the parsed IAM name without promising that this evaluator implements it. */
    public static boolean isKnownConditionOperator(String operator) {
        return CONDITION_OPERATORS.containsKey(parseOperator(operator).baseOp());
    }

    /** The invalid Null modifier combination, including an optional set-operator prefix. */
    public static boolean isNullConditionOperatorWithIfExists(String operator) {
        ParsedOperator parsed = parseOperator(operator);
        return "Null".equals(parsed.baseOp()) && parsed.ifExists();
    }

    /**
     * Combines the policy's condition values for a single request value. Positive operators
     * OR — the request value may match any listed value. Negated operators AND — the request
     * value must differ from every listed value, which is AWS's documented rule for a
     * multi-valued negated condition and the deny-list idiom for keys such as
     * {@code dynamodb:Attributes} ({@code ForAllValues:StringNotEquals}).
     */
    private boolean matchesCondValues(String baseOp, String ctxValue, List<String> condValues,
                                       Map<String, List<String>> ctx, boolean policyVariables) {
        if (isNegatedOperator(baseOp)) {
            for (String condValue : condValues) {
                if (!matchesCondValue(baseOp, ctxValue, condValue, ctx, policyVariables)) {
                    return false;
                }
            }
            return true;
        }
        for (String condValue : condValues) {
            if (matchesCondValue(baseOp, ctxValue, condValue, ctx, policyVariables)) {
                return true;
            }
        }
        return false;
    }

    /**
     * One policy value against one request value, with the policy value's variables resolved
     * first. A value holding a variable with nothing to resolve to is effectively null: there is
     * "no equal or like value", so a positive operator does not match, while an inverted one does,
     * the request value being neither equal to nor like a null.
     */
    private boolean matchesCondValue(String baseOp, String ctxValue, String condValue,
                                      Map<String, List<String>> ctx, boolean policyVariables) {
        String resolved = condValue;
        if (policyVariables) {
            resolved = PolicyVariableResolver.resolveValue(condValue, ctx).orElse(null);
            if (resolved == null) {
                return isNegatedOperator(baseOp);
            }
        }
        return evaluateSingleCondition(baseOp, ctxValue, resolved, policyVariables);
    }

    private static boolean isNegatedOperator(String baseOp) {
        return switch (baseOp) {
            case "StringNotEquals", "StringNotEqualsIgnoreCase", "StringNotLike",
                 "ArnNotEquals", "ArnNotLike", "NumericNotEquals", "DateNotEquals",
                 "NotIpAddress" -> true;
            default -> false;
        };
    }

    /**
     * Whether one operator's comparison of a key holds for the values {@code ctxValues} the request context has for
     * it, null when it has none.
     */
    private boolean keyHolds(ParsedOperator parsed, List<String> condValues, List<String> ctxValues,
                             Map<String, List<String>> ctx, boolean substitute) {
        String baseOp = parsed.baseOp();
        if (ctxValues == null) {
            if ("Null".equalsIgnoreCase(baseOp)) {
                // Null: {key: "true"} → key must be absent → pass when any condValue is "true"
                return condValues.stream().anyMatch("true"::equalsIgnoreCase);
            }
            // A key missing passes under IfExists and ForAllValues. A negated operator asks for the key not to
            // match, and an absent key matches nothing, so the condition holds (IAM User Guide, condition
            // operators). The set operators keep their own rule for an absent key. Anything else fails.
            return parsed.ifExists()
                    || parsed.quantifier() == SetQuantifier.FOR_ALL_VALUES
                    || parsed.quantifier() == SetQuantifier.NONE && isNegatedOperator(baseOp);
        }

        if ("Null".equalsIgnoreCase(baseOp)) {
            // Key is present. An empty set counts as nonexistent for Null, matching AWS,
            // so the Null:{key:"false"} guard that policies pair with ForAllValues still
            // blocks a vacuous match. Null:{key:"true"} passes only when effectively absent.
            boolean expectAbsent = condValues.stream().anyMatch("true"::equalsIgnoreCase);
            return expectAbsent == ctxValues.isEmpty();
        }

        return switch (parsed.quantifier()) {
            // Every request value must match at least one policy value. An empty set
            // matches vacuously, which is why real policies pair ForAllValues with a
            // Null:{key:"false"} guard.
            case FOR_ALL_VALUES -> ctxValues.stream()
                    .allMatch(ctxValue -> matchesCondValues(baseOp, ctxValue, condValues, ctx, substitute));
            // At least one request value must match. An empty set never matches.
            case FOR_ANY_VALUE -> ctxValues.stream()
                    .anyMatch(ctxValue -> matchesCondValues(baseOp, ctxValue, condValues, ctx, substitute));
            // A bare operator against a multi-valued key is a policy authoring error in
            // AWS; mirror that by comparing only the first value.
            case NONE -> !ctxValues.isEmpty()
                    && matchesCondValues(baseOp, ctxValues.getFirst(), condValues, ctx, substitute);
        };
    }


    /**
     * One comparison. {@code escapes} says the policy value came back from substitution, which is
     * the only way a {@link PolicyVariableResolver#ESCAPE} marker can be in it: the glob operators
     * then read the marker themselves, while the operators comparing whole strings collapse it
     * first. Without substitution no marker is honoured, so one written into a document is the
     * character it is and cannot narrow the comparison.
     */
    private boolean evaluateSingleCondition(String operator, String ctxValue, String condValue,
                                             boolean escapes) {
        String plain = escapes ? PolicyVariableResolver.literal(condValue) : condValue;
        return switch (operator) {
            case "StringEquals"              -> ctxValue.equals(plain);
            case "StringNotEquals"           -> !ctxValue.equals(plain);
            case "StringEqualsIgnoreCase"    -> ctxValue.equalsIgnoreCase(plain);
            case "StringNotEqualsIgnoreCase" -> !ctxValue.equalsIgnoreCase(plain);
            case "StringLike"                -> globMatches(condValue, ctxValue, true, escapes);
            case "StringNotLike"             -> !globMatches(condValue, ctxValue, true, escapes);
            case "ArnEquals", "ArnLike"      -> matchesArnCondition(condValue, ctxValue, escapes);
            case "ArnNotEquals", "ArnNotLike"-> !matchesArnCondition(condValue, ctxValue, escapes);
            case "Bool"                      -> Boolean.parseBoolean(condValue) == Boolean.parseBoolean(ctxValue);
            case "NumericEquals"             -> compareNumeric(ctxValue, condValue, order -> order == 0);
            case "NumericNotEquals"          -> compareNumeric(ctxValue, condValue, order -> order != 0);
            case "NumericLessThan"           -> compareNumeric(ctxValue, condValue, order -> order < 0);
            case "NumericLessThanEquals"     -> compareNumeric(ctxValue, condValue, order -> order <= 0);
            case "NumericGreaterThan"        -> compareNumeric(ctxValue, condValue, order -> order > 0);
            case "NumericGreaterThanEquals"  -> compareNumeric(ctxValue, condValue, order -> order >= 0);
            case "DateEquals"                -> compareDates(ctxValue, condValue, order -> order == 0);
            case "DateNotEquals"             -> compareDates(ctxValue, condValue, order -> order != 0);
            case "DateLessThan"              -> compareDates(ctxValue, condValue, order -> order < 0);
            case "DateLessThanEquals"        -> compareDates(ctxValue, condValue, order -> order <= 0);
            case "DateGreaterThan"           -> compareDates(ctxValue, condValue, order -> order > 0);
            case "DateGreaterThanEquals"     -> compareDates(ctxValue, condValue, order -> order >= 0);
            case "IpAddress"                 -> matchesIpAddress(condValue, ctxValue);
            case "NotIpAddress"              -> !matchesIpAddress(condValue, ctxValue);
            case "BinaryEquals"              -> binaryEquals(ctxValue, condValue);
            default -> {
                LOG.warnv("Unsupported condition operator: {0} — treating as no-match", operator);
                yield false;
            }
        };
    }

    /**
     * IAM's binary comparison, "byte for byte against a base-64 encoded representation of the binary value in the
     * policy": both sides are read as the bytes they encode, so a side encoding none never matches. What encodes bytes
     * is their standard base64, padding included, as DynamoDB's guide requires of a binary partition key's value.
     */
    private static boolean binaryEquals(String ctxValue, String condValue) {
        byte[] reached = binary(ctxValue);
        byte[] stated = binary(condValue);
        return reached != null && stated != null && Arrays.equals(reached, stated);
    }

    /** The bytes {@code text} is the standard base64 of, or null when it is no such encoding. */
    private static byte[] binary(String text) {
        if (text == null) {
            return null;
        }
        String body = text.trim();
        try {
            byte[] bytes = Base64.getDecoder().decode(body);
            return Base64.getEncoder().encodeToString(bytes).equals(body) ? bytes : null;
        } catch (IllegalArgumentException ignored) {
            // Not base64 at all: it encodes nothing, so it matches no binary value.
            return null;
        }
    }

    /**
     * Compares exactly, so integers beyond a double's precision stay distinct. A value that
     * does not parse never satisfies the operator, so it cannot pass as equal.
     */
    private static boolean compareNumeric(String ctxValue, String condValue, IntPredicate test) {
        if (ctxValue == null || condValue == null) {
            return false;
        }
        try {
            return test.test(new BigDecimal(ctxValue.trim()).compareTo(new BigDecimal(condValue.trim())));
        } catch (NumberFormatException e) {
            LOG.debugv("Numeric condition on non-numeric value {0} vs {1}: no match", ctxValue, condValue);
            return false;
        }
    }

    /** A value that does not parse as a date never satisfies the operator. */
    private static boolean compareDates(String ctxValue, String condValue, IntPredicate test) {
        if (ctxValue == null || condValue == null) {
            return false;
        }
        try {
            return test.test(parseConditionDate(ctxValue).compareTo(parseConditionDate(condValue)));
        } catch (DateTimeException | ArithmeticException | NumberFormatException e) {
            LOG.debugv("Date condition on non-date value {0} vs {1}: no match", ctxValue, condValue);
            return false;
        }
    }

    /**
     * Reads epoch seconds or a W3C ISO 8601 profile date: {@code YYYY-MM}, {@code YYYY-MM-DD},
     * or a date-time with or without seconds and fraction. A bare {@code YYYY} is read as epoch
     * seconds, as the two forms cannot be told apart. Dates without a time start at midnight UTC.
     */
    private static Instant parseConditionDate(String value) {
        String trimmed = value.trim();
        if (EPOCH_SECONDS.matcher(trimmed).matches()) {
            return Instant.ofEpochSecond(Long.parseLong(trimmed));
        }
        if (trimmed.indexOf('T') >= 0 || trimmed.indexOf('t') >= 0) {
            return OffsetDateTime.parse(trimmed, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        }
        if (YEAR_MONTH.matcher(trimmed).matches()) {
            return YearMonth.parse(trimmed).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        }
        return LocalDate.parse(trimmed).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    /**
     * A policy value with a prefix is a CIDR block; one without names a single address, which AWS reads as
     * {@code /32} for IPv4 and {@code /128} for IPv6, so its spelling does not matter.
     */
    private boolean matchesIpAddress(String condValue, String ctxValue) {
        if (condValue.contains("/")) {
            return CidrCanonicalizer.contains(condValue, ctxValue);
        }
        return CidrCanonicalizer.sameAddress(condValue, ctxValue);
    }

    // -----------------------------------------------------------------------
    // Glob matching (case-insensitive, supports * and ?)
    // -----------------------------------------------------------------------

    /**
     * Case-insensitive glob matching supporting {@code *} (any sequence) and {@code ?} (any char).
     */
    public static boolean globMatches(String pattern, String value) {
        return globMatches(pattern, value, false, false);
    }

    public static boolean caseSensitiveGlobMatches(String pattern, String value) {
        return globMatches(pattern, value, true, false);
    }

    /**
     * One glob, with {@code caseSensitive} choosing how the characters compare and
     * {@code escapes} saying whether a {@link PolicyVariableResolver#ESCAPE} marker in the pattern
     * protects the character behind it. Only a pattern that came back from substitution carries a
     * marker, so every other caller leaves escapes off and a marker written into a policy is just
     * a character.
     */
    private static boolean globMatches(String pattern, String value, boolean caseSensitive,
                                        boolean escapes) {
        if (pattern == null || value == null) {
            return false;
        }
        return caseSensitive
                ? globMatchesHelper(pattern, value, escapes)
                : globMatchesHelper(pattern.toLowerCase(), value.toLowerCase(), escapes);
    }

    public static boolean matchesArnCondition(String pattern, String value) {
        return matchesArnCondition(pattern, value, false);
    }

    private static boolean matchesArnCondition(String pattern, String value, boolean escapes) {
        if (pattern == null || value == null) {
            return false;
        }
        // The resource component may itself contain colons (for example Lambda qualifiers).
        String[] patternComponents = pattern.split(":", 6);
        String[] valueComponents = value.split(":", 6);
        if (patternComponents.length != 6 || valueComponents.length != 6) {
            return false;
        }
        for (int i = 0; i < patternComponents.length; i++) {
            if (!globMatches(patternComponents[i], valueComponents[i], true, escapes)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Matches {@code pattern} against {@code value}, where {@code *} is any sequence and
     * {@code ?} any single character. A character behind {@link PolicyVariableResolver#ESCAPE}
     * matches only itself, which is how {@code ${*}} and {@code ${?}} keep standing for an
     * asterisk and a question mark once they are substituted.
     */
    private static boolean globMatchesHelper(String pattern, String value) {
        return globMatchesHelper(pattern, value, false);
    }

    private static boolean globMatchesHelper(String pattern, String value, boolean escapes) {
        int patternIndex = 0;
        int valueIndex = 0;
        int starIndex = -1;
        int starValueIndex = -1;

        while (valueIndex < value.length()) {
            if (escapes && patternIndex + 1 < pattern.length()
                    && pattern.charAt(patternIndex) == PolicyVariableResolver.ESCAPE) {
                if (pattern.charAt(patternIndex + 1) == value.charAt(valueIndex)) {
                    patternIndex += 2;
                    valueIndex++;
                    continue;
                }
                if (starIndex < 0) {
                    return false;
                }
                patternIndex = starIndex + 1;
                valueIndex = ++starValueIndex;
            } else if (patternIndex < pattern.length() && pattern.charAt(patternIndex) == '*') {
                starIndex = patternIndex++;
                starValueIndex = valueIndex;
            } else if (patternIndex < pattern.length()
                    && (pattern.charAt(patternIndex) == '?' || pattern.charAt(patternIndex) == value.charAt(valueIndex))) {
                patternIndex++;
                valueIndex++;
            } else if (starIndex >= 0) {
                patternIndex = starIndex + 1;
                valueIndex = ++starValueIndex;
            } else {
                return false;
            }
        }
        while (patternIndex < pattern.length() && pattern.charAt(patternIndex) == '*') {
            patternIndex++;
        }
        return patternIndex == pattern.length();
    }

    // -----------------------------------------------------------------------
    // Policy document parsing
    // -----------------------------------------------------------------------

    /**
     * Whether {@code document} reads as an IAM policy document at all: a value that parses as a
     * JSON object and carries the element the grammar requires of every policy, {@code Statement},
     * "the main element for a policy. This element is required."
     *
     * <p>Only a document a request SUPPLIED is asked this. An operation taking one takes "the
     * complete, valid JSON text of an IAM policy", so a value that is not one is an input the
     * operation answers rather than a document the evaluation reads nothing out of. A document
     * already stored is read by {@link #parseAll} instead, which contributes no statements for one
     * it cannot parse and leaves the decision to the rest: a policy the account accepted once must
     * not make every later call fail.
     */
    public boolean readsAsPolicyDocument(String document) {
        // One reader of the grammar rather than two: the writes hold a document to this same
        // top-level shape and need to know which way it failed in order to word their refusal, so
        // the reading lives in IamPolicyDocuments and this is its boolean face. A stored document
        // carrying the same text is logged where it is parsed, in parseUncached.
        return IamPolicyDocuments.readsAsPolicyDocument(document);
    }

    /** Each document's parse, in order and position for position, so a statement can be located. */
    private List<CachedDocument> parseEach(List<String> documents) {
        return parseEach(documents, false);
    }

    /** Each document parsed, as an identity-based policy reads it where {@code identityBased}. */
    private List<CachedDocument> parseEach(List<String> documents, boolean identityBased) {
        List<CachedDocument> result = new ArrayList<>();
        if (documents != null) {
            for (String doc : documents) {
                result.add(parseDocument(doc, identityBased));
            }
        }
        return result;
    }

    private List<PolicyStatement> parseAll(List<String> documents) {
        return parseAllTracked(documents).statements();
    }

    /**
     * Parses every document through {@link #parseEach} and flattens the statements, skipping (and
     * logging) any that fails, and reports whether any did. Callers that can safely ignore a
     * broken document use {@link #parseAll}; SCP evaluation reads {@code anyFailed} so the ceiling
     * can fail closed, and keeps the documents so a statement can be located.
     */
    private ParsedDocuments parseAllTracked(List<String> documents) {
        List<CachedDocument> parsed = parseEach(documents);
        List<PolicyStatement> statements = new ArrayList<>();
        boolean anyFailed = false;
        for (CachedDocument document : parsed) {
            statements.addAll(document.statements());
            anyFailed |= document.failed();
        }
        return new ParsedDocuments(parsed, statements, anyFailed);
    }

    private record ParsedDocuments(List<CachedDocument> documents, List<PolicyStatement> statements,
                                   boolean anyFailed) {
    }

    private CachedDocument parseDocument(String document) {
        return parseDocument(document, false);
    }

    /**
     * The document's parse, as an identity-based policy reads it where {@code identityBased}: each incomplete ARN its
     * statements name completed (IamIncompleteArns). That reading is made from the document's one parse, so a
     * document read both ways, an administrator's policy that is also a service control policy, is parsed once.
     */
    private CachedDocument parseDocument(String document, boolean identityBased) {
        if (document == null) {
            return parseUncached(null);
        }
        CachedDocument parsed = cached(cachedDocuments, document, this::parseUncached);
        if (!identityBased || parsed.failed()) {
            return parsed;
        }
        return cached(completedDocuments, document, ignored -> completed(parsed));
    }

    private static CachedDocument cached(ConcurrentHashMap<String, CachedDocument> cache, String document,
                                         Function<String, CachedDocument> reading) {
        CachedDocument cached = cache.get(document);
        if (cached != null) {
            return cached;
        }
        CachedDocument read = reading.apply(document);
        if (cache.size() >= MAX_CACHED_DOCUMENTS) {
            cache.clear();
        }
        cache.put(document, read);
        return read;
    }

    /** {@code parsed} with each incomplete ARN in its resource elements completed, and nothing else changed. */
    private static CachedDocument completed(CachedDocument parsed) {
        List<PolicyStatement> statements = new ArrayList<>();
        for (PolicyStatement statement : parsed.statements()) {
            statements.add(statement.withResources(completed(statement.getResources()),
                    completed(statement.getNotResources())));
        }
        return new CachedDocument(List.copyOf(statements), parsed.positions(), false);
    }

    private static List<String> completed(List<String> patterns) {
        return patterns == null ? null : IamIncompleteArns.completed(patterns);
    }

    private CachedDocument parseUncached(String document) {
        try {
            return new CachedDocument(List.copyOf(parseStatements(document)),
                    PolicyStatementPositions.of(document), false);
        } catch (Exception e) {
            LOG.warnv("Failed to parse policy document: {0}", e.getMessage());
            return new CachedDocument(List.of(), List.of(), true);
        }
    }

    /**
     * One parsed document: its statements, and where each of them sits in the document's text,
     * position for position, so a result can report the statement that decided it.
     */
    private record CachedDocument(List<PolicyStatement> statements,
                                  List<PolicyStatementPositions.Span> positions, boolean failed) {

        /** Where statement {@code index} sits, or null for a document whose text was not read. */
        PolicyStatementPositions.Span positionOf(int index) {
            return index >= 0 && index < positions.size() ? positions.get(index) : null;
        }
    }

    private List<PolicyStatement> parseStatements(String document) throws Exception {
        JsonNode root = objectMapper.readTree(document);
        JsonNode stmtNode = root.path("Statement");
        String version = JsonNodes.asText(root.path("Version"), null);
        List<PolicyStatement> result = new ArrayList<>();
        if (stmtNode.isArray()) {
            for (JsonNode s : stmtNode) {
                result.add(parseStatement(s, version));
            }
        } else if (stmtNode.isObject()) {
            result.add(parseStatement(stmtNode, version));
        }
        return result;
    }

    private PolicyStatement parseStatement(JsonNode stmt, String version) {
        // A statement states one of the two effects the policy language defines or it states
        // nothing. An Effect that is absent, is not a string, or names neither is read as neither:
        // the statement grants nothing, denies nothing, and leaves the request to the rest of the
        // document. Reading an absent Effect as an Allow would grant on a statement that describes
        // no permission. The two words are the words themselves, "The Effect value is case
        // sensitive" (IAM User Guide, "AWS JSON policy elements: Effect"), which is the comparison
        // IamPolicyDocuments makes of a document being written, so "allow" states nothing here
        // rather than granting what no write of this package would have stored.
        String effect = stmt.path("Effect").isString() ? JsonNodes.asText(stmt.get("Effect")) : "";
        Map<String, List<String>> principals = parsePrincipals(stmt.get("Principal"));
        Map<String, List<String>> notPrincipals = parsePrincipals(stmt.get("NotPrincipal"));
        // Action names are case-insensitive on AWS, so they are lowercased once here instead of
        // on every request. Resource ARNs are case-sensitive on AWS and are kept as written.
        List<String> actions     = lowercaseAll(patternValues(stmt.get("Action")));
        List<String> notActions  = lowercaseAll(patternValues(stmt.get("NotAction")));
        List<String> resources   = patternValues(stmt.get("Resource"));
        List<String> notResources= patternValues(stmt.get("NotResource"));
        Map<String, Map<String, List<String>>> conditions = parseConditions(stmt.get("Condition"));
        return new PolicyStatement(
                effect,
                principals,
                notPrincipals,
                actions.isEmpty()     ? null : actions,
                notActions.isEmpty()  ? null : notActions,
                resources.isEmpty()   ? null : resources,
                notResources.isEmpty()? null : notResources,
                conditions,
                version,
                stmt.path("Sid").isString() ? JsonNodes.asText(stmt.get("Sid")) : null);
    }

    /**
     * The callers a {@code Principal} or {@code NotPrincipal} element names, by principal type.
     * Each of them is written as a {@code <principal_id_string>}, so an entry that is no string
     * names nobody, as {@link #patternValues} reads the action and resource patterns beside it. An
     * element naming nobody at all is no principal element rather than one naming an empty list,
     * which the typed spelling already came to by dropping a type whose entries named nobody and
     * the string and list spellings are read the same way here.
     *
     * <p>Where it tells is {@code NotPrincipal}, the element whose statement covers every caller it
     * does not name: one naming nobody spared nobody, so an {@code Allow} whose {@code
     * NotPrincipal} was an empty list, or a list of entries that are no strings, granted to anyone
     * the statement otherwise covered. A statement whose principal element names nobody matches no
     * caller now, which is how a {@code NotAction} or {@code NotResource} naming nothing already
     * leaves a statement matching neither.
     *
     * <p>An element that is written and names nobody is still the element the statement carries, so
     * this answers an empty map rather than null and only an absent element answers null. A
     * statement carrying both elements is a shape the grammar does not describe, and the {@code
     * Principal} it names decides it either way, so writing that one as an empty list leaves the
     * statement matching nobody instead of handing the decision to the {@code NotPrincipal} beside
     * it.
     */
    private Map<String, List<String>> parsePrincipals(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (node.isString() || node.isArray()) {
            List<String> values = patternValues(node);
            if (!values.isEmpty()) {
                result.put("*", values);
            }
        } else if (node.isObject()) {
            node.properties().iterator().forEachRemaining(entry -> {
                List<String> values = patternValues(entry.getValue());
                if (!values.isEmpty()) {
                    result.put(entry.getKey(), values);
                }
            });
        }
        return result;
    }

    private Map<String, Map<String, List<String>>> parseConditions(JsonNode condNode) {
        if (condNode == null || condNode.isNull() || !condNode.isObject()) {
            return null;
        }
        Map<String, Map<String, List<String>>> result = new LinkedHashMap<>();
        condNode.properties().iterator().forEachRemaining(opEntry -> {
            Map<String, List<String>> kvMap = new LinkedHashMap<>();
            opEntry.getValue().properties().iterator().forEachRemaining(kvEntry -> {
                JsonNode value = kvEntry.getValue();
                kvMap.put(kvEntry.getKey(), value.isBoolean() || value.isNumber()
                        ? List.of(JsonNodes.asText(value)) : conditionValues(value));
            });
            result.put(opEntry.getKey(), kvMap);
        });
        return result.isEmpty() ? null : result;
    }

    private static List<String> lowercaseAll(List<String> values) {
        List<String> lowered = new ArrayList<>(values.size());
        for (String value : values) {
            lowered.add(value.toLowerCase());
        }
        return lowered;
    }

    /**
     * The values a pattern element names. The grammar writes each of them as a string: an action is
     * an {@code <action_string>}, a resource a {@code <resource_string>} and a principal a
     * {@code <principal_id_string>}, so an entry that is no string names no value and is left out.
     * A bare non-string element was read that way already, while a list carrying one took its text
     * for a pattern, so {@code "Resource": 123} named no resource and {@code "Resource": [123]}
     * named the pattern {@code 123}. The list is read like the bare element now.
     *
     * <p>It tells most where a pattern carves an exception out, since the element the statement
     * matches on is whichever of the two it names: a {@code NotAction} or {@code NotResource} whose
     * entries name nothing excludes nothing, and a statement excluding nothing covers every action
     * or every resource there is. Naming no value leaves the statement matching neither instead.
     */
    private static List<String> patternValues(JsonNode node) {
        return JsonNodes.strings(node);
    }

    /**
     * The values a condition element names, where a number and a boolean are values of their own:
     * the grammar's JSON rules say quotation marks "are optional for numeric and Boolean values",
     * and an operator reads what it is given as the text of the value either way. A lone number or
     * boolean is read by the caller, so what is left here is the list a key may carry.
     */
    private List<String> conditionValues(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node == null) {
            return list;
        }
        if (node.isString()) {
            list.add(JsonNodes.asText(node));
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                list.add(JsonNodes.asText(item));
            }
        }
        return list;
    }
}
