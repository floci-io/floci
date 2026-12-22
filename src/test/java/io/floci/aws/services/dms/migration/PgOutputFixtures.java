package io.floci.aws.services.dms.migration;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/** Builds the {@code pgoutput} messages a replication slot returns, so tests need no PostgreSQL. */
final class PgOutputFixtures {

    /** A TOASTed value an update did not touch. */
    static final String UNCHANGED = new String("unchanged");

    private static final Instant POSTGRES_EPOCH = Instant.parse("2000-01-01T00:00:00Z");

    private PgOutputFixtures() {
    }

    static byte[] begin() {
        return ByteBuffer.allocate(21).put((byte) 'B').putLong(0).putLong(0).putInt(1).array();
    }

    /** A commit whose end LSN is {@code endLsn}, as a number, at {@code at}. */
    static byte[] commit(long endLsn, Instant at) {
        return ByteBuffer.allocate(26).put((byte) 'C').put((byte) 0).putLong(endLsn - 8).putLong(endLsn)
                .putLong(Duration.between(POSTGRES_EPOCH, at).toNanos() / 1000).array();
    }

    static byte[] relation(int id, String schema, String table, String... columns) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('R');
        out.writeBytes(ByteBuffer.allocate(4).putInt(id).array());
        text(out, schema);
        text(out, table);
        out.write('d');
        out.writeBytes(ByteBuffer.allocate(2).putShort((short) columns.length).array());
        for (String column : columns) {
            out.write(0);
            text(out, column);
            out.writeBytes(ByteBuffer.allocate(8).putInt(25).putInt(-1).array());
        }
        return out.toByteArray();
    }

    static byte[] insert(int relationId, String... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('I');
        out.writeBytes(ByteBuffer.allocate(4).putInt(relationId).array());
        out.write('N');
        tuple(out, values);
        return out.toByteArray();
    }

    /** An update whose old row is {@code oldValues} of kind {@code oldKind} ({@code K} or {@code O}), or null. */
    static byte[] update(int relationId, char oldKind, List<String> oldValues, String... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('U');
        out.writeBytes(ByteBuffer.allocate(4).putInt(relationId).array());
        if (oldValues != null) {
            out.write(oldKind);
            tuple(out, oldValues.toArray(String[]::new));
        }
        out.write('N');
        tuple(out, values);
        return out.toByteArray();
    }

    static byte[] delete(int relationId, char oldKind, String... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('D');
        out.writeBytes(ByteBuffer.allocate(4).putInt(relationId).array());
        out.write(oldKind);
        tuple(out, values);
        return out.toByteArray();
    }

    static byte[] truncate(int... relationIds) {
        ByteBuffer buffer = ByteBuffer.allocate(6 + relationIds.length * 4).put((byte) 'T')
                .putInt(relationIds.length).put((byte) 0);
        Arrays.stream(relationIds).forEach(buffer::putInt);
        return buffer.array();
    }

    private static void tuple(ByteArrayOutputStream out, String[] values) {
        out.writeBytes(ByteBuffer.allocate(2).putShort((short) values.length).array());
        for (String value : values) {
            if (value == null) {
                out.write('n');
            } else if (value == UNCHANGED) {
                out.write('u');
            } else {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                out.write('t');
                out.writeBytes(ByteBuffer.allocate(4).putInt(bytes.length).array());
                out.writeBytes(bytes);
            }
        }
    }

    private static void text(ByteArrayOutputStream out, String value) {
        out.writeBytes(value.getBytes(StandardCharsets.UTF_8));
        out.write(0);
    }
}
