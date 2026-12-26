package io.floci.aws.services.applicationautoscaling.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

import java.util.List;

/**
 * Predictive scaling configuration for a scaling policy, under the member names the API gives it. A member the
 * request left out stays null and is not written back, so its documented default is not reported as configured.
 *
 * @see <a href="https://docs.aws.amazon.com/autoscaling/application/APIReference/API_PredictiveScalingPolicyConfiguration.html">PredictiveScalingPolicyConfiguration</a>
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
public record PredictiveScalingConfiguration(List<MetricSpecification> metricSpecifications, String mode,
                                             Integer schedulingBufferTime, String maxCapacityBreachBehavior,
                                             Integer maxCapacityBuffer) {

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
    public record MetricSpecification(Double targetValue,
                                      PredefinedMetric predefinedMetricPairSpecification,
                                      PredefinedMetric predefinedScalingMetricSpecification,
                                      PredefinedMetric predefinedLoadMetricSpecification,
                                      CustomizedMetric customizedScalingMetricSpecification,
                                      CustomizedMetric customizedLoadMetricSpecification,
                                      CustomizedMetric customizedCapacityMetricSpecification) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
    public record PredefinedMetric(String predefinedMetricType, String resourceLabel) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
    public record CustomizedMetric(List<MetricDataQuery> metricDataQueries) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
    public record MetricDataQuery(String id, String expression, MetricStat metricStat, String label,
                                  Boolean returnData) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
    public record MetricStat(Metric metric, String stat, String unit) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
    public record Metric(List<MetricDimension> dimensions, String metricName, String namespace) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
    public record MetricDimension(String name, String value) {
    }
}
