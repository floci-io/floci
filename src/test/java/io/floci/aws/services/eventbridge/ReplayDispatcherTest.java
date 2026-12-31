package io.floci.aws.services.eventbridge;

import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.ReplayState;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayDispatcherTest {

    private Vertx vertx;
    private ReplayDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        dispatcher = new ReplayDispatcher(vertx);
    }

    @AfterEach
    void tearDown() {
        vertx.close();
    }

    @Test
    void cancellationIsScopedToReplayArnWhenNamesRepeat() throws InterruptedException {
        Replay first = replay("arn:aws:events:us-east-1:111111111111:replay/shared");
        Replay second = replay("arn:aws:events:us-west-2:222222222222:replay/shared");
        CountDownLatch firstEventStarted = new CountDownLatch(1);
        CountDownLatch releaseEvents = new CountDownLatch(1);
        CountDownLatch terminalStates = new CountDownLatch(2);
        Map<String, ReplayState> terminalStateByArn = new ConcurrentHashMap<>();

        dispatch(first, firstEventStarted, releaseEvents, terminalStates, terminalStateByArn);
        dispatch(second, firstEventStarted, releaseEvents, terminalStates, terminalStateByArn);

        assertTrue(firstEventStarted.await(5, TimeUnit.SECONDS));
        assertTrue(dispatcher.requestCancel(first.getReplayArn()));
        releaseEvents.countDown();

        assertTrue(terminalStates.await(5, TimeUnit.SECONDS));
        assertEquals(ReplayState.CANCELLED, terminalStateByArn.get(first.getReplayArn()));
        assertEquals(ReplayState.COMPLETED, terminalStateByArn.get(second.getReplayArn()));
    }

    @Test
    void replayedEntriesKeepTheArchivedEventTime() throws InterruptedException {
        Instant putTime = Instant.parse("2026-01-02T03:04:05Z");
        ArchivedEvent current = archivedEvent();
        current.setEnvelopeTime(putTime);
        // An event archived before the envelope time was kept falls back to its archive time.
        ArchivedEvent legacy = archivedEvent();
        List<Object> times = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch completed = new CountDownLatch(1);

        dispatcher.dispatch(
                replay("arn:aws:events:us-east-1:111111111111:replay/times"),
                List.of(current, legacy),
                events -> times.add(events.get(0).get("Time")),
                (ignoredName, state) -> {
                    if (state == ReplayState.COMPLETED) {
                        completed.countDown();
                    }
                },
                ignoredTime -> { });

        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(putTime, Instant.EPOCH.plusSeconds(1)), times);
    }

    @Test
    void replayedEntriesCarryTheReplayName() throws InterruptedException {
        List<Object> otherFields = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch completed = new CountDownLatch(1);

        dispatcher.dispatch(
                replay("arn:aws:events:us-east-1:111111111111:replay/shared"),
                List.of(archivedEvent()),
                events -> otherFields.add(events.get(0).get(EventBridgeService.OTHER_FIELDS).toString()),
                (ignoredName, state) -> {
                    if (state == ReplayState.COMPLETED) {
                        completed.countDown();
                    }
                },
                ignoredTime -> { });

        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("{\"replay-name\":\"shared\"}"), otherFields);
    }

    private void dispatch(Replay replay,
                          CountDownLatch firstEventStarted,
                          CountDownLatch releaseEvents,
                          CountDownLatch terminalStates,
                          Map<String, ReplayState> terminalStateByArn) {
        dispatcher.dispatch(
                replay,
                List.of(archivedEvent(), archivedEvent()),
                events -> {
                    firstEventStarted.countDown();
                    await(releaseEvents);
                },
                (ignoredName, state) -> {
                    if (state == ReplayState.CANCELLED || state == ReplayState.COMPLETED) {
                        terminalStateByArn.put(replay.getReplayArn(), state);
                        terminalStates.countDown();
                    }
                },
                ignoredTime -> { });
    }

    private static Replay replay(String arn) {
        Replay replay = new Replay();
        replay.setReplayName("shared");
        replay.setReplayArn(arn);
        replay.setEventStartTime(Instant.EPOCH);
        replay.setEventEndTime(Instant.MAX);
        return replay;
    }

    private static ArchivedEvent archivedEvent() {
        ArchivedEvent event = new ArchivedEvent();
        event.setEventTime(Instant.EPOCH.plusSeconds(1));
        return event;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
