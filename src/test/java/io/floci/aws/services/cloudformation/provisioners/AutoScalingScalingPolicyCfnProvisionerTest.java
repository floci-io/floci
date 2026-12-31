package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Auto Scaling policy CFN provisioner in isolation, against a mocked {@link AutoScalingService}. */
class AutoScalingScalingPolicyCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::AutoScaling::ScalingPolicy";
    private static final String ARN =
            "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:my-asg:my-stack-MyPolicy-abc";

    private final AutoScalingService autoScaling = mock(AutoScalingService.class);
    private final AutoScalingScalingPolicyCfnProvisioner provisioner =
            new AutoScalingScalingPolicyCfnProvisioner(autoScaling);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    private static StackResource resource(String priorPhysicalId, String priorPolicyName) {
        return resource(priorPhysicalId, priorPolicyName, priorPolicyName == null ? null : "my-asg");
    }

    private static StackResource resource(String priorPhysicalId, String priorPolicyName, String priorAsgName) {
        StackResource r = new StackResource();
        r.setLogicalId("MyPolicy");
        r.setResourceType(TYPE);
        r.setPhysicalId(priorPhysicalId);
        r.setAttributes(new HashMap<>());
        if (priorPolicyName != null) {
            r.getAttributes().put("PolicyName", priorPolicyName);
        }
        if (priorAsgName != null) {
            r.getAttributes().put("AutoScalingGroupName", priorAsgName);
        }
        return r;
    }

    private static ScalingPolicy policy(String asgName, String name) {
        ScalingPolicy policy = new ScalingPolicy();
        policy.setAutoScalingGroupName(asgName);
        policy.setPolicyName(name);
        policy.setPolicyArn(ARN);
        return policy;
    }

    private static final ScalingPolicy.Steps NO_STEPS = ScalingPolicy.Steps.NONE;

    @Test
    void createSendsTheStepsOfAStepPolicy() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "StepScaling")
                .put("AdjustmentType", "PercentChangeInCapacity")
                .put("MinAdjustmentMagnitude", 2)
                .put("MetricAggregationType", "Maximum");
        props.putArray("StepAdjustments")
                .add(mapper.createObjectNode().put("MetricIntervalLowerBound", 0)
                        .put("MetricIntervalUpperBound", 10.5).put("ScalingAdjustment", 25))
                .add(mapper.createObjectNode().put("MetricIntervalLowerBound", 10.5).put("ScalingAdjustment", 50));

        provisioner.provision(resource(null, null), props, ctx());

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("StepScaling"),
                eq("PercentChangeInCapacity"), isNull(), isNull(), isNull(), isNull(),
                eq(new ScalingPolicy.Steps(List.of(new ScalingPolicy.StepAdjustment(0.0, 10.5, 25),
                        new ScalingPolicy.StepAdjustment(10.5, null, 50)), 2, "Maximum", null)), isNull());
    }

    @Test
    void createSendsThePredictiveConfiguration() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "PredictiveScaling");
        props.putObject("PredictiveScalingConfiguration").put("Mode", "ForecastOnly").putArray("MetricSpecifications")
                .addObject().put("TargetValue", "40").putObject("PredefinedMetricPairSpecification")
                .put("PredefinedMetricType", "ASGCPUUtilization");

        provisioner.provision(resource(null, null), props, ctx());

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("PredictiveScaling"), isNull(),
                isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), eq(new PredictiveScalingConfiguration(
                        List.of(new PredictiveScalingConfiguration.MetricSpecification(40.0,
                                new PredictiveScalingConfiguration.PredefinedMetric("ASGCPUUtilization", null),
                                null, null, null, null, null)), "ForecastOnly", null, null, null)));
    }

    @Test
    void createSendsThePropertiesAndRecordsArnAndName() {
        when(autoScaling.putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("SimpleScaling"),
                eq("ChangeInCapacity"), eq(1), eq(60), eq(120), isNull(), eq(NO_STEPS), isNull()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "SimpleScaling")
                .put("AdjustmentType", "ChangeInCapacity")
                .put("ScalingAdjustment", 1)
                .put("Cooldown", 60)
                .put("EstimatedInstanceWarmup", 120);
        StackResource r = resource(null, null);

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), name.capture(), eq("SimpleScaling"),
                eq("ChangeInCapacity"), eq(1), eq(60), eq(120), isNull(), eq(NO_STEPS), isNull());
        assertTrue(name.getValue().startsWith("my-stack-MyPolicy-"), name.getValue());
        assertEquals(ARN, r.getPhysicalId());
        assertEquals(ARN, r.getAttributes().get("Arn"));
        assertEquals(name.getValue(), r.getAttributes().get("PolicyName"));
        assertEquals("my-asg", r.getAttributes().get("AutoScalingGroupName"));
    }

    @Test
    void omittedAdjustmentAndCooldownDefaultLikeTheQueryApi() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));

        provisioner.provision(resource(null, null), mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx());

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), isNull(), isNull(),
                isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), isNull());
    }

    @Test
    void targetTrackingConfigurationIsParsed() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "TargetTrackingScaling");
        ObjectNode tracking = props.putObject("TargetTrackingConfiguration").put("TargetValue", 50.0);
        tracking.putObject("PredefinedMetricSpecification").put("PredefinedMetricType", "ASGAverageCPUUtilization");

        provisioner.provision(resource(null, null), props, ctx());

        ArgumentCaptor<ScalingPolicy.TargetTrackingConfiguration> captor =
                ArgumentCaptor.forClass(ScalingPolicy.TargetTrackingConfiguration.class);
        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("TargetTrackingScaling"),
                isNull(), isNull(), isNull(), isNull(), captor.capture(), eq(NO_STEPS), isNull());
        assertEquals(50.0, captor.getValue().getTargetValue());
        assertEquals("ASGAverageCPUUtilization",
                captor.getValue().getPredefinedMetricSpecification().getPredefinedMetricType());
    }

    @Test
    void updateReusesTheRecordedNameOnTheSameGroup() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));
        StackResource r = resource(ARN, "my-stack-MyPolicy-abc");
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg").put("Cooldown", 120);

        provisioner.provision(r, props, ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), isNull(), eq(120), isNull(), isNull(), eq(NO_STEPS), isNull());
        // Identity comes from the recorded group, so no lookup is needed at all.
        verify(autoScaling, never()).describePolicies(any(), any(), anyList());
        assertEquals(ARN, r.getPhysicalId());
        assertEquals("my-stack-MyPolicy-abc", r.getAttributes().get("PolicyName"));
    }

    @Test
    void aMoveOntoAGroupThatAlreadyHasThatNameDoesNotOverwriteIt() {
        // The destination group's own policy shares the name. Reading it as this resource would
        // rewrite somebody else's policy and orphan the original.
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(ARN, "my-stack-MyPolicy-abc", "my-asg"),
                mapper.createObjectNode().put("AutoScalingGroupName", "other-asg"), ctx(ARN)));

        assertTrue(e.getMessage().contains("AutoScalingGroupName"), e.getMessage());
        verify(autoScaling, never()).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
    }

    @Test
    void anUpdateOfAResourceProvisionedBeforeTheGroupWasRecordedStillWorks() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc", null),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), isNull());
    }

    @Test
    void updateOfAPolicyGoneFromTheGroupRecreatesItUnderTheSameName() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), isNull());
    }

    @Test
    void movingThePolicyToAnotherGroupIsRefusedAsReplacementWorthy() {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(ARN, "my-stack-MyPolicy-abc", "old-asg"),
                mapper.createObjectNode().put("AutoScalingGroupName", "new-asg"), ctx(ARN)));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("AutoScalingGroupName"), e.getMessage());
        verify(autoScaling, never()).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
    }

    @Test
    void deleteDelegatesByArn() {
        provisioner.delete(TYPE, ARN, REGION);
        verify(autoScaling).deletePolicy(REGION, null, ARN);
    }

    @Test
    void deleteWithoutAPhysicalIdTouchesNothing() {
        provisioner.delete(TYPE, null, REGION);
        verify(autoScaling, never()).deletePolicy(any(), any(), any());
    }
}
