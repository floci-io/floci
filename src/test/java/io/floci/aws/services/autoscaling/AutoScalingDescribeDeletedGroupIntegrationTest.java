package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.autoscaling.model.WarmPoolState;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** A group deleted after DescribeAutoScalingGroups read its page, and before the response is written. */
@QuarkusTest
class AutoScalingDescribeDeletedGroupIntegrationTest {

    // A dedicated account keeps these groups out of every other test's unfiltered describe.
    private static final String ACCOUNT = "606060606061";
    private static final String LAUNCH_CONFIGURATION = "describe-deleted-lc";
    private static final String DELETED = "describe-deleted-a";
    private static final String KEPT = "describe-deleted-b";

    @InjectSpy
    AutoScalingService service;

    private AutoScalingClient client;

    @BeforeEach
    void createClient() {
        client = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void listingSucceedsWhenAGroupIsDeletedWhileItIsWritten() {
        client.createLaunchConfiguration(r -> r.launchConfigurationName(LAUNCH_CONFIGURATION)
                .imageId("ami-12345678").instanceType("t3.micro"));
        try {
            createGroup(DELETED);
            createGroup(KEPT);
            client.putWarmPool(r -> r.autoScalingGroupName(KEPT).minSize(2).poolState(WarmPoolState.STOPPED));
            doAnswer(invocation -> {
                Object page = invocation.callRealMethod();
                client.deleteAutoScalingGroup(r -> r.autoScalingGroupName(DELETED));
                return page;
            }).doCallRealMethod().when(service).describeAutoScalingGroups(any(), any(), any(), any(), any());

            List<AutoScalingGroup> listed = client.describeAutoScalingGroups().autoScalingGroups();

            assertEquals(List.of(DELETED, KEPT), names(listed));
            assertNull(listed.getFirst().warmPoolConfiguration());
            assertEquals(2, listed.getLast().warmPoolConfiguration().minSize());
            assertEquals(List.of(KEPT), names(client.describeAutoScalingGroups().autoScalingGroups()));
        } finally {
            for (AutoScalingGroup left : client.describeAutoScalingGroups().autoScalingGroups()) {
                client.deleteAutoScalingGroup(r -> r.autoScalingGroupName(left.autoScalingGroupName()));
            }
            client.deleteLaunchConfiguration(r -> r.launchConfigurationName(LAUNCH_CONFIGURATION));
        }
    }

    @Test
    void describeWarmPoolRejectsAGroupThatDoesNotExist() {
        AutoScalingException error = assertThrows(AutoScalingException.class,
                () -> client.describeWarmPool(r -> r.autoScalingGroupName("describe-deleted-missing")));

        assertEquals(400, error.statusCode());
        assertEquals("ValidationError", error.awsErrorDetails().errorCode());
        assertEquals("Auto Scaling group 'describe-deleted-missing' not found.",
                error.awsErrorDetails().errorMessage());
    }

    private void createGroup(String name) {
        client.createAutoScalingGroup(r -> r.autoScalingGroupName(name)
                .launchConfigurationName(LAUNCH_CONFIGURATION)
                .minSize(0).maxSize(1).desiredCapacity(0)
                .availabilityZones("us-east-1a"));
    }

    private static List<String> names(List<AutoScalingGroup> groups) {
        return groups.stream().map(AutoScalingGroup::autoScalingGroupName).toList();
    }
}
