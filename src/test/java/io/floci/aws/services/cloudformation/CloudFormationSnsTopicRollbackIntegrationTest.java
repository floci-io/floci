package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.SnsTopicTemplates;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failed update of an {@code AWS::SNS::Topic} or an {@code AWS::SNS::Subscription} leaves behind, read
 * back through the AWS SDK's GetTopicAttributes, ListSubscriptionsByTopic and GetSubscriptionAttributes:
 * a later resource fails the update after the topic took its new settings and subscribers, or the
 * subscription its new settings, and the rollback gives back the ones they had.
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
        Stack created = stack.create(topicTemplate("1024", "before", "Q1", false));
        String topic = output(created, "TopicArn");
        String firstQueue = output(created, "Q1Arn");

        stack.update(topicTemplate("2048", "after", "Q2", true), "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> attributes = sns.getTopicAttributes(request -> request.topicArn(topic)).attributes();
        assertEquals("1024", attributes.get("MaximumMessageSize"));
        assertEquals("before", attributes.get("DisplayName"));
        assertEquals(List.of(firstQueue), endpoints(sns, topic));
    }

    // Catches: a topic update that only added a subscriber kept it after the rollback, as the update took
    // no record to remove it by.
    @Test
    void aSubscriberAddedByAFailedUpdateIsTakenBack() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(subscriberTemplate(false, false));
        String topic = output(created, "TopicArn");

        stack.update(subscriberTemplate(true, true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(), endpoints(sns, topic));
        assertEquals("1024", sns.getTopicAttributes(request -> request.topicArn(topic)).attributes()
                .get("MaximumMessageSize"));
    }

    // Catches: a subscription whose filter an update changed, that lost its raw delivery and got a filter scope,
    // kept all of that when a later resource failed, as the previous properties were not written back.
    @Test
    void aLaterFailureGivesTheSubscriptionItsPreviousSettings() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(subscriptionTemplate("blue", "\"RawMessageDelivery\": true", false));
        String subscription = output(created, "SubscriptionArn");

        stack.update(subscriptionTemplate("red", "\"FilterPolicyScope\": \"MessageBody\"", true),
                "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> attributes = sns.getSubscriptionAttributes(request -> request.subscriptionArn(subscription))
                .attributes();
        assertTrue(attributes.get("FilterPolicy").contains("blue"), attributes.get("FilterPolicy"));
        assertEquals("MessageAttributes", attributes.get("FilterPolicyScope"));
        assertEquals("true", attributes.get("RawMessageDelivery"));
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

    private static List<String> endpoints(SnsClient sns, String topic) {
        return sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions().stream()
                .map(Subscription::endpoint).toList();
    }

    private static String topicTemplate(String size, String displayName, String queue, boolean fail) {
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Q2": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic", "Properties": {
                      "MaximumMessageSize": %s, "DisplayName": "%s",
                      "Subscription": [{"Protocol": "sqs", "Endpoint": {"Fn::GetAtt": ["%s", "Arn"]}}]}}%s
                  },
                  "Outputs": {
                    "TopicArn": {"Value": {"Ref": "Topic"}},
                    "Q1Arn": {"Value": {"Fn::GetAtt": ["Q1", "Arn"]}}
                  }
                }
                """.formatted(size, displayName, queue, fail ? CfnStackWaits.failingResourceAfter("Topic") : "");
    }

    private static String subscriberTemplate(boolean subscribed, boolean fail) {
        String subscription = subscribed
                ? ", \"Subscription\": [{\"Protocol\": \"sqs\", \"Endpoint\": {\"Fn::GetAtt\": [\"Q1\", \"Arn\"]}}]"
                : "";
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"MaximumMessageSize": 1024%s}}%s
                  },
                  "Outputs": {"TopicArn": {"Value": {"Ref": "Topic"}}}
                }
                """.formatted(subscription, fail ? CfnStackWaits.failingResourceAfter("Topic") : "");
    }

    private static String subscriptionTemplate(String color, String setting, boolean fail) {
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic"},
                    "Subscription": {"Type": "AWS::SNS::Subscription", "Properties": {
                      "TopicArn": {"Ref": "Topic"}, "Protocol": "sqs",
                      "Endpoint": {"Fn::GetAtt": ["Q1", "Arn"]},
                      "FilterPolicy": {"color": ["%s"]}, %s}}%s
                  },
                  "Outputs": {"SubscriptionArn": {"Value": {"Ref": "Subscription"}}}
                }
                """.formatted(color, setting, fail ? CfnStackWaits.failingResourceAfter("Subscription") : "");
    }
}
