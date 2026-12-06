package io.floci.aws.services.cloudwatch.metrics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Native histograms as Prometheus's OTLP translator converts OTLP exponential histograms, their bucket bounds as
 * Prometheus computes them, and their text and JSON number formats.
 */
class PromQlHistogramTest {

    @Test
    void anOtlpBucketIsTheNextNativeBucketAndAFinerScaleIsMergedDownTo8() {
        // OTLP bucket 0 at scale 0 holds (1, 2], Prometheus's bucket 1.
        PromQlHistogram histogram = PromQlHistogram.fromOtlpExponential(0, 1, 6, 9, 0, new long[] {2, 3}, 0,
                new long[0]);
        assertEquals("{count:6, sum:9, [-1e-128,1e-128]:1, (1,2]:2, (2,4]:3}", histogram.toString());

        // Scale 10 is two above 8: four of its buckets merge into one.
        PromQlHistogram merged = PromQlHistogram.fromOtlpExponential(10, 0, 5, 1, 0, new long[] {1, 1, 1, 1, 1}, 0,
                new long[0]);
        assertEquals(8, merged.schema());
        assertEquals(List.of("0:1:1.0027112750502025:4", "0:1.0027112750502025:1.0054299011128027:1"),
                buckets(merged));
        assertNull(PromQlHistogram.fromOtlpExponential(-5, 0, 1, 1, 0, new long[] {1}, 0, new long[0]));
        // A scale 32 or more above 8 merges as Go shifts: everything from 0 on into bucket 1.
        assertEquals(List.of("0:1:1.0027112750502025:2"),
                buckets(PromQlHistogram.fromOtlpExponential(40, 0, 2, 1, 0, new long[] {1, 1}, 0, new long[0])));
        // An offset near an int's end converts without overflowing, its buckets then lying past the bucket of
        // infinite observations, which no point is taken to have; buckets whose indexes pass an int's neither.
        assertNull(PromQlHistogram.fromOtlpExponential(9, 0, 3, 1, Integer.MAX_VALUE - 1, new long[] {1, 1, 1},
                0, new long[0]));
        assertNull(PromQlHistogram.fromOtlpExponential(8, 0, 3, 1, 0, new long[0], Integer.MAX_VALUE,
                new long[] {1, 1}));
        // The last bucket of finite observations ends at the largest double, and the next holds the infinite ones.
        assertEquals(List.of("0:" + PromQlCalls.format(PromQlHistogram.bound(1023, 0)) + ":"
                        + PromQlCalls.format(Double.MAX_VALUE) + ":1", "0:" + PromQlCalls.format(Double.MAX_VALUE)
                        + ":+Inf:1"),
                buckets(PromQlHistogram.fromOtlpExponential(0, 0, 2, 1, 1023, new long[] {1, 1}, 0, new long[0])));
    }

    @Test
    void aBucketWithinTheZeroThresholdIsTheZeroBuckets() {
        // (2^-501, 2^-500] and [-2^-500, -2^-501) lie below 1e-128; (2^-500, 2^-499] does too, and (1, 2] does not.
        PromQlHistogram histogram = PromQlHistogram.fromOtlpExponential(0, 1, 6, 1, -501, new long[] {1, 1}, -501,
                new long[] {2});
        assertEquals("{count:6, sum:1, [-1e-128,1e-128]:5}", histogram.toString());
        PromQlHistogram straddling = PromQlHistogram.fromOtlpExponential(0, 0, 2, 1, -426, new long[] {1}, 0,
                new long[0]);
        // A bucket across the threshold keeps its part above it.
        String upper = PromQlCalls.format(PromQlHistogram.bound(-425, 0));
        assertEquals(List.of("0:" + PromQlCalls.format(1e-128) + ":" + upper + ":1"), buckets(straddling));
    }

    @Test
    void histogramsAddAtTheCoarserSchemaAndTheLargerZeroThreshold() {
        PromQlHistogram coarse = new PromQlHistogram(0, 1e-128, 0, 4, 6, 1, new double[] {1, 3}, 0, new double[0]);
        PromQlHistogram fine = new PromQlHistogram(1, 1e-128, 0, 4, 7, 1, new double[] {1, 1, 1, 1}, 0,
                new double[0]);
        // Schema 1's buckets 1 to 4 merge into schema 0's buckets 1 and 2.
        assertEquals("{count:8, sum:13, (1,2]:3, (2,4]:5}", coarse.plus(fine).toString());
        assertEquals("{count:0, sum:-1, (1,2]:-1, (2,4]:1}", coarse.minus(fine, null).toString());

        // A wider zero bucket takes the buckets within it: (0.5, 1] lies within a threshold of 1.
        PromQlHistogram narrow = new PromQlHistogram(0, 1e-128, 0, 4, 5, 0, new double[] {3, 1}, 0, new double[0]);
        PromQlHistogram wide = new PromQlHistogram(0, 1, 2, 2, 1, 0, new double[0], 0, new double[0]);
        assertEquals("{count:6, sum:6, [-1,1]:5, (1,2]:1}", narrow.plus(wide).toString());
        assertEquals("{count:6, sum:6, [-1,1]:5, (1,2]:1}", wide.plus(narrow).toString());
    }

    @Test
    void aSumOfHistogramsIsKahanCompensatedAndScalingIsComponentwise() {
        PromQlHistogram big = new PromQlHistogram(0, 1e-128, 0, 1e16, 1e16, 1, new double[] {1e16}, 0, new double[0]);
        PromQlHistogram one = new PromQlHistogram(0, 1e-128, 0, 1, 1, 1, new double[] {1}, 0, new double[0]);
        PromQlHistogram sum = PromQlAggregations.histogramSum(List.of(big, one, big.scaled(-1)), null);
        assertEquals(1, sum.count());
        assertEquals("{count:1, sum:1, (1,2]:1}", sum.toString());
        assertEquals("{count:0.5, sum:0.5, (1,2]:0.5}", PromQlAggregations.histogramMean(List.of(one,
                one.scaled(0)), null).toString());
        assertEquals("{count:-2, sum:-2, (1,2]:-2}", one.scaled(-2).toString());
        // Divided by zero, the buckets are dropped, the counts become infinite and the zero bucket's 0 / 0.
        assertEquals("{count:+Inf, sum:+Inf, [-1e-128,1e-128]:NaN}", one.divided(0).toString());
        assertTrue(one.sameAs(one.scaled(1)));
        assertFalse(one.sameAs(one.scaled(2)));
        // The same counts laid out differently are not the same histogram, as Prometheus compares their spans.
        assertFalse(one.sameAs(new PromQlHistogram(0, 1e-128, 0, 1, 1, 1, new double[] {1, 0}, 0, new double[0])));
        // A negated zero bucket is written in the text, which the API's buckets leave out.
        PromQlHistogram zero = new PromQlHistogram(0, 1e-128, 1, 1, 0, 0, new double[0], 0, new double[0]);
        assertEquals("{count:-1, sum:-0, [-1e-128,1e-128]:-1}", zero.scaled(-1).toString());
    }

    @Test
    void aCounterResetIsAFallInTheCountOrABucketOrAFinerSchema() {
        PromQlHistogram earlier = new PromQlHistogram(0, 1e-128, 0, 4, 6, 1, new double[] {1, 3}, 0, new double[0]);
        PromQlHistogram later = new PromQlHistogram(0, 1e-128, 0, 6, 9, 1, new double[] {2, 4}, 0, new double[0]);
        assertFalse(later.resetSince(earlier));
        assertFalse(later.resetSince(later));
        assertTrue(earlier.resetSince(later));
        // A bucket across the zero threshold, as an OTLP point can have, is no reset at the same threshold.
        PromQlHistogram straddling = PromQlHistogram.fromOtlpExponential(0, 0, 2, 1, -426, new long[] {1}, 0,
                new long[0]);
        assertFalse(straddling.resetSince(straddling));
        // The count grew but a bucket fell.
        assertTrue(new PromQlHistogram(0, 1e-128, 0, 7, 9, 1, new double[] {7, 0}, 0, new double[0])
                .resetSince(earlier));
        // A bucket the earlier histogram had a count in is gone.
        assertTrue(new PromQlHistogram(0, 1e-128, 0, 9, 9, 2, new double[] {9}, 0, new double[0]).resetSince(earlier));
        // A finer schema than before is a reset; a coarser one compares the earlier buckets merged.
        assertTrue(earlier.atSchema(0).resetSince(new PromQlHistogram(-1, 1e-128, 0, 4, 6, 1, new double[] {4}, 0,
                new double[0])));
        PromQlHistogram fine = new PromQlHistogram(1, 1e-128, 0, 4, 6, 1, new double[] {1, 1, 1, 1}, 0,
                new double[0]);
        assertEquals("{count:4, sum:6, (1,2]:2, (2,4]:2}", fine.atSchema(0).toString());
        assertFalse(new PromQlHistogram(0, 1e-128, 0, 4, 6, 1, new double[] {2, 2}, 0, new double[0])
                .resetSince(fine));
    }

    @Test
    void aQuantileOfObservationsWithNaNsIsSkewedOrNaN() {
        // 10 observations, 4 of them NaN, which no bucket holds: a NaN sum, walked from the lowest bucket.
        PromQlHistogram nans = new PromQlHistogram(0, 1e-128, 0, 10, Double.NaN, 1, new double[] {2, 4}, 0,
                new double[0]);
        PromQlHistogramQuantiles.Estimate median = PromQlHistogramQuantiles.quantile(0.5, nans);
        assertEquals(3.363585661014858, median.value(), 1e-12);
        assertEquals("input to histogram_quantile has NaN observations, result is skewed higher", median.info());
        PromQlHistogramQuantiles.Estimate high = PromQlHistogramQuantiles.quantile(0.9, nans);
        assertTrue(Double.isNaN(high.value()));
        assertEquals("input to histogram_quantile has NaN observations, result is NaN", high.info());
        assertEquals("input to histogram_fraction has NaN observations, which are excluded from all fractions",
                PromQlHistogramQuantiles.fraction(0, 2, nans).info());
        assertEquals(0.2, PromQlHistogramQuantiles.fraction(0, 2, nans).value());
    }

    @Test
    void theZeroBucketReachesOnlyToZeroWhenOneSideHasNoBuckets() {
        PromQlHistogram positive = new PromQlHistogram(0, 1e-128, 4, 10, 5, 1, new double[] {6}, 0, new double[0]);
        assertEquals(5e-129, PromQlHistogramQuantiles.quantile(0.2, positive).value());
        // A negative bucket is interpolated from its upper bound down: the median of [-2, -1) is -2^0.5.
        PromQlHistogram negative = new PromQlHistogram(0, 1e-128, 0, 4, -6, 0, new double[0], 1, new double[] {4});
        assertEquals(-Math.sqrt(2), PromQlHistogramQuantiles.quantile(0.5, negative).value(), 1e-15);
        assertEquals(Double.NEGATIVE_INFINITY, PromQlHistogramQuantiles.quantile(-1, negative).value());
        assertTrue(Double.isNaN(PromQlHistogramQuantiles.quantile(Double.NaN, negative).value()));
        assertEquals(0.0, PromQlHistogramQuantiles.fraction(2, 1, negative).value());
    }

    @Test
    void aClassicHistogramIsSortedAddedTogetherAndRaisedToNeverFall() {
        // Out of order, with two buckets of bound 2 and a count that falls at 3.
        double[] bounds = {Double.POSITIVE_INFINITY, 2, 1, 2, 3};
        double[] counts = {40, 20, 10, 10, 25};
        PromQlHistogramQuantiles.ClassicQuantile median = PromQlHistogramQuantiles.bucketQuantile(0.5, bounds, counts,
                5);
        assertTrue(median.forcedMonotonic());
        assertEquals(3, median.minBucket());
        assertEquals(3, median.maxBucket());
        assertEquals(5, median.maxDiff());
        // Sorted, 2's counts added: 1:10, 2:30, 3:30 raised from 25, +Inf:40; the rank 20 falls halfway into (1, 2].
        assertEquals(1.5, median.value());
        assertFalse(PromQlHistogramQuantiles.bucketQuantile(0.1, new double[] {1, Double.POSITIVE_INFINITY},
                new double[] {10, 40}, 2).forcedMonotonic());
        assertEquals(0.4, PromQlHistogramQuantiles.bucketQuantile(0.1, new double[] {1, Double.POSITIVE_INFINITY},
                new double[] {10, 40}, 2).value());
        // The rank in the +Inf bucket is the bound below it, and in a first bucket at or below zero its bound.
        assertEquals(1, PromQlHistogramQuantiles.bucketQuantile(0.9, new double[] {1, Double.POSITIVE_INFINITY},
                new double[] {10, 40}, 2).value());
        assertEquals(-1, PromQlHistogramQuantiles.bucketQuantile(0.25, new double[] {-1, 1, Double.POSITIVE_INFINITY},
                new double[] {5, 10, 10}, 3).value());
        // No +Inf bucket, a single bucket or no observations: NaN.
        assertTrue(Double.isNaN(PromQlHistogramQuantiles.bucketQuantile(0.5, new double[] {1, 2},
                new double[] {1, 2}, 2).value()));
        assertTrue(Double.isNaN(PromQlHistogramQuantiles.bucketQuantile(0.5,
                new double[] {Double.POSITIVE_INFINITY}, new double[] {3}, 1).value()));
        assertTrue(Double.isNaN(PromQlHistogramQuantiles.bucketQuantile(0.5, new double[] {1, Double.POSITIVE_INFINITY},
                new double[] {0, 0}, 2).value()));
        assertEquals(0.25, PromQlHistogramQuantiles.bucketFraction(1.5, 2, new double[] {1, 2,
                Double.POSITIVE_INFINITY}, new double[] {10, 30, 40}, 3));
        assertEquals(0.25, PromQlHistogramQuantiles.bucketFraction(0, 1, new double[] {1, 2,
                Double.POSITIVE_INFINITY}, new double[] {10, 30, 40}, 3));
    }

    @Test
    void numbersAreReadAndRaisedToPowersOfTwoAsGoDoes() {
        assertEquals(1.0, PromQlHistogramQuantiles.parseGoFloat("1"));
        assertEquals(1500.0, PromQlHistogramQuantiles.parseGoFloat("1.5e+3"));
        assertEquals(0.5, PromQlHistogramQuantiles.parseGoFloat(".5"));
        assertEquals(5.0, PromQlHistogramQuantiles.parseGoFloat("5."));
        assertEquals(1000.0, PromQlHistogramQuantiles.parseGoFloat("1_000"));
        assertEquals(0.25, PromQlHistogramQuantiles.parseGoFloat("0x1p-2"));
        assertEquals(1.0, PromQlHistogramQuantiles.parseGoFloat("0x_1p0"));
        assertEquals(0.0, PromQlHistogramQuantiles.parseGoFloat("1e-400"));
        assertEquals(Double.POSITIVE_INFINITY, PromQlHistogramQuantiles.parseGoFloat("+Inf"));
        assertEquals(Double.POSITIVE_INFINITY, PromQlHistogramQuantiles.parseGoFloat("inf"));
        assertEquals(Double.NEGATIVE_INFINITY, PromQlHistogramQuantiles.parseGoFloat("-Infinity"));
        assertTrue(PromQlHistogramQuantiles.parseGoFloat("nan").isNaN());
        for (String refused : List.of("", "+nan", "infx", "\u0131nf", "1d", " 1", "1 ", ".", "1e", "_1", "1_", "1__0",
                "1_.5", "0x10", "0x", "1e400", "1.2.3")) {
            assertNull(PromQlHistogramQuantiles.parseGoFloat(refused), refused);
        }
        assertEquals(4.0, PromQlHistogramQuantiles.exp2(2));
        assertEquals(1.0, PromQlHistogramQuantiles.exp2(0));
        assertEquals(0.5, PromQlHistogramQuantiles.exp2(-1));
        assertEquals(Math.sqrt(2), PromQlHistogramQuantiles.exp2(0.5), 1e-15);
        assertEquals(Double.MIN_VALUE, PromQlHistogramQuantiles.exp2(-1074));
        assertEquals(0.0, PromQlHistogramQuantiles.exp2(-1075));
        assertEquals(Double.POSITIVE_INFINITY, PromQlHistogramQuantiles.exp2(1024));
        // Go's Log of the fraction, where Java's Math.log is a bit lower.
        assertEquals(-0.7570818179079833, PromQlCalls.log2(0.5916919539780933));
        assertEquals(8.278922674353275, PromQlCalls.log2(310.60186332206996));
        // Go's %.2g: two significant digits, half to even, an exponent from the second digit's power on.
        assertEquals("3", PromQlHistogram.goG(3, 2));
        assertEquals("0.5", PromQlHistogram.goG(0.5, 2));
        assertEquals("12", PromQlHistogram.goG(12, 2));
        assertEquals("1.2", PromQlHistogram.goG(1.25, 2));
        assertEquals("1.4", PromQlHistogram.goG(1.35, 2));
        assertEquals("1e+02", PromQlHistogram.goG(99.5, 2));
        assertEquals("1.2e+05", PromQlHistogram.goG(123_456, 2));
        assertEquals("1.2e-05", PromQlHistogram.goG(0.000012345, 2));
        assertEquals("0.0001", PromQlHistogram.goG(0.0001, 2));
        // The shortest digits that read back, one for the smallest subnormals, where Java writes two.
        assertEquals("5e-324", PromQlHistogram.goG(Double.MIN_VALUE));
        assertEquals("1e-323", PromQlHistogram.goG(2 * Double.MIN_VALUE));
        assertEquals("1.5e-323", PromQlHistogram.goG(3 * Double.MIN_VALUE));
        assertEquals("-5e-324", PromQlCalls.formatJson(-Double.MIN_VALUE));
        assertEquals("0." + "0".repeat(322) + "1", PromQlCalls.format(2 * Double.MIN_VALUE));
    }

    @Test
    void negativeBucketsComeFirstLowestFirstAndAreOpenAbove() {
        PromQlHistogram histogram = PromQlHistogram.fromOtlpExponential(0, 0, 3, -5, 0, new long[0], 0,
                new long[] {1, 2});
        assertEquals(List.of("1:-4:-2:2", "1:-2:-1:1"), buckets(histogram));
    }

    @Test
    void boundsAreThoseOfPrometheusTable() {
        assertEquals(1, PromQlHistogram.bound(0, 0));
        assertEquals(2, PromQlHistogram.bound(1, 0));
        assertEquals(0.7071067811865475 * 2, PromQlHistogram.bound(1, 1));
        assertEquals(16, PromQlHistogram.bound(1, -2));
        assertEquals(Double.MAX_VALUE, PromQlHistogram.bound(1024, 0));
    }

    @Test
    void numbersAreWrittenAsGoWritesThem() {
        assertEquals("100000", PromQlHistogram.goG(100_000));
        assertEquals("1e+06", PromQlHistogram.goG(1_000_000));
        assertEquals("1.234567e+06", PromQlHistogram.goG(1_234_567));
        assertEquals("0.0001", PromQlHistogram.goG(0.0001));
        assertEquals("1e-05", PromQlHistogram.goG(0.00001));
        assertEquals("-2.5", PromQlHistogram.goG(-2.5));
        // The API's numbers switch to an exponent below 1e-6 and from 1e21 on, as Prometheus's MarshalFloat does.
        assertEquals("1e-07", PromQlCalls.formatJson(1e-7));
        assertEquals("1.5e-07", PromQlCalls.formatJson(1.5e-7));
        assertEquals("1e+21", PromQlCalls.formatJson(1e21));
        assertEquals("100000000000000000000", PromQlCalls.formatJson(1e20));
        assertEquals("0.000001", PromQlCalls.formatJson(1e-6));
        assertEquals("NaN", PromQlCalls.formatJson(Double.NaN));
    }

    private static List<String> buckets(PromQlHistogram histogram) {
        List<String> buckets = new ArrayList<>();
        histogram.forEachBucket((rule, lower, upper, count) -> buckets.add(rule + ":" + PromQlCalls.format(lower)
                + ":" + PromQlCalls.format(upper) + ":" + PromQlCalls.format(count)));
        return buckets;
    }
}
