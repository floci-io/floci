package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sns.model.PlatformApplication;
import io.floci.aws.services.sns.model.PlatformEndpoint;
import io.floci.aws.services.sns.model.PushNotification;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that {@code MessageStructure="json"} resolves a per-protocol payload for every
 * subscription protocol, not just {@code application}, matching real SNS: each subscriber
 * receives the value under its protocol key, falling back to {@code default}.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsProtocolPayloadResolutionTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BASE_URL = "http://localhost:4566";

    private SnsService snsService;
    private SqsService sqsService;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        sqsService = SqsServiceFactory.createInMemory(BASE_URL, regionResolver);
        snsService = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                regionResolver, sqsService, null);
    }

    @Test
    void publish_jsonStructure_deliversSqsKeyToRawSqsSubscriber() {
        String queueUrl = subscribeQueue("raw-queue", Map.of("RawMessageDelivery", "true"));

        snsService.publish(topic("alerts"), null, null,
                "{\"default\":\"hello\",\"sqs\":\"hi sqs\"}", null, "json",
                null, null, null, REGION);

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        assertEquals("hi sqs", messages.get(0).getBody());
    }

    @Test
    void publish_jsonStructure_embedsSqsKeyInSnsEnvelope() {
        String queueUrl = subscribeQueue("envelope-queue", Map.of());

        snsService.publish(topic("alerts"), null, null,
                "{\"default\":\"hello\",\"sqs\":\"hi sqs\"}", null, "json",
                null, null, null, REGION);

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        String body = messages.get(0).getBody();
        assertTrue(body.contains("\"Message\":\"hi sqs\""),
                "SNS envelope should carry the resolved sqs payload, got: " + body);
        assertFalse(body.contains("\\\"default\\\""),
                "SNS envelope should not carry the raw json structure, got: " + body);
    }

    @Test
    void publish_jsonStructure_fallsBackToDefaultWhenProtocolKeyAbsent() {
        String queueUrl = subscribeQueue("fallback-queue", Map.of("RawMessageDelivery", "true"));

        snsService.publish(topic("alerts"), null, null,
                "{\"default\":\"hello\",\"GCM\":\"push only\"}", null, "json",
                null, null, null, REGION);

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        assertEquals("hello", messages.get(0).getBody());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"default\":\"hi\",\"sqs\":42}|42",
            "{\"default\":42}|42",
            "{\"default\":1.50}|1.50",
            "{\"default\":1e2}|1e2",
            "{\"default\":true}|true",
            "{\"default\":null}|null",
            "{\"default\":\"hi\",\"sqs\":null}|hi",
            "{\"default\":\"hi\",\"sqs\":{\"a\":1}}|hi",
            "{\"default\":\"hi\",\"sqs\":[1]}|hi",
            "{\"default\":\"hi\",\"SQS\":\"upper\"}|upper",
            "{\"DEFAULT\":\"hi\"}|hi",
            "{\"default\":\"first\",\"default\":\"second\"}|second",
            "{\"default\":\"hi\",\"sqs\":\"a\",\"sqs\":{}}|a"})
    void publish_jsonStructure_deliversScalarsAsSourceText(String message, String expected) {
        String queueUrl = subscribeQueue("scalar-queue", Map.of("RawMessageDelivery", "true"));

        snsService.publish(topic("alerts"), null, null, message, null, "json", null, null, null, REGION);

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        assertEquals(expected, messages.get(0).getBody());
    }

    @Test
    void publish_upperCaseJsonStructure_isCheckedAndDeliveredWhole() {
        String queueUrl = subscribeQueue("upper-queue", Map.of("RawMessageDelivery", "true"));
        String message = "{\"default\":\"hi\",\"sqs\":\"sqs\"}";

        snsService.publish(topic("alerts"), null, null, message, null, "JSON", null, null, null, REGION);

        assertEquals(message, sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION).get(0).getBody());
        AwsException e = assertThrows(AwsException.class, () -> snsService.publish(
                topic("other"), null, null, "{\"sqs\":\"x\"}", null, "JSON", null, null, null, REGION));
        assertEquals("Invalid parameter: Message Structure - No default entry in JSON message body", e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"default\":{\"a\":1}}|Invalid parameter: Message Structure - No default entry in JSON message body",
            "{\"default\":[1]}|Invalid parameter: Message Structure - No default entry in JSON message body",
            "[1]|Invalid parameter: Message Structure - No default entry in JSON message body",
            "' '|Invalid parameter: Message Structure - No default entry in JSON message body",
            "42|Invalid parameter: Message Structure - Failed to parse JSON",
            "\"x\"|Invalid parameter: Message Structure - Failed to parse JSON",
            "null|Invalid parameter: Message Structure - Failed to parse JSON",
            "{\"default\":\"a\"} x|Invalid parameter: Message Structure - JSON message body failed to parse",
            "{\"default\":|Invalid parameter: Message Structure - JSON message body failed to parse",
            "not json|Invalid parameter: Message Structure - JSON message body failed to parse"})
    void publish_jsonStructure_refusesWithAwsText(String message, String expected) {
        String topicArn = topic("alerts");

        AwsException e = assertThrows(AwsException.class, () -> snsService.publish(
                topicArn, null, null, message, null, "json", null, null, null, REGION));

        assertEquals("InvalidParameter", e.getErrorCode());
        assertEquals(expected, e.getMessage());
    }

    @Test
    void publish_withoutJsonStructure_deliversRawMessageUnchanged() {
        String queueUrl = subscribeQueue("plain-queue", Map.of("RawMessageDelivery", "true"));

        snsService.publish(topic("alerts"), null, null,
                "{\"default\":\"hello\",\"sqs\":\"hi sqs\"}", null, null,
                null, null, null, REGION);

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        assertEquals("{\"default\":\"hello\",\"sqs\":\"hi sqs\"}", messages.get(0).getBody());
    }

    @Test
    void publish_jsonStructure_resolvesPerProtocolForSqsAndPlatformEndpointOnSameTopic() {
        String topicArn = topic("mixed");
        String queueUrl = subscribeQueueTo(topicArn, "mixed-queue", Map.of("RawMessageDelivery", "true"));

        PlatformApplication app = snsService.createPlatformApplication("android-app", "GCM", Map.of(), REGION);
        PlatformEndpoint device = snsService.createPlatformEndpoint(app.getArn(), "fcm-token", null, Map.of(), REGION);
        snsService.subscribe(topicArn, "application", device.getArn(), REGION, Map.of());

        snsService.publish(topicArn, null, null,
                "{\"default\":\"hello\",\"sqs\":\"hi sqs\",\"GCM\":\"hi device\"}", null, "json",
                null, null, null, REGION);

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        assertEquals("hi sqs", messages.get(0).getBody());

        List<PushNotification> captured = snsService.peekPushNotifications(device.getArn());
        assertEquals(1, captured.size());
        assertEquals("hi device", captured.get(0).payload());
    }

    private String topic(String name) {
        return snsService.createTopic(name, null, null, REGION).getTopicArn();
    }

    private String subscribeQueue(String queueName, Map<String, String> attributes) {
        return subscribeQueueTo(topic("alerts"), queueName, attributes);
    }

    private String subscribeQueueTo(String topicArn, String queueName, Map<String, String> attributes) {
        sqsService.createQueue(queueName, Map.of(), REGION);
        String queueArn = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queueName;
        snsService.subscribe(topicArn, "sqs", queueArn, REGION, attributes);
        return BASE_URL + "/" + ACCOUNT + "/" + queueName;
    }
}
