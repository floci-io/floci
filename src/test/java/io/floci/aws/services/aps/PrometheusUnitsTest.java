package io.floci.aws.services.aps;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PrometheusUnitsTest {

    @ParameterizedTest
    @ValueSource(strings = {"1y", "2w", "3d", "4h", "5m", "6s", "7ms", "1h30m", "0"})
    void aPrometheusDurationIsReadInItsUnits(String text) {
        Duration expected = switch (text) {
            case "1y" -> Duration.ofDays(365);
            case "2w" -> Duration.ofDays(14);
            case "3d" -> Duration.ofDays(3);
            case "4h" -> Duration.ofHours(4);
            case "5m" -> Duration.ofMinutes(5);
            case "6s" -> Duration.ofSeconds(6);
            case "7ms" -> Duration.ofMillis(7);
            case "1h30m" -> Duration.ofMinutes(90);
            default -> Duration.ZERO;
        };
        assertEquals(expected, PrometheusUnits.duration(text));
    }

    @Test
    void aPrometheusSizeIsReadInBase2Units() {
        assertEquals(50L << 20, PrometheusUnits.bytes("50MB"));
        assertEquals(50L << 20, PrometheusUnits.bytes("50MiB"));
        assertEquals(1L << 30, PrometheusUnits.bytes("1GB"));
        assertEquals(512L, PrometheusUnits.bytes("512B"));
        assertEquals(0L, PrometheusUnits.bytes("0"));
        assertNull(PrometheusUnits.bytes("50"));
        assertNull(PrometheusUnits.bytes("50 MB"));
        assertNull(PrometheusUnits.duration("30"));
    }

    // Catches: a size Prometheus reads, fractional, compound or signed as alecthomas/units' ParseBase2Bytes reads it,
    // taken for one it refuses, so the collector keeps a body_size_limit above the guide's; or one it refuses, units of
    // the two families mixed or a number without its unit, taken for a size.
    @Test
    void aPrometheusSizeIsReadAsItsUnitsParserReadsIt() {
        assertEquals((3L << 30) / 2, PrometheusUnits.bytes("1.5GB"));
        assertEquals((1L << 30) + (512L << 20), PrometheusUnits.bytes("1GB512MB"));
        assertEquals((1L << 30) + (512L << 20), PrometheusUnits.bytes("1GiB512MiB"));
        assertEquals(512L << 10, PrometheusUnits.bytes(".5MB"));
        assertEquals(5L << 20, PrometheusUnits.bytes("5.MB"));
        assertEquals(-(1L << 20), PrometheusUnits.bytes("-1MB"));
        assertEquals(1L << 20, PrometheusUnits.bytes("+1MB"));
        assertEquals(0L, PrometheusUnits.bytes("-0"));
        assertNull(PrometheusUnits.bytes("1GiB512MB"));
        assertNull(PrometheusUnits.bytes("1kB"));
        assertNull(PrometheusUnits.bytes(".MB"));
        assertNull(PrometheusUnits.bytes("1MB5"));
        assertEquals(1L << 20, PrometheusUnits.bytes("1.0000000000000000000001MB"));
        assertNull(PrometheusUnits.bytes("1.99999999999999999999MB"));
        assertNull(PrometheusUnits.bytes(""));
        assertNull(PrometheusUnits.bytes("+"));
    }

    // Catches: a value past what a long holds read as an exception, a 500 for the request, where Prometheus refuses
    // the value and the collector reports it.
    @Test
    void aValueTooLargeIsNoneAsPrometheusRefusesIt() {
        assertNull(PrometheusUnits.duration("99999999999999999999s"));
        assertNull(PrometheusUnits.duration("9999999999999999y"));
        assertNull(PrometheusUnits.bytes("99999999999999999999B"));
        assertNull(PrometheusUnits.bytes("99999999999EB"));
        assertNull(PrometheusUnits.duration(null));
        assertNull(PrometheusUnits.bytes(null));
    }
}
