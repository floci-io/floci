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
