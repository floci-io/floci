package io.floci.aws.services.sns;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement SNS delivers to a queue only when the queue's policy lets {@code sns.amazonaws.com}
 * send the topic's notifications, as on AWS, where a queue in the topic's own account needs that policy too
 * (measured, us-east-1, 2026-12-20). A notification the queue refuses goes to the subscription's dead-letter
 * queue, if that queue's policy admits it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SnsSqsDeliveryPolicyEnforcementIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "565656565656";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @Test
    void aQueueWithoutAPolicyReceivesNothing() {
        String topicArn = createTopic();
        String control = subscribedQueue(topicArn, EnforcementFixtures.snsDeliveryPolicy(topicArn));
        String unset = subscribedQueue(topicArn, null);

        publish(topicArn);

        assertEquals("hello", receive(control, 5));
        assertNothingIn(unset);
    }

    @ParameterizedTest
    @ValueSource(strings = {"source-arn", "no-condition", "source-account", "anyone-for-the-topic", "anyone"})
    void aPolicyThatAdmitsSnsForTheTopicReceivesItsNotification(String grant) {
        String topicArn = createTopic();
        String policy = switch (grant) {
            case "source-arn" -> EnforcementFixtures.snsDeliveryPolicy(topicArn);
            case "no-condition" -> allow("{\"Service\":\"sns.amazonaws.com\"}", null);
            case "source-account" -> snsAllowed("StringEquals", "aws:SourceAccount", OWNER);
            case "anyone-for-the-topic" -> allow("\"*\"", condition("ArnEquals", "aws:SourceArn", topicArn));
            default -> allow("\"*\"", null);
        };
        String queueUrl = subscribedQueue(topicArn, policy);

        publish(topicArn);

        assertEquals("hello", receive(queueUrl, 5));
    }

    @ParameterizedTest
    @ValueSource(strings = {"url", "name"})
    void aQueueSubscribedByUrlOrNameIsDecidedByItsOwnPolicy(String form) {
        String topicArn = createTopic();
        String admitted = queue(EnforcementFixtures.snsDeliveryPolicy(topicArn));
        String unset = queue(null);
        subscribe(topicArn, endpoint(admitted, form));
        subscribe(topicArn, endpoint(unset, form));

        publish(topicArn);

        assertEquals("hello", receive(admitted, 5));
        assertNothingIn(unset);
    }

    @ParameterizedTest
    @ValueSource(strings = {"another-topic", "account-root", "explicit-deny"})
    void aPolicyThatDoesNotAdmitSnsForTheTopicReceivesNothing(String grant) {
        String topicArn = createTopic();
        String otherTopicArn = createTopic();
        String policy = switch (grant) {
            case "another-topic" -> EnforcementFixtures.snsDeliveryPolicy(otherTopicArn);
            case "account-root" -> allow("{\"AWS\":\"arn:aws:iam::" + OWNER + ":root\"}", null);
            default -> """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},"Action":"sqs:SendMessage",
                       "Resource":"*","Condition":%1$s},
                      {"Effect":"Deny","Principal":"*","Action":"sqs:SendMessage","Resource":"*","Condition":%1$s}]}"""
                    .formatted(condition("ArnEquals", "aws:SourceArn", topicArn));
        };
        String control = subscribedQueue(topicArn, EnforcementFixtures.snsDeliveryPolicy(topicArn));
        String refused = subscribedQueue(topicArn, policy);

        publish(topicArn);

        assertEquals("hello", receive(control, 5));
        assertNothingIn(refused);
    }

    @Test
    void aRefusedNotificationGoesToADeadLetterQueueThatAdmitsSns() {
        String topicArn = createTopic();
        String deadLetter = queue(EnforcementFixtures.snsDeliveryPolicy(topicArn));
        String refused = queue(null);
        redrive(subscribe(topicArn, queueArn(refused)), deadLetter);

        publish(topicArn);

        assertEquals("hello", receive(deadLetter, 5));
        assertNothingIn(refused);
    }

    @Test
    void aDeadLetterQueueThatRefusesSnsReceivesNothingEither() {
        String topicArn = createTopic();
        String control = subscribedQueue(topicArn, EnforcementFixtures.snsDeliveryPolicy(topicArn));
        String deadLetter = queue(null);
        String refused = queue(null);
        redrive(subscribe(topicArn, queueArn(refused)), deadLetter);

        publish(topicArn);

        assertEquals("hello", receive(control, 5));
        assertNothingIn(deadLetter);
        assertNothingIn(refused);
    }

    private static String snsAllowed(String operator, String key, String value) {
        return allow("{\"Service\":\"sns.amazonaws.com\"}", condition(operator, key, value));
    }

    private static String condition(String operator, String key, String value) {
        return "{\"" + operator + "\":{\"" + key + "\":\"" + value + "\"}}";
    }

    private static String allow(String principal, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":" + principal
                + ",\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}]}";
    }

    private String createTopic() {
        return EnforcementFixtures.createTopic(cleanup, baseUri.getPort(), EnforcementFixtures.auth(OWNER, "sns"),
                EnforcementFixtures.uniqueName("delivery"));
    }

    /** A queue with {@code policy}, or none when it is null, subscribed to the topic for raw delivery. */
    private String subscribedQueue(String topicArn, String policy) {
        String queueUrl = queue(policy);
        subscribe(topicArn, queueArn(queueUrl));
        return queueUrl;
    }

    private String queue(String policy) {
        String queueUrl = EnforcementFixtures.createQueue(cleanup, baseUri.getPort(),
                EnforcementFixtures.auth(OWNER, "sqs"), EnforcementFixtures.uniqueName("delivery"));
        if (policy != null) {
            EnforcementFixtures.setQueuePolicy(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "sqs"), queueUrl,
                    policy);
        }
        return queueUrl;
    }

    /** Subscribes {@code endpoint}, a queue's ARN, URL or name, to the topic for raw delivery. */
    private String subscribe(String topicArn, String endpoint) {
        return sns("Subscribe", "TopicArn", topicArn, "Protocol", "sqs", "Endpoint", endpoint,
                "Attributes.entry.1.key", "RawMessageDelivery", "Attributes.entry.1.value", "true",
                "ReturnSubscriptionArn", "true")
                .statusCode(200).extract().xmlPath().getString("SubscribeResponse.SubscribeResult.SubscriptionArn");
    }

    private void redrive(String subscriptionArn, String deadLetterQueueUrl) {
        sns("SetSubscriptionAttributes", "SubscriptionArn", subscriptionArn,
                "AttributeName", "RedrivePolicy",
                "AttributeValue", "{\"deadLetterTargetArn\":\"" + queueArn(deadLetterQueueUrl) + "\"}")
                .statusCode(200);
    }

    private void publish(String topicArn) {
        sns("Publish", "TopicArn", topicArn, "Message", "hello").statusCode(200);
    }

    private String receive(String queueUrl, int waitSeconds) {
        return EnforcementFixtures.receiveMessageBody(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "sqs"),
                queueUrl, waitSeconds);
    }

    /** Checks the queue holds no message: SNS delivers to queues before Publish answers. */
    private void assertNothingIn(String queueUrl) {
        String body = receive(queueUrl, 0);
        assertTrue(body == null || body.isEmpty(), "unexpected message: " + body);
    }

    private static String endpoint(String queueUrl, String form) {
        return "url".equals(form) ? queueUrl : queueUrl.substring(queueUrl.lastIndexOf('/') + 1);
    }

    private static String queueArn(String queueUrl) {
        return EnforcementFixtures.queueArn(REGION, queueUrl);
    }

    private ValidatableResponse sns(String action, String... params) {
        return EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "sns"), action, params);
    }
}
