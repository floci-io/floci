package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.Contributor;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.MetricDatapoint;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.Report;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.ReportRequest;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleSource.InsightRule;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleSource.Minute;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class InsightRuleReportServiceTest {

    private static final Instant TEN = Instant.parse("2026-01-01T10:00:00Z");
    private static final List<String> STEADY = List.of("steady");
    private static final List<String> SPIKE = List.of("spike");

    /** Steady uses 4 units in each of ten minutes, in two requests. Spike uses 30 in the fourth, in one request. */
    private final InsightRuleReportService service = new InsightRuleReportService(List.of((name, region) -> {
        if (!name.equals("rule")) {
            return Optional.empty();
        }
        List<Minute> minutes = new ArrayList<>();
        for (int minute = 0; minute < 10; minute++) {
            minutes.add(minute == 3 ? new Minute(at(minute), Map.of(STEADY, 4.0, SPIKE, 30.0), 3, 1, 30)
                    : new Minute(at(minute), Map.of(STEADY, 4.0), 2, 1, 3));
        }
        return Optional.of(new InsightRule(List.of("PartitionKey"), 25, minutes));
    }));

    private static Instant at(int minute) {
        return TEN.plusSeconds(minute * 60L);
    }

    private Report report(Instant start, Instant end, int period, Integer count, List<String> metrics,
                          String orderBy) {
        return service.report(new ReportRequest("rule", start, end, BigInteger.valueOf(period),
                count == null ? null : BigInteger.valueOf(count), metrics, orderBy), "us-east-1");
    }

    @Test
    void orderedByMaximumTheHighestMinuteCounts() {
        for (String orderBy : Arrays.asList(null, "Maximum")) {
            Report report = report(at(0), at(10), 300, null, List.of("MaxContributorValue"), orderBy);

            assertEquals(List.of("PartitionKey"), report.keyLabels());
            assertEquals("Sum", report.aggregationStatistic());
            assertEquals(70, report.aggregateValue());
            assertEquals(2, report.uniqueCount());
            assertEquals(List.of(new Contributor(SPIKE, 30, new TreeMap<>(Map.of(at(0), 30.0))),
                    new Contributor(STEADY, 4, new TreeMap<>(Map.of(at(0), 4.0, at(5), 4.0)))), report.contributors());
            assertEquals(List.of(new MetricDatapoint(at(0), Map.of("MaxContributorValue", 30.0)),
                    new MetricDatapoint(at(5), Map.of("MaxContributorValue", 4.0))), report.metricDatapoints());
        }
    }

    @Test
    void orderedBySumTheMinutesAddUp() {
        Report report = report(at(0), at(10), 300, null, List.of("MaxContributorValue"), "Sum");

        assertEquals(70, report.aggregateValue());
        assertEquals(List.of(new Contributor(STEADY, 40, new TreeMap<>(Map.of(at(0), 20.0, at(5), 20.0))),
                new Contributor(SPIKE, 30, new TreeMap<>(Map.of(at(0), 30.0)))), report.contributors());
        assertEquals(List.of(new MetricDatapoint(at(0), Map.of("MaxContributorValue", 30.0)),
                new MetricDatapoint(at(5), Map.of("MaxContributorValue", 20.0))), report.metricDatapoints());
    }

    @Test
    void everyPeriodHasTheMetricsAndAnEmptyOneOnlyItsCounts() {
        Report report = report(at(3), at(12), 300, null, List.of("UniqueContributors", "MaxContributorValue",
                "SampleCount", "Sum", "Minimum", "Maximum", "Average"), null);

        assertEquals(List.of(
                new MetricDatapoint(at(3), Map.of("UniqueContributors", 2.0, "MaxContributorValue", 30.0,
                        "SampleCount", 11.0, "Sum", 50.0, "Minimum", 1.0, "Maximum", 30.0, "Average", 50.0 / 11)),
                new MetricDatapoint(at(8), Map.of("UniqueContributors", 1.0, "MaxContributorValue", 4.0,
                        "SampleCount", 4.0, "Sum", 8.0, "Minimum", 1.0, "Maximum", 3.0, "Average", 2.0))),
                report.metricDatapoints());
        assertEquals(List.of(new MetricDatapoint(at(20), Map.of("UniqueContributors", 0.0, "SampleCount", 0.0))),
                report(at(20), at(25), 300, null, List.of("UniqueContributors", "SampleCount", "Maximum"), null)
                        .metricDatapoints());
        assertEquals(List.of(), report(at(20), at(25), 300, null, List.of("Maximum"), null).metricDatapoints());
    }

    @Test
    void aRangeOfManyYearsHasItsDataAndALimitedNumberOfEmptyPeriods() {
        List<String> allMetrics = List.of("UniqueContributors", "MaxContributorValue", "SampleCount", "Sum",
                "Minimum", "Maximum", "Average");
        Map<List<String>, Double> values = new HashMap<>();
        for (int i = 0; i < 18_000; i++) {
            values.put(List.of("key" + i), 1.0);
        }
        InsightRuleReportService large = new InsightRuleReportService(List.of((name, region) -> Optional.of(
                new InsightRule(List.of("PartitionKey"), 25, List.of(new Minute(at(9), values, 18_000, 1, 1))))));

        for (Instant end : List.of(at(10), Instant.parse("9999-12-31T23:59:00Z"))) {
            Report report = assertTimeout(Duration.ofSeconds(5), () -> large.report(new ReportRequest("rule",
                    Instant.EPOCH, end, BigInteger.valueOf(60), null, allMetrics, null), "us-east-1"));

            assertEquals(21_601, report.metricDatapoints().size());
            assertEquals(new MetricDatapoint(Instant.EPOCH, Map.of("UniqueContributors", 0.0, "SampleCount", 0.0)),
                    report.metricDatapoints().getFirst());
            assertEquals(new MetricDatapoint(at(9), Map.of("UniqueContributors", 18_000.0, "MaxContributorValue", 1.0,
                    "SampleCount", 18_000.0, "Sum", 18_000.0, "Minimum", 1.0, "Maximum", 1.0, "Average", 1.0)),
                    report.metricDatapoints().getLast());
        }
    }

    @Test
    void theTotalsCoverTheContributorsTheReportLeavesOut() {
        Report report = report(at(0), at(10), 60, 1, List.of(), null);

        assertEquals(1, report.contributors().size());
        assertEquals(70, report.aggregateValue());
        assertEquals(2, report.uniqueCount());
        assertNull(report.metricDatapoints());
    }

    @Test
    void theReportStartsWithTheWholeMinuteOfStartTimeAndEndsBeforeEndTime() {
        assertEquals(List.of(at(1), at(2)), datapoints(at(1).plusSeconds(30), at(3)));
        assertEquals(List.of(at(1), at(2), at(3)), datapoints(at(1), at(3).plusSeconds(30)));
    }

    private List<Instant> datapoints(Instant start, Instant end) {
        return List.copyOf(report(start, end, 60, null, List.of(), "Sum").contributors().stream()
                .filter(contributor -> contributor.keys().equals(STEADY)).findFirst().orElseThrow()
                .datapoints().keySet());
    }

    @Test
    void aTimeWithoutCountsIsAnEmptyReport() {
        Report report = report(at(60), at(120), 60, null, List.of(), null);

        assertEquals(0, report.aggregateValue());
        assertEquals(0, report.uniqueCount());
        assertEquals(List.of(), report.contributors());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "null", textBlock = """
            nope | 60 | 60 | 10  | Sum | Maximum | RULE_NAME: nope
            -no  | 60 | 60 | 10  | Sum | Maximum | INVALID_RULE_NAME: RuleName "-no" does not match the pattern: [A-Za-z0-9][A-Za-z0-9\\-\\_\\.]{0,126}[A-Za-z0-9]
            ''   | 60 | 60 | 10  | Sum | Maximum | INVALID_RULE_NAME: RuleName cannot be an empty string.
            rule | 0  | 60 | 10  | Sum | Maximum | INVALID_TIME_RANGE: The StartTime must precede the EndTime.
            rule | -5 | 60 | 10  | Sum | Maximum | INVALID_TIME_RANGE: The StartTime must precede the EndTime.
            rule | 60 | 0  | 10  | Sum | Maximum | INVALID_PERIOD: A Period must be a multiple of 60 seconds, from 60 to 86400.
            rule | 60 | 90 | 10  | Sum | Maximum | INVALID_PERIOD: A Period must be a multiple of 60 seconds, from 60 to 86400.
            rule | 99999 | 86460 | 10 | Sum | Maximum | INVALID_PERIOD: A Period must be a multiple of 60 seconds, from 60 to 86400.
            rule | 99 | 120 | 10 | Sum | Maximum | INVALID_TIME_RANGE: The request range must be greater than or equal to the Period.
            rule | 60 | 60 | 0   | Sum | Maximum | INVALID_MAX_CONTRIBUTORS: MaxContributors must be greater than 0.
            rule | 60 | 60 | 26  | Sum | Maximum | INVALID_MAX_CONTRIBUTORS: MaxContributors must be less than or equal to 25.
            rule | 60 | 60 | 101 | Sum | Maximum | INVALID_MAX_CONTRIBUTORS: MaxContributors must be less than or equal to 100.
            rule | 60 | 60 | 10  | sum | Maximum | INVALID_ORDER_BY: OrderBy parameter sum is invalid. OrderBy can be Sum or Maximum.
            rule | 60 | 60 | 10  | Sum | Median  | INVALID_METRIC_NAME: Invalid metric name in the Metrics field of the request.
            """)
    void aBadValueIsInvalid(String rule, long seconds, long period, long count, String orderBy, String metric,
                            String message) {
        CloudWatchMetricsException error = assertThrows(CloudWatchMetricsException.class,
                () -> service.report(new ReportRequest(rule, TEN, TEN.plusSeconds(seconds), BigInteger.valueOf(period),
                        BigInteger.valueOf(count), List.of(metric), orderBy), "us-east-1"));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertEquals("InvalidParameterValueException", error.jsonType());
        assertEquals(message, error.getMessage());
    }

    @Test
    void theFirstMissingMemberIsNamed() {
        BigInteger period = BigInteger.valueOf(60);
        assertMissing("MISSING_RULE_NAME: The RuleName parameter must be present.",
                new ReportRequest(null, null, null, null, null, List.of(), null));
        assertMissing("MISSING_START_TIME: The StartTime parameter must be present in a GetContributors request.",
                new ReportRequest("rule", null, at(1), period, null, List.of(), null));
        assertMissing("MISSING_END_TIME: The EndTime parameter must be present in a GetContributors request.",
                new ReportRequest("rule", at(0), null, period, null, List.of(), null));
        assertMissing("MISSING_PERIOD: The Period parameter must be present in a GetContributors request.",
                new ReportRequest("rule", at(0), at(1), null, null, List.of(), null));
    }

    private void assertMissing(String message, ReportRequest request) {
        CloudWatchMetricsException error = assertThrows(CloudWatchMetricsException.class,
                () -> service.report(request, "us-east-1"));
        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals(message, error.getMessage());
    }
}
