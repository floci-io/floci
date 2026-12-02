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
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::CloudWatch::Alarm}. */
class CloudWatchCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";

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
        verify(metrics).putMetricAlarm(alarm.capture(), eq(REGION), isNull());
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
        verify(metrics).putMetricAlarm(alarm.capture(), eq(REGION), isNull());
        assertEquals("CPUUtilization", alarm.getValue().getMetricName());
        assertEquals("AWS/EC2", alarm.getValue().getNamespace());
        assertEquals(80.5, alarm.getValue().getThreshold());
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
            verify(metrics, never()).putMetricAlarm(any(), anyString(), any());
            return;
        }
        provisioner.provision(r, props, ctx);

        verify(metrics).putMetricAlarm(any(MetricAlarm.class), eq(REGION),
                "NONE".equals(expected) ? isNull() : eq(new BigInteger(expected)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[{\"Id\": \"m1\", \"Expression\": \"1 + 1\"}]|60|REFUSED",
            "[{\"Id\": \"m1\", \"Expression\": \"1 + 1\"}]|NONE|STORED",
            "[]|60|STORED"})
    void anIntervalWithMetricsInTheTemplateIsRefusedOnCreateAndUpdate(String metricsJson, String interval,
            String expected) {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());
        JsonNode props = props("""
                {"AlarmName": "a", "Metrics": %s%s}
                """.formatted(metricsJson, "NONE".equals(interval) ? "" : ", \"EvaluationInterval\": " + interval));

        if ("REFUSED".equals(expected)) {
            for (ProvisionContext context : List.of(ctx, ctx.withPriorPhysicalId("a"))) {
                AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props, context));
                assertEquals("InvalidParameterCombination", refused.getErrorCode());
                assertEquals("EvaluationInterval cannot be specified for alarms configured with MetricName or "
                        + "Metrics.", refused.getMessage());
            }
            verify(metrics, never()).putMetricAlarm(any(), anyString(), any());
            return;
        }
        provisioner.provision(r, props, ctx);

        verify(metrics).putMetricAlarm(any(MetricAlarm.class), eq(REGION),
                "NONE".equals(interval) ? isNull() : eq(new BigInteger(interval)));
    }

    @Test
    void deleteReachesTheService() {
        provisioner.delete("AWS::CloudWatch::Alarm", "cpu-high", REGION);
        verify(metrics).deleteAlarms(List.of("cpu-high"), REGION);
    }
}
