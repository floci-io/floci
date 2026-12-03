package io.floci.aws.services.sns;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.SnsException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class SnsCrossAccountSubscribeIntegrationTest {

    private static final String TOPIC_OWNER = "730000000021";
    private static final String SUBSCRIBER = "730000000022";
    private static final String OTHER_TENANT = "730000000023";

    @Test
    void anotherAccountCanSubscribeItsQueueToATopicAndReceiveWhatTheOwnerPublishes() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SqsClient subscriberSqs = AwsTestClients.create(SqsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-sub-" + suffix)).topicArn();
            String queueUrl = subscriberSqs.createQueue(r -> r.queueName("xacct-sub-" + suffix)).queueUrl();
            String queueArn = subscriberSqs.getQueueAttributes(r -> r.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);

            String subscriptionArn = subscriberSns.subscribe(r -> r.topicArn(topicArn).protocol("sqs")
                    .endpoint(queueArn).attributes(Map.of("RawMessageDelivery", "true"))).subscriptionArn();
            ownerSns.publish(r -> r.topicArn(topicArn).message("from-the-owner"));

            List<String> bodies = subscriberSqs.receiveMessage(r -> r.queueUrl(queueUrl).maxNumberOfMessages(10)
                    .waitTimeSeconds(2)).messages().stream().map(Message::body).toList();
            assertEquals(List.of("from-the-owner"), bodies);
            assertEquals(List.of(subscriptionArn), ownerSns.listSubscriptionsByTopic(r -> r.topicArn(topicArn))
                    .subscriptions().stream().map(s -> s.subscriptionArn()).toList());
        }
    }

    @Test
    void theSubscriptionNamesTheSubscribingAccountAsItsOwner() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SqsClient subscriberSqs = AwsTestClients.create(SqsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-owner-" + suffix)).topicArn();
            String queueUrl = subscriberSqs.createQueue(r -> r.queueName("xacct-owner-" + suffix)).queueUrl();
            String queueArn = subscriberSqs.getQueueAttributes(r -> r.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);

            subscriberSns.subscribe(r -> r.topicArn(topicArn).protocol("sqs").endpoint(queueArn));

            assertEquals(List.of(SUBSCRIBER), ownerSns.listSubscriptionsByTopic(r -> r.topicArn(topicArn))
                    .subscriptions().stream().map(s -> s.owner()).toList());
        }
    }

    @Test
    void anotherTenantsQueueCannotBeNamedAsTheEndpointOfASubscriptionToAForeignTopic() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SqsClient tenantSqs = AwsTestClients.create(SqsClient.builder(), OTHER_TENANT, Region.US_EAST_1);
             SqsClient subscriberSqs = AwsTestClients.create(SqsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-aim-" + suffix)).topicArn();
            String subscriberQueueUrl = subscriberSqs.createQueue(r -> r.queueName("xacct-own-" + suffix)).queueUrl();
            String subscriberQueueArn = subscriberSqs.getQueueAttributes(r -> r.queueUrl(subscriberQueueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String tenantQueueUrl = tenantSqs.createQueue(r -> r.queueName("xacct-aim-" + suffix)).queueUrl();
            String tenantQueueArn = tenantSqs.getQueueAttributes(r -> r.queueUrl(tenantQueueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);

            SnsException refused = assertThrows(SnsException.class, () -> subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint(tenantQueueArn)));

            assertEquals(403, refused.statusCode());
            SnsException refusedByUrl = assertThrows(SnsException.class, () -> subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint(tenantQueueUrl)));
            assertEquals(403, refusedByUrl.statusCode());
            SnsException refusedTruncated = assertThrows(SnsException.class, () -> subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint("arn:aws:sqs")));
            assertEquals(403, refusedTruncated.statusCode());
            SnsException refusedDeadLetter = assertThrows(SnsException.class, () -> subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint(subscriberQueueArn)
                            .attributes(Map.of("RedrivePolicy",
                                    "{\"deadLetterTargetArn\":\"" + tenantQueueArn + "\"}"))));
            assertEquals(403, refusedDeadLetter.statusCode());
            SnsException refusedHttpDeadLetter = assertThrows(SnsException.class, () -> subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("http").endpoint("http://127.0.0.1:9/hook")
                            .attributes(Map.of("RedrivePolicy",
                                    "{\"deadLetterTargetArn\":\"" + tenantQueueArn + "\"}"))));
            assertEquals(403, refusedHttpDeadLetter.statusCode());
            ownerSns.publish(r -> r.topicArn(topicArn).message("must-not-arrive"));
            assertEquals(0, tenantSqs.receiveMessage(r -> r.queueUrl(tenantQueueUrl).waitTimeSeconds(1))
                    .messages().size());
        }
    }

    @Test
    void theSubscribingAccountCanConfirmAnHttpSubscriptionToAForeignTopic() throws Exception {
        CompletableFuture<String> confirmation = new CompletableFuture<>();
        HttpServer webhook = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        webhook.createContext("/hook", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if ("SubscriptionConfirmation".equals(
                    exchange.getRequestHeaders().getFirst("X-Amz-Sns-Message-Type"))) {
                confirmation.complete(body);
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        webhook.start();
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-confirm-"
                    + UUID.randomUUID().toString().substring(0, 8))).topicArn();

            String subscriptionArn = subscriberSns.subscribe(r -> r.topicArn(topicArn).protocol("http")
                    .endpoint("http://127.0.0.1:" + webhook.getAddress().getPort() + "/hook")).subscriptionArn();
            String token = new ObjectMapper().readTree(confirmation.get(10, TimeUnit.SECONDS)).path("Token")
                    .asString();

            String confirmed = subscriberSns.confirmSubscription(r -> r.topicArn(topicArn).token(token))
                    .subscriptionArn();

            assertEquals(subscriptionArn, confirmed);
        } finally {
            webhook.stop(0);
        }
    }

    @Test
    void theSubscribingAccountCanReadChangeAndRemoveItsSubscription() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SnsClient strangerSns = AwsTestClients.create(SnsClient.builder(), OTHER_TENANT, Region.US_EAST_1);
             SqsClient subscriberSqs = AwsTestClients.create(SqsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-manage-" + suffix)).topicArn();
            String queueUrl = subscriberSqs.createQueue(r -> r.queueName("xacct-manage-" + suffix)).queueUrl();
            String queueArn = subscriberSqs.getQueueAttributes(r -> r.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String subscriptionArn = subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint(queueArn)).subscriptionArn();

            assertEquals(SUBSCRIBER, subscriberSns.getSubscriptionAttributes(
                    r -> r.subscriptionArn(subscriptionArn)).attributes().get("Owner"));
            subscriberSns.setSubscriptionAttributes(r -> r.subscriptionArn(subscriptionArn)
                    .attributeName("RawMessageDelivery").attributeValue("true"));
            SnsException refusedRedrive = assertThrows(SnsException.class, () -> subscriberSns
                    .setSubscriptionAttributes(r -> r.subscriptionArn(subscriptionArn).attributeName("RedrivePolicy")
                            .attributeValue("{\"deadLetterTargetArn\":\"arn:aws:sqs:us-east-1:" + OTHER_TENANT
                                    + ":elsewhere\"}")));
            assertEquals(403, refusedRedrive.statusCode());
            assertThrows(SnsException.class, () -> strangerSns.unsubscribe(r -> r.subscriptionArn(subscriptionArn)));

            subscriberSns.unsubscribe(r -> r.subscriptionArn(subscriptionArn));

            assertEquals(0, ownerSns.listSubscriptionsByTopic(r -> r.topicArn(topicArn)).subscriptions().size());
        }
    }
}
