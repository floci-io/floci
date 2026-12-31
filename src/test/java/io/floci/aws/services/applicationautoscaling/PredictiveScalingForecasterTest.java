package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.applicationautoscaling.PredictiveScalingForecaster.Forecast;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.MetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.PredefinedMetric;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataResult;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.LongToDoubleFunction;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PredictiveScalingForecasterTest {

    private static final Instant NOW = Instant.parse("2026-12-26T12:30:00Z");
    private static final Instant HOUR = Instant.parse("2026-12-26T12:00:00Z");

    private final CloudWatchMetricsService metrics = mock(CloudWatchMetricsService.class);
    private final PredictiveScalingForecaster forecaster = new PredictiveScalingForecaster(metrics);
    private final ScalingPolicy policy = new ScalingPolicy();

    @BeforeEach
    void setUp() {
        policy.setServiceNamespace("ecs");
        policy.setResourceId("service/cluster/web");
        policy.setCreationTime(HOUR.minus(Duration.ofDays(20)).getEpochSecond());
        policy.setPredictiveScalingConfiguration(new PredictiveScalingConfiguration(
                List.of(new MetricSpecification(50.0, new PredefinedMetric("ECSServiceCPUUtilization", null),
                        null, null, null, null, null)), null, null, null, null));
    }

    @Test
    void anHourFollowsTheSameHourOfEarlierDaysAndIsTurnedIntoCapacity() {
        // 3 days of data: 6,000 in each noon hour, 600 in every other.
        stored(72, hour -> hour % 24 == 12 ? 6000 : 600);

        Forecast forecast = forecast(HOUR, HOUR.plus(Duration.ofHours(3)));

        assertEquals(List.of(HOUR, HOUR.plusSeconds(3600), HOUR.plusSeconds(7200)), forecast.timestamps());
        assertEquals(List.of(6000.0, 600.0, 600.0), forecast.load());
        // 6,000 a minute-sampled hour is 100 a minute, which 2 tasks hold at 50.
        assertEquals(List.of(2.0, 1.0, 1.0), forecast.capacity());
    }

    @Test
    void twoWeeksOfDataGiveTheSameHourOfTheSameWeekday() {
        long weekday = HOUR.getEpochSecond() / 86400 % 7;
        stored(14 * 24, hour -> hour / 24 % 7 == weekday ? 900 : 100);

        assertEquals(List.of(900.0), forecast(HOUR, HOUR.plusSeconds(3600)).load());
        assertEquals(List.of(100.0), forecast(HOUR.plus(Duration.ofHours(24)), HOUR.plus(Duration.ofHours(25))).load());
    }

    @Test
    void aForecastNeedsADayOfDataAndReachesTwoDaysAhead() {
        stored(23, hour -> 60);
        assertEquals(List.of(), forecast(HOUR, HOUR.plus(Duration.ofDays(3))).load());

        stored(24, hour -> 60);
        assertEquals(48, forecast(HOUR, HOUR.plus(Duration.ofDays(3))).load().size());
    }

    @Test
    void anOldHourAloneIsNotADayOfData() {
        stored(LongStream.of(HOUR.getEpochSecond() / 3600 - 100), hour -> 60);

        assertEquals(List.of(), forecast(HOUR, HOUR.plus(Duration.ofDays(2))).load());
    }

    @Test
    void aPastHourIsForecastFromTheDataBeforeItAndNotBeforeThePolicy() {
        stored(72, hour -> hour * 3600 >= HOUR.minus(Duration.ofDays(1)).getEpochSecond() ? 999 : 60);
        policy.setCreationTime(HOUR.minus(Duration.ofHours(26)).getEpochSecond());

        Forecast forecast = forecast(HOUR.minus(Duration.ofDays(3)), HOUR.minus(Duration.ofHours(23)));

        assertEquals(HOUR.minus(Duration.ofHours(26)), forecast.timestamps().getFirst());
        assertEquals(List.of(60.0, 60.0, 60.0), forecast.load());

        policy.setCreationTime(HOUR.minus(Duration.ofMinutes(25 * 60 + 30)).getEpochSecond());
        assertEquals(HOUR.minus(Duration.ofHours(25)),
                forecast(HOUR.minus(Duration.ofDays(3)), HOUR.minus(Duration.ofHours(23))).timestamps().getFirst());
    }

    @Test
    void thePredefinedMetricIsTheServicesHourlySum() {
        stored(24, hour -> 60);
        forecast(HOUR, HOUR.plusSeconds(3600));

        ArgumentCaptor<List<MetricDataQuery>> queries = ArgumentCaptor.captor();
        verify(metrics).getMetricData(queries.capture(), any(), any(), anyString(), any(), any(), anyString());
        assertEquals(new CloudWatchMetricsService.MetricStat("AWS/ECS", "CPUUtilization",
                List.of(new Dimension("ClusterName", "cluster"), new Dimension("ServiceName", "web")), 3600, "Sum", null),
                queries.getValue().getFirst().metricStat());
    }

    private Forecast forecast(Instant start, Instant end) {
        return forecaster.forecast(policy.getPredictiveScalingConfiguration().metricSpecifications().getFirst(),
                predefined -> ApplicationAutoScalingService.predefinedLoadMetric(policy, predefined),
                Instant.ofEpochSecond((long) policy.getCreationTime()), start, end, NOW, "us-east-1");
    }

    /** Stores the load of each of the {@code hours} hours before the current one. */
    private void stored(int hours, LongToDoubleFunction load) {
        long current = HOUR.getEpochSecond() / 3600;
        stored(LongStream.range(current - hours, current), load);
    }

    private void stored(LongStream hours, LongToDoubleFunction load) {
        List<Long> epochHours = hours.boxed().toList();
        MetricDataResult result = new MetricDataResult("load", "load",
                epochHours.stream().map(hour -> Instant.ofEpochSecond(hour * 3600)).toList(),
                epochHours.stream().map(load::applyAsDouble).toList(), "Complete");
        when(metrics.getMetricData(ArgumentMatchers.<List<MetricDataQuery>>any(), any(), any(), anyString(), any(),
                any(), anyString())).thenReturn(new PaginatedResult<>(List.of(result), null));
    }
}
