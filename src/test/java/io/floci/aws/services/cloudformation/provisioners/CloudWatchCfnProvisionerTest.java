package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::CloudWatch::Alarm}. */
class CloudWatchCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:cpu";

    private CloudWatchMetricsService metrics;
    private CloudWatchCfnProvisioner provisioner;
    private ProvisionContext ctx;

    @BeforeEach
    void setUp() {
        metrics = mock(CloudWatchMetricsService.class);
        provisioner = new CloudWatchCfnProvisioner(metrics);
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        ctx = new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    private static JsonNode props(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private MetricAlarm provisionAndCapture(String json) {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());
        provisioner.provision(r, props(json), ctx);
        ArgumentCaptor<MetricAlarm> alarm = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metrics).putMetricAlarm(alarm.capture(), eq(REGION), any(CloudWatchMetricsService.AlarmEvaluation.class));
        return alarm.getValue();
    }

    @Test
    void refIsTheAlarmNameAndTheAlarmReachesTheService() {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props("""
                {"AlarmName": "cpu-high", "MetricName": "CPUUtilization", "Namespace": "AWS/EC2",
                 "ComparisonOperator": "GreaterThanThreshold", "Threshold": "80.5"}
                """), ctx);

        assertEquals("cpu-high", r.getPhysicalId(), "Ref is the alarm name");
        assertTrue(r.getAttributes().containsKey("Arn"), "aws-cloudwatch-alarm.json declares Arn read-only");

        ArgumentCaptor<MetricAlarm> alarm = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metrics).putMetricAlarm(alarm.capture(), eq(REGION), any(CloudWatchMetricsService.AlarmEvaluation.class));
        assertEquals("CPUUtilization", alarm.getValue().getMetricName());
        assertEquals("AWS/EC2", alarm.getValue().getNamespace());
        assertEquals(80.5, alarm.getValue().getThreshold());
    }

    @Test
    void aPercentileAlarmKeepsItsExtendedStatisticAndLowSampleRule() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "latency-p99", "MetricName": "Latency", "Namespace": "App",
                 "ExtendedStatistic": "p99", "EvaluateLowSampleCountPercentile": "ignore"}
                """);

        assertEquals("p99", alarm.getExtendedStatistic());
        assertNull(alarm.getStatistic());
        assertEquals("ignore", alarm.getEvaluateLowSampleCountPercentile());
    }

    @Test
    void anUnnamedAlarmGetsAGeneratedStackScopedName() {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props("{}"), ctx);

        assertTrue(r.getPhysicalId().startsWith("my-stack-Alarm-"), r.getPhysicalId());
    }

    @Test
    void periodAndEvaluationPeriodsFallBackToTheAwsDefaults() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "a"}
                """);

        assertEquals(60, alarm.getPeriod());
        assertEquals(1, alarm.getEvaluationPeriods());
        // A template that names no M leaves the alarm without one, so DescribeAlarms omits the
        // member the way AWS does. AlarmEvaluator still evaluates M out of N off EvaluationPeriods.
        assertNull(alarm.getDatapointsToAlarm());
    }

    @Test
    void datapointsToAlarmIsAbsentUntilTheTemplateNamesOne() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "a", "EvaluationPeriods": "5"}
                """);

        assertEquals(5, alarm.getEvaluationPeriods());
        assertNull(alarm.getDatapointsToAlarm());
    }

    @Test
    void datapointsToAlarmIsKeptWhenTheTemplateNamesOne() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "a", "EvaluationPeriods": "5", "DatapointsToAlarm": "2"}
                """);

        assertEquals(5, alarm.getEvaluationPeriods());
        assertEquals(2, alarm.getDatapointsToAlarm());
    }

    /** ActionsEnabled is true on AWS unless explicitly disabled, so an absent property means true. */
    @Test
    void actionsAreEnabledUnlessExplicitlyDisabled() {
        assertTrue(provisionAndCapture("""
                {"AlarmName": "a"}
                """).isActionsEnabled());

        setUp();
        assertFalse(provisionAndCapture("""
                {"AlarmName": "a", "ActionsEnabled": "false"}
                """).isActionsEnabled());
    }

    @Test
    void dimensionsAndAllThreeActionListsAreCarried() {
        MetricAlarm alarm = provisionAndCapture("""
                {
                  "AlarmName": "a",
                  "Dimensions": [{"Name": "InstanceId", "Value": "i-123"}],
                  "AlarmActions": ["arn:alarm"],
                  "OKActions": ["arn:ok"],
                  "InsufficientDataActions": ["arn:insufficient"]
                }
                """);

        assertEquals(1, alarm.getDimensions().size());
        assertEquals("InstanceId", alarm.getDimensions().get(0).name());
        assertEquals("i-123", alarm.getDimensions().get(0).value());
        assertEquals(List.of("arn:alarm"), alarm.getAlarmActions());
        assertEquals(List.of("arn:ok"), alarm.getOkActions());
        assertEquals(List.of("arn:insufficient"), alarm.getInsufficientDataActions());
    }

    @Test
    void anUnparseableThresholdIsIgnoredRatherThanFailingTheResource() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "a", "Threshold": "high"}
                """);

        assertEquals(0.0, alarm.getThreshold());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "60|60", "\"60\"|60", "\" 60 \"|60", "99999999999|99999999999",
            "\"99999999999999999999\"|99999999999999999999",
            "{\"Fn::If\": [\"C\", 60, {\"Ref\": \"AWS::NoValue\"}]}|NONE", "\"abc\"|FAIL", "60.0|FAIL", "\"\"|FAIL"})
    void evaluationIntervalIsReadAsAnIntegerOfAnySize(String literal, String expected) {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());
        JsonNode props = props("""
                {"AlarmName": "a", "MetricName": "Errors", "Namespace": "MyApp", "EvaluationInterval": %s}
                """.formatted(literal));

        if ("FAIL".equals(expected)) {
            AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));
            assertEquals("Value of property EvaluationInterval must be an integer.", refused.getMessage());
            verify(metrics, never()).putMetricAlarm(any(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
            return;
        }
        provisioner.provision(r, props, ctx);

        assertEquals("NONE".equals(expected) ? null : new BigInteger(expected), evaluation().interval());
    }

    private CloudWatchMetricsService.AlarmEvaluation evaluation() {
        ArgumentCaptor<CloudWatchMetricsService.AlarmEvaluation> evaluation =
                ArgumentCaptor.forClass(CloudWatchMetricsService.AlarmEvaluation.class);
        verify(metrics).putMetricAlarm(any(MetricAlarm.class), eq(REGION), evaluation.capture());
        return evaluation.getValue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[{\"Id\": \"m1\", \"Expression\": \"1 + 1\"}]|60|[Metrics]",
            "[{\"Id\": \"m1\", \"Expression\": \"1 + 1\"}]|NONE|[Metrics]",
            "[]|60|[Metrics]"})
    void theTemplatesMembersAndIntervalReachTheServiceAsSet(String metricsJson, String interval, String members) {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());
        JsonNode props = props("""
                {"AlarmName": "a", "Metrics": %s%s}
                """.formatted(metricsJson, "NONE".equals(interval) ? "" : ", \"EvaluationInterval\": " + interval));

        provisioner.provision(r, props, ctx);

        CloudWatchMetricsService.AlarmEvaluation evaluation = evaluation();
        assertEquals("NONE".equals(interval) ? null : new BigInteger(interval), evaluation.interval());
        assertEquals(members, evaluation.members().toString());
        assertNull(evaluation.promQl());
    }

    @Test
    void promQlCriteriaReachTheServiceWithOnlyTheMembersTheTemplateSets() {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props("""
                {"AlarmName": "a", "EvaluationInterval": 60, "EvaluationCriteria": {"PromQLCriteria":
                  {"Query": "up > 1", "PendingPeriod": 120, "RecoveryPeriod": "300"}}}
                """), ctx);

        CloudWatchMetricsService.AlarmEvaluation evaluation = evaluation();
        assertEquals(new CloudWatchMetricsService.PromQlCriteria("up > 1", BigInteger.valueOf(120),
                BigInteger.valueOf(300)), evaluation.promQl());
        assertEquals(BigInteger.valueOf(60), evaluation.interval());
        assertTrue(evaluation.members().isEmpty(), "the provisioner's own defaults are not the template's members");
    }

    @Test
    void deleteReachesTheService() {
        provisioner.delete("AWS::CloudWatch::Alarm", "cpu-high", REGION);
        verify(metrics).deleteAlarms(List.of("cpu-high"), REGION);
    }

    @Test
    void anUpdateRemovesOnlyTheTagKeysTheStackOwns() {
        StackResource r = alarm(Map.of(CloudWatchCfnProvisioner.TAG_KEYS_ATTR, "[\"team\",\"stage\"]"));

        provisioner.provision(r,
                props("{\"AlarmName\": \"cpu\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"data\"}]}"),
                updating(null));

        verify(metrics).untagResource(ARN, List.of("stage"), REGION);
        verify(metrics).tagResource(ARN, Map.of("team", "data"), REGION);
        assertEquals("[\"team\"]", r.getAttributes().get(CloudWatchCfnProvisioner.TAG_KEYS_ATTR));
    }

    /** A rollback starts from the attributes of before the update, whose record lacks the keys that update added. */
    @Test
    void aRollbackRemovesTheTagsTheFailedUpdateAdded() {
        StackResource r = alarm(Map.of(CloudWatchCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]"));

        provisioner.provision(r,
                props("{\"AlarmName\": \"cpu\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"core\"}]}"),
                updating("{\"Tags\": [{\"Key\": \"team\", \"Value\": \"data\"}, "
                        + "{\"Key\": \"added\", \"Value\": \"yes\"}]}"));

        verify(metrics).untagResource(ARN, List.of("added"), REGION);
        verify(metrics).tagResource(ARN, Map.of("team", "core"), REGION);
    }

    @Test
    void tagsThatDoNotResolveLeaveTheAlarmUntouched() {
        JsonNode props = props("{\"AlarmName\": \"cpu\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"data\"}]}");
        when(ctx.engine().resolveNode(props.get("Tags")))
                .thenThrow(new AwsException("ValidationError", "refused", 400));

        assertThrows(AwsException.class, () -> provisioner.provision(alarm(Map.of()), props, updating(null)));

        verify(metrics, never())
                .putMetricAlarm(any(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
    }

    private StackResource alarm(Map<String, String> attributes) {
        doAnswer(i -> {
            i.getArgument(0, MetricAlarm.class).setAlarmArn(ARN);
            return null;
        }).when(metrics).putMetricAlarm(any(), eq(REGION), any(CloudWatchMetricsService.AlarmEvaluation.class));
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setPhysicalId("cpu");
        r.setAttributes(new HashMap<>(attributes));
        return r;
    }

    private ProvisionContext updating(String priorProperties) {
        return new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "cpu", event -> {},
                priorProperties == null ? null : props(priorProperties));
    }
}
