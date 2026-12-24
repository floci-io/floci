package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import org.junit.jupiter.api.Test;

import java.io.Serializable;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MySqlChangeValuesTest {

    private static SourceColumn col(String name, String sourceType, DmsDataType type) {
        return new SourceColumn(name, sourceType, type, true, 0);
    }

    @Test
    void formatsUnsignedAndSignedIntegers() {
        MySqlTableLayout layout = new MySqlTableLayout(
                Map.of(0, "t", 1, "s", 2, "m", 3, "i", 4, "b"),
                Map.of(),
                Map.of("t", true, "s", true, "m", true, "i", true, "b", true),
                Map.of());

        assertEquals("255", MySqlChangeValues.staged(col("t", "tinyint", DmsDataType.of(Name.UINT1)),
                (byte) -1, layout, 32));
        assertEquals("65535", MySqlChangeValues.staged(col("s", "smallint", DmsDataType.of(Name.UINT2)),
                (short) -1, layout, 32));
        assertEquals("16777215", MySqlChangeValues.staged(col("m", "mediumint", DmsDataType.of(Name.UINT4)),
                -1, layout, 32));
        assertEquals("4294967295", MySqlChangeValues.staged(col("i", "int", DmsDataType.of(Name.UINT4)),
                -1, layout, 32));
        assertEquals("18446744073709551615", MySqlChangeValues.staged(col("b", "bigint", DmsDataType.of(Name.UINT8)),
                -1L, layout, 32));
        assertEquals("-42", MySqlChangeValues.staged(col("signed", "int", DmsDataType.of(Name.INT4)),
                -42, layout, 32));
    }

    @Test
    void formatsBitBinaryTextDecimalEnumAndSet() {
        MySqlTableLayout layout = new MySqlTableLayout(
                Map.of(),
                Map.of(
                        "size", MySqlTableLayout.parseMembers("enum('small','it''s','large')"),
                        "flags", MySqlTableLayout.parseMembers("set('a','b','c')")),
                Map.of(),
                Map.of());

        BitSet one = BitSet.valueOf(new byte[]{1});
        BitSet zero = new BitSet();
        assertEquals("true", MySqlChangeValues.staged(col("paid", "bit", DmsDataType.of(Name.BOOLEAN)),
                one, layout, 32));
        assertEquals("false", MySqlChangeValues.staged(col("paid", "bit", DmsDataType.of(Name.BOOLEAN)),
                zero, layout, 32));

        BitSet wide = BitSet.valueOf(new byte[]{0x0f, 0x01});
        assertEquals("010f", MySqlChangeValues.staged(
                col("mask", "bit", new DmsDataType(Name.BYTES, 2, 0, 0)), wide, layout, 32));

        assertEquals("00ff", MySqlChangeValues.staged(
                col("token", "binary", new DmsDataType(Name.BYTES, 2, 0, 0)),
                new byte[]{0x00, (byte) 0xff}, layout, 32));

        assertEquals("hello", MySqlChangeValues.staged(
                col("name", "varchar", DmsDataType.wstring(20)),
                "hello".getBytes(StandardCharsets.UTF_8), layout, 32));

        assertEquals("12.50", MySqlChangeValues.staged(
                col("price", "decimal", DmsDataType.numeric(10, 2)),
                new BigDecimal("12.50"), layout, 32));

        assertEquals("it's", MySqlChangeValues.staged(
                col("size", "enum", DmsDataType.wstring(5)), 2, layout, 32));
        assertEquals("", MySqlChangeValues.staged(
                col("size", "enum", DmsDataType.wstring(5)), 0, layout, 32));

        assertEquals("a,c", MySqlChangeValues.staged(
                col("flags", "set", DmsDataType.wstring(5)), 0b101L, layout, 32));
        assertEquals("", MySqlChangeValues.staged(
                col("flags", "set", DmsDataType.wstring(5)), 0L, layout, 32));
    }

    @Test
    void formatsTemporalTypesAndZeroDatesAsNull() {
        long dateMicros = Instant.parse("2024-02-03T00:00:00Z").toEpochMilli() * 1000L;
        assertEquals("2024-02-03", MySqlChangeValues.staged(
                col("shipped", "date", DmsDataType.of(Name.DATE)), dateMicros, null, 32));
        assertNull(MySqlChangeValues.staged(
                col("shipped", "date", DmsDataType.of(Name.DATE)), Long.MIN_VALUE, null, 32));

        long dtMicros = Instant.parse("2024-01-01T07:08:09Z").toEpochMilli() * 1000L + 123_000L;
        assertEquals("2024-01-01 07:08:09.123", MySqlChangeValues.staged(
                col("created", "timestamp", DmsDataType.datetime(3)), dtMicros, null, 32));
        assertNull(MySqlChangeValues.staged(
                col("created", "datetime", DmsDataType.datetime(0)), Long.MIN_VALUE, null, 32));

        long timeMicros = -(12L * 3600L + 34L * 60L + 56L) * 1_000_000L - 500_000L;
        assertEquals("-12:34:56.5", MySqlChangeValues.staged(
                col("elapsed", "time", DmsDataType.string(17)), timeMicros, null, 32));
        assertEquals("05:00:00", MySqlChangeValues.staged(
                col("elapsed", "time", DmsDataType.string(17)), 5L * 3600L * 1_000_000L, null, 32));
    }

    @Test
    void decodesNonUtf8TextUsingColumnCharset() {
        MySqlTableLayout layout = new MySqlTableLayout(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(
                        "latin", MySqlTableLayout.mysqlCharset("latin1"),
                        "wide", MySqlTableLayout.mysqlCharset("utf16")));

        byte[] latinBytes = "café".getBytes(Charset.forName("windows-1252"));
        assertEquals("café", MySqlChangeValues.staged(
                col("latin", "varchar", DmsDataType.wstring(20)), latinBytes, layout, 32));

        byte[] utf16Bytes = "hi".getBytes(StandardCharsets.UTF_16BE);
        assertEquals("hi", MySqlChangeValues.staged(
                col("wide", "varchar", DmsDataType.wstring(20)), utf16Bytes, layout, 32));
    }

    @Test
    void formatsAValueByTheTypeItsColumnHasNow() {
        assertEquals("small", MySqlChangeValues.staged(col("size", "char", DmsDataType.wstring(20)), 1,
                layoutOf("size", "enum", List.of("small", "large")), 32));
        assertEquals("small", MySqlChangeValues.staged(col("size", "enum", DmsDataType.wstring(5)),
                "small".getBytes(StandardCharsets.UTF_8), layoutOf("size", "varchar", List.of()), 32));
    }

    @Test
    void rejectsATypeChangeThatWouldWriteOtherTextThanTheTargetHolds() {
        assertChangeRejected(col("note", "varchar", DmsDataType.wstring(20)), new byte[]{1}, "varbinary");
        assertChangeRejected(col("token", "varbinary", new DmsDataType(Name.BYTES, 2, 0, 0)), new byte[]{1}, "varchar");
        assertChangeRejected(col("mask", "int", DmsDataType.of(Name.INT4)), BitSet.valueOf(new byte[]{16}), "bit");
        assertChangeRejected(col("paid", "bit", DmsDataType.of(Name.BOOLEAN)), BitSet.valueOf(new byte[]{2}), "bit");
    }

    private static void assertChangeRejected(SourceColumn column, Serializable value, String currentType) {
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> MySqlChangeValues.staged(
                column, value, layoutOf(column.name(), currentType, List.of()), 32));
        assertTrue(failure.getMessage().contains("reload-target"), failure.getMessage());
    }

    private static MySqlTableLayout layoutOf(String column, String dataType, List<String> members) {
        return new MySqlTableLayout(Map.of(0, column), Map.of(column, members), Map.of(), Map.of(),
                Map.of(0, dataType));
    }

    @Test
    void truncatesLobsAndPreservesNull() {
        assertNull(MySqlChangeValues.staged(col("note", "longtext", DmsDataType.of(Name.NCLOB)), null, null, 1));
        String big = "a".repeat(2048);
        String truncated = MySqlChangeValues.staged(
                col("note", "longtext", DmsDataType.of(Name.NCLOB)),
                big.getBytes(StandardCharsets.UTF_8), null, 1);
        assertEquals(1024, truncated.length());
    }
}
