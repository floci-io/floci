package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.InvalidInputException;
import software.amazon.awssdk.services.eventbridgev2.model.PutEventsResponse;
import software.amazon.awssdk.services.eventbridgev2.model.ResumePosition;
import software.amazon.awssdk.services.eventbridgev2.model.StartingPosition;
import software.amazon.awssdk.services.eventbridgev2.model.SubscriberState;
import software.amazon.awssdk.services.eventbridgev2.model.TransformerType;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EventBridgeV2ReplayIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";

    @Test
    void aHorizonSubscriberReceivesEarlierEventsAsReplayAndLaterOnesAsLive() {
        String suffix = Long.toString(System.nanoTime(), 36);
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-replay-" + suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String bus = events.createEventBus(request -> request.name("v2-replay-" + suffix)).eventBusArn();
            String subscriber = null;
            try {
                PutEventsResponse earlier = events.putEvents(request -> request.eventBusArn(bus).entries(
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-1\"}"),
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-2\"}")));
                assertEquals(0, earlier.failedEntryCount());

                subscriber = events.createSubscriber(request -> request.name("replayer").eventBusArn(bus)
                        .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                        .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA))
                        .startingPosition(StartingPosition.POINT_IN_TIME)
                        .pointInTimeConfiguration(point -> point.pointType("HORIZON"))).subscriberArn();

                List<JsonNode> replayed = new ArrayList<>();
                await().atMost(Duration.ofSeconds(10)).until(() -> {
                    replayed.addAll(bodies(sqs, queueUrl));
                    return replayed.size() >= 2;
                });
                assertEquals(2, replayed.size());
                for (int i = 0; i < 2; i++) {
                    assertEquals("REPLAY", replayed.get(i).path("SystemMetadata").path("aws:DeliveryType").asString());
                    assertEquals(earlier.entries().get(i).eventId(),
                            replayed.get(i).path("SystemMetadata").path("aws:EventId").asString());
                }

                events.putEvents(request -> request.eventBusArn(bus).entries(
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-3\"}")));

                List<JsonNode> later = new ArrayList<>();
                await().atMost(Duration.ofSeconds(10)).until(() -> {
                    later.addAll(bodies(sqs, queueUrl));
                    return !later.isEmpty();
                });
                assertEquals(1, later.size());
                assertEquals("LIVE", later.getFirst().path("SystemMetadata").path("aws:DeliveryType").asString());
                assertEquals("o-3", later.getFirst().path("Data").path("detail").path("id").asString());
            } finally {
                if (subscriber != null) {
                    String arn = subscriber;
                    events.deleteSubscriber(request -> request.subscriberArn(arn));
                }
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    @Test
    void aResumedSubscriberReceivesTheEventsPublishedWhileStoppedAsLive() {
        String suffix = Long.toString(System.nanoTime(), 36);
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-resume-" + suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String bus = events.createEventBus(request -> request.name("v2-resume-" + suffix)).eventBusArn();
            String subscriber = null;
            try {
                subscriber = events.createSubscriber(request -> request.name("resumer").eventBusArn(bus)
                        .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                        .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA))).subscriberArn();
                String arn = subscriber;
                events.updateSubscriber(request -> request.subscriberArn(arn).state(SubscriberState.STOPPED));
                events.putEvents(request -> request.eventBusArn(bus).entries(
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-1\"}"),
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-2\"}")));

                InvalidInputException refused = assertThrows(InvalidInputException.class,
                        () -> events.updateSubscriber(request -> request.subscriberArn(arn)
                                .resumePosition(ResumePosition.LAST_PROCESSED)));
                assertEquals(400, refused.statusCode());
                assertEquals("ResumePosition may only be provided on an UpdateSubscriber call that transitions State "
                        + "from STOPPED to RUNNING", refused.awsErrorDetails().errorMessage());

                events.updateSubscriber(request -> request.subscriberArn(arn).state(SubscriberState.RUNNING));

                List<JsonNode> resumed = new ArrayList<>();
                await().atMost(Duration.ofSeconds(10)).until(() -> {
                    resumed.addAll(bodies(sqs, queueUrl));
                    return resumed.size() >= 2;
                });
                assertEquals(2, resumed.size());
                for (int i = 0; i < 2; i++) {
                    assertEquals("LIVE", resumed.get(i).path("SystemMetadata").path("aws:DeliveryType").asString());
                    assertEquals("o-" + (i + 1), resumed.get(i).path("Data").path("detail").path("id").asString());
                }
            } finally {
                if (subscriber != null) {
                    String arn = subscriber;
                    events.deleteSubscriber(request -> request.subscriberArn(arn));
                }
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    @Test
    void aStartingPointInTheFutureIsRefused() {
        String suffix = Long.toString(System.nanoTime(), 36);
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-replay-bad-" + suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String bus = events.createEventBus(request -> request.name("v2-replay-bad-" + suffix)).eventBusArn();
            try {
                InvalidInputException refused = assertThrows(InvalidInputException.class,
                        () -> events.createSubscriber(request -> request.name("future").eventBusArn(bus)
                                .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                                .startingPosition(StartingPosition.POINT_IN_TIME)
                                .pointInTimeConfiguration(point -> point.pointType("TIMESTAMP")
                                        .startingPoint(Instant.now().plus(Duration.ofHours(1))))));
                assertEquals(400, refused.statusCode());
                assertTrue(refused.getMessage().contains("must not be in the future"), refused.getMessage());
            } finally {
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    private static List<JsonNode> bodies(SqsClient sqs, String queueUrl) {
        List<JsonNode> bodies = new ArrayList<>();
        for (Message message : sqs.receiveMessage(request -> request.queueUrl(queueUrl).maxNumberOfMessages(10)
                .waitTimeSeconds(0)).messages()) {
            bodies.add(MAPPER.readTree(message.body()));
            sqs.deleteMessage(request -> request.queueUrl(queueUrl).receiptHandle(message.receiptHandle()));
        }
        return bodies;
    }

    private static EventBridgeV2Client events() {
        return EventBridgeV2Client.builder()
                .endpointOverride(endpoint())
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static SqsClient sqs() {
        return SqsClient.builder()
                .endpointOverride(endpoint())
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static URI endpoint() {
        return URI.create("http://localhost:" + RestAssured.port);
    }
}
