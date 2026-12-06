package io.floci.aws.services.cloudwatch.metrics.model;

import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Histogram;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The exponential histogram of a list of values, as OpenTelemetry's base-2 exponential buckets hold them. */
class OtlpResourceMetricsHistogramTest {

    @Test
    void oneValueIsHeldAtTheGreatestScaleInABucketOfItsOwn() {
        Histogram histogram = Histogram.of(List.of(1000.0));

        assertEquals(Histogram.MAX_SCALE, histogram.scale());
        assertEquals(Histogram.index(1000.0, Histogram.MAX_SCALE), histogram.offset());
        assertEquals(List.of(1L), histogram.bucketCounts());
        assertEquals(1, histogram.count());
        assertEquals(1000.0, histogram.sum());
        assertEquals(1000.0, histogram.min());
        assertEquals(1000.0, histogram.max());
        assertEquals(0, histogram.zeroCount());
    }

    @Test
    void theScaleIsTheGreatestThatHoldsTheValuesInAtMost160Buckets() {
        Histogram histogram = Histogram.of(List.of(1.0, 2.0, 3.0, 4.0));

        // At scale 6 the values span the buckets -1 to 127, 129 of them; at scale 7, -1 to 255, 257 of them.
        assertEquals(6, histogram.scale());
        assertEquals(-1, histogram.offset());
        List<Long> expected = new ArrayList<>(Collections.nCopies(129, 0L));
        expected.set(0, 1L);
        expected.set(64, 1L);
        expected.set(102, 1L);
        expected.set(128, 1L);
        assertEquals(expected, histogram.bucketCounts());
        assertEquals(4, histogram.count());
        assertEquals(10.0, histogram.sum());
    }

    @Test
    void zerosAreCountedApartFromThePositiveBuckets() {
        Histogram histogram = Histogram.of(List.of(0.0, 5.0, 0.0));

        assertEquals(2, histogram.zeroCount());
        assertEquals(3, histogram.count());
        assertEquals(0.0, histogram.min());
        assertEquals(5.0, histogram.max());
        assertEquals(List.of(1L), histogram.bucketCounts());
    }

    @Test
    void onlyZerosLeaveNoPositiveBucket() {
        Histogram histogram = Histogram.of(List.of(0.0, 0.0));

        assertEquals(2, histogram.zeroCount());
        assertEquals(List.of(), histogram.bucketCounts());
    }

    @Test
    void aPowerOfTwoIsTheUpperBoundOfItsBucket() {
        assertEquals(1, Histogram.index(4.0, 0), "(2, 4]");
        assertEquals(2, Histogram.index(5.0, 0), "(4, 8]");
        assertEquals(3, Histogram.index(4.0, 1), "(2^1.5, 2^2]");
        assertEquals(0, Histogram.index(4.0, -1), "(1, 4]");
        assertEquals(-1, Histogram.index(1.0, 20));
        assertEquals((3 << 20) - 1, Histogram.index(8.0, 20));
        assertEquals(-2, Histogram.index(0.5, 0), "(1/4, 1/2]");
    }

    @Test
    void eachValueFallsInTheBucketItsBoundsGive() {
        for (double value : List.of(0.3, 3.0, 1000.0, 123_456.789, 9.87e9)) {
            for (int scale : List.of(-2, 0, 3, 8, 20)) {
                int index = Histogram.index(value, scale);
                double base = Math.pow(2, Math.pow(2, -scale));
                assertTrue(Math.pow(base, index) < value && value <= Math.pow(base, index + 1),
                        value + " at scale " + scale + " in bucket " + index);
            }
        }
    }

    @Test
    void noValueOrANegativeOrNonFiniteOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Histogram.of(List.of()));
        assertThrows(IllegalArgumentException.class, () -> Histogram.of(List.of(1.0, -1.0)));
        assertThrows(IllegalArgumentException.class, () -> Histogram.of(List.of(Double.NaN)));
        assertThrows(IllegalArgumentException.class, () -> Histogram.of(List.of(Double.POSITIVE_INFINITY)));
    }
}
