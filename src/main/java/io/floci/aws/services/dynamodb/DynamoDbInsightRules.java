package io.floci.aws.services.dynamodb;

import io.floci.aws.services.cloudwatch.metrics.InsightRuleSource;
import io.floci.aws.services.dynamodb.DynamoDbService.ContributorInsightsTarget;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

/**
 * The CloudWatch rules Contributor Insights creates for a table or global secondary index. The accessed
 * and the throttled partition keys (PKC and PKT) are counted, the rules for sort keys report no contributors.
 */
@ApplicationScoped
public class DynamoDbInsightRules implements InsightRuleSource {

    private static final String PREFIX = "DynamoDBContributorInsights-";
    private static final int MAX_CONTRIBUTORS = 25;

    private final DynamoDbService service;

    @Inject
    public DynamoDbInsightRules(DynamoDbService service) {
        this.service = service;
    }

    /**
     * The rules AWS creates, named {@code DynamoDBContributorInsights-<kind>-<resource>-<creation millis>}
     * where the resource is the table name, or {@code <table>-<index>} for an index: the accessed-key
     * rules (PKC, SKC) only in ACCESSED_AND_THROTTLED_KEYS mode, the sort-key rules (SKC, SKT) only
     * when the table or index has a sort key.
     */
    static List<String> names(ContributorInsightsTarget target) {
        List<String> kinds = new ArrayList<>();
        if ("ACCESSED_AND_THROTTLED_KEYS".equals(target.insights().getMode())) {
            kinds.add("PKC");
            if (target.hasSortKey()) {
                kinds.add("SKC");
            }
        }
        kinds.add("PKT");
        if (target.hasSortKey()) {
            kinds.add("SKT");
        }
        String resource = target.indexName() != null
                ? target.tableName() + "-" + target.indexName() : target.tableName();
        String suffix = "-" + resource + "-" + target.insights().getRulesCreatedAt().toEpochMilli();
        return kinds.stream().map(kind -> PREFIX + kind + suffix).toList();
    }

    /** Compares whole names: table and index names may contain the dash that separates the parts of a rule name. */
    @Override
    public Optional<InsightRule> insightRule(String ruleName, String region) {
        if (!ruleName.startsWith(PREFIX)) {
            return Optional.empty();
        }
        return service.enabledContributorInsights(region).stream()
                .filter(target -> names(target).contains(ruleName))
                .findFirst()
                .map(target -> new InsightRule(keyLabels(ruleName, target), MAX_CONTRIBUTORS,
                        minutes(ruleName, target.arn())));
    }

    /** PartitionKey, and SortKey in the sort-key rules. Each is numbered from 0 when the key has several of them. */
    private static List<String> keyLabels(String ruleName, ContributorInsightsTarget target) {
        List<String> labels = new ArrayList<>(labels("PartitionKey", "HASH", target));
        if (ruleName.startsWith(PREFIX + "SK")) {
            labels.addAll(labels("SortKey", "RANGE", target));
        }
        return labels;
    }

    /** The numbers were measured on AWS for partition keys. For several sort keys they are inferred from these. */
    private static List<String> labels(String label, String keyType, ContributorInsightsTarget target) {
        int count = (int) target.keySchema().stream().filter(key -> keyType.equals(key.getKeyType())).count();
        return count == 1 ? List.of(label) : IntStream.range(0, count).mapToObj(number -> label + number).toList();
    }

    private List<Minute> minutes(String ruleName, String arn) {
        List<DynamoDbKeyCounters.MinuteUnits> counted = List.of();
        if (ruleName.startsWith(PREFIX + "PKC-")) {
            counted = service.keyUsage().minutes(arn);
        } else if (ruleName.startsWith(PREFIX + "PKT-")) {
            counted = service.keyUsage().refusedMinutes(arn);
        }
        return counted.stream()
                .map(minute -> new Minute(minute.start(), minute.unitsByKey(), minute.samples(), minute.smallest(),
                        minute.largest()))
                .toList();
    }
}
