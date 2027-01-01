package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.SnsTopicTemplates;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that rollback restores the settings and subscribers of an {@code AWS::SNS::Topic} or
 * {@code AWS::SNS::Subscription} after a failed CloudFormation update. {@code GetTopicAttributes} and
 * {@code ListSubscriptionsByTopic} read back the topic state. {@code GetSubscriptionAttributes} reads back
 * subscription settings when a later resource fails or SNS rejects one of the requested attributes.
 * For an update paused with {@code DisableRollback}, the tests start rollback with {@code RollbackStack}.
 */
@QuarkusTest
class CloudFormationSnsTopicRollbackIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sns-rollback");

    // Catches: a topic update that swapped its inline subscriber and changed its message size and display
    // name left the new subscriber and the new settings in place, as nothing recorded them for the rollback.
    @Test
    void aLaterFailureGivesTheTopicItsPreviousSettingsAndSubscribers() {
        SnsClient sns = stack.client(SnsClient.builder());
        String before = "\"MaximumMessageSize\": 1024, \"DisplayName\": \"before\", " + subscriber("+15555550100");
        String topic = output(stack.create(SnsTopicTemplates.topic(before, false)), "Arn");

        String after = "\"MaximumMessageSize\": 2048, \"DisplayName\": \"after\", " + subscriber("+15555550101");
        stack.update(SnsTopicTemplates.topic(after, true), "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> attributes = sns.getTopicAttributes(request -> request.topicArn(topic)).attributes();
        assertEquals("1024", attributes.get("MaximumMessageSize"));
        assertEquals("before", attributes.get("DisplayName"));
        assertEquals(List.of("+15555550100"), endpoints(sns, topic));
    }

    // Catches: a topic update that only added a subscriber kept it after the rollback, as the update took
    // no record to remove it by.
    @Test
    void aSubscriberAddedByAFailedUpdateIsTakenBack() {
        SnsClient sns = stack.client(SnsClient.builder());
        String topic = output(stack.create(SnsTopicTemplates.topic("\"MaximumMessageSize\": 1024", false)), "Arn");

        stack.update(SnsTopicTemplates.topic("\"MaximumMessageSize\": 1024, " + subscriber("+15555550100"), true),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(), endpoints(sns, topic));
        assertEquals("1024", sns.getTopicAttributes(request -> request.topicArn(topic)).attributes()
                .get("MaximumMessageSize"));
    }

    // Catches: a subscription whose filter an update changed, that lost its raw delivery and got a filter scope,
    // kept all of that when a later resource failed, as the previous properties were not written back.
    @Test
    void aLaterFailureGivesTheSubscriptionItsPreviousSettings() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(subscriptionTemplate(
                "\"FilterPolicy\": {\"color\": [\"blue\"]}, \"RawMessageDelivery\": true", false));
        String subscription = output(created, "SubscriptionArn");

        stack.update(subscriptionTemplate(
                "\"FilterPolicy\": {\"color\": [\"red\"]}, \"FilterPolicyScope\": \"MessageBody\"", true),
                "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> attributes = subscriptionAttributes(sns, subscription);
        assertTrue(attributes.get("FilterPolicy").contains("blue"), attributes.get("FilterPolicy"));
        assertEquals("MessageAttributes", attributes.get("FilterPolicyScope"));
        assertEquals("true", attributes.get("RawMessageDelivery"));
    }

    // Catches: a refused redrive policy leaves the new filter or raw delivery setting in place.
    // Rollback must restore both settings and leave the subscription without a redrive policy.
    @Test
    void crossAccountDeadLetterQueueRollsBackSubscriptionAttributes() {
        SnsClient sns = stack.client(SnsClient.builder());
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String subscription = output(stack.create(subscriptionTemplate(
                "\"FilterPolicy\": {\"color\": [\"blue\"]}, \"RawMessageDelivery\": true", false)), "SubscriptionArn");
        String originalFilter = subscriptionAttributes(sns, subscription).getOrDefault("FilterPolicy", "");
        assertTrue(originalFilter.contains("\"blue\""), originalFilter);

        stack.update(subscriptionTemplate("\"FilterPolicy\": {\"color\": [\"red\"]}, \"RedrivePolicy\": "
                + "{\"deadLetterTargetArn\": \"arn:aws:sqs:us-east-1:999988887777:dlq\"}", false),
                "UPDATE_ROLLBACK_COMPLETE");

        String failure = cloudFormation.describeStackEvents(request -> request.stackName(stack.name()))
                .stackEvents().stream()
                .filter(event -> "Subscription".equals(event.logicalResourceId()))
                .filter(event -> "UPDATE_FAILED".equals(event.resourceStatusAsString()))
                .findFirst().orElseThrow().resourceStatusReason();
        assertTrue(failure.contains("dead-letter queue of another account"), failure);

        Map<String, String> attributes = subscriptionAttributes(sns, subscription);
        assertEquals(originalFilter, attributes.get("FilterPolicy"));
        assertEquals("true", attributes.get("RawMessageDelivery"));
        assertEquals("", attributes.getOrDefault("RedrivePolicy", ""));
    }

    // Catches: an update that only changed the display name ended in UPDATE_ROLLBACK_FAILED when a later
    // resource failed, as nothing recorded the name before it.
    @Test
    void aLaterFailureGivesTheTopicItsPreviousDisplayName() {
        SnsClient sns = stack.client(SnsClient.builder());
        String topic = output(stack.create(SnsTopicTemplates.topic("\"DisplayName\": \"before\"", false)), "Arn");

        stack.update(SnsTopicTemplates.topic("\"DisplayName\": \"after\"", true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("before", sns.getTopicAttributes(request -> request.topicArn(topic)).attributes()
                .get("DisplayName"));
    }

    // Catches: RollbackStack gave a topic that two paused updates changed the settings of the first of them and
    // reported UPDATE_ROLLBACK_COMPLETE. The snapshot is from between the two, so the rollback has to fail.
    @Test
    void rollbackStackReportsATopicTwoPausedUpdatesChanged() {
        SnsClient sns = stack.client(SnsClient.builder());
        String topic = output(stack.create(SnsTopicTemplates.topic("\"DisplayName\": \"stable\"", false)), "Arn");
        pauseUpdate(SnsTopicTemplates.topic("\"DisplayName\": \"first\"", true));
        pauseUpdate(SnsTopicTemplates.topic("\"DisplayName\": \"second\"", true));

        rollbackStack("UPDATE_ROLLBACK_FAILED");

        assertEquals("second", sns.getTopicAttributes(request -> request.topicArn(topic)).attributes()
                .get("DisplayName"));
    }

    // Catches: RollbackStack left the filter policy that only the paused update had added, and its scope, and
    // reported UPDATE_ROLLBACK_COMPLETE.
    @ParameterizedTest
    @CsvSource({"'', MessageAttributes, MessageBody",
            "', \"FilterPolicyScope\": \"MessageBody\"', MessageBody, MessageAttributes"})
    void rollbackStackTakesBackTheFilterOnlyThePausedUpdateAdded(String declaredScope, String stableScope,
                                                                 String pausedScope) {
        SnsClient sns = stack.client(SnsClient.builder());
        String subscription = output(stack.create(subscriptionTemplate(
                "\"RawMessageDelivery\": true" + declaredScope, false)), "SubscriptionArn");
        pauseUpdate(subscriptionTemplate("\"FilterPolicy\": {\"color\": [\"red\"]}, \"FilterPolicyScope\": \"%s\""
                .formatted(pausedScope), true));

        rollbackStack("UPDATE_ROLLBACK_COMPLETE");

        assertEquals("", subscriptionAttributes(sns, subscription).getOrDefault("FilterPolicy", ""));
        assertEquals("true", subscriptionAttributes(sns, subscription).get("RawMessageDelivery"));
        // SNS reports a scope only beside a filter policy.
        sns.setSubscriptionAttributes(request -> request.subscriptionArn(subscription)
                .attributeName("FilterPolicy").attributeValue("{\"color\": [\"blue\"]}"));
        assertEquals(stableScope, subscriptionAttributes(sns, subscription).get("FilterPolicyScope"));
    }

    private void pauseUpdate(String template) {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        cloudFormation.updateStack(request -> request.stackName(stack.name()).templateBody(template)
                .disableRollback(true));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_FAILED");
    }

    private void rollbackStack(String expectedStatus) {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        cloudFormation.rollbackStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), expectedStatus);
    }

    private static Map<String, String> subscriptionAttributes(SnsClient sns, String subscription) {
        return sns.getSubscriptionAttributes(request -> request.subscriptionArn(subscription)).attributes();
    }

    private static List<String> endpoints(SnsClient sns, String topic) {
        return sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions().stream()
                .map(Subscription::endpoint).toList();
    }

    private static String subscriber(String number) {
        return "\"Subscription\": [{\"Protocol\": \"sms\", \"Endpoint\": \"%s\"}]".formatted(number);
    }

    private static String subscriptionTemplate(String settings, boolean fail) {
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic"},
                    "Subscription": {"Type": "AWS::SNS::Subscription", "Properties": {
                      "TopicArn": {"Ref": "Topic"}, "Protocol": "sqs",
                      "Endpoint": {"Fn::GetAtt": ["Q1", "Arn"]},
                      %s}}%s
                  },
                  "Outputs": {"SubscriptionArn": {"Value": {"Ref": "Subscription"}}}
                }
                """.formatted(settings, fail ? CfnStackWaits.failingResourceAfter("Subscription") : "");
    }
}
