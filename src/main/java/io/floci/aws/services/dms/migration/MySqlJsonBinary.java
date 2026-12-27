package io.floci.aws.services.dms.migration;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Renders a MySQL binary {@code JSON} value, as a row image in the binary log holds it, as the JSON text MySQL itself
 * writes for the value: {@code {"a": 1, "b": [true, null]}}, with the same separators, so a change matches the text
 * the full load read for the same value.
 */
final class MySqlJsonBinary {

    private static final int SMALL_OBJECT = 0x00;
    private static final int LARGE_OBJECT = 0x01;
    private static final int SMALL_ARRAY = 0x02;
    private static final int LARGE_ARRAY = 0x03;
    private static final int LITERAL = 0x04;
    private static final int INT16 = 0x05;
    private static final int UINT16 = 0x06;
    private static final int INT32 = 0x07;
    private static final int UINT32 = 0x08;
    private static final int INT64 = 0x09;
    private static final int UINT64 = 0x0A;
    private static final int DOUBLE = 0x0B;
    private static final int STRING = 0x0C;
    private static final int OPAQUE = 0x0F;

    private static final int LITERAL_NULL = 0x00;
    private static final int LITERAL_TRUE = 0x01;
    private static final int LITERAL_FALSE = 0x02;

    private final byte[] data;

    private MySqlJsonBinary(byte[] data) {
        this.data = data;
    }

    /** The JSON text of {@code value}; an empty value is JSON {@code null}, as MySQL reads it. */
    static String toJson(byte[] value) {
        if (value.length == 0) {
            return "null";
        }
        StringBuilder out = new StringBuilder();
        new MySqlJsonBinary(value).value(value[0] & 0xFF, 1, out);
        return out.toString();
    }

    private void value(int type, int offset, StringBuilder out) {
        switch (type) {
            case SMALL_OBJECT -> container(offset, false, true, out);
            case LARGE_OBJECT -> container(offset, true, true, out);
            case SMALL_ARRAY -> container(offset, false, false, out);
            case LARGE_ARRAY -> container(offset, true, false, out);
            case LITERAL -> literal(data[offset] & 0xFF, out);
            case INT16 -> out.append((short) number(offset, 2));
            case UINT16 -> out.append(number(offset, 2));
            case INT32 -> out.append((int) number(offset, 4));
            case UINT32 -> out.append(number(offset, 4));
            case INT64 -> out.append(number(offset, 8));
            case UINT64 -> out.append(Long.toUnsignedString(number(offset, 8)));
            case DOUBLE -> out.append(formatDouble(Double.longBitsToDouble(number(offset, 8))));
            case STRING -> {
                int[] header = varLength(offset);
                quote(new String(data, header[1], header[0], StandardCharsets.UTF_8), out);
            }
            case OPAQUE -> opaque(offset, out);
            default -> throw new IllegalStateException("A MySQL JSON value has unknown type " + type + ".");
        }
    }

    /**
     * An object or array: element count and byte size, then for an object one key entry (offset, length) per member,
     * then one value entry (type and offset, or the value itself when it fits) per element. Offsets count from the
     * container's first byte.
     */
    private void container(int start, boolean large, boolean object, StringBuilder out) {
        int width = large ? 4 : 2;
        int count = (int) number(start, width);
        int valueEntry = 1 + width;
        int keysStart = start + 2 * width;
        int valuesStart = keysStart + (object ? count * (width + 2) : 0);
        out.append(object ? '{' : '[');
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                out.append(", ");
            }
            if (object) {
                int entry = keysStart + i * (width + 2);
                int keyOffset = (int) number(entry, width);
                int keyLength = (int) number(entry + width, 2);
                quote(new String(data, start + keyOffset, keyLength, StandardCharsets.UTF_8), out);
                out.append(": ");
            }
            int entry = valuesStart + i * valueEntry;
            int type = data[entry] & 0xFF;
            if (inlined(type, large)) {
                value(type, entry + 1, out);
            } else {
                value(type, start + (int) number(entry + 1, width), out);
            }
        }
        out.append(object ? '}' : ']');
    }

    private static boolean inlined(int type, boolean large) {
        return switch (type) {
            case LITERAL, INT16, UINT16 -> true;
            case INT32, UINT32 -> large;
            default -> false;
        };
    }

    private static void literal(int value, StringBuilder out) {
        switch (value) {
            case LITERAL_NULL -> out.append("null");
            case LITERAL_TRUE -> out.append("true");
            case LITERAL_FALSE -> out.append("false");
            default -> throw new IllegalStateException("A MySQL JSON literal has unknown value " + value + ".");
        }
    }

    /** A value of another MySQL type: its column type, a length, then the value as that column type stores it. */
    private void opaque(int offset, StringBuilder out) {
        int fieldType = data[offset] & 0xFF;
        int[] header = varLength(offset + 1);
        int length = header[0];
        int start = header[1];
        switch (fieldType) {
            case MySqlBinlogValues.TYPE_NEWDECIMAL -> {
                MySqlBinlogBuffer buffer = new MySqlBinlogBuffer(data, start, start + length);
                int precision = buffer.readUnsigned8();
                int scale = buffer.readUnsigned8();
                BigDecimal decimal = MySqlBinlogValues.decimal(buffer, precision, scale);
                out.append(decimal.toPlainString());
            }
            case MySqlBinlogValues.TYPE_DATE -> {
                out.append('"');
                appendDate(new MySqlBinlogBuffer(data, start, start + length).readSigned64(), out);
                out.append('"');
            }
            case MySqlBinlogValues.TYPE_DATETIME, MySqlBinlogValues.TYPE_TIMESTAMP,
                 MySqlBinlogValues.TYPE_DATETIME2, MySqlBinlogValues.TYPE_TIMESTAMP2 -> {
                long packed = new MySqlBinlogBuffer(data, start, start + length).readSigned64();
                out.append('"');
                appendDate(packed, out);
                out.append(' ');
                appendTimeOfDay(Math.abs(packed) >> 24 & 0x1FFFF, Math.abs(packed) & 0xFF_FFFFL, false, out);
                out.append('"');
            }
            case MySqlBinlogValues.TYPE_TIME, MySqlBinlogValues.TYPE_TIME2 -> {
                long packed = new MySqlBinlogBuffer(data, start, start + length).readSigned64();
                long absolute = Math.abs(packed);
                out.append('"');
                appendTimeOfDay(absolute >> 24, absolute & 0xFF_FFFFL, packed < 0, out);
                out.append('"');
            }
            default -> {
                byte[] raw = new byte[length];
                System.arraycopy(data, start, raw, 0, length);
                out.append("\"base64:type").append(fieldType).append(':')
                        .append(Base64.getEncoder().encodeToString(raw)).append('"');
            }
        }
    }

    private static void appendDate(long packed, StringBuilder out) {
        long integral = Math.abs(packed) >> 24;
        long yearMonthDay = integral >> 17;
        long yearMonth = yearMonthDay >> 5;
        out.append(String.format("%04d-%02d-%02d", yearMonth / 13, yearMonth % 13, yearMonthDay & 0x1F));
    }

    private static void appendTimeOfDay(long hms, long micros, boolean negative, StringBuilder out) {
        out.append(String.format("%s%02d:%02d:%02d.%06d", negative ? "-" : "", (hms >> 12) & 0x3FF,
                (hms >> 6) & 0x3F, hms & 0x3F, micros));
    }

    /** MySQL writes a double in the shortest form that reads back the same, keeping {@code .0} on a whole number. */
    static String formatDouble(double value) {
        String text = Double.toString(value);
        int exponent = text.indexOf('E');
        if (exponent < 0) {
            return text;
        }
        String mantissa = text.substring(0, exponent);
        if (mantissa.endsWith(".0")) {
            mantissa = mantissa.substring(0, mantissa.length() - 2);
        }
        return mantissa + "e" + text.substring(exponent + 1);
    }

    private static void quote(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /** A variable-length length: seven bits a byte, lowest first, the top bit set on every byte but the last. */
    private int[] varLength(int offset) {
        int length = 0;
        int position = offset;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = data[position++] & 0xFF;
            length |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return new int[]{length, position};
            }
        }
        throw new IllegalStateException("A MySQL JSON value has an invalid length.");
    }

    private long number(int offset, int width) {
        return new MySqlBinlogBuffer(data, offset, offset + width).readLittleEndian(width);
    }
}
