package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScalingAdjustmentsTest {

    /** A percentage of the capacity rounds as AWS's examples do: toward zero, but a change below one is one. */
    @Test
    void aPercentChangeRoundsTowardZeroButNeverToNothing() {
        assertEquals(12, ScalingAdjustments.percentOf(127, 10));
        assertEquals(1, ScalingAdjustments.percentOf(67, 1));
        assertEquals(-1, ScalingAdjustments.percentOf(58, -1));
        assertEquals(-6, ScalingAdjustments.percentOf(667, -1));
        assertEquals(0, ScalingAdjustments.percentOf(0, 50));
    }

    /** AWS's example: 25 percent of 4 instances is 1, and a minimum magnitude of 2 makes it 2. */
    @Test
    void theMinimumMagnitudeRaisesAPercentChangeOnly() {
        assertEquals(6, ScalingAdjustments.apply("PercentChangeInCapacity", 25, 2, 4));
        assertEquals(2, ScalingAdjustments.apply("PercentChangeInCapacity", -25, 2, 4));
        assertEquals(5, ScalingAdjustments.apply("ChangeInCapacity", 1, 2, 4));
        assertEquals(1, ScalingAdjustments.apply("ExactCapacity", 1, 2, 4));
    }

    @Test
    void aChangeOfALargeCapacityDoesNotOverflow() {
        assertEquals(1_530_000_000, ScalingAdjustments.apply("PercentChangeInCapacity", 2, null, 1_500_000_000));
        assertEquals(Integer.MAX_VALUE,
                ScalingAdjustments.apply("PercentChangeInCapacity", 100, null, 1_500_000_000));
        assertEquals(-1_500_000_000,
                ScalingAdjustments.apply("PercentChangeInCapacity", -200, null, 1_500_000_000));
    }

    @Test
    void theInclusiveBoundFollowsTheSideOfTheThreshold() {
        assertTrue(ScalingAdjustments.covers(0.0, 10.0, 0, false));
        assertFalse(ScalingAdjustments.covers(0.0, 10.0, 10, false));
        assertTrue(ScalingAdjustments.covers(-10.0, 0.0, 0, true));
        assertFalse(ScalingAdjustments.covers(-10.0, 0.0, -10, true));
        assertTrue(ScalingAdjustments.covers(10.0, null, 1000, false));
        assertTrue(ScalingAdjustments.covers(null, -10.0, -1000, true));
    }
}
