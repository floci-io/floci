package io.floci.aws.services.cloudwatch.metrics;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A service that keeps the counts of Contributor Insights rules it created itself, for GetInsightRuleReport. */
public interface InsightRuleSource {

    /** The rule of that name in the account and Region of the request, or empty when this service has none. */
    Optional<InsightRule> insightRule(String ruleName, String region);

    /** A rule, whose contributors have one key per label. A report shows at most {@code maxContributors} of them. */
    record InsightRule(List<String> keyLabels, int maxContributors, List<Minute> minutes) {}

    /** What a rule counted in one minute: the value of each contributor, and the samples these add up. */
    record Minute(Instant start, Map<List<String>, Double> values, long sampleCount, double minimum,
                  double maximum) {}
}
