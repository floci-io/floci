package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class MetricAlarm extends Alarm {
    /** How often AWS evaluates an alarm with a period of a minute or more; the evaluation suite saw one reclaim a state in about 30s. */
    private static final long MAX_HOLD_SECONDS = 60;
    /** How often AWS evaluates an alarm with a 10, 20 or 30 second period. */
    private static final long SHORT_PERIOD_HOLD_SECONDS = 10;

    @Override
    public String getAlarmType() { return "MetricAlarm"; }

    private String metricName;
    private String namespace;
    private String statistic;
    private String extendedStatistic;
    private List<Dimension> dimensions = new ArrayList<>();
    /** Single-metric period; absent for alarms whose periods are defined in Metrics. */
    private Integer period;
    private List<AlarmMetricDataQuery> metrics = new ArrayList<>();
    private String unit;
    private int evaluationPeriods;
    /**
     * The M of an "M out of N" alarm, exactly as the caller set it, or null when the caller set
     * nothing. It stays nullable so a response can tell the two apart: AWS omits the member from
     * DescribeAlarms for an alarm that never carried one, and echoing a number nobody asked for
     * reads as drift to any client that re-plans. {@link AlarmEvaluator} supplies EvaluationPeriods
     * for the evaluation maths instead of storing it here.
     */
    private Integer datapointsToAlarm;
    private double threshold;
    private String comparisonOperator;
    private String treatMissingData = "missing";
    private String evaluateLowSampleCountPercentile;
    /** A PromQL alarm's criteria; null for an alarm on a metric or on metric math. */
    private AlarmEvaluationCriteria evaluationCriteria;
    /** How often, in seconds, a PromQL alarm runs its query; null for any other alarm. */
    private Integer evaluationInterval;
    /** {@code PARTIAL_DATA} or {@code EVALUATION_ERROR} after an evaluation that could not see or run it all. */
    private String evaluationState;
    /** A PromQL alarm's contributors, pending or in {@code ALARM}, in the order its query last returned them. */
    private List<AlarmContributor> contributors = new ArrayList<>();
    /** When, in epoch milliseconds, a PromQL alarm last ran its query; 0 before it first does. */
    private long lastEvaluatedAt;
    /**
     * A new random id each time PutMetricAlarm stores the alarm, so an evaluation can tell the alarm it read from one
     * that has since been updated, or deleted and created again.
     */
    private String revision;

    public String getMetricName() { return metricName; }
    public void setMetricName(String metricName) { this.metricName = metricName; }

    public String getNamespace() { return namespace; }
    public void setNamespace(String namespace) { this.namespace = namespace; }

    public String getStatistic() { return statistic; }
    public void setStatistic(String statistic) { this.statistic = statistic; }

    public String getExtendedStatistic() { return extendedStatistic; }
    public void setExtendedStatistic(String extendedStatistic) { this.extendedStatistic = extendedStatistic; }

    public List<Dimension> getDimensions() { return dimensions; }
    public void setDimensions(List<Dimension> dimensions) { this.dimensions = dimensions; }

    public Integer getPeriod() { return period; }
    public void setPeriod(Integer period) { this.period = period; }

    public List<AlarmMetricDataQuery> getMetrics() { return metrics; }
    public void setMetrics(List<AlarmMetricDataQuery> metrics) {
        this.metrics = metrics == null ? new ArrayList<>() : new ArrayList<>(metrics);
    }

    public String getUnit() { return unit; }
    public void setUnit(String unit) { this.unit = unit; }

    public int getEvaluationPeriods() { return evaluationPeriods; }
    public void setEvaluationPeriods(int evaluationPeriods) { this.evaluationPeriods = evaluationPeriods; }

    public Integer getDatapointsToAlarm() { return datapointsToAlarm; }
    public void setDatapointsToAlarm(Integer datapointsToAlarm) { this.datapointsToAlarm = datapointsToAlarm; }

    public double getThreshold() { return threshold; }
    public void setThreshold(double threshold) { this.threshold = threshold; }

    public String getComparisonOperator() { return comparisonOperator; }
    public void setComparisonOperator(String comparisonOperator) { this.comparisonOperator = comparisonOperator; }

    public String getTreatMissingData() { return treatMissingData; }
    public void setTreatMissingData(String treatMissingData) { this.treatMissingData = treatMissingData; }

    public String getEvaluateLowSampleCountPercentile() { return evaluateLowSampleCountPercentile; }
    public void setEvaluateLowSampleCountPercentile(String percentile) { this.evaluateLowSampleCountPercentile = percentile; }

    /**
     * Whether a client's SetAlarmState still holds at {@code nowSeconds}: until the alarm's next evaluation, which AWS
     * runs every EvaluationInterval for a PromQL alarm, every 10s for a 10, 20 or 30 second period, else every 60s.
     */
    public boolean stateHeld(long nowSeconds) {
        long forced = getStateForcedTimestamp();
        return forced > 0 && forced + holdSeconds() > nowSeconds;
    }

    private long holdSeconds() {
        if (evaluationInterval != null) {
            return evaluationInterval;
        }
        return period != null && period < MAX_HOLD_SECONDS ? SHORT_PERIOD_HOLD_SECONDS : MAX_HOLD_SECONDS;
    }

    public AlarmEvaluationCriteria getEvaluationCriteria() { return evaluationCriteria; }
    public void setEvaluationCriteria(AlarmEvaluationCriteria evaluationCriteria) { this.evaluationCriteria = evaluationCriteria; }

    /** The PromQL criteria of a PromQL alarm, null for any other alarm. */
    public AlarmPromQlCriteria promQlCriteria() {
        return evaluationCriteria == null ? null : evaluationCriteria.promQLCriteria();
    }

    public Integer getEvaluationInterval() { return evaluationInterval; }
    public void setEvaluationInterval(Integer evaluationInterval) { this.evaluationInterval = evaluationInterval; }

    public String getEvaluationState() { return evaluationState; }
    public void setEvaluationState(String evaluationState) { this.evaluationState = evaluationState; }

    public List<AlarmContributor> getContributors() { return contributors; }
    public void setContributors(List<AlarmContributor> contributors) {
        this.contributors = contributors == null ? new ArrayList<>() : new ArrayList<>(contributors);
    }

    public long getLastEvaluatedAt() { return lastEvaluatedAt; }
    public void setLastEvaluatedAt(long lastEvaluatedAt) { this.lastEvaluatedAt = lastEvaluatedAt; }

    public String getRevision() { return revision; }
    public void setRevision(String revision) { this.revision = revision; }

}
