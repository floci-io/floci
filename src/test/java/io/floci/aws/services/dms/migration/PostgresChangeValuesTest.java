package io.floci.aws.services.dms.migration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PostgresChangeValuesTest {

    private static SourceColumn column(String sourceType) {
        return new SourceColumn("c", sourceType, DmsDataType.of(DmsDataType.Name.STRING), true, 0);
    }

    private static String staged(String sourceType, String text) {
        return PostgresChangeValues.staged(column(sourceType), text);
    }

    @Test
    void timetzIsConvertedToUtc() {
        assertEquals("04:30:00", staged("timetz", "10:00:00+05:30"));
    }

    @Test
    void timetzAtTheEndOfTheDayIsKept() {
        assertEquals("24:00:00", staged("timetz", "24:00:00+00"));
        assertEquals("18:30:00", staged("timetz", "24:00:00+05:30"));
    }

    @Test
    void anyOtherTypeKeepsItsText() {
        assertEquals("42", staged("int4", "42"));
        assertEquals("true", staged("bool", "t"));
        assertEquals("false", staged("bool", "f"));
        assertEquals("", staged("text", ""));
        assertNull(staged("text", null));
    }

    @Test
    void byteaLosesTheHexPrefixTheLoadDoesNotWrite() {
        assertEquals("deadbeef", staged("bytea", "\\xdeadbeef"));
    }

    @Test
    void timestampsInfinityIsTheSentinelTheLoadWrites() {
        assertEquals(PostgresSourceCatalog.POSITIVE_INFINITY, staged("timestamp", "infinity"));
        assertEquals(PostgresSourceCatalog.NEGATIVE_INFINITY, staged("timestamptz", "-infinity"));
        assertEquals("2026-12-22 10:00:00", staged("timestamp", "2026-12-22 10:00:00"));
    }

    @Test
    void timeZoneOffsetsAreDroppedAsTheLoadReadsInUtc() {
        assertEquals("2026-12-22 10:00:00", staged("timestamptz", "2026-12-22 10:00:00+00"));
        assertEquals("2026-12-22 10:00:00.123456", staged("timestamptz", "2026-12-22 10:00:00.123456+00"));
        assertEquals("2026-12-22 10:00:00", staged("timestamptz", "2026-12-22 10:00:00+05:30"));
        assertEquals("0044-03-15 10:00:00 BC", staged("timestamptz", "0044-03-15 10:00:00+00 BC"));
        assertEquals("10:00:00", staged("timetz", "10:00:00+00"));
    }

    @Test
    void moneyBecomesTheNumberTheLoadCastsItTo() {
        assertEquals("1234.50", staged("money", "$1,234.50"));
        assertEquals("-5.00", staged("money", "($5.00)"));
        assertEquals("-5.00", staged("money", "-$5.00"));
    }
}
