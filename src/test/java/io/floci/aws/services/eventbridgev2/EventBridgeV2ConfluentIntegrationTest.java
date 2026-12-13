package io.floci.aws.services.eventbridgev2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.ConnectionAuthorizationType;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.InternalException;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsRequestEntry;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsResponse;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.UUID;

import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.createBus;
import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.rootClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class EventBridgeV2ConfluentIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGISTRY = "https://localhost:9";
    private static final byte[] SHORT = {0, 0, 0, 1};
    private static final byte[] MAGIC = {3, 0, 0, 0, 1};
    private static final byte[] OLD_ID = {0, -1, -1, -1, -1, 2};

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aConnectionOfAnotherAccountOrRegionIsRefusedPerEntry() {
        try (EventBridgeV2Client events = rootClient()) {
            String bus = createBus(cleanup, events, "v2-confluent-arn-" + suffix());

            PutRawEventsResponse otherAccount = put(events, bus, REGISTRY,
                    "arn:aws:events:us-east-1:111111111111:connection/c/abc", SHORT);
            PutRawEventsResponse otherRegion = put(events, bus, REGISTRY,
                    "arn:aws:events:eu-west-1:000000000000:connection/c/abc", SHORT);
            PutRawEventsResponse both = put(events, bus, REGISTRY,
                    "arn:aws:events:eu-west-1:111111111111:connection/c/abc", SHORT);

            assertEquals("ConnectionArn must belong to the calling account", message(otherAccount, 0));
            assertEquals("Cross-region ConnectionArn not supported. Expected region: us-east-1",
                    message(otherRegion, 0));
            assertEquals("ConnectionArn must belong to the calling account", message(both, 0));
        }
    }

    @Test
    void aShortPayloadAndAWrongMagicByteAreRefusedPerEntry() {
        try (EventBridgeV2Client events = rootClient()) {
            String bus = createBus(cleanup, events, "v2-confluent-wire-" + suffix());
            String connection = "arn:aws:events:us-east-1:000000000000:connection/missing/abc";

            PutRawEventsResponse published = put(events, bus, REGISTRY, connection, SHORT, MAGIC);

            assertEquals(2, published.failedEntryCount());
            assertEquals("Malformed Confluent wire format: payload shorter than header", message(published, 0));
            assertEquals("Malformed Confluent wire format: unexpected magic byte 3", message(published, 1));
        }
    }

    @Test
    void aConnectionThatDoesNotExistIsAccessDenied() {
        try (EventBridgeV2Client events = rootClient()) {
            String bus = createBus(cleanup, events, "v2-confluent-missing-" + suffix());
            String connection = "arn:aws:events:us-east-1:000000000000:connection/missing/abc";

            PutRawEventsResponse published = put(events, bus, REGISTRY, connection, OLD_ID);

            assertEquals("Access denied to schema registry for schema: -1", message(published, 0));
        }
    }

    @Test
    void aRegistryThatCannotBeReachedFailsTheWholeRequest() throws Exception {
        String name = "v2-confluent-conn-" + suffix();
        int port;
        try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        try (EventBridgeClient classic = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT,
                Region.US_EAST_1);
             EventBridgeV2Client events = rootClient()) {
            String connection = classic.createConnection(request -> request.name(name)
                    .authorizationType(ConnectionAuthorizationType.API_KEY)
                    .authParameters(auth -> auth.apiKeyAuthParameters(key -> key.apiKeyName("x-api-key")
                            .apiKeyValue("secret")))).connectionArn();
            cleanup.register(() -> {
                try (EventBridgeClient client = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT,
                        Region.US_EAST_1)) {
                    client.deleteConnection(request -> request.name(name));
                }
            });
            String bus = createBus(cleanup, events, "v2-confluent-down-" + suffix());

            InternalException failed = assertThrows(InternalException.class,
                    () -> put(events, bus, "https://localhost:" + port, connection, OLD_ID));

            assertEquals(500, failed.statusCode());
        }
    }

    private static PutRawEventsResponse put(EventBridgeV2Client events, String bus, String registryUri,
                                            String connectionArn, byte[]... payloads) {
        PutRawEventsRequestEntry[] entries = new PutRawEventsRequestEntry[payloads.length];
        for (int i = 0; i < payloads.length; i++) {
            entries[i] = PutRawEventsRequestEntry.builder().data(SdkBytes.fromByteArray(payloads[i]))
                    .systemMetadata(system -> system.contentType("application/avro")).build();
        }
        return events.putRawEvents(request -> request.eventBusArn(bus)
                .schemaRegistryConfiguration(registry -> registry.registryUri(registryUri)
                        .confluentPublicRegistryConfiguration(confluent -> confluent.connectionArn(connectionArn)))
                .entries(entries));
    }

    private static String message(PutRawEventsResponse response, int index) {
        assertEquals("ValidationError", response.entries().get(index).errorCode());
        return response.entries().get(index).errorMessage();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
