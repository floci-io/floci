package io.floci.aws.services.dms.migration;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.BitSet;

/**
 * A read cursor over one MySQL protocol packet or binary log event. Integers are little-endian unless the method
 * says otherwise, as the MySQL wire and binary log formats write them; the temporal and decimal column formats are
 * the big-endian exceptions.
 */
final class MySqlBinlogBuffer {

    private final byte[] data;
    private final int limit;
    private int position;

    MySqlBinlogBuffer(byte[] data) {
        this(data, 0, data.length);
    }

    MySqlBinlogBuffer(byte[] data, int offset, int limit) {
        if (offset < 0 || limit > data.length || offset > limit) {
            throw new IllegalArgumentException("Invalid buffer range " + offset + ".." + limit + " of " + data.length);
        }
        this.data = data;
        this.position = offset;
        this.limit = limit;
    }

    int position() {
        return position;
    }

    int remaining() {
        return limit - position;
    }

    boolean hasRemaining() {
        return position < limit;
    }

    void skip(int count) {
        require(count);
        position += count;
    }

    int readUnsigned8() {
        require(1);
        return data[position++] & 0xFF;
    }

    int readUnsigned16() {
        return (int) readLittleEndian(2);
    }

    int readUnsigned24() {
        return (int) readLittleEndian(3);
    }

    long readUnsigned32() {
        return readLittleEndian(4);
    }

    long readUnsigned48() {
        return readLittleEndian(6);
    }

    long readSigned64() {
        return readLittleEndian(8);
    }

    /** Reads {@code count} (up to 8) bytes as an unsigned little-endian number; 8 bytes wrap into the sign bit. */
    long readLittleEndian(int count) {
        require(count);
        long value = 0;
        for (int i = 0; i < count; i++) {
            value |= (long) (data[position + i] & 0xFF) << (8 * i);
        }
        position += count;
        return value;
    }

    /** Reads {@code count} (up to 8) bytes as an unsigned big-endian number. */
    long readBigEndian(int count) {
        require(count);
        long value = 0;
        for (int i = 0; i < count; i++) {
            value = (value << 8) | (data[position + i] & 0xFF);
        }
        position += count;
        return value;
    }

    /** Reads a length-encoded integer; {@code -1} stands for the {@code 0xFB} NULL marker of a text result row. */
    long readLengthEncoded() {
        int first = readUnsigned8();
        return switch (first) {
            case 0xFB -> -1;
            case 0xFC -> readLittleEndian(2);
            case 0xFD -> readLittleEndian(3);
            case 0xFE -> readLittleEndian(8);
            default -> first;
        };
    }

    byte[] readBytes(int count) {
        require(count);
        byte[] bytes = Arrays.copyOfRange(data, position, position + count);
        position += count;
        return bytes;
    }

    byte[] readRemaining() {
        return readBytes(remaining());
    }

    String readString(int count) {
        return new String(readBytes(count), StandardCharsets.UTF_8);
    }

    /** Reads a NUL-terminated string, or the rest of the buffer when no NUL follows. */
    String readNulTerminated() {
        int end = position;
        while (end < limit && data[end] != 0) {
            end++;
        }
        String text = new String(data, position, end - position, StandardCharsets.UTF_8);
        position = Math.min(end + 1, limit);
        return text;
    }

    /** Reads a length-encoded string, or {@code null} for the NULL marker. */
    String readLengthEncodedString() {
        long length = readLengthEncoded();
        return length < 0 ? null : readString(toCount(length));
    }

    /**
     * Reads a bitmap of {@code bits} bits, lowest bit of the first byte first. The server sets the bits that pad the
     * last byte, which stand for nothing and are cleared here.
     */
    BitSet readBitmap(int bits) {
        BitSet bitmap = BitSet.valueOf(readBytes((bits + 7) / 8));
        bitmap.clear(bits, Math.max(bits, bitmap.length()));
        return bitmap;
    }

    static int toCount(long length) {
        if (length < 0 || length > Integer.MAX_VALUE) {
            throw new IllegalStateException("MySQL length " + length + " is out of range.");
        }
        return (int) length;
    }

    private void require(int count) {
        if (count < 0 || count > limit - position) {
            throw new IllegalStateException("A MySQL binary log event ended early: " + count + " bytes needed at "
                    + position + ", " + (limit - position) + " left.");
        }
    }
}
