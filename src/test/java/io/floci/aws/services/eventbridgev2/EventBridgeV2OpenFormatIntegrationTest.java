package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridgev2.OpenFormatDecoderTest.Vector;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.InvalidInputException;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsRequestEntry;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsResponse;
import software.amazon.awssdk.services.eventbridgev2.model.TransformerType;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.Compatibility;
import software.amazon.awssdk.services.glue.model.DataFormat;
import software.amazon.awssdk.services.glue.model.RegistryId;
import software.amazon.awssdk.services.glue.model.SchemaId;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.DeflaterOutputStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class EventBridgeV2OpenFormatIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final Vector AVRO_RECORD = OpenFormatDecoderTest.vector("AVRO_RECORD");
    private static final Vector PROTO_ORDER = OpenFormatDecoderTest.vector("PROTO_ORDER");

    @Test
    void avroAndProtobufEntriesAreDecodedAndAnUnknownSchemaIsRefusedAlone() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String registryName = "v2-registry-" + suffix;
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs(); GlueClient glue = glue()) {
            String registryArn = glue.createRegistry(request -> request.registryName(registryName)).registryArn();
            String avroId = createSchema(glue, registryName, "avro", DataFormat.AVRO, AVRO_RECORD.schema());
            String protoId = createSchema(glue, registryName, "proto", DataFormat.PROTOBUF, PROTO_ORDER.schema());
            String unknownId = UUID.randomUUID().toString();
            String rawUrl = sqs.createQueue(request -> request.queueName("v2-open-raw-" + suffix)).queueUrl();
            String metaUrl = sqs.createQueue(request -> request.queueName("v2-open-meta-" + suffix)).queueUrl();
            String bus = events.createEventBus(request -> request.name("v2-open-" + suffix)).eventBusArn();
            String raw = events.createSubscriber(request -> request.name("raw").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn(sqs, rawUrl)).roleArn(ROLE))
                    .transformer(transformer -> transformer.type(TransformerType.RAW))).subscriberArn();
            String meta = events.createSubscriber(request -> request.name("meta").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn(sqs, metaUrl)).roleArn(ROLE))
                    .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA))).subscriberArn();
            try {
                PutRawEventsResponse published = events.putRawEvents(request -> request.eventBusArn(bus)
                        .schemaRegistryConfiguration(registry -> registry.registryUri(registryArn)).entries(
                                entry(avroId, AVRO_RECORD, "application/avro"),
                                entry(protoId, PROTO_ORDER, "application/protobuf"),
                                entry(unknownId, AVRO_RECORD, "application/avro")));

                assertEquals(1, published.failedEntryCount());
                assertEquals("ValidationError", published.entries().get(2).errorCode());
                assertEquals("Schema not found in registry: " + unknownId, published.entries().get(2).errorMessage());
                assertNotNull(published.entries().get(0).eventId());
                Set<String> rawBodies = await().atMost(Duration.ofSeconds(10)).until(() -> receive(sqs, rawUrl),
                        found -> found.size() == 2).stream().map(Message::body).collect(Collectors.toSet());
                assertEquals(Set.of(AVRO_RECORD.expected(), PROTO_ORDER.expected()), rawBodies);
                List<Message> withMetadata = await().atMost(Duration.ofSeconds(10)).until(() -> receive(sqs, metaUrl),
                        found -> found.size() == 2);
                for (Message message : withMetadata) {
                    JsonNode system = MAPPER.readTree(message.body()).path("SystemMetadata");
                    boolean avro = "application/avro".equals(system.path("ContentType").asString());
                    assertEquals(avro ? avroId : protoId, system.path("aws:SchemaId").asString());
                    assertEquals("Glue", system.path("aws:RegistryType").asString());
                    List<String> keys = new ArrayList<>();
                    system.propertyNames().forEach(keys::add);
                    assertEquals(List.of("EventGroupId", "DeduplicationId", "ContentType", "aws:IngestionTime",
                            "aws:SchemaId", "aws:RegistryType", "aws:EventId", "aws:SequenceNumber",
                            "aws:DeliveryType"), keys);
                }
            } finally {
                events.deleteSubscriber(request -> request.subscriberArn(raw));
                events.deleteSubscriber(request -> request.subscriberArn(meta));
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(rawUrl));
                sqs.deleteQueue(request -> request.queueUrl(metaUrl));
                glue.deleteSchema(request -> request.schemaId(SchemaId.builder().registryName(registryName)
                        .schemaName("avro").build()));
                glue.deleteSchema(request -> request.schemaId(SchemaId.builder().registryName(registryName)
                        .schemaName("proto").build()));
                glue.deleteRegistry(request -> request.registryId(RegistryId.builder().registryName(registryName)
                        .build()));
            }
        }
    }

    @Test
    void aRecordInflatingPastTheLimitFailsTheWholeRequest() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        UUID id = UUID.randomUUID();
        compressed.write(ByteBuffer.allocate(18).put((byte) 3).put((byte) 5).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).array());
        try (DeflaterOutputStream zlib = new DeflaterOutputStream(compressed)) {
            zlib.write(new byte[2 * 1_048_576]);
        }
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String url = sqs.createQueue(request -> request.queueName("v2-open-big-" + suffix)).queueUrl();
            String bus = events.createEventBus(request -> request.name("v2-open-big-" + suffix)).eventBusArn();
            String raw = events.createSubscriber(request -> request.name("raw").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn(sqs, url)).roleArn(ROLE))).subscriberArn();
            try {
                InvalidInputException refused = assertThrows(InvalidInputException.class,
                        () -> events.putRawEvents(request -> request.eventBusArn(bus)
                                .schemaRegistryConfiguration(registry -> registry
                                        .registryUri("arn:aws:glue:us-east-1:000000000000:registry/none"))
                                .entries(json("\"first\""), PutRawEventsRequestEntry.builder()
                                        .data(SdkBytes.fromByteArray(compressed.toByteArray()))
                                        .systemMetadata(system -> system.contentType("application/avro")).build())));
                assertEquals(400, refused.statusCode());
                assertEquals("Total size of the entries in the request is over the limit.",
                        refused.awsErrorDetails().errorMessage());

                events.putRawEvents(request -> request.eventBusArn(bus).entries(json("\"after\"")));
                Set<String> bodies = await().atMost(Duration.ofSeconds(10)).until(() -> receive(sqs, url).stream()
                        .map(Message::body).collect(Collectors.toSet()), found -> found.contains("\"after\""));
                assertEquals(Set.of("\"after\""), bodies);
            } finally {
                events.deleteSubscriber(request -> request.subscriberArn(raw));
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(url));
            }
        }
    }

    private static PutRawEventsRequestEntry json(String text) {
        return PutRawEventsRequestEntry.builder().data(SdkBytes.fromUtf8String(text))
                .systemMetadata(system -> system.contentType("application/json")).build();
    }

    private static String createSchema(GlueClient glue, String registry, String name, DataFormat format,
                                       String definition) {
        return glue.createSchema(request -> request.registryId(RegistryId.builder().registryName(registry).build())
                .schemaName(name).dataFormat(format).compatibility(Compatibility.NONE).schemaDefinition(definition))
                .schemaVersionId();
    }

    private static PutRawEventsRequestEntry entry(String schemaVersionId, Vector vector, String contentType) {
        UUID id = UUID.fromString(schemaVersionId);
        byte[] body = HexFormat.of().parseHex(vector.bodyHex());
        byte[] data = ByteBuffer.allocate(18 + body.length).put((byte) 3).put((byte) 0)
                .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).put(body).array();
        return PutRawEventsRequestEntry.builder().data(SdkBytes.fromByteArray(data))
                .systemMetadata(system -> system.contentType(contentType)).build();
    }

    private static List<Message> receive(SqsClient sqs, String queueUrl) {
        return sqs.receiveMessage(request -> request.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(0)
                .visibilityTimeout(0)).messages();
    }

    private static String queueArn(SqsClient sqs, String queueUrl) {
        return sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    private static EventBridgeV2Client events() {
        return EventBridgeV2Client.builder().endpointOverride(endpoint())
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static SqsClient sqs() {
        return SqsClient.builder().endpointOverride(endpoint())
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static GlueClient glue() {
        return GlueClient.builder().endpointOverride(endpoint())
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static URI endpoint() {
        return URI.create("http://localhost:" + RestAssured.port);
    }
}
