package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.StepAdjustment;
import io.floci.aws.services.applicationautoscaling.model.StepScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.testing.TestTime;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScalingPolicyAlarmActionHandlerTest {

    private static final String REGION = "us-east-1";
    private static final String RESOURCE_ID = "service/my-cluster/my-service";
    private static final String POLICY_ARN =
            "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:x:resource/ecs/y:policyName/z";
    /** What a policy that names no cooldown of its own waits between two scaling actions on ECS. */
    private static final Duration DEFAULT_COOLDOWN = Duration.ofSeconds(300);

    private final TestTime time = TestTime.create();

    private final ApplicationAutoScalingService service = mock(ApplicationAutoScalingService.class);
    private final CapacityAdjuster adjuster = mock(CapacityAdjuster.class);
    @SuppressWarnings("unchecked")
    private final Instance<CapacityAdjuster> adjusters = mock(Instance.class);
    private ScalingPolicyAlarmActionHandler handler;

    @BeforeEach
    void setUp() {
        when(service.targetLock(anyString(), anyString(), anyString(), anyString())).thenReturn(new Object());
        when(adjusters.iterator()).thenAnswer(inv -> List.of(adjuster).iterator());
        when(adjuster.supports("ecs:service:DesiredCount")).thenReturn(true);
        when(adjuster.setCapacityForPolicy(anyString(), anyInt(), anyInt(), anyString())).thenCallRealMethod();
        handler = new ScalingPolicyAlarmActionHandler(service, adjusters, time.clock());
    }

    private static ScalingPolicy targetTrackingPolicy(double targetValue, Boolean disableScaleIn) {
        ScalingPolicy policy = new ScalingPolicy();
        policy.setPolicyName("cpu-target-tracking");
        policy.setPolicyArn(POLICY_ARN);
        policy.setPolicyType("TargetTrackingScaling");
        policy.setServiceNamespace("ecs");
        policy.setResourceId(RESOURCE_ID);
        policy.setScalableDimension("ecs:service:DesiredCount");
        TargetTrackingConfiguration config = new TargetTrackingConfiguration();
        config.setTargetValue(targetValue);
        config.setDisableScaleIn(disableScaleIn);
        policy.setTargetTrackingConfiguration(config);
        return policy;
    }

    private static ScalableTarget target(int min, int max) {
        ScalableTarget target = new ScalableTarget();
        target.setServiceNamespace("ecs");
        target.setResourceId(RESOURCE_ID);
        target.setScalableDimension("ecs:service:DesiredCount");
        target.setMinCapacity(min);
        target.setMaxCapacity(max);
        return target;
    }

    private static MetricAlarm alarm(String comparisonOperator, double threshold) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("TargetTracking-svc-AlarmHigh-abc");
        alarm.setComparisonOperator(comparisonOperator);
        alarm.setThreshold(threshold);
        return alarm;
    }

    private static ScalingPolicy stepPolicy(String adjustmentType, StepAdjustment... steps) {
        ScalingPolicy policy = new ScalingPolicy();
        policy.setPolicyName("step-policy");
        policy.setPolicyArn(POLICY_ARN);
        policy.setPolicyType("StepScaling");
        policy.setServiceNamespace("ecs");
        policy.setResourceId(RESOURCE_ID);
        policy.setScalableDimension("ecs:service:DesiredCount");
        StepScalingConfiguration config = new StepScalingConfiguration();
        config.setAdjustmentType(adjustmentType);
        config.setStepAdjustments(List.of(steps));
        policy.setStepScalingConfiguration(config);
        return policy;
    }

    private static StepAdjustment step(Double lower, Double upper, int adjustment) {
        StepAdjustment step = new StepAdjustment();
        step.setMetricIntervalLowerBound(lower);
        step.setMetricIntervalUpperBound(upper);
        step.setScalingAdjustment(adjustment);
        return step;
    }

    private void stub(ScalingPolicy policy, ScalableTarget target, int currentCapacity) {
        when(service.findPolicyByArn(POLICY_ARN, REGION)).thenReturn(Optional.of(policy));
        when(service.findTarget(REGION, "ecs", RESOURCE_ID, "ecs:service:DesiredCount"))
                .thenReturn(Optional.of(target));
        when(adjuster.getCurrentCapacity(RESOURCE_ID, REGION)).thenReturn(currentCapacity);
    }

    @Test
    void scalesOutProportionallyToTargetRatio() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        stub(policy, target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 7, REGION);
        assertTrue(policy.getLastScaleOutTime() > 0);
        verify(service).savePolicy(policy, REGION);
        verify(service).recordScalingActivity(eq(policy), anyString(), anyString(), eq(REGION));
    }

    /**
     * An activity the resource's own service holds back changes nothing, as one the policy's own cooldown defers: no
     * cooldown starts and none is recorded, so a later tick tries it again. The service is given the policy's cooldown.
     */
    @Test
    void anActivityTheResourcesOwnServiceHoldsBackChangesNothingAndIsTriedAgain() {
        ScalingPolicy policy = stepPolicy("ChangeInCapacity", step(0.0, null, 2));
        policy.getStepScalingConfiguration().setCooldown(60);
        stub(policy, target(1, 10), 4);
        doReturn(false).when(adjuster).setCapacityForPolicy(RESOURCE_ID, 6, 60, REGION);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        assertEquals(0.0, policy.getLastScaleOutTime());
        verify(service, never()).savePolicy(policy, REGION);
        verify(service, never()).recordScalingActivity(eq(policy), anyString(), anyString(), eq(REGION));

        doReturn(true).when(adjuster).setCapacityForPolicy(RESOURCE_ID, 6, 60, REGION);
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        assertTrue(policy.getLastScaleOutTime() > 0);
        verify(service).savePolicy(policy, REGION);
        verify(service).recordScalingActivity(eq(policy), anyString(), anyString(), eq(REGION));
    }

    @Test
    void clampsToMaxCapacity() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        stub(policy, target(1, 5), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 5, REGION);
    }

    @Test
    void disableScaleInSuppressesScaleInAction() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, true);
        stub(policy, target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 10.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void disableScaleInChecksTheComputedResultNotTheAlarmDirection() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, true);
        stub(policy, target(1, 20), 10);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 30.0), 40.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void disableScaleInSuppressesADecreaseCausedByMaxCapacityClamp() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, true);
        stub(policy, target(1, 10), 15);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void suspendedScaleOutDirectionSkipsAction() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        ScalableTarget target = target(1, 10);
        target.getSuspendedState().setDynamicScalingOutSuspended(true);
        stub(policy, target, 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void cooldownSuppressesRepeatedScaleIn() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        policy.getTargetTrackingConfiguration().setScaleInCooldown(300);
        policy.setLastScaleInTime(time.now().getEpochSecond());
        stub(policy, target(1, 10), 8);

        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 20.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void interveningScaleInDoesNotCorruptTheScaleOutCooldownReference() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        policy.getTargetTrackingConfiguration().setScaleOutCooldown(300);
        policy.setLastScaleOutCapacity(10);
        policy.setLastAppliedCapacity(6);
        policy.setLastScaleOutTime(time.now().getEpochSecond());
        stub(policy, target(1, 20), 6);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 60.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void continuesScalingOutAcrossCallsAsCapacityConvergesTowardTheCeiling() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        stub(policy, target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 7, REGION);

        when(adjuster.getCurrentCapacity(RESOURCE_ID, REGION)).thenReturn(7);
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 10, REGION);

        when(adjuster.getCurrentCapacity(RESOURCE_ID, REGION)).thenReturn(10);
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);
        verify(adjuster, times(2)).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void firesAgainWhenTheMetricValueChanges() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        stub(policy, target(1, 20), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 7, REGION);

        when(adjuster.getCurrentCapacity(RESOURCE_ID, REGION)).thenReturn(7);
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 95.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 14, REGION);
    }

    @Test
    void deferredScaleInStillFiresLaterOnceCooldownClears() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        policy.getTargetTrackingConfiguration().setScaleInCooldown(300);
        policy.setLastScaleInTime(time.now().getEpochSecond());
        stub(policy, target(1, 10), 8);

        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 20.0, REGION);
        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());

        time.advance(Duration.ofSeconds(300));
        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 20.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 4, REGION);
    }

    @Test
    void aScaleInWaitsOutTheWholeCooldownTheLastOneStarted() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        policy.getTargetTrackingConfiguration().setScaleInCooldown(300);
        stub(policy, target(1, 10), 8);
        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 20.0, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 4, REGION);
        assertEquals(time.now().getEpochSecond(), policy.getLastScaleInTime());
        when(adjuster.getCurrentCapacity(RESOURCE_ID, REGION)).thenReturn(4);

        time.advance(Duration.ofSeconds(299));
        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 20.0, REGION);
        verify(adjuster, times(1)).setCapacity(anyString(), anyInt(), anyString());

        time.advance(Duration.ofSeconds(1));
        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 20.0, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 2, REGION);
        assertEquals(time.now().getEpochSecond(), policy.getLastScaleInTime());
    }

    @Test
    void aPolicyNamingNoCooldownWaitsTheDefaultOneBetweenScaleIns() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        policy.setLastScaleInTime(time.now().getEpochSecond());
        stub(policy, target(1, 10), 8);

        time.advance(DEFAULT_COOLDOWN.minusSeconds(1));
        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 20.0, REGION);
        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());

        time.advance(Duration.ofSeconds(1));
        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 20.0, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 4, REGION);
    }

    @Test
    void aScaleOutNoLargerThanTheLastWaitsOutTheWholeScaleOutCooldown() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        policy.getTargetTrackingConfiguration().setScaleOutCooldown(300);
        policy.setLastScaleOutCapacity(10);
        policy.setLastAppliedCapacity(6);
        policy.setLastScaleOutTime(time.now().getEpochSecond());
        stub(policy, target(1, 20), 6);

        time.advance(Duration.ofSeconds(299));
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 60.0, REGION);
        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());

        time.advance(Duration.ofSeconds(1));
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 60.0, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 8, REGION);
        assertEquals(time.now().getEpochSecond(), policy.getLastScaleOutTime());
    }

    @Test
    void noAdjusterRegisteredForDimensionIsNoOp() {
        when(adjuster.supports("ecs:service:DesiredCount")).thenReturn(false);
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        stub(policy, target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void stepScalingExactCapacityAppliesMatchingStepDirectly() {
        stub(stepPolicy("ExactCapacity", step(0.0, null, 9)), target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 9, REGION);
    }

    /**
     * Below the threshold a step holds its upper bound and not its lower one, so an alarm at or below 0 whose step
     * reaches 0 scales right at it, and a value on the boundary between two steps below takes the lower step.
     */
    @Test
    void belowTheThresholdAStepHoldsItsUpperBoundAndNotItsLowerOne() {
        stub(stepPolicy("ChangeInCapacity", step(null, 0.0, -1)), target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("LessThanOrEqualToThreshold", 0.0), 0.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 3, REGION);

        stub(stepPolicy("ChangeInCapacity", step(-10.0, 0.0, -1), step(null, -10.0, -2)), target(1, 10), 8);

        handler.handle(POLICY_ARN, alarm("LessThanThreshold", 50.0), 40.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 6, REGION);
    }

    /** Above the threshold, and right at it for an alarm breaching above, a step holds its lower bound instead. */
    @Test
    void aboveTheThresholdAStepHoldsItsLowerBoundAndNotItsUpperOne() {
        stub(stepPolicy("ChangeInCapacity", step(0.0, 10.0, 1), step(10.0, null, 3)), target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanOrEqualToThreshold", 50.0), 60.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 7, REGION);

        stub(stepPolicy("ChangeInCapacity", step(0.0, 10.0, 1), step(10.0, null, 3)), target(1, 10), 2);

        handler.handle(POLICY_ARN, alarm("GreaterThanOrEqualToThreshold", 50.0), 50.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 3, REGION);
    }

    /**
     * While a step policy's scale-out cooldown lasts, what its scale-out added counts toward its next step: the same
     * step again adds nothing and a larger one only the difference, as AWS's example adds 2 and then 1 for a step of
     * 3; once the cooldown is over the step counts from the capacity as it is.
     */
    @Test
    void aStepScaleOutDuringItsCooldownCountsWhatTheLastOneAdded() {
        ScalingPolicy policy = stepPolicy("ChangeInCapacity", step(0.0, 10.0, 2), step(10.0, null, 3));
        policy.getStepScalingConfiguration().setCooldown(300);
        stub(policy, target(1, 20), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 55.0, REGION);
        when(adjuster.getCurrentCapacity(RESOURCE_ID, REGION)).thenReturn(6);
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 55.0, REGION);
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 65.0, REGION);
        when(adjuster.getCurrentCapacity(RESOURCE_ID, REGION)).thenReturn(7);
        time.advance(Duration.ofSeconds(300));
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 55.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 6, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 7, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 9, REGION);
        verify(adjuster, times(3)).setCapacity(anyString(), anyInt(), anyString());
    }

    /** A percentage of the capacity rounds as AWS's examples do: toward zero, but a change below one is one. */
    @Test
    void aPercentChangeRoundsTowardZeroButNeverToNothing() {
        assertEquals(12, ScalingPolicyAlarmActionHandler.percentOf(127, 10));
        assertEquals(1, ScalingPolicyAlarmActionHandler.percentOf(67, 1));
        assertEquals(-1, ScalingPolicyAlarmActionHandler.percentOf(58, -1));
        assertEquals(-6, ScalingPolicyAlarmActionHandler.percentOf(667, -1));
        assertEquals(0, ScalingPolicyAlarmActionHandler.percentOf(0, 50));

        stub(stepPolicy("PercentChangeInCapacity", step(0.0, null, 10)), target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 5, REGION);
    }

    @Test
    void suspensionChecksTheComputedDirectionNotTheAlarmDirection() {
        ScalableTarget target = target(1, 10);
        target.getSuspendedState().setDynamicScalingInSuspended(true);
        stub(stepPolicy("ChangeInCapacity", step(0.0, null, -2)), target, 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }

    @Test
    void nanMetricValueNudgesCapacityByOneInTheAlarmsDirection() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        stub(policy, target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), Double.NaN, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 5, REGION);
    }

    @Test
    void nanMetricValueForStepScalingResolvesTheZeroDeltaStep() {
        stub(stepPolicy("ChangeInCapacity", step(0.0, null, 3)), target(1, 10), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), Double.NaN, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 7, REGION);
    }

    @Test
    void reconciliationContinuesWhenCapacityDriftsHigherExternally() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        stub(policy, target(1, 30), 4);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);
        verify(adjuster).setCapacity(RESOURCE_ID, 7, REGION);

        when(adjuster.getCurrentCapacity(RESOURCE_ID, REGION)).thenReturn(9);
        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 15, REGION);
    }

    @Test
    void reconciliationBypassesCooldownWhenCapacityDriftsLowerExternally() {
        ScalingPolicy policy = targetTrackingPolicy(50.0, null);
        policy.getTargetTrackingConfiguration().setScaleOutCooldown(300);
        policy.setLastAppliedCapacity(10);
        policy.setLastScaleOutTime(time.now().getEpochSecond());
        stub(policy, target(1, 20), 3);

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster).setCapacity(RESOURCE_ID, 5, REGION);
    }

    @Test
    void unknownPolicyArnIsNoOp() {
        when(service.findPolicyByArn(POLICY_ARN, REGION)).thenReturn(Optional.empty());

        handler.handle(POLICY_ARN, alarm("GreaterThanThreshold", 50.0), 80.0, REGION);

        verify(adjuster, never()).setCapacity(anyString(), anyInt(), anyString());
    }
}
