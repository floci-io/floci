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

    private static String createQueue(SqsClient sqs, String name) {
        return sqs.createQueue(r -> r.queueName(name)).queueUrl();
    }

    private static String queueArn(SqsClient sqs, String queueUrl) {
        return sqs.getQueueAttributes(r -> r.queueUrl(queueUrl).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    @Test
    void anotherAccountCanSubscribeItsQueueToATopicAndReceiveWhatTheOwnerPublishes() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SqsClient subscriberSqs = AwsTestClients.create(SqsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-sub-" + suffix)).topicArn();
            String queueUrl = createQueue(subscriberSqs, "xacct-sub-" + suffix);
            String queueArn = queueArn(subscriberSqs, queueUrl);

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
            String queueUrl = createQueue(subscriberSqs, "xacct-owner-" + suffix);
            String queueArn = queueArn(subscriberSqs, queueUrl);

            subscriberSns.subscribe(r -> r.topicArn(topicArn).protocol("sqs").endpoint(queueArn));

            assertEquals(List.of(SUBSCRIBER), ownerSns.listSubscriptionsByTopic(r -> r.topicArn(topicArn))
                    .subscriptions().stream().map(s -> s.owner()).toList());
        }
    }

    @Test
    void anotherTenantsQueueIsSubscribedPendingItsOwnersConfirmation() throws Exception {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SnsClient tenantSns = AwsTestClients.create(SnsClient.builder(), OTHER_TENANT, Region.US_EAST_1);
             SqsClient tenantSqs = AwsTestClients.create(SqsClient.builder(), OTHER_TENANT, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-aim-" + suffix)).topicArn();
            String tenantQueueUrl = createQueue(tenantSqs, "xacct-aim-" + suffix);
            String tenantQueueArn = queueArn(tenantSqs, tenantQueueUrl);

            String subscriptionArn = subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint(tenantQueueArn)
                            .returnSubscriptionArn(true)).subscriptionArn();

            assertEquals("true", subscriberSns.getSubscriptionAttributes(r -> r.subscriptionArn(subscriptionArn))
                    .attributes().get("PendingConfirmation"));
            ownerSns.publish(r -> r.topicArn(topicArn).message("before-confirmation"));
            List<Message> received = tenantSqs.receiveMessage(r -> r.queueUrl(tenantQueueUrl)
                    .maxNumberOfMessages(10).waitTimeSeconds(2)).messages();
            assertEquals(1, received.size());
            ObjectMapper mapper = new ObjectMapper();
            assertEquals("SubscriptionConfirmation", mapper.readTree(received.get(0).body()).path("Type").asString());
            String token = mapper.readTree(received.get(0).body()).path("Token").asString();

            tenantSns.confirmSubscription(r -> r.topicArn(topicArn).token(token));
            ownerSns.publish(r -> r.topicArn(topicArn).message("after-confirmation"));

            List<String> delivered = tenantSqs.receiveMessage(r -> r.queueUrl(tenantQueueUrl)
                    .maxNumberOfMessages(10).waitTimeSeconds(2)).messages().stream()
                    .map(m -> mapper.readTree(m.body()).path("Message").asString()).toList();
            assertEquals(List.of("after-confirmation"), delivered);
        }
    }

    @Test
    void aSubscriptionToAForeignTopicCannotNameAnotherAccountsLambdaOrDeadLetterQueueOrAMalformedEndpoint() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SqsClient subscriberSqs = AwsTestClients.create(SqsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-refuse-" + suffix)).topicArn();
            String subscriberQueueArn = queueArn(subscriberSqs, createQueue(subscriberSqs, "xacct-own-" + suffix));
            String foreignQueueArn = "arn:aws:sqs:us-east-1:" + OTHER_TENANT + ":elsewhere";
            String redrive = "{\"deadLetterTargetArn\":\"" + foreignQueueArn + "\"}";

            assertEquals(403, assertThrows(SnsException.class, () -> subscriberSns.subscribe(r -> r.topicArn(topicArn)
                    .protocol("lambda").endpoint("arn:aws:lambda:us-east-1:" + OTHER_TENANT + ":function:f")))
                    .statusCode());
            assertEquals(403, assertThrows(SnsException.class, () -> subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint("arn:aws:sqs"))).statusCode());
            assertEquals(403, assertThrows(SnsException.class, () -> subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint(subscriberQueueArn)
                            .attributes(Map.of("RedrivePolicy", redrive)))).statusCode());
            assertEquals(403, assertThrows(SnsException.class, () -> subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("http").endpoint("http://127.0.0.1:9/hook")
                            .attributes(Map.of("RedrivePolicy", redrive)))).statusCode());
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
                    .endpoint("http://127.0.0.1:" + webhook.getAddress().getPort() + "/hook")
                    .returnSubscriptionArn(true)).subscriptionArn();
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
            String queueUrl = createQueue(subscriberSqs, "xacct-manage-" + suffix);
            String queueArn = queueArn(subscriberSqs, queueUrl);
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

    @Test
    void aSubscriberCannotClearThePendingConfirmationOfAnotherAccountsQueue() {
        try (SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SqsClient tenantSqs = AwsTestClients.create(SqsClient.builder(), OTHER_TENANT, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String ownTopicArn = subscriberSns.createTopic(r -> r.name("xacct-own-topic-" + suffix)).topicArn();
            String tenantQueueUrl = createQueue(tenantSqs, "xacct-pending-" + suffix);

            String subscriptionArn = subscriberSns.subscribe(r -> r.topicArn(ownTopicArn).protocol("sqs")
                    .endpoint(queueArn(tenantSqs, tenantQueueUrl)).returnSubscriptionArn(true)).subscriptionArn();

            assertEquals("true", subscriberSns.getSubscriptionAttributes(r -> r.subscriptionArn(subscriptionArn))
                    .attributes().get("PendingConfirmation"));
            assertEquals(400, assertThrows(SnsException.class, () -> subscriberSns.setSubscriptionAttributes(
                    r -> r.subscriptionArn(subscriptionArn).attributeName("PendingConfirmation")
                            .attributeValue("false"))).statusCode());
            subscriberSns.publish(r -> r.topicArn(ownTopicArn).message("must-wait"));
            List<Message> received = tenantSqs.receiveMessage(r -> r.queueUrl(tenantQueueUrl)
                    .maxNumberOfMessages(10).waitTimeSeconds(1)).messages();
            assertEquals(1, received.size());
            assertEquals("SubscriptionConfirmation", new ObjectMapper().readTree(received.get(0).body())
                    .path("Type").asString());
        }
    }

    @Test
    void aTopicOwnerCannotDeadLetterIntoAnotherAccountsQueueEitherOnSubscribeOrOnUpdate() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SqsClient ownerSqs = AwsTestClients.create(SqsClient.builder(), TOPIC_OWNER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-dlq-" + suffix)).topicArn();
            String ownQueueArn = queueArn(ownerSqs, createQueue(ownerSqs, "xacct-dlq-own-" + suffix));
            String redrive = "{\"deadLetterTargetArn\":\"arn:aws:sqs:us-east-1:" + OTHER_TENANT + ":victim\"}";

            assertEquals(403, assertThrows(SnsException.class, () -> ownerSns.subscribe(r -> r.topicArn(topicArn)
                    .protocol("sqs").endpoint(ownQueueArn).attributes(Map.of("RedrivePolicy", redrive))))
                    .statusCode());
            String subscriptionArn = ownerSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint(ownQueueArn)).subscriptionArn();
            assertEquals(403, assertThrows(SnsException.class, () -> ownerSns.setSubscriptionAttributes(
                    r -> r.subscriptionArn(subscriptionArn).attributeName("RedrivePolicy").attributeValue(redrive)))
                    .statusCode());
        }
    }

    @Test
    void aQueueUrlWithAPathPrefixIsStillAnotherAccountsQueueAndPendsItsOwnersConfirmation() {
        try (SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1);
             SqsClient tenantSqs = AwsTestClients.create(SqsClient.builder(), OTHER_TENANT, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String ownTopicArn = subscriberSns.createTopic(r -> r.name("xacct-prefix-" + suffix)).topicArn();
            String tenantQueueUrl = createQueue(tenantSqs, "xacct-prefix-" + suffix);
            String prefixedUrl = tenantQueueUrl.replace("/" + OTHER_TENANT + "/", "/sqs/" + OTHER_TENANT + "/");

            String subscriptionArn = subscriberSns.subscribe(
                    r -> r.topicArn(ownTopicArn).protocol("sqs").endpoint(prefixedUrl)
                            .returnSubscriptionArn(true)).subscriptionArn();

            assertEquals("true", subscriberSns.getSubscriptionAttributes(r -> r.subscriptionArn(subscriptionArn))
                    .attributes().get("PendingConfirmation"));
        }
    }

    @Test
    void anEndpointThatNamesOneAccountButDeliversToAnotherStillPendsConfirmation() {
        try (SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String ownTopicArn = subscriberSns.createTopic(r -> r.name("xacct-crafted-" + suffix)).topicArn();
            String craftedArn = "arn:aws:sqs:us-east-1:" + SUBSCRIBER + ":" + OTHER_TENANT + "/victim";
            String schemeless = SUBSCRIBER + "/x/" + OTHER_TENANT + "/victim";

            for (String endpoint : List.of(craftedArn, schemeless)) {
                String subscriptionArn = subscriberSns.subscribe(
                        r -> r.topicArn(ownTopicArn).protocol("sqs").endpoint(endpoint)
                                .returnSubscriptionArn(true)).subscriptionArn();

                assertEquals("true", subscriberSns.getSubscriptionAttributes(
                        r -> r.subscriptionArn(subscriptionArn)).attributes().get("PendingConfirmation"));
            }
        }
    }

    @Test
    void aBareQueueNameOnAForeignTopicPendsConfirmationBecauseDeliveryRunsAsTheTopicOwner() {
        try (SnsClient ownerSns = AwsTestClients.create(SnsClient.builder(), TOPIC_OWNER, Region.US_EAST_1);
             SnsClient subscriberSns = AwsTestClients.create(SnsClient.builder(), SUBSCRIBER, Region.US_EAST_1)) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String topicArn = ownerSns.createTopic(r -> r.name("xacct-bare-" + suffix)).topicArn();

            String subscriptionArn = subscriberSns.subscribe(
                    r -> r.topicArn(topicArn).protocol("sqs").endpoint("victim")
                            .returnSubscriptionArn(true)).subscriptionArn();

            assertEquals("true", subscriberSns.getSubscriptionAttributes(r -> r.subscriptionArn(subscriptionArn))
                    .attributes().get("PendingConfirmation"));
        }
    }
}
