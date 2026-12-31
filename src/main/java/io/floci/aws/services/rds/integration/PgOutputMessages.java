package io.floci.aws.services.rds.integration;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The messages of PostgreSQL's {@code pgoutput} logical decoding plugin, protocol version 1, as
 * {@code pg_logical_slot_peek_binary_changes} returns them: one message per row. Values are in their text form,
 * since the binary option is not asked for. Messages Floci has no use for, such as an origin or a type, are read
 * as {@link Other}.
 */
public final class PgOutputMessages {

    /** PostgreSQL counts the microseconds of a commit time from 2000-01-01. */
    private static final Instant POSTGRES_EPOCH = Instant.parse("2000-01-01T00:00:00Z");

    private PgOutputMessages() {}

    public sealed interface Message permits Begin, Commit, Relation, Insert, Update, Delete, Truncate, Other {}

    public record Begin() implements Message {}

    /**
     * The end of a transaction; {@code endLsn} is where a slot advanced past it resumes, and {@code commitTime} is
     * when the source committed it.
     */
    public record Commit(String endLsn, Instant commitTime) implements Message {

        public Commit(String endLsn) {
            this(endLsn, Instant.EPOCH);
        }
    }

    /** A table's schema, name and column names, in the order a tuple carries its values. */
    public record Relation(int relationId, String schema, String table, List<String> columns) implements Message {}

    public record Insert(int relationId, Tuple row) implements Message {}

    /**
     * An updated row. {@code oldRow} is the old primary key when the key changed, or the whole old row under
     * {@code REPLICA IDENTITY FULL}; it is null otherwise.
     */
    public record Update(int relationId, Tuple oldRow, Tuple row) implements Message {}

    /** A deleted row, given by its old primary key, or by its whole old row under {@code REPLICA IDENTITY FULL}. */
    public record Delete(int relationId, Tuple oldRow) implements Message {}

    public record Truncate(List<Integer> relationIds) implements Message {}

    public record Other(char type) implements Message {}

    /** A row's values, in the order of its relation's columns. */
    public record Tuple(List<Value> values) {}

    /**
     * One value of a row: SQL NULL, its text, or {@link Kind#UNCHANGED} for a TOASTed value the change did not touch,
     * which PostgreSQL leaves out of an update.
     */
    public record Value(Kind kind, String text) {
        public enum Kind { NULL, UNCHANGED, TEXT }

        public static final Value NULL = new Value(Kind.NULL, null);
        public static final Value UNCHANGED = new Value(Kind.UNCHANGED, null);
    }

    /** The values of {@code tuple} by the names of {@code relation}'s columns, in column order. */
    public static Map<String, Value> named(Relation relation, Tuple tuple) {
        Map<String, Value> row = new LinkedHashMap<>();
        List<String> columns = relation.columns();
        for (int i = 0; i < columns.size() && i < tuple.values().size(); i++) {
            row.put(columns.get(i), tuple.values().get(i));
        }
        return row;
    }

    /**
     * Takes into {@code row}, the new row of an update, each value the update left unchanged that {@code oldRow}
     * carries. Under {@code REPLICA IDENTITY FULL}, which a customer may set, the old row carries the values the new one
     * leaves out. An old key alone gives NULL for every other column, and a value left out is never NULL.
     */
    public static void takeUnchangedFromOldRow(Map<String, Value> row, Map<String, Value> oldRow) {
        row.replaceAll((column, value) -> {
            Value prior = oldRow.get(column);
            return value.kind() == Value.Kind.UNCHANGED && prior != null && prior.kind() == Value.Kind.TEXT
                    ? prior : value;
        });
    }

    public static Message decode(byte[] data) {
        ByteBuffer in = ByteBuffer.wrap(data);
        char type = (char) in.get();
        return switch (type) {
            case 'B' -> new Begin();
            case 'C' -> {
                in.get();
                in.getLong();
                String endLsn = lsn(in.getLong());
                yield new Commit(endLsn, POSTGRES_EPOCH.plus(in.getLong(), ChronoUnit.MICROS));
            }
            case 'R' -> relation(in);
            case 'I' -> {
                int relationId = in.getInt();
                expect(in, 'N');
                yield new Insert(relationId, tuple(in));
            }
            case 'U' -> update(in);
            case 'D' -> {
                int relationId = in.getInt();
                char kind = (char) in.get();
                if (kind != 'K' && kind != 'O') {
                    throw new IllegalArgumentException("Unexpected tuple kind " + kind + " in a pgoutput delete");
                }
                yield new Delete(relationId, tuple(in));
            }
            case 'T' -> {
                int count = in.getInt();
                in.get();
                List<Integer> relationIds = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    relationIds.add(in.getInt());
                }
                yield new Truncate(relationIds);
            }
            default -> new Other(type);
        };
    }

    /** An LSN in the {@code X/Y} form PostgreSQL prints and parses. */
    public static String lsn(long value) {
        return (Long.toHexString(value >>> 32) + "/" + Long.toHexString(value & 0xFFFFFFFFL)).toUpperCase(Locale.ROOT);
    }

    private static Relation relation(ByteBuffer in) {
        int relationId = in.getInt();
        String schema = string(in);
        String table = string(in);
        in.get();
        int count = in.getShort();
        List<String> columns = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            in.get();
            columns.add(string(in));
            in.getInt();
            in.getInt();
        }
        return new Relation(relationId, schema.isEmpty() ? "pg_catalog" : schema, table, columns);
    }

    private static Update update(ByteBuffer in) {
        int relationId = in.getInt();
        char kind = (char) in.get();
        Tuple oldRow = null;
        if (kind == 'K' || kind == 'O') {
            oldRow = tuple(in);
            kind = (char) in.get();
        }
        if (kind != 'N') {
            throw new IllegalArgumentException("Unexpected tuple kind " + kind + " in a pgoutput update");
        }
        return new Update(relationId, oldRow, tuple(in));
    }

    private static Tuple tuple(ByteBuffer in) {
        int count = in.getShort();
        List<Value> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            char kind = (char) in.get();
            values.add(switch (kind) {
                case 'n' -> Value.NULL;
                case 'u' -> Value.UNCHANGED;
                case 't' -> {
                    byte[] text = new byte[in.getInt()];
                    in.get(text);
                    yield new Value(Value.Kind.TEXT, new String(text, StandardCharsets.UTF_8));
                }
                default -> throw new IllegalArgumentException("Unexpected value kind " + kind + " in a pgoutput tuple");
            });
        }
        return new Tuple(values);
    }

    private static void expect(ByteBuffer in, char expected) {
        char kind = (char) in.get();
        if (kind != expected) {
            throw new IllegalArgumentException("Expected tuple kind " + expected + " but read " + kind);
        }
    }

    private static String string(ByteBuffer in) {
        int start = in.position();
        while (in.get() != 0) {
            // Reads up to and past the terminating NUL.
        }
        return new String(in.array(), start, in.position() - start - 1, StandardCharsets.UTF_8);
    }
}
