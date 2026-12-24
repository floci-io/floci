package io.floci.aws.services.dms.migration;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

/** Builds raw binary log events the way a MySQL server writes them, for the decoder and reader tests. */
final class MySqlBinlogTestEvents {

    private MySqlBinlogTestEvents() {
    }

    static byte[] event(int type, long timestamp, long nextPosition, byte[] body, boolean checksum) {
        int size = MySqlBinlogEvents.HEADER_LENGTH + body.length + (checksum ? 4 : 0);
        ByteArrayOutputStream out = new ByteArrayOutputStream(size);
        le(out, timestamp, 4);
        out.write(type);
        le(out, 1, 4);
        le(out, size, 4);
        le(out, nextPosition, 4);
        le(out, 0, 2);
        out.writeBytes(body);
        if (checksum) {
            CRC32 crc = new CRC32();
            crc.update(out.toByteArray());
            le(out, crc.getValue(), 4);
        }
        return out.toByteArray();
    }

    static byte[] rotate(String file, long position) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        le(body, position, 8);
        body.writeBytes(file.getBytes(StandardCharsets.UTF_8));
        return event(MySqlBinlogEvents.ROTATE_EVENT, 0, 0, body.toByteArray(), false);
    }

    static byte[] query(long timestamp, long nextPosition, String database, String sql) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        le(body, 7, 4);
        le(body, 0, 4);
        body.write(database.length());
        le(body, 0, 2);
        le(body, 0, 2);
        body.writeBytes(database.getBytes(StandardCharsets.UTF_8));
        body.write(0);
        body.writeBytes(sql.getBytes(StandardCharsets.UTF_8));
        return event(MySqlBinlogEvents.QUERY_EVENT, timestamp, nextPosition, body.toByteArray(), false);
    }

    static byte[] xid(long timestamp, long nextPosition) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        le(body, 42, 8);
        return event(MySqlBinlogEvents.XID_EVENT, timestamp, nextPosition, body.toByteArray(), false);
    }

    /** What the server sends when it has no more events to send for a while. */
    static byte[] heartbeat(String file, long position) {
        return event(27, 0, position, file.getBytes(StandardCharsets.UTF_8), false);
    }

    /**
     * A table map. {@code metadata} is the raw column metadata block; {@code names}, when not empty, is logged as
     * {@code binlog_row_metadata=FULL} logs it.
     */
    static byte[] tableMap(long tableId, String database, String table, int[] types, byte[] metadata,
                           List<String> names) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        le(body, tableId, 6);
        le(body, 1, 2);
        body.write(database.length());
        body.writeBytes(database.getBytes(StandardCharsets.UTF_8));
        body.write(0);
        body.write(table.length());
        body.writeBytes(table.getBytes(StandardCharsets.UTF_8));
        body.write(0);
        body.write(types.length);
        for (int type : types) {
            body.write(type);
        }
        body.write(metadata.length);
        body.writeBytes(metadata);
        body.writeBytes(new byte[(types.length + 7) / 8]);
        if (!names.isEmpty()) {
            ByteArrayOutputStream field = new ByteArrayOutputStream();
            for (String name : names) {
                field.write(name.length());
                field.writeBytes(name.getBytes(StandardCharsets.UTF_8));
            }
            body.write(4);
            body.write(field.size());
            body.writeBytes(field.toByteArray());
        }
        return event(MySqlBinlogEvents.TABLE_MAP_EVENT, 0, 0, body.toByteArray(), false);
    }

    /**
     * A v2 row event with every column included. {@code images} are the encoded row images, each starting with its
     * NULL bitmap; an update passes before and after images in turn.
     */
    static byte[] rows(int type, long tableId, int columns, byte[]... images) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        le(body, tableId, 6);
        le(body, 1, 2);
        le(body, 2, 2);
        body.write(columns);
        byte[] all = allColumns(columns);
        body.writeBytes(all);
        if (type == MySqlBinlogEvents.UPDATE_ROWS_V2) {
            body.writeBytes(all);
        }
        for (byte[] image : images) {
            body.writeBytes(image);
        }
        return event(type, 0, 0, body.toByteArray(), false);
    }

    static byte[] longValue(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        le(out, value, 8);
        return out.toByteArray();
    }

    static byte[] varchar(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(bytes.length);
        out.writeBytes(bytes);
        return out.toByteArray();
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static void le(ByteArrayOutputStream out, long value, int bytes) {
        for (int i = 0; i < bytes; i++) {
            out.write((int) (value >> (8 * i)) & 0xFF);
        }
    }

    /** Every column included, with the bits past the last column set too, as a MySQL server writes them. */
    private static byte[] allColumns(int columns) {
        byte[] bitmap = new byte[(columns + 7) / 8];
        Arrays.fill(bitmap, (byte) 0xFF);
        return bitmap;
    }
}
