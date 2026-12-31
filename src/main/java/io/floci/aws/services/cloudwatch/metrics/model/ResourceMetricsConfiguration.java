package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * The detailed monitoring configuration of one AWS resource, identified by its ARN: "Each AWS resource identified by
 * its ARN can have at most one ResourceMetricsConfiguration. The resource ARN serves as the unique identifier for the
 * configuration."
 *
 * <p>{@code metricSelections} is null when the configuration names no metrics, in which case "CloudWatch collects all
 * available detailed metrics for the resource", and the field is left out of every answer.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record ResourceMetricsConfiguration(String resourceArn, List<ResourceMetricSelection> metricSelections,
                                           Instant createdAt, Instant updatedAt) {

    /** One selection: "Amazon CloudWatch collects only the metrics that you list here." */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ResourceMetricSelection(List<String> includeMetrics) {
    }
}
