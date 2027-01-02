package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.securityhub.model.SecurityHubAutomationRule;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The automation rules of an administrator account in a Region, which also apply to its members' findings. */
@ApplicationScoped
public class AutomationRuleService implements Resettable {

    private static final String RESOURCE = "automation-rule/";

    private static final int MAX_RULES = 100;
    /** "Security Hub CSPM applies a rule with an earlier value for the UpdatedAt field first" (User Guide). */
    private static final Comparator<SecurityHubAutomationRule> IN_ORDER =
            Comparator.comparing(AutomationRuleService::position);

    private final AccountAwareStorageBackend<SecurityHubAutomationRule> rules;
    private final SecurityHubService securityHubService;
    private final RegionResolver regionResolver;
    private final RequestCallerResolver callers;
    private final Clock clock;

    /** The rules found, or changed, and the ARNs that name none. */
    public record Batch(List<SecurityHubAutomationRule> rules, List<String> unknown) {
    }

    @Inject
    public AutomationRuleService(StorageFactory storageFactory, SecurityHubService securityHubService,
                                 RegionResolver regionResolver, RequestCallerResolver callers, Clock clock) {
        this.rules = storageFactory.create("securityhub", "securityhub-automation-rules.json",
                new TypeReference<Map<String, SecurityHubAutomationRule>>() {});
        this.securityHubService = securityHubService;
        this.regionResolver = regionResolver;
        this.callers = callers;
        this.clock = clock;
    }

    static boolean isRule(String arn) {
        return AwsArnUtils.isArnFor(arn, "securityhub") && AwsArnUtils.parse(arn).resource().startsWith(RESOURCE);
    }

    public synchronized String create(String region, JsonNode request) {
        requireAdministrator(region);
        SecurityHubRequestShapes.check("CreateAutomationRule", request);
        check(request);
        if (inOrder(regionResolver.getAccountId(), region).size() >= MAX_RULES) {
            throw SecurityHubService.limitExceeded("An account can have at most " + MAX_RULES
                    + " automation rules in a Region.");
        }
        String arn = prefix(region) + UUID.randomUUID();
        String now = clock.instant().toString();
        Map<String, String> tags = request.hasNonNull("Tags") ? JsonNodes.asTextMap(request.get("Tags")) : Map.of();
        rules.put(arn, new SecurityHubAutomationRule(arn, JsonNodes.asText(request.path("RuleName")),
                JsonNodes.asText(request.path("RuleStatus"), "ENABLED"), JsonNodes.asInt(request.path("RuleOrder"), 1),
                JsonNodes.asText(request.path("Description")), JsonNodes.asBoolean(request.path("IsTerminal"), false),
                request.get("Criteria").deepCopy(), request.get("Actions").deepCopy(), now, now,
                callers.caller().callerArn(), tags));
        return arn;
    }

    public PaginatedResult<SecurityHubAutomationRule> list(String region, Integer maxResults, String nextToken) {
        requireAdministrator(region);
        List<SecurityHubAutomationRule> byCreation = inOrder(regionResolver.getAccountId(), region).stream()
                .sorted(Comparator.comparing(AutomationRuleService::creation)).toList();
        return SecurityHubPages.page(byCreation, AutomationRuleService::creation, maxResults, nextToken,
                "ListAutomationRules:" + prefix(region));
    }

    public Batch get(String region, JsonNode request) {
        requireAdministrator(region);
        SecurityHubRequestShapes.check("BatchGetAutomationRules", request);
        return named(region, request);
    }

    public synchronized Batch update(String region, JsonNode request) {
        requireAdministrator(region);
        SecurityHubRequestShapes.check("BatchUpdateAutomationRules", request);
        JsonNode items = request.path("UpdateAutomationRulesRequestItems");
        items.forEach(AutomationRuleService::check);
        List<SecurityHubAutomationRule> updated = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (JsonNode item : items) {
            String arn = JsonNodes.asText(item.path("RuleArn"));
            Optional<SecurityHubAutomationRule> rule = find(region, arn);
            if (rule.isEmpty()) {
                unknown.add(arn);
                continue;
            }
            SecurityHubAutomationRule changed = updated(rule.get(), item, clock.instant());
            rules.put(arn, changed);
            updated.add(changed);
        }
        return new Batch(updated, unknown);
    }

    public synchronized Batch delete(String region, JsonNode request) {
        requireAdministrator(region);
        SecurityHubRequestShapes.check("BatchDeleteAutomationRules", request);
        Batch named = named(region, request);
        named.rules().forEach(rule -> rules.delete(rule.arn()));
        return named;
    }

    /** The rules that apply to the findings of the request's account: its administrator's, or its own without one. */
    FindingRules findingRules(String region) {
        return new FindingRules(inOrder(securityHubService.administratorOf(region), region).stream()
                .filter(rule -> "ENABLED".equals(rule.status())).toList());
    }

    Map<String, String> tags(String region, String arn) {
        return require(region, arn).tags();
    }

    synchronized void tag(String region, String arn, Map<String, String> tags) {
        requireAdministrator(region);
        SecurityHubAutomationRule rule = require(region, arn);
        Map<String, String> merged = new LinkedHashMap<>(rule.tags());
        merged.putAll(tags);
        SecurityHubService.validateTags(merged);
        rules.put(arn, rule.withTags(merged));
    }

    synchronized void untag(String region, String arn, List<String> keys) {
        requireAdministrator(region);
        SecurityHubAutomationRule rule = require(region, arn);
        Map<String, String> left = new LinkedHashMap<>(rule.tags());
        keys.forEach(left::remove);
        rules.put(arn, rule.withTags(left));
    }

    /** The tags of the rule {@code arn} names in the request's account, none when there is no such rule. */
    Map<String, String> storedTags(String arn) {
        return rules.get(arn).map(SecurityHubAutomationRule::tags).orElse(Map.of());
    }

    @Override
    public void clear() {
        rules.clear();
    }

    private static SecurityHubAutomationRule updated(SecurityHubAutomationRule rule, JsonNode item, Instant now) {
        return new SecurityHubAutomationRule(rule.arn(), JsonNodes.asText(item.path("RuleName"), rule.name()),
                JsonNodes.asText(item.path("RuleStatus"), rule.status()),
                JsonNodes.asInt(item.path("RuleOrder"), rule.order()),
                JsonNodes.asText(item.path("Description"), rule.description()),
                JsonNodes.asBoolean(item.path("IsTerminal"), rule.terminal()),
                item.hasNonNull("Criteria") ? item.get("Criteria").deepCopy() : rule.criteria(),
                item.hasNonNull("Actions") ? item.get("Actions").deepCopy() : rule.actions(),
                rule.createdAt(), now.toString(), rule.createdBy(), rule.tags());
    }

    /** What the shape of a rule does not say of its criteria and actions, for the ones {@code rule} gives. */
    private static void check(JsonNode rule) {
        if (rule.hasNonNull("Criteria")
                && FindingFilters.of(rule.get("Criteria"), FindingFilters.Use.AUTOMATION_RULE).isEmpty()) {
            throw SecurityHubService.invalid("Criteria must have at least one criterion.");
        }
        for (JsonNode action : rule.path("Actions")) {
            if (!action.hasNonNull("Type") || action.path("FindingFieldsUpdate").isEmpty()) {
                throw SecurityHubService.invalid("An action must have a Type and a FindingFieldsUpdate with at least"
                        + " one field.");
            }
        }
    }

    /**
     * "You can create and manage automation rules from a Security Hub CSPM administrator account only" (User Guide).
     */
    private void requireAdministrator(String region) {
        securityHubService.requireSubscribed(region);
        if (!regionResolver.getAccountId().equals(securityHubService.administratorOf(region))) {
            throw new AwsException("AccessDeniedException",
                    "Automation rules can only be managed from the Security Hub administrator account.", 403);
        }
    }

    private Batch named(String region, JsonNode request) {
        List<SecurityHubAutomationRule> found = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String arn : new LinkedHashSet<>(JsonNodes.asTexts(request.path("AutomationRulesArns")))) {
            find(region, arn).ifPresentOrElse(found::add, () -> unknown.add(arn));
        }
        return new Batch(found, unknown);
    }

    private SecurityHubAutomationRule require(String region, String arn) {
        return find(region, arn).orElseThrow(() ->
                SecurityHubService.notFound("The specified Security Hub resource was not found."));
    }

    private Optional<SecurityHubAutomationRule> find(String region, String arn) {
        return arn.startsWith(prefix(region)) ? rules.get(arn) : Optional.empty();
    }

    private List<SecurityHubAutomationRule> inOrder(String account, String region) {
        String prefix = regionResolver.buildArn("securityhub", region, account, RESOURCE);
        return rules.scanForAccount(account, arn -> arn.startsWith(prefix)).stream().sorted(IN_ORDER).toList();
    }

    /** When the rule applies: by its order, then by its last update. */
    private static String position(SecurityHubAutomationRule rule) {
        return String.format("%04d:%015d:", rule.order(), Instant.parse(rule.updatedAt()).toEpochMilli()) + rule.arn();
    }

    /** Where a list has the rule. No update moves it, so a caller reading page by page gets each rule once. */
    private static String creation(SecurityHubAutomationRule rule) {
        return String.format("%015d:", Instant.parse(rule.createdAt()).toEpochMilli()) + rule.arn();
    }

    private String prefix(String region) {
        return regionResolver.buildArn("securityhub", region, RESOURCE);
    }
}
