package io.floci.aws.services.eventbridgev2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.EventBridgeV2Exception;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class EventBridgeV2SdkFixture {
    private static final String ACCOUNT = "000000000000";

    private EventBridgeV2SdkFixture() {
    }

    static EventBridgeV2Client rootClient() {
        return AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    static String createBus(PartitionCleanup cleanup, EventBridgeV2Client events, String name) {
        String bus = events.createEventBus(request -> request.name(name)).eventBusArn();
        cleanup.register(() -> {
            try (EventBridgeV2Client client = rootClient()) {
                client.deleteEventBus(request -> request.eventBusArn(bus));
            }
        });
        return bus;
    }

    static void assertDenied(Supplier<?> call) {
        EventBridgeV2Exception exception = assertThrows(EventBridgeV2Exception.class, call::get);
        assertEquals("AccessDeniedException", exception.awsErrorDetails().errorCode());
    }
}
