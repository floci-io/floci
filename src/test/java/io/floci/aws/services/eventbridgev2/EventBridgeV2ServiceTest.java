package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class EventBridgeV2ServiceTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Instant NOW = Instant.parse("2026-10-28T12:00:00.123Z");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final ObjectMapper SNAPSHOTS = JacksonConfig.jsonMapperBuilder().build();
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String CONTENT_BASED = ",\"DeduplicationConfiguration\":"
            + "{\"DeduplicationType\":\"CONTENT_BASED\"}";

    private String ordersBus;
    private EventBridgeV2Service service;
    private EventBridgeV2Delivery delivery;
    private KmsService kms;
    private KmsKeyStubs keys;

    @BeforeEach
    void setUp() {
        delivery = mock(EventBridgeV2Delivery.class);
        kms = mock(KmsService.class);
        keys = new KmsKeyStubs(kms);
        keys.customerKey("alias/orders");
        service = serviceAt(NOW);
    }

    @Test
    void createEventBusMintsAnActiveBusUnderAnEventBusV2Arn() {
        EventBusV2 bus = service.createEventBus(json("{\"Name\":\"orders\",\"Description\":\"Order events\","
                + "\"EncryptionConfiguration\":{\"KmsKeyIdentifier\":\"alias/orders\"},"
                + "\"StorageConfiguration\":{\"RetentionPeriodInDays\":90},\"Tags\":{\"team\":\"orders\"}}"), REGION);

        assertTrue(bus.getArn().matches("arn:aws:events:us-east-1:000000000000:event-busv2/orders/[a-z0-9]{25}"),
                bus.getArn());
        assertEquals("orders", bus.getName());
        assertEquals("Order events", bus.getDescription());
        assertEquals("alias/orders", bus.getKmsKeyIdentifier());
        assertEquals(90, bus.getRetentionPeriodInDays());
        assertEquals(EventBridgeV2Service.ACTIVE, bus.getState());
        assertEquals(NOW, bus.getCreationTime());
        assertEquals(NOW, bus.getLastModifiedTime());
        assertEquals(Map.of("team", "orders"), bus.getTags());
    }

    @Test
    void createEventBus_missingKey_accessDeniedKmsKeyNotFound() {
        keys.missingKey("alias/missing");

        assertKeyNotFound(assertThrows(AwsException.class, () -> service.createEventBus(
                json(busWithKey("orders", "alias/missing")), REGION)));
        assertTrue(service.listEventBuses(json("{}"), REGION).items().isEmpty());
    }

    @Test
    void createEventBus_keyArnOfAnotherAccountInTheRegion_accessDeniedKmsAccessDenied() {
        AwsException e = assertThrows(AwsException.class, () -> service.createEventBus(json(busWithKey("orders",
                "arn:aws:kms:us-east-1:111111111111:alias/theirs")), REGION));

        assertKeyAccessDenied(e);
        verify(kms, never()).describeKey(any(), any());
    }

    @Test
    void createEventBus_keyArnOfAnotherRegionInOwnAccount_accessDeniedKmsKeyNotFound() {
        String arn = "arn:aws:kms:eu-west-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        keys.missingKey(arn);

        assertKeyNotFound(assertThrows(AwsException.class,
                () -> service.createEventBus(json(busWithKey("orders", arn)), REGION)));
    }

    @Test
    void createEventBus_awsManagedKey_accessDeniedKmsAccessDenied() {
        keys.stubKey("alias/aws/secretsmanager", "arn:aws:kms:us-east-1:000000000000:key/managed", true);

        assertKeyAccessDenied(assertThrows(AwsException.class, () -> service.createEventBus(
                json(busWithKey("orders", "alias/aws/secretsmanager")), REGION)));
    }

    @Test
    void createEventBus_emptyKey_acceptedWithoutLookup() {
        EventBusV2 bus = service.createEventBus(json(busWithKey("orders", "")), REGION);

        assertEquals("", bus.getKmsKeyIdentifier());
        verify(kms, never()).describeKey(any(), any());
    }

    @Test
    void createEventBus_existingNameAndMissingKey_keyNotFoundFirst() {
        service.createEventBus(json("{\"Name\":\"orders\"}"), REGION);
        keys.missingKey("alias/missing");

        assertKeyNotFound(assertThrows(AwsException.class,
                () -> service.createEventBus(json(busWithKey("orders", "alias/missing")), REGION)));
    }

    @Test
    void createEventBus_changedRequestForAClientTokenAndMissingKey_keyNotFoundFirst() {
        service.createEventBus(json("{\"Name\":\"orders\",\"ClientToken\":\"token-1\"}"), REGION);
        keys.missingKey("alias/missing");

        assertKeyNotFound(assertThrows(AwsException.class, () -> service.createEventBus(json(
                "{\"Name\":\"orders\",\"ClientToken\":\"token-1\",\"EncryptionConfiguration\":"
                        + "{\"KmsKeyIdentifier\":\"alias/missing\"}}"), REGION)));
    }

    @Test
    void createEventBus_reservedTagKeyAndMissingKey_reservedTagFirst() {
        keys.missingKey("alias/missing");

        AwsException e = assertThrows(AwsException.class, () -> service.createEventBus(json(
                "{\"Name\":\"orders\",\"Tags\":{\"aws:team\":\"x\"},\"EncryptionConfiguration\":"
                        + "{\"KmsKeyIdentifier\":\"alias/missing\"}}"), REGION));

        assertEquals("AccessDeniedException", e.getErrorCode());
        assertEquals("Not authorized to set or remove tag keys with the reserved 'aws:' prefix", e.getMessage());
        assertEquals(403, e.getHttpStatus());
    }

    @Test
    void replaceEventBusSettings_missingKey_accessDeniedKmsKeyNotFound() {
        String arn = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        keys.missingKey("alias/missing");

        assertKeyNotFound(assertThrows(AwsException.class, () -> service.replaceEventBusSettings(arn,
                json(busWithKey("orders", "alias/missing")), REGION)));
        assertNull(service.findEventBus(arn, REGION).orElseThrow().getKmsKeyIdentifier());
    }

    private static String busWithKey(String name, String key) {
        return "{\"Name\":\"" + name + "\",\"EncryptionConfiguration\":{\"KmsKeyIdentifier\":\"" + key + "\"}}";
    }

    private static void assertKeyNotFound(AwsException e) {
        assertEquals("AccessDeniedException", e.getErrorCode());
        assertEquals(KmsKeyStubs.KEY_NOT_FOUND, e.getMessage());
        assertEquals(403, e.getHttpStatus());
    }

    private static void assertKeyAccessDenied(AwsException e) {
        assertEquals("AccessDeniedException", e.getErrorCode());
        assertEquals("KMS_ACCESS_DENIED: The caller is not authorized to use the event bus's KMS key.",
                e.getMessage());
        assertEquals(403, e.getHttpStatus());
    }

    @Test
    void createEventBusLeavesOptionalConfigurationUnset() {
        EventBusV2 bus = service.createEventBus(json("{\"Name\":\"minimal\"}"), REGION);
        assertNull(bus.getDescription());
        assertNull(bus.getKmsKeyIdentifier());
        assertNull(bus.getRetentionPeriodInDays());
        assertEquals(Map.of(), bus.getTags());
    }

    @Test
    void createEventBus_existingName_resourceAlreadyExists() {
        service.createEventBus(json("{\"Name\":\"orders\"}"), REGION);
        AwsException e = assertThrows(AwsException.class,
                () -> service.createEventBus(json("{\"Name\":\"orders\"}"), REGION));
        assertEquals("ResourceAlreadyExistsException", e.getErrorCode());
        assertEquals("Resource already exists", e.getMessage());
        assertEquals(409, e.getHttpStatus());
        // A bus name is unique per Region.
        service.createEventBus(json("{\"Name\":\"orders\"}"), "eu-west-1");
    }

    @Test
    void createEventBus_retryWithItsClientToken_returnsTheSameBus() {
        String request = "{\"Name\":\"orders\",\"ClientToken\":\"token-1\",\"Description\":\"d\"}";
        EventBusV2 created = service.createEventBus(json(request), REGION);
        EventBusV2 retried = service.createEventBus(json(request), REGION);
        assertEquals(created.getArn(), retried.getArn());
    }

    @Test
    void createEventBus_clientTokenWithAnotherRequest_idempotentParameterMismatch() {
        service.createEventBus(json("{\"Name\":\"orders\",\"ClientToken\":\"token-1\"}"), REGION);
        AwsException e = assertThrows(AwsException.class, () -> service.createEventBus(
                json("{\"Name\":\"orders\",\"ClientToken\":\"token-1\",\"Description\":\"changed\"}"), REGION));
        assertEquals("IdempotentParameterMismatchException", e.getErrorCode());
        assertEquals(409, e.getHttpStatus());
    }

    @Test
    void createEventBus_retryWithItsFieldsAndTagsReordered_returnsTheSameBus() {
        EventBusV2 created = service.createEventBus(json("{\"Name\":\"orders\",\"ClientToken\":\"token-1\","
                + "\"Description\":\"d\",\"Tags\":{\"team\":\"orders\",\"env\":\"dev\"},"
                + "\"StorageConfiguration\":{\"RetentionPeriodInDays\":7}}"), REGION);
        EventBusV2 retried = service.createEventBus(json("{\"StorageConfiguration\":{\"RetentionPeriodInDays\":7},"
                + "\"Tags\":{\"env\":\"dev\",\"team\":\"orders\"},\"Description\":\"d\",\"ClientToken\":\"token-1\","
                + "\"Name\":\"orders\"}"), REGION);
        assertEquals(created.getArn(), retried.getArn());
    }

    @Test
    void createSubscriber_retryWithItsFieldsReordered_returnsTheSameSubscriber() {
        String bus = bus("orders");
        SubscriberV2 created = service.createSubscriber(json("{\"Name\":\"s\",\"ClientToken\":\"token-1\","
                + "\"EventBusArn\":\"" + bus + "\",\"InvokeConfiguration\":{\"TargetArn\":\"" + QUEUE + "\","
                + "\"RoleArn\":\"" + ROLE + "\"},\"Tags\":{\"a\":\"1\",\"b\":\"2\"}}"), REGION);
        SubscriberV2 retried = service.createSubscriber(json("{\"Tags\":{\"b\":\"2\",\"a\":\"1\"},"
                + "\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE + "\",\"TargetArn\":\"" + QUEUE + "\"},"
                + "\"EventBusArn\":\"" + bus + "\",\"ClientToken\":\"token-1\",\"Name\":\"s\"}"), REGION);
        assertEquals(created.getArn(), retried.getArn());
    }

    @Test
    void createEventBus_anotherClientToken_resourceAlreadyExists() {
        service.createEventBus(json("{\"Name\":\"orders\",\"ClientToken\":\"token-1\"}"), REGION);
        AwsException e = assertThrows(AwsException.class, () -> service.createEventBus(
                json("{\"Name\":\"orders\",\"ClientToken\":\"token-2\"}"), REGION));
        assertEquals("ResourceAlreadyExistsException", e.getErrorCode());
        assertEquals("Resource already exists", e.getMessage());
    }

    @Test
    void eachBusGetsItsOwnId() {
        String first = service.createEventBus(json("{\"Name\":\"a\"}"), REGION).getArn();
        String second = service.createEventBus(json("{\"Name\":\"b\"}"), REGION).getArn();
        assertNotEquals(first.substring(first.lastIndexOf('/')), second.substring(second.lastIndexOf('/')));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"Name\":\"\"}",
            "{\"Name\":\"-starts-with-dash\"}",
            "{\"Name\":\"has space\"}",
            "{\"Name\":7}",
            "{\"Name\":\"ok\",\"Description\":\"line\\nbreak\"}",
            "{\"Name\":\"ok\",\"StorageConfiguration\":{\"RetentionPeriodInDays\":0}}",
            "{\"Name\":\"ok\",\"StorageConfiguration\":{\"RetentionPeriodInDays\":366}}",
            "{\"Name\":\"ok\",\"StorageConfiguration\":[]}",
            "{\"Name\":\"ok\",\"EncryptionConfiguration\":{\"KmsKeyIdentifier\":\"not a key\"}}",
            "{\"Name\":\"ok\",\"ClientToken\":\"\"}",
            "{\"Name\":\"ok\",\"Tags\":{\" padded\":\"v\"}}",
            "{\"Name\":\"ok\",\"Tags\":{\"k\":7}}",
            "{\"Name\":\"ok\",\"Tags\":[]}"
    })
    void createEventBus_invalidRequest_invalidInput(String request) {
        AwsException e = assertThrows(AwsException.class, () -> service.createEventBus(json(request), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void createEventBusAcceptsTheLongestNameAndDescription() {
        String name = "n" + "a".repeat(255);
        EventBusV2 bus = service.createEventBus(json("{\"Name\":\"" + name + "\",\"Description\":\""
                + "d".repeat(512) + "\"}"), REGION);
        assertEquals(name, bus.getName());
        assertThrows(AwsException.class, () -> service.createEventBus(json("{\"Name\":\"" + name + "b\"}"), REGION));
    }

    @Test
    void clearRemovesEveryBus() {
        service.createEventBus(json("{\"Name\":\"orders\"}"), REGION);
        service.clear();
        service.createEventBus(json("{\"Name\":\"orders\"}"), REGION);
    }

    @Test
    void describeEventBusFindsABusByItsArnAlone() {
        String arn = bus("orders");
        assertEquals("orders", service.describeEventBus(json("{\"EventBusArn\":\"" + arn + "\"}"), REGION).getName());

        String sameNameOtherId = arn.substring(0, arn.lastIndexOf('/') + 1) + "zzzzzzzzzzzzzzzzzzzzzzzzz";
        AwsException missing = assertThrows(AwsException.class,
                () -> service.describeEventBus(json("{\"EventBusArn\":\"" + sameNameOtherId + "\"}"), REGION));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        AwsException otherRegion = assertThrows(AwsException.class,
                () -> service.describeEventBus(json("{\"EventBusArn\":\"" + arn + "\"}"), "eu-west-1"));
        assertEquals("ResourceNotFoundException", otherRegion.getErrorCode());
        AwsException absent = assertThrows(AwsException.class, () -> service.describeEventBus(json("{}"), REGION));
        assertEquals("InvalidInputException", absent.getErrorCode());
    }

    @Test
    void updateEventBus_changingNothing_keepsTheLastModifiedTime() {
        ManualClock clock = new ManualClock(NOW);
        service = serviceWith(clock);
        String arn = bus("orders");
        clock.advance(Duration.ofMinutes(1));

        for (String members : List.of("", ",\"Description\":\"\"",
                ",\"StorageConfiguration\":{\"RetentionPeriodInDays\":1}",
                ",\"StorageConfiguration\":{},\"EncryptionConfiguration\":{}",
                ",\"EncryptionConfiguration\":{\"KmsKeyIdentifier\":\"\"}",
                ",\"Description\":null,\"EncryptionConfiguration\":null,"
                        + "\"StorageConfiguration\":{\"RetentionPeriodInDays\":null}")) {
            service.updateEventBus(json("{\"EventBusArn\":\"" + arn + "\"" + members + "}"), REGION);
        }
        EventBusV2 unchanged = service.describeEventBus(json("{\"EventBusArn\":\"" + arn + "\"}"), REGION);
        assertEquals(NOW, unchanged.getLastModifiedTime());
        assertNull(unchanged.getDescription());
        assertNull(unchanged.getKmsKeyIdentifier());
        assertNull(unchanged.getRetentionPeriodInDays());

        service.updateEventBus(json("{\"EventBusArn\":\"" + arn + "\",\"Description\":\"d\"}"), REGION);
        clock.advance(Duration.ofMinutes(1));
        service.updateEventBus(json("{\"EventBusArn\":\"" + arn + "\",\"Description\":\"d\"}"), REGION);
        assertEquals(NOW.plus(Duration.ofMinutes(1)),
                service.describeEventBus(json("{\"EventBusArn\":\"" + arn + "\"}"), REGION).getLastModifiedTime());
    }

    @Test
    void updateEventBus_emptyEncryptionConfiguration_removesTheKey() {
        ManualClock clock = new ManualClock(NOW);
        service = serviceWith(clock);
        String arn = service.createEventBus(json("{\"Name\":\"orders\","
                + "\"EncryptionConfiguration\":{\"KmsKeyIdentifier\":\"alias/orders\"}}"), REGION).getArn();
        clock.advance(Duration.ofMinutes(1));

        EventBusV2 updated = service.updateEventBus(json("{\"EventBusArn\":\"" + arn + "\","
                + "\"EncryptionConfiguration\":{}}"), REGION);

        assertNull(updated.getKmsKeyIdentifier());
        assertEquals(NOW.plus(Duration.ofMinutes(1)), updated.getLastModifiedTime());
    }

    @Test
    void listEventBusesPagesTheRegionsBusesInNameOrder() {
        for (String name : List.of("orders-b", "billing", "orders-a", "orders-c")) {
            bus(name);
        }
        service.createEventBus(json("{\"Name\":\"orders-elsewhere\"}"), "eu-west-1");

        PaginatedResult<EventBusV2> first = service.listEventBuses(json("{\"NamePrefix\":\"orders\",\"MaxResults\":2}"),
                REGION);
        assertEquals(List.of("orders-a", "orders-b"), first.items().stream().map(EventBusV2::getName).toList());
        assertNotNull(first.nextToken());

        PaginatedResult<EventBusV2> second = service.listEventBuses(json("{\"NamePrefix\":\"orders\",\"MaxResults\":2,"
                + "\"NextToken\":\"" + first.nextToken() + "\"}"), REGION);
        assertEquals(List.of("orders-c"), second.items().stream().map(EventBusV2::getName).toList());
        assertNull(second.nextToken());

        assertEquals(4, service.listEventBuses(json("{}"), REGION).items().size());
    }

    @Test
    void listEventBusesForAnotherAccountListsNone() {
        bus("orders");
        assertEquals(1, service.listEventBuses(json("{\"EventBusAccountId\":\"" + ACCOUNT + "\"}"), REGION)
                .items().size());
        assertEquals(List.of(), service.listEventBuses(json("{\"EventBusAccountId\":\"111122223333\"}"), REGION)
                .items());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"MaxResults\":0}", "{\"MaxResults\":101}", "{\"NamePrefix\":\"-orders\"}",
            "{\"EventBusAccountId\":\"123\"}", "{\"NextToken\":\"not-a-token\"}"})
    void listEventBuses_invalidRequest_invalidInput(String request) {
        AwsException e = assertThrows(AwsException.class, () -> service.listEventBuses(json(request), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void listEventBuses_preservesTheMaxResultsValidationMessage() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.listEventBuses(json("{\"MaxResults\":0}"), REGION));
        assertEquals("MaxResults must be between 1 and 100.", e.getMessage());
    }

    // ──────────────────────────── Subscribers ────────────────────────────

    @Test
    void createSubscriberOnABusStoresItsConfigurationWithDefaults() {
        String bus = bus("orders");
        SubscriberV2 subscriber = service.createSubscriber(json(subscriberRequest("large-orders", bus,
                ",\"FilterConfiguration\":{\"Filters\":[{\"Scope\":\"DATA\",\"Pattern\":"
                        + "\"{\\\"source\\\":[\\\"shop\\\"]}\"}]}")), REGION);

        assertTrue(subscriber.getArn().matches(
                "arn:aws:events:us-east-1:000000000000:subscriber/large-orders/[a-z0-9]{25}"), subscriber.getArn());
        assertEquals(bus, subscriber.getEventBusArn());
        assertEquals("RUNNING", subscriber.getState());
        assertEquals("UNORDERED", subscriber.getType());
        assertEquals("LATEST", subscriber.getStartingPosition());
        assertEquals(QUEUE, subscriber.getInvokeConfiguration().path("TargetArn").asString());
        assertEquals(NOW, subscriber.getCreationTime());
    }

    @Test
    void createSubscriber_unknownBus_resourceNotFound() {
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(subscriberRequest("s",
                "arn:aws:events:us-east-1:000000000000:event-busv2/none/abcdefghijklmnopqrstuvwxy", "")), REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void createSubscriber_existingNameOnTheBus_resourceAlreadyExists() {
        String bus = bus("orders");
        service.createSubscriber(json(subscriberRequest("s", bus, "")), REGION);
        AwsException e = assertThrows(AwsException.class,
                () -> service.createSubscriber(json(subscriberRequest("s", bus, "")), REGION));
        assertEquals("ResourceAlreadyExistsException", e.getErrorCode());
        assertEquals("Resource already exists", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"TargetArn\":\"arn:aws:lambda:eu-west-1:000000000000:function:f\",\"RoleArn\":\"ROLE\"}",
            "{\"TargetArn\":\"arn:aws:sqs:us-east-1:111111111111:other\",\"RoleArn\":\"ROLE\"}",
            "{\"TargetArn\":\"QUEUE\",\"RoleArn\":\"ROLE\",\"LambdaParameters\":{}}",
            "{\"TargetArn\":\"QUEUE\",\"RoleArn\":\"not-a-role\"}",
            "{\"TargetArn\":\"QUEUE\"}"
    })
    void createSubscriber_unsupportedInvokeConfiguration_invalidInput(String invoke) {
        String bus = bus("orders");
        String request = "{\"Name\":\"s\",\"EventBusArn\":\"" + bus + "\",\"InvokeConfiguration\":"
                + invoke.replace("QUEUE", QUEUE).replace("ROLE", ROLE) + "}";
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(request), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
    }

    private static final String INVALID = " is not a valid JSONata expression. It must be wrapped in {% %} delimiters "
            + "with no surrounding whitespace and parse as JSONata.";
    private static final String BINARY = " must be a literal value, not a JSONata expression: Nexus forwards "
            + "BinaryValue without evaluating it, so an expression would reach the target as its own text.";
    private static final String EXPRESSION_PATH = "Value at 'transformer.jsonataConfiguration.expression' failed to "
            + "satisfy constraint: ";
    private static final String EXPRESSION_PATTERN = "Member must satisfy regular expression pattern: "
            + "\\{%[\\s\\S]+?%\\}(?![\\s\\S]).*";

    static Stream<Arguments> refusedSqsParameters() {
        return Stream.of(
                Arguments.of("{\"MessageGroupId\":\" {% x %}\"}", "SqsParameters.MessageGroupId" + INVALID),
                Arguments.of("{\"MessageGroupId\":\"{% 1 + %}\"}", "SqsParameters.MessageGroupId" + INVALID),
                Arguments.of("{\"MessageDeduplicationId\":\"{% %}\"}", "SqsParameters.MessageDeduplicationId" + INVALID),
                Arguments.of("{\"DelaySeconds\":\"{% x %} \"}", "SqsParameters.DelaySeconds" + INVALID),
                Arguments.of("{\"DelaySeconds\":\"{% 1 + %}\",\"MessageGroupId\":\"{% 1 + %}\"}",
                        "SqsParameters.MessageGroupId" + INVALID),
                Arguments.of("{\"MessageAttributes\":{\"{% 1 + %}\":{\"DataType\":\"String\",\"StringValue\":\"x\"}}}",
                        "SqsParameters.MessageAttributes key" + INVALID),
                Arguments.of("{\"MessageAttributes\":{\"k\":{\"DataType\":\"String\",\"StringValue\":\" {% x %}\"}}}",
                        "SqsParameters.MessageAttributes.k.StringValue" + INVALID),
                Arguments.of("{\"MessageAttributes\":{\"k\":{\"DataType\":\"Binary\",\"BinaryValue\":\"{% x %}\"}}}",
                        "SqsParameters.MessageAttributes.k.BinaryValue" + BINARY),
                Arguments.of("{\"MessageSystemAttributes\":{\"AWSTraceHeader\":{\"DataType\":\"String\","
                        + "\"StringValue\":\"{% 1 + %}\"}}}",
                        "SqsParameters.MessageSystemAttributes.AWSTraceHeader.StringValue" + INVALID),
                Arguments.of("{\"MessageSystemAttributes\":{\"{% %}\":{\"DataType\":\"String\",\"StringValue\":\"x\"}}}",
                        "SqsParameters.MessageSystemAttributes key" + INVALID),
                Arguments.of("{\"MessageSystemAttributes\":{\"AWSTraceHeader\":{\"DataType\":\"Binary\","
                        + "\"BinaryValue\":\"{% x %}\"}}}",
                        "SqsParameters.MessageSystemAttributes.AWSTraceHeader.BinaryValue" + BINARY));
    }

    @ParameterizedTest
    @MethodSource("refusedSqsParameters")
    void createSubscriber_sqsParameterThatIsNotAValidExpression_awsMessage(String parameters, String message) {
        String bus = bus("orders");
        String request = "{\"Name\":\"s\",\"EventBusArn\":\"" + bus + "\",\"InvokeConfiguration\":{\"TargetArn\":\""
                + QUEUE + "\",\"RoleArn\":\"" + ROLE + "\",\"SqsParameters\":" + parameters + "}}";

        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(request), REGION));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"MessageGroupId\":\"{% $foo() %}\"}", "{\"MessageGroupId\":\"a{% x %}\"}",
            "{\"MessageGroupId\":\"{% 1\",\"MessageDeduplicationId\":\"1 %}\",\"DelaySeconds\":\"{%}\"}",
            "{\"MessageAttributes\":{\"{% $uppercase($events.Data.source) %}\":{\"DataType\":\"String\","
                    + "\"StringValue\":\"{% $uuid() %}\"},\"lit\":{\"DataType\":\"Binary\","
                    + "\"BinaryValue\":\"AQID\"}}}"})
    void createSubscriber_sqsParameterThatIsALiteralOrAParsingExpression_accepted(String parameters) {
        String bus = bus("orders");
        String request = "{\"Name\":\"s\",\"EventBusArn\":\"" + bus + "\",\"InvokeConfiguration\":{\"TargetArn\":\""
                + QUEUE + "\",\"RoleArn\":\"" + ROLE + "\",\"SqsParameters\":" + parameters + "}}";

        service.createSubscriber(json(request), REGION);
    }

    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:orders";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:handler";

    static Stream<Arguments> refusedSnsParameters() {
        return Stream.of(
                Arguments.of("{\"MessageGroupId\":\" {% x %}\"}", "SnsParameters.MessageGroupId" + INVALID),
                Arguments.of("{\"MessageDeduplicationId\":\"{% 1 + %}\"}",
                        "SnsParameters.MessageDeduplicationId" + INVALID),
                Arguments.of("{\"MessageStructure\":\"{% %}\"}", "SnsParameters.MessageStructure" + INVALID),
                Arguments.of("{\"Subject\":\"{% x %} \"}", "SnsParameters.Subject" + INVALID),
                Arguments.of("{\"Subject\":\"{% 1 + %}\",\"MessageStructure\":\"{% 1 + %}\"}",
                        "SnsParameters.MessageStructure" + INVALID),
                Arguments.of("{\"MessageStructure\":\"{% 1 + %}\",\"MessageDeduplicationId\":\"{% 1 + %}\"}",
                        "SnsParameters.MessageDeduplicationId" + INVALID),
                Arguments.of("{\"MessageDeduplicationId\":\"{% 1 + %}\",\"MessageGroupId\":\"{% 1 + %}\"}",
                        "SnsParameters.MessageGroupId" + INVALID),
                Arguments.of("{\"Subject\":\"{% 1 + %}\",\"MessageAttributes\":{\"{% 1 + %}\":{\"DataType\":"
                        + "\"String\",\"StringValue\":\"x\"}}}", "SnsParameters.Subject" + INVALID),
                Arguments.of("{\"MessageAttributes\":{\"{% 1 + %}\":{\"DataType\":\"String\",\"StringValue\":\"x\"}}}",
                        "SnsParameters.MessageAttributes key" + INVALID),
                Arguments.of("{\"MessageAttributes\":{\"k\":{\"DataType\":\"String\",\"StringValue\":\" {% x %}\"}}}",
                        "SnsParameters.MessageAttributes.k.StringValue" + INVALID),
                Arguments.of("{\"MessageAttributes\":{\"k\":{\"DataType\":\"Binary\",\"BinaryValue\":\"{% x %}\"}}}",
                        "SnsParameters.MessageAttributes.k.BinaryValue" + BINARY));
    }

    @ParameterizedTest
    @MethodSource("refusedSnsParameters")
    void createSubscriber_snsParameterThatIsNotAValidExpression_awsMessage(String parameters, String message) {
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(
                targetRequest(TOPIC, "\"SnsParameters\":" + parameters, "")), REGION));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    @Test
    void createSubscriber_topicWithAllSnsParameters_isStoredAndDescribedAsGiven() {
        String parameters = "{\"MessageGroupId\":\"{% $events.Data.id %}\",\"MessageDeduplicationId\":\"d\","
                + "\"MessageStructure\":\"json\",\"Subject\":\"{% 'a' & 'b' %}\",\"MessageAttributes\":{\"k\":"
                + "{\"DataType\":\"String\",\"StringValue\":\"v\"},\"b\":{\"DataType\":\"Binary\","
                + "\"BinaryValue\":\"AQID\"}}}";

        SubscriberV2 created = service.createSubscriber(json(targetRequest(TOPIC, "\"SnsParameters\":" + parameters,
                "")), REGION);

        SubscriberV2 described = service.describeSubscriber(json("{\"SubscriberArn\":\"" + created.getArn() + "\"}"),
                REGION);
        assertEquals(json(parameters), described.getInvokeConfiguration().path("SnsParameters"));
        assertEquals(TOPIC, described.getInvokeConfiguration().path("TargetArn").asString());
    }

    @Test
    void createSubscriber_parameterBlockOfAnotherTarget_awsMessage() {
        assertInvalidInput("SqsParameters is not supported for target " + TOPIC + ". Expected SnsParameters",
                targetRequest(TOPIC, "\"SqsParameters\":{}", ""));
        assertInvalidInput("SnsParameters is not supported for target " + QUEUE + ". Expected SqsParameters",
                targetRequest(QUEUE, "\"SnsParameters\":{}", ""));
        assertInvalidInput("SnsParameters is not supported for target " + FUNCTION + ". Expected LambdaParameters",
                targetRequest(FUNCTION, "\"SnsParameters\":{}", ""));
        assertInvalidInput("LambdaParameters is not supported for target " + TOPIC + ". Expected SnsParameters",
                targetRequest(TOPIC, "\"LambdaParameters\":{}", ""));
    }

    @Test
    void createSubscriber_snsParametersHaveNoDelaySecondsOrSystemAttributesToCheck() {
        service.createSubscriber(json(targetRequest(TOPIC, "\"SnsParameters\":{\"DelaySeconds\":\"{% 1 + %}\","
                + "\"MessageSystemAttributes\":{\"{% 1 + %}\":{}}}", "")), REGION);
    }

    static Stream<Arguments> maxBatchSizes() {
        return Stream.of(
                Arguments.of(QUEUE, 10, true), Arguments.of(QUEUE, 11, false),
                Arguments.of(TOPIC, 10, true), Arguments.of(TOPIC, 11, false),
                Arguments.of(FUNCTION, 100, true), Arguments.of(FUNCTION, 101, false));
    }

    @ParameterizedTest
    @MethodSource("maxBatchSizes")
    void createSubscriber_maxBatchSizeByTarget(String target, int maxBatchSize, boolean accepted) {
        String request = targetRequest(target, "", ",\"BatchConfiguration\":{\"MaxBatchSize\":" + maxBatchSize + "}");
        if (accepted) {
            service.createSubscriber(json(request), REGION);
            return;
        }
        int limit = FUNCTION.equals(target) ? 100 : 10;
        assertInvalidInput("BatchConfiguration.MaxBatchSize must be between 1 and " + limit + " for this target",
                request);
    }

    @Test
    void createSubscriber_maxBatchSizeOver500_keepsTheGeneralBound() {
        assertInvalidInput("BatchConfiguration.MaxBatchSize must be between 1 and 500.",
                targetRequest(QUEUE, "", ",\"BatchConfiguration\":{\"MaxBatchSize\":501}"));
    }

    @Test
    void createSubscriber_theBatchSizeOfTheTargetComesAfterTheParameters() {
        assertInvalidInput("SnsParameters.Subject" + INVALID, targetRequest(TOPIC,
                "\"SnsParameters\":{\"Subject\":\"{% 1 + %}\"}", ",\"BatchConfiguration\":{\"MaxBatchSize\":11}"));
    }

    @Test
    void updateSubscriber_maxBatchSizeOverTheLimitOfTheTarget_refused() {
        SubscriberV2 created = service.createSubscriber(json(targetRequest(TOPIC, "", "")), REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json("{\"SubscriberArn\":\""
                + created.getArn() + "\",\"BatchConfiguration\":{\"MaxBatchSize\":11}}"), REGION));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals("BatchConfiguration.MaxBatchSize must be between 1 and 10 for this target", e.getMessage());
        assertNull(service.findSubscriber(created.getArn(), REGION).orElseThrow().getBatchConfiguration());
    }

    @Test
    void updateSubscriber_storedMaxBatchSizeOverTheLimitOfTheTarget_doesNotBlockOtherChanges() {
        SubscriberV2 created = service.createSubscriber(json(targetRequest(QUEUE, "", "")), REGION);
        JsonNode stored = json("{\"MaxBatchSize\":100}");
        service.findSubscriber(created.getArn(), REGION).orElseThrow().setBatchConfiguration(stored);

        SubscriberV2 stopped = service.updateSubscriber(json("{\"SubscriberArn\":\"" + created.getArn()
                + "\",\"State\":\"STOPPED\"}"), REGION);

        assertEquals("STOPPED", stopped.getState());
        assertEquals(stored, stopped.getBatchConfiguration());
    }

    private static final String DEDUP_PATH = "invokeConfiguration.eventBusV2Parameters.deduplicationConfiguration."
            + "deduplicationType";
    private static final String BUS_REGION_ID = "abcdefghijklmnopqrstuvwxy";

    private static String busTarget(String region, String name) {
        return "arn:aws:events:" + region + ":000000000000:event-busv2/" + name + "/" + BUS_REGION_ID;
    }

    private static String busParameters(String parameters) {
        return "\"EventBusV2Parameters\":" + parameters;
    }

    @Test
    void createSubscriber_busTarget_isStoredAsGivenWhateverTheRegionAndWhetherTheBusExists() {
        SubscriberV2 other = service.createSubscriber(json(targetRequest(busTarget("eu-west-1", "elsewhere"),
                busParameters("{\"Metadata\":{\"k\":\"{% ( %}\"},\"SystemMetadata\":{\"EventGroupId\":\"{% %}\"}}"),
                ",\"BatchConfiguration\":{\"MaxBatchSize\":100}")), REGION);
        SubscriberV2 sameName = service.createSubscriber(json(targetRequest(
                ordersBus().substring(0, ordersBus().lastIndexOf('/') + 1) + BUS_REGION_ID,
                busParameters("{}"), "").replace("\"Name\":\"s\"", "\"Name\":\"t\"")), REGION);

        assertEquals(busTarget("eu-west-1", "elsewhere"), other.getInvokeConfiguration().path("TargetArn").asString());
        assertEquals("{}", sameName.getInvokeConfiguration().path("EventBusV2Parameters").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"event-busv2", "event-busv2/orders", "event-busv2/orders/id/extra", "event-busv2//id",
            "event-busv2/orders/"})
    void createSubscriber_busTargetOfTheWrongForm_awsMessage(String resource) {
        assertInvalidInput("InvokeConfiguration.TargetArn: TargetArn resource must be of the form "
                + "event-busv2/{name}/{id}", targetRequest("arn:aws:events:us-east-1:000000000000:" + resource, "", ""));
    }

    @Test
    void createSubscriber_eventsRuleTarget_isRefused() {
        String target = "arn:aws:events:us-east-1:000000000000:rule/default";
        assertInvalidInput("Floci delivers EventBridge V2 events only to Amazon SQS queues, Amazon SNS topics, AWS "
                + "Lambda functions, EventBridge V2 event buses, EventBridge event buses and the "
                + "universal target aws-sdk:sqs:sendMessage; "
                + target + " is not one.",
                targetRequest(target, "", ""));
    }

    @Test
    void createSubscriber_busTarget_checksFormThenPartitionThenAccountThenBlockThenOwnBusThenModelThenSpaces() {
        String invalidParameters = busParameters("{\"DeduplicationConfiguration\":{},\"Metadata\":{\"k\":\" {% 1 %}\"}}");
        assertInvalidInput("InvokeConfiguration.TargetArn: TargetArn resource must be of the form "
                + "event-busv2/{name}/{id}", targetRequest("arn:aws-cn:events:eu-west-1:123456789012:event-busv2/a", "", ""));
        assertInvalidInput("InvokeConfiguration.TargetArn: TargetArn must be in partition aws",
                targetRequest("arn:aws-cn:events:eu-west-1:123456789012:event-busv2/a/b", "", ""));
        assertInvalidInput("Target resource account (123456789012) must match the subscriber account (000000000000)",
                targetRequest("arn:aws:events:eu-west-1:123456789012:event-busv2/a/b", "\"SqsParameters\":{}", ""));
        assertInvalidInput("SqsParameters is not supported for target " + ordersBus() + ". Expected EventBusV2Parameters",
                targetRequest(ordersBus(), "\"SqsParameters\":{}", ""));
        assertInvalidInput("InvokeConfiguration.TargetArn must not reference the subscriber's own event bus",
                targetRequest(ordersBus(), invalidParameters, ""));
        assertInvalidInput("1 validation error detected: Value at '" + DEDUP_PATH + "' failed to satisfy constraint: "
                + "Member must not be null", targetRequest(busTarget(REGION, "other"), invalidParameters, ""));
        assertInvalidInput("Expression must start with '{%' with no leading spaces", targetRequest(
                busTarget(REGION, "other"), busParameters("{\"Metadata\":{\"k\":\" {% 1 %}\"}}"), ""));
    }

    @Test
    void createSubscriber_busTargetModelConstraints_areCollected() {
        String target = busTarget(REGION, "other");
        StringBuilder metadata = new StringBuilder("{");
        for (int i = 0; i < 101; i++) {
            metadata.append(i == 0 ? "" : ",").append("\"k").append(i).append("\":\"v\"");
        }
        metadata.append("}");
        String tooLong = "Value at 'invokeConfiguration.eventBusV2Parameters.metadata' failed to satisfy constraint: "
                + "Member must have length less than or equal to 100";
        String notInEnum = "Value at '" + DEDUP_PATH + "' failed to satisfy constraint: Member must satisfy enum "
                + "value set: [CONTENT_BASED]";
        assertInvalidInput("1 validation error detected: " + tooLong,
                targetRequest(target, busParameters("{\"Metadata\":" + metadata + "}"), ""));
        assertInvalidInput("1 validation error detected: " + notInEnum, targetRequest(target,
                busParameters("{\"DeduplicationConfiguration\":{\"DeduplicationType\":\"NONE\"}}"), ""));
        assertInvalidInput("2 validation errors detected: " + tooLong + "; " + notInEnum, targetRequest(target,
                busParameters("{\"Metadata\":" + metadata + ",\"DeduplicationConfiguration\":"
                        + "{\"DeduplicationType\":\"NONE\"}}"), ""));
    }

    static Stream<Arguments> busExpressionsWithSurroundingSpaces() {
        return Stream.of(
                Arguments.of("{\"Metadata\":{\" {% 1 %}\":\"v\"}}",
                        "Expression must start with '{%' with no leading spaces"),
                Arguments.of("{\"Metadata\":{\"k\":\"{% 1 %} \"}}",
                        "Expression must end with '%}' with no trailing spaces"),
                Arguments.of("{\"SystemMetadata\":{\"EventGroupId\":\" {% 1 %} \"}}",
                        "Expression must start with '{%' and end with '%}' with no leading or trailing spaces"),
                Arguments.of("{\"SystemMetadata\":{\"DeduplicationId\":\" {% 1 %}\",\"EventGroupId\":\"{% 1 %} \"}}",
                        "Expression must start with '{%' with no leading spaces"));
    }

    @ParameterizedTest
    @MethodSource("busExpressionsWithSurroundingSpaces")
    void createSubscriber_busTargetExpressionWithSurroundingSpaces_awsMessage(String parameters, String message) {
        assertInvalidInput(message, targetRequest(busTarget(REGION, "other"), busParameters(parameters), ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{% ( %}", "{% %}", "{% 1 %} {% 2 %}", "", "literal"})
    void createSubscriber_busTargetExpressionWithoutASyntaxCheck_accepted(String value) {
        service.createSubscriber(json(targetRequest(busTarget(REGION, "other"), busParameters(
                "{\"Metadata\":{\"k\":\"" + value + "\",\"" + value + "\":\"v\"},"
                        + "\"SystemMetadata\":{\"DeduplicationId\":\"" + value + "\"}}"), "")), REGION);
    }

    @Test
    void createSubscriber_busTargetMaxBatchSize_isUpToOneHundred() {
        String target = busTarget(REGION, "other");
        service.createSubscriber(json(targetRequest(target, "", ",\"BatchConfiguration\":{\"MaxBatchSize\":100}")),
                REGION);
        assertInvalidInput("BatchConfiguration.MaxBatchSize must be between 1 and 100 for this target",
                targetRequest(target, "", ",\"BatchConfiguration\":{\"MaxBatchSize\":101}")
                        .replace("\"Name\":\"s\"", "\"Name\":\"t\""));
    }

    @Test
    void updateSubscriber_busParameters_areCheckedLikeCreateAndTheBlockMustMatchTheTarget() {
        SubscriberV2 bus = service.createSubscriber(json(targetRequest(busTarget(REGION, "other"), "", "")), REGION);
        SubscriberV2 queue = service.createSubscriber(json(targetRequest(QUEUE, "", "")
                .replace("\"Name\":\"s\"", "\"Name\":\"q\"")), REGION);

        AwsException refused = assertThrows(AwsException.class, () -> service.updateSubscriber(json(
                "{\"SubscriberArn\":\"" + bus.getArn() + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE
                        + "\",\"EventBusV2Parameters\":{\"DeduplicationConfiguration\":{}}}}"), REGION));
        AwsException mismatch = assertThrows(AwsException.class, () -> service.updateSubscriber(json(
                "{\"SubscriberArn\":\"" + queue.getArn() + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE
                        + "\",\"EventBusV2Parameters\":{}}}"), REGION));

        assertEquals("1 validation error detected: Value at '" + DEDUP_PATH + "' failed to satisfy constraint: "
                + "Member must not be null", refused.getMessage());
        assertEquals("EventBusV2Parameters is not supported for target " + QUEUE + ". Expected SqsParameters",
                mismatch.getMessage());
        SubscriberV2 updated = service.updateSubscriber(json("{\"SubscriberArn\":\"" + bus.getArn()
                + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE + "\",\"EventBusV2Parameters\":{}}}"), REGION);
        assertEquals(busTarget(REGION, "other"), updated.getInvokeConfiguration().path("TargetArn").asString());
    }

    private void assertInvalidInput(String message, String request) {
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(request), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    private String ordersBus() {
        if (ordersBus == null) {
            ordersBus = bus("orders");
        }
        return ordersBus;
    }

    private String targetRequest(String target, String parameters, String extra) {
        return "{\"Name\":\"s\",\"EventBusArn\":\"" + ordersBus() + "\",\"InvokeConfiguration\":{\"TargetArn\":\""
                + target + "\",\"RoleArn\":\"" + ROLE + "\"" + (parameters.isEmpty() ? "" : "," + parameters) + "}"
                + extra + "}";
    }

    static Stream<Arguments> refusedTransformers() {
        return Stream.of(
                Arguments.of("{}", "Transformer.Type is required when Transformer is provided"),
                Arguments.of("{\"JsonataConfiguration\":{\"Expression\":\"{% 1 %}\"}}",
                        "Transformer.Type is required when Transformer is provided"),
                Arguments.of("{\"Type\":\"JSONATA\"}",
                        "JsonataConfiguration is required when Transformer.Type is JSONATA"),
                Arguments.of("{\"Type\":\"RAW\",\"JsonataConfiguration\":{\"Expression\":\"{% 1 %}\"}}",
                        "JsonataConfiguration must not be provided when Transformer.Type is RAW"),
                Arguments.of("{\"Type\":\"WITH_METADATA\",\"JsonataConfiguration\":{\"Expression\":\"{% 1 %}\"}}",
                        "JsonataConfiguration must not be provided when Transformer.Type is WITH_METADATA"),
                Arguments.of("{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\"{% 1 + %}\"}}",
                        "JsonataConfiguration.Expression is not a valid JSONata expression."),
                Arguments.of("{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\"{% %}\"}}",
                        "JsonataConfiguration.Expression is not a valid JSONata expression."),
                Arguments.of("{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\"{% 1 %} {% 2 %}\"}}",
                        "JsonataConfiguration.Expression is not a valid JSONata expression."),
                Arguments.of("{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{}}",
                        "1 validation error detected: " + EXPRESSION_PATH + "Member must not be null"),
                Arguments.of("{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\" {% 1 %}\"}}",
                        "1 validation error detected: " + EXPRESSION_PATH + EXPRESSION_PATTERN),
                Arguments.of("{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\"abc\"}}",
                        "1 validation error detected: " + EXPRESSION_PATH + EXPRESSION_PATTERN),
                Arguments.of("{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\"{% 1"
                        + " ".repeat(8187) + "%}\"}}",
                        "1 validation error detected: " + EXPRESSION_PATH
                                + "Member must have length less than or equal to 8192"));
    }

    @ParameterizedTest
    @MethodSource("refusedTransformers")
    void createSubscriber_transformerOfAnotherShape_awsMessage(String transformer, String message) {
        String bus = bus("orders");

        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(subscriberRequest("s",
                bus, ",\"Transformer\":" + transformer)), REGION));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }

    @Test
    void createSubscriber_jsonataTransformerOfEightThousandOneHundredNinetyTwoCharacters_accepted() {
        String expression = "{% 1" + " ".repeat(8186) + "%}";
        assertEquals(8192, expression.length());

        SubscriberV2 subscriber = service.createSubscriber(json(subscriberRequest("s", bus("orders"),
                ",\"Transformer\":{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\""
                        + expression + "\"}}")), REGION);

        assertEquals(expression, subscriber.getTransformer().path("JsonataConfiguration").path("Expression")
                .asString());
    }

    @Test
    void createSubscriber_jsonataTransformer_isStoredAndDescribedAsGiven() {
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus("orders"),
                ",\"Transformer\":{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":"
                        + "\"{% $events.Data.detail %}\"}}")), REGION);

        EventBridgeV2Handler handler = new EventBridgeV2Handler(service, MAPPER, mock(OpenFormatDecoder.class));
        JsonNode described = (JsonNode) handler.handle("DescribeSubscriber",
                json("{\"SubscriberArn\":\"" + created.getArn() + "\"}"), REGION, null).getEntity();

        assertEquals(json("{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":"
                + "\"{% $events.Data.detail %}\"}}"), described.path("Transformer"));
    }

    @Test
    void updateSubscriber_toAJsonataTransformer_replacesTheTransformer() {
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus("orders"),
                ",\"Transformer\":{\"Type\":\"WITH_METADATA\"}")), REGION);

        SubscriberV2 updated = service.updateSubscriber(json("{\"SubscriberArn\":\"" + created.getArn()
                + "\",\"Transformer\":{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":"
                + "\"{% 'x' %}\"}}}"), REGION);

        assertEquals("JSONATA", updated.getTransformer().path("Type").asString());
        assertEquals("{% 'x' %}", updated.getTransformer().path("JsonataConfiguration").path("Expression").asString());
    }

    @Test
    void deleteEventBus_withASubscriber_resourceInUse() {
        String bus = bus("orders");
        SubscriberV2 subscriber = service.createSubscriber(json(subscriberRequest("s", bus, "")), REGION);
        AwsException e = assertThrows(AwsException.class, () -> service.deleteEventBus(bus, REGION));
        assertEquals("ResourceInUseException", e.getErrorCode());
        service.deleteSubscriber(subscriber.getArn(), REGION);
        service.deleteEventBus(bus, REGION);
        assertTrue(service.findEventBus(bus, REGION).isEmpty());
    }

    @Test
    void restoreSubscriberPutsADeletedSubscriberBackUnderItsOwnArn() {
        String bus = bus("orders");
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus, ",\"Description\":\"d\"")),
                REGION);
        service.deleteSubscriber(created.getArn(), REGION);

        service.restoreSubscriber(created, REGION);

        SubscriberV2 restored = service.findSubscriber(created.getArn(), REGION).orElseThrow();
        assertEquals("d", restored.getDescription());
        assertEquals(created.getCreationTime(), restored.getCreationTime());
        assertEquals(created.getArn(), service.restoreSubscriber(created, REGION).getArn(), "a repeat is a no-op");
    }

    @Test
    void restoreSubscriberPutsBackSettingsAnUpdateChangedInPlace() throws Exception {
        String bus = bus("orders");
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus, ",\"Description\":\"old\"")),
                REGION);
        SubscriberV2 before = snapshot(created, SubscriberV2.class);
        service.replaceSubscriberSettings(created.getArn(), json(subscriberRequest("s", bus,
                ",\"Description\":\"new\"")), REGION);

        service.restoreSubscriber(before, REGION);

        assertEquals("old", service.findSubscriber(created.getArn(), REGION).orElseThrow().getDescription());
    }

    @Test
    void restoreEventBusPutsBackSettingsAnUpdateChangedInPlace() throws Exception {
        String bus = service.createEventBus(json("{\"Name\":\"orders\",\"Description\":\"old\","
                + "\"Tags\":{\"team\":\"a\"}}"), REGION).getArn();
        EventBusV2 before = snapshot(service.findEventBus(bus, REGION).orElseThrow(), EventBusV2.class);
        service.replaceEventBusSettings(bus, json("{\"Name\":\"orders\",\"Description\":\"new\"}"), REGION);

        service.restoreEventBus(before, REGION);

        EventBusV2 restored = service.findEventBus(bus, REGION).orElseThrow();
        assertEquals("old", restored.getDescription());
        assertEquals(Map.of("team", "a"), restored.getTags());
    }

    @Test
    void restoreEventBusKeepsTheSequenceNumbersPublishedSinceTheSnapshot() throws Exception {
        String bus = bus("orders");
        EventBusV2 before = snapshot(service.findEventBus(bus, REGION).orElseThrow(), EventBusV2.class);
        String event = "{\"EventBusArn\":\"" + bus + "\",\"Entries\":["
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}";
        assertEquals("10000000000000003000", service.putEvents(json(event), REGION).getFirst().sequenceNumber());

        service.restoreEventBus(before, REGION);

        assertEquals("10000000000000004000", service.putEvents(json(event), REGION).getFirst().sequenceNumber());
    }

    @Test
    void restoreEventBus_busGone_resourceNotFound() throws Exception {
        String bus = bus("orders");
        EventBusV2 before = snapshot(service.findEventBus(bus, REGION).orElseThrow(), EventBusV2.class);
        service.deleteEventBus(bus, REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.restoreEventBus(before, REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void restoreSubscriber_nameTakenByAnotherSubscriber_resourceAlreadyExists() {
        String bus = bus("orders");
        SubscriberV2 deleted = service.createSubscriber(json(subscriberRequest("s", bus, "")), REGION);
        service.deleteSubscriber(deleted.getArn(), REGION);
        service.createSubscriber(json(subscriberRequest("s", bus, "")), REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.restoreSubscriber(deleted, REGION));
        assertEquals("ResourceAlreadyExistsException", e.getErrorCode());
        assertEquals("Resource already exists", e.getMessage());
    }

    @Test
    void deleteSubscriber_unknown_resourceNotFound() {
        AwsException e = assertThrows(AwsException.class, () -> service.deleteSubscriber(
                "arn:aws:events:us-east-1:000000000000:subscriber/s/abcdefghijklmnopqrstuvwxy", REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void deleteWithoutAnArn_invalidInput() {
        AwsException bus = assertThrows(AwsException.class, () -> service.deleteEventBus(json("{}"), REGION));
        assertEquals("InvalidInputException", bus.getErrorCode());
        AwsException subscriber = assertThrows(AwsException.class, () -> service.deleteSubscriber(json("{}"), REGION));
        assertEquals("InvalidInputException", subscriber.getErrorCode());
    }

    @Test
    void createSubscriberStoresAPointInTimeAsEpochSeconds() {
        SubscriberV2 subscriber = service.createSubscriber(json(subscriberRequest("s", bus("orders"),
                ",\"StartingPosition\":\"POINT_IN_TIME\",\"PointInTimeConfiguration\":{\"PointType\":\"TIMESTAMP\","
                        + "\"StartingPoint\":1793188800.05,\"EndPoint\":1793188800.1}")), REGION);

        JsonNode pointInTime = subscriber.getPointInTimeConfiguration();
        assertTrue(pointInTime.path("StartingPoint").isNumber());
        assertEquals(0, new BigDecimal("1793188800.05").compareTo(pointInTime.path("StartingPoint").decimalValue()));
        assertEquals(0, new BigDecimal("1793188800.1").compareTo(pointInTime.path("EndPoint").decimalValue()));
        assertEquals("TIMESTAMP", pointInTime.path("PointType").asString());
    }

    @Test
    void createSubscriber_pointInTimeThatIsNotATimestamp_invalidInput() {
        String bus = bus("orders");
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(subscriberRequest("s",
                bus, ",\"StartingPosition\":\"POINT_IN_TIME\",\"PointInTimeConfiguration\":{\"PointType\":"
                        + "\"TIMESTAMP\",\"StartingPoint\":\"2026-01-01T00:00:00Z\"}")), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
    }

    @Test
    void updateSubscriberStoresANewSubscriberAndLeavesTheOneAReaderHeldUnchanged() {
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus("orders"),
                ",\"Description\":\"d\"")), REGION);
        SubscriberV2 held = service.findSubscriber(created.getArn(), REGION).orElseThrow();

        service.updateSubscriber(json("{\"SubscriberArn\":\"" + created.getArn() + "\",\"State\":\"STOPPED\","
                + "\"Description\":\"changed\"}"), REGION);

        assertEquals("d", held.getDescription());
        assertEquals(EventBridgeV2Service.RUNNING, held.getState());
        SubscriberV2 stored = service.findSubscriber(created.getArn(), REGION).orElseThrow();
        assertEquals("changed", stored.getDescription());
        assertEquals("STOPPED", stored.getState());
        assertEquals(created.getCreationTime(), stored.getCreationTime());
    }

    @Test
    void replaceSubscriberSettingsClearsWhatTheRequestLeavesOut() {
        String bus = bus("orders");
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus,
                ",\"Description\":\"d\",\"FilterConfiguration\":{\"Filters\":[{\"Scope\":\"DATA\","
                        + "\"Pattern\":\"{\\\"source\\\":[\\\"a\\\"]}\"}]}")), REGION);
        SubscriberV2 updated = service.replaceSubscriberSettings(created.getArn(),
                json(subscriberRequest("s", bus, ",\"State\":\"STOPPED\"")), REGION);
        assertNull(updated.getDescription());
        assertNull(updated.getFilterConfiguration());
        assertEquals("STOPPED", updated.getState());
        assertEquals(created.getArn(), updated.getArn());
    }

    @Test
    void replaceSubscriberSettings_invalidSetting_leavesTheSubscriberAsItWas() {
        String bus = bus("orders");
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus, ",\"Description\":\"d\"")),
                REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.replaceSubscriberSettings(created.getArn(),
                json(subscriberRequest("s", bus, ",\"Description\":\"changed\",\"State\":\"STOPPED\","
                        + "\"RetryPolicy\":{\"MaxRetryAttempts\":999}")), REGION));

        assertEquals("InvalidInputException", e.getErrorCode());
        SubscriberV2 unchanged = service.findSubscriber(created.getArn(), REGION).orElseThrow();
        assertEquals("d", unchanged.getDescription());
        assertEquals(EventBridgeV2Service.RUNNING, unchanged.getState());
        assertNull(unchanged.getRetryPolicy());
    }

    @Test
    void replaceEventBusSettings_invalidSetting_leavesTheBusAsItWas() {
        String arn = service.createEventBus(json("{\"Name\":\"orders\",\"Description\":\"d\"}"), REGION).getArn();

        AwsException e = assertThrows(AwsException.class, () -> service.replaceEventBusSettings(arn,
                json("{\"Name\":\"orders\",\"Description\":\"changed\",\"StorageConfiguration\":"
                        + "{\"RetentionPeriodInDays\":999}}"), REGION));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals("d", service.findEventBus(arn, REGION).orElseThrow().getDescription());
    }

    @Test
    void updateSubscriberChangesWhatTheRequestGivesAndKeepsTheRest() {
        String bus = bus("orders");
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus,
                ",\"Description\":\"d\",\"Tags\":{\"team\":\"orders\"},\"FilterConfiguration\":{\"Filters\":[{"
                        + "\"Scope\":\"DATA\",\"Pattern\":\"{\\\"source\\\":[\\\"a\\\"]}\"}]}")), REGION);
        Instant createdAt = created.getCreationTime();

        SubscriberV2 updated = service.updateSubscriber(json("{\"SubscriberArn\":\"" + created.getArn()
                + "\",\"State\":\"STOPPED\",\"InvokeConfiguration\":{\"RoleArn\":"
                + "\"arn:aws:iam::000000000000:role/Other\",\"SqsParameters\":{\"MessageGroupId\":\"g\"}}}"), REGION);

        assertEquals("STOPPED", updated.getState());
        assertEquals("d", updated.getDescription());
        assertEquals("{\"source\":[\"a\"]}", updated.getFilterConfiguration().path("Filters").path(0).path("Pattern")
                .asString());
        assertEquals(Map.of("team", "orders"), updated.getTags());
        assertEquals(QUEUE, updated.getInvokeConfiguration().path("TargetArn").asString(), "the target is kept");
        assertEquals("arn:aws:iam::000000000000:role/Other", updated.getInvokeConfiguration().path("RoleArn").asString());
        assertEquals("g", updated.getInvokeConfiguration().path("SqsParameters").path("MessageGroupId").asString());
        assertEquals(createdAt, updated.getCreationTime());
    }

    @Test
    void updateSubscriber_invalidSetting_leavesTheSubscriberAsItWas() {
        String bus = bus("orders");
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus, ",\"Description\":\"d\"")),
                REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json("{\"SubscriberArn\":\""
                + created.getArn() + "\",\"Description\":\"changed\",\"RetryPolicy\":{\"MaxRetryAttempts\":999}}"),
                REGION));

        assertEquals("InvalidInputException", e.getErrorCode());
        SubscriberV2 unchanged = service.findSubscriber(created.getArn(), REGION).orElseThrow();
        assertEquals("d", unchanged.getDescription());
        assertNull(unchanged.getRetryPolicy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"ResumePosition\":\"FIRST\"", "\"State\":\"PAUSED\"",
            "\"InvokeConfiguration\":{\"RoleArn\":\"arn:aws:iam::000000000000:role/r\",\"TargetArn\":\"" + QUEUE + "\"}",
            "\"FilterConfiguration\":{\"Filters\":[{\"Scope\":\"DATA\",\"Pattern\":\"{\\\"a\\\":[{\\\"wildcard\\\":\\\"*\\\"}]}\"}]}"})
    void updateSubscriber_invalidRequest_invalidInput(String member) {
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus("orders"), "")), REGION);
        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json("{\"SubscriberArn\":\""
                + created.getArn() + "\"," + member + "}"), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
    }

    @Test
    void updateSubscriber_unknown_resourceNotFound() {
        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json("{\"SubscriberArn\":"
                + "\"arn:aws:events:us-east-1:000000000000:subscriber/s/abcdefghijklmnopqrstuvwxy\"}"), REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void describeSubscriberFindsASubscriberByItsArn() {
        SubscriberV2 created = service.createSubscriber(json(subscriberRequest("s", bus("orders"), "")), REGION);
        assertEquals("s", service.describeSubscriber(json("{\"SubscriberArn\":\"" + created.getArn() + "\"}"), REGION)
                .getName());
        AwsException absent = assertThrows(AwsException.class, () -> service.describeSubscriber(json("{}"), REGION));
        assertEquals("InvalidInputException", absent.getErrorCode());
    }

    @Test
    void listSubscribersPagesTheRegionsOrOneBussSubscribers() {
        String orders = bus("orders");
        String billing = bus("billing");
        for (String name : List.of("orders-b", "orders-a", "audit")) {
            service.createSubscriber(json(subscriberRequest(name, orders, "")), REGION);
        }
        service.createSubscriber(json(subscriberRequest("orders-c", billing, "")), REGION);

        PaginatedResult<SubscriberV2> first = service.listSubscribers(json("{\"EventBusArn\":\"" + orders
                + "\",\"NamePrefix\":\"orders\",\"MaxResults\":1}"), REGION);
        assertEquals(List.of("orders-a"), first.items().stream().map(SubscriberV2::getName).toList());
        PaginatedResult<SubscriberV2> second = service.listSubscribers(json("{\"EventBusArn\":\"" + orders
                + "\",\"NamePrefix\":\"orders\",\"MaxResults\":1,\"NextToken\":\"" + first.nextToken() + "\"}"), REGION);
        assertEquals(List.of("orders-b"), second.items().stream().map(SubscriberV2::getName).toList());
        assertNull(second.nextToken());

        assertEquals(List.of("orders-c", "audit", "orders-a", "orders-b"), service.listSubscribers(json("{}"), REGION)
                .items().stream().map(SubscriberV2::getName).toList(), "every bus's, by bus then name");

        AwsException e = assertThrows(AwsException.class, () -> service.listSubscribers(json("{\"EventBusArn\":"
                + "\"arn:aws:events:us-east-1:000000000000:event-busv2/none/abcdefghijklmnopqrstuvwxy\"}"), REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    // ──────────────────────────── PutEvents ────────────────────────────

    @Test
    void putEventsDeliversAMatchingEventInTheEventBridgeEnvelope() {
        String bus = bus("orders");
        SubscriberV2 large = service.createSubscriber(json(subscriberRequest("large", bus,
                ",\"FilterConfiguration\":{\"Filters\":[{\"Scope\":\"DATA\",\"Pattern\":"
                        + "\"{\\\"detail\\\":{\\\"total\\\":[{\\\"numeric\\\":[\\\">\\\",500]}]}}\"},"
                        + "{\"Scope\":\"SYSTEM_METADATA\",\"Pattern\":\"{\\\"aws:Source\\\":[\\\"shop\\\"]}\"}]}")),
                REGION);

        List<EventBridgeV2Service.PutEventsResult> results = service.putEvents(json("{\"EventBusArn\":\"" + bus
                + "\",\"Entries\":[{\"Source\":\"shop\",\"DetailType\":\"Order Placed\",\"Detail\":\"{\\\"total\\\":750}\"},"
                + "{\"Source\":\"shop\",\"DetailType\":\"Order Placed\",\"Detail\":\"{\\\"total\\\":10}\"},"
                + "{\"Source\":\"other\",\"DetailType\":\"Order Placed\",\"Detail\":\"{\\\"total\\\":900}\"}]}"), REGION);

        assertEquals(3, results.size());
        assertEquals(List.of("10000000000000003000", "10000000000000003001", "10000000000000003002"),
                numbersOf(results));
        ArgumentCaptor<SubscriberV2> delivered = ArgumentCaptor.forClass(SubscriberV2.class);
        ArgumentCaptor<List<PublishedEvent>> events = ArgumentCaptor.captor();
        verify(delivery, times(1)).deliver(delivered.capture(), events.capture());
        assertEquals(large.getArn(), delivered.getValue().getArn());
        assertEquals(1, events.getValue().size());
        JsonNode data = events.getValue().getFirst().data();
        assertEquals("0", data.path("version").asString());
        assertEquals(results.getFirst().eventId(), data.path("id").asString());
        assertEquals("Order Placed", data.path("detail-type").asString());
        assertEquals("shop", data.path("source").asString());
        assertEquals(ACCOUNT, data.path("account").asString());
        assertEquals(REGION, data.path("region").asString());
        assertEquals("2026-10-28T12:00:00Z", data.path("time").asString());
        assertEquals(750, data.path("detail").path("total").asInt());
        PublishedEvent published = events.getValue().getFirst();
        assertEquals("application/eventbridge+json", published.systemMetadata().path("ContentType").asString());
        assertEquals("10000000000000003000", published.systemMetadata().path("aws:SequenceNumber").asString());
    }

    @Test
    void putEventsWithoutSystemMetadata_usesOneRandomUuidForBothIds() {
        List<PublishedEvent> published = putAndCapture("");

        JsonNode system = published.getFirst().systemMetadata();
        String id = system.path("DeduplicationId").asString();
        assertEquals(id, UUID.fromString(id).toString());
        assertEquals(id, system.path("EventGroupId").asString());
        assertNotEquals(published.getFirst().data().path("id").asString(), id);
    }

    @Test
    void putEventsWithEmptySystemMetadata_usesOneRandomUuidForBothIds() {
        JsonNode system = putAndCapture(",\"SystemMetadata\":{}").getFirst().systemMetadata();

        String id = system.path("DeduplicationId").asString();
        assertEquals(id, UUID.fromString(id).toString());
        assertEquals(id, system.path("EventGroupId").asString());
    }

    @Test
    void putEventsWithOnlyADeduplicationId_usesItForTheGroupToo() {
        JsonNode system = putAndCapture(",\"SystemMetadata\":{\"DeduplicationId\":\"d1\"}").getFirst()
                .systemMetadata();

        assertEquals("d1", system.path("DeduplicationId").asString());
        assertEquals("d1", system.path("EventGroupId").asString());
    }

    @Test
    void putEventsWithOnlyAGroupId_getsARandomUuidDeduplicationId() {
        PublishedEvent published = putAndCapture(",\"SystemMetadata\":{\"EventGroupId\":\"g1\"}").getFirst();

        JsonNode system = published.systemMetadata();
        String id = system.path("DeduplicationId").asString();
        assertEquals("g1", system.path("EventGroupId").asString());
        assertEquals(id, UUID.fromString(id).toString());
        assertNotEquals(published.data().path("id").asString(), id);
    }

    @Test
    void putEventsWithBothIds_keepsThem() {
        JsonNode system = putAndCapture(",\"SystemMetadata\":{\"EventGroupId\":\"g2\","
                + "\"DeduplicationId\":\"d2\"}").getFirst().systemMetadata();

        assertEquals("g2", system.path("EventGroupId").asString());
        assertEquals("d2", system.path("DeduplicationId").asString());
    }

    @Test
    void putEvents_twoEntries_getDifferentGeneratedIds() {
        String bus = bus("orders");
        service.createSubscriber(json(subscriberRequest("all", bus, "")), REGION);

        service.putEvents(json("{\"EventBusArn\":\"" + bus + "\",\"Entries\":["
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"},"
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), REGION);

        ArgumentCaptor<List<PublishedEvent>> events = ArgumentCaptor.captor();
        verify(delivery).deliver(any(), events.capture());
        List<String> ids = events.getValue().stream()
                .map(event -> event.systemMetadata().path("DeduplicationId").asString()).toList();
        assertEquals(2, ids.size());
        assertNotEquals(ids.get(0), ids.get(1));
    }

    @Test
    void putEvents_systemMetadataKeysFollowTheAwsOrder() {
        JsonNode system = putAndCapture("").getFirst().systemMetadata();

        assertEquals(List.of("EventGroupId", "DeduplicationId", "ContentType", "aws:IngestionTime", "aws:Source",
                "aws:DetailType", "aws:EventId", "aws:SequenceNumber", "aws:DeliveryType"),
                system.propertyStream().map(Map.Entry::getKey).toList());
    }

    @Test
    void putEvents_ingestionTimeKeepsThreeFractionDigitsAtAWholeSecond() {
        EventBridgeV2Service at = serviceAt(Instant.parse("2026-12-02T06:13:46Z"));

        JsonNode system = putAndCapture(at, "").getFirst().systemMetadata();

        assertEquals("2026-12-02T06:13:46.000Z", system.path("aws:IngestionTime").asString());
    }

    @Test
    void putEvents_ingestionTimeTruncatesToMilliseconds() {
        EventBridgeV2Service at = serviceAt(Instant.parse("2026-12-02T06:13:46.379987654Z"));

        JsonNode system = putAndCapture(at, "").getFirst().systemMetadata();

        assertEquals("2026-12-02T06:13:46.379Z", system.path("aws:IngestionTime").asString());
    }

    @Test
    void putEventsSkipsAStoppedSubscriberAndRefusesAMalformedDetailAlone() {
        String bus = bus("orders");
        service.createSubscriber(json(subscriberRequest("s", bus, ",\"State\":\"STOPPED\"")), REGION);

        List<EventBridgeV2Service.PutEventsResult> results = service.putEvents(json("{\"EventBusArn\":\"" + bus
                + "\",\"Entries\":[{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"not json\"},"
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), REGION);

        assertEquals("MalformedDetail", results.getFirst().errorCode());
        assertEquals("Detail is not valid JSON", results.getFirst().errorMessage());
        assertNull(results.get(1).errorCode());
        verify(delivery, never()).deliver(any(), any());
    }

    @Test
    void putEvents_malformedTime_failsTheRequestWithoutUsingASequenceNumber() {
        String bus = bus("orders");
        service.createSubscriber(json(subscriberRequest("s", bus, "")), REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.putEvents(json("{\"EventBusArn\":\"" + bus
                + "\",\"Entries\":[{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"},"
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\",\"Time\":\"yesterday\"}]}"), REGION));
        assertEquals("SerializationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertNull(e.getMessage());
        verify(delivery, never()).deliver(any(), any());

        List<EventBridgeV2Service.PutEventsResult> results = service.putEvents(json("{\"EventBusArn\":\"" + bus
                + "\",\"Entries\":[{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), REGION);
        assertEquals("10000000000000003000", results.getFirst().sequenceNumber());
    }

    @Test
    void putEvents_timeOfTheWrongTypeAfterAnEmptySource_serializationExceptionWins() {
        String bus = bus("orders");

        AwsException e = assertThrows(AwsException.class, () -> service.putEvents(json("{\"EventBusArn\":\"" + bus
                + "\",\"Entries\":[{\"Source\":\"\",\"DetailType\":\"t\",\"Detail\":\"{}\"},"
                + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\",\"Time\":\"yesterday\"}]}"),
                REGION));

        assertEquals("SerializationException", e.getErrorCode());
        assertNull(e.getMessage());
    }

    @Test
    void putEvents_emptyEntries_quotesTheEmptyList() {
        String bus = bus("orders");

        AwsException e = assertThrows(AwsException.class,
                () -> service.putEvents(json("{\"EventBusArn\":\"" + bus + "\",\"Entries\":[]}"), REGION));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals("1 validation error detected: Value '[]' at 'entries' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", e.getMessage());
    }

    @Test
    void concurrentPutEventsDeliverInSequenceOrder() throws Exception {
        String bus = bus("orders");
        service.createSubscriber(json(subscriberRequest("fifo", bus, ",\"Type\":\"FIFO\"")), REGION);
        List<Long> delivered = Collections.synchronizedList(new ArrayList<>());
        doAnswer(invocation -> {
            List<PublishedEvent> events = invocation.getArgument(1);
            for (PublishedEvent event : events) {
                String number = event.systemMetadata().path("aws:SequenceNumber").asString();
                delivered.add(Long.parseLong(number.substring(1)));
            }
            Thread.yield();
            return null;
        }).when(delivery).deliver(any(), any());

        int threads = 8;
        int requestsPerThread = 50;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> requests = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            requests.add(executor.submit(() -> {
                start.await();
                for (int i = 0; i < requestsPerThread; i++) {
                    service.putEvents(json("{\"EventBusArn\":\"" + bus + "\",\"Entries\":["
                            + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"},"
                            + "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), REGION);
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> request : requests) {
            request.get(30, TimeUnit.SECONDS);
        }
        executor.shutdown();

        List<Long> expected = LongStream.rangeClosed(1, threads * requestsPerThread)
                .flatMap(call -> LongStream.of(2000 + 1000 * call, 2001 + 1000 * call)).boxed().toList();
        assertEquals(expected, delivered);
    }

    @Test
    void putEvents_newBus_startsAt3000AndMovesBy1000PerCall() {
        String bus = busWithSubscriber("orders");
        String entry = "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}";

        List<EventBridgeV2Service.PutEventsResult> first = putEntries(bus, "", entry);
        List<EventBridgeV2Service.PutEventsResult> second = putEntries(bus, "", entry, entry, entry);

        assertEquals(List.of("10000000000000003000"), numbersOf(first));
        assertEquals(List.of("10000000000000004000", "10000000000000004001", "10000000000000004002"),
                numbersOf(second));
    }

    @Test
    void putEvents_failedAndDeduplicatedEntries_takeNoNumberAndDoNotShiftTheLaterOnes() {
        String bus = busWithSubscriber("orders");
        putEntries(bus, "", dedupEntry("g1", "d1"));

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, "", dedupEntry("g1", "d2"),
                dedupEntry("g1", "d1"), "{\"Source\":\"a\",\"DetailType\":\"t\"}",
                "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"[1]\"}", dedupEntry("g1", "d3"));

        assertEquals(Arrays.asList("10000000000000004000", "10000000000000003000", null, null,
                "10000000000000004001"), numbersOf(results));
    }

    @Test
    void putEvents_callThatPublishesNothing_takesNoBlock() {
        String bus = busWithSubscriber("orders");
        putEntries(bus, "", dedupEntry("g1", "d1"));

        putEntries(bus, "", "{\"Source\":\"a\",\"DetailType\":\"t\"}");
        putEntries(bus, "", dedupEntry("g1", "d1"));
        List<EventBridgeV2Service.PutEventsResult> next = putEntries(bus, "", dedupEntry("g1", "d2"));

        assertEquals(List.of("10000000000000004000"), numbersOf(next));
    }

    private static List<String> numbersOf(List<EventBridgeV2Service.PutEventsResult> results) {
        return results.stream().map(EventBridgeV2Service.PutEventsResult::sequenceNumber).toList();
    }

    @Test
    void putEventsRepeatingAGroupAndId_deduplicatesWithTheFirstIdsAndTakesNoSequenceNumber() {
        String bus = busWithSubscriber("orders");

        EventBridgeV2Service.PutEventsResult first = putEntries(bus, "", dedupEntry("g1", "d1")).getFirst();
        EventBridgeV2Service.PutEventsResult second = putEntries(bus, "", "{\"Source\":\"b\","
                + "\"DetailType\":\"u\",\"Detail\":\"{\\\"x\\\":1}\",\"SystemMetadata\":{\"EventGroupId\":"
                + "\"g1\",\"DeduplicationId\":\"d1\"}}").getFirst();
        EventBridgeV2Service.PutEventsResult next = putEntries(bus, "", dedupEntry("g1", "d2")).getFirst();

        assertEquals("PUBLISHED", first.successCode());
        assertEquals("DEDUPLICATED", second.successCode());
        assertEquals(first.eventId(), second.eventId());
        assertEquals(first.sequenceNumber(), second.sequenceNumber());
        assertNull(second.errorCode());
        assertEquals("10000000000000004000", next.sequenceNumber());
        assertEquals(2, delivered(2).size());
    }

    @Test
    void putEventsWithAnotherGroupOrOnlyAnId_publishesAgain() {
        String bus = busWithSubscriber("orders");

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, "", dedupEntry("g1", "d1"),
                dedupEntry("g2", "d1"), dedupEntry(null, "d1"));

        assertEquals(List.of("PUBLISHED", "PUBLISHED", "PUBLISHED"),
                results.stream().map(EventBridgeV2Service.PutEventsResult::successCode).toList());
    }

    @Test
    void putEventsRepeatingInOneCall_deduplicatesTheSecond() {
        String bus = busWithSubscriber("orders");

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, "", dedupEntry("g1", "d1"),
                dedupEntry("g1", "d1"));

        assertEquals("DEDUPLICATED", results.get(1).successCode());
        assertEquals(results.get(0).eventId(), results.get(1).eventId());
        assertEquals(1, delivered(1).size());
    }

    @Test
    void putEventsMalformedDetail_recordsNothing() {
        String bus = busWithSubscriber("orders");
        String malformed = "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"[1]\",\"SystemMetadata\":"
                + "{\"EventGroupId\":\"g1\",\"DeduplicationId\":\"d1\"}}";

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, "", malformed, dedupEntry("g1", "d1"));

        assertEquals("MalformedDetail", results.get(0).errorCode());
        assertNull(results.get(0).successCode());
        assertEquals("PUBLISHED", results.get(1).successCode());
    }

    @Test
    void putEventsRepeatingOnAnotherBus_publishes() {
        String first = busWithSubscriber("orders");
        String second = busWithSubscriber("billing");

        putEntries(first, "", dedupEntry("g1", "d1"));

        assertEquals("PUBLISHED", putEntries(second, "", dedupEntry("g1", "d1")).getFirst().successCode());
    }

    @Test
    void putEventsIdsCompareLiterally() {
        String bus = busWithSubscriber("orders");

        putEntries(bus, "", dedupEntry("g1", "d1"));

        assertEquals("PUBLISHED", putEntries(bus, "", dedupEntry("G1", "d1")).getFirst().successCode());
        assertEquals("PUBLISHED", putEntries(bus, "", dedupEntry("g1", "d1 ")).getFirst().successCode());
    }

    @Test
    void putEventsDeduplicationWindow_endsFiveMinutesAfterTheFirstPublish() {
        ManualClock clock = new ManualClock(NOW);
        service = serviceWith(clock);
        String bus = busWithSubscriber("orders");

        putEntries(bus, "", dedupEntry("g1", "d1"));
        clock.advance(Duration.ofMinutes(4).plusSeconds(59));

        assertEquals("DEDUPLICATED", putEntries(bus, "", dedupEntry("g1", "d1")).getFirst().successCode());

        clock.advance(Duration.ofSeconds(1));

        assertEquals("PUBLISHED", putEntries(bus, "", dedupEntry("g1", "d1")).getFirst().successCode());
    }

    @Test
    void putEventsDuplicateInsideTheWindow_doesNotExtendIt() {
        ManualClock clock = new ManualClock(NOW);
        service = serviceWith(clock);
        String bus = busWithSubscriber("orders");

        putEntries(bus, "", dedupEntry("g1", "d1"));
        clock.advance(Duration.ofMinutes(2).plusSeconds(30));
        assertEquals("DEDUPLICATED", putEntries(bus, "", dedupEntry("g1", "d1")).getFirst().successCode());
        clock.advance(Duration.ofMinutes(2).plusSeconds(30));

        assertEquals("PUBLISHED", putEntries(bus, "", dedupEntry("g1", "d1")).getFirst().successCode());
    }

    @Test
    void putEventsContentBased_deduplicatesSameContentWhateverTheTimeOrSuppliedId() {
        String bus = busWithSubscriber("orders");
        String content = "\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{\\\"x\\\":1}\"";

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, CONTENT_BASED,
                "{" + content + "}",
                "{" + content + ",\"Time\":1700000000,\"SystemMetadata\":{\"DeduplicationId\":\"other\"}}");

        assertEquals("PUBLISHED", results.get(0).successCode());
        assertEquals("DEDUPLICATED", results.get(1).successCode());
        assertEquals(results.get(0).eventId(), results.get(1).eventId());
    }

    @Test
    void putEventsContentBased_anyChangeOfContentPublishes() {
        String bus = busWithSubscriber("orders");
        String base = "\"Source\":\"a\",\"DetailType\":\"t\",";

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, CONTENT_BASED,
                "{" + base + "\"Detail\":\"{\\\"x\\\":1}\",\"Resources\":[\"r1\",\"r2\"]}",
                "{" + base + "\"Detail\":\"{ \\\"x\\\":1}\",\"Resources\":[\"r1\",\"r2\"]}",
                "{" + base + "\"Detail\":\"{\\\"x\\\":1}\",\"Resources\":[\"r2\",\"r1\"]}",
                "{" + base + "\"Detail\":\"{\\\"x\\\":1}\",\"Resources\":[]}",
                "{" + base + "\"Detail\":\"{\\\"x\\\":1}\"}",
                "{\"Source\":\"b\",\"DetailType\":\"t\",\"Detail\":\"{\\\"x\\\":1}\",\"Resources\":[\"r1\",\"r2\"]}",
                "{\"Source\":\"a\",\"DetailType\":\"u\",\"Detail\":\"{\\\"x\\\":1}\",\"Resources\":[\"r1\",\"r2\"]}");

        assertEquals(List.of("PUBLISHED", "PUBLISHED", "PUBLISHED", "PUBLISHED", "PUBLISHED", "PUBLISHED",
                "PUBLISHED"), results.stream().map(EventBridgeV2Service.PutEventsResult::successCode).toList());
    }

    @Test
    void putEventsContentBased_setsTheHashAsBothIdsAndKeepsASuppliedGroup() {
        String bus = busWithSubscriber("orders");
        String content = "\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"";

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, CONTENT_BASED, "{" + content + "}",
                "{" + content + ",\"SystemMetadata\":{\"EventGroupId\":\"g1\"}}",
                "{" + content + ",\"SystemMetadata\":{\"EventGroupId\":\"g1\"}}");

        assertEquals(List.of("PUBLISHED", "PUBLISHED", "DEDUPLICATED"),
                results.stream().map(EventBridgeV2Service.PutEventsResult::successCode).toList());
        List<PublishedEvent> events = delivered(1);
        JsonNode plain = events.get(0).systemMetadata();
        assertTrue(plain.path("DeduplicationId").asString().matches("[0-9a-f]{64}"));
        assertEquals(plain.path("DeduplicationId").asString(), plain.path("EventGroupId").asString());
        assertEquals("g1", events.get(1).systemMetadata().path("EventGroupId").asString());
        assertEquals(plain.path("DeduplicationId").asString(),
                events.get(1).systemMetadata().path("DeduplicationId").asString());
    }

    @Test
    void putEventsWithoutDeduplicationConfiguration_publishesSameContentTwice() {
        String bus = busWithSubscriber("orders");
        String entry = "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}";

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, "", entry, entry);

        assertEquals("PUBLISHED", results.get(0).successCode());
        assertEquals("PUBLISHED", results.get(1).successCode());
        assertNotEquals(results.get(0).eventId(), results.get(1).eventId());
    }

    @Test
    void putEventsFailingToSave_recordsNothing() {
        AccountAwareStorageBackend<EventBusV2> busStorage = spy(AccountAwareStorageBackend.<EventBusV2>inMemory(ACCOUNT));
        service = serviceWith(Clock.fixed(NOW, ZoneOffset.UTC), busStorage);
        String bus = busWithSubscriber("orders");
        doThrow(new RuntimeException("disk full")).when(busStorage).put(any(), any());

        assertThrows(RuntimeException.class, () -> putEntries(bus, "", dedupEntry("g1", "d1")));
        doCallRealMethod().when(busStorage).put(any(), any());

        assertEquals("PUBLISHED", putEntries(bus, "", dedupEntry("g1", "d1")).getFirst().successCode());
    }

    @Test
    void putEventsReplayingGeneratedIds_deduplicates() {
        String bus = busWithSubscriber("orders");
        EventBridgeV2Service.PutEventsResult first = putEntries(bus, "",
                "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}").getFirst();
        JsonNode system = delivered(1).getFirst().systemMetadata();

        EventBridgeV2Service.PutEventsResult second = putEntries(bus, "", dedupEntry(
                system.path("EventGroupId").asString(), system.path("DeduplicationId").asString())).getFirst();

        assertEquals("DEDUPLICATED", second.successCode());
        assertEquals(first.eventId(), second.eventId());
        assertEquals(first.sequenceNumber(), second.sequenceNumber());
    }

    @Test
    void putEventsReplayingAContentHash_deduplicates() {
        String bus = busWithSubscriber("orders");
        EventBridgeV2Service.PutEventsResult first = putEntries(bus, CONTENT_BASED,
                "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}").getFirst();
        String hash = delivered(1).getFirst().systemMetadata().path("DeduplicationId").asString();

        EventBridgeV2Service.PutEventsResult second = putEntries(bus, "",
                "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\","
                        + "\"SystemMetadata\":{\"DeduplicationId\":\"" + hash + "\"}}").getFirst();

        assertEquals("DEDUPLICATED", second.successCode());
        assertEquals(first.eventId(), second.eventId());
    }

    @Test
    void putEventsEntryWithoutDetail_failsAloneAndPublishesNothing() {
        String bus = busWithSubscriber("orders");
        String valid = "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}";

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, "", valid,
                "{\"Source\":\"a\",\"DetailType\":\"t\"}",
                "{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":null}", valid);

        assertEquals("PUBLISHED", results.get(0).successCode());
        for (int i = 1; i <= 2; i++) {
            assertEquals("ValidationError", results.get(i).errorCode());
            assertEquals("PutEvents entry requires Detail", results.get(i).errorMessage());
            assertNull(results.get(i).eventId());
            assertNull(results.get(i).sequenceNumber());
        }
        assertEquals("PUBLISHED", results.get(3).successCode());
        assertEquals("10000000000000003000", results.get(0).sequenceNumber());
        assertEquals("10000000000000003001", results.get(3).sequenceNumber());
        assertEquals(2, delivered(1).size());
    }

    @Test
    void putEventsEntryWithoutDetail_isCheckedBeforeDeduplicationAndRecordsNoId() {
        String bus = busWithSubscriber("orders");
        assertEquals("PUBLISHED", putEntries(bus, "", dedupEntry("g1", "d1")).getFirst().successCode());

        assertEquals("ValidationError", putEntries(bus, "", dedupEntry("g1", "d1", null)).getFirst().errorCode());

        List<EventBridgeV2Service.PutEventsResult> results = putEntries(bus, "",
                dedupEntry("g2", "d2", null), dedupEntry("g2", "d2"));
        assertEquals("ValidationError", results.get(0).errorCode());
        assertEquals("PUBLISHED", results.get(1).successCode());
    }

    @Test
    void putEventsContentBased_entryWithoutDetail_validationError() {
        String bus = busWithSubscriber("orders");

        EventBridgeV2Service.PutEventsResult result = putEntries(bus, CONTENT_BASED,
                "{\"Source\":\"a\",\"DetailType\":\"t\"}").getFirst();

        assertEquals("ValidationError", result.errorCode());
        assertEquals("PutEvents entry requires Detail", result.errorMessage());
    }

    @Test
    void putEvents_deduplicationConfigurationWithoutType_invalidInput() {
        String bus = busWithSubscriber("orders");
        String message = "1 validation error detected: Value null at 'deduplicationConfiguration.deduplicationType' "
                + "failed to satisfy constraint: Member must not be null";

        for (String configuration : List.of("{}", "{\"DeduplicationType\":null}")) {
            AwsException e = assertThrows(AwsException.class, () -> putEntries(bus,
                    ",\"DeduplicationConfiguration\":" + configuration, dedupEntry("g1", "d1")));
            assertEquals("InvalidInputException", e.getErrorCode());
            assertEquals(400, e.getHttpStatus());
            assertEquals(message, e.getMessage());
        }
    }

    @Test
    void putEvents_deduplicationTypeNotInTheEnum_invalidInput() {
        String bus = busWithSubscriber("orders");

        for (String value : List.of("X", "content_based")) {
            AwsException e = assertThrows(AwsException.class, () -> putEntries(bus,
                    ",\"DeduplicationConfiguration\":{\"DeduplicationType\":\"" + value + "\"}",
                    dedupEntry("g1", "d1")));
            assertEquals("InvalidInputException", e.getErrorCode());
            assertEquals(400, e.getHttpStatus());
            assertEquals("1 validation error detected: Value '" + value + "' at "
                    + "'deduplicationConfiguration.deduplicationType' failed to satisfy constraint: Member must "
                    + "satisfy enum value set: [CONTENT_BASED]", e.getMessage());
        }
    }

    @Test
    void putEvents_unknownBus_resourceNotFound() {
        AwsException e = assertThrows(AwsException.class, () -> service.putEvents(json("{\"EventBusArn\":"
                + "\"arn:aws:events:us-east-1:000000000000:event-busv2/none/abcdefghijklmnopqrstuvwxy\","
                + "\"Entries\":[{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    // ──────────────────────────── PutRawEvents ────────────────────────────

    private static final String OTHER_REGION_BUS =
            "arn:aws:events:eu-west-1:000000000000:event-busv2/none/abcdefghijklmnopqrstuvwxy";
    private static final String OTHER_ACCOUNT_BUS =
            "arn:aws:events:us-east-1:111111111111:event-busv2/none/abcdefghijklmnopqrstuvwxy";
    private static final String MISSING_BUS =
            "arn:aws:events:us-east-1:000000000000:event-busv2/none/abcdefghijklmnopqrstuvwxy";

    @Test
    void putRawEventsOfJsonDeliversTheParsedDataAndTheTextAsSent() {
        String bus = bus("orders");
        SubscriberV2 raw = service.createSubscriber(json(subscriberRequest("raw", bus, "")), REGION);
        SubscriberV2 withMetadata = service.createSubscriber(json(subscriberRequest("meta", bus,
                ",\"Transformer\":{\"Type\":\"WITH_METADATA\"}")), REGION);

        List<EventBridgeV2Service.PutEventsResult> results = service.putRawEvents(rawRequest(bus, "",
                RawEntries.of("{\"n\":1.50}".getBytes(StandardCharsets.UTF_8), "application/json")
                        .<ObjectNode>set("Metadata", json("{\"k\":\"v\"}"))), REGION, RawEntries.OPEN_FORMAT);

        assertEquals("PUBLISHED", results.getFirst().successCode());
        assertEquals("10000000000000003000", results.getFirst().sequenceNumber());
        List<PublishedEvent> events = delivered(2);
        PublishedEvent event = events.getFirst();
        assertEquals("{\"n\":1.5}", event.data().toString());
        assertEquals("{\"n\":1.50}", EventBridgeV2Delivery.body(raw, event));
        assertEquals("{\"Data\":{\"n\":1.5},\"Metadata\":{\"k\":\"v\"},\"SystemMetadata\":"
                + event.systemMetadata() + "}", EventBridgeV2Delivery.body(withMetadata, event));
    }

    @Test
    void putRawEventsOfBytesDeliversTheBase64TextAndNullForEmptyBytes() {
        String bus = bus("orders");
        SubscriberV2 raw = service.createSubscriber(json(subscriberRequest("raw", bus, "")), REGION);
        SubscriberV2 withMetadata = service.createSubscriber(json(subscriberRequest("meta", bus,
                ",\"Transformer\":{\"Type\":\"WITH_METADATA\"}")), REGION);

        service.putRawEvents(rawRequest(bus, "",
                RawEntries.of(new byte[] {1, 2, 3}, "application/octet-stream"),
                RawEntries.of(new byte[0], "application/octet-stream")), REGION, RawEntries.OPEN_FORMAT);

        List<PublishedEvent> events = delivered(2).subList(0, 2);
        assertEquals("AQID", EventBridgeV2Delivery.body(raw, events.get(0)));
        assertEquals("{\"Data\":\"AQID\",\"Metadata\":{},\"SystemMetadata\":" + events.get(0).systemMetadata()
                + "}", EventBridgeV2Delivery.body(withMetadata, events.get(0)));
        assertEquals("", EventBridgeV2Delivery.body(raw, events.get(1)));
        assertEquals("{\"Data\":null,\"Metadata\":{},\"SystemMetadata\":" + events.get(1).systemMetadata() + "}",
                EventBridgeV2Delivery.body(withMetadata, events.get(1)));
    }

    @Test
    void putRawEventsSystemMetadataKeysFollowTheAwsOrder() {
        String bus = busWithSubscriber("orders");

        service.putRawEvents(rawRequest(bus, "", RawEntries.of(new byte[] {'1'}, "application/json")
                .<ObjectNode>set("SystemMetadata", json("{\"ContentType\":\"application/json\","
                        + "\"EventGroupId\":\"g\",\"DeduplicationId\":\"d\"}"))), REGION, RawEntries.OPEN_FORMAT);

        ObjectNode system = delivered(1).getFirst().systemMetadata();
        List<String> keys = new ArrayList<>();
        system.propertyNames().forEach(keys::add);
        assertEquals(List.of("EventGroupId", "DeduplicationId", "ContentType", "aws:IngestionTime", "aws:EventId",
                "aws:SequenceNumber", "aws:DeliveryType"), keys);
        assertEquals("g", system.path("EventGroupId").asString());
        assertEquals("d", system.path("DeduplicationId").asString());
        assertEquals("2026-10-28T12:00:00.123Z", system.path("aws:IngestionTime").asString());
        assertEquals("LIVE", system.path("aws:DeliveryType").asString());
    }

    @Test
    void putRawEventsWithoutIdsUsesOneRandomUuidForBothAndTheOctetStreamContentType() {
        String bus = busWithSubscriber("orders");

        service.putRawEvents(rawRequest(bus, "", RawEntries.of(new byte[] {1}, "application/octet-stream")), REGION, RawEntries.OPEN_FORMAT);

        ObjectNode system = delivered(1).getFirst().systemMetadata();
        assertEquals(system.path("EventGroupId").asString(), system.path("DeduplicationId").asString());
        assertEquals(system.path("EventGroupId").asString(), UUID.fromString(system.path("EventGroupId").asString())
                .toString());
        assertEquals("application/octet-stream", system.path("ContentType").asString());
    }

    @Test
    void putRawEventsMetadataIsDeliveredInTheOrderOfADefaultHashMap() {
        String bus = busWithSubscriber("orders");

        service.putRawEvents(rawRequest(bus, "", RawEntries.of(new byte[] {1}, "application/octet-stream")
                .<ObjectNode>set("Metadata", json("{\"tenant\":\"1\",\"zeta\":\"2\",\"alpha\":\"3\","
                        + "\"Beta\":\"4\",\"x-1\":\"5\",\"aws-x\":\"6\",\"m.n\":\"7\",\"é\":\"8\"}"))), REGION, RawEntries.OPEN_FORMAT);

        List<String> keys = new ArrayList<>();
        delivered(1).getFirst().metadata().propertyNames().forEach(keys::add);
        assertEquals(List.of("zeta", "aws-x", "alpha", "é", "m.n", "x-1", "tenant", "Beta"), keys);
    }

    @Test
    void putRawEventsRefusesEntriesAloneAndNumbersOnlyThePublishedOnes() {
        String bus = busWithSubscriber("orders");

        List<EventBridgeV2Service.PutEventsResult> results = service.putRawEvents(rawRequest(bus, "",
                RawEntries.of("{}".getBytes(StandardCharsets.UTF_8), "application/json"),
                RawEntries.of("{".getBytes(StandardCharsets.UTF_8), "application/json"),
                RawEntries.of(new byte[] {1}, "application/xml"),
                RawEntries.of(new byte[] {1}, "application/octet-stream")), REGION, RawEntries.OPEN_FORMAT);

        assertEquals(List.of("PUBLISHED", "null", "null", "PUBLISHED"),
                results.stream().map(result -> String.valueOf(result.successCode())).toList());
        assertEquals("ValidationError", results.get(1).errorCode());
        assertEquals("Data is not valid JSON but contentType is application/json", results.get(1).errorMessage());
        assertEquals("ValidationError", results.get(2).errorCode());
        assertEquals("10000000000000003000", results.get(0).sequenceNumber());
        assertEquals("10000000000000003001", results.get(3).sequenceNumber());
        assertEquals(2, delivered(1).size());
    }

    @Test
    void putRawEventsAnOpenFormatEntryIsRefusedOrPublishedAsTheOpenFormatReadsIt() {
        String bus = busWithSubscriber("orders");
        ObjectNode request = rawRequest(bus, "", RawEntries.of(new byte[] {1}, "application/avro"));

        assertEquals("No registry",
                service.putRawEvents(request, REGION, RawEntries.OPEN_FORMAT).getFirst().errorMessage());
        verify(delivery, never()).deliver(any(), any());
        request.set("SchemaRegistryConfiguration", json("{\"RegistryUri\":\"arn:aws:glue:us-east-1:000000000000:"
                + "registry/r\"}"));
        assertNull(service.putRawEvents(request, REGION, RawEntries.OPEN_FORMAT).getFirst().errorMessage());

        PublishedEvent event = delivered(1).getFirst();
        assertEquals("decoded", event.data().asString());
        assertEquals("\"decoded\"", event.rawData());
        List<String> keys = new ArrayList<>();
        event.systemMetadata().propertyNames().forEach(keys::add);
        assertEquals(List.of("EventGroupId", "DeduplicationId", "ContentType", "aws:IngestionTime", "aws:SchemaId",
                "aws:RegistryType", "aws:EventId", "aws:SequenceNumber", "aws:DeliveryType"), keys);
        assertEquals("version-1", event.systemMetadata().path("aws:SchemaId").asString());
        assertEquals("Glue", event.systemMetadata().path("aws:RegistryType").asString());
    }

    @Test
    void putRawEventsAndPutEventsShareOneDeduplicationStoreBothWays() {
        String bus = busWithSubscriber("orders");

        EventBridgeV2Service.PutEventsResult first = putEntries(bus, "", dedupEntry("g1", "d1")).getFirst();
        EventBridgeV2Service.PutEventsResult repeated = service.putRawEvents(rawRequest(bus, "",
                RawEntries.of(new byte[] {1}, "application/octet-stream").<ObjectNode>set("SystemMetadata", json(
                        "{\"ContentType\":\"application/octet-stream\",\"EventGroupId\":\"g1\","
                                + "\"DeduplicationId\":\"d1\"}"))), REGION, RawEntries.OPEN_FORMAT).getFirst();
        EventBridgeV2Service.PutEventsResult rawFirst = service.putRawEvents(rawRequest(bus, "",
                RawEntries.of(new byte[] {1}, "application/octet-stream").<ObjectNode>set("SystemMetadata", json(
                        "{\"ContentType\":\"application/octet-stream\",\"EventGroupId\":\"g2\","
                                + "\"DeduplicationId\":\"d2\"}"))), REGION, RawEntries.OPEN_FORMAT).getFirst();
        EventBridgeV2Service.PutEventsResult putRepeated = putEntries(bus, "", dedupEntry("g2", "d2")).getFirst();

        assertEquals("DEDUPLICATED", repeated.successCode());
        assertEquals(first.eventId(), repeated.eventId());
        assertEquals(first.sequenceNumber(), repeated.sequenceNumber());
        assertEquals("DEDUPLICATED", putRepeated.successCode());
        assertEquals(rawFirst.eventId(), putRepeated.eventId());
        assertEquals(2, delivered(2).size());
    }

    @Test
    void putRawEventsContentBasedComparesTheDataBytesAndTheMetadataOnly() {
        String bus = busWithSubscriber("orders");
        byte[] json = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);

        List<EventBridgeV2Service.PutEventsResult> results = service.putRawEvents(rawRequest(bus, CONTENT_BASED,
                RawEntries.of(json, "application/json").<ObjectNode>set("Metadata", json("{\"k\":\"v\"}")),
                RawEntries.of(json, "application/octet-stream").<ObjectNode>set("Metadata", json("{\"k\":\"v\"}")),
                RawEntries.of(json, "application/json"),
                RawEntries.of(json, "application/json").<ObjectNode>set("Metadata", json("{}")),
                RawEntries.of("{\"a\": 1}".getBytes(StandardCharsets.UTF_8), "application/json")
                        .<ObjectNode>set("Metadata", json("{\"k\":\"v\"}"))), REGION, RawEntries.OPEN_FORMAT);

        assertEquals(List.of("PUBLISHED", "DEDUPLICATED", "PUBLISHED", "PUBLISHED", "PUBLISHED"),
                results.stream().map(EventBridgeV2Service.PutEventsResult::successCode).toList());
    }

    @Test
    void putRawEventsAcceptsATotalOf1048576BytesAndRefusesOneMore() {
        String bus = busWithSubscriber("orders");
        service.putRawEvents(rawRequest(bus, "", RawEntries.of(new byte[1_048_576 - 2], "application/octet-stream")
                .<ObjectNode>set("Metadata", json("{\"k\":\"v\"}"))), REGION, RawEntries.OPEN_FORMAT);

        AwsException e = assertThrows(AwsException.class, () -> service.putRawEvents(rawRequest(bus, "",
                RawEntries.of(new byte[1_048_576 - 1], "application/octet-stream")
                        .<ObjectNode>set("Metadata", json("{\"k\":\"v\"}"))), REGION, RawEntries.OPEN_FORMAT));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("Total size of the entries in the request is over the limit.", e.getMessage());
    }

    @Test
    void putRawEventsRefusesTwoDecodedEntriesOf600000BytesAndAcceptsOne() {
        String bus = busWithSubscriber("orders");
        service.putRawEvents(rawRequest(bus, ",\"SchemaRegistryConfiguration\":{\"RegistryUri\":\"arn:aws:glue:us-east-1:000000000000:registry/r\"}",
                RawEntries.of(new byte[] {1}, "application/avro")), REGION, RawEntries.decodedOf(600_000));

        AwsException e = assertThrows(AwsException.class, () -> service.putRawEvents(rawRequest(bus,
                ",\"SchemaRegistryConfiguration\":{\"RegistryUri\":\"arn:aws:glue:us-east-1:000000000000:registry/r\"}",
                RawEntries.of(new byte[] {1}, "application/avro"),
                RawEntries.of(new byte[] {1}, "application/avro")), REGION, RawEntries.decodedOf(600_000)));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("Total size of the entries in the request is over the limit.", e.getMessage());
    }

    @Test
    void putRawEventsAcceptsADecodedEntryOf1048576BytesAndRefusesItWithAMetadataPair() {
        String bus = busWithSubscriber("orders");
        String registry = ",\"SchemaRegistryConfiguration\":{\"RegistryUri\":\"arn:aws:glue:us-east-1:000000000000:registry/r\"}";
        service.putRawEvents(rawRequest(bus, registry, RawEntries.of(new byte[] {1}, "application/avro")), REGION,
                RawEntries.decodedOf(1_048_576));

        AwsException e = assertThrows(AwsException.class, () -> service.putRawEvents(rawRequest(bus, registry,
                RawEntries.of(new byte[] {1}, "application/avro").<ObjectNode>set("Metadata", json("{\"k\":\"v\"}"))),
                REGION, RawEntries.decodedOf(1_048_576)));

        assertEquals("Total size of the entries in the request is over the limit.", e.getMessage());
    }

    @Test
    void putRawEventsAddsTheRawSizeOfACountedRefusalAndNothingForAnotherRefusal() {
        String bus = busWithSubscriber("orders");
        String registry = ",\"SchemaRegistryConfiguration\":{\"RegistryUri\":\"arn:aws:glue:us-east-1:000000000000:registry/r\"}";
        RawEvents.OpenFormat notCounted = (r, type, data) -> data.length == 1
                ? RawEvents.Entry.refused("not counted") : RawEntries.decodedOf(1_048_576).read(r, type, data);
        RawEvents.OpenFormat counted = (r, type, data) -> data.length == 1
                ? RawEvents.Entry.refusedCounted("counted", 1) : RawEntries.decodedOf(1_048_576).read(r, type, data);
        ObjectNode decoded = RawEntries.of(new byte[] {1, 2}, "application/avro");
        ObjectNode refused = RawEntries.of(new byte[] {1}, "application/avro");

        List<EventBridgeV2Service.PutEventsResult> results = service.putRawEvents(
                rawRequest(bus, registry, decoded, refused), REGION, notCounted);

        assertEquals("ValidationError", results.get(1).errorCode());
        AwsException e = assertThrows(AwsException.class, () -> service.putRawEvents(
                rawRequest(bus, registry, decoded, refused), REGION, counted));
        assertEquals("Total size of the entries in the request is over the limit.", e.getMessage());
    }

    @Test
    void putRawEventsCountsRefusedEntriesAndMetadataInTheTotalBeforeLookingTheBusUp() {
        AwsException e = assertThrows(AwsException.class, () -> service.putRawEvents(rawRequest(MISSING_BUS, "",
                RawEntries.of(new byte[1_048_576], "application/xml"),
                RawEntries.of(new byte[0], "application/xml").<ObjectNode>set("Metadata", json("{\"k\":\"v\"}"))), REGION, RawEntries.OPEN_FORMAT));

        assertEquals("Total size of the entries in the request is over the limit.", e.getMessage());
    }

    @Test
    void aMissingBusIsNotFoundOnlyWhenAnEntryCanBePublished() {
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> service.putRawEvents(
                rawRequest(MISSING_BUS, "", RawEntries.of(new byte[] {1}, "application/octet-stream")), REGION, RawEntries.OPEN_FORMAT))
                .getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> service.putRawEvents(
                rawRequest(MISSING_BUS, "", RawEntries.of(new byte[] {1}, "application/xml"),
                        RawEntries.of(new byte[] {1}, "application/octet-stream")), REGION, RawEntries.OPEN_FORMAT)).getErrorCode());

        List<EventBridgeV2Service.PutEventsResult> raw = service.putRawEvents(rawRequest(MISSING_BUS, "",
                RawEntries.of(new byte[] {1}, "application/xml"), RawEntries.of("{".getBytes(StandardCharsets.UTF_8),
                        "application/json")), REGION, RawEntries.OPEN_FORMAT);
        List<EventBridgeV2Service.PutEventsResult> put = putEntries(MISSING_BUS, "",
                "{\"Source\":\"a\",\"DetailType\":\"t\"}", "{\"Source\":\"a\",\"DetailType\":\"t\","
                        + "\"Detail\":\"x\"}");

        assertEquals(List.of("ValidationError", "ValidationError"), raw.stream()
                .map(EventBridgeV2Service.PutEventsResult::errorCode).toList());
        assertEquals(List.of("ValidationError", "MalformedDetail"), put.stream()
                .map(EventBridgeV2Service.PutEventsResult::errorCode).toList());
    }

    @Test
    void aBusArnOfAnotherRegionOrPartitionIsRefusedBeforeTheEntriesAreRead() {
        for (String arn : List.of(OTHER_REGION_BUS, MISSING_BUS.replace("arn:aws:", "arn:aws-cn:"))) {
            AwsException raw = assertThrows(AwsException.class, () -> service.putRawEvents(
                    rawRequest(arn, "", RawEntries.of(new byte[] {1}, "application/xml")), REGION, RawEntries.OPEN_FORMAT));
            AwsException put = assertThrows(AwsException.class, () -> putEntries(arn, "",
                    "{\"Source\":\"a\",\"DetailType\":\"t\"}"));

            for (AwsException e : List.of(raw, put)) {
                assertEquals("InvalidInputException", e.getErrorCode());
                assertEquals(400, e.getHttpStatus());
                assertEquals("The region or partition in EventBusArn does not match this endpoint", e.getMessage());
            }
        }
    }

    @Test
    void aBusArnOfAnotherAccountIsAccessDeniedBeforeTheEntriesAreRead() {
        AwsException raw = assertThrows(AwsException.class, () -> service.putRawEvents(
                rawRequest(OTHER_ACCOUNT_BUS, "", RawEntries.of(new byte[] {1}, "application/xml")), REGION, RawEntries.OPEN_FORMAT));
        AwsException put = assertThrows(AwsException.class, () -> putEntries(OTHER_ACCOUNT_BUS, "",
                "{\"Source\":\"a\",\"DetailType\":\"t\"}"));

        for (AwsException e : List.of(raw, put)) {
            assertEquals("AccessDeniedException", e.getErrorCode());
            assertEquals(403, e.getHttpStatus());
            assertEquals("Access denied.", e.getMessage());
        }
    }

    @Test
    void aBusArnOfAnotherRegionOrAccountIsRefusedBeforeTheTotalSize() {
        ObjectNode large = RawEntries.of(new byte[1_048_577], "application/octet-stream");

        assertEquals("The region or partition in EventBusArn does not match this endpoint",
                assertThrows(AwsException.class, () -> service.putRawEvents(rawRequest(OTHER_REGION_BUS, "", large),
                        REGION, RawEntries.OPEN_FORMAT)).getMessage());
        assertEquals("Access denied.", assertThrows(AwsException.class, () -> service.putRawEvents(
                rawRequest(OTHER_ACCOUNT_BUS, "", large), REGION, RawEntries.OPEN_FORMAT)).getMessage());
    }

    @Test
    void aBusArnOfAnotherRegionIsCheckedBeforeTheAccount() {
        AwsException e = assertThrows(AwsException.class, () -> service.putRawEvents(rawRequest(
                OTHER_REGION_BUS.replace("000000000000", "111111111111"), "",
                RawEntries.of(new byte[] {1}, "application/octet-stream")), REGION, RawEntries.OPEN_FORMAT));

        assertEquals("InvalidInputException", e.getErrorCode());
    }

    @Test
    void aBusOfARegionOutsideThePartitionTablesTakesEventsInTheDeploymentPartition() {
        // A region the partition tables do not list is minted in the deployment's partition, here aws-cn.
        EventBridgeV2Service china = serviceWith(Clock.fixed(NOW, ZoneOffset.UTC),
                AccountAwareStorageBackend.inMemory(ACCOUNT), new RegionResolver("cn-north-1", ACCOUNT, "aws-cn"));
        String bus = china.createEventBus(json("{\"Name\":\"orders\"}"), "local-1").getArn();

        List<EventBridgeV2Service.PutEventsResult> put = china.putEvents(json("{\"EventBusArn\":\"" + bus
                + "\",\"Entries\":[{\"Source\":\"a\",\"DetailType\":\"t\",\"Detail\":\"{}\"}]}"), "local-1");
        List<EventBridgeV2Service.PutEventsResult> raw = china.putRawEvents(rawRequest(bus, "",
                RawEntries.of(new byte[] {1}, "application/octet-stream")), "local-1", RawEntries.OPEN_FORMAT);

        assertTrue(bus.startsWith("arn:aws-cn:events:local-1:"), bus);
        assertEquals("PUBLISHED", put.getFirst().successCode());
        assertEquals("PUBLISHED", raw.getFirst().successCode());
    }

    private static ObjectNode rawRequest(String bus, String requestMembers, ObjectNode... entries) {
        ObjectNode request = (ObjectNode) json("{\"EventBusArn\":\"" + bus + "\"" + requestMembers + "}");
        ArrayNode list = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            list.add(entry);
        }
        return request;
    }

    /** A copy of what the service stores, as a CloudFormation update snapshots it before changing it. */
    private static <T> T snapshot(T resource, Class<T> type) throws Exception {
        return SNAPSHOTS.readValue(SNAPSHOTS.writeValueAsString(resource), type);
    }

    private EventBridgeV2Service serviceAt(Instant instant) {
        return serviceWith(Clock.fixed(instant, ZoneOffset.UTC));
    }

    private EventBridgeV2Service serviceWith(Clock clock) {
        return serviceWith(clock, AccountAwareStorageBackend.inMemory(ACCOUNT));
    }

    private EventBridgeV2Service serviceWith(Clock clock, AccountAwareStorageBackend<EventBusV2> busStorage) {
        return serviceWith(clock, busStorage, new RegionResolver(REGION, ACCOUNT));
    }

    private EventBridgeV2Service serviceWith(Clock clock, AccountAwareStorageBackend<EventBusV2> busStorage,
                                             RegionResolver regionResolver) {
        EventBridgeV2EventSources eventSources = new EventBridgeV2EventSources(
                AccountAwareStorageBackend.inMemory(ACCOUNT), mock(SecretsManagerService.class), regionResolver, clock,
                "http://floci.test:4566", mock(TlsCertificateManager.class), mock(EventBridgeService.class), kms);
        return new EventBridgeV2Service(busStorage,
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                regionResolver, delivery, eventSources, clock, true);
    }

    private List<PublishedEvent> putAndCapture(String extraEntryMembers) {
        return putAndCapture(service, extraEntryMembers);
    }

    private List<PublishedEvent> putAndCapture(EventBridgeV2Service target, String extraEntryMembers) {
        String bus = target.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        target.createSubscriber(json(subscriberRequest("all", bus, "")), REGION);
        target.putEvents(json("{\"EventBusArn\":\"" + bus + "\",\"Entries\":[{\"Source\":\"a\","
                + "\"DetailType\":\"t\",\"Detail\":\"{}\"" + extraEntryMembers + "}]}"), REGION);
        ArgumentCaptor<List<PublishedEvent>> events = ArgumentCaptor.captor();
        verify(delivery).deliver(any(), events.capture());
        return events.getValue();
    }

    private List<EventBridgeV2Service.PutEventsResult> putEntries(String bus, String requestMembers,
                                                                  String... entries) {
        return service.putEvents(json("{\"EventBusArn\":\"" + bus + "\"" + requestMembers + ",\"Entries\":["
                + String.join(",", entries) + "]}"), REGION);
    }

    private static String dedupEntry(String group, String id) {
        return dedupEntry(group, id, "{}");
    }

    private static String dedupEntry(String group, String id, String detail) {
        return "{\"Source\":\"a\",\"DetailType\":\"t\","
                + (detail == null ? "" : "\"Detail\":\"" + detail + "\",")
                + "\"SystemMetadata\":{"
                + (group == null ? "" : "\"EventGroupId\":\"" + group + "\",")
                + "\"DeduplicationId\":\"" + id + "\"}}";
    }

    private String busWithSubscriber(String name) {
        String bus = bus(name);
        service.createSubscriber(json(subscriberRequest("all", bus, "")), REGION);
        return bus;
    }

    private List<PublishedEvent> delivered(int calls) {
        ArgumentCaptor<List<PublishedEvent>> events = ArgumentCaptor.captor();
        verify(delivery, times(calls)).deliver(any(), events.capture());
        return events.getAllValues().stream().flatMap(List::stream).toList();
    }

    private String bus(String name) {
        return service.createEventBus(json("{\"Name\":\"" + name + "\"}"), REGION).getArn();
    }

    private static String subscriberRequest(String name, String bus, String extra) {
        return "{\"Name\":\"" + name + "\",\"EventBusArn\":\"" + bus + "\",\"InvokeConfiguration\":{\"TargetArn\":\""
                + QUEUE + "\",\"RoleArn\":\"" + ROLE + "\"}" + extra + "}";
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
