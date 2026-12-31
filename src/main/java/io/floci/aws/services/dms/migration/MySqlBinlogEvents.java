package io.floci.aws.services.dms.migration;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Decodes the MySQL and MariaDB binary log events change capture reads: {@code ROTATE}, {@code QUERY}, {@code XID},
 * {@code HEARTBEAT}, {@code TABLE_MAP} and the row events, in both their v1 (MariaDB) and v2 (MySQL) forms. Every other event is
 * {@link Other}, except the compressed forms neither DMS nor this reader supports, which fail with a clear message.
 */
final class MySqlBinlogEvents {

    static final int HEADER_LENGTH = 19;
    static final int CHECKSUM_LENGTH = 4;

    static final int QUERY_EVENT = 2;
    static final int ROTATE_EVENT = 4;
    static final int XID_EVENT = 16;
    static final int TABLE_MAP_EVENT = 19;
    static final int HEARTBEAT_EVENT = 27;
    static final int WRITE_ROWS_V1 = 23;
    static final int UPDATE_ROWS_V1 = 24;
    static final int DELETE_ROWS_V1 = 25;
    static final int WRITE_ROWS_V2 = 30;
    static final int UPDATE_ROWS_V2 = 31;
    static final int DELETE_ROWS_V2 = 32;
    static final int PARTIAL_UPDATE_ROWS = 39;
    static final int TRANSACTION_PAYLOAD = 40;
    static final int MARIADB_QUERY_COMPRESSED = 165;
    static final int MARIADB_FIRST_COMPRESSED_ROWS = 166;
    static final int MARIADB_LAST_COMPRESSED_ROWS = 171;

    private static final int OPTIONAL_METADATA_COLUMN_NAME = 4;

    /** The fixed part every event starts with. {@code nextPosition} is 0 for an event the server made up. */
    record Header(long timestamp, int type, long eventSize, long nextPosition) {
    }

    sealed interface Event {
        Header header();
    }

    record Rotate(Header header, String file, long position) implements Event {
    }

    record Query(Header header, String database, String sql) implements Event {
    }

    record Xid(Header header) implements Event {
    }

    /** Sent while the dump waits at the end of the log, so everything logged so far has been read. */
    record Heartbeat(Header header) implements Event {
    }

    /**
     * Which table a row event's table id names, and how its columns are stored.
     *
     * @param columnNames the column names when the server logs them ({@code binlog_row_metadata=FULL}), else empty
     */
    record TableMap(Header header, long tableId, String database, String table, int[] types, int[] metadata,
                    List<String> columnNames) implements Event {

        /** The column types with {@code ENUM} and {@code SET} told apart from the {@code CHAR} they are logged as. */
        int[] realTypes() {
            int[] real = new int[types.length];
            for (int i = 0; i < real.length; i++) {
                real[i] = MySqlBinlogValues.realType(types[i], metadata[i]);
            }
            return real;
        }
    }

    enum RowsKind { WRITE, UPDATE, DELETE }

    /**
     * Row images of one table, not decoded until the {@link TableMap} they refer to is known.
     *
     * @param included      the columns in each image (the before image of an update)
     * @param includedAfter the columns in each after image of an update, else {@code null}
     */
    record Rows(Header header, RowsKind kind, long tableId, int columnCount, BitSet included, BitSet includedAfter,
                byte[] event, int imagesStart, int imagesEnd) implements Event {
    }

    record Other(Header header) implements Event {
    }

    private MySqlBinlogEvents() {
    }

    /**
     * Decodes one event as the dump sends it, without the packet's leading status byte.
     *
     * @param checksum whether the event ends in a CRC32, verified here
     */
    static Event decode(byte[] event, boolean checksum) {
        MySqlBinlogBuffer head = new MySqlBinlogBuffer(event);
        long timestamp = head.readUnsigned32();
        int type = head.readUnsigned8();
        head.skip(4);
        long size = head.readUnsigned32();
        long nextPosition = head.readUnsigned32();
        head.skip(2);
        if (size != event.length) {
            throw new IllegalStateException("A binary log event of type " + type + " is " + event.length
                    + " bytes, but its header says " + size + ".");
        }
        int end = event.length;
        if (checksum) {
            end -= CHECKSUM_LENGTH;
            verifyChecksum(event, end, type);
        }
        Header header = new Header(timestamp, type, size, nextPosition);
        MySqlBinlogBuffer body = new MySqlBinlogBuffer(event, HEADER_LENGTH, end);
        return switch (type) {
            case ROTATE_EVENT -> {
                long position = body.readSigned64();
                yield new Rotate(header, body.readString(body.remaining()), position);
            }
            case QUERY_EVENT -> query(header, body);
            case XID_EVENT -> new Xid(header);
            case HEARTBEAT_EVENT -> new Heartbeat(header);
            case TABLE_MAP_EVENT -> tableMap(header, body);
            case WRITE_ROWS_V1, WRITE_ROWS_V2 -> rows(header, RowsKind.WRITE, body, event, end);
            case UPDATE_ROWS_V1, UPDATE_ROWS_V2 -> rows(header, RowsKind.UPDATE, body, event, end);
            case DELETE_ROWS_V1, DELETE_ROWS_V2 -> rows(header, RowsKind.DELETE, body, event, end);
            case TRANSACTION_PAYLOAD -> throw new IllegalStateException("The source compresses its binary log"
                    + " transactions (binlog_transaction_compression=ON), which AWS DMS does not read. Turn it off.");
            case PARTIAL_UPDATE_ROWS -> throw new IllegalStateException("The source logs partial JSON updates"
                    + " (binlog_row_value_options=PARTIAL_JSON), which change capture does not read. Clear it.");
            default -> {
                if (type == MARIADB_QUERY_COMPRESSED
                        || (type >= MARIADB_FIRST_COMPRESSED_ROWS && type <= MARIADB_LAST_COMPRESSED_ROWS)) {
                    throw new IllegalStateException("The source compresses its binary log events"
                            + " (log_bin_compress=ON), which change capture does not read. Turn it off.");
                }
                yield new Other(header);
            }
        };
    }

    /**
     * Decodes the row images of {@code rows}: for a write or delete one image a row, for an update the before and
     * after image of each row in turn. Each image holds the values of its included columns in column order.
     */
    static List<Serializable[]> images(Rows rows, TableMap map) {
        if (map.types().length != rows.columnCount()) {
            throw new IllegalStateException("A row event of " + map.database() + "." + map.table() + " has "
                    + rows.columnCount() + " columns, but its table map has " + map.types().length + ".");
        }
        MySqlBinlogBuffer buffer = new MySqlBinlogBuffer(rows.event(), rows.imagesStart(), rows.imagesEnd());
        List<Serializable[]> images = new ArrayList<>();
        while (buffer.hasRemaining()) {
            images.add(image(buffer, rows.included(), map));
            if (rows.kind() == RowsKind.UPDATE) {
                images.add(image(buffer, rows.includedAfter(), map));
            }
        }
        return images;
    }

    private static Serializable[] image(MySqlBinlogBuffer buffer, BitSet included, TableMap map) {
        int present = included.cardinality();
        BitSet nulls = buffer.readBitmap(present);
        Serializable[] values = new Serializable[present];
        int slot = 0;
        for (int column = included.nextSetBit(0); column >= 0; column = included.nextSetBit(column + 1)) {
            if (!nulls.get(slot)) {
                values[slot] = MySqlBinlogValues.read(buffer, map.types()[column], map.metadata()[column]);
            }
            slot++;
        }
        return values;
    }

    private static Query query(Header header, MySqlBinlogBuffer body) {
        body.skip(8);
        int databaseLength = body.readUnsigned8();
        body.skip(2);
        int statusLength = body.readUnsigned16();
        body.skip(statusLength);
        String database = body.readString(databaseLength);
        body.skip(1);
        return new Query(header, database, body.readString(body.remaining()));
    }

    private static TableMap tableMap(Header header, MySqlBinlogBuffer body) {
        long tableId = body.readUnsigned48();
        body.skip(2);
        String database = body.readString(body.readUnsigned8());
        body.skip(1);
        String table = body.readString(body.readUnsigned8());
        body.skip(1);
        int columns = MySqlBinlogBuffer.toCount(body.readLengthEncoded());
        int[] types = new int[columns];
        for (int i = 0; i < columns; i++) {
            types[i] = body.readUnsigned8();
        }
        int metadataLength = MySqlBinlogBuffer.toCount(body.readLengthEncoded());
        int metadataEnd = body.position() + metadataLength;
        int[] metadata = new int[columns];
        for (int i = 0; i < columns; i++) {
            metadata[i] = MySqlBinlogValues.readMetadata(body, types[i]);
        }
        if (body.position() != metadataEnd) {
            throw new IllegalStateException("The table map of " + database + "." + table + " has "
                    + metadataLength + " bytes of column metadata, but its column types use "
                    + (body.position() - (metadataEnd - metadataLength)) + ".");
        }
        body.skip((columns + 7) / 8);
        List<String> names = List.of();
        while (body.hasRemaining()) {
            int fieldType = body.readUnsigned8();
            int fieldLength = MySqlBinlogBuffer.toCount(body.readLengthEncoded());
            if (fieldType != OPTIONAL_METADATA_COLUMN_NAME) {
                body.skip(fieldLength);
                continue;
            }
            int fieldEnd = body.position() + fieldLength;
            List<String> read = new ArrayList<>(columns);
            while (body.position() < fieldEnd) {
                read.add(body.readLengthEncodedString());
            }
            names = List.copyOf(read);
        }
        return new TableMap(header, tableId, database, table, types, metadata, names);
    }

    private static Rows rows(Header header, RowsKind kind, MySqlBinlogBuffer body, byte[] event, int end) {
        long tableId = body.readUnsigned48();
        body.skip(2);
        if (header.type() >= WRITE_ROWS_V2) {
            int extraLength = body.readUnsigned16();
            body.skip(extraLength - 2);
        }
        int columns = MySqlBinlogBuffer.toCount(body.readLengthEncoded());
        BitSet included = body.readBitmap(columns);
        BitSet includedAfter = kind == RowsKind.UPDATE ? body.readBitmap(columns) : null;
        return new Rows(header, kind, tableId, columns, included, includedAfter, event, body.position(), end);
    }

    private static void verifyChecksum(byte[] event, int end, int type) {
        CRC32 crc = new CRC32();
        crc.update(event, 0, end);
        long expected = new MySqlBinlogBuffer(event, end, event.length).readUnsigned32();
        if (crc.getValue() != expected) {
            throw new IllegalStateException("A binary log event of type " + type + " failed its CRC32 checksum.");
        }
    }
}
