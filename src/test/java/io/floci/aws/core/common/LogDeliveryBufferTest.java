package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

class LogDeliveryBufferTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:20:30Z");

    private final List<String> written = new ArrayList<>();
    private final LogDeliveryBuffer<String, String> buffer = new LogDeliveryBuffer<>("test-log-delivery", false, 60,
            Clock.fixed(NOW, ZoneOffset.UTC), 2, log -> "records of " + log,
            (log, records, now) -> written.add(log + "=" + records + "@" + now));

    @Test
    void eachLogsRecordsAreWrittenOnceAtTheDeliveryTime() {
        buffer.record("a", "1");
        buffer.record("b", "2");
        buffer.record("a", "3");

        buffer.deliver();
        buffer.deliver();

        assertEquals(List.of("a=[1, 3]@" + NOW, "b=[2]@" + NOW), written.stream().sorted().toList());
    }

    @Test
    void recordsBeyondTheCapAreDroppedPerLog() {
        buffer.record("a", "1");
        buffer.record("a", "2");
        buffer.record("a", "3");
        buffer.record("b", "4");

        buffer.deliver();

        assertEquals(List.of("a=[1, 2]@" + NOW, "b=[4]@" + NOW), written.stream().sorted().toList());
        buffer.record("a", "5");
        buffer.deliver();
        assertEquals("a=[5]@" + NOW, written.get(2));
    }

    @Test
    void theLastDeliveryWritesWhatIsLeft() {
        buffer.record("a", "1");

        buffer.deliverAndStop();

        assertEquals(List.of("a=[1]@" + NOW), written);
    }

    @Test
    void clearingALogWaitsForItsRunningDelivery() throws InterruptedException {
        List<String> done = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        LogDeliveryBuffer<String, String> slow = new LogDeliveryBuffer<>("test-log-delivery", false, 60,
                Clock.fixed(NOW, ZoneOffset.UTC), 2, log -> log, (log, records, now) -> {
                    writing.countDown();
                    awaitLatch(finish);
                    done.add("written");
                });
        slow.record("a", "1");
        Thread delivery = Thread.ofVirtual().start(slow::deliver);
        writing.await();
        slow.record("a", "2");
        slow.record("b", "3");
        Thread clearing = Thread.ofPlatform().start(() -> {
            slow.clear("a"::equals);
            done.add("cleared");
        });
        await().until(() -> clearing.getState() == Thread.State.WAITING);
        finish.countDown();
        delivery.join();
        clearing.join();

        assertEquals("written", done.getFirst());
        slow.deliver();
        assertEquals(3, done.size());
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void clearedRecordsAreNeverWritten() {
        buffer.record("a", "1");

        buffer.pause();
        buffer.clear();
        buffer.resume();
        buffer.deliver();

        assertEquals(List.of(), written);
    }
}
