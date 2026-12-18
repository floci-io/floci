package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class EventBridgeV2ClassicBusTargetTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String CLASSIC = "arn:aws:events:us-east-1:000000000000:event-bus/classic";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FORM = "InvokeConfiguration.TargetArn: TargetArn resource must be of the form "
            + "event-bus/{name}";
    private static final String OTHER_ACCOUNT = "Target resource account (123456789012) must match the subscriber "
            + "account (000000000000)";
    private static final String BLOCK = "SqsParameters is not supported for target " + CLASSIC
            + ". Expected no target parameters";
    private static final String TRANSFORMER = "Classic EventBridge targets only support Transformer.Type RAW";
    private static final String MAX_BATCH_SIZE = "BatchConfiguration.MaxBatchSize must be between 1 and 10 for "
            + "this target";
    private static final String OTHER_REGION = "InvokeConfiguration.TargetArn: TargetArn must be in region "
            + REGION;
    private static final String JSONATA = ",\"Transformer\":{\"Type\":\"JSONATA\",\"JsonataConfiguration\":"
            + "{\"Expression\":\"{% $events.Data %}\"}}";
    private static final String SQS_BLOCK = "\"SqsParameters\":{}";

    private EventBridgeV2Service service;
    private String ordersBus;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-11T10:00:00Z"), ZoneOffset.UTC);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        EventBridgeV2EventSources eventSources = new EventBridgeV2EventSources(
                AccountAwareStorageBackend.inMemory(ACCOUNT), mock(SecretsManagerService.class), regionResolver, clock,
                "http://floci.test:4566", mock(TlsCertificateManager.class), mock(EventBridgeService.class),
                mock(KmsService.class));
        service = new EventBridgeV2Service(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                regionResolver, mock(EventBridgeV2Delivery.class), eventSources, clock, true);
        ordersBus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
    }

    @ParameterizedTest
    @ValueSource(strings = {"event-bus", "event-bus/", "event-bus/a/x", "event-bus/aws.partner/x/y"})
    void createSubscriber_wrongForm_awsMessage(String resource) {
        assertRefused(FORM, request("arn:aws:events:us-east-1:000000000000:" + resource, "", ""));
    }

    @Test
    void createSubscriber_otherPartition_isRefusedBeforeTheBlock() {
        assertRefused("InvokeConfiguration.TargetArn: TargetArn must be in partition aws",
                request("arn:aws-cn:events:us-east-1:000000000000:event-bus/classic", SQS_BLOCK, ""));
    }

    @Test
    void createSubscriber_otherRegion_isRefusedBeforeTheBlockAndTheAccount() {
        assertRefused(OTHER_REGION, request("arn:aws:events:eu-west-1:000000000000:event-bus/classic",
                SQS_BLOCK, ""));
        assertRefused(OTHER_REGION, request("arn:aws:events:eu-west-1:123456789012:event-bus/classic", "", ""));
        assertRefused(OTHER_REGION, request("arn:aws:events:eu-west-1:000000000000:event-bus/classic", "",
                JSONATA));
    }

    @Test
    void createSubscriber_noName_isRefusedBeforeTheBlock() {
        assertRefused(FORM, request("arn:aws:events:us-east-1:000000000000:event-bus", SQS_BLOCK, ""));
    }

    @ParameterizedTest
    @MethodSource("orderedRefusals")
    void createSubscriber_classicBusChecks_followAwsOrder(String target, String parameters, String extra,
                                                          String message) {
        assertRefused(message, request(target, parameters, extra));
    }

    static Stream<Arguments> orderedRefusals() {
        String otherAccount = "arn:aws:events:us-east-1:123456789012:event-bus/classic";
        String bigBatch = ",\"BatchConfiguration\":{\"MaxBatchSize\":11}";
        String retries = ",\"RetryPolicy\":{\"MaxRetryAttempts\":186}";
        String foreignDeadLetter = ",\"OnFailureConfiguration\":{\"Arn\":\"arn:aws:sqs:eu-west-1:000000000000:dead\"}";
        return Stream.of(
                Arguments.of(CLASSIC, SQS_BLOCK, "", BLOCK),
                Arguments.of(CLASSIC, "\"EventBusV2Parameters\":{}", "", "EventBusV2Parameters is not supported for "
                        + "target " + CLASSIC + ". Expected no target parameters"),
                Arguments.of(CLASSIC, "", JSONATA, TRANSFORMER),
                Arguments.of(CLASSIC, "", ",\"Transformer\":{\"Type\":\"WITH_METADATA\"}", TRANSFORMER),
                Arguments.of(CLASSIC, "", bigBatch, MAX_BATCH_SIZE),
                Arguments.of(otherAccount, SQS_BLOCK, "", "SqsParameters is not supported for target "
                        + otherAccount + ". Expected no target parameters"),
                Arguments.of(CLASSIC, SQS_BLOCK, bigBatch, BLOCK),
                Arguments.of(CLASSIC, "", JSONATA + bigBatch, TRANSFORMER),
                Arguments.of(otherAccount, "", JSONATA, TRANSFORMER),
                Arguments.of(CLASSIC, SQS_BLOCK, JSONATA, BLOCK),
                Arguments.of(otherAccount, "", bigBatch, MAX_BATCH_SIZE),
                Arguments.of(otherAccount, "", retries, "RetryPolicy.MaxRetryAttempts must be between 0 and 185."),
                Arguments.of(otherAccount, "", foreignDeadLetter, OTHER_ACCOUNT),
                Arguments.of(otherAccount, "", "", OTHER_ACCOUNT));
    }

    @Test
    void createSubscriber_acceptedClassicBuses() {
        SubscriberV2 missing = service.createSubscriber(json(request(CLASSIC, "", "")), REGION);
        SubscriberV2 defaultBus = service.createSubscriber(json(request(
                "arn:aws:events:us-east-1:000000000000:event-bus/default", "", "").replace("\"s\"", "\"d\"")), REGION);
        SubscriberV2 fifo = service.createSubscriber(json(request(CLASSIC, "",
                ",\"Type\":\"FIFO\",\"Transformer\":{\"Type\":\"RAW\"},\"BatchConfiguration\":{\"MaxBatchSize\":10}")
                .replace("\"s\"", "\"f\"")), REGION);

        assertEquals(CLASSIC, missing.getInvokeConfiguration().path("TargetArn").asString());
        assertEquals("arn:aws:events:us-east-1:000000000000:event-bus/default",
                defaultBus.getInvokeConfiguration().path("TargetArn").asString());
        assertEquals("FIFO", fifo.getType());
        assertEquals(10, TargetType.CLASSIC_BUS.defaultMaxBatchSize());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"Transformer\":{\"Type\":\"JSONATA\",\"JsonataConfiguration\":{\"Expression\":\"{% 1 %}\"}}",
            "\"Transformer\":{\"Type\":\"WITH_METADATA\"}"})
    void updateSubscriber_transformerOtherThanRaw_isRefused(String transformer) {
        SubscriberV2 created = service.createSubscriber(json(request(CLASSIC, "", "")), REGION);

        assertRefusedUpdate(TRANSFORMER, "{\"SubscriberArn\":\"" + created.getArn() + "\"," + transformer + "}");
    }

    @Test
    void updateSubscriber_blockAndMaxBatchSize_areRefused() {
        SubscriberV2 created = service.createSubscriber(json(request(CLASSIC, "", "")), REGION);

        assertRefusedUpdate("EventBusV2Parameters is not supported for target " + CLASSIC
                        + ". Expected no target parameters",
                "{\"SubscriberArn\":\"" + created.getArn() + "\",\"InvokeConfiguration\":{\"RoleArn\":\"" + ROLE
                        + "\",\"EventBusV2Parameters\":{}}}");
        assertRefusedUpdate(MAX_BATCH_SIZE, "{\"SubscriberArn\":\"" + created.getArn()
                + "\",\"BatchConfiguration\":{\"MaxBatchSize\":11}}");
    }

    private void assertRefused(String message, String request) {
        AwsException e = assertThrows(AwsException.class, () -> service.createSubscriber(json(request), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    private void assertRefusedUpdate(String message, String request) {
        AwsException e = assertThrows(AwsException.class, () -> service.updateSubscriber(json(request), REGION));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    private String request(String target, String parameters, String extra) {
        return "{\"Name\":\"s\",\"EventBusArn\":\"" + ordersBus + "\",\"InvokeConfiguration\":{\"TargetArn\":\""
                + target + "\",\"RoleArn\":\"" + ROLE + "\"" + (parameters.isEmpty() ? "" : "," + parameters) + "}"
                + extra + "}";
    }

    private static JsonNode json(String value) {
        return MAPPER.readTree(value);
    }
}
