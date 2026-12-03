package io.floci.aws.services.cloudwatch.metrics;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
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
        if (positiveBuckets == null || negativeBuckets == null
                || beyondInfinity(positiveStart[0], positiveBuckets, schema)
                || beyondInfinity(negativeStart[0], negativeBuckets, schema)) {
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

    /**
     * Whether buckets reach past the bucket of infinite observations, {@code (MaxFloat64, +Inf]}, whose bounds no
     * double holds: Floci takes such a point as carrying no sample.
     */
    private static boolean beyondInfinity(int offset, double[] buckets, int schema) {
        long highest = schema >= 0 ? (1024L << schema) + 1 : (1024L >> -schema) + 1;
        return buckets.length > 0 && (long) offset + buckets.length - 1 > highest;
    }

    private static long shifted(long index, int distance) {
        return distance >= Long.SIZE - 1 ? (index < 0 ? -1 : 0) : index >> distance;
    }

    int schema() {
        return schema;
    }

    int positiveOffset() {
        return positiveOffset;
    }

    /** The positive bucket counts from {@link #positiveOffset}, not to be changed. */
    double[] positiveBuckets() {
        return positive;
    }

    int negativeOffset() {
        return negativeOffset;
    }

    /** The negative bucket counts from {@link #negativeOffset}, not to be changed. */
    double[] negativeBuckets() {
        return negative;
    }

    // ---------------------------------------------------------------------------------------------- arithmetic

    /** Each component times {@code factor}, as Prometheus's {@code Mul} does. */
    PromQlHistogram scaled(double factor) {
        double[] scaledPositive = positive.clone();
        for (int i = 0; i < scaledPositive.length; i++) {
            scaledPositive[i] *= factor;
        }
        double[] scaledNegative = negative.clone();
        for (int i = 0; i < scaledNegative.length; i++) {
            scaledNegative[i] *= factor;
        }
        return new PromQlHistogram(schema, zeroThreshold, zeroCount * factor, count * factor, sum * factor,
                positiveOffset, scaledPositive, negativeOffset, scaledNegative);
    }

    /** Each component over {@code divisor}, as Prometheus's {@code Div} does: by zero, the buckets are dropped. */
    PromQlHistogram divided(double divisor) {
        if (divisor == 0) {
            return new PromQlHistogram(schema, zeroThreshold, zeroCount / divisor, count / divisor, sum / divisor,
                    0, new double[0], 0, new double[0]);
        }
        double[] dividedPositive = positive.clone();
        for (int i = 0; i < dividedPositive.length; i++) {
            dividedPositive[i] /= divisor;
        }
        double[] dividedNegative = negative.clone();
        for (int i = 0; i < dividedNegative.length; i++) {
            dividedNegative[i] /= divisor;
        }
        return new PromQlHistogram(schema, zeroThreshold, zeroCount / divisor, count / divisor, sum / divisor,
                positiveOffset, dividedPositive, negativeOffset, dividedNegative);
    }

    /** This histogram and {@code other} added, as Prometheus's {@code Add} adds them ({@link PromQlHistogramSum}). */
    PromQlHistogram plus(PromQlHistogram other) {
        return plus(other, null);
    }

    /** As {@link #plus(PromQlHistogram)}, the arrays it builds counted against {@code scan}, when not null. */
    PromQlHistogram plus(PromQlHistogram other, PromQlScan scan) {
        PromQlHistogramSum sum = PromQlHistogramSum.of(this, scan);
        sum.add(other);
        return sum.value();
    }

    /** {@code other} taken from this histogram, as Prometheus's {@code Sub} does: its negation added. */
    PromQlHistogram minus(PromQlHistogram other, PromQlScan scan) {
        return plus(other.scaled(-1), scan);
    }

    /**
     * The histogram at a schema no finer than {@code target}, as Prometheus's {@code CopyToSchema} reduces one: bucket
     * {@code i} added into bucket {@code ((i - 1) >> delta) + 1}.
     */
    PromQlHistogram atSchema(int target) {
        if (target >= schema) {
            return this;
        }
        int delta = schema - target;
        int[] positiveStart = {positiveOffset};
        double[] reducedPositive = reduced(positiveOffset, positive, delta, positiveStart);
        int[] negativeStart = {negativeOffset};
        double[] reducedNegative = reduced(negativeOffset, negative, delta, negativeStart);
        return new PromQlHistogram(target, zeroThreshold, zeroCount, count, sum, positiveStart[0], reducedPositive,
                negativeStart[0], reducedNegative);
    }

    private static double[] reduced(int offset, double[] buckets, int delta, int[] start) {
        if (buckets.length == 0) {
            return buckets;
        }
        int first = ((offset - 1) >> delta) + 1;
        int last = ((offset + buckets.length - 2) >> delta) + 1;
        double[] reduced = new double[last - first + 1];
        for (int i = 0; i < buckets.length; i++) {
            reduced[((offset + i - 1) >> delta) + 1 - first] += buckets[i];
        }
        start[0] = first;
        return reduced;
    }

    /**
     * Whether this histogram follows a counter reset since {@code previous}, as Prometheus's {@code DetectReset} tells
     * (a histogram here has no counter reset hint): a smaller count, a finer schema, a smaller zero threshold, a zero
     * bucket that cannot hold or holds less than the previous one would at this threshold, or a bucket, at this
     * schema and above the zero threshold, holding less than it held.
     */
    boolean resetSince(PromQlHistogram previous) {
        return resetSince(previous, null);
    }

    /** As {@link #resetSince(PromQlHistogram)}, the previous buckets merged to this schema counted against scan. */
    boolean resetSince(PromQlHistogram previous, PromQlScan scan) {
        if (count < previous.count || schema > previous.schema || zeroThreshold < previous.zeroThreshold) {
            return true;
        }
        double[] widened = PromQlHistogramSum.zeroCountForLargerThreshold(previous.zeroCount, 0,
                previous.zeroThreshold, zeroThreshold, previous.schema, previous.positiveOffset, previous.positive,
                null, previous.negativeOffset, previous.negative, null);
        if (widened[1] != zeroThreshold || zeroCount < widened[0]) {
            return true;
        }
        long held = previous.schema > schema ? previous.bytes() : 0;
        if (scan != null) {
            scan.hold(0, held);
        }
        try {
            PromQlHistogram coarse = previous.atSchema(schema);
            return bucketsReset(positiveOffset, positive, coarse.positiveOffset, coarse.positive)
                    || bucketsReset(negativeOffset, negative, coarse.negativeOffset, coarse.negative);
        } finally {
            if (scan != null) {
                scan.release(0, held);
            }
        }
    }

    /**
     * Whether a bucket of {@code previous}, both at this schema and past their first buckets within the zero
     * threshold, holds more than this side's bucket at its index, or holds a count this side has no bucket for, as
     * Prometheus's {@code detectReset} walks them.
     */
    private boolean bucketsReset(int offset, double[] buckets, int previousOffset, double[] previous) {
        int from = leadingWithin(offset, buckets);
        int previousFrom = leadingWithin(previousOffset, previous);
        for (int i = previousFrom; i < previous.length; i++) {
            long index = (long) previousOffset + i;
            long at = index - offset;
            boolean present = at >= from && at < buckets.length;
            if (present ? buckets[(int) at] < previous[i] : previous[i] != 0) {
                return true;
            }
        }
        return false;
    }

    /** How many leading buckets have their bound away from zero within the zero threshold. */
    private int leadingWithin(int offset, double[] buckets) {
        int within = 0;
        while (within < buckets.length && bound(offset + within, schema) <= zeroThreshold) {
            within++;
        }
        return within;
    }

    /**
     * Whether {@code other} is the same histogram, as Prometheus's {@code Equals} compares them: the same schema and
     * zero threshold, counts and sum of the same bits, and the same buckets, laid out alike, of the same bits.
     */
    boolean sameAs(PromQlHistogram other) {
        return schema == other.schema && zeroThreshold == other.zeroThreshold
                && Double.doubleToRawLongBits(count) == Double.doubleToRawLongBits(other.count)
                && Double.doubleToRawLongBits(sum) == Double.doubleToRawLongBits(other.sum)
                && Double.doubleToRawLongBits(zeroCount) == Double.doubleToRawLongBits(other.zeroCount)
                && sameBuckets(positiveOffset, positive, other.positiveOffset, other.positive)
                && sameBuckets(negativeOffset, negative, other.negativeOffset, other.negative);
    }

    private static boolean sameBuckets(int offset, double[] buckets, int otherOffset, double[] otherBuckets) {
        if (buckets.length != otherBuckets.length || buckets.length > 0 && offset != otherOffset) {
            return false;
        }
        for (int i = 0; i < buckets.length; i++) {
            if (Double.doubleToRawLongBits(buckets[i]) != Double.doubleToRawLongBits(otherBuckets[i])) {
                return false;
            }
        }
        return true;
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
        BucketVisitor append = (rule, lower, upper, bucketCount) -> text.append(", ")
                .append(rule == 1 || rule == 3 ? '[' : '(').append(goG(lower)).append(',').append(goG(upper))
                .append(rule == 0 || rule == 3 ? ']' : ')').append(':').append(goG(bucketCount));
        // As String writes them: a zero bucket of any count but zero, where the API lists only one above zero.
        forEachBucket(append, zeroCount != 0);
        return text.append('}').toString();
    }

    /**
     * A double as Go's {@code %g} writes it at its shortest: plain digits, or with an exponent of at least two digits
     * when the exponent is below -4 or reaches the digits' precision, 6 or fewer.
     */
    static String goG(double value) {
        return goG(value, 0);
    }

    /**
     * A double as Go's {@code %.<precision>g} writes it, rounded half to even to that many significant digits, or at
     * its shortest for a precision of 0: plain digits, or with an exponent of at least two digits when the exponent is
     * below -4 or reaches the precision (6 at the shortest), which is the count of digits instead when there are fewer
     * and they reach the point.
     */
    static String goG(double value, int precision) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "+Inf" : "-Inf";
        }
        if (value == 0) {
            return 1 / value < 0 ? "-0" : "0";
        }
        BigDecimal decimal = (precision == 0 ? PromQlCalls.shortest(Math.abs(value))
                : new BigDecimal(Math.abs(value)).round(new MathContext(precision, RoundingMode.HALF_EVEN)))
                .stripTrailingZeros();
        String digits = decimal.unscaledValue().toString();
        int pointAt = digits.length() - decimal.scale();
        int exponent = pointAt - 1;
        int limit = precision == 0 ? 6 : precision;
        if (limit > digits.length() && digits.length() >= pointAt) {
            limit = digits.length();
        }
        if (exponent < -4 || exponent >= limit) {
            return PromQlCalls.exponential(value < 0, digits, exponent);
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
        forEachBucket(visitor, zeroCount > 0);
    }

    private void forEachBucket(BucketVisitor visitor, boolean withZeroBucket) {
        for (int place = 0; place < places(); place++) {
            Bucket bucket = bucketAt(place);
            if (place == zeroPlace() ? withZeroBucket : bucket.count() != 0) {
                visitor.bucket(place == zeroPlace() ? 3 : rule(bucket.lower(), bucket.upper()), bucket.lower(),
                        bucket.upper(), bucket.count());
            }
        }
    }

    /** A bucket as Prometheus's bucket iterators give it: its bounds and its count. */
    record Bucket(double lower, double upper, double count) {
    }

    /** How many places {@link #bucketAt} has: one for each negative bucket, the zero bucket, and each positive one. */
    int places() {
        return negative.length + 1 + positive.length;
    }

    /** The place of the zero bucket, which Prometheus's iterators list only when its count is above zero. */
    int zeroPlace() {
        return negative.length;
    }

    /**
     * The bucket at {@code place}, lowest bounds first, as Prometheus's {@code AllBucketIterator} lists them: the
     * negative buckets, the zero bucket, then the positive buckets, a bound within the zero threshold moved to it.
     */
    Bucket bucketAt(int place) {
        if (place < negative.length) {
            int i = negative.length - 1 - place;
            int index = negativeOffset + i;
            double upper = -bound(index - 1, schema);
            if (upper < 0 && upper > -zeroThreshold) {
                upper = -zeroThreshold;
            }
            return new Bucket(-bound(index, schema), upper, negative[i]);
        }
        if (place == negative.length) {
            return new Bucket(-zeroThreshold, zeroThreshold, zeroCount);
        }
        int i = place - negative.length - 1;
        int index = positiveOffset + i;
        double lower = bound(index - 1, schema);
        if (lower > 0 && lower < zeroThreshold) {
            lower = zeroThreshold;
        }
        return new Bucket(lower, bound(index, schema), positive[i]);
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
