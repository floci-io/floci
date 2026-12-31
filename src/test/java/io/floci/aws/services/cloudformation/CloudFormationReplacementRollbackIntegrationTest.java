package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.kinesis.KinesisClient;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

@QuarkusTest
class CloudFormationReplacementRollbackIntegrationTest {

    private static final Replacement STREAM = new Replacement("Kinesis::Stream", "Name",
            "\"ShardCount\": 2, \"RetentionPeriodHours\": 48", "",
            (stack, name) -> stack.client(KinesisClient.builder())
                    .describeStreamSummary(r -> r.streamName(name)).streamDescriptionSummary(),
            List.of("ResourceNotFoundException"));

    @InjectSpy
    KinesisService kinesisService;

    @InjectSpy
    AutoScalingService autoScalingService;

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

    @Test
    void deleteStackRetainsOriginalStreamAfterReplacementRollback() {
        String oldName = stack.name() + "-old";
        stack.create(STREAM.template(stack.name(), oldName, "\"DeletionPolicy\": \"Retain\",", ""));
        try {
            stack.update(STREAM.template(stack.name(), stack.name() + "-new", "",
                    CfnStackWaits.failingResourceAfter("Subject")), "UPDATE_ROLLBACK_COMPLETE");
            CfnStackWaits.deleteStack(stack.name());
            assertNotNull(STREAM.read(stack, oldName), "Retained original stream after DeleteStack");
        } finally {
            if (STREAM.read(stack, oldName) != null) {
                stack.client(KinesisClient.builder()).deleteStream(r -> r.streamName(oldName));
            }
        }
    }

    @Test
    void updateCleanupDeletesDisplacedLaunchConfigurationAndGroup() {
        Replacement group = replacements().getLast();
        String oldGroup = stack.name() + "-old-group";
        String newGroup = stack.name() + "-new-group";
        String oldConfig = stack.name();
        stack.create(group.template(oldConfig, oldGroup, "", ""));
        String template = group.template(oldConfig + "-new", newGroup, "", """
                , "LaunchTemplate": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {
                  "LaunchTemplateData": {"ImageId": "ami-12345678", "InstanceType": "t3.micro"}}}
                """)
                .replace("\"LaunchConfigurationName\": {\"Ref\": \"LaunchConfig\"}",
                        "\"LaunchTemplate\": {\"LaunchTemplateId\": {\"Ref\": \"LaunchTemplate\"}, \"Version\": \"1\"}")
                .replace("\"LaunchConfig\": {\"Type\"", "\"LaunchConfig\": {\"DependsOn\": \"Subject\", \"Type\"");
        AutoScalingClient autoscaling = stack.client(AutoScalingClient.builder());
        try {
            String reason = stack.update(template, "UPDATE_COMPLETE").stackStatusReason();
            List<StackEvent> events = stack.client(CloudFormationClient.builder())
                    .describeStackEvents(r -> r.stackName(stack.name())).stackEvents();
            assertAll(
                    () -> assertNull(reason, "Update completed with a cleanup failure"),
                    () -> assertEquals(0, events.stream().filter(e -> "DELETE_FAILED".equals(e.resourceStatusAsString())).count()),
                    () -> assertNull(group.read(stack, oldGroup), "Displaced Auto Scaling group"),
                    () -> assertEquals(0, autoscaling.describeLaunchConfigurations(r -> r.launchConfigurationNames(oldConfig))
                            .launchConfigurations().size(), "Displaced launch configuration"));
            for (String id : List.of(oldGroup, oldConfig)) {
                assertEquals(List.of("DELETE_COMPLETE", "DELETE_IN_PROGRESS"), events.stream()
                        .filter(event -> id.equals(event.physicalResourceId()))
                        .map(StackEvent::resourceStatusAsString)
                        .filter(status -> status.startsWith("DELETE_")).toList(), id);
            }
        } finally {
            if (!autoscaling.describeLaunchConfigurations(r -> r.launchConfigurationNames(oldConfig))
                    .launchConfigurations().isEmpty() && group.read(stack, oldGroup) == null) {
                autoscaling.deleteLaunchConfiguration(r -> r.launchConfigurationName(oldConfig));
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("replacements")
    void rollbackFailsAndKeepsReplacementWhenOriginalWasDeleted(Replacement replacement) {
        String oldName = stack.name() + "-old";
        String newName = stack.name() + "-new";
        stack.create(replacement.template(stack.name(), oldName, "", ""));
        if (replacement == STREAM) {
            stack.client(KinesisClient.builder()).deleteStream(r -> r.streamName(oldName));
        } else {
            stack.client(AutoScalingClient.builder()).deleteAutoScalingGroup(r -> r.autoScalingGroupName(oldName));
        }
        String template = replacement.template(stack.name(), newName, "", CfnStackWaits.failingResourceAfter("Subject"));
        stack.client(CloudFormationClient.builder()).updateStack(r -> r.stackName(stack.name()).templateBody(template));
        CfnStackWaits.StackState result = CfnStackWaits.awaitTerminal(stack.name());
        assertAll(
                () -> assertEquals("UPDATE_ROLLBACK_FAILED", result.status(), "Rollback with a missing original"),
                () -> assertNotNull(replacement.read(stack, newName), "Replacement must survive failed rollback"));
    }

    /**
     * A replacement whose delete failed during rollback and was skipped stays owed: the next successful
     * update deletes it, with events, whatever DeletionPolicy says about the live stream (removed) and
     * whatever UpdateReplacePolicy says about the one that update displaces (kept).
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"DeletionPolicy", "UpdateReplacePolicy"})
    void skippedRollbackReplacementIsDeletedByTheNextSuccessfulUpdate(String policyName) {
        boolean removed = "DeletionPolicy".equals(policyName);
        String policy = "\"" + policyName + "\": \"Retain\",";
        String oldName = stack.name() + "-old";
        String owedName = stack.name() + "-owed";
        String liveName = removed ? oldName : stack.name() + "-newer";
        AtomicBoolean blocked = new AtomicBoolean(true);
        doAnswer(call -> {
            if (blocked.get() && owedName.equals(call.getArgument(0))) {
                throw new AwsException("ResourceInUse", "Stream is in use", 400);
            }
            return call.callRealMethod();
        }).when(kinesisService).deleteStream(anyString(), anyString());
        stack.create(STREAM.template(stack.name(), oldName, policy, ""));
        try {
            stack.update(STREAM.template(stack.name(), owedName, policy, CfnStackWaits.failingResourceAfter("Subject")),
                    "UPDATE_ROLLBACK_FAILED");
            CfnStackWaits.continueUpdateRollback(stack.name(), null, "Subject");
            CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");
            blocked.set(false);
            stack.update(removed ? "{\"Resources\": {\"Keep\": {\"Type\": \"AWS::SNS::Topic\"}}}"
                    : STREAM.template(stack.name(), liveName, policy, ""), "UPDATE_COMPLETE");
            List<StackEvent> events = stack.client(CloudFormationClient.builder())
                    .describeStackEvents(r -> r.stackName(stack.name())).stackEvents();
            assertAll(
                    () -> assertNull(STREAM.read(stack, owedName), "Owed replacement after the update"),
                    () -> assertNotNull(STREAM.read(stack, liveName), "Entity the policy keeps"),
                    () -> assertEquals(List.of("DELETE_COMPLETE", "DELETE_IN_PROGRESS"), events.stream()
                            .filter(event -> owedName.equals(event.physicalResourceId()))
                            .map(StackEvent::resourceStatusAsString)
                            .filter(status -> status.matches("DELETE_(IN_PROGRESS|COMPLETE)")).toList(),
                            "Events of the owed replacement"),
                    () -> assertEquals(0, events.stream().filter(event -> oldName.equals(event.physicalResourceId())
                            && event.resourceStatusAsString().matches("DELETE_(IN_PROGRESS|COMPLETE)")).count(),
                            "Deletion events of an entity the policy keeps"));
        } finally {
            blocked.set(false);
            for (String name : List.of(oldName, owedName, liveName)) {
                if (STREAM.read(stack, name) != null) {
                    stack.client(KinesisClient.builder()).deleteStream(r -> r.streamName(name));
                }
            }
        }
    }

    @Test
    void nextUpdateDeletesOwedGroupBeforeTheLaunchConfigurationItUses() {
        Replacement group = replacements().getLast();
        String retain = "\"DeletionPolicy\": \"Retain\",";
        String oldGroup = stack.name() + "-old-group";
        String owedGroup = stack.name() + "-owed-group";
        String owedConfig = stack.name() + "-owed";
        AtomicBoolean blocked = new AtomicBoolean(true);
        Answer<Object> failWhileBlocked = call -> {
            if (blocked.get() && (owedGroup.equals(call.getArgument(1)) || owedConfig.equals(call.getArgument(1)))) {
                throw new AwsException("ResourceInUse", "Still in use", 400);
            }
            return call.callRealMethod();
        };
        doAnswer(failWhileBlocked).when(autoScalingService).deleteAutoScalingGroup(anyString(), anyString(), anyBoolean());
        doAnswer(failWhileBlocked).when(autoScalingService).deleteLaunchConfiguration(anyString(), anyString());
        AutoScalingClient autoscaling = stack.client(AutoScalingClient.builder());
        stack.create(group.template(stack.name(), oldGroup, retain, ""));
        try {
            stack.update(group.template(owedConfig, owedGroup, retain,
                    CfnStackWaits.failingResourceAfter("Subject")), "UPDATE_ROLLBACK_FAILED");
            CfnStackWaits.continueUpdateRollback(stack.name(), null, "Subject", "LaunchConfig");
            CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");
            blocked.set(false);
            String kept = group.template(stack.name(), oldGroup, "", "");
            String reason = stack.update(kept.substring(0, kept.indexOf("\"Subject\"")) + kept.substring(kept.indexOf("\"LaunchConfig\": {")),
                    "UPDATE_COMPLETE").stackStatusReason();
            assertAll(
                    () -> assertNull(reason, "Update completed with a cleanup failure"),
                    () -> assertEquals(0, stack.client(CloudFormationClient.builder()).describeStackEvents(r -> r.stackName(stack.name()))
                            .stackEvents().stream().filter(e -> "DELETE_FAILED".equals(e.resourceStatusAsString())).count()),
                    () -> assertNull(group.read(stack, owedGroup), "Owed group"),
                    () -> assertEquals(0, autoscaling.describeLaunchConfigurations(r -> r.launchConfigurationNames(owedConfig))
                            .launchConfigurations().size(), "Owed launch configuration"));
        } finally {
            blocked.set(false);
            // Retained with its resource, and in the way of the stack's launch configuration.
            autoscaling.deleteAutoScalingGroup(r -> r.autoScalingGroupName(oldGroup).forceDelete(true));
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
