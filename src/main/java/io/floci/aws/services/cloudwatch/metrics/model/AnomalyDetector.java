package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * An anomaly detection model, on either one metric or the result of a metric math expression.
 *
 * @param metric            the metric, or null when the detector watches an expression
 * @param metricDataQueries the queries of the expression, or null when the detector watches a metric
 * @param periodicSpikes    null when the request gave no metric characteristics
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AnomalyDetector(String id, Metric metric, List<AlarmMetricDataQuery> metricDataQueries,
                              Configuration configuration, Boolean periodicSpikes) {

    /** A metric of {@code accountId} and the statistic of it that is watched. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Metric(String accountId, String namespace, String metricName, List<Dimension> dimensions,
                         String stat) {}

    /** How the model is trained. A member the request left out is null, and the ranges are then empty. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Configuration(List<TimeRange> excludedTimeRanges, String metricTimezone, String adaptationSpeed,
                                String outlierFilteringStrength) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TimeRange(Instant startTime, Instant endTime) {}
}
