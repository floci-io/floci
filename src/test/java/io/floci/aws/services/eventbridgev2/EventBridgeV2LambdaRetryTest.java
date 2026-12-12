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
import io.floci.aws.services.lambda.model.InvokeResult;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static io.floci.aws.services.eventbridgev2.JsonataTransformers.jsonata;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EventBridgeV2LambdaRetryTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:handler";
    private static final String DEAD_LETTER_QUEUE_PREFIX = "arn:aws:sqs:us-east-1:000000000000:";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String GENERATED = "<generated>";
    private static final String INGESTED = "2026-12-01T22:52:52.762Z";
    private static final String COMPUTE_EXECUTION_ERROR_MESSAGE = "The delivery failed. Use this record's error code "
            + "and request id when investigating, and contact AWS Support if the failure persists.";
    private static final long START = Instant.parse(INGESTED).toEpochMilli();
    private static final InvokeResult OK = new InvokeResult(200, null, new byte[0], null, "request");
    private static final InvokeResult ACCEPTED = new InvokeResult(202, null, new byte[0], null, "request");
    private static final InvokeResult FUNCTION_ERROR = new InvokeResult(200, "Unhandled", new byte[0], null, "request");
    private static final List<String> ATTRIBUTE_NAMES = List.of("BUS_ARN", "SUBSCRIBER_ARN", "TARGET_ARN", "ERROR_CODE",
            "ERROR_MESSAGE", "EXHAUSTED_RETRY_CONDITION", "RETRY_ATTEMPTS");

    private record Sent(String queueUrl, String body, Map<String, MessageAttributeValue> attributes, String groupId,
                        String deduplicationId) {
    }

    private final List<Duration> waits = new CopyOnWriteArrayList<>();
    private final List<String> timeline = new CopyOnWriteArrayList<>();
    private final List<String> trace = new CopyOnWriteArrayList<>();
    private final List<String> invoked = new CopyOnWriteArrayList<>();
    private final List<String> payloads = new CopyOnWriteArrayList<>();
    private final List<Sent> sent = new CopyOnWriteArrayList<>();
    private final AtomicInteger sleeping = new AtomicInteger();
    private final AtomicInteger subscribers = new AtomicInteger();
    private final AtomicInteger sendAttempts = new AtomicInteger();
    private final AtomicInteger cancelledWaits = new AtomicInteger();
    private String transformer;
    private String batchConfiguration;
    private volatile CountDownLatch gate = new CountDownLatch(0);
    private volatile IntFunction<InvokeResult> outcome = attempt -> OK;
    private volatile boolean failFirstSend;
    private volatile boolean waitOnScope;
    private volatile Duration oversleep = Duration.ZERO;
    private String deadLetterName = "dead";
    private SubscriberV2 waitingSubscriber;

    private ManualClock clock;
    private LambdaService lambdaService;
    private SqsService sqsService;
    private final EventBridgeV2DeliveryRole role = EventBridgeV2DeliveryFixture.allowingRole();
    private EventBridgeV2Service service;
    private String bus;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        sqsService = mock(SqsService.class);
        EmulatorConfig config = EventBridgeV2DeliveryFixture.config();
        clock = new ManualClock(Instant.parse(INGESTED));
        EventBridgeV2Delivery delivery = new EventBridgeV2Delivery(sqsService, mock(SnsService.class), lambdaService,
                config, clock, new JsonataEvaluator(MAPPER), role, (duration, scope) -> {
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
                    trace.add("wait " + duration.toMillis());
                    clock.advance(duration.plus(oversleep));
                    return false;
                }, () -> service);
        service = EventBridgeV2DeliveryFixture.service(delivery, clock);
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        AtomicInteger attempts = new AtomicInteger();
        when(lambdaService.invoke(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            String marker = marker(call.getArgument(3));
            invoked.add(marker);
            payloads.add(new String((byte[]) call.getArgument(3), StandardCharsets.UTF_8));
            timeline.add("invoke " + marker);
            trace.add("invoke " + String.join(",", markers(call.getArgument(3))));
            return outcome.apply(attempts.incrementAndGet());
        });
        when(sqsService.sendMessage(any(), any(), any(), any(), any(), any(), any())).thenAnswer(this::recordSend);
    }

    @AfterEach
    void releaseThreads() {
        gate.countDown();
        service.clear();
    }

    @Test
    void functionError_retriedUntilMaxRetryAttempts_thenDeadLettered() {
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":2}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertEquals(3, invoked.size());
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2)), waits);
        assertRecord(subscriber, FUNCTION, "COMPUTE_EXECUTION_ERROR", COMPUTE_EXECUTION_ERROR_MESSAGE,
                "MaximumRetryAttempts", 2, messages(message(events.get(0), null, null, INGESTED, null)));
    }

    @Test
    void maxEventAge_endsTheRetriesBeforeTheNextWouldStartTooLate() {
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":185,\"MaxEventAgeInSeconds\":60}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertEquals(5, invoked.size());
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2), Duration.ofSeconds(8),
                Duration.ofSeconds(32)), waits);
        assertRecord(subscriber, FUNCTION, "COMPUTE_EXECUTION_ERROR", COMPUTE_EXECUTION_ERROR_MESSAGE,
                "MaximumEventAgeInSeconds", 4, messages(message(events.get(0), null, null, INGESTED, null)));
    }

    @Test
    void noRetryPolicy_usesFiveRetriesAndAnAgeOfThreeHundredSeconds() {
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe(null, null, true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertEquals(6, invoked.size());
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2), Duration.ofSeconds(8),
                Duration.ofSeconds(32), Duration.ofSeconds(128)), waits);
        assertRecord(subscriber, FUNCTION, "COMPUTE_EXECUTION_ERROR", COMPUTE_EXECUTION_ERROR_MESSAGE,
                "MaximumRetryAttempts", 5, messages(message(events.get(0), null, null, INGESTED, null)));
    }

    @Test
    void jsonataFailureOfOneEvent_failsItAloneAndTheOthersAreInvokedTogether() {
        transformer = jsonata("{% $events.Data.detail.bad ? $error('boom') : $string($events.Data) %}");
        SubscriberV2 subscriber = subscribe("UNORDERED", "{\"MaxRetryAttempts\":0}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("m1", null), badEntry(), entry("m3", null));

        awaitSent(1);
        assertEquals(List.of("m1"), invoked);
        assertRecord(subscriber, FUNCTION, "INPUT_TRANSFORMATION_FAILURE",
                "JSONata expression evaluation failed. D3137: boom", "MaximumRetryAttempts", 0,
                messages(message(events.get(1), null, null, INGESTED, null)));
    }

    @Test
    void jsonataFailureOfOneEvent_isEvaluatedAgainOnEachRetry() {
        transformer = jsonata("{% $error('boom') %}");
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":2}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of(), invoked);
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2)), waits);
        assertRecord(subscriber, FUNCTION, "INPUT_TRANSFORMATION_FAILURE",
                "JSONata expression evaluation failed. D3137: boom", "MaximumRetryAttempts", 2,
                messages(message(events.get(0), null, null, INGESTED, null)));
    }

    @Test
    void jsonataFifo_deliversTheEventsBeforeAndAfterAFailedOneAroundItsRecord() {
        transformer = jsonata("{% $events.Data.detail.bad ? $error('boom') : $string($events.Data) %}");
        subscribe("FIFO", "{\"MaxRetryAttempts\":0}", true, null);

        put(entry("m1", null), badEntry(), entry("m3", null));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertEquals(List.of("invoke m1", "dead-letter", "invoke m3"), timeline));
    }

    @Test
    void unordered_aTransformationThatFailsOnARetry_takesOnlyItsEventOutOfTheBatch() {
        transformer = badFrom(START + 500);
        outcome = attempt -> attempt == 1 ? FUNCTION_ERROR : OK;
        SubscriberV2 subscriber = subscribe("UNORDERED", "{\"MaxRetryAttempts\":3}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("a", null), badEntry(), entry("c", null));

        awaitSent(1);
        assertEquals(List.of(List.of("a", "bad", "c"), List.of("a", "c")),
                payloads.stream().map(payload -> markers(payload.getBytes(StandardCharsets.UTF_8))).toList());
        assertRecord(subscriber, FUNCTION, "INPUT_TRANSFORMATION_FAILURE",
                "JSONata expression evaluation failed. D3137: boom", "MaximumRetryAttempts", 3,
                messages(message(events.get(1), null, null, INGESTED, null)));
    }

    @Test
    void unordered_aTransformationThatFailsOnARetry_deadLettersEachPartAloneWithTheFullRetryCount() {
        transformer = badFrom(START + 500);
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe("UNORDERED", "{\"MaxRetryAttempts\":3}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("a", null), badEntry(), entry("c", null));

        awaitSent(2);
        assertRecord(sentWith("COMPUTE_EXECUTION_ERROR"), subscriber, FUNCTION, "COMPUTE_EXECUTION_ERROR",
                COMPUTE_EXECUTION_ERROR_MESSAGE, "MaximumRetryAttempts", 3,
                messages(message(events.get(0), null, null, INGESTED, null),
                        message(events.get(2), null, null, INGESTED, null)));
        assertRecord(sentWith("INPUT_TRANSFORMATION_FAILURE"), subscriber, FUNCTION, "INPUT_TRANSFORMATION_FAILURE",
                "JSONata expression evaluation failed. D3137: boom", "MaximumRetryAttempts", 3,
                messages(message(events.get(1), null, null, INGESTED, null)));
    }

    @Test
    void fifo_aTransformationThatFailsOnARetry_splitsTheBatchAndEachPartKeepsTheRetriesMade() {
        transformer = badFrom(START + 500);
        outcome = attempt -> FUNCTION_ERROR;
        subscribe("FIFO", "{\"MaxRetryAttempts\":3}", true, null);

        put(entry("a", null), badEntry(), entry("c", null), entry("d", null));

        List<String> expected = List.of("invoke a,bad,c,d", "wait 500", "invoke a", "wait 2000", "invoke a",
                "wait 8000", "invoke a", "dead-letter COMPUTE_EXECUTION_ERROR 1 3", "wait 2000", "wait 8000",
                "dead-letter INPUT_TRANSFORMATION_FAILURE 1 3", "invoke c,d", "wait 2000", "invoke c,d", "wait 8000",
                "invoke c,d", "dead-letter COMPUTE_EXECUTION_ERROR 2 3");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, trace));
    }

    @Test
    void fifo_aFailedEventThatRecoveredBeforeItsTurn_goesOutWithTheEventsAfterIt() {
        transformer = jsonata("{% $events.Data.detail.bad and $millis() < " + (START + 1000)
                + " ? $error('boom') : $string($events.Data) %}");
        outcome = attempt -> attempt <= 4 ? FUNCTION_ERROR : OK;
        subscribe("FIFO", "{\"MaxRetryAttempts\":3}", true, null);

        put(entry("a", null), badEntry(), entry("c", null), entry("d", null));

        List<String> expected = List.of("invoke a", "wait 500", "invoke a", "wait 2000", "invoke a", "wait 8000",
                "invoke a", "dead-letter COMPUTE_EXECUTION_ERROR 1 3", "invoke bad,c,d");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, trace));
    }

    @ParameterizedTest
    @ValueSource(strings = {"FIFO", "UNORDERED"})
    void retry_sendsAPayloadThatIsEvaluatedAgainAfterAFunctionError(String type) {
        transformer = jsonata("{% {'t': $millis()} %}");
        outcome = attempt -> FUNCTION_ERROR;
        subscribe(type, "{\"MaxRetryAttempts\":2}", true, null);

        put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of("[{\"t\":" + START + "}]", "[{\"t\":" + (START + 500) + "}]",
                "[{\"t\":" + (START + 2500) + "}]"), payloads);
    }

    @Test
    void fifo_aFailedEventThatRecoversOnALaterRetry_joinsItsBatchAgain() {
        transformer = failingWhen(failing("bad", START + 500, START + 2500));
        outcome = attempt -> FUNCTION_ERROR;
        subscribe("FIFO", "{\"MaxRetryAttempts\":3}", true, null);

        put(entry("a", null), badEntry(), entry("c", null));

        List<String> expected = List.of("invoke a,bad,c", "wait 500", "invoke a", "wait 2000", "invoke a,bad,c",
                "wait 8000", "invoke a,bad,c", "dead-letter COMPUTE_EXECUTION_ERROR 3 3");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, trace));
    }

    @Test
    void fifo_theEventsLeftOutOnARetry_goOnFromTheRetriesOfTheirFirstEventWhenTheBatchShrinks() {
        transformer = failingWhen(failing("b2", START + 500, START + 13000),
                failing("b1", START + 2500, START + 13000));
        outcome = attempt -> FUNCTION_ERROR;
        subscribe("FIFO", "{\"MaxRetryAttempts\":3}", true, null);

        put(entry("a", null), entry("b1", null), entry("b2", null), entry("d", null));

        List<String> expected = List.of("invoke a,b1,b2,d", "wait 500", "invoke a,b1", "wait 2000", "invoke a",
                "wait 8000", "invoke a", "dead-letter COMPUTE_EXECUTION_ERROR 1 3", "wait 8000", "invoke b1,b2,d",
                "dead-letter COMPUTE_EXECUTION_ERROR 3 3");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, trace));
    }

    @Test
    void fifo_theEventsLeftOutOnARetry_goOnFromTheRetriesOfTheirFirstEventWhenTheBatchGrows() {
        transformer = failingWhen(failing("b1", START + 500, START + 2500),
                failing("b2", START + 500, START + 13000));
        outcome = attempt -> FUNCTION_ERROR;
        subscribe("FIFO", "{\"MaxRetryAttempts\":3}", true, null);

        put(entry("a", null), entry("b1", null), entry("b2", null), entry("d", null));

        List<String> expected = List.of("invoke a,b1,b2,d", "wait 500", "invoke a", "wait 2000", "invoke a,b1",
                "wait 8000", "invoke a,b1", "dead-letter COMPUTE_EXECUTION_ERROR 2 3", "wait 2000", "wait 8000",
                "invoke b2,d", "dead-letter COMPUTE_EXECUTION_ERROR 2 3");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, trace));
    }

    @Test
    void fifo_theEventsLeftOutOnARetry_goOnAtOnceWhenTheEventsBeforeThemAreDelivered() {
        transformer = failingWhen(failing("bad", START + 500, START + 600));
        outcome = attempt -> {
            if (attempt == 1) {
                return FUNCTION_ERROR;
            }
            clock.advance(Duration.ofMillis(100));
            return OK;
        };
        subscribe("FIFO", "{\"MaxRetryAttempts\":3}", true, null);

        put(entry("a", null), badEntry(), entry("c", null));

        List<String> expected = List.of("invoke a,bad,c", "wait 500", "invoke a", "invoke bad,c");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, trace));
    }

    @ParameterizedTest
    @CsvSource({"FIFO,4", "UNORDERED,3"})
    void eventAge_countsFromTheFirstAttemptOfAFifoBatchAndFromIngestionOtherwise(String type, int retryAttempts) {
        outcome = attempt -> {
            if (attempt == 1) {
                clock.advance(Duration.ofSeconds(40));
                return OK;
            }
            return FUNCTION_ERROR;
        };
        batchConfiguration = "{\"MaxBatchSize\":1}";
        subscribe(type, "{\"MaxRetryAttempts\":185,\"MaxEventAgeInSeconds\":60}", true, null);

        put(entry("a", null), entry("b", null));

        awaitSent(1);
        JsonNode record = json(sent.get(0).body());
        assertEquals("MaximumEventAgeInSeconds", record.path("exhaustedRetryCondition").asString());
        assertEquals(retryAttempts, record.path("retryAttempts").asInt());
    }

    @Test
    void fifo_theEventsLeftOutOnARetry_areTriedOnceAfterTheEventAgeRanOut() {
        transformer = failingWhen(failing("bad", START + 500, START + 60_000));
        outcome = attempt -> {
            if (attempt <= 3) {
                clock.advance(Duration.ofSeconds(25));
            }
            return FUNCTION_ERROR;
        };
        subscribe("FIFO", "{\"MaxRetryAttempts\":185,\"MaxEventAgeInSeconds\":60}", true, null);

        put(entry("a", null), badEntry(), entry("c", null));

        List<String> expected = List.of("invoke a,bad,c", "wait 500", "invoke a", "wait 2000", "invoke a",
                "dead-letter COMPUTE_EXECUTION_ERROR 1 2", "invoke bad,c", "dead-letter COMPUTE_EXECUTION_ERROR 2 1");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, trace));
    }

    @Test
    void fifo_theEventsLeftOutOnARetry_keepTheEventAgeOfTheWholeBatch() {
        transformer = badFrom(START + 500);
        outcome = attempt -> FUNCTION_ERROR;
        subscribe("FIFO", "{\"MaxRetryAttempts\":185,\"MaxEventAgeInSeconds\":60}", true, null);

        put(entry("a", null), badEntry(), entry("c", null));

        awaitSent(3);
        assertEquals(List.of(4, 3, 2),
                sent.stream().map(message -> json(message.body()).path("retryAttempts").asInt()).toList());
        assertEquals(List.of("MaximumEventAgeInSeconds"), sent.stream()
                .map(message -> json(message.body()).path("exhaustedRetryCondition").asString()).distinct().toList());
    }

    @Test
    void failingParameter_failsTheBatchWithoutARequestIdAndIsRetried() {
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":1}", true,
                "{\"Qualifier\":\"{% $error('bad') %}\"}");

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of(), invoked);
        assertRecord(subscriber, FUNCTION, "CUSTOMER_VALIDATION", "JSONata target parameter expression evaluation "
                + "failed: JSONata expression evaluation failed. D3137: bad", "MaximumRetryAttempts", 1,
                messages(message(events.get(0), null, null, INGESTED, null)));
    }

    @Test
    void jsonataPayloadThatIsNotJson_failsTheBatchWithARequestIdAndNothingIsInvoked() {
        transformer = jsonata("{% 'x' %}");
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of(), invoked);
        String requestId = json(sent.get(0).body()).at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
        assertRecord(subscriber, FUNCTION, "CUSTOMER_VALIDATION", "Could not parse request body into json: Could not "
                + "parse payload into json: Unrecognized token 'x': was expecting (JSON String, Number, Array, Object "
                + "or token 'null', 'true' or 'false')\n at [Source: REDACTED (`StreamReadFeature."
                + "INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 2]", "MaximumRetryAttempts", 0,
                messages(message(events.get(0), null, null, INGESTED, requestId)));
    }

    @Test
    void refusedRole_isAccessDeniedNamingTheTargetAndNothingIsInvoked() {
        refuse(FUNCTION);
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of(), invoked);
        assertAccessDenied(subscriber, FUNCTION);
    }

    @Test
    void refusedRole_isRetriedLikeAnyOtherFailure() {
        refuse(FUNCTION);
        subscribe(null, "{\"MaxRetryAttempts\":2}", true, null);

        put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(2)), waits);
        assertEquals(2, json(sent.get(0).body()).path("retryAttempts").asInt());
        assertEquals(List.of(), invoked);
    }

    @Test
    void refusedRole_withAQualifierParameter_asksWithTheQualifierApartAndNamesTheTarget() {
        refuse(FUNCTION, "live");
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, "{\"Qualifier\":\"live\"}");

        put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of(), invoked);
        assertAccessDenied(subscriber, FUNCTION);
    }

    @ParameterizedTest
    @ValueSource(strings = {":live", ":$LATEST"})
    void refusedRole_withAQualifiedTarget_asksAboutTheTargetAsGiven(String qualifier) {
        refuse(FUNCTION + qualifier, null);
        SubscriberV2 subscriber = subscribeTo(FUNCTION + qualifier, null, "{\"MaxRetryAttempts\":0}", true, null);

        put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of(), invoked);
        assertAccessDenied(subscriber, FUNCTION + qualifier);
    }

    @Test
    void refusedRole_whenTheFunctionIsMissing_isStillAccessDenied() {
        refuse(FUNCTION);
        outcome = attempt -> {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + FUNCTION, 404);
        };
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        put(entry("one", null));

        awaitSent(1);
        assertAccessDenied(subscriber, FUNCTION);
    }

    @Test
    void refusedRole_withAJsonataPayloadThatIsNotJson_isAccessDenied() {
        refuse(FUNCTION);
        transformer = jsonata("{% 'x' %}");
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        put(entry("one", null));

        awaitSent(1);
        assertAccessDenied(subscriber, FUNCTION);
    }

    @Test
    void refusedRole_withAnEventInvocation_isAccessDenied() {
        refuse(FUNCTION);
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, "{\"InvocationType\":\"EVENT\"}");

        put(entry("one", null));

        awaitSent(1);
        assertEquals(List.of(), invoked);
        assertAccessDenied(subscriber, FUNCTION);
    }

    @Test
    void retryDelay_growsFourfoldAndNeverOverflows() {
        assertEquals(Duration.ofMillis(500), EventBridgeV2Delivery.retryDelay(1));
        assertEquals(Duration.ofSeconds(2), EventBridgeV2Delivery.retryDelay(2));
        assertEquals(Duration.ofSeconds(8), EventBridgeV2Delivery.retryDelay(3));
        assertEquals(Duration.ofSeconds(128), EventBridgeV2Delivery.retryDelay(5));
        assertTrue(EventBridgeV2Delivery.retryDelay(12).compareTo(Duration.ofSeconds(86400)) > 0);
        assertEquals(EventBridgeV2Delivery.retryDelay(12), EventBridgeV2Delivery.retryDelay(186));
    }

    @Test
    void noRetries_oneRecordListsEveryEventOfTheBatch() {
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null), entry("two",
                "{\"EventGroupId\":\"group-1\",\"DeduplicationId\":\"dedup-1\"}"), entry("three", null));

        awaitSent(1);
        assertEquals(1, invoked.size());
        assertEquals(List.of(), waits);
        assertEquals(1, sent.size());
        assertRecord(subscriber, FUNCTION, "COMPUTE_EXECUTION_ERROR", COMPUTE_EXECUTION_ERROR_MESSAGE,
                "MaximumRetryAttempts", 0, messages(
                        message(events.get(0), null, null, INGESTED, null),
                        message(events.get(1), "group-1", "dedup-1", INGESTED, null),
                        message(events.get(2), null, null, INGESTED, null)));
    }

    @Test
    void missingFunction_retriedAndRecordedAsResourceNotFound() {
        outcome = attempt -> {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + FUNCTION, 404);
        };
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":1}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertEquals(2, invoked.size());
        assertEquals(List.of(Duration.ofMillis(500)), waits);
        assertNotFoundRecord(subscriber, FUNCTION, FUNCTION + ":$LATEST", events.get(0));
    }

    @Test
    void missingFunction_withAQualifierParameter_namesTheQualifiedFunction() {
        outcome = attempt -> {
            throw new AwsException("ResourceNotFoundException", "Function not found: " + FUNCTION, 404);
        };
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true,
                "{\"Qualifier\":\"live\"}");

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertNotFoundRecord(subscriber, FUNCTION, FUNCTION + ":live", events.get(0));
    }

    @Test
    void missingFunction_withAQualifiedTarget_namesTheTargetAsStored() {
        outcome = attempt -> {
            throw new AwsException("ResourceNotFoundException", "Function not found", 404);
        };
        SubscriberV2 subscriber = subscribeTo(FUNCTION + ":v1", null, "{\"MaxRetryAttempts\":0}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertNotFoundRecord(subscriber, FUNCTION + ":v1", FUNCTION + ":v1", events.get(0));
    }

    @Test
    void anotherException_isRecordedAsAComputeExecutionError() {
        outcome = attempt -> {
            throw new IllegalStateException("boom");
        };
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertRecord(subscriber, FUNCTION, "COMPUTE_EXECUTION_ERROR", COMPUTE_EXECUTION_ERROR_MESSAGE,
                "MaximumRetryAttempts", 0, messages(message(events.get(0), null, null, INGESTED, null)));
    }

    @Test
    void successOnTheSecondAttempt_stopsRetryingAndSendsNoDeadLetter() {
        outcome = attempt -> attempt == 1 ? FUNCTION_ERROR : OK;
        subscribe("FIFO", null, true, null);

        put(entry("one", null));
        put(entry("two", null));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(3, invoked.size()));
        assertEquals(List.of("one", "one", "two"), invoked);
        assertEquals(List.of(Duration.ofMillis(500)), waits);
        verifyNoInteractions(sqsService);
    }

    @Test
    void noOnFailureConfiguration_retriesStillHappenAndNothingIsSent() {
        outcome = attempt -> FUNCTION_ERROR;
        subscribe("FIFO", "{\"MaxRetryAttempts\":1}", false, null);

        put(entry("one", null));
        put(entry("two", null));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(4, invoked.size()));
        assertEquals(List.of("one", "one", "two", "two"), invoked);
        assertEquals(List.of(Duration.ofMillis(500), Duration.ofMillis(500)), waits);
        verifyNoInteractions(sqsService);
    }

    @Test
    void eventInvocation_acceptedIsDeliveredAndNeverRetried() {
        outcome = attempt -> ACCEPTED;
        subscribe("FIFO", null, true, "{\"InvocationType\":\"EVENT\"}");

        put(entry("one", null));
        put(entry("two", null));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(2, invoked.size()));
        assertEquals(List.of("one", "two"), invoked);
        assertEquals(List.of(), waits);
        verifyNoInteractions(sqsService);
    }

    @Test
    void eventInvocation_aFunctionErrorLaterIsLambdasBusiness() {
        outcome = attempt -> FUNCTION_ERROR;
        subscribe("FIFO", null, true, "{\"InvocationType\":\"EVENT\"}");

        put(entry("one", null));
        put(entry("two", null));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(2, invoked.size()));
        assertEquals(List.of(), waits);
        verifyNoInteractions(sqsService);
    }

    @Test
    void eventInvocation_aMissingFunctionStillFailsAndIsRetried() {
        outcome = attempt -> {
            throw new AwsException("ResourceNotFoundException", "Function not found", 404);
        };
        subscribe(null, "{\"MaxRetryAttempts\":1}", true, "{\"InvocationType\":\"EVENT\"}");

        put(entry("one", null));

        awaitSent(1);
        assertEquals(2, invoked.size());
    }

    @Test
    void unordered_aFailingBatchDoesNotHoldUpTheNext() {
        outcome = attempt -> FUNCTION_ERROR;
        gate = new CountDownLatch(1);
        subscribe("UNORDERED", "{\"MaxRetryAttempts\":1}", true, null);

        put(entry("one", null));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        put(entry("two", null));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(List.of("one", "two"), invoked));
        assertEquals(List.of(), waits);
        gate.countDown();
        awaitSent(2);
        assertEquals(4, invoked.size());
    }

    @Test
    void fifo_laterBatchesWaitWhileABatchIsRetried() {
        outcome = attempt -> FUNCTION_ERROR;
        gate = new CountDownLatch(1);
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":1}", true, null);

        put(entry("one", "{\"EventGroupId\":\"group-1\"}"));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));
        put(entry("two", "{\"EventGroupId\":\"group-1\"}"));

        assertEquals(1, service.waitingInvocations(subscriber.getArn()).size());
        assertEquals(List.of("one"), invoked);
        gate.countDown();
        List<String> expected = List.of("invoke one", "invoke one", "dead-letter", "invoke two", "invoke two",
                "dead-letter");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, timeline));
    }

    @Test
    void deleteSubscriber_whileAFifoRetryWaits_wakesItWithoutInvokingOrDeadLettering() {
        assertWaitingRetryEnds("FIFO", () -> service.deleteSubscriber(waitingSubscriber.getArn(), REGION));
    }

    @Test
    void deleteSubscriber_whileAnUnorderedRetryWaits_wakesItWithoutInvokingOrDeadLettering() {
        assertWaitingRetryEnds("UNORDERED", () -> service.deleteSubscriber(waitingSubscriber.getArn(), REGION));
    }

    @Test
    void clear_whileAFifoRetryWaits_wakesItWithoutInvokingOrDeadLettering() {
        assertWaitingRetryEnds("FIFO", service::clear);
    }

    @Test
    void clear_whileAnUnorderedRetryWaits_wakesItWithoutInvokingOrDeadLettering() {
        assertWaitingRetryEnds("UNORDERED", service::clear);
    }

    @Test
    void deleteSubscriber_whileTheFirstAttemptIsInFlight_sendsNoDeadLetter() {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        outcome = attempt -> blockThenFail(entered, release);
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":0}", true, null);
        put(entry("one", null));
        await().atMost(10, TimeUnit.SECONDS).until(() -> entered.getCount() == 0);
        OrderedQueue<EventBridgeV2Delivery.Batch> queue = service.waitingInvocations(subscriber.getArn());

        service.deleteSubscriber(subscriber.getArn(), REGION);
        release.countDown();
        queue.drain(batch -> { });

        assertEquals(List.of("one"), invoked);
        verifyNoInteractions(sqsService);
    }

    @Test
    void deleteSubscriber_whileARetryAttemptIsInFlight_sendsNoDeadLetter() {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        outcome = attempt -> attempt == 1 ? FUNCTION_ERROR : blockThenFail(entered, release);
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":1}", true, null);
        put(entry("one", null));
        await().atMost(10, TimeUnit.SECONDS).until(() -> entered.getCount() == 0);
        OrderedQueue<EventBridgeV2Delivery.Batch> queue = service.waitingInvocations(subscriber.getArn());

        service.deleteSubscriber(subscriber.getArn(), REGION);
        release.countDown();
        queue.drain(batch -> { });

        assertEquals(List.of("one", "one"), invoked);
        verifyNoInteractions(sqsService);
    }

    @Test
    void sleepingPastTheDeadline_deadLettersWithoutAnotherInvoke() {
        outcome = attempt -> FUNCTION_ERROR;
        oversleep = Duration.ofSeconds(400);
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":5}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        assertEquals(1, invoked.size());
        assertRecord(subscriber, FUNCTION, "COMPUTE_EXECUTION_ERROR", COMPUTE_EXECUTION_ERROR_MESSAGE,
                "MaximumEventAgeInSeconds", 0, messages(message(events.get(0), null, null, INGESTED, null)));
    }

    @Test
    void deadLetterQueueInAnotherAccount_isNeverSentTo() {
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":0}", true, null);
        ((ObjectNode) subscriber.getOnFailureConfiguration()).put("Arn", "arn:aws:sqs:us-east-1:111111111111:dead");
        put(entry("one", null));
        await().atMost(10, TimeUnit.SECONDS).until(() -> invoked.size() == 1);

        service.waitingInvocations(subscriber.getArn()).drain(batch -> { });

        verifyNoInteractions(sqsService);
    }

    @Test
    void deadLetterQueueWithASlashedName_isNeverSentTo() {
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":0}", true, null);
        ((ObjectNode) subscriber.getOnFailureConfiguration()).put("Arn",
                "arn:aws:sqs:us-east-1:000000000000:x/111111111111/victim");
        put(entry("one", null));
        await().atMost(10, TimeUnit.SECONDS).until(() -> invoked.size() == 1);

        service.waitingInvocations(subscriber.getArn()).drain(batch -> { });

        verifyNoInteractions(sqsService);
    }

    @Test
    void clear_closesTheQueuePresentAndALaterBatchLandsInANewOpenOne() {
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":0}", false, null);
        put(entry("one", null));
        await().atMost(10, TimeUnit.SECONDS).until(() -> invoked.size() == 1);
        OrderedQueue<EventBridgeV2Delivery.Batch> before = service.waitingInvocations(subscriber.getArn());

        service.clear();

        assertTrue(before.isClosed());
        assertNull(service.waitingInvocations(subscriber.getArn()));
        bus = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        SubscriberV2 later = subscribe("FIFO", "{\"MaxRetryAttempts\":0}", false, null);
        put(entry("two", null));
        await().atMost(10, TimeUnit.SECONDS).until(() -> invoked.size() == 2);
        OrderedQueue<EventBridgeV2Delivery.Batch> after = service.waitingInvocations(later.getArn());
        assertNotNull(after);
        assertFalse(after.isClosed());
    }

    @Test
    void deadLetterQueueInAnotherRegion_isNeverSentTo() {
        outcome = attempt -> FUNCTION_ERROR;
        SubscriberV2 subscriber = subscribe("FIFO", "{\"MaxRetryAttempts\":0}", true, null);
        ((ObjectNode) subscriber.getOnFailureConfiguration()).put("Arn", "arn:aws:sqs:eu-west-1:000000000000:dead");
        put(entry("one", null));
        await().atMost(10, TimeUnit.SECONDS).until(() -> invoked.size() == 1);

        service.waitingInvocations(subscriber.getArn()).drain(batch -> { });

        verifyNoInteractions(sqsService);
    }

    @Test
    void standardDeadLetterQueue_getsTheFirstEventsGroupIdAndNoDeduplicationId() {
        outcome = attempt -> FUNCTION_ERROR;
        subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        put(entry("one", "{\"EventGroupId\":\"group-1\"}"));

        awaitSent(1);
        assertEquals("group-1", sent.get(0).groupId());
        assertNull(sent.get(0).deduplicationId());
    }

    @Test
    void fifoDeadLetterQueue_getsTheFirstEventsGroupIdAndEventId() {
        outcome = attempt -> FUNCTION_ERROR;
        deadLetterName = "dead.fifo";
        SubscriberV2 subscriber = subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", "{\"EventGroupId\":\"group-1\"}"));

        awaitSent(1);
        assertEquals("group-1", sent.get(0).groupId());
        assertEquals(events.get(0).eventId(), sent.get(0).deduplicationId());
        assertRecord(subscriber, FUNCTION, "COMPUTE_EXECUTION_ERROR", COMPUTE_EXECUTION_ERROR_MESSAGE,
                "MaximumRetryAttempts", 0, messages(message(events.get(0), "group-1", null, INGESTED, null)));
    }

    @Test
    void fifoDeadLetterQueue_withoutSystemMetadata_getsTheEventsOwnGeneratedGroupId() {
        outcome = attempt -> FUNCTION_ERROR;
        deadLetterName = "dead.fifo";
        subscribe(null, "{\"MaxRetryAttempts\":0}", true, null);

        List<EventBridgeV2Service.PutEventsResult> events = put(entry("one", null));

        awaitSent(1);
        String groupId = sent.get(0).groupId();
        assertEquals(groupId, UUID.fromString(groupId).toString());
        JsonNode failed = json(sent.get(0).body()).path("failedMessages").path(0);
        assertEquals(groupId, failed.path("eventGroupId").asString());
        assertEquals(groupId, failed.path("deduplicationId").asString());
        assertEquals(events.get(0).eventId(), sent.get(0).deduplicationId());
    }

    @Test
    void failedDeadLetterSend_isRetriedBeforeTheNextFifoBatchRuns() {
        outcome = attempt -> FUNCTION_ERROR;
        failFirstSend = true;
        subscribe("FIFO", "{\"MaxRetryAttempts\":0}", true, null);

        put(entry("one", "{\"EventGroupId\":\"group-1\"}"));
        put(entry("two", "{\"EventGroupId\":\"group-1\"}"));

        List<String> expected = List.of("invoke one", "dead-letter", "invoke two", "dead-letter");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(expected, timeline));
        assertEquals(3, sendAttempts.get());
        assertEquals(List.of(Duration.ofMillis(500)), waits);
    }

    private void assertWaitingRetryEnds(String type, Runnable cancel) {
        outcome = attempt -> FUNCTION_ERROR;
        waitOnScope = true;
        waitingSubscriber = subscribe(type, null, true, null);
        put(entry("one", null));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, sleeping.get()));

        cancel.run();

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(1, cancelledWaits.get()));
        assertEquals(List.of("one"), invoked);
        verifyNoInteractions(sqsService);
    }

    private static InvokeResult blockThenFail(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return FUNCTION_ERROR;
    }

    private Object recordSend(InvocationOnMock call) {
        sendAttempts.incrementAndGet();
        if (failFirstSend) {
            failFirstSend = false;
            throw new AwsException("AWS.SimpleQueueService.NonExistentQueue", "The specified queue does not exist.",
                    400);
        }
        sent.add(new Sent(call.getArgument(0), call.getArgument(1), call.getArgument(5), call.getArgument(3),
                call.getArgument(4)));
        timeline.add("dead-letter");
        JsonNode letter = json(call.getArgument(1));
        trace.add("dead-letter " + letter.path("errorCode").asString() + " " + letter.path("failedMessages").size()
                + " " + letter.path("retryAttempts").asInt());
        return null;
    }

    private void refuse(String functionName) {
        refuse(functionName, null);
    }

    /** Refuses the Invoke request the delivery sends: the function as named, and the Qualifier when one is set. */
    private void refuse(String functionName, String qualifier) {
        ObjectNode request = MAPPER.createObjectNode().put("FunctionName", functionName);
        if (qualifier != null) {
            request.put("Qualifier", qualifier);
        }
        when(role.mayCall(any(), eq("lambda:Invoke"), eq(request))).thenReturn(false);
    }

    private void assertAccessDenied(SubscriberV2 subscriber, String targetArn) {
        EventBridgeV2DeliveryFixture.assertAccessDenied(json(sent.get(0).body()), subscriber, targetArn);
    }

    private void awaitSent(int count) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(count, sent.size()));
    }

    private void assertNotFoundRecord(SubscriberV2 subscriber, String targetArn, String qualifiedArn,
                                      EventBridgeV2Service.PutEventsResult event) {
        JsonNode actual = json(sent.get(0).body());
        String requestId = actual.at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
        String message = "Function not found: " + qualifiedArn + " (Service: Lambda, Status Code: 404, Request ID: "
                + requestId + ") (SDK Attempt Count: 1)";
        assertRecord(subscriber, targetArn, "RESOURCE_NOT_FOUND", message, "MaximumRetryAttempts",
                invoked.size() - 1, messages(message(event, null, null, INGESTED, requestId)));
    }

    private void assertRecord(SubscriberV2 subscriber, String targetArn, String errorCode, String errorMessage,
                              String condition, int retryAttempts, ArrayNode failedMessages) {
        assertRecord(sent.get(0), subscriber, targetArn, errorCode, errorMessage, condition, retryAttempts,
                failedMessages);
    }

    private void assertRecord(Sent message, SubscriberV2 subscriber, String targetArn, String errorCode,
                              String errorMessage, String condition, int retryAttempts, ArrayNode failedMessages) {
        assertEquals("http://floci.test:4566/" + ACCOUNT + "/" + deadLetterName, message.queueUrl());
        JsonNode actual = json(message.body());
        UUID.fromString(actual.path("id").asString());
        ObjectNode expected = MAPPER.createObjectNode();
        expected.put("id", actual.path("id").asString());
        expected.put("version", "1.0");
        expected.put("busArn", bus);
        expected.put("subscriberArn", subscriber.getArn());
        expected.put("targetArn", targetArn);
        expected.put("errorCode", errorCode);
        expected.put("errorMessage", errorMessage);
        expected.put("exhaustedRetryCondition", condition);
        expected.put("retryAttempts", retryAttempts);
        expected.set("failedMessages", failedMessages);
        resolveGeneratedIds(failedMessages, actual.path("failedMessages"));
        assertEquals(expected, actual);
        assertEquals(names(expected), names(actual));
        for (int i = 0; i < failedMessages.size(); i++) {
            assertEquals(names(failedMessages.get(i)), names(actual.path("failedMessages").get(i)));
        }
        assertEquals(expected.toString(), message.body());

        assertEquals(ATTRIBUTE_NAMES, new ArrayList<>(message.attributes().keySet()));
        Map<String, String> values = Map.of("BUS_ARN", bus, "SUBSCRIBER_ARN", subscriber.getArn(),
                "TARGET_ARN", targetArn, "ERROR_CODE", errorCode, "ERROR_MESSAGE", errorMessage,
                "EXHAUSTED_RETRY_CONDITION", condition, "RETRY_ATTEMPTS", String.valueOf(retryAttempts));
        for (String name : ATTRIBUTE_NAMES) {
            assertEquals(values.get(name), message.attributes().get(name).getStringValue(), name);
            assertEquals("String", message.attributes().get(name).getDataType(), name);
        }
    }

    private static void resolveGeneratedIds(ArrayNode expected, JsonNode actual) {
        for (int i = 0; i < expected.size(); i++) {
            ObjectNode message = (ObjectNode) expected.get(i);
            JsonNode actualMessage = actual.path(i);
            String deduplicationId = actualMessage.path("deduplicationId").asString();
            if (GENERATED.equals(message.path("deduplicationId").asString())) {
                assertEquals(deduplicationId, UUID.fromString(deduplicationId).toString());
                assertNotEquals(message.path("eventId").asString(), deduplicationId);
                message.put("deduplicationId", deduplicationId);
            }
            if (GENERATED.equals(message.path("eventGroupId").asString())) {
                message.put("eventGroupId", deduplicationId);
            }
        }
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = node.propertyNames().iterator(); it.hasNext(); ) {
            names.add(it.next());
        }
        return names;
    }

    private static ArrayNode messages(ObjectNode... messages) {
        ArrayNode array = MAPPER.createArrayNode();
        for (ObjectNode message : messages) {
            array.add(message);
        }
        return array;
    }

    private static ObjectNode message(EventBridgeV2Service.PutEventsResult event, String groupId, String deduplicationId,
                                      String timestamp, String targetRequestId) {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("eventId", event.eventId());
        message.put("eventGroupId", groupId == null ? GENERATED : groupId);
        message.put("deduplicationId", deduplicationId == null ? GENERATED : deduplicationId);
        message.put("timestamp", timestamp);
        if (targetRequestId != null) {
            message.put("targetRequestId", targetRequestId);
        }
        return message;
    }

    private SubscriberV2 subscribe(String type, String retryPolicy, boolean deadLetter, String lambdaParameters) {
        return subscribeTo(FUNCTION, type, retryPolicy, deadLetter, lambdaParameters);
    }

    private SubscriberV2 subscribeTo(String targetArn, String type, String retryPolicy, boolean deadLetter,
                                     String lambdaParameters) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", "s" + subscribers.incrementAndGet());
        request.put("EventBusArn", bus);
        if (type != null) {
            request.put("Type", type);
        }
        ObjectNode invoke = request.putObject("InvokeConfiguration");
        invoke.put("TargetArn", targetArn);
        invoke.put("RoleArn", ROLE);
        if (transformer != null) {
            request.set("Transformer", json(transformer));
        }
        if (lambdaParameters != null) {
            invoke.set("LambdaParameters", json(lambdaParameters));
        }
        if (batchConfiguration != null) {
            request.set("BatchConfiguration", json(batchConfiguration));
        }
        if (retryPolicy != null) {
            request.set("RetryPolicy", json(retryPolicy));
        }
        if (deadLetter) {
            request.putObject("OnFailureConfiguration").put("Arn", DEAD_LETTER_QUEUE_PREFIX + deadLetterName);
        }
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

    private static ObjectNode badEntry() {
        ObjectNode entry = entry("bad", null);
        entry.put("Detail", "{\"n\":\"bad\",\"bad\":true}");
        return entry;
    }

    private static ObjectNode entry(String marker, String systemMetadata) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("Source", "a");
        entry.put("DetailType", "t");
        entry.put("Detail", "{\"n\":\"" + marker + "\"}");
        if (systemMetadata != null) {
            entry.set("SystemMetadata", json(systemMetadata));
        }
        return entry;
    }

    private static List<String> markers(byte[] payload) {
        List<String> markers = new ArrayList<>();
        for (JsonNode element : json(new String(payload, StandardCharsets.UTF_8))) {
            markers.add(element.path("detail").path("n").asString());
        }
        return markers;
    }

    private static String badFrom(long millis) {
        return failingWhen("$events.Data.detail.bad and $millis() >= " + millis);
    }

    private static String failing(String marker, long from, long until) {
        return "($events.Data.detail.n = '" + marker + "' and $millis() >= " + from + " and $millis() < " + until + ")";
    }

    private static String failingWhen(String... conditions) {
        return jsonata("{% " + String.join(" or ", conditions) + " ? $error('boom') : $string($events.Data) %}");
    }

    private Sent sentWith(String errorCode) {
        return sent.stream().filter(message -> errorCode.equals(json(message.body()).path("errorCode").asString()))
                .findFirst().orElseThrow();
    }

    private static String marker(byte[] payload) {
        return json(new String(payload, StandardCharsets.UTF_8)).path(0).path("detail").path("n").asString();
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
