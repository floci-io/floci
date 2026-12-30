package io.floci.aws.services.dynamodb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbReadCapacityTest {

    @ParameterizedTest
    @CsvSource({"0, 0.5", "1, 0.5", "4096, 0.5", "4097, 1", "409600, 50"})
    void aReadCostsHalfAUnitPer4KbAndTwiceThatWhenConsistent(long bytes, double units) {
        assertEquals(units, DynamoDbReadCapacity.units(bytes, false));
        assertEquals(2 * units, DynamoDbReadCapacity.units(bytes, true));
    }

    @Test
    void readsAreRoundedUpOneByOne() {
        assertEquals(1.5, DynamoDbReadCapacity.units(List.of(1L, 1L, 1L), false));
        assertEquals(0, DynamoDbReadCapacity.units(List.of(), true));
    }
}
