package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.Activity;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.autoscaling.model.Instance;
import software.amazon.awssdk.services.autoscaling.model.LifecycleState;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SetInstanceHealth through the AWS SDK, on a group of one member with a grace period of an hour. The background
 * reconciler may run at any point, so a member that must stay is always held by the grace period or a suspension.
 */
@QuarkusTest
class AutoScalingSetInstanceHealthIntegrationTest {

    private static final String ACCOUNT = "434343434343";

    @Inject
    AutoScalingReconciler reconciler;

    private final String name = "set-health-" + UUID.randomUUID();
    private AutoScalingClient autoScaling;
    private Ec2Client ec2;

    @BeforeEach
    void createGroup() {
        autoScaling = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        autoScaling.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                .imageId("ami-amazonlinux2023").instanceType("t3.micro"));
        autoScaling.createAutoScalingGroup(request -> request.autoScalingGroupName(name)
                .launchConfigurationName(name).minSize(1).maxSize(1).desiredCapacity(1)
                .healthCheckGracePeriod(3600).availabilityZones("us-east-1a"));
    }

    @AfterEach
    void deleteGroup() {
        try (AutoScalingClient closing = autoScaling; Ec2Client closingEc2 = ec2) {
            try {
                closing.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
            } finally {
                closing.deleteLaunchConfiguration(request -> request.launchConfigurationName(name));
            }
        }
    }

    @Test
    void anUnhealthyInstanceIsReplacedDespiteItsScaleInProtection() {
        String original = memberInService();
        autoScaling.setInstanceProtection(request -> request.autoScalingGroupName(name).instanceIds(original)
                .protectedFromScaleIn(true));

        autoScaling.setInstanceHealth(request -> request.instanceId(original).healthStatus("Unhealthy")
                .shouldRespectGracePeriod(false));

        assertNotEquals(original, memberInService());
        assertEquals(InstanceStateName.TERMINATED, ec2.describeInstances(request -> request.instanceIds(original))
                .reservations().getFirst().instances().getFirst().state().name());
        List<Activity> terminations = autoScaling.describeScalingActivities(request ->
                        request.autoScalingGroupName(name)).activities().stream()
                .filter(activity -> activity.description().equals("Terminating EC2 instance: " + original)).toList();
        assertEquals(1, terminations.size());
        assertTrue(terminations.getFirst().cause().endsWith(
                " an instance was taken out of service in response to a user health-check."),
                terminations.getFirst().cause());
    }

    @Test
    void theGracePeriodAppliesUnlessTheCallSaysOtherwise() {
        String original = memberInService();

        autoScaling.setInstanceHealth(request -> request.instanceId(original).healthStatus("Unhealthy"));
        assertEquals("Healthy", group().instances().getFirst().healthStatus());
        assertEquals(original, memberInService());

        autoScaling.suspendProcesses(request -> request.autoScalingGroupName(name)
                .scalingProcesses("ReplaceUnhealthy"));
        autoScaling.setInstanceHealth(request -> request.instanceId(original).healthStatus("Unhealthy")
                .shouldRespectGracePeriod(false));
        assertEquals(original, memberInService());
        assertEquals("Unhealthy", group().instances().getFirst().healthStatus());

        autoScaling.setInstanceHealth(request -> request.instanceId(original).healthStatus("Healthy"));
        autoScaling.resumeProcesses(request -> request.autoScalingGroupName(name)
                .scalingProcesses("ReplaceUnhealthy"));
        assertEquals(original, memberInService());
        assertEquals("Healthy", group().instances().getFirst().healthStatus());
    }

    /** Runs the two passes that replace or launch the group's member and put it in service, and returns its ID. */
    private String memberInService() {
        reconciler.reconcileAll();
        reconciler.reconcileAll();
        List<Instance> members = group().instances();
        assertEquals(1, members.size());
        assertEquals(LifecycleState.IN_SERVICE, members.getFirst().lifecycleState());
        return members.getFirst().instanceId();
    }

    private AutoScalingGroup group() {
        return autoScaling.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name))
                .autoScalingGroups().getFirst();
    }
}
