package io.floci.aws.services.eventbridgev2;

import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeduplicationWindowTest {
    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-01T00:00:00Z"));
    private final DeduplicationWindow<String, String> window = new DeduplicationWindow<>(clock);

    @Test
    void seen_insideTheWindow_returnsTheFirstValue() {
        window.record("bus", "k", "first");

        clock.advance(Duration.ofMinutes(4).plusSeconds(59));

        assertEquals("first", window.seen("bus", "k"));
    }

    @Test
    void seen_atTheEndOfTheWindow_returnsNull() {
        window.record("bus", "k", "first");

        clock.advance(Duration.ofMinutes(5));

        assertNull(window.seen("bus", "k"));
    }

    @Test
    void record_ofARepeat_returnsFalseAndKeepsTheFirstValue() {
        assertTrue(window.record("bus", "k", "first"));

        assertFalse(window.record("bus", "k", "second"));

        assertEquals("first", window.seen("bus", "k"));
    }

    @Test
    void record_ofARepeat_doesNotExtendTheWindow() {
        window.record("bus", "k", "first");
        clock.advance(Duration.ofMinutes(2).plusSeconds(30));
        assertFalse(window.record("bus", "k", "second"));

        clock.advance(Duration.ofMinutes(2).plusSeconds(30));

        assertNull(window.seen("bus", "k"));
        assertTrue(window.record("bus", "k", "third"));
        assertEquals("third", window.seen("bus", "k"));
    }

    @Test
    void scopesAreApart() {
        window.record("one", "k", "first");

        assertNull(window.seen("two", "k"));
        assertTrue(window.record("two", "k", "second"));
    }

    @Test
    void forgetKey_dropsOnlyThatKey() {
        window.record("bus", "a", "1");
        window.record("bus", "b", "2");

        window.forget("bus", "a");

        assertNull(window.seen("bus", "a"));
        assertEquals("2", window.seen("bus", "b"));
    }

    @Test
    void forgetScope_dropsEveryKeyOfTheScope() {
        window.record("one", "a", "1");
        window.record("two", "a", "2");

        window.forget("one");

        assertNull(window.seen("one", "a"));
        assertEquals("2", window.seen("two", "a"));
    }

    @Test
    void forgetExpired_dropsExpiredKeysOfEveryScopeAndKeepsFreshOnes() {
        window.record("one", "old", "1");
        window.record("two", "old", "2");
        clock.advance(Duration.ofMinutes(3));
        window.record("one", "fresh", "3");
        clock.advance(Duration.ofMinutes(2));

        window.forgetExpired();

        assertEquals(1, window.size());
        assertEquals("3", window.seen("one", "fresh"));
    }

    @Test
    void clear_dropsEverything() {
        window.record("one", "a", "1");
        window.record("two", "a", "2");

        window.clear();

        assertNull(window.seen("one", "a"));
        assertNull(window.seen("two", "a"));
    }
}
