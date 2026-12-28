package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.CAUSE_TIME;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.GROUP;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.IN_SERVICE;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.REGION;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.STANDBY;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.member;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.ordinaryGroup;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.reportRunningExcept;
import static io.floci.aws.services.autoscaling.TargetMatchers.onlyTarget;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What SetInstanceHealth does to a member: when the mark is recorded, and when the group acts on it. */
class AutoScalingSetInstanceHealthTest {

    private static final int GRACE_PERIOD = 3600;

    private final ElbV2Service targets = mock(ElbV2Service.class);
    private final AutoScalingService service =
            AutoScalingGroupFixtures.service(targets, mock(ElbClassicService.class));
    private final Ec2Service ec2 = service.ec2Service;
    private final AutoScalingReconciler reconciler = AutoScalingReconcilers.create(service, ec2, targets);
    private final AutoScalingGroup group = ordinaryGroup(service);

    @BeforeEach
    void runTheMembers() {
        group.setDesiredCapacity(1);
        reportRunningExcept(ec2, Set.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AZRebalance", "HealthCheck", "Launch"})
    void aProtectedMemberMarkedUnhealthyIsTerminatedWhileAnUnrelatedProcessIsSuspended(String process) {
        group.setTargetGroupARNs(new ArrayList<>(List.of("tg-web")));
        service.setInstanceProtection(REGION, GROUP, List.of(IN_SERVICE), true);
        service.suspendProcesses(REGION, GROUP, List.of(process));

        service.setInstanceHealth(REGION, IN_SERVICE, "Unhealthy", true);
        reconciler.reconcile(group);

        verify(ec2).terminateInstances(REGION, List.of(IN_SERVICE));
        verify(targets).deregisterTargets(eq(REGION), eq("tg-web"), onlyTarget(IN_SERVICE));
        assertEquals(List.of(STANDBY), memberIds());
        assertEquals(1, group.getDesiredCapacity());
        List<ScalingActivity> activities = service.describeScalingActivities(REGION, GROUP);
        assertEquals(1, activities.size());
        assertEquals("Terminating EC2 instance: " + IN_SERVICE, activities.getFirst().getDescription());
        assertEquals("Successful", activities.getFirst().getStatusCode());
        assertTrue(activities.getFirst().getCause().matches(CAUSE_TIME
                + "an instance was taken out of service in response to a user health-check\\."), activities.getFirst().getCause());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ReplaceUnhealthy", "Terminate"})
    void suspendingReplacementKeepsTheMarkedMemberUntilItIsResumed(String process) {
        service.suspendProcesses(REGION, GROUP, List.of(process));
        service.setInstanceHealth(REGION, IN_SERVICE, "Unhealthy", true);

        reconciler.reconcile(group);

        assertEquals(List.of(IN_SERVICE, STANDBY), memberIds());
        assertEquals("Unhealthy", health(IN_SERVICE));
        verify(ec2, never()).terminateInstances(anyString(), anyList());

        service.resumeProcesses(REGION, GROUP, List.of(process));
        reconciler.reconcile(group);

        assertEquals(List.of(STANDBY), memberIds());
        verify(ec2).terminateInstances(REGION, List.of(IN_SERVICE));
    }

    @Test
    void aMemberMarkedHealthyAgainBeforeItsReplacementStays() {
        service.setInstanceHealth(REGION, IN_SERVICE, "Unhealthy", true);
        service.setInstanceHealth(REGION, IN_SERVICE, "Healthy", true);

        reconciler.reconcile(group);

        assertEquals(List.of(IN_SERVICE, STANDBY), memberIds());
        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    @Test
    void aMarkInStandbyIsKeptWhateverTheGracePeriodAndTheMemberIsLeftAlone() {
        group.setHealthCheckGracePeriod(GRACE_PERIOD);
        group.getInstances().get(1).setInServiceSince(Instant.now());

        service.setInstanceHealth(REGION, STANDBY, "Unhealthy", true);

        reconciler.reconcile(group);

        assertEquals(List.of(IN_SERVICE, STANDBY), memberIds());
        assertEquals("Unhealthy", health(STANDBY));
        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    @Test
    void aRefusedTerminationKeepsTheMemberForTheNextPass() {
        when(ec2.terminateInstances(REGION, List.of(IN_SERVICE)))
                .thenThrow(new AwsException("RequestLimitExceeded", "Request limit exceeded.", 503))
                .thenReturn(List.of());
        service.setInstanceHealth(REGION, IN_SERVICE, "Unhealthy", true);

        reconciler.reconcile(group);
        assertEquals(List.of(IN_SERVICE, STANDBY), memberIds());
        assertEquals(List.of(), service.describeScalingActivities(REGION, GROUP));

        reconciler.reconcile(group);
        assertEquals(List.of(STANDBY), memberIds());
        verify(ec2, times(2)).terminateInstances(REGION, List.of(IN_SERVICE));
    }

    @Test
    void theGracePeriodStartsWhenALaunchedMemberEntersService() {
        group.setHealthCheckGracePeriod(GRACE_PERIOD);
        AsgInstance launched = member("i-launched", "Pending");
        group.getInstances().add(launched);
        group.setDesiredCapacity(2);

        reconciler.reconcile(group);
        assertEquals("InService", launched.getLifecycleState());
        service.setInstanceHealth(REGION, "i-launched", "Unhealthy", true);
        assertEquals("Healthy", health("i-launched"));

        launched.setInServiceSince(Instant.now().minusSeconds(2 * GRACE_PERIOD));
        service.setInstanceHealth(REGION, "i-launched", "Unhealthy", true);
        assertEquals("Unhealthy", health("i-launched"));
    }

    @Test
    void anAttachedMemberHasAGracePeriodThatACallCanIgnore() {
        group.setHealthCheckGracePeriod(GRACE_PERIOD);
        service.attachInstances(REGION, GROUP, List.of("i-attached"));

        service.setInstanceHealth(REGION, "i-attached", "Unhealthy", true);
        assertEquals("Healthy", health("i-attached"));

        service.setInstanceHealth(REGION, "i-attached", "Unhealthy", false);
        assertEquals("Unhealthy", health("i-attached"));
    }

    @Test
    void aMemberStoredWithoutItsTimeInServiceIsPastTheGracePeriod() {
        group.setHealthCheckGracePeriod(GRACE_PERIOD);

        service.setInstanceHealth(REGION, IN_SERVICE, "Unhealthy", true);

        assertEquals("Unhealthy", health(IN_SERVICE));
    }

    private List<String> memberIds() {
        return group.getInstances().stream().map(AsgInstance::getInstanceId).toList();
    }

    private String health(String instanceId) {
        return service.describeAutoScalingInstances(REGION, List.of(instanceId)).getFirst().instance()
                .getHealthStatus();
    }
}
