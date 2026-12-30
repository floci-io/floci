package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.applicationautoscaling.PredictiveScalingForecaster.Forecast;
import io.floci.aws.services.applicationautoscaling.PredictiveScalingValidator;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.MetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.PredefinedMetric;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataResult;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricStat;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PredictiveScalingForecastsTest {

    private static final Instant HOUR = Instant.parse("2026-12-30T12:00:00Z");

    private final AutoScalingService service = mock(AutoScalingService.class);
    private final CloudWatchMetricsService metrics = mock(CloudWatchMetricsService.class);
    private final PredictiveScalingForecasts forecasts =
            new PredictiveScalingForecasts(service, metrics, new ManualClock(HOUR.plusSeconds(1800)));

    @Test
    void everyHourOfTheWindowHasAValueAndTheOnesWithNoForecastAreNaN() {
        policy("ASGCPUUtilization", null);
        stored(24);

        Forecast forecast = forecasts.forecast("us-east-1", "web", "predictive", HOUR.minusSeconds(5400),
                HOUR.plus(Duration.ofHours(49)));

        assertEquals(HOUR.minus(Duration.ofHours(1)), forecast.timestamps().getFirst());
        assertEquals(HOUR.plus(Duration.ofHours(48)), forecast.timestamps().getLast());
        assertEquals(50, forecast.load().size());
        assertEquals(List.of(Double.NaN, 6000.0), forecast.load().subList(0, 2), "the policy is an hour old");
        assertEquals(List.of(Double.NaN, 2.0), forecast.capacity().subList(0, 2));
        assertEquals(List.of(6000.0, Double.NaN), forecast.load().subList(48, 50), "a forecast reaches 48 hours ahead");
    }

    @Test
    void withoutADayOfDataEveryHourIsNaN() {
        policy("ASGCPUUtilization", null);
        stored(23);

        Forecast forecast = forecasts.forecast("us-east-1", "web", "predictive", HOUR, HOUR.plusSeconds(7200));

        assertEquals(List.of(HOUR, HOUR.plusSeconds(3600)), forecast.timestamps());
        assertEquals(List.of(Double.NaN, Double.NaN), forecast.load());
        assertEquals(List.of(Double.NaN, Double.NaN), forecast.capacity());
    }

    @ParameterizedTest
    @CsvSource({"ASGCPUUtilization, CPUUtilization", "ASGNetworkIn, NetworkIn", "ASGNetworkOut, NetworkOut"})
    void aMetricPairReadsTheHourlySumOfTheGroup(String type, String metricName) {
        policy(type, null);

        assertEquals(new MetricStat("AWS/EC2", metricName, List.of(new Dimension("AutoScalingGroupName", "web")), 3600,
                "Sum", null), loadMetric());
    }

    @Test
    void theRequestCountIsThatOfTheTargetGroup() {
        policy("ALBRequestCount", "app/web/1/targetgroup/web/2");

        assertEquals(new MetricStat("AWS/ApplicationELB", "RequestCount", List.of(
                new Dimension("LoadBalancer", "app/web/1"), new Dimension("TargetGroup", "targetgroup/web/2")), 3600,
                "Sum", null), loadMetric());
    }

    @Test
    void aWindowEndsAfterItsStartWithinThirtyDaysAndStartsWithinAYear() {
        assertRefused(HOUR, HOUR);
        assertRefused(HOUR, HOUR.plus(Duration.ofDays(30)).plusSeconds(1));
        assertRefused(HOUR.minus(Duration.ofDays(366)), HOUR.minus(Duration.ofDays(365)));
    }

    @Test
    void aTemplateCannotUseAMetricTypeInAnotherPlace() {
        PredictiveScalingConfiguration scalingTypeAsPair = new PredictiveScalingConfiguration(
                List.of(new MetricSpecification(50.0, new PredefinedMetric("ASGAverageCPUUtilization", null), null,
                        null, null, null, null)), null, null, null, null);

        AwsException refused = assertThrows(AwsException.class,
                () -> PredictiveScalingValidator.validate(true, scalingTypeAsPair,
                        PredictiveScalingValidator.Api.EC2_AUTO_SCALING));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("Unsupported predefined metric type for predictive scaling: ASGAverageCPUUtilization",
                refused.getMessage());
    }

    private void assertRefused(Instant start, Instant end) {
        AwsException refused = assertThrows(AwsException.class,
                () -> forecasts.forecast("us-east-1", "web", "predictive", start, end));
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("A valid start and end time must be specified.", refused.getMessage());
    }

    private MetricStat loadMetric() {
        stored(24);
        forecasts.forecast("us-east-1", "web", "predictive", HOUR, HOUR.plusSeconds(3600));
        ArgumentCaptor<List<MetricDataQuery>> queries = ArgumentCaptor.captor();
        verify(metrics).getMetricData(queries.capture(), any(), any(), anyString(), any(), any(), anyString());
        return queries.getValue().getFirst().metricStat();
    }

    private void policy(String metricType, String resourceLabel) {
        ScalingPolicy policy = new ScalingPolicy();
        policy.setPredictiveSince(HOUR.minusSeconds(1800));
        policy.setPredictiveScalingConfiguration(new PredictiveScalingConfiguration(List.of(new MetricSpecification(
                50.0, new PredefinedMetric(metricType, resourceLabel), null, null, null, null, null)), null, null,
                null, null));
        when(service.requirePredictivePolicy("us-east-1", "web", "predictive")).thenReturn(policy);
    }

    /** Stores a load of 6,000 for each of the {@code hours} hours before the current one. */
    private void stored(int hours) {
        MetricDataResult result = new MetricDataResult("load", "load",
                IntStream.rangeClosed(1, hours).mapToObj(ago -> HOUR.minus(Duration.ofHours(ago))).toList(),
                IntStream.rangeClosed(1, hours).mapToObj(ago -> 6000.0).toList(), "Complete");
        when(metrics.getMetricData(any(), any(), any(), anyString(), any(), any(), anyString()))
                .thenReturn(new PaginatedResult<>(List.of(result), null));
    }
}
