package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.AccessDeniedException;
import software.amazon.awssdk.services.eventbridgev2.model.BusState;
import software.amazon.awssdk.services.eventbridgev2.model.CreateEventBusResponse;
import software.amazon.awssdk.services.eventbridgev2.model.DeduplicationType;
import software.amazon.awssdk.services.eventbridgev2.model.DescribeEventBusResponse;
import software.amazon.awssdk.services.eventbridgev2.model.EventBusSummary;
import software.amazon.awssdk.services.eventbridgev2.model.IdempotentParameterMismatchException;
import software.amazon.awssdk.services.eventbridgev2.model.InvalidInputException;
import software.amazon.awssdk.services.eventbridgev2.model.ListEventBusesResponse;
import software.amazon.awssdk.services.eventbridgev2.model.PutEventsResponse;
import software.amazon.awssdk.services.eventbridgev2.model.PutEventsResultEntry;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceAlreadyExistsException;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eventbridgev2.model.SuccessCode;
import software.amazon.awssdk.services.eventbridgev2.model.UpdateEventBusResponse;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeyMetadata;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.cbor.CBORParser;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EventBridgeV2IntegrationTest {

    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();

    @Test
    void sdkCreatesAnEventBusAndReadsItsResponse() {
        String name = "orders-" + suffix();
        String key = "alias/orders-" + name;
        Instant before = Instant.now().minusSeconds(1);
        try (EventBridgeV2Client client = client()) {
            createKeyAlias(key);
            CreateEventBusResponse response = client.createEventBus(request -> request.name(name)
                    .description("Order events")
                    .storageConfiguration(storage -> storage.retentionPeriodInDays(30))
                    .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key))
                    .tags(Map.of("team", "orders")));

            assertTrue(response.eventBusArn().matches(
                    "arn:aws:events:us-east-1:000000000000:event-busv2/" + name + "/[a-z0-9]{25}"), response.eventBusArn());
            assertEquals(name, response.name());
            assertEquals("Order events", response.description());
            assertEquals(30, response.storageConfiguration().retentionPeriodInDays());
            assertEquals(key, response.encryptionConfiguration().kmsKeyIdentifier());
            assertEquals(BusState.ACTIVE, response.state());
            // The SDK decodes CreationTime only from a CBOR timestamp.
            assertTrue(!response.creationTime().isBefore(before)
                    && response.creationTime().isBefore(Instant.now().plus(Duration.ofSeconds(1))),
                    response.creationTime().toString());
        }
    }

    @Test
    void sdkRetryWithTheSameClientTokenReturnsTheSameBus() {
        String name = "retry-" + suffix();
        try (EventBridgeV2Client client = client()) {
            String arn = client.createEventBus(request -> request.name(name).clientToken("token-" + name)).eventBusArn();
            assertEquals(arn, client.createEventBus(request -> request.name(name).clientToken("token-" + name))
                    .eventBusArn());
            IdempotentParameterMismatchException mismatch = assertThrows(IdempotentParameterMismatchException.class,
                    () -> client.createEventBus(request -> request.name(name).clientToken("token-" + name)
                            .description("changed")));
            assertEquals(409, mismatch.statusCode());
        }
    }

    @Test
    void sdkCreatingAnExistingBusFailsWithResourceAlreadyExists() {
        String name = "dup-" + suffix();
        try (EventBridgeV2Client client = client()) {
            client.createEventBus(request -> request.name(name));
            ResourceAlreadyExistsException e = assertThrows(ResourceAlreadyExistsException.class,
                    () -> client.createEventBus(request -> request.name(name)));
            assertEquals(409, e.statusCode());
            assertEquals("Resource already exists", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void sdkInvalidNameFailsWithInvalidInput() {
        try (EventBridgeV2Client client = client()) {
            InvalidInputException e = assertThrows(InvalidInputException.class,
                    () -> client.createEventBus(request -> request.name("not valid")));
            assertEquals(400, e.statusCode());
        }
    }

    @Test
    void sdkDescribesTheBusItCreated() {
        String name = "describe-" + suffix();
        String key = "alias/describe-" + name;
        try (EventBridgeV2Client client = client()) {
            createKeyAlias(key);
            CreateEventBusResponse created = client.createEventBus(request -> request.name(name)
                    .description("Order events")
                    .storageConfiguration(storage -> storage.retentionPeriodInDays(30))
                    .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key)));

            DescribeEventBusResponse described = client.describeEventBus(request -> request
                    .eventBusArn(created.eventBusArn()));
            assertEquals(created.eventBusArn(), described.eventBusArn());
            assertEquals(name, described.name());
            assertEquals("Order events", described.description());
            assertEquals(30, described.storageConfiguration().retentionPeriodInDays());
            assertEquals(key, described.encryptionConfiguration().kmsKeyIdentifier());
            assertEquals(BusState.ACTIVE, described.state());
            // The SDK decodes these only from CBOR timestamps.
            assertEquals(created.creationTime(), described.creationTime());
            assertNotNull(described.lastModifiedTime());

            String unknown = created.eventBusArn().substring(0, created.eventBusArn().lastIndexOf('/') + 1)
                    + "zzzzzzzzzzzzzzzzzzzzzzzzz";
            ResourceNotFoundException missing = assertThrows(ResourceNotFoundException.class,
                    () -> client.describeEventBus(request -> request.eventBusArn(unknown)));
            assertEquals(404, missing.statusCode());
        }
    }

    @Test
    void sdkMissingKmsKeyFailsWithAccessDeniedKeyNotFound() {
        try (EventBridgeV2Client client = client()) {
            AccessDeniedException e = assertThrows(AccessDeniedException.class,
                    () -> client.createEventBus(request -> request.name("nokey-" + suffix())
                            .encryptionConfiguration(encryption -> encryption
                                    .kmsKeyIdentifier("alias/missing-" + suffix()))));
            assertEquals(403, e.statusCode());
            assertEquals("KMS_KEY_NOT_FOUND: The event bus's KMS key does not exist.", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void sdkKmsKeyArnOfAnotherRegionFailsWithAccessDeniedKeyNotFound() {
        String keyArn = createKeyAlias("alias/west-" + suffix()).replace(":us-east-1:", ":us-west-2:");
        try (EventBridgeV2Client client = client()) {
            AccessDeniedException e = assertThrows(AccessDeniedException.class,
                    () -> client.createEventBus(request -> request.name("west-" + suffix())
                            .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(keyArn))));
            assertEquals(403, e.statusCode());
            assertEquals("KMS_KEY_NOT_FOUND: The event bus's KMS key does not exist.", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void sdkKmsKeyArnOfAnotherAccountFailsWithAccessDeniedKeyAccessDenied() {
        String keyArn = createKeyAlias("alias/theirs-" + suffix()).replace(":000000000000:", ":111111111111:");
        try (EventBridgeV2Client client = client()) {
            AccessDeniedException e = assertThrows(AccessDeniedException.class,
                    () -> client.createEventBus(request -> request.name("theirs-" + suffix())
                            .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(keyArn))));
            assertEquals(403, e.statusCode());
            assertEquals("KMS_ACCESS_DENIED: The caller is not authorized to use the event bus's KMS key.",
                    e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void sdkAwsManagedKmsKeyFailsWithAccessDeniedKeyAccessDenied() {
        try (EventBridgeV2Client client = client()) {
            AccessDeniedException e = assertThrows(AccessDeniedException.class,
                    () -> client.createEventBus(request -> request.name("managed-" + suffix())
                            .encryptionConfiguration(encryption -> encryption
                                    .kmsKeyIdentifier("alias/aws/secretsmanager"))));
            assertEquals(403, e.statusCode());
            assertEquals("KMS_ACCESS_DENIED: The caller is not authorized to use the event bus's KMS key.",
                    e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void sdkListsTheBusesItCreatedPageByPage() {
        String prefix = "list-" + suffix() + "-";
        try (EventBridgeV2Client client = client()) {
            for (String name : List.of("c", "a", "b")) {
                client.createEventBus(request -> request.name(prefix + name).description("bus " + name));
            }

            ListEventBusesResponse first = client.listEventBuses(request -> request.namePrefix(prefix).maxResults(2));
            assertEquals(List.of(prefix + "a", prefix + "b"),
                    first.eventBuses().stream().map(EventBusSummary::name).toList());
            EventBusSummary a = first.eventBuses().getFirst();
            assertTrue(a.eventBusArn().startsWith("arn:aws:events:us-east-1:000000000000:event-busv2/" + prefix + "a/"),
                    a.eventBusArn());
            assertEquals("bus a", a.description());
            assertEquals(BusState.ACTIVE, a.state());
            assertEquals("000000000000", a.eventBusAccountId());
            // The SDK decodes these only from CBOR timestamps.
            assertNotNull(a.creationTime());
            assertEquals(a.creationTime(), a.lastModifiedTime());

            List<String> all = client.listEventBusesPaginator(request -> request.namePrefix(prefix).maxResults(1))
                    .eventBuses().stream().map(EventBusSummary::name).toList();
            assertEquals(List.of(prefix + "a", prefix + "b", prefix + "c"), all);
        }
    }

    @Test
    void anUnknownOperationFailsAsUnsupported() throws Exception {
        byte[] body = given().header("smithy-protocol", "rpc-v2-cbor").contentType("application/cbor")
                .accept("application/cbor").body(CBOR_MAPPER.writeValueAsBytes(Map.of()))
                .post("/service/AWSEventsV2/operation/Nope")
                .then().statusCode(400).header("smithy-protocol", "rpc-v2-cbor").extract().asByteArray();
        assertEquals("UnsupportedOperation", CBOR_MAPPER.readTree(body).path("__type").asString());
    }

    /** A bus with no optional configuration answers without a description, and with its times as CBOR tag 1. */
    @Test
    void createEventBusAnswersInSmithyRpcV2Cbor() throws Exception {
        String name = "wire-" + suffix();
        byte[] body = given().header("smithy-protocol", "rpc-v2-cbor").contentType("application/cbor")
                .accept("application/cbor").body(CBOR_MAPPER.writeValueAsBytes(Map.of("Name", name)))
                .post("/service/AWSEventsV2/operation/CreateEventBus")
                .then().statusCode(200).header("smithy-protocol", "rpc-v2-cbor").extract().asByteArray();
        JsonNode response = CBOR_MAPPER.readTree(body);
        assertEquals(name, response.path("Name").asString());
        assertEquals("ACTIVE", response.path("State").asString());
        assertNull(response.get("Description"));
        assertEquals(1, response.path("StorageConfiguration").path("RetentionPeriodInDays").asInt());
        assertEquals(1, tagOf(body, "CreationTime"), "CreationTime is not a CBOR timestamp (tag 1)");
        assertEquals(1, tagOf(body, "StorageConfiguration", "RetentionWindowStartTime"),
                "RetentionWindowStartTime is not a CBOR timestamp (tag 1)");
    }

    @Test
    void updateEventBusAnswersWithoutCreationTimeInSmithyRpcV2Cbor() throws Exception {
        String arn;
        try (EventBridgeV2Client client = client()) {
            arn = client.createEventBus(request -> request.name("wire-update-" + suffix())).eventBusArn();
        }
        ObjectNode request = CBOR_MAPPER.createObjectNode().put("EventBusArn", arn).put("Description", "d");
        request.putNull("EncryptionConfiguration");
        byte[] body = given().header("smithy-protocol", "rpc-v2-cbor").contentType("application/cbor")
                .accept("application/cbor").body(CBOR_MAPPER.writeValueAsBytes(request))
                .post("/service/AWSEventsV2/operation/UpdateEventBus")
                .then().statusCode(200).header("smithy-protocol", "rpc-v2-cbor").extract().asByteArray();
        JsonNode response = CBOR_MAPPER.readTree(body);
        assertEquals("d", response.path("Description").asString());
        assertNull(response.get("CreationTime"));
        assertNull(response.get("EncryptionConfiguration"));
        assertEquals(1, tagOf(body, "LastModifiedTime"), "LastModifiedTime is not a CBOR timestamp (tag 1)");
        assertEquals(1, tagOf(body, "StorageConfiguration", "RetentionWindowStartTime"),
                "RetentionWindowStartTime is not a CBOR timestamp (tag 1)");
    }

    /** The SDKs read either spelling of the message member, so only a raw request can tell which one is written. */
    @Test
    void aModeledErrorCarriesTheNexusTypeAndAMessageMember() throws Exception {
        String missing = "arn:aws:events:us-east-1:000000000000:event-busv2/missing-" + suffix()
                + "/abcdefghijklmnopqrstuvwxy";
        byte[] body = given().header("smithy-protocol", "rpc-v2-cbor").contentType("application/cbor")
                .accept("application/cbor").body(CBOR_MAPPER.writeValueAsBytes(Map.of("EventBusArn", missing)))
                .post("/service/AWSEventsV2/operation/DescribeEventBus")
                .then().statusCode(404).header("smithy-protocol", "rpc-v2-cbor")
                .header("x-amzn-query-error", nullValue()).extract().asByteArray();
        JsonNode error = CBOR_MAPPER.readTree(body);
        assertEquals("com.amazon.nexus.v20250515.exceptions#ResourceNotFoundException", error.path("__type").asString());
        assertTrue(error.has("Message"), error.toString());
        assertFalse(error.has("message"), error.toString());
    }

    @Test
    void sdkPutEventsAnswersARepeatedGroupAndIdAsDeduplicated() {
        try (EventBridgeV2Client client = client()) {
            String bus = client.createEventBus(request -> request.name("dedup-" + suffix())).eventBusArn();

            PutEventsResponse first = client.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("a").detailType("t").detail("{}")
                            .systemMetadata(m -> m.eventGroupId("g1").deduplicationId("d1"))));
            PutEventsResponse second = client.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("b").detailType("u").detail("{\"x\":1}")
                            .systemMetadata(m -> m.eventGroupId("g1").deduplicationId("d1"))));

            assertEquals(SuccessCode.PUBLISHED, first.entries().getFirst().successCode());
            assertEquals(0, second.failedEntryCount());
            assertEquals(SuccessCode.DEDUPLICATED, second.entries().getFirst().successCode());
            assertEquals(first.entries().getFirst().eventId(), second.entries().getFirst().eventId());
            assertEquals(first.entries().getFirst().sequenceNumber(), second.entries().getFirst().sequenceNumber());
        }
    }

    @Test
    void sdkPutEventsNumbersEventsAsAwsDoes() {
        try (EventBridgeV2Client client = client()) {
            String bus = client.createEventBus(request -> request.name("seq-" + suffix())).eventBusArn();

            PutEventsResponse first = client.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("a").detailType("t").detail("{}"),
                    entry -> entry.source("a").detailType("t").detail("{}")));
            PutEventsResponse second = client.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("a").detailType("t").detail("{}")));

            assertEquals(List.of("10000000000000003000", "10000000000000003001"),
                    first.entries().stream().map(PutEventsResultEntry::sequenceNumber).toList());
            assertEquals("10000000000000004000", second.entries().getFirst().sequenceNumber());
        }
    }

    @Test
    void sdkPutEventsContentBasedDeduplicatesIdenticalEntriesOfOneCall() {
        try (EventBridgeV2Client client = client()) {
            String bus = client.createEventBus(request -> request.name("dedup-" + suffix())).eventBusArn();

            PutEventsResponse response = client.putEvents(request -> request.eventBusArn(bus)
                    .deduplicationConfiguration(c -> c.deduplicationType(DeduplicationType.CONTENT_BASED))
                    .entries(entry -> entry.source("a").detailType("t").detail("{}"),
                            entry -> entry.source("a").detailType("t").detail("{}")));

            assertEquals(0, response.failedEntryCount());
            assertEquals(SuccessCode.PUBLISHED, response.entries().get(0).successCode());
            assertEquals(SuccessCode.DEDUPLICATED, response.entries().get(1).successCode());
            assertEquals(response.entries().get(0).eventId(), response.entries().get(1).eventId());
        }
    }

    @Test
    void sdkPutEventsEntryWithoutDetailFailsAlone() {
        try (EventBridgeV2Client client = client()) {
            String bus = client.createEventBus(request -> request.name("nodetail-" + suffix())).eventBusArn();

            PutEventsResponse response = client.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("a").detailType("t"),
                    entry -> entry.source("a").detailType("t").detail("{}")));

            assertEquals(1, response.failedEntryCount());
            assertEquals("ValidationError", response.entries().get(0).errorCode());
            assertEquals("PutEvents entry requires Detail", response.entries().get(0).errorMessage());
            assertEquals(SuccessCode.PUBLISHED, response.entries().get(1).successCode());
        }
    }

    @Test
    void sdkPutEventsRejectsAnUnknownDeduplicationType() {
        try (EventBridgeV2Client client = client()) {
            String bus = client.createEventBus(request -> request.name("dedup-" + suffix())).eventBusArn();

            InvalidInputException e = assertThrows(InvalidInputException.class, () -> client.putEvents(
                    request -> request.eventBusArn(bus).deduplicationConfiguration(c -> c.deduplicationType("X"))
                            .entries(entry -> entry.source("a").detailType("t"))));

            assertEquals("1 validation error detected: Value 'X' at 'deduplicationConfiguration.deduplicationType' "
                    + "failed to satisfy constraint: Member must satisfy enum value set: [CONTENT_BASED]",
                    e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void sdkPutEventsWordsEveryEntryViolationAsAwsDoes() {
        try (EventBridgeV2Client client = client()) {
            String bus = client.createEventBus(request -> request.name("violations-" + suffix())).eventBusArn();

            InvalidInputException e = assertThrows(InvalidInputException.class, () -> client.putEvents(
                    request -> request.eventBusArn(bus).entries(
                            entry -> entry.source("a").detailType("t").detail("{}")
                                    .systemMetadata(m -> m.deduplicationId("")),
                            entry -> entry.detailType("t").detail("{}"))));

            assertEquals(400, e.statusCode());
            assertEquals("3 validation errors detected: "
                    + "Value '' at 'entries.1.member.systemMetadata.deduplicationId' failed to satisfy constraint: "
                    + "Member must have length greater than or equal to 1; "
                    + "Value '' at 'entries.1.member.systemMetadata.deduplicationId' failed to satisfy constraint: "
                    + "Member must satisfy regular expression pattern: "
                    + "[\\s\\S]*[^\\u0009-\\u000D\\u001C-\\u0020\\u1680\\u2000-\\u2006\\u2008-\\u200A"
                    + "\\u2028\\u2029\\u205F\\u3000][\\s\\S]*; "
                    + "Value null at 'entries.2.member.source' failed to satisfy constraint: "
                    + "Member must not be null", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void sdkCreateWithoutStorageAnswersOneDayRetentionFromTheCreationTime() {
        try (EventBridgeV2Client client = client()) {
            CreateEventBusResponse created = client.createEventBus(request -> request.name("nostorage-" + suffix()));
            DescribeEventBusResponse described = client.describeEventBus(request -> request
                    .eventBusArn(created.eventBusArn()));

            assertEquals(1, created.storageConfiguration().retentionPeriodInDays());
            assertEquals(created.creationTime(), created.storageConfiguration().retentionWindowStartTime());
            assertEquals(1, described.storageConfiguration().retentionPeriodInDays());
            assertEquals(described.creationTime(), described.storageConfiguration().retentionWindowStartTime());
        }
    }

    @Test
    void sdkUpdateEventBusChangesWhatItNamesAndKeepsTheRest() {
        String name = "update-" + suffix();
        try (EventBridgeV2Client client = client()) {
            CreateEventBusResponse created = client.createEventBus(request -> request.name(name));

            UpdateEventBusResponse updated = client.updateEventBus(request -> request
                    .eventBusArn(created.eventBusArn()).description("new")
                    .storageConfiguration(storage -> storage.retentionPeriodInDays(7)));
            assertEquals(created.eventBusArn(), updated.eventBusArn());
            assertEquals(name, updated.name());
            assertEquals("new", updated.description());
            assertEquals(7, updated.storageConfiguration().retentionPeriodInDays());
            assertEquals(created.creationTime(), updated.storageConfiguration().retentionWindowStartTime());
            assertEquals(BusState.ACTIVE, updated.state());
            assertNotNull(updated.lastModifiedTime());

            UpdateEventBusResponse retentionOnly = client.updateEventBus(request -> request
                    .eventBusArn(created.eventBusArn())
                    .storageConfiguration(storage -> storage.retentionPeriodInDays(9)));
            assertEquals("new", retentionOnly.description());
            assertEquals(9, retentionOnly.storageConfiguration().retentionPeriodInDays());

            DescribeEventBusResponse described = client.describeEventBus(request -> request
                    .eventBusArn(created.eventBusArn()));
            assertEquals("new", described.description());
            assertEquals(9, described.storageConfiguration().retentionPeriodInDays());
            assertEquals(retentionOnly.lastModifiedTime(), described.lastModifiedTime());
        }
    }

    @Test
    void sdkUpdateEventBusWithAnEmptyDescriptionClearsIt() {
        try (EventBridgeV2Client client = client()) {
            String arn = client.createEventBus(request -> request.name("clear-" + suffix()).description("old"))
                    .eventBusArn();

            UpdateEventBusResponse updated = client.updateEventBus(request -> request.eventBusArn(arn)
                    .description(""));
            assertNull(updated.description());
            assertEquals("", client.describeEventBus(request -> request.eventBusArn(arn)).description());
        }
    }

    @Test
    void sdkUpdateEventBusSetsAndRemovesTheKmsKey() {
        String key = "alias/update-" + suffix();
        createKeyAlias(key);
        try (EventBridgeV2Client client = client()) {
            String arn = client.createEventBus(request -> request.name("kms-" + suffix())).eventBusArn();

            UpdateEventBusResponse updated = client.updateEventBus(request -> request.eventBusArn(arn)
                    .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key)));
            assertEquals(key, updated.encryptionConfiguration().kmsKeyIdentifier());
            assertEquals(key, client.describeEventBus(request -> request.eventBusArn(arn))
                    .encryptionConfiguration().kmsKeyIdentifier());

            UpdateEventBusResponse kept = client.updateEventBus(request -> request.eventBusArn(arn)
                    .description("d"));
            assertEquals(key, kept.encryptionConfiguration().kmsKeyIdentifier());

            UpdateEventBusResponse removed = client.updateEventBus(request -> request.eventBusArn(arn)
                    .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier("")));
            assertEquals("", removed.encryptionConfiguration().kmsKeyIdentifier());
            assertNull(client.describeEventBus(request -> request.eventBusArn(arn)).encryptionConfiguration());

            client.updateEventBus(request -> request.eventBusArn(arn)
                    .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key)));
            UpdateEventBusResponse empty = client.updateEventBus(request -> request.eventBusArn(arn)
                    .encryptionConfiguration(encryption -> { }));
            assertNotNull(empty.encryptionConfiguration());
            assertNull(empty.encryptionConfiguration().kmsKeyIdentifier());
            assertNull(client.describeEventBus(request -> request.eventBusArn(arn)).encryptionConfiguration());
        }
    }

    @Test
    void sdkUpdateEventBusRefusesAnArnItCannotUse() {
        String name = "refuse-" + suffix();
        try (EventBridgeV2Client client = client()) {
            String arn = client.createEventBus(request -> request.name(name).description("old")).eventBusArn();
            String prefix = arn.substring(0, arn.indexOf("event-busv2/"));

            ResourceNotFoundException missing = assertThrows(ResourceNotFoundException.class,
                    () -> client.updateEventBus(request -> request.eventBusArn(prefix + "event-busv2/nobus-" + name
                            + "/abcdefghijklmnopqrstuvwxy").description("x")));
            assertEquals(404, missing.statusCode());
            assertEquals("Resource does not exist", missing.awsErrorDetails().errorMessage());

            ResourceNotFoundException otherId = assertThrows(ResourceNotFoundException.class,
                    () -> client.updateEventBus(request -> request.eventBusArn(prefix + "event-busv2/" + name
                            + "/abcdefghijklmnopqrstuvwxy").description("x")));
            assertEquals(404, otherId.statusCode());
            assertEquals("Event bus not found: " + name, otherId.awsErrorDetails().errorMessage());

            InvalidInputException west = assertThrows(InvalidInputException.class,
                    () -> client.updateEventBus(request -> request.eventBusArn(
                            arn.replace(":us-east-1:", ":us-west-2:")).description("x")));
            assertEquals(400, west.statusCode());
            assertEquals("The region or partition in EventBusArn does not match this endpoint",
                    west.awsErrorDetails().errorMessage());

            AccessDeniedException other = assertThrows(AccessDeniedException.class,
                    () -> client.updateEventBus(request -> request.eventBusArn(
                            arn.replace(":000000000000:", ":123456789012:")).description("x")));
            assertEquals(403, other.statusCode());
            assertEquals("Access denied.", other.awsErrorDetails().errorMessage());

            AccessDeniedException noKey = assertThrows(AccessDeniedException.class,
                    () -> client.updateEventBus(request -> request.eventBusArn(arn).description("new")
                            .encryptionConfiguration(encryption -> encryption
                                    .kmsKeyIdentifier("alias/does-not-exist-" + suffix()))));
            assertEquals(403, noKey.statusCode());
            assertEquals("KMS_KEY_NOT_FOUND: The event bus's KMS key does not exist.",
                    noKey.awsErrorDetails().errorMessage());
            assertEquals("old", client.describeEventBus(request -> request.eventBusArn(arn)).description());
        }
    }

    @Test
    void sdkUpdateEventBusWordsEveryViolationAsAwsDoes() {
        try (EventBridgeV2Client client = client()) {
            String arn = client.createEventBus(request -> request.name("violate-" + suffix())).eventBusArn();

            InvalidInputException high = assertThrows(InvalidInputException.class,
                    () -> client.updateEventBus(request -> request.eventBusArn(arn)
                            .storageConfiguration(storage -> storage.retentionPeriodInDays(366))));
            assertEquals(400, high.statusCode());
            assertEquals("1 validation error detected: Value '366' at 'storageConfiguration.retentionPeriodInDays' "
                    + "failed to satisfy constraint: Member must have value less than or equal to 365",
                    high.awsErrorDetails().errorMessage());

            InvalidInputException three = assertThrows(InvalidInputException.class,
                    () -> client.updateEventBus(request -> request.eventBusArn(arn).description("d".repeat(513))
                            .storageConfiguration(storage -> storage.retentionPeriodInDays(0))
                            .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier("a b"))));
            assertEquals("3 validation errors detected: "
                    + "Value '0' at 'storageConfiguration.retentionPeriodInDays' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 1; "
                    + "Value '" + "d".repeat(513) + "' at 'description' failed to satisfy constraint: "
                    + "Member must have length less than or equal to 512; "
                    + "Value 'a b' at 'encryptionConfiguration.kmsKeyIdentifier' failed to satisfy constraint: "
                    + "Member must satisfy regular expression pattern: [a-zA-Z0-9_\\-/:]*",
                    three.awsErrorDetails().errorMessage());

            InvalidInputException badArn = assertThrows(InvalidInputException.class,
                    () -> client.updateEventBus(request -> request.eventBusArn("foo")
                            .storageConfiguration(storage -> storage.retentionPeriodInDays(0))));
            assertEquals("2 validation errors detected: "
                    + "Value '0' at 'storageConfiguration.retentionPeriodInDays' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 1; "
                    + "Value 'foo' at 'eventBusArn' failed to satisfy constraint: "
                    + "Member must satisfy regular expression pattern: "
                    + "arn:aws(-[a-z0-9]+)*:events:[a-z][a-z0-9]*(-[a-z0-9]+)*:([0-9]{12}):event-busv2\\/"
                    + "[A-Za-z0-9][\\.\\-_A-Za-z0-9]{0,255}\\/[a-z0-9]{25}",
                    badArn.awsErrorDetails().errorMessage());
        }
    }

    /** The CBOR tag of the value at {@code path}, read through nested objects; -1 for none. */
    private static int tagOf(byte[] body, String... path) throws Exception {
        try (CBORParser parser = (CBORParser) CBOR_MAPPER.createParser(body)) {
            parser.nextToken();
            int depth = 0;
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String field = parser.currentName();
                parser.nextToken();
                if (!path[depth].equals(field)) {
                    parser.skipChildren();
                } else if (depth == path.length - 1) {
                    return parser.getCurrentTag();
                } else {
                    depth++;
                }
            }
        }
        return -1;
    }

    private static EventBridgeV2Client client() {
        return EventBridgeV2Client.builder()
                .endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    /** Creates a customer managed key under {@code alias} and returns the key's ARN. */
    private static String createKeyAlias(String alias) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "000000000000", Region.US_EAST_1)) {
            KeyMetadata key = kms.createKey(request -> request.description("event bus key")).keyMetadata();
            kms.createAlias(request -> request.aliasName(alias).targetKeyId(key.keyId()));
            return key.arn();
        }
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
