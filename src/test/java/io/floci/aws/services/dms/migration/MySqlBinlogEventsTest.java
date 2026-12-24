package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Event;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Query;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Rotate;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Rows;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.RowsKind;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.TableMap;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.Serializable;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.List;

import static io.floci.aws.services.dms.migration.MySqlBinlogTestEvents.concat;
import static io.floci.aws.services.dms.migration.MySqlBinlogTestEvents.longValue;
import static io.floci.aws.services.dms.migration.MySqlBinlogTestEvents.varchar;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MySqlBinlogEventsTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void decodesRotateQueryAndXid() {
        Rotate rotate = assertInstanceOf(Rotate.class,
                MySqlBinlogEvents.decode(MySqlBinlogTestEvents.rotate("mysql-bin.000007", 4), false));
        assertEquals("mysql-bin.000007", rotate.file());
        assertEquals(4, rotate.position());

        Query query = assertInstanceOf(Query.class, MySqlBinlogEvents.decode(
                MySqlBinlogTestEvents.query(1_700_000_000L, 900, "shop", "ALTER TABLE orders ADD note2 INT"), false));
        assertEquals("shop", query.database());
        assertEquals("ALTER TABLE orders ADD note2 INT", query.sql());
        assertEquals(900, query.header().nextPosition());
        assertEquals(1_700_000_000L, query.header().timestamp());

        Event xid = MySqlBinlogEvents.decode(MySqlBinlogTestEvents.xid(1L, 1200), false);
        assertEquals(1200, xid.header().nextPosition());
    }

    @Test
    void decodesTableMapWithColumnNamesAndUpdateImages() {
        byte[] map = MySqlBinlogTestEvents.tableMap(77, "shop", "orders",
                new int[]{MySqlBinlogValues.TYPE_LONGLONG, MySqlBinlogValues.TYPE_VARCHAR},
                new byte[]{100, 0}, List.of("id", "note"));
        TableMap tableMap = assertInstanceOf(TableMap.class, MySqlBinlogEvents.decode(map, false));
        assertEquals(77, tableMap.tableId());
        assertEquals("orders", tableMap.table());
        assertEquals(List.of("id", "note"), tableMap.columnNames());
        assertEquals(100, tableMap.metadata()[1]);

        byte[] before = concat(new byte[]{(byte) 0b1111_1100}, longValue(5), varchar("old"));
        byte[] after = concat(new byte[]{(byte) 0b1111_1110}, longValue(6));
        Rows rows = assertInstanceOf(Rows.class, MySqlBinlogEvents.decode(
                MySqlBinlogTestEvents.rows(MySqlBinlogEvents.UPDATE_ROWS_V2, 77, 2, before, after), false));
        assertEquals(RowsKind.UPDATE, rows.kind());
        List<Serializable[]> images = MySqlBinlogEvents.images(rows, tableMap);
        assertEquals(2, images.size());
        assertEquals(5L, images.get(0)[0]);
        assertArrayEquals("old".getBytes(StandardCharsets.UTF_8), (byte[]) images.get(0)[1]);
        assertEquals(6L, images.get(1)[0]);
        assertNull(images.get(1)[1]);
    }

    @Test
    void verifiesChecksumAndRejectsCompressedEvents() {
        byte[] good = MySqlBinlogTestEvents.event(MySqlBinlogEvents.XID_EVENT, 1, 50, new byte[8], true);
        assertEquals(50, MySqlBinlogEvents.decode(good, true).header().nextPosition());
        good[MySqlBinlogEvents.HEADER_LENGTH] ^= 1;
        assertThrows(IllegalStateException.class, () -> MySqlBinlogEvents.decode(good, true));

        byte[] payload = MySqlBinlogTestEvents.event(MySqlBinlogEvents.TRANSACTION_PAYLOAD, 1, 50, new byte[4], false);
        IllegalStateException compressed = assertThrows(IllegalStateException.class,
                () -> MySqlBinlogEvents.decode(payload, false));
        assertTrue(compressed.getMessage().contains("binlog_transaction_compression"));
    }

    @Test
    void decodesNumericValues() {
        assertEquals(-1, read(MySqlBinlogValues.TYPE_TINY, 0, (byte) 0xFF));
        assertEquals(-2, read(MySqlBinlogValues.TYPE_SHORT, 0, (byte) 0xFE, (byte) 0xFF));
        assertEquals(-3, read(MySqlBinlogValues.TYPE_INT24, 0, (byte) 0xFD, (byte) 0xFF, (byte) 0xFF));
        assertEquals(1.5d, read(MySqlBinlogValues.TYPE_DOUBLE, 8, longValue(Double.doubleToLongBits(1.5))));

        int decimal102 = (10 << 8) | 2;
        assertEquals(new BigDecimal("12.50"), read(MySqlBinlogValues.TYPE_NEWDECIMAL, decimal102,
                HEX.parseHex("8000000c32")));
        assertEquals(new BigDecimal("-1234.50"), read(MySqlBinlogValues.TYPE_NEWDECIMAL, decimal102,
                HEX.parseHex("7ffffb2dcd")));
        assertEquals(new BigDecimal("123456789012"), read(MySqlBinlogValues.TYPE_NEWDECIMAL, 20 << 8,
                HEX.parseHex("80000000" + "7b1b3a0c14")));
    }

    @Test
    void decodesTemporalValuesAsMicros() {
        int dateValue = (2024 << 9) | (2 << 5) | 3;
        assertEquals(micros("2024-02-03T00:00:00Z"), read(MySqlBinlogValues.TYPE_DATE, 0,
                (byte) dateValue, (byte) (dateValue >> 8), (byte) (dateValue >> 16)));
        assertEquals(MySqlBinlogValues.INVALID_DATE, read(MySqlBinlogValues.TYPE_DATE, 0, (byte) 0, (byte) 0,
                (byte) 0));

        long yearMonthDay = ((2024L * 13 + 1) << 5) | 1;
        long hms = (7L << 12) | (8L << 6) | 9;
        ByteArrayOutputStream datetime = new ByteArrayOutputStream();
        be(datetime, ((yearMonthDay << 17) | hms) + 0x80_0000_0000L, 5);
        be(datetime, 1230, 2);
        assertEquals(micros("2024-01-01T07:08:09.123Z"),
                read(MySqlBinlogValues.TYPE_DATETIME2, 3, datetime.toByteArray()));

        ByteArrayOutputStream timestamp = new ByteArrayOutputStream();
        be(timestamp, 1_704_092_889L, 4);
        assertEquals(1_704_092_889L * 1_000_000L, read(MySqlBinlogValues.TYPE_TIMESTAMP2, 0, timestamp.toByteArray()));

        long integral = (12L << 12) | (34L << 6) | 56;
        long packed = -((integral << 24) + 500_000L);
        ByteArrayOutputStream time = new ByteArrayOutputStream();
        be(time, 0x80_0000L + (packed >> 24), 3);
        time.write((byte) ((packed % (1 << 24)) / 10_000));
        long expected = -((12L * 3600 + 34 * 60 + 56) * 1_000_000L + 500_000L);
        assertEquals(expected, read(MySqlBinlogValues.TYPE_TIME2, 1, time.toByteArray()));
        assertEquals("-12:34:56.5", MySqlChangeValues.staged(
                new SourceColumn("elapsed", "time", DmsDataType.string(17), true, 0), expected, null, 32));
    }

    @Test
    void decodesStringBitAndEnumValues() {
        int charMeta = (MySqlBinlogValues.TYPE_STRING << 8) | 40;
        assertArrayEquals("ab".getBytes(StandardCharsets.UTF_8),
                (byte[]) read(MySqlBinlogValues.TYPE_STRING, charMeta, (byte) 2, (byte) 'a', (byte) 'b'));
        int enumMeta = (MySqlBinlogValues.TYPE_ENUM << 8) | 1;
        assertEquals(2, read(MySqlBinlogValues.TYPE_STRING, enumMeta, (byte) 2));
        assertArrayEquals("x".getBytes(StandardCharsets.UTF_8),
                (byte[]) read(MySqlBinlogValues.TYPE_VARCHAR, 300, (byte) 1, (byte) 0, (byte) 'x'));

        BitSet bits = (BitSet) read(MySqlBinlogValues.TYPE_BIT, (2 << 8) | 1, (byte) 0x01, (byte) 0x0F);
        assertEquals("010f", MySqlChangeValues.staged(
                new SourceColumn("mask", "bit", new DmsDataType(Name.BYTES, 2, 0, 0), true, 0), bits, null, 32));
    }

    @Test
    void rendersJsonAsMySqlWritesIt() {
        byte[] document = HEX.parseHex("00" + "02002000" + "12000100" + "13000100" + "050100" + "021400"
                + "6162" + "02000c00" + "040100" + "0c0a00" + "0178");
        assertEquals("{\"a\": 1, \"b\": [true, \"x\"]}", MySqlJsonBinary.toJson(document));
        assertEquals("1.5", MySqlJsonBinary.toJson(concat(new byte[]{0x0B}, longValue(Double.doubleToLongBits(1.5)))));
        assertEquals("\"a\\\"b\\n\"", MySqlJsonBinary.toJson(concat(new byte[]{0x0C, 4},
                "a\"b\n".getBytes(StandardCharsets.UTF_8))));
        assertEquals("1e20", MySqlJsonBinary.formatDouble(1e20));
        assertEquals("null", MySqlJsonBinary.toJson(new byte[0]));
    }

    private static Serializable read(int type, int metadata, byte... bytes) {
        MySqlBinlogBuffer buffer = new MySqlBinlogBuffer(bytes);
        Serializable value = MySqlBinlogValues.read(buffer, type, metadata);
        assertEquals(0, buffer.remaining(), "the decoder read the whole value");
        return value;
    }

    private static long micros(String instant) {
        Instant parsed = Instant.parse(instant);
        return parsed.getEpochSecond() * 1_000_000L + parsed.getNano() / 1000;
    }

    private static void be(ByteArrayOutputStream out, long value, int bytes) {
        for (int i = bytes - 1; i >= 0; i--) {
            out.write((int) (value >> (8 * i)) & 0xFF);
        }
    }
}
