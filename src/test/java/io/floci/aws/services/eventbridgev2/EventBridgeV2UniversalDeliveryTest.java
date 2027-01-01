package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SdkActionCaller;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventBridgeV2UniversalDeliveryTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/service-role/EventBusDelivery";
    private static final String TARGET = "arn:aws:events:::aws-sdk:sqs:sendMessage";
    private static final String QUEUE_URL = "http://floci.test:4566/000000000000/target";
    private static final String QUEUE_ARN = "arn:aws:sqs:us-east-1:000000000000:target";
    private static final String DEAD_URL = "http://floci.test:4566/000000000000/dead";
    private static final String P = "Input evaluation failed for aws-sdk:sqs:sendMessage: ";
    private static final String REQUEST_CLASS = "software.amazon.awssdk.services.sqs.model.SendMessageRequest$BuilderImpl";
    private static final String ATTRIBUTE_CLASS = "software.amazon.awssdk.services.sqs.model.MessageAttributeValue$BuilderImpl";
    private static final String SYSTEM_CLASS =
            "software.amazon.awssdk.services.sqs.model.MessageSystemAttributeValue$BuilderImpl";
    private static final String REQUEST_PROPERTIES = "7 known properties: \"QueueUrl\", \"MessageBody\", "
            + "\"DelaySeconds\", \"MessageAttributes\", \"MessageSystemAttributes\", \"MessageDeduplicationId\", "
            + "\"MessageGroupId\"";
    private static final String ATTRIBUTE_PROPERTIES = "5 known properties: \"StringValue\", \"BinaryValue\", "
            + "\"StringListValues\", \"BinaryListValues\", \"DataType\"";
    private static final String MAP = "->java.util.LinkedHashMap[\"a\"]";
    private static final String MISSING_BOTH = P
            + "Request is missing required field(s) for aws-sdk:sqs:sendMessage: QueueUrl, MessageBody";

    private final List<ObjectNode> sent = new CopyOnWriteArrayList<>();
    private final List<String> deadLetters = new CopyOnWriteArrayList<>();
    private final EventBridgeV2DeliveryRole role = EventBridgeV2DeliveryFixture.allowingRole();
    private SdkActionCaller sdkActions;
    private EventBridgeV2Service service;
    private ManualClock clock;
    private String bus;
    private int subscribers;
    private final Queue<RuntimeException> failures = new ConcurrentLinkedQueue<>();
    private volatile SdkActionCaller.ServiceException serviceError;

    @BeforeEach
    void setUp() {
        SqsService sqsService = mock(SqsService.class);
        sdkActions = mock(SdkActionCaller.class);
        clock = new ManualClock(Instant.parse("2026-12-01T22:52:52.762Z"));
        EmulatorConfig config = EventBridgeV2DeliveryFixture.config();
        EventBridgeV2Delivery delivery = new EventBridgeV2Delivery(sqsService, sdkActions, mock(SnsService.class),
                mock(LambdaService.class), config, clock, new JsonataEvaluator(MAPPER), role,
                (duration, scope) -> false, () -> service, () -> null);
        service = EventBridgeV2DeliveryFixture.service(delivery, clock);
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        doAnswer(call -> {
            RuntimeException failure = failures.poll();
            if (failure != null) {
                throw failure;
            }
            if (serviceError != null) {
                throw serviceError;
            }
            sent.add(call.<ObjectNode>getArgument(2).deepCopy());
            return null;
        }).when(sdkActions).deliver(any(), any(), any(), eq(REGION), any());
        when(sqsService.sendMessage(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            deadLetters.add(call.getArgument(1));
            return null;
        });
    }

    @AfterEach
    void releaseThreads() {
        service.clear();
    }

    private static JsonNode json(String value) {
        return MAPPER.readTree(value);
    }

    private SubscriberV2 subscribe(String type, String input, int maxBatchSize, int maxRetryAttempts) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "s" + ++subscribers);
        request.put("EventBusArn", bus);
        if (type != null) {
            request.put("Type", type);
        }
        ObjectNode invoke = request.putObject("InvokeConfiguration");
        invoke.put("TargetArn", TARGET);
        invoke.put("RoleArn", ROLE);
        invoke.putObject("UniversalTargetParameters").put("Input", input).put("InvocationTimeoutSeconds", "{% 1 %}");
        request.putObject("BatchConfiguration").put("MaxBatchSize", maxBatchSize).put("MaxBatchWindowInSeconds", 0);
        request.putObject("RetryPolicy").put("MaxRetryAttempts", maxRetryAttempts);
        request.putObject("OnFailureConfiguration").put("Arn", "arn:aws:sqs:us-east-1:000000000000:dead");
        return service.createSubscriber(request, REGION);
    }

    private SubscriberV2 subscribe(String input) {
        return subscribe(null, input, 1, 0);
    }

    private void put(String... markers) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        ArrayNode entries = request.putArray("Entries");
        for (String marker : markers) {
            ObjectNode entry = entries.addObject();
            entry.put("Source", "a");
            entry.put("DetailType", "t");
            entry.put("Detail", "{\"n\":\"" + marker + "\"}");
        }
        service.putEvents(request, REGION);
    }

    private JsonNode record() {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertFalse(deadLetters.isEmpty()));
        return json(deadLetters.get(0));
    }

    private void awaitSent(int count) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(count, sent.size()));
    }

    private static String send(String members) {
        return "{\"QueueUrl\":\"" + QUEUE_URL + "\",\"MessageBody\":\"b\"" + members + "}";
    }

    private static String chain(String text) {
        return "\n at [Source: UNKNOWN; byte offset: #UNKNOWN] (through reference chain: " + text + ")";
    }

    private void assertFailure(String input, String message) {
        SubscriberV2 subscriber = subscribe(input);

        put("one");

        JsonNode record = record();
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals(message, record.path("errorMessage").asString());
        assertEquals(TARGET, record.path("targetArn").asString());
        assertEquals(subscriber.getArn(), record.path("subscriberArn").asString());
        assertEquals("MaximumRetryAttempts", record.path("exhaustedRetryCondition").asString());
        assertTrue(sent.isEmpty());
    }

    @Test
    void anExpressionInput_isEvaluatedWithTheEventsAndTheResultIsSent() {
        subscribe("{% {\"QueueUrl\": \"" + QUEUE_URL + "\", \"MessageBody\": $string($events)} %}");

        put("one");

        awaitSent(1);
        assertEquals(QUEUE_URL, sent.get(0).path("QueueUrl").asString());
        JsonNode events = json(sent.get(0).path("MessageBody").asString());
        assertEquals(1, events.size());
        assertEquals("one", events.path(0).path("Data").path("detail").path("n").asString());
        assertTrue(events.path(0).has("Metadata"));
        assertTrue(events.path(0).has("SystemMetadata"));
        assertTrue(deadLetters.isEmpty());
    }

    @Test
    void aBatch_isOneCallWithAllItsEvents_andTheEventsOfAnotherBatchAreAnotherCall() {
        subscribe(null, "{% {\"QueueUrl\": \"" + QUEUE_URL + "\", \"MessageBody\": $string($count($events))} %}", 2,
                0);

        put("one", "two", "three");

        awaitSent(2);
        assertEquals(List.of("1", "2"), sent.stream().map(request -> request.path("MessageBody").asString())
                .sorted().toList());
    }

    @Test
    void aFifoSubscriber_sendsItsBatchesInOrder() {
        subscribe("FIFO", "{% {\"QueueUrl\": \"" + QUEUE_URL + "\", \"MessageBody\": $string($events.Data.detail.n)} %}",
                2, 0);

        put("one", "two", "three");

        awaitSent(2);
        assertEquals(List.of("[\"one\",\"two\"]", "three"),
                sent.stream().map(request -> request.path("MessageBody").asString()).toList());
    }

    @Test
    void aFixedInput_isSentAsWritten_andAnExpressionStringInsideItIsItsOwnText() {
        subscribe(send(",\"MessageGroupId\":\"{% 1 %}\"").replace("\"b\"", "\"{% $events %}\""));

        put("one");

        awaitSent(1);
        assertEquals("{% $events %}", sent.get(0).path("MessageBody").asString());
        assertEquals("{% 1 %}", sent.get(0).path("MessageGroupId").asString());
    }

    @Test
    void theRequest_keepsTheMembersAndLeavesOutANullOne() {
        subscribe(send(",\"DelaySeconds\":3,\"MessageDeduplicationId\":null,\"MessageAttributes\":{\"a\":{"
                + "\"DataType\":\"Binary\",\"BinaryValue\":\"aGVsbG8=\"},\"n\":{\"DataType\":\"String\","
                + "\"StringValue\":\"x\"}}"));

        put("one");

        awaitSent(1);
        ObjectNode request = sent.get(0);
        assertEquals(3, request.path("DelaySeconds").asInt());
        assertFalse(request.has("MessageDeduplicationId"));
        assertEquals("aGVsbG8=", request.at("/MessageAttributes/a/BinaryValue").asString());
        assertEquals("x", request.at("/MessageAttributes/n/StringValue").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{% null %}", "{% 5 %}", "{% 'text' %}", "{% [1, 2] %}", "{% $nothing %}", "{% {} %}"})
    void aResultThatIsNotAnObject_isAnEmptyRequest(String input) {
        assertFailure(input, MISSING_BOTH);
    }

    @Test
    void anExpressionThatThrows_failsTheBatchWithTheEvaluatorsCodeAndNoRequestId() {
        assertFailure("{% $error('boom') %}", P + "JSONata expression evaluation failed. D3137: boom");
        assertFalse(record().at("/failedMessages/0").has("targetRequestId"));
    }

    @Test
    void missingMembers_areListedInTheModelsOrder_andAnEmptyStringCountsAsPresent() {
        assertFailure("{% {\"MessageBody\": \"b\"} %}", P + "Request is missing required field(s) for "
                + "aws-sdk:sqs:sendMessage: QueueUrl");
    }

    @Test
    void anEmptyQueueUrlAndBody_arePassedToSqs() {
        subscribe("{\"QueueUrl\":\"\",\"MessageBody\":\"\"}");

        put("one");

        awaitSent(1);
        assertTrue(deadLetters.isEmpty());
    }

    static Stream<Arguments> unreadableRequests() {
        String attributes = REQUEST_CLASS + "[\"MessageAttributes\"]";
        String system = REQUEST_CLASS + "[\"MessageSystemAttributes\"]";
        return Stream.of(
                Arguments.of(send(",\"Bogus\":1"), unrecognized("Bogus", REQUEST_CLASS, REQUEST_PROPERTIES)
                        + chain(REQUEST_CLASS + "[\"Bogus\"]")),
                Arguments.of(send(",\"messageGroupId\":\"g\""), unrecognized("messageGroupId", REQUEST_CLASS,
                        REQUEST_PROPERTIES) + chain(REQUEST_CLASS + "[\"messageGroupId\"]")),
                Arguments.of("{\"QueueUrl\":\"u\",\"MessageBody\":5}",
                        "The value for the field 'MessageBody' must be a STRING"
                                + chain(REQUEST_CLASS + "[\"MessageBody\"]")),
                Arguments.of("{\"QueueUrl\":true,\"MessageBody\":\"b\"}",
                        "The value for the field 'QueueUrl' must be a STRING"
                                + chain(REQUEST_CLASS + "[\"QueueUrl\"]")),
                Arguments.of(send(",\"MessageGroupId\":{}"), "The value for the field 'MessageGroupId' must be a "
                        + "STRING" + chain(REQUEST_CLASS + "[\"MessageGroupId\"]")),
                Arguments.of(send(",\"MessageDeduplicationId\":[]"), "The value for the field "
                        + "'MessageDeduplicationId' must be a STRING"
                        + chain(REQUEST_CLASS + "[\"MessageDeduplicationId\"]")),
                Arguments.of(send(",\"DelaySeconds\":\"0\""), "The value for the field 'DelaySeconds' must be an "
                        + "INTEGER" + chain(REQUEST_CLASS + "[\"DelaySeconds\"]")),
                Arguments.of(send(",\"DelaySeconds\":1.5"), "The value for the field 'DelaySeconds' must be an "
                        + "INTEGER" + chain(REQUEST_CLASS + "[\"DelaySeconds\"]")),
                Arguments.of(send(",\"DelaySeconds\":false"), "The value for the field 'DelaySeconds' must be an "
                        + "INTEGER" + chain(REQUEST_CLASS + "[\"DelaySeconds\"]")),
                Arguments.of(send(",\"DelaySeconds\":2147483648"), "Numeric value (2147483648) out of range of "
                        + "int (-2147483648 - 2147483647)" + chain(REQUEST_CLASS + "[\"DelaySeconds\"]")),
                Arguments.of(send(",\"MessageAttributes\":{\"a\":{\"DataType\":\"Binary\",\"BinaryValue\":5}}"),
                        "The value for the field 'BinaryValue' must be a STRING" + chain(attributes + MAP
                                + "->" + ATTRIBUTE_CLASS + "[\"BinaryValue\"]")),
                Arguments.of(send(",\"MessageAttributes\":[]"), "The value for the field 'MessageAttributes' must be "
                        + "an OBJECT but was START_ARRAY" + chain(attributes)),
                Arguments.of(send(",\"MessageAttributes\":\"x\""), "Cannot construct instance of "
                        + "`java.util.LinkedHashMap` (although at least one Creator exists): no String-argument "
                        + "constructor/factory method to deserialize from String value ('x')" + chain(attributes)),
                Arguments.of(send(",\"MessageAttributes\":1"), "The value for the field 'MessageAttributes' must be "
                        + "an OBJECT but was VALUE_NUMBER_INT" + chain(attributes)),
                Arguments.of(send(",\"MessageAttributes\":1.5"), "The value for the field 'MessageAttributes' must be "
                        + "an OBJECT but was VALUE_NUMBER_FLOAT" + chain(attributes)),
                Arguments.of(send(",\"MessageAttributes\":true"), "The value for the field 'MessageAttributes' must "
                        + "be an OBJECT but was VALUE_TRUE" + chain(attributes)),
                Arguments.of(send(",\"MessageAttributes\":false"), "The value for the field 'MessageAttributes' must "
                        + "be an OBJECT but was VALUE_FALSE" + chain(attributes)),
                Arguments.of(send(",\"MessageSystemAttributes\":[]"), "The value for the field "
                        + "'MessageSystemAttributes' must be an OBJECT but was START_ARRAY" + chain(system)),
                Arguments.of(send(",\"MessageAttributes\":{\"a\":\"x\"}"), "Cannot construct instance of `"
                        + ATTRIBUTE_CLASS + "` (although at least one Creator exists): no String-argument "
                        + "constructor/factory method to deserialize from String value ('x')"
                        + chain(attributes + MAP)),
                Arguments.of(send(",\"MessageAttributes\":{\"a\":{\"Bogus\":1}}"), unrecognized("Bogus",
                        ATTRIBUTE_CLASS, ATTRIBUTE_PROPERTIES)
                        + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"Bogus\"]")),
                Arguments.of(send(",\"MessageAttributes\":{\"a\":{\"StringValue\":1}}"), "The value for the field "
                        + "'StringValue' must be a STRING"
                        + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"StringValue\"]")),
                Arguments.of(send(",\"MessageAttributes\":{\"a\":{\"DataType\":[]}}"), "The value for the field "
                        + "'DataType' must be a STRING"
                        + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"DataType\"]")),
                Arguments.of(send(",\"MessageSystemAttributes\":{\"a\":{\"Bogus\":1}}"), unrecognized("Bogus",
                        SYSTEM_CLASS, ATTRIBUTE_PROPERTIES)
                        + chain(system + MAP + "->" + SYSTEM_CLASS + "[\"Bogus\"]")),
                Arguments.of(send(",\"MessageSystemAttributes\":{\"a\":\"x\"}"), "Cannot construct instance of `"
                        + SYSTEM_CLASS + "` (although at least one Creator exists): no String-argument "
                        + "constructor/factory method to deserialize from String value ('x')"
                        + chain(system + MAP)),
                Arguments.of(list("StringListValues", "\"x\""), "Cannot construct instance of `java.util.ArrayList` "
                        + "(although at least one Creator exists): no String-argument constructor/factory method to "
                        + "deserialize from String value ('x')" + listChain("StringListValues")),
                Arguments.of(list("StringListValues", "5"), "Cannot deserialize value of type "
                        + "`java.util.ArrayList<java.lang.String>` from Integer value (token "
                        + "`JsonToken.VALUE_NUMBER_INT`)" + listChain("StringListValues")),
                Arguments.of(list("StringListValues", "1.5"), "Cannot deserialize value of type "
                        + "`java.util.ArrayList<java.lang.String>` from Floating-point value (token "
                        + "`JsonToken.VALUE_NUMBER_FLOAT`)" + listChain("StringListValues")),
                Arguments.of(list("StringListValues", "true"), "Cannot deserialize value of type "
                        + "`java.util.ArrayList<java.lang.String>` from Boolean value (token `JsonToken.VALUE_TRUE`)"
                        + listChain("StringListValues")),
                Arguments.of(list("StringListValues", "{}"), "Cannot deserialize value of type "
                        + "`java.util.ArrayList<java.lang.String>` from Object value (token `JsonToken.START_OBJECT`)"
                        + listChain("StringListValues")),
                Arguments.of(list("StringListValues", "[\"ok\",5]"), "The value for the field 'null' must be a STRING"
                        + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"StringListValues\"]"
                                + "->java.util.ArrayList[1]")),
                Arguments.of(list("StringListValues", "[[]]"), "The value for the field 'null' must be a STRING"
                        + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"StringListValues\"]"
                                + "->java.util.ArrayList[0]")),
                Arguments.of(list("BinaryListValues", "\"x\""), "Cannot deserialize value of type "
                        + "`java.util.ArrayList<java.nio.ByteBuffer>` from String value (token "
                        + "`JsonToken.VALUE_STRING`)" + listChain("BinaryListValues")),
                Arguments.of(list("BinaryListValues", "{}"), "Cannot deserialize value of type "
                        + "`java.util.ArrayList<java.nio.ByteBuffer>` from Object value (token "
                        + "`JsonToken.START_OBJECT`)" + listChain("BinaryListValues")),
                Arguments.of(list("BinaryListValues", "[true]"), "The value for the field 'null' must be a STRING"
                        + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"BinaryListValues\"]"
                                + "->java.util.ArrayList[0]")),
                Arguments.of(list("BinaryListValues", "[null]"), "byteBuffer must not be null."
                        + listChain("BinaryListValues")));
    }

    private static String unrecognized(String member, String className, String properties) {
        return "Unrecognized field \"" + member + "\" (class " + className + "), not marked as ignorable ("
                + properties + ")";
    }

    private static String list(String member, String value) {
        return send(",\"MessageAttributes\":{\"a\":{\"DataType\":\"String\",\"StringValue\":\"v\",\"" + member
                + "\":" + value + "}}");
    }

    private static String listChain(String member) {
        return chain(REQUEST_CLASS + "[\"MessageAttributes\"]" + MAP + "->" + ATTRIBUTE_CLASS + "[\"" + member
                + "\"]");
    }

    @ParameterizedTest
    @MethodSource("unreadableRequests")
    void aMemberTheSdkCannotRead_failsTheBatchWithTheReaderMessageAndNoRequestId(String input, String message) {
        assertFailure(input, P + message);
        assertFalse(record().at("/failedMessages/0").has("targetRequestId"));
    }

    @Test
    void theFirstProblemInDocumentOrder_isTheOneReported() {
        assertFailure("{% {\"QueueUrl\": \"u\", \"MessageBody\": 5, \"Bogus\": 1} %}", P + "The value for the field 'MessageBody' must be a STRING"
                + chain(REQUEST_CLASS + "[\"MessageBody\"]"));
    }

    @Test
    void aMemberProblem_comesBeforeTheMissingMembers() {
        assertFailure("{% {\"DelaySeconds\": \"x\"} %}", P + "The value for the field 'DelaySeconds' must be an INTEGER"
                + chain(REQUEST_CLASS + "[\"DelaySeconds\"]"));
    }

    private static SdkActionCaller.ServiceException noSuchQueue() {
        return new SdkActionCaller.ServiceException("sqs", "AWS.SimpleQueueService.NonExistentQueue",
                "The specified queue does not exist.", 400, "request-1", "extended-1");
    }

    @Test
    void anErrorOfTheService_isRecordedAsCustomerValidationWithItsRequestId() {
        serviceError = noSuchQueue();
        subscribe(send(""));

        put("one");

        JsonNode record = record();
        assertEquals("request-1", record.at("/failedMessages/0/targetRequestId").asString());
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals("The specified queue does not exist. (Service: Sqs, Status Code: 400, Request ID: request-1) "
                + "(SDK Attempt Count: 1)", record.path("errorMessage").asString());
        assertEquals(TARGET, record.path("targetArn").asString());
    }

    @ParameterizedTest
    @CsvSource({"PermanentRedirect, 307, CUSTOMER_VALIDATION", "AccessDeniedException, 403, CUSTOMER_VALIDATION",
            "ResourceNotFoundException, 404, CUSTOMER_VALIDATION", "ResourceConflictException, 409, CUSTOMER_VALIDATION",
            "RequestTooLargeException, 413, CUSTOMER_VALIDATION", "TooManyRequestsException, 429, THROTTLING",
            "ThrottlingException, 400, THROTTLING", "NotImplemented, 501, INVOCATION_DEPENDENCY_INTERNAL"})
    void theErrorCode_isTheOneAwsRecordsForTheAnswer(String code, int status, String errorCode) {
        serviceError = new SdkActionCaller.ServiceException("sqs", code, "Refused.", status, "request-1", null);
        subscribe(send(""));

        put("one");

        JsonNode record = record();
        assertEquals(errorCode, record.path("errorCode").asString());
        assertEquals("Refused. (Service: Sqs, Status Code: " + status + ", Request ID: request-1) "
                + "(SDK Attempt Count: 1)", record.path("errorMessage").asString());
    }

    @Test
    void aRequestThatCannotBeWritten_isRetriedWithoutLimitAndLeavesNoRecord() {
        failures.addAll(Collections.nCopies(7, new IllegalArgumentException("Key cannot be empty.")));
        subscribe(send(""));

        put("one");

        awaitSent(1);
        verify(sdkActions, times(8)).deliver(any(), any(), any(), any(), any());
        assertTrue(deadLetters.isEmpty());
    }

    @Test
    void aFailureInsideFloci_isAnInternalServerErrorAfterTheRetries() {
        failures.addAll(Collections.nCopies(2, new IllegalStateException("The request could not be signed")));
        subscribe(null, send(""), 1, 1);

        put("one");

        JsonNode record = record();
        assertEquals("INTERNAL_SERVER_ERROR", record.path("errorCode").asString());
        assertEquals("The delivery failed. Use this record's error code and request id when investigating, and contact "
                + "AWS Support if the failure persists.", record.path("errorMessage").asString());
        assertTrue(sent.isEmpty());
    }

    @Test
    void aFailedBatch_isRetriedAndEvaluatedAgain() {
        serviceError = noSuchQueue();
        subscribe(null, send(""), 1, 2);

        put("one");

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertFalse(deadLetters.isEmpty()));
        assertEquals(2, json(deadLetters.get(0)).path("retryAttempts").asInt());
        verify(sdkActions, times(3)).deliver(eq("sqs"), eq("sendMessage"), any(), eq(REGION), any());
    }

    @Test
    void theCall_isMadeAsTheDeliveryRole_inASessionNamedAsTheGuideGivesIt() {
        subscribe(send(""));

        put("one");

        awaitSent(1);
        ArgumentCaptor<SdkActionCaller.Caller> caller = ArgumentCaptor.forClass(SdkActionCaller.Caller.class);
        verify(sdkActions).deliver(eq("sqs"), eq("sendMessage"), any(), eq(REGION), caller.capture());
        assertEquals(ROLE, caller.getValue().roleArn());
        String prefix = IamAuthorizedActions.deliveryRoleSession().prefix();
        String session = caller.getValue().sessionName();
        assertTrue(session.startsWith(prefix) && session.substring(prefix.length()).matches("[0-9a-f]{32}"), session);
    }

    @Test
    void aRoleEventBridgeCannotAssume_leavesTheAccessDeniedRecord() {
        when(role.mayAssume(any(), any())).thenReturn(false);
        SubscriberV2 subscriber = subscribe(send(""));

        put("one");

        EventBridgeV2DeliveryFixture.assertAccessDenied(record(), subscriber, TARGET);
        verify(sdkActions, never()).deliver(any(), any(), any(), any(), any());
    }

    @Test
    void anInputThatFails_isNotAskedOfTheRole() {
        subscribe("{% $error('boom') %}");

        put("one");

        record();
        verify(role, never()).mayAssume(any(), any());
    }

    @Test
    void theInvocationTimeout_isNotEvaluated() {
        subscribe(send(""));

        put("one");

        awaitSent(1);
        assertTrue(deadLetters.isEmpty());
    }
}
