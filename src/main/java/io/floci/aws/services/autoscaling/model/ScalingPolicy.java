package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ScalingPolicy {

    private String policyName;
    private String policyArn;
    private String autoScalingGroupName;
    private String policyType;          // SimpleScaling | StepScaling | TargetTrackingScaling | PredictiveScaling
    private String adjustmentType;      // ChangeInCapacity | ExactCapacity | PercentChangeInCapacity
    private Integer scalingAdjustment;
    private Integer cooldown;
    private Integer minAdjustmentMagnitude;
    private List<StepAdjustment> stepAdjustments = new ArrayList<>();
    // Null in a policy an earlier Floci saved, which is enabled.
    private Boolean enabled;
    private String metricAggregationType;
    private Integer estimatedInstanceWarmup;
    private TargetTrackingConfiguration targetTrackingConfiguration;
    private PredictiveScalingConfiguration predictiveScalingConfiguration;
    private Instant predictiveSince;
    private String region;

    public ScalingPolicy() {}

    public String getPolicyName() { return policyName; }
    public void setPolicyName(String v) { this.policyName = v; }

    public String getPolicyArn() { return policyArn; }
    public void setPolicyArn(String v) { this.policyArn = v; }

    public String getAutoScalingGroupName() { return autoScalingGroupName; }
    public void setAutoScalingGroupName(String v) { this.autoScalingGroupName = v; }

    public String getPolicyType() { return policyType; }
    public void setPolicyType(String v) { this.policyType = v; }

    public String getAdjustmentType() { return adjustmentType; }
    public void setAdjustmentType(String v) { this.adjustmentType = v; }

    public Integer getScalingAdjustment() { return scalingAdjustment; }
    public void setScalingAdjustment(Integer v) { this.scalingAdjustment = v; }

    /** The policy's own cooldown, or null for the group's default. */
    public Integer getCooldown() { return cooldown; }
    public void setCooldown(Integer v) { this.cooldown = v; }

    public Integer getMinAdjustmentMagnitude() { return minAdjustmentMagnitude; }
    public void setMinAdjustmentMagnitude(Integer v) { this.minAdjustmentMagnitude = v; }

    public List<StepAdjustment> getStepAdjustments() { return stepAdjustments; }
    public void setStepAdjustments(List<StepAdjustment> v) { this.stepAdjustments = v; }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean v) { this.enabled = v; }

    public String getMetricAggregationType() { return metricAggregationType; }
    public void setMetricAggregationType(String v) { this.metricAggregationType = v; }

    public Integer getEstimatedInstanceWarmup() { return estimatedInstanceWarmup; }
    public void setEstimatedInstanceWarmup(Integer v) { this.estimatedInstanceWarmup = v; }

    public TargetTrackingConfiguration getTargetTrackingConfiguration() { return targetTrackingConfiguration; }
    public void setTargetTrackingConfiguration(TargetTrackingConfiguration v) { this.targetTrackingConfiguration = v; }

    public PredictiveScalingConfiguration getPredictiveScalingConfiguration() { return predictiveScalingConfiguration; }
    public void setPredictiveScalingConfiguration(PredictiveScalingConfiguration v) {
        this.predictiveScalingConfiguration = v;
    }

    /** When the policy became a predictive one. It has no forecast for the hours before. */
    public Instant getPredictiveSince() { return predictiveSince; }
    public void setPredictiveSince(Instant v) { this.predictiveSince = v; }

    public String getRegion() { return region; }
    public void setRegion(String v) { this.region = v; }

    /** One step of a step scaling policy. A bound left out is infinite. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StepAdjustment(Double metricIntervalLowerBound, Double metricIntervalUpperBound,
                                 Integer scalingAdjustment) {
    }

    /** What {@code PutScalingPolicy} says of a step policy, and of whether the policy is enabled. */
    public record Steps(List<StepAdjustment> adjustments, Integer minAdjustmentMagnitude,
                        String metricAggregationType, Boolean enabled) {

        public static final Steps NONE = new Steps(List.of(), null, null, null);
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TargetTrackingConfiguration {
        private PredefinedMetricSpecification predefinedMetricSpecification;
        private CustomizedMetricSpecification customizedMetricSpecification;
        private Double targetValue;
        private Boolean disableScaleIn;

        public TargetTrackingConfiguration() {}

        public PredefinedMetricSpecification getPredefinedMetricSpecification() { return predefinedMetricSpecification; }
        public void setPredefinedMetricSpecification(PredefinedMetricSpecification v) { this.predefinedMetricSpecification = v; }

        public CustomizedMetricSpecification getCustomizedMetricSpecification() { return customizedMetricSpecification; }
        public void setCustomizedMetricSpecification(CustomizedMetricSpecification v) { this.customizedMetricSpecification = v; }

        public Double getTargetValue() { return targetValue; }
        public void setTargetValue(Double v) { this.targetValue = v; }

        public Boolean getDisableScaleIn() { return disableScaleIn; }
        public void setDisableScaleIn(Boolean v) { this.disableScaleIn = v; }
    }

    /** CustomizedMetricSpecification, the alternative to naming a predefined metric. */
    @RegisterForReflection
    public static class CustomizedMetricSpecification {
        private String metricName;
        private String namespace;
        private String statistic;
        private String unit;
        private Integer period;
        private List<MetricDimension> dimensions = new ArrayList<>();
        private List<TargetTrackingMetricDataQuery> metrics = new ArrayList<>();

        public CustomizedMetricSpecification() {}

        public String getMetricName() { return metricName; }
        public void setMetricName(String v) { this.metricName = v; }
        public String getNamespace() { return namespace; }
        public void setNamespace(String v) { this.namespace = v; }
        public String getStatistic() { return statistic; }
        public void setStatistic(String v) { this.statistic = v; }
        public String getUnit() { return unit; }
        public void setUnit(String v) { this.unit = v; }
        public Integer getPeriod() { return period; }
        public void setPeriod(Integer v) { this.period = v; }
        public List<MetricDimension> getDimensions() { return dimensions; }
        public void setDimensions(List<MetricDimension> v) { this.dimensions = v; }
        public List<TargetTrackingMetricDataQuery> getMetrics() { return metrics; }
        public void setMetrics(List<TargetTrackingMetricDataQuery> v) { this.metrics = v; }
    }

    /**
     * One entry of CustomizedMetricSpecification.Metrics, the metric data query form. It carries
     * either an Expression for metric math or a MetricStat naming a raw metric, never both. The
     * model requires Id.
     */
    @RegisterForReflection
    public static class TargetTrackingMetricDataQuery {
        private String id;
        private String expression;
        private String label;
        private Integer period;
        private Boolean returnData;
        private TargetTrackingMetricStat metricStat;

        public TargetTrackingMetricDataQuery() {}

        public String getId() { return id; }
        public void setId(String v) { this.id = v; }
        public String getExpression() { return expression; }
        public void setExpression(String v) { this.expression = v; }
        public String getLabel() { return label; }
        public void setLabel(String v) { this.label = v; }
        /** The query's own Period, which the model keeps separate from MetricStat.Period. */
        public Integer getPeriod() { return period; }
        public void setPeriod(Integer v) { this.period = v; }
        public Boolean getReturnData() { return returnData; }
        public void setReturnData(Boolean v) { this.returnData = v; }
        public TargetTrackingMetricStat getMetricStat() { return metricStat; }
        public void setMetricStat(TargetTrackingMetricStat v) { this.metricStat = v; }
    }

    /** MetricStat, which the model requires to carry both a Metric and a Stat. */
    @RegisterForReflection
    public static class TargetTrackingMetricStat {
        private String stat;
        private String unit;
        private Integer period;
        private Metric metric;

        public TargetTrackingMetricStat() {}

        public String getStat() { return stat; }
        public void setStat(String v) { this.stat = v; }
        public String getUnit() { return unit; }
        public void setUnit(String v) { this.unit = v; }
        public Integer getPeriod() { return period; }
        public void setPeriod(Integer v) { this.period = v; }
        public Metric getMetric() { return metric; }
        public void setMetric(Metric v) { this.metric = v; }
    }

    /** The raw metric a MetricStat names. The model requires Namespace and MetricName. */
    @RegisterForReflection
    public static class Metric {
        private String namespace;
        private String metricName;
        private List<MetricDimension> dimensions = new ArrayList<>();

        public Metric() {}

        public String getNamespace() { return namespace; }
        public void setNamespace(String v) { this.namespace = v; }
        public String getMetricName() { return metricName; }
        public void setMetricName(String v) { this.metricName = v; }
        public List<MetricDimension> getDimensions() { return dimensions; }
        public void setDimensions(List<MetricDimension> v) { this.dimensions = v; }
    }

    /** A dimension of a customized metric. The model requires both members. */
    @RegisterForReflection
    public static class MetricDimension {
        private String name;
        private String value;

        public MetricDimension() {}

        public String getName() { return name; }
        public void setName(String v) { this.name = v; }
        public String getValue() { return value; }
        public void setValue(String v) { this.value = v; }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PredefinedMetricSpecification {
        private String predefinedMetricType;
        private String resourceLabel;

        public PredefinedMetricSpecification() {}

        public String getPredefinedMetricType() { return predefinedMetricType; }
        public void setPredefinedMetricType(String v) { this.predefinedMetricType = v; }

        public String getResourceLabel() { return resourceLabel; }
        public void setResourceLabel(String v) { this.resourceLabel = v; }
    }
}
