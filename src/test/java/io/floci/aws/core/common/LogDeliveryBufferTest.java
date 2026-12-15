package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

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
    void clearedRecordsAreNeverWritten() {
        buffer.record("a", "1");

        buffer.pause();
        buffer.clear();
        buffer.resume();
        buffer.deliver();

        assertEquals(List.of(), written);
    }
}
