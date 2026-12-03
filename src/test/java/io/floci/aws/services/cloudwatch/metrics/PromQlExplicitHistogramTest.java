package io.floci.aws.services.cloudwatch.metrics;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromQlExplicitHistogramTest {

    private static final double NONE = Double.NaN;

    @Test
    void aDeltaBucketLeansTowardItsDenserNeighbor() {
        // (0, 1] is empty and the bucket above 2 is held at a point, so the density of (1, 2] runs from half its own
        // at 1 to its own at 2, which puts a third of the count below the square root of 2.
        PromQlHistogram histogram = PromQlExplicitHistogram.convert(8, 12, new double[] {1, 2}, new double[] {0, 8, 0},
                NONE, NONE, true);
        assertEquals(7, histogram.schema());
        assertEquals(1, histogram.zeroThreshold());
        assertEquals(1, histogram.positiveOffset());
        double[] buckets = histogram.positiveBuckets();
        assertEquals(129, buckets.length);
        assertEquals(8.0 / 3, sum(buckets, 0, 64), 1e-12);
        assertEquals(8, sum(buckets, 0, 128), 1e-12);
        for (int i = 1; i < 128; i++) {
            assertTrue(buckets[i] > buckets[i - 1]);
        }
        assertEquals(8, histogram.count());
        assertEquals(12, histogram.sum());
    }

    @Test
    void aCumulativeBucketIsSpreadEvenly() {
        PromQlHistogram histogram = PromQlExplicitHistogram.convert(8, 12, new double[] {1, 2}, new double[] {0, 8, 0},
                NONE, NONE, false);
        assertEquals(7, histogram.schema());
        assertEquals(1, histogram.positiveOffset());
        double[] buckets = histogram.positiveBuckets();
        for (int i = 0; i < 128; i++) {
            double width = PromQlHistogram.bound(i + 1, 7) - PromQlHistogram.bound(i, 7);
            assertEquals(8 * width, buckets[i], 1e-12);
        }
        assertEquals(8 * (Math.sqrt(2) - 1), sum(buckets, 0, 64), 1e-12);
        assertEquals(0, buckets[128]);
    }

    @Test
    void eachSourceBucketsCountStaysWithinItsOwnRange() {
        for (boolean delta : new boolean[] {true, false}) {
            PromQlHistogram histogram = PromQlExplicitHistogram.convert(40, 100, new double[] {1, 2, 4},
                    new double[] {0, 10, 30, 0}, NONE, NONE, delta);
            // (1, 4] and the bucket just above 4 in buckets of schema 6: 64 to an octave, the first 64 within (1, 2].
            assertEquals(6, histogram.schema());
            assertEquals(1, histogram.positiveOffset());
            assertEquals(10, sum(histogram.positiveBuckets(), 0, 64), 1e-12);
            assertEquals(30, sum(histogram.positiveBuckets(), 64, 128), 1e-12);
        }
    }

    @Test
    void aCumulativeHistogramsBucketsGrowOnlyAsItsSourceBucketsDo() {
        // (1, 2] is unchanged while (2, 4] grows: its exponential buckets stay as they were, so no reset is read.
        double[] bounds = {1, 2, 4};
        PromQlHistogram before = PromQlExplicitHistogram.convert(20, 40, bounds, new double[] {0, 10, 10, 0}, 1.5, 3,
                false);
        PromQlHistogram after = PromQlExplicitHistogram.convert(110, 300, bounds, new double[] {0, 10, 100, 0}, 1.2, 9,
                false);
        assertEquals(before.schema(), after.schema());
        assertEquals(before.positiveOffset(), after.positiveOffset());
        assertArrayEquals(Arrays.copyOfRange(before.positiveBuckets(), 0, 64),
                Arrays.copyOfRange(after.positiveBuckets(), 0, 64));
        assertFalse(after.resetSince(before));
        // Weighted by its neighbor, (1, 2] would give up observations near 1 as (2, 4] grew: a reset to rate.
        PromQlHistogram weightedBefore = PromQlExplicitHistogram.convert(20, 40, bounds, new double[] {0, 10, 10, 0},
                NONE, NONE, true);
        PromQlHistogram weightedAfter = PromQlExplicitHistogram.convert(110, 300, bounds,
                new double[] {0, 10, 100, 0}, NONE, NONE, true);
        assertTrue(weightedAfter.resetSince(weightedBefore));
    }

    @Test
    void aBucketReachingZeroIsTheZeroBucketInterpolatedFromZero() {
        PromQlHistogram histogram = PromQlExplicitHistogram.convert(10, 40, new double[] {0, 5, 10},
                new double[] {0, 6, 4, 0}, NONE, NONE, false);
        assertEquals(5, histogram.zeroThreshold());
        assertEquals(6, histogram.zeroCount());
        assertEquals(4, sum(histogram.positiveBuckets(), 0, histogram.positiveBuckets().length), 1e-12);
        // As a classic histogram's lowest bucket is: 2.5 of the 6 observations in (0, 5].
        assertEquals(5 * 2.5 / 6, PromQlHistogramQuantiles.quantile(0.25, histogram).value(), 1e-12);
        // With every observation in (0, 5] the quantile is still above zero: the bucket above 5 is there, empty.
        PromQlHistogram only = PromQlExplicitHistogram.convert(6, 15, new double[] {0, 5}, new double[] {0, 6, 0},
                NONE, NONE, true);
        assertEquals(5 * 1.5 / 6, PromQlHistogramQuantiles.quantile(0.25, only).value(), 1e-12);
        // A bucket on both sides of zero gives the zero bucket its nearer bound, and the share of its range within.
        PromQlHistogram across = PromQlExplicitHistogram.convert(7, 7, new double[] {-2, 5}, new double[] {0, 7, 0},
                NONE, NONE, false);
        assertEquals(2, across.zeroThreshold());
        assertEquals(4, across.zeroCount(), 1e-12);
        assertEquals(3, sum(across.positiveBuckets(), 0, across.positiveBuckets().length), 1e-12);
    }

    @Test
    void theUnboundedBucketsAreHeldAtTheirBoundWithoutADeltaMinimumOrMaximum() {
        // Nothing known above 2: held in the bucket just above it, where a quantile is about 2.
        PromQlHistogram above = PromQlExplicitHistogram.convert(5, 15, new double[] {1, 2}, new double[] {0, 0, 5},
                NONE, NONE, true);
        assertEquals(7, above.schema());
        assertEquals(5, above.positiveBuckets()[128]);
        assertEquals(5, sum(above.positiveBuckets(), 0, 129));
        assertEquals(2, PromQlHistogramQuantiles.quantile(0.5, above).value(), 0.02);
        // A cumulative data point's maximum is not read: the bucket would fall where it was as the maximum grew.
        PromQlHistogram cumulative = PromQlExplicitHistogram.convert(5, 15, new double[] {1, 2},
                new double[] {0, 0, 5}, 0.5, 4, false);
        assertEquals(above.schema(), cumulative.schema());
        assertEquals(above.zeroThreshold(), cumulative.zeroThreshold());
        assertArrayEquals(above.positiveBuckets(), cumulative.positiveBuckets());
        // A lowest bound below zero holds the lowest bucket there.
        PromQlHistogram below = PromQlExplicitHistogram.convert(2, -8, new double[] {-4, -1, 1},
                new double[] {2, 0, 0, 0}, NONE, NONE, false);
        assertEquals(6, below.schema());
        assertEquals(1, below.negativeOffset());
        assertEquals(2, below.negativeBuckets()[127]);
        assertEquals(2, sum(below.negativeBuckets(), 0, below.negativeBuckets().length));
    }

    @Test
    void aDeltaDataPointsUnboundedBucketsReachItsMinimumAndMaximum() {
        // (2, 4], its density running from half its own beside the empty (1, 2] to its own at 4: a quantile at
        // 2 + 2t, where 2t / 3 + t * t / 3 is a half.
        PromQlHistogram toMax = PromQlExplicitHistogram.convert(5, 15, new double[] {1, 2}, new double[] {0, 0, 5},
                NONE, 4, true);
        assertEquals(6, toMax.schema());
        assertEquals(1, toMax.positiveOffset());
        assertEquals(128, toMax.positiveBuckets().length);
        assertEquals(5, sum(toMax.positiveBuckets(), 64, 128), 1e-12);
        assertEquals(2 + 2 * (Math.sqrt(2.5) - 1), PromQlHistogramQuantiles.quantile(0.5, toMax).value(), 0.01);
        // (0.5, 1] rather than down to zero: no zero bucket but Prometheus's own.
        PromQlHistogram toMin = PromQlExplicitHistogram.convert(3, 2, new double[] {1, 2}, new double[] {3, 0, 0},
                0.5, NONE, true);
        assertEquals(PromQlHistogram.OTLP_ZERO_THRESHOLD, toMin.zeroThreshold());
        assertEquals(0, toMin.zeroCount());
        assertEquals(6, toMin.schema());
        assertEquals(-63, toMin.positiveOffset());
        assertEquals(3, sum(toMin.positiveBuckets(), 0, 64), 1e-12);
        // A minimum at the lowest bound holds the lowest bucket there.
        PromQlHistogram atBound = PromQlExplicitHistogram.convert(2, -8, new double[] {-4, -1, 1},
                new double[] {2, 0, 0, 0}, -4, NONE, true);
        assertEquals(2, atBound.negativeBuckets()[127]);
    }

    @Test
    void theSchemaIsTheFinestThatFitsIn160Buckets() {
        // (0.001, 1000] spans about 20 octaves: 8 buckets to an octave fit, 16 do not.
        PromQlHistogram wide = PromQlExplicitHistogram.convert(10, 10, new double[] {0.001, 1000},
                new double[] {0, 10, 0}, NONE, NONE, false);
        assertEquals(3, wide.schema());
        assertEquals(160, wide.positiveBuckets().length);
        assertEquals(10, sum(wide.positiveBuckets(), 0, 160), 1e-9);
    }

    @Test
    void boundsAsFarApartAsDoublesGoKeepFiniteCounts() {
        for (boolean delta : new boolean[] {true, false}) {
            PromQlHistogram far = PromQlExplicitHistogram.convert(10, 0, new double[] {-1e308, 1.5e308},
                    new double[] {0, 10, 0}, NONE, NONE, delta);
            assertEquals(1e308, far.zeroThreshold());
            assertEquals(8, far.zeroCount(), 1e-9);
            assertEquals(2, sum(far.positiveBuckets(), 0, far.positiveBuckets().length), 1e-9);
        }
    }

    @Test
    void aDataPointWithoutBucketBoundsKeepsItsCountAndSum() {
        PromQlHistogram none = PromQlExplicitHistogram.convert(4, 10, new double[0], new double[0], 1, 4, true);
        assertEquals(4, none.count());
        assertEquals(10, none.sum());
        assertEquals(0, none.positiveBuckets().length);
        PromQlHistogram cumulative = PromQlExplicitHistogram.convert(4, 10, new double[0], new double[] {4}, 1, 4,
                false);
        assertEquals(0, cumulative.positiveBuckets().length);
        assertEquals(0, cumulative.zeroCount());
        // A delta data point's one bucket runs from its minimum to its maximum.
        PromQlHistogram delta = PromQlExplicitHistogram.convert(4, 10, new double[0], new double[] {4}, 1, 4, true);
        assertEquals(2.5, PromQlHistogramQuantiles.quantile(0.5, delta).value(), 0.01);
    }

    @Test
    void malformedBucketArraysHaveNoHistogram() {
        assertNull(PromQlExplicitHistogram.convert(1, 1, new double[] {2, 1}, new double[] {0, 1, 0}, NONE, NONE,
                false));
        assertNull(PromQlExplicitHistogram.convert(1, 1, new double[] {1, 1}, new double[] {0, 1, 0}, NONE, NONE,
                false));
        assertNull(PromQlExplicitHistogram.convert(1, 1, new double[] {1, Double.NaN}, new double[] {0, 1, 0}, NONE,
                NONE, false));
        assertNull(PromQlExplicitHistogram.convert(1, 1, new double[] {1, Double.POSITIVE_INFINITY},
                new double[] {0, 1, 0}, NONE, NONE, false));
        assertNull(PromQlExplicitHistogram.convert(1, 1, new double[] {1, 2}, new double[] {1}, NONE, NONE, false));
    }

    @Test
    void theIndexOfAMagnitudeIsTheBucketWhoseBoundIsTheFirstNotBelowIt() {
        assertEquals(0, PromQlExplicitHistogram.index(1, 0));
        assertEquals(1, PromQlExplicitHistogram.index(Math.nextUp(1.0), 0));
        assertEquals(2, PromQlExplicitHistogram.index(4, 0));
        assertEquals(257, PromQlExplicitHistogram.index(Math.nextUp(2.0), 8));
        assertEquals(-1074, PromQlExplicitHistogram.index(Double.MIN_VALUE, 0));
        assertEquals(64, PromQlExplicitHistogram.index(Double.MAX_VALUE, -4));
        assertEquals(1, PromQlExplicitHistogram.index(3, -1));
    }

    private static double sum(double[] values, int from, int to) {
        double sum = 0;
        for (int i = from; i < to; i++) {
            sum += values[i];
        }
        return sum;
    }
}
