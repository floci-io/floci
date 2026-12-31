package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsJsonHandler;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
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
    private static final String MAP = "->java.util.LinkedHashMap[\"a\"]";
    private static final String MISSING_BOTH = P
            + "Request is missing required field(s) for aws-sdk:sqs:sendMessage: QueueUrl, MessageBody";

    private final List<ObjectNode> sent = new CopyOnWriteArrayList<>();
    private final List<String> deadLetters = new CopyOnWriteArrayList<>();
    private final EventBridgeV2DeliveryRole role = EventBridgeV2DeliveryFixture.allowingRole();
    private SqsJsonHandler sqsJson;
    private EventBridgeV2Service service;
    private ManualClock clock;
    private String bus;
    private int subscribers;
    private volatile AwsException sqsRefusal;

    @BeforeEach
    void setUp() throws Exception {
        SqsService sqsService = mock(SqsService.class);
        sqsJson = mock(SqsJsonHandler.class);
        clock = new ManualClock(Instant.parse("2026-12-01T22:52:52.762Z"));
        EmulatorConfig config = EventBridgeV2DeliveryFixture.config();
        EventBridgeV2Delivery delivery = new EventBridgeV2Delivery(sqsService, sqsJson, mock(SnsService.class),
                mock(LambdaService.class), config, clock, new JsonataEvaluator(MAPPER), role,
                (duration, scope) -> false, () -> service, () -> null);
        service = EventBridgeV2DeliveryFixture.service(delivery, clock);
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        doAnswer(call -> {
            if (sqsRefusal != null) {
                throw sqsRefusal;
            }
            sent.add(call.<ObjectNode>getArgument(1).deepCopy());
            return null;
        }).when(sqsJson).handle(eq("SendMessage"), any(), eq(REGION));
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
    void theRequest_keepsTheMembersAndTurnsABinaryValueIntoTheBase64OfItsText() {
        subscribe(send(",\"DelaySeconds\":3,\"MessageDeduplicationId\":null,\"MessageAttributes\":{\"a\":{"
                + "\"DataType\":\"Binary\",\"BinaryValue\":\"aGVsbG8=\"},\"n\":{\"DataType\":\"String\","
                + "\"StringValue\":\"x\"}}"));

        put("one");

        awaitSent(1);
        ObjectNode request = sent.get(0);
        assertEquals(3, request.path("DelaySeconds").asInt());
        assertFalse(request.has("MessageDeduplicationId"));
        assertEquals(Base64.getEncoder().encodeToString("aGVsbG8=".getBytes(StandardCharsets.UTF_8)),
                request.at("/MessageAttributes/a/BinaryValue").asString());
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
                Arguments.of(send(",\"Bogus\":1"), "Unrecognized field \"Bogus\" (class " + REQUEST_CLASS + "), not "
                        + "marked as ignorable (7 known properties: \"MessageDeduplicationId\", \"MessageGroupId\", "
                        + "\"MessageBody\", \"DelaySeconds\", \"MessageSystemAttributes\", \"MessageAttributes\", "
                        + "\"QueueUrl\")" + chain(REQUEST_CLASS + "[\"Bogus\"]")),
                Arguments.of(send(",\"messageGroupId\":\"g\""), "Unrecognized field \"messageGroupId\" (class "
                        + REQUEST_CLASS + "), not marked as ignorable (7 known properties: \"MessageDeduplicationId\", "
                        + "\"MessageGroupId\", \"MessageBody\", \"DelaySeconds\", \"MessageSystemAttributes\", "
                        + "\"MessageAttributes\", \"QueueUrl\")" + chain(REQUEST_CLASS + "[\"messageGroupId\"]")),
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
                Arguments.of(send(",\"MessageAttributes\":{\"a\":{\"Bogus\":1}}"), "Unrecognized field \"Bogus\" "
                        + "(class " + ATTRIBUTE_CLASS + "), not marked as ignorable (5 known properties: "
                        + "\"BinaryValue\", \"BinaryListValues\", \"DataType\", \"StringListValues\", "
                        + "\"StringValue\")" + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"Bogus\"]")),
                Arguments.of(send(",\"MessageAttributes\":{\"a\":{\"StringValue\":1}}"), "The value for the field "
                        + "'StringValue' must be a STRING"
                        + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"StringValue\"]")),
                Arguments.of(send(",\"MessageAttributes\":{\"a\":{\"DataType\":[]}}"), "The value for the field "
                        + "'DataType' must be a STRING"
                        + chain(attributes + MAP + "->" + ATTRIBUTE_CLASS + "[\"DataType\"]")),
                Arguments.of(send(",\"MessageSystemAttributes\":{\"a\":{\"Bogus\":1}}"), "Unrecognized field "
                        + "\"Bogus\" (class " + SYSTEM_CLASS + "), not marked as ignorable (5 known properties: "
                        + "\"BinaryValue\", \"BinaryListValues\", \"DataType\", \"StringListValues\", "
                        + "\"StringValue\")" + chain(system + MAP + "->" + SYSTEM_CLASS + "[\"Bogus\"]")),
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

    @Test
    void anErrorOfSqs_isRecordedAsCustomerValidationWithItsRequestId() {
        sqsRefusal = new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                "The specified queue does not exist.", 400);
        subscribe(send(""));

        put("one");

        JsonNode record = record();
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals("The specified queue does not exist. (Service: Sqs, Status Code: 400, Request ID: " + requestId
                + ") (SDK Attempt Count: 1)", record.path("errorMessage").asString());
        assertEquals(TARGET, record.path("targetArn").asString());
    }

    @Test
    void aFailedBatch_isRetriedAndEvaluatedAgain() {
        sqsRefusal = new AwsException("InvalidParameterValue", "bad", 400);
        subscribe(null, send(""), 1, 2);

        put("one");

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertFalse(deadLetters.isEmpty()));
        assertEquals(2, json(deadLetters.get(0)).path("retryAttempts").asInt());
        verifySends(3);
    }

    private void verifySends(int count) {
        try {
            verify(sqsJson, times(count)).handle(eq("SendMessage"), any(), eq(REGION));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void theRoleIsAskedForSendMessageOnTheQueue_andARefusalOfTheRequestIsCustomerValidation() throws Exception {
        when(role.access(any(), eq("sqs:SendMessage"), any())).thenReturn(refused(
                "because no identity-based policy allows the sqs:SendMessage action"));
        SubscriberV2 subscriber = subscribe(send(""));

        put("one");

        JsonNode record = record();
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        String pattern = "User: arn:aws:sts::000000000000:assumed-role/EventBusDelivery/AssumedByEventBridge\\."
                + "[A-Za-z0-9_-]{43} is not authorized to perform: sqs:sendmessage on resource: "
                + QUEUE_ARN + " because no identity-based policy allows the sqs:sendmessage action\\. "
                + "\\(Service: Sqs, Status Code: 403, Request ID: " + requestId + "\\) \\(SDK Attempt Count: 1\\)";
        assertTrue(record.path("errorMessage").asString().matches(pattern), record.path("errorMessage").asString());
        ObjectNode request = MAPPER.createObjectNode().put("QueueUrl", QUEUE_URL);
        verify(role).access(subscriber, "sqs:SendMessage", request);
        verify(sqsJson, never()).handle(any(), any(), any());
    }

    @Test
    void aRefusalRecordNamesThePolicyThatRefusedTheRequest() {
        when(role.access(any(), any(), any())).thenReturn(refused(
                "with an explicit deny in a resource-based policy"));
        subscribe(send(""));

        put("one");

        String message = record().path("errorMessage").asString();
        assertTrue(message.matches("User: arn:aws:sts::000000000000:assumed-role/EventBusDelivery/"
                + "AssumedByEventBridge\\.[A-Za-z0-9_-]{43} is not authorized to perform: sqs:sendmessage on "
                + "resource: " + QUEUE_ARN + " with an explicit deny in a resource-based policy\\. \\(Service: Sqs, "
                + "Status Code: 403, Request ID: [0-9a-f-]{36}\\) \\(SDK Attempt Count: 1\\)"), message);
    }

    private static EventBridgeV2DeliveryRole.Access refused(String reason) {
        return new EventBridgeV2DeliveryRole.Access(EventBridgeV2DeliveryRole.Access.Outcome.REQUEST_REFUSED,
                "User: arn:aws:sts::000000000000:assumed-role/EventBusDelivery is not authorized to perform: "
                        + "sqs:SendMessage on resource: " + QUEUE_ARN + " " + reason);
    }

    @Test
    void aRoleEventBridgeCannotAssume_leavesTheAccessDeniedRecord() throws Exception {
        when(role.access(any(), any(), any())).thenReturn(new EventBridgeV2DeliveryRole.Access(
                EventBridgeV2DeliveryRole.Access.Outcome.ROLE_NOT_TRUSTED, "The role may not be assumed"));
        SubscriberV2 subscriber = subscribe(send(""));

        put("one");

        EventBridgeV2DeliveryFixture.assertAccessDenied(record(), subscriber, TARGET);
        verify(sqsJson, never()).handle(any(), any(), any());
    }

    @Test
    void anInputThatFails_isNotAskedOfTheRole() {
        subscribe("{% $error('boom') %}");

        put("one");

        record();
        verify(role, never()).access(any(), any(), any());
    }

    @Test
    void theInvocationTimeout_isNotEvaluated() {
        subscribe(send(""));

        put("one");

        awaitSent(1);
        assertTrue(deadLetters.isEmpty());
    }
}
