package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.ScalingPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

/**
 * DeletePolicy "Deletes the specified scaling policy"
 * (https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_DeletePolicy.html): the policy of the group named in
 * {@code AutoScalingGroupName}, or the one {@code PolicyName} names by ARN, in the request's region. A policy of the
 * same name on another group, or on a group of the same name in another region, stays.
 */
@QuarkusTest
class AutoScalingDeletePolicyScopeIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String POLICY = "scale-out";

    @Test
    void deletePolicyLeavesAnotherGroupsPolicyOfTheSameName() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String first = "delete-policy-a-" + suffix;
        String second = "delete-policy-b-" + suffix;
        try (AutoScalingClient scaling = client(Region.US_EAST_1);
             AutoCloseable firstGroup = group(scaling, first, "us-east-1a");
             AutoCloseable secondGroup = group(scaling, second, "us-east-1a")) {
            putPolicy(scaling, first);
            putPolicy(scaling, second);

            scaling.deletePolicy(request -> request.autoScalingGroupName(first).policyName(POLICY));

            assertThat(policyNames(scaling, first), empty());
            assertThat(policyNames(scaling, second), contains(POLICY));
        }
    }

    @Test
    void deletePolicyLeavesTheSameGroupsPolicyInAnotherRegion() throws Exception {
        String name = "delete-policy-region-" + UUID.randomUUID().toString().substring(0, 8);
        try (AutoScalingClient east = client(Region.US_EAST_1);
             AutoScalingClient west = client(Region.US_WEST_2);
             AutoCloseable eastGroup = group(east, name, "us-east-1a");
             AutoCloseable westGroup = group(west, name, "us-west-2a")) {
            putPolicy(east, name);
            putPolicy(west, name);

            east.deletePolicy(request -> request.autoScalingGroupName(name).policyName(POLICY));

            assertThat(policyNames(east, name), empty());
            assertThat(policyNames(west, name), contains(POLICY));
        }
    }

    @Test
    void deletePolicyByArnDeletesOnlyThatPolicy() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String first = "delete-policy-arn-a-" + suffix;
        String second = "delete-policy-arn-b-" + suffix;
        try (AutoScalingClient scaling = client(Region.US_EAST_1);
             AutoCloseable firstGroup = group(scaling, first, "us-east-1a");
             AutoCloseable secondGroup = group(scaling, second, "us-east-1a")) {
            String arn = putPolicy(scaling, first);
            putPolicy(scaling, second);

            scaling.deletePolicy(request -> request.policyName(arn));

            assertThat(policyNames(scaling, first), empty());
            assertThat(policyNames(scaling, second), contains(POLICY));
        }
    }

    private static AutoScalingClient client(Region region) {
        return AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, region);
    }

    /** Creates the group {@code name}, with a launch configuration of the same name; closing deletes both. */
    private static AutoCloseable group(AutoScalingClient scaling, String name, String zone) {
        scaling.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                .imageId("ami-12345678").instanceType("t3.micro"));
        scaling.createAutoScalingGroup(request -> request.autoScalingGroupName(name)
                .launchConfigurationName(name).minSize(0).maxSize(1).desiredCapacity(0)
                .availabilityZones(zone));
        return () -> {
            scaling.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
            scaling.deleteLaunchConfiguration(request -> request.launchConfigurationName(name));
        };
    }

    private static String putPolicy(AutoScalingClient scaling, String group) {
        return scaling.putScalingPolicy(request -> request.autoScalingGroupName(group).policyName(POLICY)
                .policyType("SimpleScaling").adjustmentType("ChangeInCapacity").scalingAdjustment(1))
                .policyARN();
    }

    private static List<String> policyNames(AutoScalingClient scaling, String group) {
        List<String> names = new ArrayList<>();
        for (ScalingPolicy policy : scaling.describePolicies(request -> request.autoScalingGroupName(group))
                .scalingPolicies()) {
            names.add(policy.policyName());
        }
        return names;
    }
}
