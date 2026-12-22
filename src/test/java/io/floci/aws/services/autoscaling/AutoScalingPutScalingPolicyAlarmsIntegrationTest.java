package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.PutScalingPolicyResponse;

import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

/**
 * PutScalingPolicy answers the policy's {@code Alarms} beside its {@code PolicyARN}: "Alarms.member.N: The
 * CloudWatch alarms created for the target tracking scaling policy"
 * (https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_PutScalingPolicy.html), an empty list for a
 * policy that has none, as a 2026 answer to a simple scaling policy writes it.
 */
@QuarkusTest
class AutoScalingPutScalingPolicyAlarmsIntegrationTest {

    @Test
    void putScalingPolicyAnswersAnEmptyAlarmListForAPolicyWithoutAlarms() throws Exception {
        String name = "alarms-" + UUID.randomUUID().toString().substring(0, 12);
        try (AutoScalingClient scaling = AwsTestClients.create(AutoScalingClient.builder(), "000000000000",
                Region.US_EAST_1)) {
            scaling.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                    .imageId("ami-12345678").instanceType("t3.micro"));
            try (AutoCloseable launchConfiguration = () -> scaling.deleteLaunchConfiguration(
                    request -> request.launchConfigurationName(name))) {
                scaling.createAutoScalingGroup(request -> request.autoScalingGroupName(name)
                        .launchConfigurationName(name).minSize(0).maxSize(1).desiredCapacity(0)
                        .availabilityZones("us-east-1a"));
                try (AutoCloseable group = () -> scaling.deleteAutoScalingGroup(
                        request -> request.autoScalingGroupName(name).forceDelete(true))) {
                    PutScalingPolicyResponse policy = scaling.putScalingPolicy(request -> request
                            .autoScalingGroupName(name).policyName("simple").policyType("SimpleScaling")
                            .adjustmentType("ExactCapacity").scalingAdjustment(1));

                    assertThat(policy.policyARN(), containsString(":scalingPolicy:"));
                    assertThat(policy.hasAlarms(), equalTo(true));
                    assertThat(policy.alarms(), empty());
                }
            }
        }
    }
}
