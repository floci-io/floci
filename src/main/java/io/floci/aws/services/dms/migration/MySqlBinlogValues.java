package io.floci.aws.services.dms.migration;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.BitSet;

/**
 * Decodes one column value of a binary log row image, given the column's type and metadata from its
 * {@code TABLE_MAP_EVENT}. The values are what {@link MySqlChangeValues} formats: an {@link Integer} or {@link Long}
 * for an integer (signed; {@link MySqlChangeValues} applies {@code UNSIGNED}), a {@link BigDecimal}, a
 * {@link Float} or {@link Double}, a {@link BitSet}, the {@code ENUM} index or {@code SET} mask, the raw bytes of a
 * string, {@code BLOB} or {@code JSON} value, and microseconds for a temporal value: since the epoch for a date or a
 * date and time read as UTC wall-clock, signed for a {@code TIME}. A zero or partly zero date is
 * {@link Long#MIN_VALUE}.
 */
final class MySqlBinlogValues {

    static final int TYPE_DECIMAL = 0;
    static final int TYPE_TINY = 1;
    static final int TYPE_SHORT = 2;
    static final int TYPE_LONG = 3;
    static final int TYPE_FLOAT = 4;
    static final int TYPE_DOUBLE = 5;
    static final int TYPE_TIMESTAMP = 7;
    static final int TYPE_LONGLONG = 8;
    static final int TYPE_INT24 = 9;
    static final int TYPE_DATE = 10;
    static final int TYPE_TIME = 11;
    static final int TYPE_DATETIME = 12;
    static final int TYPE_YEAR = 13;
    static final int TYPE_VARCHAR = 15;
    static final int TYPE_BIT = 16;
    static final int TYPE_TIMESTAMP2 = 17;
    static final int TYPE_DATETIME2 = 18;
    static final int TYPE_TIME2 = 19;
    static final int TYPE_JSON = 245;
    static final int TYPE_NEWDECIMAL = 246;
    static final int TYPE_ENUM = 247;
    static final int TYPE_SET = 248;
    static final int TYPE_TINY_BLOB = 249;
    static final int TYPE_MEDIUM_BLOB = 250;
    static final int TYPE_LONG_BLOB = 251;
    static final int TYPE_BLOB = 252;
    static final int TYPE_VAR_STRING = 253;
    static final int TYPE_STRING = 254;
    static final int TYPE_GEOMETRY = 255;

    static final long INVALID_DATE = Long.MIN_VALUE;

    private static final int[] DIGITS_TO_BYTES = {0, 1, 1, 2, 2, 3, 3, 4, 4, 4};
    private static final int DIGITS_PER_GROUP = 9;
    private static final long DATETIME2_OFFSET = 0x80_0000_0000L;
    private static final long TIME2_INT_OFFSET = 0x80_0000L;
    private static final long TIME2_OFFSET = 0x8000_0000_0000L;

    private MySqlBinlogValues() {
    }

    /** Reads the metadata {@code TABLE_MAP_EVENT} writes for a column of {@code type}. */
    static int readMetadata(MySqlBinlogBuffer buffer, int type) {
        return switch (type) {
            case TYPE_FLOAT, TYPE_DOUBLE, TYPE_BLOB, TYPE_JSON, TYPE_GEOMETRY,
                 TYPE_TIMESTAMP2, TYPE_DATETIME2, TYPE_TIME2 -> buffer.readUnsigned8();
            case TYPE_VARCHAR, TYPE_VAR_STRING -> buffer.readUnsigned16();
            case TYPE_BIT, TYPE_NEWDECIMAL, TYPE_STRING, TYPE_ENUM, TYPE_SET -> {
                int high = buffer.readUnsigned8();
                int low = buffer.readUnsigned8();
                yield (high << 8) | low;
            }
            default -> 0;
        };
    }

    /**
     * The type of a column logged as {@code type}: {@code ENUM} and {@code SET} columns are logged as
     * {@link #TYPE_STRING}, with their own type in the metadata.
     */
    static int realType(int type, int metadata) {
        int inMetadata = metadata >> 8;
        return type == TYPE_STRING && (inMetadata == TYPE_ENUM || inMetadata == TYPE_SET) ? inMetadata : type;
    }

    /** Reads one non-NULL value of a column of {@code type} with {@code metadata}. */
    static Serializable read(MySqlBinlogBuffer buffer, int type, int metadata) {
        return switch (realType(type, metadata)) {
            case TYPE_TINY -> (int) (byte) buffer.readUnsigned8();
            case TYPE_SHORT -> (int) (short) buffer.readUnsigned16();
            case TYPE_INT24 -> (buffer.readUnsigned24() << 8) >> 8;
            case TYPE_LONG -> (int) buffer.readUnsigned32();
            case TYPE_LONGLONG -> buffer.readSigned64();
            case TYPE_FLOAT -> Float.intBitsToFloat((int) buffer.readUnsigned32());
            case TYPE_DOUBLE -> Double.longBitsToDouble(buffer.readSigned64());
            case TYPE_NEWDECIMAL -> decimal(buffer, metadata >> 8, metadata & 0xFF);
            case TYPE_YEAR -> {
                int year = buffer.readUnsigned8();
                yield year == 0 ? 0 : 1900 + year;
            }
            case TYPE_DATE -> date(buffer.readUnsigned24());
            case TYPE_TIME -> time(buffer.readUnsigned24());
            case TYPE_TIME2 -> time2(buffer, metadata);
            case TYPE_TIMESTAMP -> timestamp(buffer.readUnsigned32(), 0);
            case TYPE_TIMESTAMP2 -> timestamp(buffer.readBigEndian(4), fraction(buffer, metadata));
            case TYPE_DATETIME -> datetime(buffer.readSigned64());
            case TYPE_DATETIME2 -> datetime2(buffer, metadata);
            case TYPE_BIT -> bit(buffer, metadata);
            case TYPE_ENUM -> (int) buffer.readLittleEndian(metadata & 0xFF);
            case TYPE_SET -> buffer.readLittleEndian(metadata & 0xFF);
            case TYPE_STRING -> string(buffer, metadata);
            case TYPE_VARCHAR, TYPE_VAR_STRING -> buffer.readBytes(metadata < 256
                    ? buffer.readUnsigned8() : buffer.readUnsigned16());
            case TYPE_BLOB, TYPE_JSON, TYPE_GEOMETRY, TYPE_TINY_BLOB, TYPE_MEDIUM_BLOB, TYPE_LONG_BLOB ->
                    buffer.readBytes(MySqlBinlogBuffer.toCount(buffer.readLittleEndian(blobLengthBytes(type, metadata))));
            default -> throw new IllegalStateException("The binary log holds a value of MySQL column type " + type
                    + ", which change capture does not decode.");
        };
    }

    /**
     * Decodes MySQL's binary {@code DECIMAL}: groups of nine digits in four big-endian bytes, the leading and trailing
     * partial groups in fewer, the sign in the inverted top bit, and a negative number's bytes all inverted.
     */
    static BigDecimal decimal(MySqlBinlogBuffer buffer, int precision, int scale) {
        int integral = precision - scale;
        int fullIntegral = integral / DIGITS_PER_GROUP;
        int partialIntegral = integral % DIGITS_PER_GROUP;
        int fullFraction = scale / DIGITS_PER_GROUP;
        int partialFraction = scale % DIGITS_PER_GROUP;
        int size = fullIntegral * 4 + DIGITS_TO_BYTES[partialIntegral]
                + fullFraction * 4 + DIGITS_TO_BYTES[partialFraction];
        byte[] bytes = buffer.readBytes(size);
        boolean positive = (bytes[0] & 0x80) != 0;
        bytes[0] ^= (byte) 0x80;
        if (!positive) {
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] ^= (byte) 0xFF;
            }
        }
        MySqlBinlogBuffer digits = new MySqlBinlogBuffer(bytes);
        StringBuilder text = new StringBuilder(precision + 2);
        if (!positive) {
            text.append('-');
        }
        if (partialIntegral > 0) {
            text.append(digits.readBigEndian(DIGITS_TO_BYTES[partialIntegral]));
        }
        for (int i = 0; i < fullIntegral; i++) {
            text.append(String.format("%09d", digits.readBigEndian(4)));
        }
        if (integral == 0) {
            text.append('0');
        }
        if (scale > 0) {
            text.append('.');
            for (int i = 0; i < fullFraction; i++) {
                text.append(String.format("%09d", digits.readBigEndian(4)));
            }
            if (partialFraction > 0) {
                text.append(String.format("%0" + partialFraction + "d",
                        digits.readBigEndian(DIGITS_TO_BYTES[partialFraction])));
            }
        }
        return new BigDecimal(text.toString());
    }

    private static int blobLengthBytes(int type, int metadata) {
        return switch (type) {
            case TYPE_TINY_BLOB -> 1;
            case TYPE_MEDIUM_BLOB -> 3;
            case TYPE_LONG_BLOB -> 4;
            default -> metadata;
        };
    }

    private static Serializable string(MySqlBinlogBuffer buffer, int metadata) {
        int realType = metadata >> 8;
        int length = metadata & 0xFF;
        if ((realType & 0x30) != 0x30) {
            // A CHAR longer than 255 bytes keeps the top bits of its length in the real type byte.
            length |= ((realType & 0x30) ^ 0x30) << 4;
        }
        return buffer.readBytes(length < 256 ? buffer.readUnsigned8() : buffer.readUnsigned16());
    }

    private static BitSet bit(MySqlBinlogBuffer buffer, int metadata) {
        int bits = (metadata >> 8) & 0xFF;
        int bytes = metadata & 0xFF;
        int length = bytes + (bits > 0 ? 1 : 0);
        byte[] bigEndian = buffer.readBytes(length);
        byte[] littleEndian = new byte[length];
        for (int i = 0; i < length; i++) {
            littleEndian[i] = bigEndian[length - 1 - i];
        }
        return BitSet.valueOf(littleEndian);
    }

    private static long date(int packed) {
        int day = packed & 0x1F;
        int month = (packed >> 5) & 0x0F;
        int year = packed >> 9;
        return epochMicros(year, month, day, 0, 0, 0, 0);
    }

    private static long time(int packed) {
        int value = (packed << 8) >> 8;
        boolean negative = value < 0;
        int absolute = Math.abs(value);
        long seconds = (absolute / 10000) * 3600L + ((absolute / 100) % 100) * 60L + absolute % 100;
        long micros = seconds * 1_000_000L;
        return negative ? -micros : micros;
    }

    private static long time2(MySqlBinlogBuffer buffer, int fsp) {
        long packed;
        switch (fsp) {
            case 1, 2 -> {
                long integral = buffer.readBigEndian(3) - TIME2_INT_OFFSET;
                long fraction = buffer.readUnsigned8();
                if (integral < 0 && fraction != 0) {
                    integral++;
                    fraction -= 0x100;
                }
                packed = (integral << 24) + fraction * 10_000L;
            }
            case 3, 4 -> {
                long integral = buffer.readBigEndian(3) - TIME2_INT_OFFSET;
                long fraction = buffer.readBigEndian(2);
                if (integral < 0 && fraction != 0) {
                    integral++;
                    fraction -= 0x10000;
                }
                packed = (integral << 24) + fraction * 100L;
            }
            case 5, 6 -> packed = buffer.readBigEndian(6) - TIME2_OFFSET;
            default -> packed = (buffer.readBigEndian(3) - TIME2_INT_OFFSET) << 24;
        }
        boolean negative = packed < 0;
        long absolute = Math.abs(packed);
        long integral = absolute >> 24;
        long micros = absolute & 0xFF_FFFFL;
        long hours = (integral >> 12) & 0x3FF;
        long minutes = (integral >> 6) & 0x3F;
        long seconds = integral & 0x3F;
        long total = ((hours * 3600L + minutes * 60L + seconds) * 1_000_000L) + micros;
        return negative ? -total : total;
    }

    private static long timestamp(long seconds, int micros) {
        if (seconds == 0 && micros == 0) {
            return INVALID_DATE;
        }
        return seconds * 1_000_000L + micros;
    }

    private static long datetime(long packed) {
        long date = packed / 1_000_000L;
        long time = packed % 1_000_000L;
        return epochMicros((int) (date / 10000), (int) ((date / 100) % 100), (int) (date % 100),
                (int) (time / 10000), (int) ((time / 100) % 100), (int) (time % 100), 0);
    }

    private static long datetime2(MySqlBinlogBuffer buffer, int fsp) {
        long integral = buffer.readBigEndian(5) - DATETIME2_OFFSET;
        int micros = fraction(buffer, fsp);
        long yearMonthDay = integral >> 17;
        long yearMonth = yearMonthDay >> 5;
        long hms = integral & 0x1FFFF;
        return epochMicros((int) (yearMonth / 13), (int) (yearMonth % 13), (int) (yearMonthDay & 0x1F),
                (int) (hms >> 12), (int) ((hms >> 6) & 0x3F), (int) (hms & 0x3F), micros);
    }

    private static int fraction(MySqlBinlogBuffer buffer, int fsp) {
        return switch (fsp) {
            case 1, 2 -> (int) buffer.readBigEndian(1) * 10_000;
            case 3, 4 -> (int) buffer.readBigEndian(2) * 100;
            case 5, 6 -> (int) buffer.readBigEndian(3);
            default -> 0;
        };
    }

    private static long epochMicros(int year, int month, int day, int hour, int minute, int second, int micros) {
        if (year == 0 || month == 0 || day == 0) {
            return INVALID_DATE;
        }
        try {
            LocalDateTime dateTime = LocalDate.of(year, month, day).atTime(hour, minute, second);
            return dateTime.toEpochSecond(ZoneOffset.UTC) * 1_000_000L + micros;
        } catch (RuntimeException e) {
            throw new IllegalStateException("The binary log holds an invalid date " + year + "-" + month + "-" + day
                    + " " + hour + ":" + minute + ":" + second + ".", e);
        }
    }
}
