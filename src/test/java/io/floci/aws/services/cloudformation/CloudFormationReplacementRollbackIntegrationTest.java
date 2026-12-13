package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.kinesis.KinesisClient;

import java.util.List;
import java.util.function.BiFunction;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
class CloudFormationReplacementRollbackIntegrationTest {

    private static final Replacement STREAM = new Replacement("Kinesis::Stream", "Name",
            "\"ShardCount\": 2, \"RetentionPeriodHours\": 48", "",
            (stack, name) -> stack.client(KinesisClient.builder())
                    .describeStreamSummary(r -> r.streamName(name)).streamDescriptionSummary(),
            List.of("ResourceNotFoundException"));

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-replace");

    @ParameterizedTest(name = "{0}")
    @MethodSource("replacements")
    void restoresOriginalOnRollbackAndDeletesItAfterSuccessfulReplacement(Replacement replacement) {
        String oldName = stack.name() + "-old";
        String newName = stack.name() + "-new";
        stack.create(replacement.template(stack.name(), oldName, "", ""));
        assertEquals(oldName, CfnRequests.physicalIdUnauthenticated(stack.name(), "Subject"));
        Object original = replacement.read(stack, oldName);
        assertNotNull(original, "Original resource configuration");

        stack.update(replacement.template(stack.name(), newName, "", CfnStackWaits.failingResourceAfter("Subject")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("launch template does not exist"));
        assertEquals(oldName, CfnRequests.physicalIdUnauthenticated(stack.name(), "Subject"));
        assertEquals(original, replacement.read(stack, oldName), "Original resource configuration after rollback");
        assertNull(replacement.read(stack, newName), "Replacement resource after rollback");

        stack.update(replacement.template(stack.name(), newName, "", ""), "UPDATE_COMPLETE");
        assertEquals(newName, CfnRequests.physicalIdUnauthenticated(stack.name(), "Subject"));
        assertNotNull(replacement.read(stack, newName), "Replacement resource after cleanup");
        assertNull(replacement.read(stack, oldName), "Original resource after cleanup");
    }

    @Test
    void updateReplacePolicyRetainKeepsTheOriginalStream() {
        String oldName = stack.name() + "-old";
        String newName = stack.name() + "-new";
        String retain = "\"UpdateReplacePolicy\": \"Retain\",";
        stack.create(STREAM.template(stack.name(), oldName, retain, ""));
        try {
            stack.update(STREAM.template(stack.name(), newName, retain, ""), "UPDATE_COMPLETE");
            assertEquals(newName, CfnRequests.physicalIdUnauthenticated(stack.name(), "Subject"));
            assertNotNull(STREAM.read(stack, oldName), "Retained stream after cleanup");
        } finally {
            if (STREAM.read(stack, oldName) != null) {
                stack.client(KinesisClient.builder()).deleteStream(r -> r.streamName(oldName));
            }
        }
    }

    private static List<Replacement> replacements() {
        return List.of(
                STREAM,
                new Replacement("AutoScaling::AutoScalingGroup", "AutoScalingGroupName", """
                        "LaunchConfigurationName": {"Ref": "LaunchConfig"},
                        "MinSize": 0, "MaxSize": 3, "DesiredCapacity": 0, "AvailabilityZones": ["us-east-1a"]
                        """, """
                        , "LaunchConfig": {"Type": "AWS::AutoScaling::LaunchConfiguration", "Properties": {
                          "LaunchConfigurationName": "@stack@", "ImageId": "ami-12345678", "InstanceType": "t3.micro"}}
                        """, (stack, name) -> stack.client(AutoScalingClient.builder())
                        .describeAutoScalingGroups(r -> r.autoScalingGroupNames(name))
                        .autoScalingGroups().stream().findFirst().orElse(null), List.of()));
    }

    private record Replacement(String type, String nameProperty, String properties, String supportingResources,
                               BiFunction<CfnTestStack, String, ?> describe, List<String> notFoundCodes) {
        String template(String stackName, String name, String policy, String later) {
            return """
                    {"Resources": {"Subject": {"Type": "AWS::%s", %s "Properties": {"%s": "%s", %s}}%s%s}}
                    """.formatted(type, policy, nameProperty, name, properties, supportingResources, later)
                    .replace("@stack@", stackName);
        }

        Object read(CfnTestStack stack, String name) {
            try {
                return describe.apply(stack, name);
            } catch (AwsServiceException error) {
                if (error.awsErrorDetails() != null && notFoundCodes.contains(error.awsErrorDetails().errorCode())) {
                    return null;
                }
                throw error;
            }
        }

        @Override
        public String toString() {
            return "AWS::" + type;
        }
    }
}
