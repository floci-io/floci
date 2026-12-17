package io.floci.aws.core.common;

import java.util.Optional;

/**
 * The precision and scale a PostgreSQL {@code NUMERIC(p,s)} column's type modifier ({@code atttypmod}) encodes:
 * {@code ((p << 16) | (s & 0x7ff)) + VARHDRSZ}. The scale is a signed 11-bit field, since PostgreSQL 15 accepts
 * scales from -1000 to 1000.
 */
public record PostgresNumericTypmod(int precision, int scale) {

    private static final int VARHDRSZ = 4;

    /** The declared precision and scale, or empty for a {@code NUMERIC} declared without them. */
    public static Optional<PostgresNumericTypmod> decode(int typmod) {
        if (typmod < VARHDRSZ) {
            return Optional.empty();
        }
        int value = typmod - VARHDRSZ;
        return Optional.of(new PostgresNumericTypmod((value >> 16) & 0xffff, ((value & 0x7ff) ^ 0x400) - 0x400));
    }
}
