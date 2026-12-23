package io.floci.aws.services.dms.migration;

import com.github.shyiko.mysql.binlog.event.deserialization.json.JsonBinary;
import io.floci.aws.services.dms.migration.DmsDataType.Name;

import java.io.IOException;
import java.io.Serializable;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.List;

/**
 * Converts values decoded by {@code mysql-binlog-connector-java} (with {@code CHAR_AND_BINARY_AS_BYTE_ARRAY},
 * {@code DATE_AND_TIME_AS_LONG_MICRO}, and {@code INVALID_DATE_AND_TIME_AS_MIN_VALUE}) into the CSV text format
 * {@link MySqlSourceCatalog} stages during full load.
 */
final class MySqlChangeValues {

    private static final HexFormat HEX = HexFormat.of();
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATETIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneOffset.UTC);

    private MySqlChangeValues() {
    }

    /**
     * Converts {@code value} for {@code column} into staged CSV text, truncating LOB values according to
     * {@code lobMaxSizeKb}. Returns {@code null} for SQL {@code NULL} and zero dates.
     */
    static String staged(SourceColumn column, Serializable value, MySqlTableLayout layout, int lobMaxSizeKb) {
        if (value == null) {
            return null;
        }
        String text = format(column, value, layout);
        int limit = RedshiftTargetTypes.lobLimit(column.type(), lobMaxSizeKb);
        return MySqlSourceCatalog.truncate(text, column, limit);
    }

    private static String format(SourceColumn column, Serializable value, MySqlTableLayout layout) {
        String sourceType = column.sourceType();
        if (MySqlSourceTypes.isBinary(sourceType)) {
            return formatBinary(value);
        }
        boolean unsigned = layout != null && layout.isUnsigned(column.name());
        return switch (sourceType) {
            case "tinyint" -> unsigned
                    ? Integer.toString(((Number) value).intValue() & 0xFF)
                    : value.toString();
            case "smallint" -> unsigned
                    ? Integer.toString(((Number) value).intValue() & 0xFFFF)
                    : value.toString();
            case "mediumint" -> unsigned
                    ? Integer.toString(((Number) value).intValue() & 0xFFFFFF)
                    : value.toString();
            case "int", "integer" -> unsigned
                    ? Integer.toUnsignedString(((Number) value).intValue())
                    : value.toString();
            case "bigint" -> unsigned
                    ? Long.toUnsignedString(((Number) value).longValue())
                    : value.toString();
            case "decimal", "numeric" -> value instanceof BigDecimal decimal
                    ? decimal.toPlainString()
                    : value.toString();
            case "bit" -> formatBit(column, value);
            case "enum" -> formatEnum(column.name(), value, layout);
            case "set" -> formatSet(column.name(), value, layout);
            case "json" -> formatJson(value);
            case "date" -> formatDate(value);
            case "datetime", "timestamp" -> formatDateTime(value);
            case "time" -> formatTime(value);
            case "char", "varchar", "tinytext", "text", "mediumtext", "longtext" ->
                    formatText(value, column.name(), layout);
            default -> value instanceof byte[] bytes
                    ? formatText(bytes, column.name(), layout) : value.toString();
        };
    }

    private static String formatBinary(Serializable value) {
        if (value instanceof byte[] bytes) {
            return HEX.formatHex(bytes);
        }
        if (value instanceof String text) {
            return HEX.formatHex(text.getBytes(StandardCharsets.ISO_8859_1));
        }
        return value.toString();
    }

    private static String formatBit(SourceColumn column, Serializable value) {
        BitSet bits;
        if (value instanceof BitSet bitSet) {
            bits = bitSet;
        } else if (value instanceof Boolean flag) {
            return flag ? "true" : "false";
        } else if (value instanceof byte[] bytes) {
            bits = BitSet.valueOf(bytes);
        } else {
            return value.toString();
        }
        if (column.type().name() == Name.BOOLEAN) {
            return bits.get(0) ? "true" : "false";
        }
        int byteCount = Math.max(1, column.type().length());
        byte[] littleEndian = bits.toByteArray();
        byte[] bigEndian = new byte[byteCount];
        for (int i = 0; i < littleEndian.length && i < byteCount; i++) {
            bigEndian[byteCount - 1 - i] = littleEndian[i];
        }
        return HEX.formatHex(bigEndian);
    }

    private static String formatEnum(String columnName, Serializable value, MySqlTableLayout layout) {
        if (!(value instanceof Number number)) {
            return formatText(value, columnName, layout);
        }
        int index = number.intValue();
        if (index <= 0) {
            return "";
        }
        List<String> members = layout == null ? List.of() : layout.membersOf(columnName);
        if (index <= members.size()) {
            return members.get(index - 1);
        }
        throw new IllegalStateException("ENUM column " + columnName + " has binlog index " + index
                + ", which is outside its " + members.size() + " declared values.");
    }

    private static String formatSet(String columnName, Serializable value, MySqlTableLayout layout) {
        if (!(value instanceof Number number)) {
            return formatText(value, columnName, layout);
        }
        long mask = number.longValue();
        if (mask == 0) {
            return "";
        }
        List<String> members = layout == null ? List.of() : layout.membersOf(columnName);
        List<String> selected = new ArrayList<>();
        for (int i = 0; i < members.size(); i++) {
            if ((mask & (1L << i)) != 0) {
                selected.add(members.get(i));
            }
        }
        return String.join(",", selected);
    }

    private static String formatJson(Serializable value) {
        if (value instanceof byte[] bytes) {
            try {
                return JsonBinary.parseAsString(bytes);
            } catch (IOException e) {
                throw new IllegalStateException("Could not decode MySQL JSON binary value from binlog.", e);
            }
        }
        return value.toString();
    }

    private static String formatDate(Serializable value) {
        if (!(value instanceof Number number)) {
            return value.toString();
        }
        long micros = number.longValue();
        if (micros == Long.MIN_VALUE) {
            return null;
        }
        Instant instant = instantFromMicros(micros);
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        if (utc.getYear() <= 0) {
            return null;
        }
        return DATE_FORMAT.format(utc);
    }

    private static String formatDateTime(Serializable value) {
        if (!(value instanceof Number number)) {
            return value.toString();
        }
        long micros = number.longValue();
        if (micros == Long.MIN_VALUE) {
            return null;
        }
        Instant instant = instantFromMicros(micros);
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        if (utc.getYear() <= 0) {
            return null;
        }
        String base = DATETIME_FORMAT.format(utc);
        int fractionalMicros = instant.getNano() / 1000;
        if (fractionalMicros == 0) {
            return base;
        }
        String fraction = String.format("%06d", fractionalMicros).replaceAll("0+$", "");
        return base + "." + fraction;
    }

    private static String formatTime(Serializable value) {
        if (!(value instanceof Number number)) {
            return value.toString();
        }
        long micros = number.longValue();
        if (micros == Long.MIN_VALUE) {
            return null;
        }
        boolean negative = micros < 0;
        long absMicros = Math.abs(micros);
        long totalSeconds = absMicros / 1_000_000L;
        int fractionMicros = (int) (absMicros % 1_000_000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        String base = String.format("%s%02d:%02d:%02d", negative ? "-" : "", hours, minutes, seconds);
        if (fractionMicros == 0) {
            return base;
        }
        String fraction = String.format("%06d", fractionMicros).replaceAll("0+$", "");
        return base + "." + fraction;
    }

    private static Instant instantFromMicros(long micros) {
        long seconds = Math.floorDiv(micros, 1_000_000L);
        long remainderMicros = Math.floorMod(micros, 1_000_000L);
        return Instant.ofEpochSecond(seconds, remainderMicros * 1000L);
    }

    private static String formatText(Serializable value, String columnName, MySqlTableLayout layout) {
        if (value instanceof byte[] bytes) {
            return new String(bytes, layout == null ? StandardCharsets.UTF_8 : layout.charsetOf(columnName));
        }
        return value.toString();
    }
}
