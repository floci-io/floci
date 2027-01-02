package io.floci.aws.services.lambda.runtime;

import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class TelemetrySubscriberTest {

    private static final int NEVER_MS = 30_000;

    private Vertx vertx;
    private HttpClient client;
    private FakeTelemetryListener listener;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        client = vertx.createHttpClient();
        listener = new FakeTelemetryListener();
    }

    @AfterEach
    void tearDown() throws Exception {
        listener.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void eventsWithinTheTimeoutArriveAsOneBatch() {
        TelemetrySubscriber subscriber = subscriber(10, 1_000_000, 200, "function");

        log(subscriber, "first");
        log(subscriber, "second");

        await().until(() -> listener.batches().size() == 1);
        FakeTelemetryListener.Batch batch = listener.batches().getFirst();
        assertEquals("POST", batch.method());
        assertEquals("/telemetry", batch.path());
        assertEquals("application/json", batch.contentType());
        assertEquals(List.of("first", "second"), lines());
        assertTrue(batch.events().getFirst().getString("time")
                .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"));
    }

    @Test
    void aFullBatchDoesNotWaitForTheTimeout() {
        TelemetrySubscriber subscriber = subscriber(2, 1_000_000, NEVER_MS, "function");

        log(subscriber, "first");
        log(subscriber, "second");

        await().until(() -> lines().equals(List.of("first", "second")));
    }

    @Test
    void aBatchFullByBytesDoesNotWaitForTheTimeout() {
        TelemetrySubscriber subscriber = subscriber(100, 300, NEVER_MS, "function");

        log(subscriber, "x".repeat(200));
        log(subscriber, "y".repeat(200));

        await().until(() -> !listener.batches().isEmpty());
        assertEquals(List.of("x".repeat(200)), lines());
    }

    @Test
    void onlyTheSubscribedTypesArrive() {
        TelemetrySubscriber subscriber = subscriber(1, 1_000_000, NEVER_MS, "extension");

        log(subscriber, "from the function");
        subscriber.offer(TelemetryEvent.platform("start", new JsonObject()));
        subscriber.offer(TelemetryEvent.log(TelemetryEvent.EXTENSION, "from the extension", false));
        subscriber.dispatch();

        await().until(() -> !listener.batches().isEmpty());
        assertEquals(List.of("extension"), listener.types());
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 307})
    void aRefusedBatchIsSentAgainUnchangedAndBeforeLaterEvents(int status) {
        listener.refuseNext(2, status);
        TelemetrySubscriber subscriber = subscriber(1, 1_000_000, NEVER_MS, "function");

        log(subscriber, "first");
        await().until(() -> !listener.batches().isEmpty());
        log(subscriber, "second");

        await().until(() -> listener.batches().size() == 4);
        assertEquals(List.of("first", "first", "first", "second"), lines());
    }

    @Test
    void eventsASlowListenerCannotTakeAreDroppedAndCounted() {
        listener.holdAnswers();
        TelemetrySubscriber subscriber = subscriber(2, 1_000_000, NEVER_MS, "function", "platform");
        log(subscriber, "0");
        log(subscriber, "1");
        await().until(() -> listener.batches().size() == 1);

        for (int i = 2; i < 10; i++) {
            log(subscriber, String.valueOf(i));
        }
        listener.releaseAnswers();

        JsonObject dropped = listener.awaitRecord("platform.logsDropped");
        assertEquals(List.of("0", "1", "2", "3"), lines());
        assertEquals(6, dropped.getInteger("droppedRecords"));
        assertTrue(dropped.getInteger("droppedBytes") > 0);
        assertEquals(TelemetrySubscriber.DROP_REASON, dropped.getString("reason"));
    }

    @Test
    void aLogLineLargerThanTheBufferIsDroppedAndCounted() {
        TelemetrySubscriber subscriber = subscriber(100, 300, 50, "function", "platform");

        log(subscriber, "x".repeat(400));

        JsonObject dropped = listener.awaitRecord("platform.logsDropped");
        assertEquals(1, dropped.getInteger("droppedRecords"));
        assertTrue(dropped.getInteger("droppedBytes") > 400);
        assertEquals(List.of("platform.logsDropped"), listener.types());
    }

    @Test
    void aLogLineLargerThanTheBufferDoesNotFollowAFullBatch() {
        TelemetrySubscriber subscriber = subscriber(100, 300, 50, "function", "platform");

        subscriber.offer(TelemetryEvent.log(TelemetryEvent.FUNCTION, "a".repeat(200), false));
        subscriber.offer(TelemetryEvent.log(TelemetryEvent.FUNCTION, "x".repeat(400), false));
        subscriber.offer(TelemetryEvent.log(TelemetryEvent.FUNCTION, "b".repeat(200), false));
        subscriber.dispatch();

        await().until(() -> lines().size() == 2);
        assertEquals(List.of("a".repeat(200), "b".repeat(200)), lines());
        assertEquals(1, listener.awaitRecord("platform.logsDropped").getInteger("droppedRecords"));
    }

    @Test
    void aPlatformEventLargerThanTheBufferIsSent() {
        TelemetrySubscriber subscriber = subscriber(100, 300, NEVER_MS, "platform");

        subscriber.offer(TelemetryEvent.platform("report", new JsonObject().put("requestId", "r".repeat(400))));
        subscriber.dispatch();

        assertEquals("r".repeat(400), listener.awaitRecord("platform.report").getString("requestId"));
    }

    @Test
    void missedEventsOfATypeThatIsNotSubscribedAreNotReported() {
        TelemetrySubscriber subscriber = subscriber(100, 1_000_000, 25, "extension", "platform");

        subscriber.missed(TelemetryEvent.FUNCTION, new TelemetrySubscriber.Dropped(5, 500));
        subscriber.missed(TelemetryEvent.EXTENSION, new TelemetrySubscriber.Dropped(2, 200));
        subscriber.dispatch();

        JsonObject dropped = listener.awaitRecord("platform.logsDropped");
        assertEquals(2, dropped.getInteger("droppedRecords"));
        assertEquals(200, dropped.getInteger("droppedBytes"));
    }

    @Test
    void aBurstOfLogsLeavesRoomForPlatformEvents() {
        listener.holdAnswers();
        TelemetrySubscriber subscriber = subscriber(2, 1_000_000, NEVER_MS, "function", "platform");
        for (int i = 0; i < 10; i++) {
            log(subscriber, String.valueOf(i));
        }

        subscriber.offer(TelemetryEvent.platform("runtimeDone", new JsonObject().put("requestId", "r")));
        listener.releaseAnswers();

        assertEquals("r", listener.awaitRecord("platform.runtimeDone").getString("requestId"));
    }

    @Test
    void drainSendsWhatIsHeldAndCompletesOnceDelivered() throws Exception {
        listener.holdAnswers();
        TelemetrySubscriber subscriber = subscriber(10, 1_000_000, NEVER_MS, "function");
        log(subscriber, "held");

        CompletableFuture<Void> drained = subscriber.drain();

        assertFalse(drained.isDone(), "the listener has not answered yet");
        listener.releaseAnswers();
        drained.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("held"), lines());
    }

    @Test
    void drainDoesNotWaitForAListenerThatRefuses() throws Exception {
        listener.refuseNext(Integer.MAX_VALUE);
        TelemetrySubscriber subscriber = subscriber(1, 1_000_000, NEVER_MS, "function");
        log(subscriber, "refused");
        await().until(() -> !listener.batches().isEmpty());

        subscriber.drain().get(5, TimeUnit.SECONDS);
    }

    @Test
    void aClosedSubscriberStopsRetrying() {
        listener.refuseNext(Integer.MAX_VALUE);
        TelemetrySubscriber subscriber = subscriber(1, 1_000_000, NEVER_MS, "function");
        log(subscriber, "refused");
        await().until(() -> !listener.batches().isEmpty());

        subscriber.close();

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .until(() -> listener.batches().size() <= 2);
    }

    private TelemetrySubscriber subscriber(int maxItems, int maxBytes, int timeoutMs, String... types) {
        return new TelemetrySubscriber(vertx, client, "probe", new TelemetrySubscription("2022-12-13",
                new LinkedHashSet<>(Set.of(types)), maxItems, maxBytes, timeoutMs, listener.port(), "/telemetry"),
                "127.0.0.1");
    }

    private static void log(TelemetrySubscriber subscriber, String line) {
        subscriber.offer(TelemetryEvent.log(TelemetryEvent.FUNCTION, line, false));
        subscriber.dispatch();
    }

    private List<String> lines() {
        return listener.events().stream().filter(event -> "function".equals(event.getString("type")))
                .map(event -> event.getString("record")).toList();
    }
}
