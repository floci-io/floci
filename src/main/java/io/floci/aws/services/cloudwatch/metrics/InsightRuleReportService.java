package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.InsightRuleSource.InsightRule;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleSource.Minute;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.DoubleBinaryOperator;
import java.util.regex.Pattern;

/**
 * GetInsightRuleReport over the rules other services created, as measured on AWS on 2026-12-27 with the rules of a
 * DynamoDB table. A source counts per minute. The periods of a report start at the minute of StartTime. OrderBy
 * decides how the minutes of a contributor become one value, in a period and in the whole report: Maximum, the
 * default, takes the highest minute, Sum adds them up.
 */
@ApplicationScoped
public class InsightRuleReportService {

    private static final int DEFAULT_CONTRIBUTORS = 10;
    private static final int MAX_CONTRIBUTORS = 100;
    private static final int MAX_FILLED_PERIODS = 21_600;
    private static final int MINUTE_SECONDS = 60;
    private static final BigInteger MAX_PERIOD = BigInteger.valueOf(86_400);
    private static final Pattern RULE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9\\-\\_\\.]{0,126}[A-Za-z0-9]");
    private static final String AGGREGATION_STATISTIC = "Sum";
    private static final Set<String> METRICS = Set.of("UniqueContributors", "MaxContributorValue", "SampleCount",
            "Sum", "Minimum", "Maximum", "Average");

    private final Iterable<InsightRuleSource> sources;

    /** The members of a request as it sent them, null where it left one out. */
    record ReportRequest(String ruleName, Instant startTime, Instant endTime, BigInteger period,
                         BigInteger maxContributorCount, List<String> metrics, String orderBy) {}

    /** {@code metricDatapoints} is null when the request asked for no metrics: the answer then has no such member. */
    record Report(List<String> keyLabels, String aggregationStatistic, double aggregateValue, long uniqueCount,
                  List<Contributor> contributors, List<MetricDatapoint> metricDatapoints) {}

    record Contributor(List<String> keys, double value, NavigableMap<Instant, Double> datapoints) {}

    record MetricDatapoint(Instant timestamp, Map<String, Double> statistics) {}

    @Inject
    public InsightRuleReportService(Instance<InsightRuleSource> sources) {
        this.sources = sources;
    }

    /** For tests, also those of the services that have rules. */
    public InsightRuleReportService(List<InsightRuleSource> sources) {
        this.sources = sources;
    }

    /** The errors and their messages are the ones AWS answers, recorded on 2026-12-27. */
    Report report(ReportRequest request, String region) {
        checkPresent(request);
        if (!request.startTime().isBefore(request.endTime())) {
            throw invalid("INVALID_TIME_RANGE: The StartTime must precede the EndTime.");
        }
        int period = period(request.period());
        if (Duration.between(request.startTime(), request.endTime()).compareTo(Duration.ofSeconds(period)) < 0) {
            throw invalid("INVALID_TIME_RANGE: The request range must be greater than or equal to the Period.");
        }
        int limit = contributorLimit(request.maxContributorCount());
        if (!METRICS.containsAll(request.metrics())) {
            throw invalid("INVALID_METRIC_NAME: Invalid metric name in the Metrics field of the request.");
        }
        String orderBy = request.orderBy() == null ? "Maximum" : request.orderBy();
        if (!orderBy.equals("Sum") && !orderBy.equals("Maximum")) {
            throw invalid("INVALID_ORDER_BY: OrderBy parameter " + orderBy
                    + " is invalid. OrderBy can be Sum or Maximum.");
        }
        InsightRule rule = rule(request.ruleName(), region);
        checkContributorLimit(limit, rule.maxContributors());
        return report(rule, request, period, limit, orderBy.equals("Sum") ? Double::sum : Math::max);
    }

    private static void checkPresent(ReportRequest request) {
        if (request.ruleName() == null) {
            throw missing("MISSING_RULE_NAME: The RuleName parameter must be present.");
        }
        if (request.ruleName().isEmpty()) {
            throw invalid("INVALID_RULE_NAME: RuleName cannot be an empty string.");
        }
        if (request.startTime() == null) {
            throw missing("MISSING_START_TIME: The StartTime parameter must be present in a GetContributors request.");
        }
        if (request.endTime() == null) {
            throw missing("MISSING_END_TIME: The EndTime parameter must be present in a GetContributors request.");
        }
        if (request.period() == null) {
            throw missing("MISSING_PERIOD: The Period parameter must be present in a GetContributors request.");
        }
    }

    /** As measured. The API reference allows any number of seconds from 1. */
    private static int period(BigInteger seconds) {
        if (seconds.signum() <= 0 || seconds.compareTo(MAX_PERIOD) > 0
                || seconds.intValue() % MINUTE_SECONDS != 0) {
            throw invalid("INVALID_PERIOD: A Period must be a multiple of 60 seconds, from 60 to 86400.");
        }
        return seconds.intValue();
    }

    private static int contributorLimit(BigInteger count) {
        if (count == null) {
            return DEFAULT_CONTRIBUTORS;
        }
        if (count.signum() <= 0) {
            throw invalid("INVALID_MAX_CONTRIBUTORS: MaxContributors must be greater than 0.");
        }
        int limit = count.min(BigInteger.valueOf(Integer.MAX_VALUE)).intValue();
        checkContributorLimit(limit, MAX_CONTRIBUTORS);
        return limit;
    }

    private static void checkContributorLimit(int limit, int max) {
        if (limit > max) {
            throw invalid("INVALID_MAX_CONTRIBUTORS: MaxContributors must be less than or equal to " + max + ".");
        }
    }

    /**
     * The name is held to AWS's pattern only when no source knows the rule: with a long table name the rule names of
     * DynamoDB, which follow the documented format, are longer than the pattern allows. An unknown rule is an
     * InvalidParameterValue, as measured, where the API reference has a ResourceNotFoundException with status 404.
     */
    private InsightRule rule(String name, String region) {
        for (InsightRuleSource source : sources) {
            InsightRule rule = source.insightRule(name, region).orElse(null);
            if (rule != null) {
                return rule;
            }
        }
        throw invalid(RULE_NAME.matcher(name).matches() ? "RULE_NAME: " + name
                : "INVALID_RULE_NAME: RuleName \"" + name + "\" does not match the pattern: " + RULE_NAME.pattern());
    }

    private static Report report(InsightRule rule, ReportRequest request, int period, int limit,
                                 DoubleBinaryOperator merge) {
        Instant from = request.startTime().truncatedTo(ChronoUnit.MINUTES);
        Map<List<String>, NavigableMap<Instant, Double>> datapointsByKeys = new HashMap<>();
        NavigableMap<Instant, PeriodStatistics> periods = new TreeMap<>();
        double total = 0;
        for (Minute minute : rule.minutes()) {
            if (minute.start().isBefore(from) || !minute.start().isBefore(request.endTime())) {
                continue;
            }
            long number = Duration.between(from, minute.start()).toSeconds() / period;
            Instant start = from.plusSeconds(number * period);
            minute.values().forEach((keys, value) -> datapointsByKeys
                    .computeIfAbsent(keys, ignored -> new TreeMap<>()).merge(start, value, merge::applyAsDouble));
            total += periods.computeIfAbsent(start, ignored -> new PeriodStatistics()).add(minute);
        }
        List<Contributor> contributors = new ArrayList<>();
        datapointsByKeys.forEach((keys, datapoints) -> {
            datapoints.forEach((start, value) -> periods.get(start).addContributor(value));
            contributors.add(new Contributor(keys,
                    datapoints.values().stream().mapToDouble(Double::doubleValue).reduce(0, merge), datapoints));
        });
        contributors.sort(Comparator.comparingDouble(Contributor::value).reversed());
        return new Report(rule.keyLabels(), AGGREGATION_STATISTIC, total, contributors.size(),
                contributors.stream().limit(limit).toList(),
                request.metrics().isEmpty() ? null : metricDatapoints(from, request, period, periods));
    }

    /**
     * The periods with data, wherever they are, and the empty ones among the first {@link #MAX_FILLED_PERIODS} of the
     * range. AWS documents no limit for a range. This one keeps a report since 1970 small.
     */
    private static List<MetricDatapoint> metricDatapoints(Instant from, ReportRequest request, int period,
                                                          NavigableMap<Instant, PeriodStatistics> periods) {
        Set<String> metrics = Set.copyOf(request.metrics());
        if (metrics.contains("UniqueContributors") || metrics.contains("SampleCount")) {
            Instant start = from;
            for (int i = 0; i < MAX_FILLED_PERIODS && start.isBefore(request.endTime()); i++) {
                periods.computeIfAbsent(start, ignored -> new PeriodStatistics());
                start = start.plusSeconds(period);
            }
        }
        List<MetricDatapoint> datapoints = new ArrayList<>();
        periods.forEach((start, statistics) -> datapoints.add(new MetricDatapoint(start, statistics.of(metrics))));
        return datapoints;
    }

    /** What the minutes and contributors of one period add up to. Without samples it has only its two counts. */
    private static final class PeriodStatistics {

        private double contributors;
        private double highestContributor;
        private double samples;
        private double sum;
        private double minimum = Double.MAX_VALUE;
        private double maximum;

        /** Returns the sum of the minute. */
        private double add(Minute minute) {
            double minuteSum = minute.values().values().stream().mapToDouble(Double::doubleValue).sum();
            samples += minute.sampleCount();
            sum += minuteSum;
            minimum = Math.min(minimum, minute.minimum());
            maximum = Math.max(maximum, minute.maximum());
            return minuteSum;
        }

        private void addContributor(double value) {
            contributors++;
            highestContributor = Math.max(highestContributor, value);
        }

        private Map<String, Double> of(Set<String> metrics) {
            Map<String, Double> statistics = new LinkedHashMap<>();
            statistics.put("UniqueContributors", contributors);
            statistics.put("SampleCount", samples);
            if (samples > 0) {
                statistics.put("MaxContributorValue", highestContributor);
                statistics.put("Sum", sum);
                statistics.put("Average", sum / samples);
                statistics.put("Minimum", minimum);
                statistics.put("Maximum", maximum);
            }
            statistics.keySet().retainAll(metrics);
            return statistics;
        }
    }

    private static CloudWatchMetricsException missing(String message) {
        return CloudWatchMetricsException.missingParameterMessage(message);
    }

    private static CloudWatchMetricsException invalid(String message) {
        return CloudWatchMetricsException.invalidParameterValue(message);
    }
}
