package io.floci.aws.services.xray;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.xray.model.XrayResourcePolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The resource policies by which an account lets services and other accounts use its X-Ray in a Region. */
@ApplicationScoped
public class XrayResourcePolicyService {

    private static final int MAX_POLICIES = 5;
    private static final int MAX_POLICY_BYTES = 5 * 1024;
    /** The revision a request gives to create a policy and never replace one. */
    private static final long NO_REVISION = 0;
    /** X-Ray's policy operations have no resource types. */
    private static final String ANY_RESOURCE = "*";

    private final AccountAwareStorageBackend<XrayResourcePolicy> policies;
    private final RequestCallerResolver callers;
    private final IamPolicyEvaluator policyEvaluator;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    // Keeps the principals a resource policy names by unique id; none outside a running emulator.
    private IamService iamService;

    @Inject
    public XrayResourcePolicyService(StorageFactory storageFactory, RequestCallerResolver callers,
                                     IamPolicyEvaluator policyEvaluator, RegionResolver regionResolver,
                                     ObjectMapper objectMapper, Clock clock, IamService iamService) {
        this(storageFactory, callers, policyEvaluator, regionResolver, objectMapper, clock);
        this.iamService = iamService;
    }

    public XrayResourcePolicyService(StorageFactory storageFactory, RequestCallerResolver callers,
                                     IamPolicyEvaluator policyEvaluator, RegionResolver regionResolver,
                                     ObjectMapper objectMapper, Clock clock) {
        this.policies = storageFactory.create(XrayService.SERVICE, "xray-resource-policies.json",
                new TypeReference<Map<String, XrayResourcePolicy>>() {});
        this.callers = callers;
        this.policyEvaluator = policyEvaluator;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    List<XrayResourcePolicy> list(JsonNode request, String region) {
        XrayRequestShapes.check("ListResourcePolicies", request);
        return inRegion(region).stream().sorted(Comparator.comparing(XrayResourcePolicy::name)).map(this::asKept)
                .toList();
    }

    /**
     * Sets the policy {@code request} names, for the caller of {@code operation}, which a policy denying the caller
     * that operation's action locks out unless the request bypasses the check.
     */
    synchronized XrayResourcePolicy put(String operation, JsonNode request, String region) {
        XrayRequestShapes.check(operation, request);
        String name = JsonNodes.asText(request.path("PolicyName"));
        String document = JsonNodes.asText(request.path("PolicyDocument"));
        if (document.getBytes(StandardCharsets.UTF_8).length > MAX_POLICY_BYTES) {
            throw new AwsException("PolicySizeLimitExceededException", "A resource policy can be at most 5 KB", 400);
        }
        if (!isPolicy(document)) {
            // AWS sends no message with the code.
            throw new AwsException("MalformedPolicyDocumentException", null, 400);
        }
        XrayResourcePolicy current = policies.get(XrayService.storageKey(region, name)).orElse(null);
        long revision = current == null ? NO_REVISION : current.revision();
        requireRevision(revision, request, "Another concurrent request has modified the resource policy " + name);
        if (current == null && inRegion(region).size() >= MAX_POLICIES) {
            throw new AwsException("PolicyCountLimitExceededException",
                    "An account can have at most " + MAX_POLICIES + " resource policies in a Region", 400);
        }
        if (!JsonNodes.asBoolean(request.path("BypassPolicyLockoutCheck"), false)
                && locksOutCaller(document, region, IamAuthorizedActions.actionFor(XrayService.SERVICE, operation))) {
            throw new AwsException("LockoutPreventionException",
                    "The new resource policy will not allow the caller of this request to call " + operation + " in "
                            + "the future.", 400);
        }
        XrayResourcePolicy policy = new XrayResourcePolicy(name, document,
                revision + 1, clock.instant(), iamService == null ? null : iamService.keptPolicyPrincipals(document));
        policies.put(XrayService.storageKey(region, name), policy);
        return asKept(policy);
    }

    /** Package-private for tests: the IAM that keeps the principals a resource policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * {@code policy} as it is shown, by the ids it keeps: a role or user deleted since by its unique id, as the IAM
     * User Guide says "the principal ID appears in resource-based policies".
     */
    private XrayResourcePolicy asKept(XrayResourcePolicy policy) {
        return iamService == null ? policy : new XrayResourcePolicy(policy.name(),
                iamService.resourcePolicyAsKept(policy.document(), policy.principalIds()), policy.revision(),
                policy.lastUpdated());
    }

    synchronized void delete(JsonNode request, String region) {
        XrayRequestShapes.check("DeleteResourcePolicy", request);
        String name = JsonNodes.asText(request.path("PolicyName"));
        String key = XrayService.storageKey(region, name);
        XrayResourcePolicy current = policies.get(key).orElseThrow(
                () -> XrayService.validation("The resource policy " + name + " does not exist."));
        requireRevision(current.revision(), request,
                "Another concurrent request has modified or deleted the resource policy " + name);
        policies.delete(key);
    }

    private static void requireRevision(long latest, JsonNode request, String message) {
        String given = JsonNodes.asText(request.path("PolicyRevisionId"), null);
        if (given != null && !given.equals(String.valueOf(latest))) {
            throw new AwsException("InvalidPolicyRevisionIdException", message, 400);
        }
    }

    private boolean isPolicy(String document) {
        try {
            JsonNode policy = objectMapper.readTree(document);
            List<JsonNode> statements = policy == null ? List.of() : PolicyDocument.statementsOf(policy);
            return !statements.isEmpty() && statements.stream().allMatch(XrayResourcePolicyService::isStatement);
        } catch (JacksonException e) {
            return false;
        }
    }

    /** Whether a statement has the elements IAM's policy grammar needs of a resource policy's. */
    private static boolean isStatement(JsonNode statement) {
        String effect = JsonNodes.asText(statement.path("Effect"), null);
        return ("Allow".equals(effect) || "Deny".equals(effect))
                && (statement.hasNonNull("Principal") || statement.hasNonNull("NotPrincipal"))
                && (statement.hasNonNull("Action") || statement.hasNonNull("NotAction"));
    }

    private boolean locksOutCaller(String document, String region, String action) {
        CallerArns caller = callers.caller();
        String account = regionResolver.getAccountId();
        Map<String, List<String>> context = new HashMap<>();
        caller.putPrincipalKeys(context);
        return policyEvaluator.evaluateResourcePolicyFor(
                List.of(ResourcePolicyProvider.withResource(objectMapper, document, ANY_RESOURCE)),
                RequestPrincipal.caller(caller), action, ANY_RESOURCE,
                IamConditionContextResolver.withGlobalContext(context, ANY_RESOURCE, region, account, account))
                == ResourcePolicyDecision.EXPLICIT_DENY;
    }

    private List<XrayResourcePolicy> inRegion(String region) {
        return policies.scan(key -> key.startsWith(XrayService.storageKey(region, "")));
    }
}
