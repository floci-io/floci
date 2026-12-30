package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.CustomizedMetric;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.MetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.PredefinedMetric;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataResult;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricStat;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.OptionalDouble;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.LongStream;

/**
 * Forecasts a predictive scaling policy's hourly load and the capacity it needs, from the load metric's stored data.
 *
 * <p>AWS documents what a forecast is made from (up to 14 days of hourly load, at least 24 hours of it, daily and
 * weekly patterns, 48 hours ahead) but not its formula, so the values are Floci's own: the mean of the same hour one
 * and two weeks before, or of the same hour of the earlier days until there are two weeks of data.</p>
 */
public final class PredictiveScalingForecaster {

    private static final int HOUR = 3600;
    private static final int DAY_HOURS = 24;
    private static final int WEEK_HOURS = 7 * DAY_HOURS;
    private static final int HISTORY_HOURS = 2 * WEEK_HOURS;
    private static final int AHEAD_HOURS = 2 * DAY_HOURS;
    private static final int MINUTES = 60;

    /** A forecast's hours, with the load and the capacity of each, and the specification it was made from. */
    public record Forecast(MetricSpecification specification, List<Instant> timestamps, List<Double> load,
                    List<Double> capacity) {
    }

    private final CloudWatchMetricsService metrics;

    public PredictiveScalingForecaster(CloudWatchMetricsService metrics) {
        this.metrics = metrics;
    }

    /**
     * The hours from {@code start} to before {@code end} that a forecast covers: none before {@code since}, when
     * the policy was created, or more than 48 hours ahead. An hour that has passed is forecast from the data before it.
     * {@code predefinedLoad} is the load metric a predefined type stands for, by the hour.
     */
    public Forecast forecast(MetricSpecification spec, Function<PredefinedMetric, MetricStat> predefinedLoad,
                             Instant since, Instant start, Instant end, Instant now, String region) {
        long current = now.getEpochSecond() / HOUR;
        long first = Math.max(Math.ceilDiv(start.getEpochSecond(), HOUR),
                Math.ceilDiv(since.toEpochMilli(), HOUR * 1000L));
        long last = Math.min(Math.ceilDiv(end.getEpochSecond(), HOUR), current + AHEAD_HOURS);
        Forecast forecast = new Forecast(spec, new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        MetricStat metric = loadMetric(spec, predefinedLoad);
        if (metric == null || first >= last) {
            return forecast;
        }
        NavigableMap<Long, Double> history = history(metric, Math.min(first, current) - HISTORY_HOURS, current, region);
        for (long hour = first; hour < last; hour++) {
            long known = Math.min(hour, current);
            OptionalDouble load = load(hour, history.subMap(known - HISTORY_HOURS, true, known, false));
            if (load.isPresent()) {
                forecast.timestamps().add(Instant.ofEpochSecond(hour * HOUR));
                forecast.load().add(load.getAsDouble());
                forecast.capacity().add(Math.ceil(load.getAsDouble() / (MINUTES * spec.targetValue())));
            }
        }
        return forecast;
    }

    private static OptionalDouble load(long hour, NavigableMap<Long, Double> history) {
        if (history.size() < DAY_HOURS) {
            return OptionalDouble.empty();
        }
        Double lastWeek = history.get(hour - WEEK_HOURS);
        Double weekBefore = history.get(hour - 2 * WEEK_HOURS);
        if (lastWeek != null && weekBefore != null) {
            return OptionalDouble.of((lastWeek + weekBefore) / 2);
        }
        OptionalDouble sameHour = LongStream.rangeClosed(1, HISTORY_HOURS / DAY_HOURS + AHEAD_HOURS / DAY_HOURS)
                .map(day -> hour - day * DAY_HOURS)
                .filter(history::containsKey)
                .mapToDouble(history::get)
                .average();
        return sameHour.isPresent() ? sameHour
                : history.values().stream().mapToDouble(Double::doubleValue).average();
    }

    private NavigableMap<Long, Double> history(MetricStat metric, long from, long to, String region) {
        MetricDataQuery query = new MetricDataQuery("load", metric, null, null, true);
        MetricDataResult result = metrics.getMetricData(List.of(query), Instant.ofEpochSecond(from * HOUR),
                Instant.ofEpochSecond(to * HOUR), "TimestampAscending", null, null, region).items().getFirst();
        NavigableMap<Long, Double> hours = new TreeMap<>();
        for (int i = 0; i < result.timestamps().size(); i++) {
            hours.put(result.timestamps().get(i).truncatedTo(ChronoUnit.HOURS).getEpochSecond() / HOUR,
                    result.values().get(i));
        }
        return hours;
    }

    /** The hourly load metric, or null for a customized one given as a math expression. */
    private static MetricStat loadMetric(MetricSpecification spec,
                                         Function<PredefinedMetric, MetricStat> predefinedLoad) {
        CustomizedMetric customized = spec.customizedLoadMetricSpecification();
        if (customized != null) {
            return customized.metricDataQueries().stream()
                    .filter(query -> !Boolean.FALSE.equals(query.returnData()) && query.metricStat() != null)
                    .findFirst()
                    .map(query -> hourly(query.metricStat()))
                    .orElse(null);
        }
        return predefinedLoad.apply(spec.predefinedMetricPairSpecification() != null
                ? spec.predefinedMetricPairSpecification() : spec.predefinedLoadMetricSpecification());
    }

    private static MetricStat hourly(PredictiveScalingConfiguration.MetricStat stat) {
        List<Dimension> dimensions = stat.metric().dimensions() == null ? List.of() : stat.metric().dimensions().stream()
                .map(dimension -> new Dimension(dimension.name(), dimension.value()))
                .toList();
        return new MetricStat(stat.metric().namespace(), stat.metric().metricName(), dimensions, HOUR, stat.stat(),
                stat.unit());
    }

    /** The requests of the target group {@code resourceLabel} names, in each hour. */
    public static MetricStat requestCount(String resourceLabel) {
        return hourlySum("AWS/ApplicationELB", "RequestCount",
                ApplicationAutoScalingService.resourceLabelDimensions(resourceLabel));
    }

    public static MetricStat hourlySum(String namespace, String metricName, List<Dimension> dimensions) {
        return new MetricStat(namespace, metricName, dimensions, HOUR, "Sum", null);
    }
}
