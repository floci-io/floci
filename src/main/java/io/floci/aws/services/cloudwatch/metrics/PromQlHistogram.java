package io.floci.aws.services.cloudwatch.metrics;

import java.math.BigDecimal;
import java.util.Arrays;

/**
 * A native histogram, as Prometheus 3.0's float histogram holds one ({@code model/histogram/float_histogram.go}) with
 * an exponential schema: its count and sum, a zero bucket of the observations within {@code zeroThreshold} of zero,
 * and the counts of its positive and negative buckets. Positive bucket {@code i} holds the observations in
 * {@code (bound(i - 1), bound(i)]} and negative bucket {@code i} those in {@code [-bound(i), -bound(i - 1))}, where
 * {@code bound(i)} is {@code 2^(i * 2^-schema)}. Each side keeps its counts from bucket {@code offset} on.
 */
final class PromQlHistogram {

    /** The smallest schema an exponential native histogram has, and the largest. */
    static final int MIN_SCHEMA = -4;
    static final int MAX_SCHEMA = 8;
    /** The zero threshold Prometheus's OTLP translator gives every histogram it converts. */
    static final double OTLP_ZERO_THRESHOLD = 1e-128;

    private final int schema;
    private final double zeroThreshold;
    private final double zeroCount;
    private final double count;
    private final double sum;
    private final int positiveOffset;
    private final double[] positive;
    private final int negativeOffset;
    private final double[] negative;

    PromQlHistogram(int schema, double zeroThreshold, double zeroCount, double count, double sum, int positiveOffset,
                    double[] positive, int negativeOffset, double[] negative) {
        this.schema = schema;
        this.zeroThreshold = zeroThreshold;
        this.zeroCount = zeroCount;
        this.count = count;
        this.sum = sum;
        this.positiveOffset = positiveOffset;
        this.positive = positive;
        this.negativeOffset = negativeOffset;
        this.negative = negative;
    }

    /** A bucket a histogram lists, as Prometheus's API writes it: its boundary rule, its bounds and its count. */
    @FunctionalInterface
    interface BucketVisitor {

        /**
         * {@code rule} is the API's boundary rule: 0 open left, 1 open right, 2 open both and 3 closed both.
         */
        void bucket(int rule, double lower, double upper, double count);
    }

    /**
     * An OTLP exponential histogram data point as Prometheus 3.0's OTLP translator converts it: a scale above 8 is
     * lowered to 8, merging the buckets it joins, OTLP bucket {@code i} becomes bucket {@code i + 1}, and the zero
     * threshold is Prometheus's own. Null for a scale below -4, which Prometheus refuses, and for buckets beyond the
     * indexes a native histogram has.
     */
    static PromQlHistogram fromOtlpExponential(int scale, double zeroCount, double count, double sum,
                                               int positiveOffset, long[] positiveCounts, int negativeOffset,
                                               long[] negativeCounts) {
        if (scale < MIN_SCHEMA) {
            return null;
        }
        int scaleDown = Math.max(0, scale - MAX_SCHEMA);
        int schema = Math.min(scale, MAX_SCHEMA);
        int[] positiveStart = new int[1];
        double[] positiveBuckets = merged(positiveOffset, positiveCounts, scaleDown, positiveStart);
        int[] negativeStart = new int[1];
        double[] negativeBuckets = merged(negativeOffset, negativeCounts, scaleDown, negativeStart);
        if (positiveBuckets == null || negativeBuckets == null) {
            return null;
        }
        // A bucket wholly within the zero threshold is the zero bucket's, as Prometheus folds one in when it widens
        // the zero bucket over it.
        int positiveWithin = within(positiveStart[0], positiveBuckets, schema);
        int negativeWithin = within(negativeStart[0], negativeBuckets, schema);
        double zero = zeroCount;
        for (int i = 0; i < positiveWithin; i++) {
            zero += positiveBuckets[i];
        }
        for (int i = 0; i < negativeWithin; i++) {
            zero += negativeBuckets[i];
        }
        return new PromQlHistogram(schema, OTLP_ZERO_THRESHOLD, zero, count, sum, positiveStart[0] + positiveWithin,
                Arrays.copyOfRange(positiveBuckets, positiveWithin, positiveBuckets.length),
                negativeStart[0] + negativeWithin,
                Arrays.copyOfRange(negativeBuckets, negativeWithin, negativeBuckets.length));
    }

    /** How many of the first buckets lie wholly within the zero threshold: their bound away from zero within it. */
    private static int within(int offset, double[] buckets, int schema) {
        int within = 0;
        while (within < buckets.length && bound(offset + within, schema) <= OTLP_ZERO_THRESHOLD) {
            within++;
        }
        return within;
    }

    /**
     * OTLP bucket counts from {@code offset}, merged {@code 2^scaleDown} to one, as Prometheus's buckets; null when
     * their indexes pass an {@code int}'s, which no native histogram's buckets reach. Indexes are taken as longs, and
     * a shift of 63 or more leaves only the sign, as Go's shift of a signed integer does.
     */
    private static double[] merged(int offset, long[] counts, int scaleDown, int[] start) {
        if (counts.length == 0) {
            start[0] = 0;
            return new double[0];
        }
        long first = shifted(offset, scaleDown) + 1;
        long last = shifted((long) offset + counts.length - 1, scaleDown) + 1;
        if (last > Integer.MAX_VALUE || first < Integer.MIN_VALUE) {
            return null;
        }
        double[] buckets = new double[(int) (last - first + 1)];
        for (int i = 0; i < counts.length; i++) {
            // An OTLP count is unsigned: one past a long's range reads as itself.
            double value = counts[i] >= 0 ? counts[i] : counts[i] + 0x1p64;
            buckets[(int) (shifted((long) offset + i, scaleDown) + 1 - first)] += value;
        }
        start[0] = (int) first;
        return buckets;
    }

    private static long shifted(long index, int distance) {
        return distance >= Long.SIZE - 1 ? (index < 0 ? -1 : 0) : index >> distance;
    }

    int schema() {
        return schema;
    }

    double zeroThreshold() {
        return zeroThreshold;
    }

    double zeroCount() {
        return zeroCount;
    }

    double count() {
        return count;
    }

    double sum() {
        return sum;
    }

    /**
     * The histogram as Prometheus writes one ({@code FloatHistogram.String}), which {@code count_values} labels a
     * histogram sample with: {@code {count:5, sum:12, [-2,-1):1, [-1e-128,1e-128]:1, (1,2]:3}}, each number as Go's
     * {@code %g} writes it.
     */
    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("{count:").append(goG(count)).append(", sum:").append(goG(sum));
        forEachBucket((rule, lower, upper, bucketCount) -> text.append(", ")
                .append(rule == 1 || rule == 3 ? '[' : '(').append(goG(lower)).append(',').append(goG(upper))
                .append(rule == 0 || rule == 3 ? ']' : ')').append(':').append(goG(bucketCount)));
        return text.append('}').toString();
    }

    /**
     * A double as Go's {@code %g} writes it at its shortest: plain digits, or with an exponent of at least two digits
     * when the exponent is below -4 or reaches the digits' precision, 6 or fewer.
     */
    static String goG(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "+Inf" : "-Inf";
        }
        if (value == 0) {
            return 1 / value < 0 ? "-0" : "0";
        }
        BigDecimal decimal = new BigDecimal(Double.toString(Math.abs(value))).stripTrailingZeros();
        String digits = decimal.unscaledValue().toString();
        int pointAt = digits.length() - decimal.scale();
        int exponent = pointAt - 1;
        int precision = 6 > digits.length() && digits.length() >= pointAt ? digits.length() : 6;
        if (exponent < -4 || exponent >= precision) {
            return PromQlCalls.exponential(value);
        }
        return (value < 0 ? "-" : "") + decimal.toPlainString();
    }

    /**
     * At most how long the histogram's text is: its count and sum, and each bucket's bounds, count and punctuation,
     * each number at most 24 characters long.
     */
    long textLength() {
        return 64 + 80L * (positive.length + negative.length + 1);
    }

    /** About the memory the histogram takes: its fields and its bucket counts. */
    long bytes() {
        return 96 + (long) Double.BYTES * (positive.length + negative.length);
    }

    /**
     * Visits the buckets with a count, lowest bounds first, as Prometheus's {@code AllBucketIterator} lists them: the
     * negative buckets, the zero bucket, then the positive buckets, a bound within the zero threshold moved to it.
     */
    void forEachBucket(BucketVisitor visitor) {
        for (int i = negative.length - 1; i >= 0; i--) {
            if (negative[i] != 0) {
                int index = negativeOffset + i;
                double lower = -bound(index, schema);
                double upper = -bound(index - 1, schema);
                if (upper < 0 && upper > -zeroThreshold) {
                    upper = -zeroThreshold;
                }
                visitor.bucket(rule(lower, upper), lower, upper, negative[i]);
            }
        }
        if (zeroCount > 0) {
            visitor.bucket(3, -zeroThreshold, zeroThreshold, zeroCount);
        }
        for (int i = 0; i < positive.length; i++) {
            if (positive[i] != 0) {
                int index = positiveOffset + i;
                double lower = bound(index - 1, schema);
                double upper = bound(index, schema);
                if (lower > 0 && lower < zeroThreshold) {
                    lower = zeroThreshold;
                }
                visitor.bucket(rule(lower, upper), lower, upper, positive[i]);
            }
        }
    }

    /** The boundary rule of a bucket: inclusive below when below zero, above when above it. */
    private static int rule(double lower, double upper) {
        boolean lowerInclusive = lower < 0;
        boolean upperInclusive = upper > 0;
        if (lowerInclusive) {
            return upperInclusive ? 3 : 1;
        }
        return upperInclusive ? 0 : 2;
    }

    /**
     * The upper bound of bucket {@code index} in {@code schema}, as Prometheus's {@code getBoundExponential} computes
     * it, the last bucket of finite observations ending at the largest double.
     */
    static double bound(int index, int schema) {
        if (schema < 0) {
            long exponent = (long) index << -schema;
            if (exponent == 1024) {
                return Double.MAX_VALUE;
            }
            return Math.scalb(1.0, (int) Math.max(Math.min(exponent, 2000), -2000));
        }
        double fraction = PromQlHistogramBounds.FRACTIONS[schema][index & ((1 << schema) - 1)];
        int exponent = (index >> schema) + 1;
        if (fraction == 0.5 && exponent == 1025) {
            return Double.MAX_VALUE;
        }
        return Math.scalb(fraction, exponent);
    }
}
