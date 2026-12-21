package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.IamAuthorizedActions;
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
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.eventbridgev2.JsonataTransformers.jsonata;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventBridgeV2QueueRetryTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String QUEUE_ARN_PREFIX = "arn:aws:sqs:us-east-1:000000000000:";
    private static final String DEAD_LETTER_ACTION = IamAuthorizedActions.subscriberDelivery().deadLetter();
    private static final String URL_PREFIX = "http://floci.test:4566/" + ACCOUNT + "/";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String INGESTED = "2026-12-01T22:52:52.762Z";
    private static final String NOT_FOUND = "AWS.SimpleQueueService.NonExistentQueue";
    private static final String BAD_IS_A_FAILURE =
            "{% $events.Data.detail.bad ? $error('boom') : $string($events.Data) %}";
    private static final String FIFO_DELAY_REFUSAL = "The request include parameter that is not valid for this queue type.";

    private record Sent(String queueUrl, String body, Integer delaySeconds, String groupId, String deduplicationId,
                        Map<String, MessageAttributeValue> attributes) {
    }

    private final List<Duration> waits = new CopyOnWriteArrayList<>();
    private final List<String> timeline = new CopyOnWriteArrayList<>();
    private final List<Sent> delivered = new CopyOnWriteArrayList<>();
    private final List<Sent> deadLetters = new CopyOnWriteArrayList<>();
    private final Set<String> refusedMarkers = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sleeping = new AtomicInteger();
    private final AtomicInteger subscribers = new AtomicInteger();
    private final AtomicInteger cancelledWaits = new AtomicInteger();
    private final AtomicInteger targetCalls = new AtomicInteger();
    private String transformer;
    private volatile CountDownLatch gate = new CountDownLatch(0);
    private volatile boolean waitOnScope;
    private volatile boolean targetExists = true;
    private volatile int missingDeadLetterSends;
    private volatile CountDownLatch sendEntered;
    private volatile CountDownLatch sendRelease;
    private volatile Duration firstSend = Duration.ZERO;
    private String targetName = "target";
    private String deadLetterName = "dead";
    private SubscriberV2 waitingSubscriber;

    private ManualClock clock;
    private JsonataEvaluator jsonata;
    private SqsService sqsService;
    private final EventBridgeV2DeliveryRole role = EventBridgeV2DeliveryFixture.allowingRole();
    private EventBridgeV2Service service;
    private String bus;

    @BeforeEach
    void setUp() {
        sqsService = mock(SqsService.class);
        jsonata = spy(new JsonataEvaluator(MAPPER));
        EmulatorConfig config = EventBridgeV2DeliveryFixture.config();
        clock = new ManualClock(Instant.parse(INGESTED));
        EventBridgeV2Delivery delivery = new EventBridgeV2Delivery(sqsService, mock(SnsService.class),
                mock(LambdaService.class), config, clock, jsonata, role, (duration, scope) -> {
                    sleeping.incrementAndGet();
                    if (waitOnScope) {
                        boolean cancelled = scope.awaitClosed(Duration.ofHours(1));
                        if (cancelled) {
                            cancelledWaits.incrementAndGet();
                        }
                        return cancelled;
                    }
                    gate.await(30, TimeUnit.SECONDS);
                    waits.add(duration);
                    clock.advance(duration);
                    return false;
                }, () -> service);
        service = EventBridgeV2DeliveryFixture.service(delivery, clock);
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        doAnswer(this::checkQueueExists).when(sqsService).validateBatchPayloadSize(any(), any(), anyInt());
        doAnswer(this::checkFifoDelays).when(sqsService).validateBatchDelaySeconds(any(), any(), any());
        when(sqsService.sendMessage(any(), any(), any(), any(), any(), any(), any())).thenAnswer(this::recordSend);
    }

    @AfterEach
    void releaseThreads() {
        gate.countDown();
        service.clear();
    }

    @Test
    void firstAttempt_runsBeforePutEventsReturns() {
        subscribe(null, null);

        put(entry("one", ""), entry("two", ""));

        assertEquals(List.of("one", "two"), deliveredMarkers());
    }

    @Test
    void missingQueue_isRecordedAsResourceNotFoundWithTheRequestIdOfTheFailedCall() {
        targetExists = false;
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}");

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        JsonNode record = record(0);
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
        assertRecord(record, subscriber, "RESOURCE_NOT_FOUND", "The specified queue does not exist. (Service: Sqs, "
                + "Status Code: 400, Request ID: " + requestId + ") (SDK Attempt Count: 1)", "MaximumRetryAttempts", 0);
        assertEquals(List.of(events.get(0).eventId(), events.get(1).eventId()), failedEventIds(record));
        assertEquals(requestId, record.at("/failedMessages/1/targetRequestId").asString());
        assertEquals(List.of(), delivered);
    }

    @Test
    void missingFifoQueue_isNotFoundBeforeTheGroupIsChecked() {
        targetExists = false;
        targetName = "target.fifo";
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("RESOURCE_NOT_FOUND", record(0).path("errorCode").asString());
        assertRecordHeader(record(0), subscriber);
    }

    @Test
    void fifoQueue_whenOneEventHasNoGroup_refusesTheWholeBatch() {
        targetName = "target.fifo";
        SubscriberV2 subscriber = subscribeWith("{\"MessageGroupId\":\"{% $events.Data.detail.g %}\"}",
                "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ",\"g\":\"a\""), entry("two", ""), entry("three", ",\"g\":\"a\""));

        awaitDeadLetters(1);
        JsonNode record = record(0);
        assertRecord(record, subscriber, "CUSTOMER_VALIDATION", "The request must contain the parameter MessageGroupId.",
                "MaximumRetryAttempts", 0);
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
        assertEquals(3, record.path("failedMessages").size());
        assertEquals(List.of(), delivered);
    }

    @Test
    void fifoQueue_withADelay_refusesTheWholeBatch() {
        targetName = "target.fifo";
        SubscriberV2 subscriber = subscribeWith("{\"MessageGroupId\":\"g\",\"DelaySeconds\":\"1\"}",
                "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        JsonNode record = record(0);
        assertRecord(record, subscriber, "CUSTOMER_VALIDATION",
                "Value 1 for parameter DelaySeconds is invalid. Reason: " + FIFO_DELAY_REFUSAL,
                "MaximumRetryAttempts", 0);
        assertTrue(record.at("/failedMessages/0/targetRequestId").isString());
        assertEquals(List.of(), delivered);
    }

    @Test
    void delayThatIsNotAnInteger_failsTheWholeBatchBeforeAnythingIsSent() {
        SubscriberV2 subscriber = subscribeWith("{\"DelaySeconds\":\"{% $events.Data.detail.d %}\"}",
                "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""), entry("two", ",\"d\":\"abc\""), entry("three", ""));

        awaitDeadLetters(1);
        JsonNode record = record(0);
        assertRecord(record, subscriber, "CUSTOMER_VALIDATION", "delaySeconds must be a valid integer, got: abc",
                "MaximumRetryAttempts", 0);
        assertEquals(3, record.path("failedMessages").size());
        assertFalse(record.at("/failedMessages/0").has("targetRequestId"));
        assertEquals(0, targetCalls.get());
    }

    @Test
    void delayTheQueueRefuses_failsAsAPartialBatchAndTheOtherEntriesAreDelivered() {
        SubscriberV2 subscriber = subscribeWith("{\"DelaySeconds\":\"{% $events.Data.detail.d %}\"}",
                "{\"MaxRetryAttempts\":0}", null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", ""), entry("two", ",\"d\":\"9999\""),
                entry("three", ""));

        awaitDeadLetters(1);
        JsonNode record = record(0);
        assertRecord(record, subscriber, "PARTIAL_BATCH_FAILURE", "The target rejected one or more batch entries. "
                + "Target error codes: InvalidParameterValue.", "MaximumRetryAttempts", 0);
        assertEquals(List.of("one", "three"), deliveredMarkers());
        assertEquals(List.of(events.get(0).eventId(), events.get(1).eventId(), events.get(2).eventId()),
                failedEventIds(record));
        assertFalse(record.at("/failedMessages/0").has("targetRequestId"));
    }

    @Test
    void retryOfAPartialBatch_sendsTheEntriesThatWereDeliveredAgain() {
        subscribeWith("{\"DelaySeconds\":\"{% $events.Data.detail.d %}\"}", "{\"MaxRetryAttempts\":2}", null);

        put(entry("one", ""), entry("two", ",\"d\":\"9999\""), entry("three", ""));

        awaitDeadLetters(1);
        assertEquals(List.of("one", "three", "one", "three", "one", "three"), deliveredMarkers());
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2)), waits);
        assertEquals(2, record(0).path("retryAttempts").asInt());
        assertEquals(3, record(0).path("failedMessages").size());
    }

    @Test
    void parameterWithoutAValue_isLeftOutAndTheEntryIsDelivered() {
        subscribeWith("{\"DelaySeconds\":\"{% $events.Data.detail.d %}\"}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""), entry("two", ",\"d\":null"));

        assertEquals(2, delivered.size());
        assertNull(delivered.get(0).delaySeconds());
        assertNull(delivered.get(1).delaySeconds());
        assertEquals(List.of(), deadLetters);
    }

    @Test
    void messageAttributeWithoutAValue_getsAnEmptyValueTheQueueRefuses() {
        SubscriberV2 subscriber = subscribeWith("{\"MessageAttributes\":{\"k\":{\"DataType\":\"String\","
                + "\"StringValue\":\"{% $events.Data.detail.v %}\"}}}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ",\"v\":\"x\""), entry("two", ""));

        awaitDeadLetters(1);
        assertRecord(record(0), subscriber, "PARTIAL_BATCH_FAILURE", "The target rejected one or more batch entries. "
                + "Target error codes: InvalidParameterValue.", "MaximumRetryAttempts", 0);
        assertEquals(List.of("one"), deliveredMarkers());
        assertEquals("x", delivered.get(0).attributes().get("k").getStringValue());
    }

    @Test
    void maxBatchSize_splitsAPublishAndEachBatchIsDeadLetteredInOrder() {
        targetExists = false;
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":0}", "{\"MaxBatchSize\":2}");

        put(entry("one", ""), entry("two", ""), entry("three", ""));

        awaitDeadLetters(2);
        assertEquals(2, record(0).path("failedMessages").size());
        assertEquals(1, record(1).path("failedMessages").size());
        assertRecordHeader(record(1), subscriber);
    }

    @Test
    void noBatchConfiguration_tenEventsToABatch() {
        targetExists = false;
        subscribe(null, "{\"MaxRetryAttempts\":0}");
        List<ObjectNode> entries = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            entries.add(entry("e" + i, ""));
        }

        put(entries.toArray(new ObjectNode[0]));

        awaitDeadLetters(2);
        List<Integer> sizes = List.of(record(0).path("failedMessages").size(), record(1).path("failedMessages").size());
        assertEquals(Set.of(10, 1), Set.copyOf(sizes));
    }

    @Test
    void maxRetryAttempts_endsTheRetries() {
        subscribeWith("{\"DelaySeconds\":\"9999\"}", "{\"MaxRetryAttempts\":2}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals(3, targetCalls.get());
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2)), waits);
        assertEquals("MaximumRetryAttempts", record(0).path("exhaustedRetryCondition").asString());
        assertEquals(2, record(0).path("retryAttempts").asInt());
    }

    @Test
    void maxEventAge_endsTheRetriesBeforeTheNextWouldStartTooLate() {
        subscribeWith("{\"DelaySeconds\":\"9999\"}", "{\"MaxRetryAttempts\":185,\"MaxEventAgeInSeconds\":60}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals(5, targetCalls.get());
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2), Duration.ofSeconds(8),
                Duration.ofSeconds(32)), waits);
        assertEquals("MaximumEventAgeInSeconds", record(0).path("exhaustedRetryCondition").asString());
        assertEquals(4, record(0).path("retryAttempts").asInt());
    }

    @Test
    void fifo_theFirstAttemptCountsTowardsTheEventAge() {
        firstSend = Duration.ofSeconds(40);
        create("FIFO", "{\"DelaySeconds\":\"9999\"}", "{\"MaxRetryAttempts\":185,\"MaxEventAgeInSeconds\":60}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("MaximumEventAgeInSeconds", record(0).path("exhaustedRetryCondition").asString());
        assertEquals(3, record(0).path("retryAttempts").asInt());
    }

    @Test
    void retrySucceeding_stopsRetryingAndSendsNoDeadLetter() {
        refusedMarkers.add("one");
        gate = new CountDownLatch(1);
        subscribe(null, null);
        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));

        refusedMarkers.clear();
        gate.countDown();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(List.of("one"), deliveredMarkers()));
        assertEquals(List.of(), deadLetters);
    }

    @Test
    void fifo_laterPublishWaitsWhileABatchRetriesAndGoesOutRightAfterItIsDeadLettered() {
        refusedMarkers.add("one");
        gate = new CountDownLatch(1);
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":1}");

        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        put(entry("two", ""));

        assertEquals(List.of("attempt one"), timeline);
        assertEquals(1, service.waitingInvocations(subscriber.getArn()).size());
        gate.countDown();
        List<String> expected = List.of("attempt one", "attempt one", "dead-letter", "attempt two");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, timeline));
    }

    @Test
    void fifo_laterPublishGoesOutRightAfterTheRetriedBatchIsDelivered() {
        refusedMarkers.add("one");
        gate = new CountDownLatch(1);
        subscribe("FIFO", null);
        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        put(entry("two", ""));
        assertEquals(List.of("attempt one"), timeline);

        refusedMarkers.clear();
        gate.countDown();

        List<String> expected = List.of("attempt one", "attempt one", "attempt two");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, timeline));
        assertEquals(List.of(), deadLetters);
    }

    @Test
    void fifo_theRestOfAPublishWaitsBehindTheBatchThatFailed() {
        refusedMarkers.add("one");
        gate = new CountDownLatch(1);
        subscribe("FIFO", "{\"MaxRetryAttempts\":1}", "{\"MaxBatchSize\":1}");

        put(entry("one", ""), entry("two", ""), entry("three", ""));

        assertEquals(List.of("attempt one"), timeline);
        gate.countDown();
        List<String> expected = List.of("attempt one", "attempt one", "dead-letter", "attempt two", "attempt three");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, timeline));
    }

    @Test
    void fifo_aLaterBatchThatFailsIsRetriedInPlaceBeforeTheNextOne() {
        refusedMarkers.add("two");
        subscribe("FIFO", "{\"MaxRetryAttempts\":1}", "{\"MaxBatchSize\":1}");

        put(entry("one", ""), entry("two", ""), entry("three", ""));

        List<String> expected = List.of("attempt one", "attempt two", "attempt two", "dead-letter", "attempt three");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, timeline));
    }

    @Test
    void unordered_laterPublishIsDeliveredAtOnceWhileAnEarlierBatchRetries() {
        refusedMarkers.add("one");
        gate = new CountDownLatch(1);
        subscribe("UNORDERED", "{\"MaxRetryAttempts\":1}");

        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        put(entry("two", ""));

        assertEquals(List.of("two"), deliveredMarkers());
        assertEquals(List.of("attempt one", "attempt two"), timeline);
        gate.countDown();
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, deadLetters.size()));
    }

    @Test
    void unordered_laterBatchesOfAPublishAreAttemptedAtOnceWhileAnEarlierOneRetries() {
        refusedMarkers.add("one");
        gate = new CountDownLatch(1);
        subscribe("UNORDERED", "{\"MaxRetryAttempts\":1}", "{\"MaxBatchSize\":1}");

        put(entry("one", ""), entry("two", ""), entry("three", ""));

        assertEquals(List.of("two", "three"), deliveredMarkers());
        gate.countDown();
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, deadLetters.size()));
    }

    @Test
    void deleteSubscriber_whileAFifoRetryWaits_endsItWithoutSendingOrDeadLettering() {
        assertWaitingRetryEnds("FIFO", () -> service.deleteSubscriber(waitingSubscriber.getArn(), REGION));
    }

    @Test
    void deleteSubscriber_whileAnUnorderedRetryWaits_endsItWithoutSendingOrDeadLettering() {
        assertWaitingRetryEnds("UNORDERED", () -> service.deleteSubscriber(waitingSubscriber.getArn(), REGION));
    }

    @Test
    void clear_whileAFifoRetryWaits_endsItWithoutSendingOrDeadLettering() {
        assertWaitingRetryEnds("FIFO", service::clear);
    }

    @Test
    void clear_whileAnUnorderedRetryWaits_endsItWithoutSendingOrDeadLettering() {
        assertWaitingRetryEnds("UNORDERED", service::clear);
    }

    @Test
    void standardDeadLetterQueue_getsTheFirstEventsGroupIdAndNoDeduplicationId() {
        targetExists = false;
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("one", "", "{\"EventGroupId\":\"group-1\"}"), entry("two", "", "{\"EventGroupId\":\"group-2\"}"));

        awaitDeadLetters(1);
        assertEquals("group-1", deadLetters.get(0).groupId());
        assertNull(deadLetters.get(0).deduplicationId());
    }

    @Test
    void standardDeadLetterQueue_leavesTheDelayToTheQueue() {
        targetExists = false;
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("one", "", "{\"EventGroupId\":\"group-1\"}"));

        awaitDeadLetters(1);
        assertNull(deadLetters.get(0).delaySeconds());
    }

    @Test
    void fifoDeadLetterQueue_keepsTheFirstEventsGroupIdAndEventId() {
        targetExists = false;
        deadLetterName = "dead.fifo";
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", "", "{\"EventGroupId\":\"group-1\"}"));

        awaitDeadLetters(1);
        assertEquals("group-1", deadLetters.get(0).groupId());
        assertEquals(events.get(0).eventId(), deadLetters.get(0).deduplicationId());
    }

    @Test
    void fifo_deleteSubscriberDuringTheFirstAttempt_dropsTheFailedBatchWithoutRetries() throws Exception {
        assertCancelledDuringFirstAttempt("FIFO", "{\"MaxRetryAttempts\":0}", null, false);
    }

    @Test
    void fifo_deleteSubscriberDuringTheFirstAttempt_dropsTheFailedBatchEvenWithRetriesLeft() throws Exception {
        assertCancelledDuringFirstAttempt("FIFO", "{\"MaxRetryAttempts\":1}", null, false);
    }

    @Test
    void fifo_clearDuringTheFirstAttempt_dropsTheFailedBatch() throws Exception {
        assertCancelledDuringFirstAttempt("FIFO", "{\"MaxRetryAttempts\":1}", null, true);
    }

    @Test
    void unordered_deleteSubscriberDuringTheFirstAttempt_dropsTheFailedBatchWithoutRetries() throws Exception {
        assertCancelledDuringFirstAttempt("UNORDERED", "{\"MaxRetryAttempts\":0}", null, false);
    }

    @Test
    void unordered_deleteSubscriberDuringTheFirstAttempt_dropsTheFailedBatchEvenWithRetriesLeft() throws Exception {
        assertCancelledDuringFirstAttempt("UNORDERED", "{\"MaxRetryAttempts\":1}", null, false);
    }

    @Test
    void unordered_clearDuringTheFirstAttempt_dropsTheFailedBatch() throws Exception {
        assertCancelledDuringFirstAttempt("UNORDERED", "{\"MaxRetryAttempts\":1}", null, true);
    }

    @Test
    void fifo_deleteSubscriberDuringTheFirstOfTwoBatches_sendsNoSecondBatch() throws Exception {
        assertCancelledDuringFirstAttempt("FIFO", "{\"MaxRetryAttempts\":1}", "{\"MaxBatchSize\":1}", false);
    }

    @Test
    void unordered_deleteSubscriberDuringTheFirstOfTwoBatches_sendsNoSecondBatch() throws Exception {
        assertCancelledDuringFirstAttempt("UNORDERED", "{\"MaxRetryAttempts\":1}", "{\"MaxBatchSize\":1}", false);
    }

    @Test
    void duplicateAttributeNames_failTheBatchAndNothingIsSent() {
        subscribeWith("{\"MessageAttributes\":{\"{% $events.Data.detail.a %}\":{\"DataType\":\"String\","
                + "\"StringValue\":\"first\"},\"{% $events.Data.detail.b %}\":{\"DataType\":\"String\","
                + "\"StringValue\":\"last\"}}}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ",\"a\":\"dup\",\"b\":\"dup\""));

        awaitDeadLetters(1);
        assertEquals(List.of(), delivered);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals("SqsParameters.MessageAttributes contains multiple names that resolve to \"dup\"",
                record(0).path("errorMessage").asString());
        assertFalse(record(0).path("failedMessages").get(0).has("targetRequestId"));
    }

    @Test
    void attributeNameWithNoValue_failsTheBatch() {
        subscribeWith("{\"MessageAttributes\":{\"{% $events.Data.detail.nope %}\":{\"DataType\":\"String\","
                + "\"StringValue\":\"v\"}}}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals(List.of(), delivered);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals("SqsParameters.MessageAttributes name resolved to null", record(0).path("errorMessage").asString());
    }

    @Test
    void attributeNameAndStringValueExpressions_areEvaluatedAndABinaryValueIsKept() {
        subscribeWith("{\"MessageAttributes\":{\"{% 'k_' & $events.Data.detail.n %}\":{\"DataType\":\"String\","
                + "\"StringValue\":\"{% 'v_' & $events.Data.detail.n %}\"},\"lit\":{\"DataType\":\"Binary\","
                + "\"BinaryValue\":\"AQID\"}}}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""));

        Map<String, MessageAttributeValue> attributes = delivered.get(0).attributes();
        assertEquals(Set.of("k_one", "lit"), attributes.keySet());
        assertEquals("v_one", attributes.get("k_one").getStringValue());
    }

    @Test
    void parameterThatDoesNotEvaluateToAString_failsTheWholeBatchAndTheEventsStayInIt() {
        subscribeWith("{\"MessageGroupId\":\"{% $events.Data.detail.g %}\"}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""), entry("two", ",\"g\":5"), entry("three", ""));

        awaitDeadLetters(1);
        assertEquals(List.of(), delivered);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals("JSONata target parameter expression evaluation failed: expression must evaluate to a string, "
                + "got: Long", record(0).path("errorMessage").asString());
        assertEquals(3, record(0).path("failedMessages").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"DelaySeconds\":\"{% $error('second') %}\",\"MessageAttributes\":{\"a\":{\"DataType\":\"String\","
                    + "\"StringValue\":\"{% $error('first') %}\"}}",
            "\"MessageGroupId\":\"{% $error('second') %}\",\"DelaySeconds\":\"{% $error('first') %}\"",
            "\"MessageDeduplicationId\":\"{% $error('second') %}\",\"MessageGroupId\":\"{% $error('first') %}\"",
            "\"DelaySeconds\":\"{% 'x' %}\",\"MessageDeduplicationId\":\"{% $error('first') %}\"",
    })
    void twoFailingParameters_reportTheOneAwsResolvesFirst(String parameters) {
        subscribeWith("{" + parameters + "}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("JSONata target parameter expression evaluation failed: JSONata expression evaluation failed. "
                + "D3137: first", record(0).path("errorMessage").asString());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void parametersThatFailForTwoEvents_reportTheLaterEvent(int retries) {
        subscribeWith("{\"MessageGroupId\":\"{% $error($events.Data.detail.n) %}\"}",
                "{\"MaxRetryAttempts\":" + retries + "}", null);

        put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        assertEquals("JSONata target parameter expression evaluation failed: JSONata expression evaluation failed. "
                + "D3137: two", record(0).path("errorMessage").asString());
    }

    @Test
    void delaySecondsThatIsNotAnInteger_keepsItsMessage() {
        subscribeWith("{\"DelaySeconds\":\"{% 'x' %}\"}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("delaySeconds must be a valid integer, got: x", record(0).path("errorMessage").asString());
    }

    @Test
    void jsonataString_isTheBodyAsIs() {
        transformer = jsonata("{% 'hello ' & $events.Data.detail.n %}");
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("m1", ""));

        assertEquals(List.of("hello m1"), delivered.stream().map(Sent::body).toList());
    }

    @Test
    void jsonataObjectAndNumber_areTheirJsonText() {
        transformer = jsonata("{% $events.Data.detail.n = 'm1' ? {'a': $events.Data.detail.n, 'b': [1.5]} : 5 %}");
        subscribe(null, "{\"MaxRetryAttempts\":0}", "{\"MaxBatchSize\":1}");

        put(entry("m1", ""), entry("m2", ""));

        assertEquals(List.of("{\"a\":\"m1\",\"b\":[1.5]}", "5"), delivered.stream().map(Sent::body).toList());
    }

    @Test
    void jsonataFailureOfOneOfThree_unordered_leavesTheOthersTogetherAndFailsItAlone() {
        transformer = jsonata(BAD_IS_A_FAILURE);
        subscribe("UNORDERED", "{\"MaxRetryAttempts\":0}");

        put(entry("m1", ""), entry("bad", ",\"bad\":true"), entry("m3", ""));

        awaitDeadLetters(1);
        assertEquals(List.of("attempt m1", "attempt m3", "dead-letter"), timeline);
        assertEquals(List.of("m1", "m3"), deliveredMarkers());
        assertTransformationFailureRecord();
    }

    @Test
    void jsonataFailureOfOneOfThree_fifo_endsTheBatchBeforeItAndDeliversTheOthersAfterItsRecord() {
        transformer = jsonata(BAD_IS_A_FAILURE);
        subscribe("FIFO", "{\"MaxRetryAttempts\":0}");

        put(entry("m1", ""), entry("bad", ",\"bad\":true"), entry("m3", ""));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertEquals(List.of("attempt m1", "dead-letter", "attempt m3"), timeline));
        assertTransformationFailureRecord();
    }

    @Test
    void jsonataFailure_isEvaluatedAgainOnARetryAndDelivers() {
        long late = Instant.parse(INGESTED).toEpochMilli() + 400;
        transformer = jsonata("{% $millis() < " + late + " ? $error('early') : $string($events.Data) %}");
        subscribe(null, "{\"MaxRetryAttempts\":2}");

        put(entry("m1", ""));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(List.of("m1"), deliveredMarkers()));
        assertEquals(List.of(Duration.ofMillis(500)), waits);
        assertEquals(List.of(), deadLetters);
    }

    @Test
    void retry_evaluatesEveryEventAndParameterAgainAndSendsTheGoodEventEachTime() {
        transformer = jsonata("{% $events.Data.detail.n = 'empty' ? '' : $string($millis()) %}");
        subscribeWith("{\"MessageAttributes\":{\"at\":{\"DataType\":\"String\",\"StringValue\":"
                + "\"{% $string($millis()) %}\"}}}", "{\"MaxRetryAttempts\":2}", null);

        put(entry("empty", ""), entry("good", ""));

        awaitDeadLetters(1);
        assertEquals(3, delivered.size());
        assertEquals(3, delivered.stream().map(Sent::body).distinct().count());
        for (Sent sent : delivered) {
            assertEquals(sent.body(), sent.attributes().get("at").getStringValue());
        }
        assertEquals("The target rejected one or more batch entries. Target error codes: EmptyValue.",
                record(0).path("errorMessage").asString());
    }

    @Test
    void unordered_aParameterThatFailsFirstThenATransformation_deliversTheOthersAndDeadLettersThatEventAlone() {
        long late = Instant.parse(INGESTED).toEpochMilli() + 500;
        transformer = jsonata("{% $events.Data.detail.bad and $millis() >= " + late
                + " ? $error('boom') : $string($events.Data) %}");
        create("UNORDERED", "{\"MessageAttributes\":{\"at\":{\"DataType\":\"String\",\"StringValue\":"
                + "\"{% $millis() < " + late + " ? $error('early') : 'x' %}\"}}}",
                "{\"MaxRetryAttempts\":3}", null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("a", ""), entry("bad", ",\"bad\":true"),
                entry("c", ""));

        awaitDeadLetters(1);
        assertEquals(List.of("a", "c"), deliveredMarkers());
        assertEquals("INPUT_TRANSFORMATION_FAILURE", record(0).path("errorCode").asString());
        assertEquals(3, record(0).path("retryAttempts").asInt());
        assertEquals(List.of(events.get(1).eventId()), failedEventIds(record(0)));
    }

    @Test
    void fifo_aRetryEvaluatesTheBodyAndTheParametersAfterTheWait() {
        long start = Instant.parse(INGESTED).toEpochMilli();
        transformer = jsonata("{% $string($millis()) %}");
        refusedMarkers.add("bytes13");
        gate = new CountDownLatch(1);
        create("FIFO", "{\"MessageAttributes\":{\"at\":{\"DataType\":\"String\",\"StringValue\":"
                + "\"{% $string($millis()) %}\"}}}", "{\"MaxRetryAttempts\":1}", null);
        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));

        refusedMarkers.clear();
        gate.countDown();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, delivered.size()));
        assertEquals(String.valueOf(start + 500), delivered.get(0).body());
        assertEquals(String.valueOf(start + 500), delivered.get(0).attributes().get("at").getStringValue());
        verify(jsonata, times(4)).evaluateEvents(any(), any(), any());
    }

    @Test
    void fifo_deleteSubscriberWhileARetryIsEvaluated_sendsNothingMore() {
        transformer = jsonata("{% $string($events.Data) %}");
        refusedMarkers.add("one");
        gate = new CountDownLatch(1);
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":1}");
        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        OrderedQueue<EventBridgeV2Delivery.Batch> queue = service.waitingInvocations(subscriber.getArn());
        doAnswer(call -> {
            service.deleteSubscriber(subscriber.getArn(), REGION);
            return call.callRealMethod();
        }).when(jsonata).evaluateEvents(any(), any(), any());

        gate.countDown();
        queue.drain(batch -> { });

        assertTrue(queue.isClosed());
        assertEquals(List.of("attempt one"), timeline);
    }

    @Test
    void fifo_theEventsAfterTheFirstBatchAreEvaluatedOnlyOnceTheBatchIsDone() {
        long start = Instant.parse(INGESTED).toEpochMilli();
        transformer = jsonata("{% {'detail': $events.Data.detail, 't': $millis()} %}");
        refusedMarkers.addAll(List.of("one", "two"));
        gate = new CountDownLatch(1);
        subscribe("FIFO", "{\"MaxRetryAttempts\":1}", "{\"MaxBatchSize\":2}");

        put(entry("one", ""), entry("two", ""), entry("three", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        put(entry("four", ""));
        refusedMarkers.clear();
        gate.countDown();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(4, delivered.size()));
        assertEquals(List.of("one", "two", "three", "four"), deliveredMarkers());
        assertEquals(Collections.nCopies(4, start + 500),
                delivered.stream().map(sent -> json(sent.body()).path("t").asLong()).toList());
    }

    @Test
    void jsonataFailureThatPersists_isDeadLetteredWithTheLastFailure() {
        transformer = jsonata("{% $error('always') %}");
        subscribe(null, "{\"MaxRetryAttempts\":1}");

        put(entry("m1", ""));

        awaitDeadLetters(1);
        assertEquals("INPUT_TRANSFORMATION_FAILURE", record(0).path("errorCode").asString());
        assertEquals("JSONata expression evaluation failed. D3137: always", record(0).path("errorMessage").asString());
        assertEquals(1, record(0).path("retryAttempts").asInt());
        assertEquals(List.of(), delivered);
    }

    @Test
    void allParametersOfAnEventShareOneInstantAndTheTransformerHasItsOwn() {
        AtomicLong ticks = new AtomicLong(1_000);
        Clock ticking = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(ticks.incrementAndGet());
            }
        };
        EmulatorConfig config = EventBridgeV2DeliveryFixture.config();
        EventBridgeV2Delivery delivery = new EventBridgeV2Delivery(sqsService, mock(SnsService.class),
                mock(LambdaService.class), config, ticking, new JsonataEvaluator(MAPPER), role,
                (duration, scope) -> false, () -> service);
        SubscriberV2 subscriber = new SubscriberV2();
        subscriber.setArn("arn:aws:events:us-east-1:000000000000:subscriber/t/abc");
        String now = "{% $string($millis()) %}";
        subscriber.setInvokeConfiguration(json("{\"TargetArn\":\"" + QUEUE_ARN_PREFIX + targetName + "\",\"RoleArn\":\""
                + ROLE + "\",\"SqsParameters\":{\"MessageGroupId\":\"" + now + "\",\"MessageDeduplicationId\":\""
                + now + "\",\"MessageAttributes\":{\"" + now + "\":{\"DataType\":\"String\",\"StringValue\":\""
                + now + "\"}}}}"));
        subscriber.setTransformer(json(jsonata("{% $string($millis()) %}")));
        ObjectNode system = MAPPER.createObjectNode();
        system.put("aws:SequenceNumber", "1");
        PublishedEvent event = new PublishedEvent(json("{}"), MAPPER.createObjectNode(), system);

        List<EventBridgeV2Delivery.Batch> batches = delivery.deliver(subscriber, List.of(event));
        assertNull(delivery.attempt(batches.get(0)));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> group = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> deduplication = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, MessageAttributeValue>> attributes = ArgumentCaptor.forClass(Map.class);
        verify(sqsService).sendMessage(any(), body.capture(), any(), group.capture(), deduplication.capture(),
                attributes.capture(), any());
        String attributeName = attributes.getValue().keySet().iterator().next();
        assertEquals(group.getValue(), deduplication.getValue());
        assertEquals(group.getValue(), attributeName);
        assertEquals(group.getValue(), attributes.getValue().get(attributeName).getStringValue());
        assertNotEquals(group.getValue(), body.getValue());
    }

    @Test
    void rawBytesOfTwoLargeEvents_areSentInTwoBatchesThatEachFitTheLimit() {
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        putRaw(rawBytes(500_000), rawBytes(500_000));

        ArgumentCaptor<Integer> sizes = ArgumentCaptor.forClass(Integer.class);
        verify(sqsService, times(2)).validateBatchPayloadSize(any(), any(), sizes.capture());
        assertEquals(List.of(666_668, 666_668), sizes.getAllValues());
        assertEquals(2, delivered.size());
    }

    @Test
    void rawBytesThatFitTogether_stayInOneBatch() {
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        putRaw(rawBytes(200_000), rawBytes(200_000), rawBytes(200_000));

        ArgumentCaptor<Integer> sizes = ArgumentCaptor.forClass(Integer.class);
        verify(sqsService).validateBatchPayloadSize(any(), any(), sizes.capture());
        assertEquals(List.of(3 * 266_668), sizes.getAllValues());
        assertEquals(3, delivered.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"FIFO", "UNORDERED"})
    void attributesThatTakeTheBodiesOverTheLimit_doNotSplitTheBatch(String type) {
        refusedMarkers.add("a");
        create(type, "{\"MessageAttributes\":{\"pad\":{\"DataType\":\"String\",\"StringValue\":"
                + "\"{% $events.Data.detail.pad %}\"}}}", "{\"MaxRetryAttempts\":1}", null);
        String pad = ",\"pad\":\"" + "p".repeat(200_000) + "\"";

        put(entry("a", pad), entry("b", pad), entry("c", pad));

        awaitDeadLetters(1);
        ArgumentCaptor<Integer> sizes = ArgumentCaptor.forClass(Integer.class);
        verify(sqsService, times(2)).validateBatchPayloadSize(any(), any(), sizes.capture());
        assertTrue(sizes.getAllValues().stream().allMatch(size -> size > 1_200_000), sizes.getAllValues().toString());
        assertEquals(3, record(0).path("failedMessages").size());
    }

    @Test
    void rawEventOverTheLimitAlone_staysABatchOfItsOwn() {
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        putRaw(rawBytes(100_000), rawBytes(800_000), rawBytes(100_000));

        ArgumentCaptor<Integer> sizes = ArgumentCaptor.forClass(Integer.class);
        verify(sqsService, times(3)).validateBatchPayloadSize(any(), any(), sizes.capture());
        assertEquals(List.of(133_336, 1_066_668, 133_336), sizes.getAllValues());
    }

    @Test
    void bodiesAtNinetyFivePercentOfTheLimit_stayInOneBatch() {
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        putRaw(RawEntries.jsonOfLength(500_000), RawEntries.jsonOfLength(496_147));

        ArgumentCaptor<Integer> sizes = ArgumentCaptor.forClass(Integer.class);
        verify(sqsService).validateBatchPayloadSize(any(), any(), sizes.capture());
        assertEquals(List.of(996_147), sizes.getAllValues());
    }

    @Test
    void bodiesOneByteOverNinetyFivePercentOfTheLimit_areSplit() {
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        putRaw(RawEntries.jsonOfLength(500_000), RawEntries.jsonOfLength(496_148));

        ArgumentCaptor<Integer> sizes = ArgumentCaptor.forClass(Integer.class);
        verify(sqsService, times(2)).validateBatchPayloadSize(any(), any(), sizes.capture());
        assertEquals(List.of(500_000, 496_148), sizes.getAllValues());
    }

    @Test
    void binaryValueThatIsNotBase64_failsTheBatchBeforeAnythingIsSent() {
        subscribeWith("{\"MessageAttributes\":{\"k\":{\"DataType\":\"Binary\",\"BinaryValue\":\"not base64!\"}}}",
                "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        assertEquals(List.of(), delivered);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals("Message attribute 'k' binaryValue is not valid base64", record(0).path("errorMessage").asString());
        assertFalse(record(0).path("failedMessages").get(0).has("targetRequestId"));
    }

    @Test
    void binaryValueThatIsNotBase64_isCheckedAfterTheExpressionsOfTheBatch() {
        subscribeWith("{\"MessageAttributes\":{\"k\":{\"DataType\":\"Binary\",\"BinaryValue\":\"not base64!\"}},"
                + "\"MessageGroupId\":\"{% $events.Data.detail.n = 'one' ? $error('group') : 'g' %}\"}",
                "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        assertEquals("JSONata target parameter expression evaluation failed: JSONata expression evaluation failed. "
                + "D3137: group", record(0).path("errorMessage").asString());
    }

    @Test
    void attributeWithoutADataType_isRefusedByTheQueue() {
        subscribeWith("{\"MessageAttributes\":{\"k\":{\"StringValue\":\"v\"}}}", "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals(List.of(), delivered);
        assertEquals("PARTIAL_BATCH_FAILURE", record(0).path("errorCode").asString());
        assertEquals("The target rejected one or more batch entries. Target error codes: InvalidParameterValue.",
                record(0).path("errorMessage").asString());
    }

    @Test
    void emptyBody_isRefusedWithEmptyValueAndTheOtherEntriesAreStillSent() {
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        putRaw(rawBytes(3), rawBytes(0), rawBytes(6));

        awaitDeadLetters(1);
        assertEquals(List.of("bytes4", "bytes8"), deliveredMarkers());
        assertEquals("PARTIAL_BATCH_FAILURE", record(0).path("errorCode").asString());
        assertEquals("The target rejected one or more batch entries. Target error codes: EmptyValue.",
                record(0).path("errorMessage").asString());
    }

    @Test
    void refusedRole_binaryValueThatIsNotBase64_isStillCustomerValidation() {
        refuse("target");
        subscribeWith("{\"MessageAttributes\":{\"k\":{\"DataType\":\"Binary\",\"BinaryValue\":\"not base64!\"}}}",
                "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("CUSTOMER_VALIDATION", record(0).path("errorCode").asString());
        assertEquals(List.of(), delivered);
    }

    @Test
    void refusedRole_missingQueue_isStillResourceNotFound() {
        refuse("target");
        targetExists = false;
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertEquals("RESOURCE_NOT_FOUND", record(0).path("errorCode").asString());
        assertEquals(List.of(), delivered);
    }

    @Test
    void refusedRole_existingQueue_isAccessDenied() {
        refuse("target");
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("one", ""), entry("two", ""));

        awaitDeadLetters(1);
        String requestId = record(0).at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
        assertRecord(record(0), subscriber, "ACCESS_DENIED", accessDenied("target"), "MaximumRetryAttempts", 0);
        assertEquals(List.of(), delivered);
    }

    @Test
    void refusedRole_fifoQueueWhereAnEventHasNoGroup_isAccessDenied() {
        refuse("target.fifo");
        targetName = "target.fifo";
        SubscriberV2 subscriber = subscribeWith("{\"MessageGroupId\":\"{% $events.Data.detail.g %}\"}",
                "{\"MaxRetryAttempts\":0}", null);

        put(entry("one", ",\"g\":\"a\""), entry("two", ""));

        awaitDeadLetters(1);
        assertRecord(record(0), subscriber, "ACCESS_DENIED", accessDenied("target.fifo"), "MaximumRetryAttempts", 0);
        assertEquals(List.of(), delivered);
    }

    @Test
    void refusedRole_thenAllowedOnARetry_deliversWithoutADeadLetter() {
        when(role.mayCall(any(), eq("sqs:SendMessageBatch"), eq(queueRequest("target")))).thenReturn(false, true);
        subscribe(null, "{\"MaxRetryAttempts\":2}");

        put(entry("one", ""));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(List.of("one"), deliveredMarkers()));
        assertEquals(List.of(), deadLetters);
    }

    @Test
    void refusedRole_forTheDeadLetterQueue_retriesTheSendFiveTimesWithTheDeliveryWaitsThenDropsIt() {
        refuse("target");
        when(role.mayPerform(any(), eq(DEAD_LETTER_ACTION), eq(QUEUE_ARN_PREFIX + "dead"))).thenReturn(false);
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("one", ""));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> verify(role, times(6))
                .mayPerform(any(), eq(DEAD_LETTER_ACTION), eq(QUEUE_ARN_PREFIX + "dead")));
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2), Duration.ofSeconds(8),
                Duration.ofSeconds(32), Duration.ofSeconds(128)), waits);
        assertEquals(List.of(), deadLetters);
        assertEquals(List.of(), delivered);
    }

    @Test
    void refusedRole_forTheDeadLetterQueue_thenAllowedOnARetry_sendsTheRecord() {
        refuse("target");
        when(role.mayPerform(any(), eq(DEAD_LETTER_ACTION), eq(QUEUE_ARN_PREFIX + "dead")))
                .thenReturn(false, false, true);
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("one", ""));

        awaitDeadLetters(1);
        assertRecord(record(0), subscriber, "ACCESS_DENIED", accessDenied("target"), "MaximumRetryAttempts", 0);
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2)), waits);
    }

    @Test
    void missingDeadLetterQueue_createdDuringTheRetries_getsTheRecord() {
        refusedMarkers.add("one");
        missingDeadLetterSends = 3;
        subscribe(null, "{\"MaxRetryAttempts\":0}");

        put(entry("one", ""));

        List<String> expected = List.of("attempt one", "dead-letter");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, timeline));
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2), Duration.ofSeconds(8)), waits);
    }

    @Test
    void fifo_laterPublishWaitsWhileTheDeadLetterSendRetries() {
        refusedMarkers.add("one");
        missingDeadLetterSends = 1;
        gate = new CountDownLatch(1);
        subscribe("FIFO", "{\"MaxRetryAttempts\":0}");

        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        put(entry("two", ""));

        assertEquals(List.of("attempt one"), timeline);
        gate.countDown();
        List<String> expected = List.of("attempt one", "dead-letter", "attempt two");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, timeline));
    }

    @Test
    void unordered_laterPublishGoesOutWhileTheDeadLetterSendRetries() {
        refusedMarkers.add("one");
        missingDeadLetterSends = 1;
        gate = new CountDownLatch(1);
        subscribe("UNORDERED", "{\"MaxRetryAttempts\":0}");

        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        put(entry("two", ""));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(List.of("two"), deliveredMarkers()));
        assertEquals(List.of(), deadLetters);
        gate.countDown();
        awaitDeadLetters(1);
    }

    @Test
    void deleteSubscriber_whileADeadLetterSendWaitsToRetry_endsItWithoutSending() {
        refusedMarkers.add("one");
        missingDeadLetterSends = 1;
        waitOnScope = true;
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}");
        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));

        service.deleteSubscriber(subscriber.getArn(), REGION);

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, cancelledWaits.get()));
        assertEquals(List.of(), deadLetters);
    }

    /** Refuses the batch a delivery sends to the queue. */
    private void refuse(String queueName) {
        when(sqsService.queueExists(any(), any())).thenAnswer(call -> targetExists);
        when(role.mayCall(any(), eq("sqs:SendMessageBatch"), eq(queueRequest(queueName)))).thenReturn(false);
    }

    /** The request a send to the queue is, naming it by its URL. */
    private static ObjectNode queueRequest(String queueName) {
        return MAPPER.createObjectNode().put("QueueUrl", URL_PREFIX + queueName);
    }

    private static String accessDenied(String queueName) {
        return EventBridgeV2DeliveryFixture.accessDeniedMessage(QUEUE_ARN_PREFIX + queueName);
    }

    private void putRaw(ObjectNode... entries) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        ArrayNode array = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            array.add(entry);
        }
        service.putRawEvents(request, REGION, RawEntries.OPEN_FORMAT);
    }

    private static ObjectNode rawBytes(int length) {
        return RawEntries.of(new byte[length], "application/octet-stream");
    }

    private void assertCancelledDuringFirstAttempt(String type, String retryPolicy, String batchConfiguration,
                                                   boolean clear) throws Exception {
        refusedMarkers.add("one");
        sendEntered = new CountDownLatch(1);
        sendRelease = new CountDownLatch(1);
        SubscriberV2 subscriber = subscribe(type, retryPolicy, batchConfiguration);
        Thread publisher = Thread.ofVirtual().start(() -> put(entry("one", ""), entry("two", "")));
        assertTrue(sendEntered.await(10, TimeUnit.SECONDS));

        if (clear) {
            service.clear();
        } else {
            service.deleteSubscriber(subscriber.getArn(), REGION);
        }
        sendRelease.countDown();

        await().atMost(10, TimeUnit.SECONDS).until(() -> !publisher.isAlive());
        if ("UNORDERED".equals(type) && retryPolicy.contains("\"MaxRetryAttempts\":1")) {
            await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        }
        boolean oneBatch = batchConfiguration == null;
        assertEquals(oneBatch ? 2 : 1, targetCalls.get());
        assertEquals(oneBatch ? List.of("two") : List.of(), deliveredMarkers());
        assertEquals(List.of(), deadLetters);
    }

    private void assertWaitingRetryEnds(String type, Runnable cancel) {
        refusedMarkers.add("one");
        waitOnScope = true;
        waitingSubscriber = subscribe(type, null);
        put(entry("one", ""));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));

        cancel.run();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, cancelledWaits.get()));
        assertEquals(1, targetCalls.get());
        assertEquals(List.of(), deadLetters);
    }

    private Object checkQueueExists(InvocationOnMock call) {
        String queueUrl = call.getArgument(0);
        if (!targetExists && queueUrl.equals(URL_PREFIX + targetName)) {
            throw new AwsException(NOT_FOUND, "The specified queue does not exist.", 400);
        }
        return null;
    }

    private Object checkFifoDelays(InvocationOnMock call) {
        String queueUrl = call.getArgument(0);
        List<Integer> delays = call.getArgument(2);
        for (Integer delay : delays) {
            if (queueUrl.endsWith(".fifo") && delay != null && delay != 0) {
                throw new AwsException("InvalidParameterValue", "Value " + delay + " for parameter DelaySeconds is "
                        + "invalid. Reason: " + FIFO_DELAY_REFUSAL, 400);
            }
        }
        return null;
    }

    private Object recordSend(InvocationOnMock call) {
        String queueUrl = call.getArgument(0);
        Sent sent = new Sent(queueUrl, call.getArgument(1), call.getArgument(2), call.getArgument(3),
                call.getArgument(4), call.getArgument(5));
        if (queueUrl.startsWith(URL_PREFIX + "dead")) {
            if (missingDeadLetterSends > 0) {
                missingDeadLetterSends--;
                throw new AwsException("AWS.SimpleQueueService.NonExistentQueue", "The specified queue does not exist.",
                        400);
            }
            deadLetters.add(sent);
            timeline.add("dead-letter");
            return null;
        }
        if (targetCalls.incrementAndGet() == 1) {
            clock.advance(firstSend);
        }
        String marker = marker(sent.body());
        timeline.add("attempt " + marker);
        CountDownLatch release = sendRelease;
        if (release != null && targetCalls.get() == 1) {
            sendEntered.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Integer delay = sent.delaySeconds();
        if (refusedMarkers.contains(marker) || delay != null && delay > 900) {
            throw new AwsException("InvalidParameterValue", "Value " + delay + " for parameter DelaySeconds is invalid. "
                    + "Reason: Must be >= 0 and <= 900.", 400);
        }
        delivered.add(sent);
        return null;
    }

    private void assertTransformationFailureRecord() {
        assertEquals(1, deadLetters.size());
        assertEquals("INPUT_TRANSFORMATION_FAILURE", record(0).path("errorCode").asString());
        assertEquals("JSONata expression evaluation failed. D3137: boom", record(0).path("errorMessage").asString());
        assertEquals(1, record(0).path("failedMessages").size());
        assertFalse(record(0).path("failedMessages").get(0).has("targetRequestId"));
    }

    private List<String> deliveredMarkers() {
        return delivered.stream().map(sent -> marker(sent.body())).toList();
    }

    private void awaitDeadLetters(int count) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(count, deadLetters.size()));
    }

    private JsonNode record(int index) {
        return json(deadLetters.get(index).body());
    }

    private static List<String> failedEventIds(JsonNode record) {
        List<String> ids = new ArrayList<>();
        for (JsonNode message : record.path("failedMessages")) {
            ids.add(message.path("eventId").asString());
        }
        return ids;
    }

    private void assertRecordHeader(JsonNode record, SubscriberV2 subscriber) {
        assertEquals("1.0", record.path("version").asString());
        assertEquals(bus, record.path("busArn").asString());
        assertEquals(subscriber.getArn(), record.path("subscriberArn").asString());
        assertEquals(QUEUE_ARN_PREFIX + targetName, record.path("targetArn").asString());
    }

    private void assertRecord(JsonNode record, SubscriberV2 subscriber, String errorCode, String errorMessage,
                              String condition, int retryAttempts) {
        assertRecordHeader(record, subscriber);
        assertEquals(errorCode, record.path("errorCode").asString());
        assertEquals(errorMessage, record.path("errorMessage").asString());
        assertEquals(condition, record.path("exhaustedRetryCondition").asString());
        assertEquals(retryAttempts, record.path("retryAttempts").asInt());
        Map<String, MessageAttributeValue> attributes = deadLetters.get(0).attributes();
        assertEquals(errorCode, attributes.get("ERROR_CODE").getStringValue());
        assertEquals(errorMessage, attributes.get("ERROR_MESSAGE").getStringValue());
        assertTrue(attributes.containsKey("RETRY_ATTEMPTS"));
    }

    private SubscriberV2 subscribe(String type, String retryPolicy) {
        return subscribe(type, retryPolicy, null);
    }

    private SubscriberV2 subscribe(String type, String retryPolicy, String batchConfiguration) {
        return create(type, "{}", retryPolicy, batchConfiguration);
    }

    private SubscriberV2 subscribeWith(String sqsParameters, String retryPolicy, String batchConfiguration) {
        return create(null, sqsParameters, retryPolicy, batchConfiguration);
    }

    private SubscriberV2 create(String type, String sqsParameters, String retryPolicy, String batchConfiguration) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "s" + subscribers.incrementAndGet());
        request.put("EventBusArn", bus);
        if (type != null) {
            request.put("Type", type);
        }
        ObjectNode invoke = request.putObject("InvokeConfiguration");
        invoke.put("TargetArn", QUEUE_ARN_PREFIX + targetName);
        invoke.put("RoleArn", ROLE);
        invoke.set("SqsParameters", json(sqsParameters));
        if (transformer != null) {
            request.set("Transformer", json(transformer));
        }
        if (retryPolicy != null) {
            request.set("RetryPolicy", json(retryPolicy));
        }
        if (batchConfiguration != null) {
            request.set("BatchConfiguration", json(batchConfiguration));
        }
        request.putObject("OnFailureConfiguration").put("Arn", QUEUE_ARN_PREFIX + deadLetterName);
        return service.createSubscriber(request, REGION);
    }

    private List<EventBridgeV2Service.PutEventsResult> put(ObjectNode... entries) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        ArrayNode array = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            array.add(entry);
        }
        return service.putEvents(request, REGION);
    }

    private static ObjectNode entry(String marker, String extraDetail) {
        return entry(marker, extraDetail, null);
    }

    private static ObjectNode entry(String marker, String extraDetail, String systemMetadata) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("Source", "a");
        entry.put("DetailType", "t");
        entry.put("Detail", "{\"n\":\"" + marker + "\"" + extraDetail + "}");
        if (systemMetadata != null) {
            entry.set("SystemMetadata", json(systemMetadata));
        }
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
