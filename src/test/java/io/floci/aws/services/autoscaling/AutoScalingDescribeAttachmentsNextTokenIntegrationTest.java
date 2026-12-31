package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * DescribeLoadBalancers and DescribeTrafficSources refuse a NextToken sent without MaxRecords, and
 * describe as before when sent without a NextToken.
 */
@QuarkusTest
class AutoScalingDescribeAttachmentsNextTokenIntegrationTest {

    // A dedicated account and region keep this group out of every other test's view.
    private static final String ACCOUNT = "737373737373";
    private static final Region REGION = Region.EU_NORTH_1;
    private static final String MESSAGE = "Cannot specify NextToken without MaxRecords";

    @Test
    void nextTokenWithoutMaxRecordsIsRefused() {
        try (AutoScalingClient client = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION)) {
            client.createLaunchConfiguration(r -> r.launchConfigurationName("nt-lc")
                    .imageId("ami-12345678").instanceType("t3.micro"));
            client.createAutoScalingGroup(r -> r.autoScalingGroupName("nt-asg")
                    .launchConfigurationName("nt-lc").minSize(0).maxSize(1).desiredCapacity(0)
                    .availabilityZones("eu-north-1a"));

            AutoScalingException lbs = assertThrows(AutoScalingException.class,
                    () -> client.describeLoadBalancers(r -> r.autoScalingGroupName("nt-asg").nextToken("bogus")));
            assertEquals("ValidationError", lbs.awsErrorDetails().errorCode());
            assertEquals(MESSAGE, lbs.awsErrorDetails().errorMessage());

            AutoScalingException sources = assertThrows(AutoScalingException.class,
                    () -> client.describeTrafficSources(r -> r.autoScalingGroupName("nt-asg").nextToken("bogus")));
            assertEquals("ValidationError", sources.awsErrorDetails().errorCode());
            assertEquals(MESSAGE, sources.awsErrorDetails().errorMessage());

            // The same calls without a NextToken still describe.
            assertEquals(0, client.describeLoadBalancers(r -> r.autoScalingGroupName("nt-asg"))
                    .loadBalancers().size());
            assertEquals(0, client.describeTrafficSources(r -> r.autoScalingGroupName("nt-asg"))
                    .trafficSources().size());

            // A NextToken sent with MaxRecords is accepted.
            assertEquals(0, client.describeLoadBalancers(
                    r -> r.autoScalingGroupName("nt-asg").nextToken("bogus").maxRecords(1))
                    .loadBalancers().size());
            assertEquals(0, client.describeTrafficSources(
                    r -> r.autoScalingGroupName("nt-asg").nextToken("bogus").maxRecords(1))
                    .trafficSources().size());
        }
    }
}
