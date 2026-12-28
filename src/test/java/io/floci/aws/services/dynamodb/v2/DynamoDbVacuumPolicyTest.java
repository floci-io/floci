package io.floci.aws.services.dynamodb.v2;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbVacuumPolicyTest {

    private static final DynamoDbVacuumPolicy ENOUGH_HEAP = new DynamoDbVacuumPolicy(1_000, () -> false);
    private static final DynamoDbVacuumPolicy HALF_FULL = new DynamoDbVacuumPolicy(1_000, () -> true);

    @Test
    void holesMayTakeAsMuchSpaceAsTheItems() {
        assertFalse(ENOUGH_HEAP.tooManyHoles(8_000, 8_000));
        assertTrue(ENOUGH_HEAP.tooManyHoles(8_001, 8_000));
    }

    @Test
    void aHalfFullHeapAllowsAQuarter() {
        assertFalse(HALF_FULL.tooManyHoles(2_000, 8_000));
        assertTrue(HALF_FULL.tooManyHoles(2_001, 8_000));
        assertFalse(ENOUGH_HEAP.tooManyHoles(2_001, 8_000));
    }

    @Test
    void aFewHolesAreNeverTooMany() {
        assertFalse(HALF_FULL.tooManyHoles(1_000, 0));
        assertTrue(HALF_FULL.tooManyHoles(1_001, 0));
    }

    @Test
    void theHeapIsOnlyAskedWhenItMatters() {
        DynamoDbVacuumPolicy policy = new DynamoDbVacuumPolicy(1_000, () -> {
            throw new AssertionError("asked");
        });
        assertFalse(policy.tooManyHoles(1_000, 0));
        assertFalse(policy.tooManyHoles(2_000, 8_000));
        assertTrue(policy.tooManyHoles(8_001, 8_000));
    }
}
