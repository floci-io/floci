package io.floci.aws.services.eventbridgev2;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LocalHttpsServer;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.ConnectionAuthorizationType;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.InternalException;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsRequestEntry;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsResponse;
import software.amazon.awssdk.services.eventbridgev2.model.TransformerType;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.createBus;
import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.rootClient;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class EventBridgeV2ConfluentIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGISTRY = "https://localhost:9";
    private static final byte[] SHORT = {0, 0, 0, 1};
    private static final byte[] MAGIC = {3, 0, 0, 0, 1};
    private static final byte[] OLD_ID = {0, -1, -1, -1, -1, 2};

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String AUTHORIZATION = "Basic c3JrZXk6c3JzZWNyZXQ=";
    private static final String AVRO_SCHEMA = "{\"type\":\"record\",\"name\":\"Order\",\"namespace\":\"ex\","
            + "\"fields\":[{\"name\":\"s\",\"type\":\"string\"},{\"name\":\"i\",\"type\":\"int\"}]}";
    private static final String PROTO_SCHEMA = "syntax = \"proto3\";\npackage ex;\nmessage A {\n  string a = 1;\n}\n"
            + "message B {\n  int32 b = 1;\n}\n";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    EventBridgeInvoker invoker;

    @Test
    void avroAndProtobufEntriesAreDecodedWithASchemaFromAConfluentRegistry(@TempDir Path dir) throws Exception {
        List<String> authorizations = new CopyOnWriteArrayList<>();
        List<String> paths = new CopyOnWriteArrayList<>();
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(dir.resolve("ca"));
        HttpsServer registry = LocalHttpsServer.issuedBy(ca);
        registry.createContext("/schemas/ids/", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            paths.add(exchange.getRequestURI().getPath());
            answer(exchange);
        });
        registry.start();
        try {
            HttpClient client = ContainerCaBundle.httpClientBuilder(
                    ContainerCaBundle.sslContext(ca.certificatePath())).build();
            QuarkusMock.installMockForType(new ConfluentSchemaRegistry(invoker, client),
                    ConfluentSchemaRegistry.class);
            String suffix = suffix();
            String name = "v2-confluent-ok-" + suffix;
            try (EventBridgeClient classic = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT,
                    Region.US_EAST_1);
                 EventBridgeV2Client events = rootClient();
                 SqsClient sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
                String connection = classic.createConnection(request -> request.name(name)
                        .authorizationType(ConnectionAuthorizationType.API_KEY)
                        .authParameters(auth -> auth.apiKeyAuthParameters(key -> key.apiKeyName("Authorization")
                                .apiKeyValue(AUTHORIZATION)))).connectionArn();
                cleanup.register(() -> {
                    try (EventBridgeClient deleter = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT,
                            Region.US_EAST_1)) {
                        deleter.deleteConnection(request -> request.name(name));
                    }
                });
                String bus = createBus(cleanup, events, name);
                String url = sqs.createQueue(request -> request.queueName(name)).queueUrl();
                cleanup.register(() -> {
                    try (SqsClient deleter = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
                        deleter.deleteQueue(request -> request.queueUrl(url));
                    }
                });
                String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(url)
                        .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
                String subscriber = events.createSubscriber(request -> request.name("meta").eventBusArn(bus)
                        .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                        .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA)))
                        .subscriberArn();
                cleanup.register(() -> {
                    try (EventBridgeV2Client deleter = rootClient()) {
                        deleter.deleteSubscriber(request -> request.subscriberArn(subscriber));
                    }
                });

                PutRawEventsResponse published = events.putRawEvents(request -> request.eventBusArn(bus)
                        .schemaRegistryConfiguration(configuration -> configuration
                                .registryUri("https://localhost:" + registry.getAddress().getPort())
                                .confluentPublicRegistryConfiguration(confluent -> confluent
                                        .connectionArn(connection)))
                        .entries(entry(new byte[] {0, 0, 0, 0, 1, 2, 'x', 0x0e}, "application/avro"),
                                entry(new byte[] {0, 0, 0, 0, 2, 2, 2, 8, 9}, "application/protobuf")));

                assertEquals(0, published.failedEntryCount());
                List<Message> delivered = await().atMost(Duration.ofSeconds(10)).until(() -> receive(sqs, url),
                        found -> found.size() == 2);
                JsonNode avro = null;
                JsonNode proto = null;
                for (Message message : delivered) {
                    JsonNode body = MAPPER.readTree(message.body());
                    if ("1".equals(body.path("SystemMetadata").path("aws:SchemaId").asString())) {
                        avro = body;
                    } else {
                        proto = body;
                    }
                }
                assertEquals(MAPPER.readTree("{\"s\":\"x\",\"i\":7}"), avro.path("Data"));
                assertEquals("Confluent", avro.path("SystemMetadata").path("aws:RegistryType").asString());
                assertEquals("application/avro", avro.path("SystemMetadata").path("ContentType").asString());
                assertEquals(MAPPER.readTree("{\"b\":9}"), proto.path("Data"));
                assertEquals("2", proto.path("SystemMetadata").path("aws:SchemaId").asString());
                assertEquals("Confluent", proto.path("SystemMetadata").path("aws:RegistryType").asString());
                assertEquals(List.of(AUTHORIZATION, AUTHORIZATION), authorizations);
                assertEquals(List.of("/schemas/ids/1", "/schemas/ids/2"), paths);
            }
        } finally {
            registry.stop(0);
        }
    }

    private static void answer(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = switch (path.substring(path.lastIndexOf('/') + 1)) {
            case "1" -> "{\"schema\":" + MAPPER.writeValueAsString(AVRO_SCHEMA) + "}";
            case "2" -> "{\"schemaType\":\"PROTOBUF\",\"schema\":" + MAPPER.writeValueAsString(PROTO_SCHEMA) + "}";
            default -> null;
        };
        exchange.getResponseHeaders().add("Content-Type", "application/vnd.schemaregistry.v1+json");
        byte[] bytes = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static PutRawEventsRequestEntry entry(byte[] data, String contentType) {
        return PutRawEventsRequestEntry.builder().data(SdkBytes.fromByteArray(data))
                .systemMetadata(system -> system.contentType(contentType)).build();
    }

    private static List<Message> receive(SqsClient sqs, String queueUrl) {
        return sqs.receiveMessage(request -> request.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(0)
                .visibilityTimeout(0)).messages();
    }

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
