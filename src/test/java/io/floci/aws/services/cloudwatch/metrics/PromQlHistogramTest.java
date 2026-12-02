package io.floci.aws.services.cloudwatch.metrics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
        // An offset near an int's end converts without overflowing, and buckets whose indexes pass an int's are no
        // native histogram's.
        assertEquals(3, PromQlHistogram.fromOtlpExponential(9, 0, 3, 1, Integer.MAX_VALUE - 1, new long[] {1, 1, 1},
                0, new long[0]).count());
        assertNull(PromQlHistogram.fromOtlpExponential(8, 0, 3, 1, 0, new long[0], Integer.MAX_VALUE,
                new long[] {1, 1}));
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
