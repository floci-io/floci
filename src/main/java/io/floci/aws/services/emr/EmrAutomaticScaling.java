package io.floci.aws.services.emr;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.StepAdjustment;
import io.floci.aws.services.applicationautoscaling.model.StepScalingConfiguration;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Attaches an instance group's automatic scaling policy the way EMR does, through Application Auto Scaling and
 * CloudWatch in the cluster's account: the service role AWS gives EMR may register scalable targets, put and delete
 * scaling policies, put and delete the alarms named {@code *_EMR_Auto_Scaling}, and pass the automatic scaling role,
 * and Application Auto Scaling's EMR permissions let it ModifyInstanceGroups. So the group is a scalable target
 * ({@code instancegroup/<cluster>/<group>}, {@code elasticmapreduce:instancegroup:InstanceCount}) within the policy's
 * Constraints, each rule a step scaling policy of one step on the side its alarm breaches, and each rule's
 * CloudWatchAlarmDefinition an alarm whose action is that policy. The alarm's name before the suffix, the policy's
 * name and the alarm's description are Floci's reading: no source gives them.
 */
@ApplicationScoped
public class EmrAutomaticScaling {

    private static final Logger LOG = Logger.getLogger(EmrAutomaticScaling.class);
    static final String NAMESPACE = "elasticmapreduce";
    static final String DIMENSION = "elasticmapreduce:instancegroup:InstanceCount";
    static final String ALARM_SUFFIX = "_EMR_Auto_Scaling";
    /** What a dimension's value stands for, written as AWS's own examples write it: the cluster's id. */
    private static final Set<String> CLUSTER_ID_VARIABLES = Set.of("${emr.clusterId}", "${emr.clusterID}");
    private static final Map<String, String> COMPARISONS = Map.of(
            "GREATER_THAN_OR_EQUAL", "GreaterThanOrEqualToThreshold", "GREATER_THAN", "GreaterThanThreshold",
            "LESS_THAN", "LessThanThreshold", "LESS_THAN_OR_EQUAL", "LessThanOrEqualToThreshold");
    private static final Map<String, String> STATISTICS = Map.of("SAMPLE_COUNT", "SampleCount",
            "AVERAGE", "Average", "SUM", "Sum", "MINIMUM", "Minimum", "MAXIMUM", "Maximum");
    private static final Map<String, String> ADJUSTMENT_TYPES = Map.of("CHANGE_IN_CAPACITY", "ChangeInCapacity",
            "PERCENT_CHANGE_IN_CAPACITY", "PercentChangeInCapacity", "EXACT_CAPACITY", "ExactCapacity");
    /** The units of the EMR model's Unit, each as CloudWatch writes it. */
    static final Set<String> UNITS = Set.of("NONE", "SECONDS", "MICRO_SECONDS", "MILLI_SECONDS", "BYTES",
            "KILO_BYTES", "MEGA_BYTES", "GIGA_BYTES", "TERA_BYTES", "BITS", "KILO_BITS", "MEGA_BITS", "GIGA_BITS",
            "TERA_BITS", "PERCENT", "COUNT", "BYTES_PER_SECOND", "KILO_BYTES_PER_SECOND", "MEGA_BYTES_PER_SECOND",
            "GIGA_BYTES_PER_SECOND", "TERA_BYTES_PER_SECOND", "BITS_PER_SECOND", "KILO_BITS_PER_SECOND",
            "MEGA_BITS_PER_SECOND", "GIGA_BITS_PER_SECOND", "TERA_BITS_PER_SECOND", "COUNT_PER_SECOND");
    // The EMR model's defaults: "The default is AWS/ElasticMapReduce", "The default is AVERAGE", "The default value is
    // 1", "CHANGE_IN_CAPACITY is the default" and CoolDown's "The default value is 0".
    private static final String DEFAULT_NAMESPACE = "AWS/ElasticMapReduce";
    private static final String DEFAULT_STATISTIC = "AVERAGE";
    private static final int DEFAULT_EVALUATION_PERIODS = 1;
    private static final String DEFAULT_ADJUSTMENT_TYPE = "CHANGE_IN_CAPACITY";
    private static final int DEFAULT_COOLDOWN = 0;

    private final ApplicationAutoScalingService autoScaling;
    private final CloudWatchMetricsService cloudWatch;
    private final RegionResolver regionResolver;

    @Inject
    public EmrAutomaticScaling(ApplicationAutoScalingService autoScaling, CloudWatchMetricsService cloudWatch,
                               RegionResolver regionResolver) {
        this.autoScaling = autoScaling;
        this.cloudWatch = cloudWatch;
        this.regionResolver = regionResolver;
    }

    /**
     * Puts the scaling of the cluster's group in line with {@code policy}, its AutoScalingPolicy as stored, in the
     * request's account: what an earlier policy attached goes, and the policy is attached, none for null, with
     * {@code role}, the cluster's AutoScalingRole, as the scalable target's role. A policy that cannot be attached
     * whole leaves nothing attached.
     */
    void align(String clusterId, String groupId, JsonNode policy, String role, String region) {
        String resourceId = resourceId(clusterId, groupId);
        detach(clusterId, groupId, resourceId, region);
        if (policy == null) {
            return;
        }
        try {
            attach(clusterId, groupId, resourceId, policy, role, region);
        } catch (RuntimeException e) {
            try {
                detach(clusterId, groupId, resourceId, region);
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        LOG.infov("Attached the automatic scaling policy of instance group {0} of cluster {1}", groupId, clusterId);
    }

    private void attach(String clusterId, String groupId, String resourceId, JsonNode policy, String role,
                        String region) {
        JsonNode constraints = policy.path("Constraints");
        autoScaling.registerScalableTarget(NAMESPACE, resourceId, DIMENSION,
                JsonNodes.asInt(constraints.path("MinCapacity"), 0),
                JsonNodes.asInt(constraints.path("MaxCapacity"), 0), roleArn(role), null, null, region);
        for (JsonNode rule : policy.path("Rules")) {
            String name = JsonNodes.asText(rule.path("Name"), "");
            JsonNode alarm = rule.path("Trigger").path("CloudWatchAlarmDefinition");
            ScalingPolicy scaling = autoScaling.putScalingPolicy(name, "StepScaling", NAMESPACE, resourceId,
                    DIMENSION, null, stepScaling(rule.path("Action").path("SimpleScalingPolicyConfiguration"),
                            JsonNodes.asText(alarm.path("ComparisonOperator"), "")), region);
            cloudWatch.putMetricAlarm(alarm(clusterId, groupId, name, alarm, scaling.getPolicyArn()), region);
        }
    }

    /**
     * Takes down what is attached for the group: each policy's alarm, one at a time as CloudWatch refuses a whole
     * DeleteAlarms naming one a composite alarm still names, then the scalable target with its policies. While an
     * alarm that invokes one of them is left, as where a composite alarm names it, the target stays, so the next
     * check finds it again; the first refusal is thrown once every alarm has been tried.
     */
    private void detach(String clusterId, String groupId, String resourceId, String region) {
        if (autoScaling.describeScalableTargets(NAMESPACE, List.of(resourceId), DIMENSION, region).isEmpty()) {
            return;
        }
        RuntimeException refused = null;
        for (ScalingPolicy policy : autoScaling.describeScalingPolicies(NAMESPACE, resourceId, DIMENSION, null,
                region)) {
            try {
                cloudWatch.deleteAlarms(List.of(alarmName(clusterId, groupId, policy.getPolicyName())), region);
            } catch (RuntimeException e) {
                if (refused == null) {
                    refused = e;
                } else {
                    refused.addSuppressed(e);
                }
            }
        }
        if (refused != null) {
            throw refused;
        }
        autoScaling.deregisterScalableTarget(NAMESPACE, resourceId, DIMENSION, region);
        LOG.infov("Detached the automatic scaling policy of instance group {0} of cluster {1}", groupId, clusterId);
    }

    static String resourceId(String clusterId, String groupId) {
        return "instancegroup/" + clusterId + "/" + groupId;
    }

    /**
     * The longest rule name whose alarm name CloudWatch takes, at most 255 characters, with a cluster's id
     * ({@code j-} and 13 more) and a group's ({@code ig-} and 13 more) before it.
     */
    static final int MAX_RULE_NAME = 255 - alarmName("j-0000000000000", "ig-0000000000000", "").length();

    static String alarmName(String clusterId, String groupId, String ruleName) {
        return clusterId + "-" + groupId + "-" + ruleName + ALARM_SUFFIX;
    }

    // The role named by its name, as --auto-scaling-role EMR_AutoScaling_DefaultRole names it, or by its ARN; none
    // leaves Application Auto Scaling's own.
    private String roleArn(String role) {
        if (role == null || role.isBlank()) {
            return null;
        }
        return AwsArnUtils.isArn(role) ? role : regionResolver.buildGlobalArn("iam", "role/" + role);
    }

    /**
     * The step scaling a rule's SimpleScalingPolicyConfiguration makes: one step, from the threshold out on the side
     * the alarm breaches, so it applies whenever the alarm does.
     */
    static StepScalingConfiguration stepScaling(JsonNode action, String comparison) {
        StepAdjustment step = new StepAdjustment();
        if (comparison.startsWith("GREATER")) {
            step.setMetricIntervalLowerBound(0.0);
        } else {
            step.setMetricIntervalUpperBound(0.0);
        }
        step.setScalingAdjustment(JsonNodes.asInt(action.path("ScalingAdjustment"), 0));
        StepScalingConfiguration scaling = new StepScalingConfiguration();
        scaling.setAdjustmentType(ADJUSTMENT_TYPES.get(
                JsonNodes.asText(action.path("AdjustmentType"), DEFAULT_ADJUSTMENT_TYPE)));
        scaling.setCooldown(JsonNodes.asInt(action.path("CoolDown"), DEFAULT_COOLDOWN));
        scaling.setStepAdjustments(List.of(step));
        return scaling;
    }

    /** The alarm a rule's CloudWatchAlarmDefinition makes, which invokes {@code policyArn} while it is in ALARM. */
    static MetricAlarm alarm(String clusterId, String groupId, String ruleName, JsonNode definition,
                             String policyArn) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName(alarmName(clusterId, groupId, ruleName));
        alarm.setAlarmDescription("Automatic scaling rule " + ruleName + " of instance group " + groupId
                + " of EMR cluster " + clusterId + ".");
        alarm.setActionsEnabled(true);
        alarm.setNamespace(JsonNodes.asText(definition.path("Namespace"), DEFAULT_NAMESPACE));
        alarm.setMetricName(JsonNodes.asText(definition.path("MetricName"), null));
        List<Dimension> dimensions = new ArrayList<>();
        for (JsonNode dimension : definition.path("Dimensions")) {
            dimensions.add(new Dimension(JsonNodes.asText(dimension.path("Key"), null),
                    JsonNodes.asText(dimension.path("Value"), null)));
        }
        alarm.setDimensions(dimensions);
        alarm.setStatistic(STATISTICS.get(JsonNodes.asText(definition.path("Statistic"), DEFAULT_STATISTIC)));
        alarm.setPeriod(JsonNodes.asInt(definition.path("Period"), 0));
        alarm.setEvaluationPeriods(JsonNodes.asInt(definition.path("EvaluationPeriods"), DEFAULT_EVALUATION_PERIODS));
        alarm.setThreshold(definition.path("Threshold").asDouble());
        alarm.setComparisonOperator(COMPARISONS.get(JsonNodes.asText(definition.path("ComparisonOperator"), "")));
        String unit = JsonNodes.asText(definition.path("Unit"), null);
        if (unit != null) {
            alarm.setUnit(cloudWatchUnit(unit));
        }
        alarm.setAlarmActions(List.of(policyArn));
        return alarm;
    }

    /**
     * An EMR Unit as CloudWatch writes it: {@code MICRO_SECONDS} is {@code Microseconds}, {@code KILO_BYTES_PER_SECOND}
     * is {@code Kilobytes/Second} and {@code NONE} is {@code None}.
     */
    static String cloudWatchUnit(String unit) {
        boolean perSecond = unit.endsWith("_PER_SECOND");
        String base = (perSecond ? unit.substring(0, unit.length() - "_PER_SECOND".length()) : unit)
                .replace("_", "").toLowerCase(Locale.ROOT);
        String written = Character.toUpperCase(base.charAt(0)) + base.substring(1);
        return perSecond ? written + "/Second" : written;
    }

    /**
     * {@code policy} with each rule's dimension value written {@code ${emr.clusterId}} as {@code clusterId}, as
     * DescribeCluster shows a policy put with it.
     */
    static JsonNode resolved(JsonNode policy, String clusterId) {
        JsonNode copy = policy.deepCopy();
        for (JsonNode rule : copy.path("Rules")) {
            for (JsonNode dimension : rule.path("Trigger").path("CloudWatchAlarmDefinition").path("Dimensions")) {
                if (dimension.isObject() && CLUSTER_ID_VARIABLES.contains(JsonNodes.asText(dimension.path("Value"),
                        ""))) {
                    ((ObjectNode) dimension).put("Value", clusterId);
                }
            }
        }
        return copy;
    }

    /** Whether {@code operator} is one of the model's ComparisonOperator values. */
    static boolean isComparison(String operator) {
        return COMPARISONS.containsKey(operator);
    }

    /** Whether {@code statistic} is one of the model's Statistic values. */
    static boolean isStatistic(String statistic) {
        return STATISTICS.containsKey(statistic);
    }

    /** Whether {@code type} is one of the model's AdjustmentType values. */
    static boolean isAdjustmentType(String type) {
        return ADJUSTMENT_TYPES.containsKey(type);
    }
}
