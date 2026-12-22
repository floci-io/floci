package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrometheusTimesTest {

    @Test
    void aTimeIsUnixSecondsWithAFractionOrAnRfc3339Timestamp() {
        assertEquals(OptionalLong.of(1_766_170_000_000L), PrometheusTimes.timeMillis("1766170000"));
        assertEquals(OptionalLong.of(1_766_170_000_250L), PrometheusTimes.timeMillis("1766170000.25"));
        assertEquals(OptionalLong.of(1_766_174_400_500L), PrometheusTimes.timeMillis("2025-12-19T20:00:00.5Z"));
        assertEquals(OptionalLong.of(1_766_174_400_000L), PrometheusTimes.timeMillis("2025-12-19T21:00:00+01:00"));
        assertFalse(PrometheusTimes.timeMillis("yesterday").isPresent());
        assertFalse(PrometheusTimes.timeMillis("").isPresent());
        assertFalse(PrometheusTimes.timeMillis("1e300").isPresent());
    }

    @Test
    void aStepIsSecondsWithAFractionOrAPrometheusDuration() {
        assertEquals(OptionalLong.of(300_000), PrometheusTimes.stepMillis("300"));
        assertEquals(OptionalLong.of(1_500), PrometheusTimes.stepMillis("1.5"));
        assertEquals(OptionalLong.of(60_000), PrometheusTimes.stepMillis("1m"));
        assertEquals(OptionalLong.of(5_400_000), PrometheusTimes.stepMillis("1h30m"));
        assertEquals(OptionalLong.of(100), PrometheusTimes.stepMillis("100ms"));
        assertFalse(PrometheusTimes.stepMillis("1m1h").isPresent());
        assertFalse(PrometheusTimes.stepMillis("").isPresent());
        assertFalse(PrometheusTimes.stepMillis("1e10").isPresent());
        assertFalse(PrometheusTimes.stepMillis("99999999999999999999y").isPresent());
    }

    @Test
    void aNumberIsWhatGoReadsAsAFloat() {
        assertTrue(PrometheusTimes.isDecimal("-1.5e3"));
        assertTrue(PrometheusTimes.isDecimal(".5"));
        assertFalse(PrometheusTimes.isDecimal("1m"));
        assertFalse(PrometheusTimes.isDecimal("0x10"));
    }
}
