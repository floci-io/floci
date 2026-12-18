package io.floci.aws.services.emr;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.applicationautoscaling.EcsCapacityAdjuster;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.StepAdjustment;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchUnits;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class EmrAutomaticScalingTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = "j-1ABCDEFGHIJKL";
    private static final String GROUP = "ig-1ABCDEFGHIJKL";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The guide's default scale-out rule, and the scale-in rule its DescribeCluster output shows beside it. */
    private static final String DEFAULT_RULES = """
            {"Constraints":{"MinCapacity":2,"MaxCapacity":10},"Rules":[
             {"Name":"Default-scale-out","Action":{"SimpleScalingPolicyConfiguration":
               {"AdjustmentType":"CHANGE_IN_CAPACITY","ScalingAdjustment":1,"CoolDown":300}},
              "Trigger":{"CloudWatchAlarmDefinition":{"ComparisonOperator":"LESS_THAN","EvaluationPeriods":1,
               "MetricName":"YARNMemoryAvailablePercentage","Namespace":"AWS/ElasticMapReduce","Period":300,
               "Threshold":15,"Statistic":"AVERAGE","Unit":"PERCENT",
               "Dimensions":[{"Key":"JobFlowId","Value":"%1$s"}]}}},
             {"Name":"Default-scale-in","Action":{"SimpleScalingPolicyConfiguration":
               {"AdjustmentType":"CHANGE_IN_CAPACITY","ScalingAdjustment":-1,"CoolDown":300}},
              "Trigger":{"CloudWatchAlarmDefinition":{"ComparisonOperator":"GREATER_THAN","EvaluationPeriods":1,
               "MetricName":"YARNMemoryAvailablePercentage","Namespace":"AWS/ElasticMapReduce","Period":300,
               "Threshold":75,"Statistic":"AVERAGE","Unit":"PERCENT",
               "Dimensions":[{"Key":"JobFlowId","Value":"%1$s"}]}}}]}
            """.formatted(CLUSTER);
    /** A rule with only what the model requires of it. */
    private static final String BARE_RULE = """
            {"Constraints":{"MinCapacity":0,"MaxCapacity":3},"Rules":[
             {"Name":"pending","Action":{"SimpleScalingPolicyConfiguration":{"ScalingAdjustment":2}},
              "Trigger":{"CloudWatchAlarmDefinition":{"ComparisonOperator":"GREATER_THAN_OR_EQUAL",
               "MetricName":"ContainerPending","Period":300,"Threshold":1}}}]}
            """;

    private final Map<String, MetricAlarm> alarms = new LinkedHashMap<>();
    // The alarms CloudWatch refuses to put, and to delete.
    private final Set<String> refusedPuts = new HashSet<>();
    private final Set<String> refusedDeletes = new HashSet<>();
    private ApplicationAutoScalingService autoScaling;
    private EmrAutomaticScaling scaling;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        CloudWatchMetricsService cloudWatch = mock(CloudWatchMetricsService.class);
        doAnswer(invocation -> {
            MetricAlarm alarm = invocation.getArgument(0);
            refuse(refusedPuts, alarm.getAlarmName());
            alarms.put(alarm.getAlarmName(), alarm);
            return null;
        }).when(cloudWatch).putMetricAlarm(any(MetricAlarm.class), anyString());
        doAnswer(invocation -> {
            for (String name : invocation.<List<String>>getArgument(0)) {
                refuse(refusedDeletes, name);
                alarms.remove(name);
            }
            return null;
        }).when(cloudWatch).deleteAlarms(any(), anyString());
        autoScaling = new ApplicationAutoScalingService(new InMemoryStorageFactory(ACCOUNT), regionResolver,
                cloudWatch, mock(EcsCapacityAdjuster.class), mock(IamService.class));
        scaling = new EmrAutomaticScaling(autoScaling, cloudWatch, regionResolver);
    }

    /**
     * The group is a scalable target within the policy's Constraints, with the cluster's AutoScalingRole; each rule a
     * step policy of one step on the side its alarm breaches, and an alarm of its CloudWatchAlarmDefinition whose
     * action is that policy.
     */
    @Test
    void eachRuleIsAStepPolicyOfTheGroupsTargetAndAnAlarmThatInvokesIt() {
        scaling.align(CLUSTER, GROUP, json(DEFAULT_RULES), "EMR_AutoScaling_DefaultRole", REGION);

        ScalableTarget target = targets().getFirst();
        assertEquals("instancegroup/" + CLUSTER + "/" + GROUP, target.getResourceId());
        assertEquals(2, target.getMinCapacity());
        assertEquals(10, target.getMaxCapacity());
        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/EMR_AutoScaling_DefaultRole", target.getRoleArn());
        Map<String, ScalingPolicy> policies = policies();
        assertEquals(Set.of("Default-scale-out", "Default-scale-in"), policies.keySet());
        ScalingPolicy out = policies.get("Default-scale-out");
        assertEquals("StepScaling", out.getPolicyType());
        assertEquals("ChangeInCapacity", out.getStepScalingConfiguration().getAdjustmentType());
        assertEquals(300, out.getStepScalingConfiguration().getCooldown());
        StepAdjustment outStep = out.getStepScalingConfiguration().getStepAdjustments().getFirst();
        assertNull(outStep.getMetricIntervalLowerBound());
        assertEquals(0.0, outStep.getMetricIntervalUpperBound());
        assertEquals(1, outStep.getScalingAdjustment());
        StepAdjustment inStep = policies.get("Default-scale-in").getStepScalingConfiguration().getStepAdjustments()
                .getFirst();
        assertEquals(0.0, inStep.getMetricIntervalLowerBound());
        assertNull(inStep.getMetricIntervalUpperBound());
        assertEquals(-1, inStep.getScalingAdjustment());

        MetricAlarm alarm = alarms.get(CLUSTER + "-" + GROUP + "-Default-scale-out_EMR_Auto_Scaling");
        assertEquals("AWS/ElasticMapReduce", alarm.getNamespace());
        assertEquals("YARNMemoryAvailablePercentage", alarm.getMetricName());
        assertEquals(List.of(new Dimension("JobFlowId", CLUSTER)), alarm.getDimensions());
        assertEquals("Average", alarm.getStatistic());
        assertEquals(300, alarm.getPeriod());
        assertEquals(1, alarm.getEvaluationPeriods());
        assertEquals(15.0, alarm.getThreshold());
        assertEquals("LessThanThreshold", alarm.getComparisonOperator());
        assertEquals("Percent", alarm.getUnit());
        assertEquals(List.of(out.getPolicyArn()), alarm.getAlarmActions());
        assertTrue(alarm.isActionsEnabled());
        assertEquals("GreaterThanThreshold",
                alarms.get(CLUSTER + "-" + GROUP + "-Default-scale-in_EMR_Auto_Scaling").getComparisonOperator());
    }

    /** What a rule leaves out is the model's default: AVERAGE, one period, CHANGE_IN_CAPACITY and no cooldown. */
    @Test
    void whatARuleLeavesOutIsTheModelsDefault() {
        scaling.align(CLUSTER, GROUP, json(BARE_RULE), "EMR_AutoScaling_DefaultRole", REGION);

        ScalingPolicy policy = policies().get("pending");
        assertEquals("ChangeInCapacity", policy.getStepScalingConfiguration().getAdjustmentType());
        assertEquals(0, policy.getStepScalingConfiguration().getCooldown());
        MetricAlarm alarm = alarms.get(CLUSTER + "-" + GROUP + "-pending_EMR_Auto_Scaling");
        assertEquals("AWS/ElasticMapReduce", alarm.getNamespace());
        assertEquals("Average", alarm.getStatistic());
        assertEquals(1, alarm.getEvaluationPeriods());
        assertEquals("GreaterThanOrEqualToThreshold", alarm.getComparisonOperator());
        assertNull(alarm.getUnit());
        assertEquals(List.of(), alarm.getDimensions());
    }

    /** A cluster's AutoScalingRole given by its ARN is the target's role as it is. */
    @Test
    void aRoleGivenByItsArnIsTheTargetsRoleAsItIs() {
        String role = "arn:aws:iam::" + ACCOUNT + ":role/scaling/EmrScaling";

        scaling.align(CLUSTER, GROUP, json(BARE_RULE), role, REGION);

        assertEquals(role, targets().getFirst().getRoleArn());
    }

    /** A policy one of whose rules cannot be attached leaves nothing attached, and says why. */
    @Test
    void aPolicyThatCannotBeAttachedWholeLeavesNothingAttached() {
        refusedPuts.add(EmrAutomaticScaling.alarmName(CLUSTER, GROUP, "Default-scale-in"));

        assertThrows(AwsException.class,
                () -> scaling.align(CLUSTER, GROUP, json(DEFAULT_RULES), "EMR_AutoScaling_DefaultRole", REGION));

        assertEquals(List.of(), targets());
        assertEquals(Map.of(), policies());
        assertEquals(Map.of(), alarms);
    }

    /**
     * An alarm CloudWatch will not delete, as one a composite alarm names, keeps the scalable target and its policies,
     * so the next check finds them and takes them down once it can; the group's other alarms go meanwhile.
     */
    @Test
    void anAlarmThatCannotBeDeletedKeepsTheTargetForTheNextCheck() {
        scaling.align(CLUSTER, GROUP, json(DEFAULT_RULES), "EMR_AutoScaling_DefaultRole", REGION);
        String kept = EmrAutomaticScaling.alarmName(CLUSTER, GROUP, "Default-scale-out");
        refusedDeletes.add(kept);

        assertThrows(AwsException.class, () -> scaling.align(CLUSTER, GROUP, null, null, REGION));

        assertEquals(1, targets().size());
        assertEquals(Set.of(kept), alarms.keySet());

        refusedDeletes.clear();
        scaling.align(CLUSTER, GROUP, null, null, REGION);

        assertEquals(List.of(), targets());
        assertEquals(Map.of(), alarms);
    }

    /** A policy put again takes the place of what the last one attached, and none takes everything down. */
    @Test
    void aPolicyPutAgainReplacesTheLastOnesAndNoneTakesItAllDown() {
        scaling.align(CLUSTER, GROUP, json(DEFAULT_RULES), "EMR_AutoScaling_DefaultRole", REGION);

        scaling.align(CLUSTER, GROUP, json(BARE_RULE), "EMR_AutoScaling_DefaultRole", REGION);

        assertEquals(Set.of("pending"), policies().keySet());
        assertEquals(Set.of(CLUSTER + "-" + GROUP + "-pending_EMR_Auto_Scaling"), alarms.keySet());
        assertEquals(3, targets().getFirst().getMaxCapacity());

        scaling.align(CLUSTER, GROUP, null, "EMR_AutoScaling_DefaultRole", REGION);

        assertEquals(List.of(), targets());
        assertEquals(Map.of(), alarms);
    }

    /** Each of the EMR model's units is one of CloudWatch's, and no two the same one. */
    @Test
    void eachUnitIsTheCloudWatchUnitOfItsName() {
        Set<String> written = EmrAutomaticScaling.UNITS.stream().map(EmrAutomaticScaling::cloudWatchUnit)
                .collect(Collectors.toSet());

        assertEquals(CloudWatchUnits.ALL, written);
        assertEquals("Microseconds", EmrAutomaticScaling.cloudWatchUnit("MICRO_SECONDS"));
        assertEquals("Kilobits/Second", EmrAutomaticScaling.cloudWatchUnit("KILO_BITS_PER_SECOND"));
    }

    /** A dimension written ${emr.clusterId}, or as AWS's other example writes it, reads back as the cluster's id. */
    @Test
    void aDimensionWrittenAsTheClusterIdVariableReadsBackAsTheClusterId() {
        JsonNode given = json("""
                {"Constraints":{"MinCapacity":0,"MaxCapacity":3},"Rules":[
                 {"Name":"one","Trigger":{"CloudWatchAlarmDefinition":{"Dimensions":[
                  {"Key":"JobFlowId","Value":"${emr.clusterId}"},{"Key":"Other","Value":"kept"}]}}},
                 {"Name":"two","Trigger":{"CloudWatchAlarmDefinition":{"Dimensions":[
                  {"Key":"JobFlowId","Value":"${emr.clusterID}"},{"Key":"Other","Value":"kept"}]}}}]}
                """);

        JsonNode resolved = EmrAutomaticScaling.resolved(given, CLUSTER);

        for (JsonNode rule : resolved.path("Rules")) {
            JsonNode dimensions = rule.path("Trigger").path("CloudWatchAlarmDefinition").path("Dimensions");
            assertEquals(CLUSTER, dimensions.get(0).path("Value").asText());
            assertEquals("kept", dimensions.get(1).path("Value").asText());
        }
        assertEquals("${emr.clusterId}", given.path("Rules").get(0).path("Trigger").path("CloudWatchAlarmDefinition")
                .path("Dimensions").get(0).path("Value").asText());
    }

    // Fails as CloudWatch refusing an alarm does, where it is among those refused.
    private static void refuse(Set<String> refused, String alarmName) {
        if (refused.contains(alarmName)) {
            throw new AwsException("ValidationException", "Alarm " + alarmName + " is refused.", 400);
        }
    }

    private List<ScalableTarget> targets() {
        return autoScaling.describeScalableTargets(EmrAutomaticScaling.NAMESPACE, null, null, REGION);
    }

    private Map<String, ScalingPolicy> policies() {
        return autoScaling.describeScalingPolicies(EmrAutomaticScaling.NAMESPACE, null, null, null, REGION).stream()
                .collect(Collectors.toMap(ScalingPolicy::getPolicyName, policy -> policy));
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
