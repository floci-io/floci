package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.organizations.model.OrganizationalUnit;
import io.floci.aws.services.organizations.model.Root;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService.TaggedResource;
import io.floci.aws.services.resourcegroupstagging.model.ComplianceSummary;
import io.floci.aws.services.resourcegroupstagging.model.RequiredTag;
import io.floci.aws.services.resourcegroupstagging.model.TagCompliance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;

/** What the tagging API reports from the effective tag policies of Organizations. */
@ApplicationScoped
public class TagPolicyService {

    private static final String TAG_POLICY = "TAG_POLICY";
    private static final String PRINCIPAL = ServicePrincipals.of("tagpolicies.tag");
    private static final int MAX_REQUIRED_TAGS = 200;
    private static final int MAX_SUMMARIES = 1000;
    private static final int DEFAULT_SUMMARIES = 100;
    private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(15);
    /** What Organizations answers for an account without an effective tag policy. */
    private static final Set<String> NO_POLICY = Set.of("AWSOrganizationsNotInUseException",
            "EffectivePolicyNotFoundException");

    /** A target of a summary, with the accounts in it. */
    private record Target(String id, String type, List<String> accounts) {
    }

    private final OrganizationsService organizations;
    private final ResourceGroupsTaggingService tagging;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final SignedMarkers markers = new SignedMarkers();

    @Inject
    public TagPolicyService(OrganizationsService organizations, ResourceGroupsTaggingService tagging,
                            RegionResolver regionResolver, ObjectMapper objectMapper, Clock clock) {
        this.organizations = organizations;
        this.tagging = tagging;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public PaginatedResult<RequiredTag> listRequiredTags(JsonNode request) {
        TaggingRequestShapes.check("ListRequiredTags", request);
        String accountId = regionResolver.getAccountId();
        return page(() -> effectivePolicy(accountId, accountId).map(TagPolicy::requiredTags).orElse(List.of()),
                RequiredTag::resourceType, request, "NextToken", MAX_REQUIRED_TAGS, MAX_REQUIRED_TAGS,
                "tag:ListRequiredTags:" + accountId);
    }

    /** The caller's effective tag policy; without one, a policy that says nothing of any tag. */
    TagPolicy callersPolicy() {
        String accountId = regionResolver.getAccountId();
        return effectivePolicy(accountId, accountId).orElseGet(this::emptyPolicy);
    }

    private TagPolicy emptyPolicy() {
        return new TagPolicy(objectMapper.createObjectNode());
    }

    /** Counts the noncompliant resources of the organization's accounts as they are now. */
    public PaginatedResult<ComplianceSummary> getComplianceSummary(JsonNode request, String region) {
        TaggingRequestShapes.check("GetComplianceSummary", request);
        String caller = regionResolver.getAccountId();
        requireTagPolicies(caller, region);
        // A token continues the same query only.
        String query = Digests.sha256Hex(caller + request.path("TargetIdFilters") + request.path("RegionFilters")
                + request.path("ResourceTypeFilters") + request.path("TagKeyFilters") + request.path("GroupBy"));
        return page(() -> summaries(caller, request), TagPolicyService::cursor, request, "PaginationToken",
                DEFAULT_SUMMARIES, MAX_SUMMARIES, "tag:GetComplianceSummary:" + query);
    }

    private List<ComplianceSummary> summaries(String caller, JsonNode request) {
        List<String> regions = texts(request.path("RegionFilters"));
        List<String> tagKeys = texts(request.path("TagKeyFilters"));
        List<String> types = texts(request.path("ResourceTypeFilters"));
        Set<String> groupBy = Set.copyOf(texts(request.path("GroupBy")));
        boolean byTarget = groupBy.contains("TARGET_ID");
        Set<String> seen = new HashSet<>();
        Map<String, List<CheckedResource>> byAccount = new HashMap<>();
        Map<Group, Long> counts = new HashMap<>();
        boolean policyFound = false;
        for (Target target : targets(caller, texts(request.path("TargetIdFilters")))) {
            for (String account : target.accounts()) {
                // An account in two of the targets, a root and a unit below it, is counted under each or once in all.
                if (!byTarget && !seen.add(account)) {
                    continue;
                }
                Optional<TagPolicy> policy = effectivePolicy(caller, account);
                if (policy.isEmpty()) {
                    continue;
                }
                policyFound = true;
                for (CheckedResource resource : byAccount.computeIfAbsent(account,
                        ignored -> checked(account, policy.get(), types))) {
                    if (!regions.isEmpty() && !regions.contains(resource.region())
                            || !tagKeys.isEmpty() && tagKeys.stream().noneMatch(resource.tagKeys()::contains)) {
                        continue;
                    }
                    counts.merge(new Group(byTarget ? target.id() : null, byTarget ? target.type() : null,
                            groupBy.contains("REGION") ? resource.region() : null,
                            groupBy.contains("RESOURCE_TYPE") ? resource.type() : null),
                            resource.compliance().compliant() ? 0L : 1L, Long::sum);
                }
            }
        }
        if (!policyFound) {
            requireAttachedPolicy(caller);
        }
        String now = clock.instant().truncatedTo(ChronoUnit.SECONDS).toString();
        return counts.entrySet().stream().map(count -> new ComplianceSummary(count.getKey().targetId(),
                count.getKey().targetIdType(), count.getKey().region(), count.getKey().resourceType(),
                count.getValue(), now)).toList();
    }

    /** What a count is of; a member the request does not group by is null. */
    private record Group(String targetId, String targetIdType, String region, String resourceType) {
    }

    /** A tagged resource of an account of the organization, compared with the account's effective tag policy. */
    record CheckedResource(String accountId, String region, String type, String arn, Set<String> tagKeys,
                           TagCompliance compliance) {
    }

    /** Every tagged resource of the organization's accounts, by account, Region and ARN. */
    List<CheckedResource> checkedResources(String caller) {
        List<CheckedResource> checked = new ArrayList<>();
        for (Target target : targets(caller, List.of())) {
            TagPolicy policy = effectivePolicy(caller, target.id()).orElseGet(this::emptyPolicy);
            checked(target.id(), policy, List.of()).stream()
                    .sorted(Comparator.comparing(CheckedResource::region).thenComparing(CheckedResource::arn))
                    .forEach(checked::add);
        }
        return checked;
    }

    private List<CheckedResource> checked(String account, TagPolicy policy, List<String> types) {
        return RequestScopes.callAs(account, () -> tagging.taggedResources(types)).stream()
                .filter(resource -> !resource.tags().isEmpty())
                .map(resource -> new CheckedResource(account, resource.region(), typeOf(resource), resource.arn(),
                        resource.tags().keySet(), policy.check(resource.types(), resource.tags()))).toList();
    }

    /** The one type a resource is counted under: the first of those it has, or its service when its ARN names none. */
    private static String typeOf(TaggedResource resource) {
        return resource.types().isEmpty() ? resource.service() : resource.types().iterator().next();
    }

    /** The targets the filters name, or every account of the organization. */
    private List<Target> targets(String caller, List<String> filters) {
        Map<String, Target> known = new TreeMap<>();
        for (OrganizationAccount account : organizations.listAccounts(caller)) {
            known.put(account.getId(), new Target(account.getId(), "ACCOUNT", List.of(account.getId())));
        }
        if (filters.isEmpty()) {
            return List.copyOf(known.values());
        }
        for (Root root : organizations.listRoots(caller)) {
            known.put(root.getId(), new Target(root.getId(), "ROOT", addUnits(caller, root.getId(), known)));
        }
        List<Target> targets = new ArrayList<>();
        for (String filter : new LinkedHashSet<>(filters)) {
            Target target = known.get(filter);
            if (target == null) {
                throw new AwsException("InvalidParameterException",
                        "The target ID " + filter + " is not in the organization.", 400);
            }
            targets.add(target);
        }
        return targets;
    }

    /** Adds each unit below {@code parent} to {@code known}, and returns the accounts in it and in those units. */
    private List<String> addUnits(String caller, String parent, Map<String, Target> known) {
        List<String> accounts = new ArrayList<>();
        organizations.listAccountsForParent(caller, parent).forEach(account -> accounts.add(account.getId()));
        for (OrganizationalUnit unit : organizations.listOrganizationalUnitsForParent(caller, parent)) {
            List<String> below = addUnits(caller, unit.getId(), known);
            known.put(unit.getId(), new Target(unit.getId(), "OU", below));
            accounts.addAll(below);
        }
        return accounts;
    }

    /** Refuses a caller or a Region that cannot evaluate the tag policies of the whole organization. */
    void requireTagPolicies(String caller, String region) {
        if (!AwsRegions.globalRegionFor(region).equals(region)) {
            throw new AwsException("InvalidParameterException", "Requested API is not available in this region.", 400);
        }
        if (!organizations.isManagementAccount(caller)) {
            throw constraint("This operation can be called only from the organization's management account.");
        }
        if (organizations.listAWSServiceAccessForOrganization(caller).stream()
                .noneMatch(access -> PRINCIPAL.equals(ServicePrincipals.canonical(access.servicePrincipal())))) {
            throw constraint("The service principal " + PRINCIPAL
                    + " must have trusted access to the organization.");
        }
    }

    void requireAttachedPolicy(String caller) {
        if (organizations.listPolicies(caller, TAG_POLICY).stream()
                .allMatch(policy -> policy.getTargets().isEmpty())) {
            throw constraint("A tag policy must be attached to the organization root, an OU or an account.");
        }
    }

    private Optional<TagPolicy> effectivePolicy(String caller, String account) {
        try {
            return Optional.of(new TagPolicy(objectMapper.readTree(
                    organizations.describeEffectivePolicy(caller, TAG_POLICY, account).policyContent())));
        } catch (AwsException e) {
            if (NO_POLICY.contains(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private <T> PaginatedResult<T> page(Supplier<List<T>> items, Function<T, String> cursorOf, JsonNode request,
                                        String tokenMember, int defaultResults, int maxResults, String scope) {
        String given = JsonNodes.asText(request.path(tokenMember), null);
        String token = given == null || given.isEmpty() ? null : given;
        String issued = token == null ? null : markers.cursorOf(token);
        // Only a token of this query can be an expired one.
        if (token != null && (issued == null || !issued.startsWith(scope + ":"))) {
            throw new AwsException("InvalidParameterException", "Invalid pagination token", 400);
        }
        int limit = request.hasNonNull("MaxResults") ? request.get("MaxResults").intValue() : defaultResults;
        return Pagination.paginateExpiring(items, cursorOf, Math.min(limit, maxResults), token, scope, clock,
                TOKEN_LIFETIME, markers, expired -> new AwsException("PaginationTokenExpiredException",
                        tokenMember + " has expired. A token is valid for 15 minutes.", 400));
    }

    private static String cursor(ComplianceSummary summary) {
        return summary.targetId() + "|" + summary.region() + "|" + summary.resourceType();
    }

    private static List<String> texts(JsonNode list) {
        return list.valueStream().map(JsonNodes::asText).toList();
    }

    private static AwsException constraint(String message) {
        return new AwsException("ConstraintViolationException", message, 400);
    }
}
