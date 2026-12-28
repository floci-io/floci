package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.model.InsightRule;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The Contributor Insights rules an account created in a Region. The rules a service creates are not among them, and
 * no rule here reads log events. The errors and most messages are the ones AWS answers, recorded in
 * github.com/aws/aws-emulator-evaluation-suite, wire/cloudwatch.
 */
@ApplicationScoped
public class InsightRuleService {

    private static final String RESOURCE_PREFIX = "insight-rule/";
    private static final int MAX_RULES = 100;
    private static final int MAX_TAGS = 50;
    private static final int MAX_PAGE = 500;

    private final StorageBackend<String, InsightRule> rules;
    private final RegionResolver regionResolver;
    private final SignedMarkers markers = new SignedMarkers();

    /** A rule of a batch that was left as it was, and why. */
    record Failure(String ruleName, String exceptionType, String code, String description) {}

    @Inject
    public InsightRuleService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this.rules = storageFactory.create("cloudwatchmetrics", "cw-insight-rules.json",
                new TypeReference<Map<String, InsightRule>>() {});
        this.regionResolver = regionResolver;
    }

    /** Creates a rule, or replaces all but the tags of the one with its name. {@code state} null means enabled. */
    synchronized void put(String name, String state, String definition, boolean applyOnTransformedLogs,
                          Map<String, String> tags, String region) {
        if (name == null) {
            throw CloudWatchMetricsException.missingParameterMessage(InsightRuleNames.MISSING);
        }
        InsightRuleNames.refusal(name).ifPresent(refusal -> {
            throw CloudWatchMetricsException.invalidParameterValue(InsightRuleNames.INVALID + ": " + refusal);
        });
        if (state != null && !state.equals("ENABLED") && !state.equals("DISABLED")) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "INVALID_STATE: RuleState must be one of (ENABLED|DISABLED).");
        }
        String schema = InsightRuleDefinition.schemaOf(definition);
        InsightRule existing = rules.get(key(region, name)).orElse(null);
        if (existing == null) {
            requireTagCount(tags);
            if (inRegion(region).size() >= MAX_RULES) {
                throw CloudWatchMetricsException.limitExceeded("TOTAL_RULES_EXCEEDED: Put would exceed the total rule "
                        + "limit of " + MAX_RULES + ".");
            }
        }
        rules.put(key(region, name), new InsightRule(name,
                regionResolver.buildArn("cloudwatch", region, RESOURCE_PREFIX + name), !"DISABLED".equals(state),
                schema, definition, applyOnTransformedLogs,
                existing == null ? new LinkedHashMap<>(tags) : existing.tags()));
    }

    PaginatedResult<InsightRule> describe(Integer maxResults, String nextToken, String region) {
        if (maxResults != null && maxResults < 1) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "INVALID_MAX_RESULTS: MaxResults must be greater than 0.");
        }
        if (maxResults != null && maxResults > MAX_PAGE) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "INVALID_MAX_RESULTS: MaxResults must be less than or equal to " + MAX_PAGE + ".");
        }
        return Pagination.paginate(inRegion(region), InsightRule::name, maxResults == null ? MAX_PAGE : maxResults,
                nextToken, markers, regionResolver.getAccountId() + ":" + region,
                token -> CloudWatchMetricsException.invalidNextToken("INVALID_TOKEN: Unsupported token version."));
    }

    /** Enables or disables the rules, all but the ones it answers. {@code names} is null when the request has none. */
    synchronized List<Failure> setEnabled(List<String> names, boolean enabled, String region) {
        if (names == null) {
            throw CloudWatchMetricsException.missingParameterMessage(
                    "MISSING_RULE_STATES: The RuleStates parameter must be present.");
        }
        List<Failure> failures = new ArrayList<>();
        for (String name : names) {
            Optional<String> refusal = InsightRuleNames.refusal(name);
            InsightRule rule = refusal.isPresent() ? null : rules.get(key(region, name)).orElse(null);
            if (refusal.isPresent()) {
                failures.add(invalidName(name, refusal.get()));
            } else if (rule == null) {
                failures.add(new Failure(name, "ResourceNotFoundException", "RULE_NAME",
                        "Rule " + name + " does not exist."));
            } else {
                rules.put(key(region, name), rule.withEnabled(enabled));
            }
        }
        return failures;
    }

    /** Deletes the rules. A name no rule has is no failure, unlike in {@link #setEnabled}. */
    synchronized List<Failure> delete(List<String> names, String region) {
        if (names == null) {
            throw CloudWatchMetricsException.missingParameterMessage(
                    "MISSING_RULE_NAMES: The RuleNames parameter must be present.");
        }
        if (names.isEmpty()) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "EMPTY_RULE_NAMES: RuleNames cannot be an empty array.");
        }
        List<Failure> failures = new ArrayList<>();
        for (String name : names) {
            InsightRuleNames.refusal(name).ifPresentOrElse(refusal -> failures.add(invalidName(name, refusal)),
                    () -> rules.delete(key(region, name)));
        }
        return failures;
    }

    static boolean isInsightRuleArn(String arn) {
        return AwsArnUtils.resourceIfArnFor(arn, "cloudwatch")
                .filter(resource -> resource.startsWith(RESOURCE_PREFIX)).isPresent();
    }

    Map<String, String> listTagsForResource(String arn, String region) {
        return new LinkedHashMap<>(requireByArn(arn, region).tags());
    }

    synchronized void tagResource(String arn, Map<String, String> added, String region) {
        InsightRule rule = requireByArn(arn, region);
        Map<String, String> tags = new LinkedHashMap<>(rule.tags());
        tags.putAll(added);
        requireTagCount(tags);
        rules.put(key(region, rule.name()), rule.withTags(tags));
    }

    synchronized void untagResource(String arn, List<String> tagKeys, String region) {
        InsightRule rule = requireByArn(arn, region);
        Map<String, String> tags = new LinkedHashMap<>(rule.tags());
        tagKeys.forEach(tags::remove);
        rules.put(key(region, rule.name()), rule.withTags(tags));
    }

    /** As for an alarm or a metric stream, AWS names no resource in this refusal. */
    private InsightRule requireByArn(String arn, String region) {
        String name = AwsArnUtils.parse(arn).resource().substring(RESOURCE_PREFIX.length());
        return rules.get(key(region, name)).filter(rule -> rule.arn().equals(arn))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", null, 404));
    }

    private List<InsightRule> inRegion(String region) {
        return rules.scan(key -> key.startsWith(region + "::"));
    }

    private static void requireTagCount(Map<String, String> tags) {
        if (tags.size() > MAX_TAGS) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "A rule can have at most " + MAX_TAGS + " tags.");
        }
    }

    private static Failure invalidName(String name, String refusal) {
        return new Failure(name, "InvalidParameterException", InsightRuleNames.INVALID, refusal);
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }
}
