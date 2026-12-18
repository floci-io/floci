package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsRequestEntry;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;

@QuarkusTest
class EventBridgeV2ClassicBusTargetIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";

    private static SqsClient sqs;
    private static EventBridgeClient classic;
    private static EventBridgeV2Client events;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectSpy
    EventBridgeV2Delivery delivery;

    @BeforeEach
    void openClients() {
        if (events != null) {
            return;
        }
        sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1);
        classic = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
        events = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterAll
    static void closeClients() {
        sqs.close();
        classic.close();
        events.close();
    }

    @Test
    void aPutEventsEvent_arrivesOnTheClassicBusAsAClassicEvent() {
        String suffix = suffix();
        String classicBus = classicBus("v2-classic-" + suffix);
        String queueUrl = queue("v2-classic-target-" + suffix);
        String rule = "v2-classic-rule-" + suffix;
        classic.putRule(r -> r.name(rule).eventBusName(classicBus).eventPattern("{\"account\":[\"" + ACCOUNT + "\"]}"));
        cleanup.register(() -> classic.deleteRule(r -> r.name(rule).eventBusName(classicBus)));
        classic.putTargets(r -> r.rule(rule).eventBusName(classicBus).targets(t -> t.id("1").arn(queueArn(queueUrl))));
        cleanup.register(() -> classic.removeTargets(r -> r.rule(rule).eventBusName(classicBus).ids("1")));
        String v2Bus = v2Bus("v2-classic-source-" + suffix);
        subscribe(v2Bus, "arn:aws:events:us-east-1:" + ACCOUNT + ":event-bus/" + classicBus, null, 0);

        String sent = events.putEvents(r -> r.eventBusArn(v2Bus).entries(entry -> entry.source("com.shop")
                .detailType("Order Placed").detail("{\"id\":\"o-1\"}").resources("arn:aws:s3:::bucket"))).entries()
                .getFirst().eventId();

        JsonNode delivered = json(receive(queueUrl).getFirst().body());
        assertEquals("com.shop", delivered.path("source").asString());
        assertEquals("Order Placed", delivered.path("detail-type").asString());
        assertEquals("o-1", delivered.at("/detail/id").asString());
        assertEquals("arn:aws:s3:::bucket", delivered.at("/resources/0").asString());
        assertNotEquals(sent, delivered.path("id").asString());
    }

    @Test
    void aPutRawEventsEvent_isDeadLetteredAsInvalidArgument() {
        String suffix = suffix();
        String classicBus = classicBus("v2-classic-raw-" + suffix);
        String deadUrl = queue("v2-classic-dead-" + suffix);
        String v2Bus = v2Bus("v2-classic-raw-source-" + suffix);
        subscribe(v2Bus, "arn:aws:events:us-east-1:" + ACCOUNT + ":event-bus/" + classicBus, queueArn(deadUrl), 0);

        events.putRawEvents(r -> r.eventBusArn(v2Bus).entries(PutRawEventsRequestEntry.builder()
                .data(SdkBytes.fromUtf8String("{\"x\":1}"))
                .systemMetadata(system -> system.contentType("application/json")).build()));

        JsonNode record = json(receive(deadUrl).getFirst().body());
        assertEquals("PARTIAL_BATCH_FAILURE", record.path("errorCode").asString());
        assertEquals("The target rejected one or more batch entries. Target error codes: InvalidArgument.",
                record.path("errorMessage").asString());
    }

    @Test
    void aClassicBusThatDoesNotExist_dropsTheEventsWithoutADeadLetter() throws Exception {
        String suffix = suffix();
        String deadUrl = queue("v2-classic-missing-dead-" + suffix);
        String v2Bus = v2Bus("v2-classic-missing-source-" + suffix);
        String subscriber = subscribe(v2Bus,
                "arn:aws:events:us-east-1:" + ACCOUNT + ":event-bus/v2-classic-ghost-" + suffix, queueArn(deadUrl), 0);
        CompletableFuture<EventBridgeV2Delivery.Failure> result = new CompletableFuture<>();
        doAnswer(call -> {
            EventBridgeV2Delivery.Failure failure = (EventBridgeV2Delivery.Failure) call.callRealMethod();
            result.complete(failure);
            return failure;
        }).when(delivery).attempt(argThat(batch -> subscriber.equals(batch.subscriber().getArn())));

        events.putEvents(r -> r.eventBusArn(v2Bus).entries(entry -> entry.source("com.shop").detailType("dt")
                .detail("{}")));

        assertNull(result.get(10, TimeUnit.SECONDS));
        assertTrue(sqs.receiveMessage(r -> r.queueUrl(deadUrl).waitTimeSeconds(0)).messages().isEmpty());
    }

    private String subscribe(String v2Bus, String targetArn, String deadLetterArn, int maxRetryAttempts) {
        String arn = events.createSubscriber(r -> {
            r.name("classic-" + suffix()).eventBusArn(v2Bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(targetArn).roleArn(ROLE))
                    .retryPolicy(policy -> policy.maxRetryAttempts(maxRetryAttempts));
            if (deadLetterArn != null) {
                r.onFailureConfiguration(failure -> failure.arn(deadLetterArn));
            }
        }).subscriberArn();
        cleanup.register(() -> events.deleteSubscriber(r -> r.subscriberArn(arn)));
        return arn;
    }

    private String classicBus(String name) {
        classic.createEventBus(r -> r.name(name));
        cleanup.register(() -> classic.deleteEventBus(r -> r.name(name)));
        return name;
    }

    private String v2Bus(String name) {
        String arn = events.createEventBus(r -> r.name(name)).eventBusArn();
        cleanup.register(() -> events.deleteEventBus(r -> r.eventBusArn(arn)));
        return arn;
    }

    private String queue(String name) {
        String url = sqs.createQueue(r -> r.queueName(name)).queueUrl();
        cleanup.register(() -> sqs.deleteQueue(r -> r.queueUrl(url)));
        return url;
    }

    private static String queueArn(String queueUrl) {
        return sqs.getQueueAttributes(r -> r.queueUrl(queueUrl).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    private static List<Message> receive(String queueUrl) {
        return await().atMost(Duration.ofSeconds(10)).until(
                () -> sqs.receiveMessage(r -> r.queueUrl(queueUrl).waitTimeSeconds(0)).messages(),
                found -> !found.isEmpty());
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static JsonNode json(String value) {
        return JacksonConfig.jsonMapper().readTree(value);
    }
}
