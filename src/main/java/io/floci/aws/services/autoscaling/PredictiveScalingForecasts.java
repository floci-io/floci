package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.applicationautoscaling.PredictiveScalingForecaster;
import io.floci.aws.services.applicationautoscaling.PredictiveScalingForecaster.Forecast;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.PredefinedMetric;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricStat;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/** GetPredictiveScalingForecast: the forecast of an Auto Scaling group's predictive scaling policy. */
@ApplicationScoped
class PredictiveScalingForecasts {

    private static final Duration LONGEST_WINDOW = Duration.ofDays(30);

    private final AutoScalingService service;
    private final PredictiveScalingForecaster forecaster;
    private final Clock clock;

    // The clock the policies and the metric data are stamped with.
    @Inject
    PredictiveScalingForecasts(AutoScalingService service, CloudWatchMetricsService metrics) {
        this(service, metrics, Clock.systemUTC());
    }

    PredictiveScalingForecasts(AutoScalingService service, CloudWatchMetricsService metrics, Clock clock) {
        this.service = service;
        this.forecaster = new PredictiveScalingForecaster(metrics);
        this.clock = clock;
    }

    /** One value for each hour from {@code start} to before {@code end}, NaN where there is no forecast, as on AWS. */
    Forecast forecast(String region, String asgName, String policyName, Instant start, Instant end) {
        Instant now = clock.instant();
        if (!start.isBefore(end) || Duration.between(start, end).compareTo(LONGEST_WINDOW) > 0
                || start.isBefore(now.atOffset(ZoneOffset.UTC).minusYears(1).toInstant())) {
            throw new AwsException("ValidationError", "A valid start and end time must be specified.", 400);
        }
        ScalingPolicy policy = service.requirePredictivePolicy(region, asgName, policyName);
        Forecast known = forecaster.forecast(
                policy.getPredictiveScalingConfiguration().metricSpecifications().getFirst(),
                predefined -> loadMetric(asgName, predefined), policy.getPredictiveSince(), start, end, now, region);
        Forecast hourly = new Forecast(known.specification(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        Instant first = start.truncatedTo(ChronoUnit.HOURS);
        for (Instant hour = first.isBefore(start) ? first.plus(1, ChronoUnit.HOURS) : first; hour.isBefore(end);
                hour = hour.plus(1, ChronoUnit.HOURS)) {
            int index = known.timestamps().indexOf(hour);
            hourly.timestamps().add(hour);
            hourly.load().add(index < 0 ? Double.NaN : known.load().get(index));
            hourly.capacity().add(index < 0 ? Double.NaN : known.capacity().get(index));
        }
        return hourly;
    }

    private static MetricStat loadMetric(String asgName, PredefinedMetric predefined) {
        return switch (predefined.predefinedMetricType()) {
            case "ASGCPUUtilization", "ASGTotalCPUUtilization" -> groupSum("CPUUtilization", asgName);
            case "ASGNetworkIn", "ASGTotalNetworkIn" -> groupSum("NetworkIn", asgName);
            case "ASGNetworkOut", "ASGTotalNetworkOut" -> groupSum("NetworkOut", asgName);
            default -> PredictiveScalingForecaster.requestCount(predefined.resourceLabel());
        };
    }

    private static MetricStat groupSum(String metricName, String asgName) {
        return PredictiveScalingForecaster.hourlySum("AWS/EC2", metricName,
                List.of(new Dimension("AutoScalingGroupName", asgName)));
    }
}
