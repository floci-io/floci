package io.floci.aws.services.eventbridgev2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.EventBridgeV2Exception;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public final class EventBridgeV2SdkFixture {
    private static final String ACCOUNT = "000000000000";

    private EventBridgeV2SdkFixture() {
    }

    public static EventBridgeV2Client rootClient() {
        return AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    public static String createBus(PartitionCleanup cleanup, EventBridgeV2Client events, String name) {
        String bus = events.createEventBus(request -> request.name(name)).eventBusArn();
        cleanup.register(() -> {
            try (EventBridgeV2Client client = rootClient()) {
                client.deleteEventBus(request -> request.eventBusArn(bus));
            }
        });
        return bus;
    }

    static List<Message> receive(SqsClient sqs, String queueUrl) {
        return await().atMost(Duration.ofSeconds(10)).until(
                () -> sqs.receiveMessage(r -> r.queueUrl(queueUrl).waitTimeSeconds(0)).messages(),
                found -> !found.isEmpty());
    }

    static void assertDenied(Supplier<?> call) {
        EventBridgeV2Exception exception = assertThrows(EventBridgeV2Exception.class, call::get);
        assertEquals("AccessDeniedException", exception.awsErrorDetails().errorCode());
        assertEquals("Access denied.", exception.awsErrorDetails().errorMessage());
    }
}
