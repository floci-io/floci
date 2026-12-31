package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PostgresNumericTypmodTest {

    private static int typmod(int precision, int scale) {
        return ((precision << 16) | (scale & 0x7ff)) + 4;
    }

    @Test
    void decodesThePrecisionAndScaleOfADeclaredNumeric() {
        assertEquals(Optional.of(new PostgresNumericTypmod(12, 2)), PostgresNumericTypmod.decode(typmod(12, 2)));
        assertEquals(Optional.of(new PostgresNumericTypmod(1000, 1000)),
                PostgresNumericTypmod.decode(typmod(1000, 1000)));
    }

    @Test
    void readsANegativeScaleAsTheSignedElevenBitFieldItIs() {
        assertEquals(Optional.of(new PostgresNumericTypmod(5, -3)), PostgresNumericTypmod.decode(typmod(5, -3)));
        assertEquals(Optional.of(new PostgresNumericTypmod(1, -1000)),
                PostgresNumericTypmod.decode(typmod(1, -1000)));
    }

    @Test
    void anUndeclaredNumericHasNoPrecisionOrScale() {
        assertEquals(Optional.empty(), PostgresNumericTypmod.decode(-1));
    }
}
