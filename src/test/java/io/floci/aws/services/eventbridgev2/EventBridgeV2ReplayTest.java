package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import io.floci.aws.services.eventbridgev2.model.RetainedEventV2;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class EventBridgeV2ReplayTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final Instant START = Instant.parse("2026-12-11T10:00:00.000Z");
    private static final String HORIZON = "{\"PointType\":\"HORIZON\"}";

    private final List<String> live = new CopyOnWriteArrayList<>();
    private final List<String> replay = new CopyOnWriteArrayList<>();
    private final List<String> bounded = new CopyOnWriteArrayList<>();
    private final List<String> deadLetters = new CopyOnWriteArrayList<>();
    private final List<String> subscribed = new CopyOnWriteArrayList<>();
    private final CountDownLatch holding = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    private ManualClock clock;
    private EventBridgeV2Service service;
    private AccountAwareStorageBackend<RetainedEventV2> retained;
    private AccountAwareStorageBackend<SubscriberV2> subscribers;
    private String bus;

    @BeforeEach
    void setUp() {
        SqsService sqsService = mock(SqsService.class);
        clock = new ManualClock(START);
        EventBridgeV2Delivery delivery = new EventBridgeV2Delivery(sqsService, mock(SnsService.class),
                mock(LambdaService.class), EventBridgeV2DeliveryFixture.config(), clock,
                new JsonataEvaluator(MAPPER), EventBridgeV2DeliveryFixture.allowingRole(),
                (duration, scope) -> {
                    clock.advance(duration);
                    return false;
                }, () -> service);
        retained = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        subscribers = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = EventBridgeV2DeliveryFixture.service(delivery, clock, subscribers, retained);
        when(sqsService.sendMessage(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            String queueUrl = call.getArgument(0);
            String body = call.getArgument(1);
            if (queueUrl.endsWith("/failing")) {
                throw new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400);
            } else if (queueUrl.endsWith("/dead")) {
                deadLetters.add(body);
            } else if (queueUrl.endsWith("/live")) {
                live.add(body);
            } else if (queueUrl.endsWith("/bounded")) {
                bounded.add(body);
            } else if (queueUrl.endsWith("/holder")) {
                holding.countDown();
                assertTrue(released.await(10, TimeUnit.SECONDS));
            } else {
                replay.add(body);
            }
            return null;
        });
        bus = createBus("orders");
    }

    @AfterEach
    void clear() {
        service.clear();
    }

    @Test
    void horizon_earlierEvents_replayedInOrderWithTheLiveIdentity() {
        subscribe("live", "");
        put(bus, "one");
        clock.advance(Duration.ofSeconds(1));
        put(bus, "two");
        clock.advance(Duration.ofSeconds(1));

        subscribe("replayer", pit(HORIZON));

        assertEquals(2, live.size());
        assertEquals(2, replay.size());
        for (int i = 0; i < 2; i++) {
            JsonNode liveSystem = body(live, i).path("SystemMetadata");
            JsonNode replaySystem = body(replay, i).path("SystemMetadata");
            assertEquals("LIVE", liveSystem.path("aws:DeliveryType").asString());
            assertEquals("REPLAY", replaySystem.path("aws:DeliveryType").asString());
            for (String member : List.of("aws:EventId", "aws:SequenceNumber", "aws:IngestionTime", "EventGroupId",
                    "DeduplicationId", "aws:Source", "ContentType")) {
                assertEquals(liveSystem.path(member).asString(), replaySystem.path(member).asString(), member);
            }
            assertEquals(body(live, i).path("Data"), body(replay, i).path("Data"));
        }
        assertEquals("one", body(replay, 0).path("Data").path("detail").path("n").asString());
        assertEquals("two", body(replay, 1).path("Data").path("detail").path("n").asString());
        assertEquals(List.of("EventGroupId", "DeduplicationId", "ContentType", "aws:IngestionTime", "aws:Source",
                "aws:DetailType", "aws:EventId", "aws:SequenceNumber", "aws:DeliveryType"),
                body(replay, 0).path("SystemMetadata").propertyNames().stream().toList());

        put(bus, "three");

        assertEquals(3, replay.size());
        assertEquals("LIVE", body(replay, 2).path("SystemMetadata").path("aws:DeliveryType").asString());
        assertEquals("three", body(replay, 2).path("Data").path("detail").path("n").asString());
    }

    @Test
    void horizon_putEventsOfOneCallShareABlockAndStayInSequenceOrder() {
        put(bus, "one", "two", "three");
        put(bus, "four");

        subscribe("replayer", pit(HORIZON));

        assertEquals(4, replay.size());
        List<String> sequences = replay.stream()
                .map(body -> json(body).path("SystemMetadata").path("aws:SequenceNumber").asString()).toList();
        assertEquals(sequences.stream().sorted().toList(), sequences);
        assertEquals("four", body(replay, 3).path("Data").path("detail").path("n").asString());
    }

    @Test
    void horizon_putRawEventsEvent_replayed() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", bus);
        request.putArray("Entries").add(RawEntries.of("{\"n\":1.50}".getBytes(StandardCharsets.UTF_8),
                "application/json"));
        service.putRawEvents(request, REGION, RawEntries.OPEN_FORMAT);

        subscribe("replayer", pit(HORIZON));

        assertEquals(1, replay.size());
        JsonNode system = body(replay, 0).path("SystemMetadata");
        assertEquals("REPLAY", system.path("aws:DeliveryType").asString());
        assertEquals("application/json", system.path("ContentType").asString());
    }

    @Test
    void horizon_filterConfiguration_appliesToTheReplay() {
        put(bus, "one");
        ObjectNode other = entry("two");
        other.put("Source", "other");
        putEntries(bus, other);

        subscribe("replayer", pit(HORIZON) + ",\"FilterConfiguration\":{\"Filters\":[{\"Scope\":\"DATA\","
                + "\"Pattern\":\"{\\\"source\\\":[\\\"other\\\"]}\"}]}");

        assertEquals(1, replay.size());
        assertEquals("two", body(replay, 0).path("Data").path("detail").path("n").asString());
    }

    @Test
    void timestamp_startInclusiveAndEndExclusive() {
        clock.advance(Duration.ofSeconds(10));
        put(bus, "one");
        clock.advance(Duration.ofSeconds(10));
        put(bus, "two");
        Instant second = clock.instant();
        clock.advance(Duration.ofSeconds(10));
        put(bus, "three");
        Instant third = clock.instant();
        clock.advance(Duration.ofMinutes(10));

        subscribe("bounded", pit(timestamp(second, third)));

        assertEquals(1, bounded.size());
        assertEquals("two", body(bounded, 0).path("Data").path("detail").path("n").asString());

        put(bus, "four");

        assertEquals(1, bounded.size());
    }

    @Test
    void timestamp_openEnded_skipsEarlierEventsAndThenGetsLiveOnes() {
        clock.advance(Duration.ofSeconds(10));
        put(bus, "one");
        clock.advance(Duration.ofSeconds(10));
        put(bus, "two");
        Instant second = clock.instant();
        clock.advance(Duration.ofSeconds(10));
        put(bus, "three");
        clock.advance(Duration.ofMinutes(10));

        subscribe("replayer", pit(timestamp(second, null)));

        assertEquals(2, replay.size());
        assertEquals("two", body(replay, 0).path("Data").path("detail").path("n").asString());
        assertEquals("three", body(replay, 1).path("Data").path("detail").path("n").asString());

        put(bus, "four");

        assertEquals(3, replay.size());
        assertEquals("LIVE", body(replay, 2).path("SystemMetadata").path("aws:DeliveryType").asString());
    }

    @Test
    void timestamp_boundedSubscriber_staysRunningAndTakesNoLiveEvents() {
        put(bus, "one");
        clock.advance(Duration.ofMinutes(10));

        String arn = subscribe("bounded", pit(timestamp(START, clock.instant()))).getArn();
        put(bus, "two");

        assertEquals(1, bounded.size());
        assertEquals("RUNNING", service.findSubscriber(arn, REGION).orElseThrow().getState());
    }

    @Test
    void expiredEvents_notReplayedAndTheWindowStartMoves() {
        put(bus, "one");
        assertEquals(1, retained.scan(key -> true).size());
        clock.advance(Duration.ofHours(25));

        EventBusV2 described = service.describeEventBus(json("{\"EventBusArn\":\"" + bus + "\"}"), REGION);
        assertEquals(clock.instant().minus(Duration.ofDays(1)), service.retentionWindowStart(described));
        subscribe("replayer", pit(HORIZON));
        assertEquals(0, replay.size());
        assertEquals(0, retained.scan(key -> true).size());

        put(bus, "two");

        assertEquals(1, retained.scan(key -> true).size());
        assertEquals("two", body(replay, 0).path("Data").path("detail").path("n").asString());
        assertEquals("LIVE", body(replay, 0).path("SystemMetadata").path("aws:DeliveryType").asString());
    }

    @Test
    void longerRetention_keepsEventsPastADay() {
        String longBus = service.createEventBus(json("{\"Name\":\"long\",\"StorageConfiguration\":"
                + "{\"RetentionPeriodInDays\":3}}"), REGION).getArn();
        put(longBus, "one");
        clock.advance(Duration.ofHours(25));
        put(longBus, "two");

        subscribe("replayer", longBus, pit(HORIZON));

        assertEquals(2, replay.size());
    }

    @Test
    void deletingABus_dropsItsRetainedEvents() {
        String temp = createBus("temp");
        put(temp, "one");
        assertEquals(1, retained.scan(key -> key.startsWith(temp)).size());

        service.deleteEventBus(json("{\"EventBusArn\":\"" + temp + "\"}"), REGION);

        assertEquals(0, retained.scan(key -> key.startsWith(temp)).size());
        String again = createBus("temp");
        subscribe("replayer", again, pit(HORIZON));
        assertEquals(0, replay.size());
    }

    @Test
    void pointType_missing_refusedBeforeTheBusLookup() {
        String message = "1 validation error detected: Value null at 'pointInTimeConfiguration.pointType' failed to "
                + "satisfy constraint: Member must not be null";
        String missingBus = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":event-bus/missing";
        assertRefused(message, pit("{}"));
        assertRefused(message, pit("{\"EndPoint\":" + seconds(START) + "}"));
        assertRefused(message, ",\"PointInTimeConfiguration\":{}");
        assertRefused(message, ",\"StartingPosition\":\"LATEST\",\"PointInTimeConfiguration\":{}");
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createSubscriber(json(request("s", missingBus, pit("{}"))), REGION));
        assertEquals("InvalidInputException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void pointType_unknown_refusedBeforeTheBusLookup() {
        String message = "1 validation error detected: Value 'FOO' at 'pointInTimeConfiguration.pointType' failed to "
                + "satisfy constraint: Member must satisfy enum value set: [TIMESTAMP, HORIZON]";
        String missingBus = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":event-bus/missing";
        assertRefused(message, pit("{\"PointType\":\"FOO\"}"));
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createSubscriber(json(request("s", missingBus, pit("{\"PointType\":\"FOO\"}"))),
                        REGION));
        assertEquals("InvalidInputException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void stoppedSubscriber_getsNoReplay() {
        put(bus, "one");

        subscribe("replayer", pit(HORIZON) + ",\"State\":\"STOPPED\"");

        assertEquals(0, replay.size());
    }

    @Test
    void horizon_replaysAnEventIngestedInTheMillisecondOfTheBusCreation() {
        clock.advance(Duration.ofNanos(500_000));
        String late = createBus("late");
        put(late, "one");

        subscribe("replayer", late, pit(HORIZON));

        assertEquals(1, replay.size());
        assertEquals("one", body(replay, 0).path("Data").path("detail").path("n").asString());
    }

    @Test
    void latestSubscriberStoredWithAnEndPoint_stillGetsLiveEvents() {
        SubscriberV2 stored = subscribe("live", "");
        stored.setPointInTimeConfiguration(json("{\"PointType\":\"HORIZON\",\"EndPoint\":" + seconds(START) + "}"));
        service.restoreSubscriber(stored, REGION);

        put(bus, "one");

        assertEquals(1, live.size());
    }

    @Test
    void retentionRaisedAfterExpiry_doesNotBringExpiredEventsBack() {
        put(bus, "one");
        clock.advance(Duration.ofHours(25));

        service.updateEventBus(json("{\"EventBusArn\":\"" + bus + "\",\"StorageConfiguration\":"
                + "{\"RetentionPeriodInDays\":3}}"), REGION);
        assertEquals(0, retained.scan(key -> true).size());
        subscribe("replayer", pit(HORIZON));

        assertEquals(0, replay.size());
    }

    @Test
    void fifoSubscriber_getsTheReplayBeforeAnEventPublishedRightAfterTheCreate() {
        put(bus, "one");

        createSubscriber("replayer", bus, pit(HORIZON) + ",\"Type\":\"FIFO\"");
        put(bus, "two");
        settle();

        assertEquals(2, replay.size());
        assertEquals("REPLAY", body(replay, 0).path("SystemMetadata").path("aws:DeliveryType").asString());
        assertEquals("one", body(replay, 0).path("Data").path("detail").path("n").asString());
        assertEquals("LIVE", body(replay, 1).path("SystemMetadata").path("aws:DeliveryType").asString());
        assertEquals("two", body(replay, 1).path("Data").path("detail").path("n").asString());
    }

    @Test
    void replayedEvent_countsItsMaxEventAgeFromTheReplay() {
        put(bus, "one");
        clock.advance(Duration.ofSeconds(92));

        createSubscriber("failing", bus, pit(HORIZON)
                + ",\"RetryPolicy\":{\"MaxRetryAttempts\":185,\"MaxEventAgeInSeconds\":60},"
                + "\"OnFailureConfiguration\":{\"Arn\":\"arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":dead\"}");

        await().atMost(10, TimeUnit.SECONDS).until(() -> !deadLetters.isEmpty());
        JsonNode record = json(deadLetters.getFirst());
        assertEquals("MaximumEventAgeInSeconds", record.path("exhaustedRetryCondition").asString());
        assertTrue(record.path("retryAttempts").asInt() > 0, record.toString());
    }

    @Test
    void clientTokenRetry_doesNotReplayAgain() {
        put(bus, "one");
        String extra = pit(HORIZON) + ",\"ClientToken\":\"token-1\"";

        subscribe("replayer", extra);
        subscribe("replayer", extra);

        assertEquals(1, replay.size());
    }

    @Test
    void pointInTime_withoutConfiguration_refused() {
        assertRefused("PointInTimeConfiguration is required when StartingPosition is POINT_IN_TIME",
                ",\"StartingPosition\":\"POINT_IN_TIME\"");
    }

    @Test
    void pointInTime_latestWithConfiguration_refused() {
        assertRefused("PointInTimeConfiguration must not be provided when StartingPosition is LATEST",
                ",\"StartingPosition\":\"LATEST\",\"PointInTimeConfiguration\":" + HORIZON);
    }

    @Test
    void pointInTime_absentPositionWithConfiguration_refused() {
        assertRefused("PointInTimeConfiguration must not be provided when StartingPosition is absent",
                ",\"PointInTimeConfiguration\":" + HORIZON);
    }

    @Test
    void pointInTime_timestampWithoutStartingPoint_refused() {
        String message = "PointInTimeConfiguration.StartingPoint is required and must be > 0 when PointType is "
                + "TIMESTAMP";
        assertRefused(message, pit("{\"PointType\":\"TIMESTAMP\"}"));
        assertRefused(message, pit("{\"PointType\":\"TIMESTAMP\",\"StartingPoint\":0}"));
    }

    @Test
    void pointInTime_horizonWithStartingPoint_refused() {
        assertRefused("PointInTimeConfiguration.StartingPoint must not be provided when PointType is HORIZON",
                pit("{\"PointType\":\"HORIZON\",\"StartingPoint\":" + seconds(START) + "}"));
    }

    @Test
    void pointInTime_startingPointInTheFuture_refused() {
        clock.advance(Duration.ofHours(1));
        assertRefused("PointInTimeConfiguration.StartingPoint must not be in the future",
                pit(timestamp(clock.instant().plusSeconds(1), null)));
    }

    @Test
    void pointInTime_openEndedStartingPointUnderFiveMinutesOld_refused() {
        clock.advance(Duration.ofHours(1));
        assertRefused("PointInTimeConfiguration.StartingPoint must be at least 5 minutes in the past",
                pit(timestamp(clock.instant().minus(Duration.ofMinutes(4)), null)));
    }

    @Test
    void pointInTime_startingPointBeforeTheWindow_refusedWithItsOwnSpelling() {
        clock.advance(Duration.ofHours(1));
        assertRefused("PointInTimeConfiguration.StartingPoint (2026-12-11T09:59:50Z) falls outside the bus's "
                + "retention window", pit(timestamp(START.minusSeconds(10), clock.instant())));
        assertRefused("PointInTimeConfiguration.StartingPoint (2026-12-11T09:59:49.662Z) falls outside the bus's "
                + "retention window", pit(timestamp(START.minusMillis(10338), clock.instant())));
    }

    @Test
    void pointInTime_endPointInTheFuture_refused() {
        clock.advance(Duration.ofHours(1));
        assertRefused("PointInTimeConfiguration.EndPoint must not be in the future",
                pit("{\"PointType\":\"HORIZON\",\"EndPoint\":" + seconds(clock.instant().plusSeconds(1)) + "}"));
    }

    @Test
    void pointInTime_endPointBeforeTheWindow_refused() {
        clock.advance(Duration.ofHours(1));
        assertRefused("PointInTimeConfiguration.EndPoint (2026-12-11T09:59:50Z) falls outside the bus's retention "
                + "window", pit("{\"PointType\":\"HORIZON\",\"EndPoint\":" + seconds(START.minusSeconds(10)) + "}"));
    }

    @Test
    void pointInTime_endPointNotAfterStartingPoint_refused() {
        clock.advance(Duration.ofHours(1));
        Instant point = START.plus(Duration.ofMinutes(10));
        assertRefused("PointInTimeConfiguration.EndPoint must be greater than StartingPoint",
                pit(timestamp(point, point)));
    }

    @Test
    void pointInTime_horizonWithAnEndPoint_accepted() {
        clock.advance(Duration.ofHours(1));
        service.createSubscriber(json(request("s", bus, pit("{\"PointType\":\"HORIZON\",\"EndPoint\":"
                + seconds(clock.instant()) + "}"))), REGION);
    }

    @Test
    void pointInTime_badBatchSizeComesBeforeAFutureStartingPoint() {
        clock.advance(Duration.ofHours(1));
        String extra = pit(timestamp(clock.instant().plusSeconds(60), null))
                + ",\"BatchConfiguration\":{\"MaxBatchSize\":11}";
        assertRefused("BatchConfiguration.MaxBatchSize must be between 1 and 10 for this target", extra);
    }

    @Test
    void pointInTime_latestWithAFutureStartingPoint_givesTheLatestMessage() {
        clock.advance(Duration.ofHours(1));
        assertRefused("PointInTimeConfiguration must not be provided when StartingPosition is LATEST",
                ",\"StartingPosition\":\"LATEST\",\"PointInTimeConfiguration\":"
                        + timestamp(clock.instant().plusSeconds(60), null));
    }

    @Test
    void pointInTime_oneMinuteOldStartingPointBeforeTheWindow_givesTheFiveMinuteMessage() {
        assertRefused("PointInTimeConfiguration.StartingPoint must be at least 5 minutes in the past",
                pit(timestamp(clock.instant().minus(Duration.ofMinutes(1)), null)));
    }

    @Test
    void pointInTime_endPointBeforeTheWindowAndTheStartingPoint_givesTheEndPointWindowMessage() {
        clock.advance(Duration.ofHours(1));
        Instant end = START.minusSeconds(10);
        assertRefused("PointInTimeConfiguration.EndPoint (2026-12-11T09:59:50Z) falls outside the bus's retention "
                + "window", pit(timestamp(START.plus(Duration.ofMinutes(10)), end)));
    }

    @Test
    void pointInTime_windowIsComparedInWholeSeconds() {
        clock.advance(Duration.ofMillis(500));
        String late = createBus("late");
        Instant now = clock.instant();

        service.createSubscriber(json(request("accepted", late, pit(timestamp(now.minusMillis(1), now)))), REGION);

        AwsException refused = assertThrows(AwsException.class, () -> service.createSubscriber(
                json(request("refused", late, pit(timestamp(now.minusSeconds(1), now)))), REGION));
        assertEquals("InvalidInputException", refused.getErrorCode());
        assertEquals("PointInTimeConfiguration.StartingPoint (2026-12-11T09:59:59.500Z) falls outside the bus's "
                + "retention window", refused.getMessage());
    }

    @Test
    void resume_defaultPosition_deliversTheEventsPublishedWhileStoppedAsLive() {
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        put(bus, "one", "two");
        assertEquals(0, live.size());

        resume(arn, "");
        put(bus, "three");
        settle();

        assertEquals(3, live.size());
        for (int i = 0; i < 3; i++) {
            assertEquals("LIVE", body(live, i).path("SystemMetadata").path("aws:DeliveryType").asString());
        }
        assertEquals("one", body(live, 0).path("Data").path("detail").path("n").asString());
        assertEquals("two", body(live, 1).path("Data").path("detail").path("n").asString());
        assertEquals("three", body(live, 2).path("Data").path("detail").path("n").asString());
        assertEquals("RUNNING", service.findSubscriber(arn, REGION).orElseThrow().getState());
    }

    @Test
    void resume_lastProcessed_deliversTheEventsPublishedWhileStopped() {
        String arn = subscribe("live", "").getArn();
        update(arn, ",\"State\":\"STOPPED\"");
        put(bus, "one");

        resume(arn, ",\"ResumePosition\":\"LAST_PROCESSED\"");

        assertEquals(1, live.size());
        assertEquals("one", body(live, 0).path("Data").path("detail").path("n").asString());
    }

    @Test
    void resume_latest_skipsTheEventsPublishedWhileStopped() {
        String arn = subscribe("live", "").getArn();
        update(arn, ",\"State\":\"STOPPED\"");
        put(bus, "one");

        resume(arn, ",\"ResumePosition\":\"LATEST\"");
        assertEquals(0, live.size());
        put(bus, "two");
        settle();

        assertEquals(1, live.size());
        assertEquals("two", body(live, 0).path("Data").path("detail").path("n").asString());
        assertEquals("LIVE", body(live, 0).path("SystemMetadata").path("aws:DeliveryType").asString());
    }

    @Test
    void resume_lastProcessed_appliesTheFilterAsItIsAtResumeTime() {
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        put(bus, "one");
        ObjectNode other = entry("two");
        other.put("Source", "other");
        putEntries(bus, other);
        update(arn, ",\"FilterConfiguration\":{\"Filters\":[{\"Scope\":\"DATA\","
                + "\"Pattern\":\"{\\\"source\\\":[\\\"other\\\"]}\"}]}");
        assertEquals("STOPPED", service.findSubscriber(arn, REGION).orElseThrow().getState());

        resume(arn, "");

        assertEquals(1, live.size());
        assertEquals("two", body(live, 0).path("Data").path("detail").path("n").asString());
    }

    @Test
    void resume_latestStartSubscriberCreatedStopped_getsOnlyTheEventsSinceItsCreate() {
        put(bus, "before");
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        put(bus, "after");

        resume(arn, "");

        assertEquals(1, live.size());
        assertEquals("after", body(live, 0).path("Data").path("detail").path("n").asString());
        assertEquals("LIVE", body(live, 0).path("SystemMetadata").path("aws:DeliveryType").asString());
    }

    @Test
    void resume_pointInTimeCreatedStopped_replaysNothingUntilResumed() {
        put(bus, "one");
        String arn = subscribe("replayer", pit(HORIZON) + ",\"State\":\"STOPPED\"").getArn();
        put(bus, "two");
        assertEquals(0, replay.size());

        resume(arn, "");

        assertEquals(2, replay.size());
        assertEquals("REPLAY", body(replay, 0).path("SystemMetadata").path("aws:DeliveryType").asString());
        assertEquals("one", body(replay, 0).path("Data").path("detail").path("n").asString());
        assertEquals("LIVE", body(replay, 1).path("SystemMetadata").path("aws:DeliveryType").asString());
        assertEquals("two", body(replay, 1).path("Data").path("detail").path("n").asString());
    }

    @Test
    void resume_boundedPointInTime_replaysItsRangeAndTakesNoLiveBacklog() {
        put(bus, "one");
        clock.advance(Duration.ofMinutes(10));
        String arn = subscribe("bounded", pit(timestamp(START, clock.instant())) + ",\"State\":\"STOPPED\"")
                .getArn();
        put(bus, "two");

        resume(arn, "");
        put(bus, "three");
        settle();

        assertEquals(1, bounded.size());
        assertEquals("REPLAY", body(bounded, 0).path("SystemMetadata").path("aws:DeliveryType").asString());
        assertEquals("one", body(bounded, 0).path("Data").path("detail").path("n").asString());
    }

    @Test
    void resume_eventsOlderThanTheRetentionPeriod_notDelivered() {
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        put(bus, "one");
        clock.advance(Duration.ofHours(25));
        put(bus, "two");

        resume(arn, "");

        assertEquals(1, live.size());
        assertEquals("two", body(live, 0).path("Data").path("detail").path("n").asString());
    }

    @Test
    void resume_fifoSubscriber_getsTheBacklogBeforeAnEventPublishedRightAfterTheResume() {
        String arn = createSubscriber("live", bus, ",\"Type\":\"FIFO\",\"State\":\"STOPPED\"").getArn();
        put(bus, "one");

        update(arn, ",\"State\":\"RUNNING\"");
        put(bus, "two");
        settle();

        assertEquals(2, live.size());
        assertEquals("one", body(live, 0).path("Data").path("detail").path("n").asString());
        assertEquals("two", body(live, 1).path("Data").path("detail").path("n").asString());
    }

    @Test
    void resume_fifoSubscriber_getsTheBacklogAfterAnEventStillQueuedFromBeforeTheStop() throws Exception {
        subscribe("holder", "");
        Thread held = Thread.ofVirtual().start(() -> put(bus, "zero"));
        assertTrue(holding.await(10, TimeUnit.SECONDS));
        String arn = subscribe("live", ",\"Type\":\"FIFO\"").getArn();
        Thread queued = Thread.ofVirtual().start(() -> put(bus, "one"));
        await().atMost(10, TimeUnit.SECONDS).until(() -> retained.scan(key -> true).size() == 2);
        update(arn, ",\"State\":\"STOPPED\"");
        Thread backlog = Thread.ofVirtual().start(() -> put(bus, "two"));
        await().atMost(10, TimeUnit.SECONDS).until(() -> retained.scan(key -> true).size() == 3);

        Thread resumed = Thread.ofVirtual().start(() -> update(arn, ",\"State\":\"RUNNING\""));
        await().atMost(10, TimeUnit.SECONDS)
                .until(() -> resumed.getState() == Thread.State.WAITING || !live.isEmpty());
        released.countDown();
        for (Thread thread : List.of(held, queued, backlog, resumed)) {
            assertTrue(thread.join(Duration.ofSeconds(10)));
        }
        settle();

        assertEquals(List.of("one", "two"), markers(live));
    }

    @Test
    void resume_subscriberDeletedWhileItsBacklogWaitsOnTheBus_sendsNothing() throws Exception {
        subscribe("holder", "");
        Thread held = Thread.ofVirtual().start(() -> put(bus, "zero"));
        assertTrue(holding.await(10, TimeUnit.SECONDS));
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        Thread published = Thread.ofVirtual().start(() -> put(bus, "one"));
        await().atMost(10, TimeUnit.SECONDS).until(() -> retained.scan(key -> true).size() == 2);
        Thread resumed = Thread.ofVirtual().start(() -> update(arn, ",\"State\":\"RUNNING\""));
        await().atMost(10, TimeUnit.SECONDS)
                .until(() -> resumed.getState() == Thread.State.WAITING || !resumed.isAlive());

        service.deleteSubscriber(arn, REGION);
        released.countDown();
        for (Thread thread : List.of(held, published, resumed)) {
            assertTrue(thread.join(Duration.ofSeconds(10)));
        }
        settle();

        assertEquals(List.of(), live);
    }

    @Test
    void resume_backlogNotRead_leavesTheSubscriberStoppedAndALaterResumeDeliversIt() {
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        put(bus, "one");
        doThrow(new IllegalStateException("store unavailable")).when(retained).get(any());

        assertThrows(IllegalStateException.class, () -> update(arn, ",\"State\":\"RUNNING\""));
        doCallRealMethod().when(retained).get(any());
        assertEquals("STOPPED", service.findSubscriber(arn, REGION).orElseThrow().getState());

        resume(arn, "");
        assertEquals(List.of("one"), markers(live));
    }

    @Test
    void resume_notStored_queuesNothingAndALaterResumeDeliversTheBacklogOnce() {
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        put(bus, "one");
        doThrow(new IllegalStateException("store unavailable")).when(subscribers).put(any(), any());

        assertThrows(IllegalStateException.class, () -> update(arn, ",\"State\":\"RUNNING\""));
        doCallRealMethod().when(subscribers).put(any(), any());
        put(bus, "two");
        settle();
        assertEquals(List.of(), live);

        resume(arn, "");
        assertEquals(List.of("one", "two"), markers(live));
    }

    @Test
    void resumedEvent_countsItsMaxEventAgeFromTheResume() {
        String arn = createSubscriber("failing", bus, ",\"State\":\"STOPPED\",\"RetryPolicy\":"
                + "{\"MaxRetryAttempts\":185,\"MaxEventAgeInSeconds\":60},"
                + "\"OnFailureConfiguration\":{\"Arn\":\"arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":dead\"}").getArn();
        put(bus, "one");
        clock.advance(Duration.ofSeconds(91));

        update(arn, ",\"State\":\"RUNNING\"");

        await().atMost(10, TimeUnit.SECONDS).until(() -> !deadLetters.isEmpty());
        JsonNode record = json(deadLetters.getFirst());
        assertEquals("MaximumEventAgeInSeconds", record.path("exhaustedRetryCondition").asString());
        assertEquals(4, record.path("retryAttempts").asInt(), record.toString());
    }

    @Test
    void replaceSubscriberSettings_stoppedToRunning_resumesWithLastProcessed() {
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        put(bus, "one");

        replace(arn, ",\"State\":\"RUNNING\"");

        assertEquals(1, live.size());
        assertEquals("LIVE", body(live, 0).path("SystemMetadata").path("aws:DeliveryType").asString());
    }

    @Test
    void replaceSubscriberSettings_stoppedToRunningWithLatest_skipsTheStoppedPeriod() {
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        put(bus, "one");

        replace(arn, ",\"ResumePosition\":\"LATEST\"");
        put(bus, "two");
        settle();

        assertEquals(List.of("two"), markers(live));
    }

    @Test
    void replaceSubscriberSettings_resumePositionOutsideAStoppedToRunningUpdate_ignored() {
        String arn = subscribe("live", "").getArn();

        replace(arn, ",\"State\":\"STOPPED\",\"ResumePosition\":\"LATEST\"");
        put(bus, "one");
        replace(arn, ",\"State\":\"STOPPED\",\"ResumePosition\":\"LAST_PROCESSED\"");
        replace(arn, ",\"ResumePosition\":\"LAST_PROCESSED\"");
        replace(arn, ",\"ResumePosition\":\"LATEST\"");

        assertEquals("RUNNING", service.findSubscriber(arn, REGION).orElseThrow().getState());
        assertEquals(List.of("one"), markers(live));
    }

    @Test
    void resumePosition_outsideAStoppedToRunningUpdate_refusedAndNothingChanges() {
        String message = "ResumePosition may only be provided on an UpdateSubscriber call that transitions State from "
                + "STOPPED to RUNNING";
        String running = subscribe("live", "").getArn();
        assertUpdateRefused(message, running, ",\"ResumePosition\":\"LAST_PROCESSED\"");
        assertUpdateRefused(message, running, ",\"State\":\"RUNNING\",\"ResumePosition\":\"LATEST\"");
        assertUpdateRefused(message, running, ",\"State\":\"STOPPED\",\"ResumePosition\":\"LATEST\"");
        assertEquals("RUNNING", service.findSubscriber(running, REGION).orElseThrow().getState());

        String stopped = subscribe("replayer", ",\"State\":\"STOPPED\"").getArn();
        assertUpdateRefused(message, stopped, ",\"ResumePosition\":\"LAST_PROCESSED\"");
        assertUpdateRefused(message, stopped, ",\"State\":\"STOPPED\",\"ResumePosition\":\"LATEST\"");
        assertEquals("STOPPED", service.findSubscriber(stopped, REGION).orElseThrow().getState());
    }

    @Test
    void resumePosition_latestOnAPointInTimeSubscriberNeverResumed_refusedWithoutAnEndPoint() {
        String arn = subscribe("replayer", pit(HORIZON) + ",\"State\":\"STOPPED\"").getArn();

        assertUpdateRefused("ResumePosition LATEST is not allowed while the subscriber is still catching up to the "
                + "latest events. Use LAST_PROCESSED to resume delivery, or use LATEST once the subscriber has caught "
                + "up.", arn, ",\"State\":\"RUNNING\",\"ResumePosition\":\"LATEST\"");
        assertEquals("STOPPED", service.findSubscriber(arn, REGION).orElseThrow().getState());
    }

    @Test
    void resumePosition_latestOnABoundedPointInTimeSubscriberNeverResumed_refusedWithTheShortMessage() {
        clock.advance(Duration.ofMinutes(10));
        String arn = subscribe("bounded", pit(timestamp(START, clock.instant())) + ",\"State\":\"STOPPED\"")
                .getArn();

        assertUpdateRefused("ResumePosition LATEST is not allowed while the subscriber is still catching up to the "
                + "latest events. Use LAST_PROCESSED to resume delivery.", arn,
                ",\"State\":\"RUNNING\",\"ResumePosition\":\"LATEST\"");
        assertEquals("STOPPED", service.findSubscriber(arn, REGION).orElseThrow().getState());
    }

    @Test
    void resumePosition_latestAfterThePointInTimeSubscriberWasResumedOnce_accepted() {
        String arn = subscribe("replayer", pit(HORIZON) + ",\"State\":\"STOPPED\"").getArn();
        resume(arn, ",\"ResumePosition\":\"LAST_PROCESSED\"");
        update(arn, ",\"State\":\"STOPPED\"");

        resume(arn, ",\"ResumePosition\":\"LATEST\"");

        assertEquals("RUNNING", service.findSubscriber(arn, REGION).orElseThrow().getState());
    }

    @Test
    void resumePosition_unknownValue_refusedBeforeTheSubscriberLookup() {
        String message = "1 validation error detected: Value 'FOO' at 'resumePosition' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [LAST_PROCESSED, LATEST]";
        String arn = subscribe("live", ",\"State\":\"STOPPED\"").getArn();
        assertUpdateRefused(message, arn, ",\"State\":\"RUNNING\",\"ResumePosition\":\"FOO\"");
        assertEquals("STOPPED", service.findSubscriber(arn, REGION).orElseThrow().getState());

        String missing = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":subscriber/orders/missing";
        assertUpdateRefused(message, missing, ",\"ResumePosition\":\"FOO\"");
    }

    @Test
    void resumePosition_otherSettingChecksComeFirst() {
        String arn = subscribe("live", "").getArn();

        assertUpdateRefused("BatchConfiguration.MaxBatchSize must be between 1 and 10 for this target", arn,
                ",\"ResumePosition\":\"LATEST\",\"BatchConfiguration\":{\"MaxBatchSize\":11}");
        assertUpdateRefused("Filter pattern is not valid JSON.", arn, ",\"ResumePosition\":\"LATEST\","
                + "\"FilterConfiguration\":{\"Filters\":[{\"Scope\":\"DATA\",\"Pattern\":\"not json\"}]}");
    }

    private void assertUpdateRefused(String message, String arn, String extra) {
        AwsException refused = assertThrows(AwsException.class, () -> update(arn, extra));
        assertEquals("InvalidInputException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private void update(String arn, String extra) {
        service.updateSubscriber(json("{\"SubscriberArn\":\"" + arn + "\"" + extra + "}"), REGION);
    }

    private void replace(String arn, String extra) {
        service.replaceSubscriberSettings(arn, json("{\"InvokeConfiguration\":{\"TargetArn\":\"arn:aws:sqs:" + REGION
                + ":" + ACCOUNT + ":live\",\"RoleArn\":\"" + ROLE + "\"},\"Transformer\":"
                + "{\"Type\":\"WITH_METADATA\"}" + extra + "}"), REGION);
        settle();
    }

    private void resume(String arn, String extra) {
        update(arn, ",\"State\":\"RUNNING\"" + extra);
        settle();
    }

    private void assertRefused(String message, String extra) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createSubscriber(json(request("s", bus, extra)), REGION));
        assertEquals("InvalidInputException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private String createBus(String name) {
        return service.createEventBus(json("{\"Name\":\"" + name + "\"}"), REGION).getArn();
    }

    private SubscriberV2 subscribe(String queue, String extra) {
        return subscribe(queue, bus, extra);
    }

    private SubscriberV2 subscribe(String queue, String eventBus, String extra) {
        SubscriberV2 created = createSubscriber(queue, eventBus, extra);
        settle();
        return created;
    }

    private SubscriberV2 createSubscriber(String queue, String eventBus, String extra) {
        String target = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queue;
        SubscriberV2 created = service.createSubscriber(json("{\"Name\":\"" + queue + "\",\"EventBusArn\":\""
                + eventBus + "\",\"InvokeConfiguration\":{\"TargetArn\":\"" + target + "\",\"RoleArn\":\""
                + ROLE + "\"},\"Transformer\":{\"Type\":\"WITH_METADATA\"}" + extra
                + "}"), REGION);
        subscribed.add(created.getArn());
        return created;
    }

    private void settle() {
        await().atMost(10, TimeUnit.SECONDS).until(() -> subscribed.stream().allMatch(arn -> {
            OrderedQueue<?> queue = service.waitingInvocations(arn);
            return queue == null || !queue.isBusy();
        }));
    }

    private static String request(String name, String eventBus, String extra) {
        return "{\"Name\":\"" + name + "\",\"EventBusArn\":\"" + eventBus + "\",\"InvokeConfiguration\":"
                + "{\"TargetArn\":\"arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":q\",\"RoleArn\":\"" + ROLE + "\"}"
                + extra + "}";
    }

    private static String pit(String configuration) {
        return ",\"StartingPosition\":\"POINT_IN_TIME\",\"PointInTimeConfiguration\":" + configuration;
    }

    private static String timestamp(Instant start, Instant end) {
        return "{\"PointType\":\"TIMESTAMP\",\"StartingPoint\":" + seconds(start)
                + (end == null ? "" : ",\"EndPoint\":" + seconds(end)) + "}";
    }

    private static String seconds(Instant instant) {
        return BigDecimal.valueOf(instant.toEpochMilli()).movePointLeft(3).toPlainString();
    }

    private void put(String eventBus, String... markers) {
        ObjectNode[] entries = new ObjectNode[markers.length];
        for (int i = 0; i < markers.length; i++) {
            entries[i] = entry(markers[i]);
        }
        putEntries(eventBus, entries);
    }

    private void putEntries(String eventBus, ObjectNode... entries) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("EventBusArn", eventBus);
        ArrayNode array = request.putArray("Entries");
        for (ObjectNode entry : entries) {
            array.add(entry);
        }
        service.putEvents(request, REGION);
    }

    private static ObjectNode entry(String marker) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("Source", "src");
        entry.put("DetailType", "dt");
        entry.put("Detail", "{\"n\":\"" + marker + "\"}");
        return entry;
    }

    private static JsonNode body(List<String> bodies, int index) {
        return json(bodies.get(index));
    }

    private static List<String> markers(List<String> bodies) {
        return bodies.stream().map(sent -> json(sent).path("Data").path("detail").path("n").asString()).toList();
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
