package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EventBridgeV2TopicDeliveryTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:target";
    private static final String QUEUE_ARN_PREFIX = "arn:aws:sqs:us-east-1:000000000000:";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String NO_RETRIES = "{\"MaxRetryAttempts\":0}";

    private record Published(String topicArn, List<Map<String, Object>> entries, String region) {
    }

    private final List<Published> published = new CopyOnWriteArrayList<>();
    private final List<String> sentToQueues = new CopyOnWriteArrayList<>();
    private final Set<String> refusedMarkers = ConcurrentHashMap.newKeySet();
    private final AtomicInteger subscribers = new AtomicInteger();
    private volatile AwsException publishFailure;
    private final AtomicInteger refusingPublishes = new AtomicInteger();

    private SnsService snsService;
    private final EventBridgeV2DeliveryRole role = EventBridgeV2DeliveryFixture.allowingRole();
    private EventBridgeV2Service service;
    private String bus;
    private String subscriberArn;

    @BeforeEach
    void setUp() {
        snsService = mock(SnsService.class);
        SqsService sqsService = mock(SqsService.class);
        EmulatorConfig config = EventBridgeV2DeliveryFixture.config();
        ManualClock clock = new ManualClock(Instant.parse("2026-12-01T22:52:52.762Z"));
        EventBridgeV2Delivery delivery = new EventBridgeV2Delivery(sqsService, snsService, mock(LambdaService.class),
                config, clock, new JsonataEvaluator(MAPPER), role, (duration, scope) -> {
                    clock.advance(duration);
                    return false;
                });
        service = EventBridgeV2DeliveryFixture.service(delivery, clock);
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        when(snsService.publishBatch(any(), any(), any())).thenAnswer(this::publish);
        when(sqsService.sendMessage(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            sentToQueues.add(call.getArgument(1));
            return null;
        });
    }

    @AfterEach
    void clear() {
        service.clear();
    }

    @Test
    void firstAttempt_publishesOneMessagePerEventInOneBatch() {
        subscribe(null, null, null);

        put(entry("one", ""), entry("two", ""), entry("three", ""));

        assertEquals(1, published.size());
        assertEquals(TOPIC_ARN, published.get(0).topicArn());
        assertEquals(REGION, published.get(0).region());
        assertEquals(List.of("one", "two", "three"), markers(0));
        assertEquals(List.of("0", "1", "2"), ids(0));
        assertEquals(List.of(), sentToQueues);
    }

    @Test
    void maxBatchSize_splitsAPublishIntoBatchesOfThatSize() {
        subscribe(null, null, "{\"MaxBatchSize\":2}");

        put(entry("a", ""), entry("b", ""), entry("c", ""), entry("d", ""), entry("e", ""));

        assertEquals(List.of(List.of("a", "b"), List.of("c", "d"), List.of("e")),
                List.of(markers(0), markers(1), markers(2)));
    }

    @Test
    void noBatchConfiguration_tenEventsToABatch() {
        subscribe(null, null, null);
        List<ObjectNode> events = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            events.add(entry("e" + i, ""));
        }

        put(events.toArray(new ObjectNode[0]));

        assertEquals(2, published.size());
        assertEquals(10, published.get(0).entries().size());
    }

    @Test
    void bodiesAtNinetyFivePercentOfTheLimit_stayInOneBatch() {
        subscribe(null, null, null);

        putRaw(RawEntries.jsonOfLength(124_518), RawEntries.jsonOfLength(124_518));

        assertEquals(1, published.size());
        assertEquals(2, published.get(0).entries().size());
    }

    @Test
    void bodiesOneByteOverNinetyFivePercentOfTheLimit_areSplit() {
        subscribe(null, null, null);

        putRaw(RawEntries.jsonOfLength(124_518), RawEntries.jsonOfLength(124_519));

        assertEquals(2, published.size());
    }

    @Test
    void eventOverTheLimitAlone_isABatchOfItsOwn() {
        subscribe(null, null, null);

        putRaw(RawEntries.jsonOfLength(1_000), RawEntries.jsonOfLength(300_000), RawEntries.jsonOfLength(1_000));

        assertEquals(List.of(1, 1, 1), List.of(published.get(0).entries().size(), published.get(1).entries().size(),
                published.get(2).entries().size()));
    }

    @Test
    void attributesDoNotCountTowardsTheSplit() {
        subscribeWith("{\"MessageAttributes\":{\"pad\":{\"DataType\":\"String\",\"StringValue\":\""
                + "p".repeat(100_000) + "\"}}}", NO_RETRIES, null);

        put(entry("a", ""), entry("b", ""), entry("c", ""));

        assertEquals(1, published.size());
        assertEquals(3, published.get(0).entries().size());
    }

    @Test
    void parameters_areEvaluatedForEachEventAndSentWithTheMessage() {
        subscribeWith("{\"MessageGroupId\":\"{% 'g' & $events.Data.detail.n %}\",\"MessageDeduplicationId\":"
                + "\"{% 'd' & $events.Data.detail.n %}\",\"Subject\":\"{% 's' & $events.Data.detail.n %}\","
                + "\"MessageStructure\":\"json\",\"MessageAttributes\":{\"{% 'k' & $events.Data.detail.n %}\":"
                + "{\"DataType\":\"String\",\"StringValue\":\"{% 'v' & $events.Data.detail.n %}\"},\"b\":"
                + "{\"DataType\":\"Binary\",\"BinaryValue\":\"AQID\"}}}", NO_RETRIES, null);

        put(entry("one", ""), entry("two", ""));

        List<Map<String, Object>> entries = published.get(0).entries();
        assertEquals("gtwo", entries.get(1).get("MessageGroupId"));
        assertEquals("dtwo", entries.get(1).get("MessageDeduplicationId"));
        assertEquals("stwo", entries.get(1).get("Subject"));
        assertEquals("json", entries.get(1).get("MessageStructure"));
        Map<String, MessageAttributeValue> attributes = attributes(entries.get(0));
        assertEquals(Set.of("kone", "b"), attributes.keySet());
        assertEquals("vone", attributes.get("kone").getStringValue());
        assertEquals("String", attributes.get("kone").getDataType());
        assertArrayEquals(new byte[] {1, 2, 3}, attributes.get("b").getBinaryValue());
        assertEquals("Binary", attributes.get("b").getDataType());
    }

    @Test
    void parameterWithoutAValue_isLeftOut() {
        subscribeWith("{\"MessageGroupId\":\"{% $events.Data.detail.nope %}\",\"Subject\":"
                + "\"{% $events.Data.detail.nope %}\"}", NO_RETRIES, null);

        put(entry("one", ""));

        assertNull(published.get(0).entries().get(0).get("MessageGroupId"));
        assertNull(published.get(0).entries().get(0).get("Subject"));
        assertEquals(List.of(), sentToQueues);
    }

    @Test
    void stringValueWithoutAValue_becomesEmpty() {
        subscribeWith("{\"MessageAttributes\":{\"k\":{\"DataType\":\"String\",\"StringValue\":"
                + "\"{% $events.Data.detail.nope %}\"}}}", NO_RETRIES, null);

        put(entry("one", ""));

        assertEquals("", attributes(published.get(0).entries().get(0)).get("k").getStringValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"MessageDeduplicationId\":\"{% $error('second') %}\",\"MessageGroupId\":\"{% $error('first') %}\"",
            "\"Subject\":\"{% $error('second') %}\",\"MessageDeduplicationId\":\"{% $error('first') %}\"",
            "\"MessageStructure\":\"{% $error('second') %}\",\"Subject\":\"{% $error('first') %}\"",
            "\"MessageAttributes\":{\"a\":{\"DataType\":\"String\",\"StringValue\":\"{% $error('second') %}\"}},"
                    + "\"MessageStructure\":\"{% $error('first') %}\"",
    })
    void twoFailingParameters_reportTheOneAwsEvaluatesFirst(String parameters) {
        subscribeWith("{" + parameters + "}", NO_RETRIES, null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("JSONata target parameter expression evaluation failed: JSONata expression evaluation "
                + "failed. D3137: first", record(0).path("errorMessage").asString());
        assertEquals(List.of(), published);
    }

    @Test
    void attributeNameThatResolvesToNothing_failsTheWholeBatchWithoutARequestId() {
        subscribeWith("{\"MessageAttributes\":{\"{% $events.Data.detail.nope %}\":{\"DataType\":\"String\","
                + "\"StringValue\":\"v\"}}}", NO_RETRIES, null);

        put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        assertEquals(List.of(), published);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals("SnsParameters.MessageAttributes name resolved to null", record(0).path("errorMessage").asString());
        assertEquals(2, record(0).path("failedMessages").size());
        assertFalse(record(0).path("failedMessages").get(0).has("targetRequestId"));
    }

    @Test
    void duplicateAttributeNames_failTheWholeBatchWithoutARequestId() {
        subscribeWith("{\"MessageAttributes\":{\"{% $events.Data.detail.a %}\":{\"DataType\":\"String\","
                + "\"StringValue\":\"first\"},\"{% $events.Data.detail.b %}\":{\"DataType\":\"String\","
                + "\"StringValue\":\"last\"}}}", NO_RETRIES, null);

        put(entry("one", ",\"a\":\"dup\",\"b\":\"dup\""));

        awaitDeadLetters(1);
        assertEquals(List.of(), published);
        assertEquals("SnsParameters.MessageAttributes contains multiple names that resolve to \"dup\"",
                record(0).path("errorMessage").asString());
        assertFalse(record(0).path("failedMessages").get(0).has("targetRequestId"));
    }

    @Test
    void binaryValueThatIsNotBase64_failsTheBatchBeforeAnythingIsPublished() {
        subscribeWith("{\"MessageAttributes\":{\"k\":{\"DataType\":\"Binary\",\"BinaryValue\":\"not base64!\"}}}",
                NO_RETRIES, null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals(List.of(), published);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals("Message attribute 'k' binaryValue is not valid base64", record(0).path("errorMessage").asString());
        assertFalse(record(0).path("failedMessages").get(0).has("targetRequestId"));
    }

    @Test
    void missingTopic_isResourceNotFoundWithTheRequestIdOfTheCall() {
        publishFailure = new AwsException("NotFound", "Topic does not exist.", 404);
        subscribe(null, NO_RETRIES, null);

        put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        JsonNode record = record(0);
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals("RESOURCE_NOT_FOUND", record.path("errorCode").asString());
        assertEquals("Topic does not exist (Service: Sns, Status Code: 404, Request ID: " + requestId
                + ") (SDK Attempt Count: 1)", record.path("errorMessage").asString());
        assertEquals(requestId, record.at("/failedMessages/1/targetRequestId").asString());
    }

    @Test
    void anyOtherRefusalOfTheBatch_isCustomerValidationWithTheMessageAndARequestId() {
        publishFailure = new AwsException("BatchRequestTooLong",
                "The length of all the messages put together is more than the limit.", 400);
        subscribe(null, NO_RETRIES, null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals("The length of all the messages put together is more than the limit.",
                record(0).path("errorMessage").asString());
        assertTrue(record(0).path("failedMessages").get(0).hasNonNull("targetRequestId"));
    }

    @Test
    void refusedEntries_failAsAPartialBatchWithTheirDistinctCodesAndTheOthersArePublished() {
        refusedMarkers.addAll(Set.of("one", "three"));
        refusingPublishes.set(1);
        subscribe(null, NO_RETRIES, null);

        put(entry("one", ""), entry("two", ""), entry("three", ""));

        awaitDeadLetters(1);
        assertEquals(List.of("one", "two", "three"), markers(0));
        assertEquals("PARTIAL_BATCH_FAILURE", record(0).path("errorCode").asString());
        assertEquals("The target rejected one or more batch entries. Target error codes: InvalidParameter.",
                record(0).path("errorMessage").asString());
        assertFalse(record(0).path("failedMessages").get(0).has("targetRequestId"));
        assertEquals(3, record(0).path("failedMessages").size());
    }

    @Test
    void retry_publishesTheWholeBatchAgainAndALaterSuccessSendsNoDeadLetter() {
        refusedMarkers.add("one");
        refusingPublishes.set(1);
        subscribe(null, "{\"MaxRetryAttempts\":1}", null);

        put(entry("one", ""), entry("two", ""));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(2, published.size()));
        assertEquals(markers(0), markers(1));
        assertEquals(List.of("one", "two"), markers(1));
        assertEquals(List.of(), sentToQueues);
    }

    @Test
    void retriesThatKeepFailing_endInOneDeadLetterRecord() {
        publishFailure = new AwsException("NotFound", "Topic does not exist.", 404);
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":2}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        JsonNode record = record(0);
        assertEquals(subscriber.getArn(), record.path("subscriberArn").asString());
        assertEquals(TOPIC_ARN, record.path("targetArn").asString());
        assertEquals(2, record.path("retryAttempts").asInt());
        assertEquals("MaximumRetryAttempts", record.path("exhaustedRetryCondition").asString());
    }

    @Test
    void fifo_aFailedBatchIsRetriedBeforeTheNextOneIsPublished() {
        refusingPublishes.set(1);
        refusedMarkers.add("one");
        subscribe("FIFO", "{\"MaxRetryAttempts\":1}", "{\"MaxBatchSize\":1}");

        put(entry("one", ""), entry("two", ""));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(3, published.size()));
        assertEquals(List.of("one", "one", "two"), List.of(markers(0).get(0), markers(1).get(0), markers(2).get(0)));
        assertEquals(List.of(), sentToQueues);
    }

    @Test
    void slowTopic_holdsUpNeitherThePublisherNorAnotherSubscriber() {
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            release.await(10, TimeUnit.SECONDS);
            return publish(call);
        }).when(snsService).publishBatch(any(), any(), any());
        subscribe(null, null, null);
        service.createSubscriber(json("{\"Name\":\"queue\",\"EventBusArn\":\"" + bus + "\",\"InvokeConfiguration\":"
                + "{\"TargetArn\":\"" + QUEUE_ARN_PREFIX + "q\",\"RoleArn\":\"" + ROLE + "\"}}"), REGION);

        service.putEvents(json("{\"EventBusArn\":\"" + bus + "\",\"Entries\":[{\"Source\":\"a\",\"DetailType\":\"t\","
                + "\"Detail\":\"{}\"}]}"), REGION);

        assertEquals(1, sentToQueues.size());
        assertEquals(List.of(), published);
        release.countDown();
        awaitWorker();
        assertEquals(1, published.size());
    }

    @Test
    void refusedRole_isAccessDeniedNamingTheTopicAndNothingIsPublished() {
        refuse();
        SubscriberV2 subscriber = subscribe(null, NO_RETRIES, null);

        put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        assertAccessDenied(record(0), subscriber);
        assertEquals(List.of(), published);
    }

    @Test
    void refusedRole_attributeWithoutADataType_isCustomerValidationFirst() {
        refuse();
        doCallRealMethod().when(snsService).checkBatchMembers(any());
        subscribeWith("{\"MessageAttributes\":{\"k\":{\"StringValue\":\"v\"}}}", NO_RETRIES, null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals(List.of(), published);
    }

    @Test
    void refusedRole_missingTopic_isStillAccessDenied() {
        refuse();
        publishFailure = new AwsException("NotFound", "Topic does not exist.", 404);
        SubscriberV2 subscriber = subscribe(null, NO_RETRIES, null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertAccessDenied(record(0), subscriber);
    }

    @Test
    void refusedRole_attributeThatResolvesEmpty_isAccessDenied() {
        refuse();
        SubscriberV2 subscriber = subscribeWith("{\"MessageAttributes\":{\"k\":{\"DataType\":\"String\","
                + "\"StringValue\":\"{% $events.Data.detail.nope %}\"}}}", NO_RETRIES, null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertAccessDenied(record(0), subscriber);
        assertEquals(List.of(), published);
    }

    private void refuse() {
        when(role.mayCall(any(), eq("sns:Publish"), eq(TOPIC_ARN))).thenReturn(false);
    }

    private void assertAccessDenied(JsonNode record, SubscriberV2 subscriber) {
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals("EventBridge could not access " + TOPIC_ARN + ". Check that it exists and that the subscriber's "
                + "delivery role is allowed to access it.", record.path("errorMessage").asString());
        assertEquals(subscriber.getArn(), record.path("subscriberArn").asString());
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
    }

    private Object publish(InvocationOnMock call) {
        List<Map<String, Object>> entries = new ArrayList<>(call.getArgument(1));
        published.add(new Published(call.getArgument(0), entries, call.getArgument(2)));
        if (publishFailure != null) {
            throw publishFailure;
        }
        List<String[]> successful = new ArrayList<>();
        List<String[]> failed = new ArrayList<>();
        boolean refuse = refusingPublishes.getAndUpdate(left -> Math.max(0, left - 1)) > 0;
        for (Map<String, Object> entry : entries) {
            String id = (String) entry.get("Id");
            if (refuse && refusedMarkers.contains(marker((String) entry.get("Message")))) {
                failed.add(new String[] {id, "InvalidParameter", "refused", "true"});
            } else {
                successful.add(new String[] {id, "m" + id});
            }
        }
        return new SnsService.BatchPublishResult(successful, failed);
    }

    private List<String> markers(int batch) {
        return published.get(batch).entries().stream().map(entry -> marker((String) entry.get("Message"))).toList();
    }

    private List<String> ids(int batch) {
        return published.get(batch).entries().stream().map(entry -> (String) entry.get("Id")).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, MessageAttributeValue> attributes(Map<String, Object> entry) {
        return (Map<String, MessageAttributeValue>) entry.get("MessageAttributes");
    }

    private void awaitDeadLetters(int count) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(count, sentToQueues.size()));
    }

    private JsonNode record(int index) {
        return json(sentToQueues.get(index));
    }

    private SubscriberV2 subscribeWith(String snsParameters, String retryPolicy, String batchConfiguration) {
        return create(null, snsParameters, retryPolicy, batchConfiguration);
    }

    private SubscriberV2 subscribe(String type, String retryPolicy, String batchConfiguration) {
        return create(type, "{}", retryPolicy, batchConfiguration);
    }

    private SubscriberV2 create(String type, String snsParameters, String retryPolicy, String batchConfiguration) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "s" + subscribers.incrementAndGet());
        request.put("EventBusArn", bus);
        if (type != null) {
            request.put("Type", type);
        }
        ObjectNode invoke = request.putObject("InvokeConfiguration");
        invoke.put("TargetArn", TOPIC_ARN);
        invoke.put("RoleArn", ROLE);
        invoke.set("SnsParameters", json(snsParameters));
        if (retryPolicy != null) {
            request.set("RetryPolicy", json(retryPolicy));
        }
        if (batchConfiguration != null) {
            request.set("BatchConfiguration", json(batchConfiguration));
        }
        request.putObject("OnFailureConfiguration").put("Arn", QUEUE_ARN_PREFIX + "dead");
        SubscriberV2 subscriber = service.createSubscriber(request, REGION);
        subscriberArn = subscriber.getArn();
        return subscriber;
    }

    private void put(ObjectNode... entries) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        ArrayNode array = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            array.add(entry);
        }
        service.putEvents(request, REGION);
        awaitWorker();
    }

    private void putRaw(ObjectNode... entries) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        ArrayNode array = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            array.add(entry);
        }
        service.putRawEvents(request, REGION);
        awaitWorker();
    }

    private void awaitWorker() {
        await().atMost(10, TimeUnit.SECONDS).until(() -> !service.waitingInvocations(subscriberArn).isBusy());
    }

    private static ObjectNode entry(String marker, String extraDetail) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("Source", "a");
        entry.put("DetailType", "t");
        entry.put("Detail", "{\"n\":\"" + marker + "\"" + extraDetail + "}");
        return entry;
    }

    private static String marker(String body) {
        return body.startsWith("{") ? json(body).path("detail").path("n").asString() : "bytes" + body.length();
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
