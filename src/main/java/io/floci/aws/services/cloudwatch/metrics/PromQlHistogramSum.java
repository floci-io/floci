package io.floci.aws.services.cloudwatch.metrics;

import java.util.Arrays;

/**
 * A running sum of native histograms with Kahan compensation, as Prometheus's {@code FloatHistogram.KahanAdd} keeps
 * one (Prometheus v3.16, {@code model/histogram/float_histogram.go}): each component, the counts, the sum, the zero
 * bucket's count and each bucket's, has a compensation term beside it. Before two histograms are added their zero
 * buckets are reconciled, the smaller threshold widened to the larger and the buckets it then covers counted in the
 * zero bucket, and the finer schema is reduced to the coarser one, merging the buckets it joins.
 */
final class PromQlHistogramSum {

    private int schema;
    private double zeroThreshold;
    private double zeroCount;
    private double zeroCountC;
    private double count;
    private double countC;
    private double sum;
    private double sumC;
    private int positiveOffset;
    private double[] positive;
    private double[] positiveC;
    private int negativeOffset;
    private double[] negative;
    private double[] negativeC;
    /** The query whose budget the sum's arrays are counted against, and whose clock each addition reads; or null. */
    private PromQlScan scan;
    private long held;

    private PromQlHistogramSum() {
    }

    /** A sum that starts at {@code first}, with no compensation yet, counted against no query. */
    static PromQlHistogramSum of(PromQlHistogram first) {
        return of(first, null);
    }

    /**
     * A sum that starts at {@code first}, its arrays counted against {@code scan} as they grow, until it is finished
     * ({@link #value}, {@link #total}) or {@linkplain #discard discarded}.
     */
    static PromQlHistogramSum of(PromQlHistogram first, PromQlScan scan) {
        PromQlHistogramSum state = new PromQlHistogramSum();
        state.scan = scan;
        state.schema = first.schema();
        state.zeroThreshold = first.zeroThreshold();
        state.zeroCount = first.zeroCount();
        state.count = first.count();
        state.sum = first.sum();
        state.positiveOffset = first.positiveOffset();
        state.positive = first.positiveBuckets().clone();
        state.positiveC = new double[state.positive.length];
        state.negativeOffset = first.negativeOffset();
        state.negative = first.negativeBuckets().clone();
        state.negativeC = new double[state.negative.length];
        state.account();
        return state;
    }

    PromQlHistogramSum copy() {
        PromQlHistogramSum copy = new PromQlHistogramSum();
        copy.scan = scan;
        copy.schema = schema;
        copy.zeroThreshold = zeroThreshold;
        copy.zeroCount = zeroCount;
        copy.zeroCountC = zeroCountC;
        copy.count = count;
        copy.countC = countC;
        copy.sum = sum;
        copy.sumC = sumC;
        copy.positiveOffset = positiveOffset;
        copy.positive = positive.clone();
        copy.positiveC = positiveC.clone();
        copy.negativeOffset = negativeOffset;
        copy.negative = negative.clone();
        copy.negativeC = negativeC.clone();
        copy.account();
        return copy;
    }

    /**
     * Counts what the sum's arrays take against the query, as much more or less as they grew or shrank; an array the
     * sum is about to build is counted before it is, by {@link #reserve}.
     */
    private void account() {
        if (scan == null) {
            return;
        }
        long bytes = 96 + 2L * Double.BYTES * (positive.length + negative.length);
        if (bytes > held) {
            scan.hold(0, bytes - held);
        } else {
            scan.release(0, held - bytes);
        }
        held = bytes;
    }

    /** Counts {@code buckets} more buckets and their compensation before building them. */
    private void reserve(long buckets) {
        if (scan != null) {
            long bytes = 2L * Double.BYTES * buckets;
            scan.hold(0, bytes);
            held += bytes;
        }
    }

    /** Gives back what the sum's arrays were counted at, the sum no longer wanted. */
    void discard() {
        if (scan != null) {
            scan.release(0, held);
            held = 0;
        }
    }

    /** Adds {@code other}, as {@code KahanAdd} does, reading the query's clock first. */
    void add(PromQlHistogram other) {
        if (scan != null) {
            scan.work();
        }
        double[] otherZero = reconcileZeroBuckets(other);
        double[] next = PromQlAggregations.kahanInc(otherZero[0], zeroCount, zeroCountC);
        next = PromQlAggregations.kahanInc(otherZero[1], next[0], next[1]);
        zeroCount = next[0];
        zeroCountC = next[1];
        next = PromQlAggregations.kahanInc(other.count(), count, countC);
        count = next[0];
        countC = next[1];
        next = PromQlAggregations.kahanInc(other.sum(), sum, sumC);
        sum = next[0];
        sumC = next[1];

        int otherSchema = other.schema();
        Buckets otherPositive = new Buckets(other.positiveOffset(), other.positiveBuckets().clone(),
                new double[other.positiveBuckets().length]);
        Buckets otherNegative = new Buckets(other.negativeOffset(), other.negativeBuckets().clone(),
                new double[other.negativeBuckets().length]);
        if (otherSchema < schema) {
            Buckets reducedPositive = reduce(new Buckets(positiveOffset, positive, positiveC), schema - otherSchema);
            Buckets reducedNegative = reduce(new Buckets(negativeOffset, negative, negativeC), schema - otherSchema);
            positiveOffset = reducedPositive.offset;
            positive = reducedPositive.values;
            positiveC = reducedPositive.compensation;
            negativeOffset = reducedNegative.offset;
            negative = reducedNegative.values;
            negativeC = reducedNegative.compensation;
            schema = otherSchema;
        } else if (otherSchema > schema) {
            otherPositive = reduce(otherPositive, otherSchema - schema);
            otherNegative = reduce(otherNegative, otherSchema - schema);
        }
        Buckets addedPositive = addBuckets(new Buckets(positiveOffset, positive, positiveC), otherPositive);
        positiveOffset = addedPositive.offset;
        positive = addedPositive.values;
        positiveC = addedPositive.compensation;
        Buckets addedNegative = addBuckets(new Buckets(negativeOffset, negative, negativeC), otherNegative);
        negativeOffset = addedNegative.offset;
        negative = addedNegative.values;
        negativeC = addedNegative.compensation;
        account();
    }

    /** Multiplies the sum and its compensation by {@code factor}, as {@code Mul} does both. */
    void scale(double factor) {
        zeroCount *= factor;
        zeroCountC *= factor;
        count *= factor;
        countC *= factor;
        sum *= factor;
        sumC *= factor;
        for (int i = 0; i < positive.length; i++) {
            positive[i] *= factor;
            positiveC[i] *= factor;
        }
        for (int i = 0; i < negative.length; i++) {
            negative[i] *= factor;
            negativeC[i] *= factor;
        }
    }

    /** Divides the sum and its compensation by {@code divisor}, as {@code Div} does both. */
    void divide(double divisor) {
        zeroCount /= divisor;
        zeroCountC /= divisor;
        count /= divisor;
        countC /= divisor;
        sum /= divisor;
        sumC /= divisor;
        for (int i = 0; i < positive.length; i++) {
            positive[i] /= divisor;
            positiveC[i] /= divisor;
        }
        for (int i = 0; i < negative.length; i++) {
            negative[i] /= divisor;
            negativeC[i] /= divisor;
        }
    }

    /** Whether a component of the sum is infinite, as {@code HasOverflow} tells. */
    boolean overflows() {
        if (Double.isInfinite(zeroCount) || Double.isInfinite(count) || Double.isInfinite(sum)) {
            return true;
        }
        for (double value : positive) {
            if (Double.isInfinite(value)) {
                return true;
            }
        }
        for (double value : negative) {
            if (Double.isInfinite(value)) {
                return true;
            }
        }
        return false;
    }

    /** The sum without its compensation, the sum then finished. */
    PromQlHistogram value() {
        PromQlHistogram value = new PromQlHistogram(schema, zeroThreshold, zeroCount, count, sum, positiveOffset,
                positive.clone(), negativeOffset, negative.clone());
        discard();
        return value;
    }

    /** The compensation alone, a histogram of the sum's layout. */
    PromQlHistogram compensation() {
        return new PromQlHistogram(schema, zeroThreshold, zeroCountC, countC, sumC, positiveOffset, positiveC.clone(),
                negativeOffset, negativeC.clone());
    }

    /**
     * The sum with its compensation added, as Prometheus finishes a Kahan sum: {@code value.Add(compensation)}, the
     * sum then finished.
     */
    PromQlHistogram total() {
        PromQlHistogram compensation = compensation();
        PromQlHistogramSum total = PromQlHistogramSum.of(value(), scan);
        total.add(compensation);
        return total.value();
    }

    // ---------------------------------------------------------------------------------------------- zero buckets

    /**
     * Reconciles the zero buckets as {@code reconcileZeroBuckets} does: while the thresholds differ, the smaller is
     * widened to the larger, which may widen further to a bucket's far bound. This sum's buckets within its new
     * threshold are counted in its zero bucket and removed; {@code other}'s are only counted, and its buckets within
     * the threshold are skipped as they are added. The other's zero count and its compensation.
     */
    private double[] reconcileZeroBuckets(PromQlHistogram other) {
        double otherZeroCount = other.zeroCount();
        double otherThreshold = other.zeroThreshold();
        double otherZeroCountC = 0;
        while (otherThreshold != zeroThreshold) {
            if (zeroThreshold > otherThreshold) {
                double[] widened = zeroCountForLargerThreshold(other.zeroCount(), 0, other.zeroThreshold(),
                        zeroThreshold, other.schema(), other.positiveOffset(), other.positiveBuckets(), null,
                        other.negativeOffset(), other.negativeBuckets(), null);
                otherZeroCount = widened[0];
                otherThreshold = widened[1];
                otherZeroCountC = widened[2];
            }
            if (otherThreshold > zeroThreshold) {
                double[] widened = zeroCountForLargerThreshold(zeroCount, zeroCountC, zeroThreshold, otherThreshold,
                        schema, positiveOffset, positive, positiveC, negativeOffset, negative, negativeC);
                zeroCount = widened[0];
                zeroThreshold = widened[1];
                zeroCountC = widened[2];
                trimBucketsInZeroBucket();
            }
        }
        return new double[] {otherZeroCount, otherZeroCountC};
    }

    /**
     * The zero count a histogram of zero threshold {@code threshold} has with a threshold of at least
     * {@code largerThreshold}, as {@code zeroCountForLargerThreshold} computes it, with the threshold it ends at and
     * the compensation: the same threshold changes nothing, and a bucket across a larger one with a count widens it to
     * the bucket's far bound.
     */
    static double[] zeroCountForLargerThreshold(double zeroCount, double zeroCountC, double currentThreshold,
                                                double largerThreshold, int schema, int positiveOffset,
                                                double[] positive, double[] positiveC, int negativeOffset,
                                                double[] negative, double[] negativeC) {
        if (largerThreshold == currentThreshold) {
            return new double[] {zeroCount, largerThreshold, zeroCountC};
        }
        double threshold = largerThreshold;
        outer:
        while (true) {
            double[] total = {zeroCount, zeroCountC};
            for (int i = 0; i < positive.length; i++) {
                int index = positiveOffset + i;
                double lower = PromQlHistogram.bound(index - 1, schema);
                double upper = PromQlHistogram.bound(index, schema);
                if (lower >= threshold) {
                    break;
                }
                total = PromQlAggregations.kahanInc(positive[i], total[0], total[1]);
                if (positiveC != null) {
                    total = PromQlAggregations.kahanInc(positiveC[i], total[0], total[1]);
                }
                if (upper > threshold) {
                    if (positive[i] != 0) {
                        threshold = upper;
                    }
                    break;
                }
            }
            for (int i = 0; i < negative.length; i++) {
                int index = negativeOffset + i;
                double lower = -PromQlHistogram.bound(index, schema);
                double upper = -PromQlHistogram.bound(index - 1, schema);
                if (upper <= -threshold) {
                    break;
                }
                total = PromQlAggregations.kahanInc(negative[i], total[0], total[1]);
                if (negativeC != null) {
                    total = PromQlAggregations.kahanInc(negativeC[i], total[0], total[1]);
                }
                if (lower < -threshold) {
                    if (negative[i] != 0) {
                        // The positive buckets were counted against a smaller threshold: start again.
                        threshold = -lower;
                        continue outer;
                    }
                    break;
                }
            }
            return new double[] {total[0], threshold, total[1]};
        }
    }

    /** Removes the buckets within the zero threshold, whose counts the zero bucket now holds. */
    private void trimBucketsInZeroBucket() {
        int positiveWithin = 0;
        while (positiveWithin < positive.length
                && PromQlHistogram.bound(positiveOffset + positiveWithin - 1, schema) < zeroThreshold) {
            positiveWithin++;
        }
        positive = Arrays.copyOfRange(positive, positiveWithin, positive.length);
        positiveC = Arrays.copyOfRange(positiveC, positiveWithin, positiveC.length);
        positiveOffset += positiveWithin;
        int negativeWithin = 0;
        while (negativeWithin < negative.length
                && PromQlHistogram.bound(negativeOffset + negativeWithin - 1, schema) < zeroThreshold) {
            negativeWithin++;
        }
        negative = Arrays.copyOfRange(negative, negativeWithin, negative.length);
        negativeC = Arrays.copyOfRange(negativeC, negativeWithin, negativeC.length);
        negativeOffset += negativeWithin;
    }

    // ---------------------------------------------------------------------------------------------- buckets

    /** Bucket counts from {@code offset} and their compensation. */
    private record Buckets(int offset, double[] values, double[] compensation) {
    }

    /**
     * Buckets at a schema {@code delta} coarser, as {@code kahanReduceResolution} merges them: bucket {@code i} joins
     * bucket {@code ((i - 1) >> delta) + 1}, the first to arrive taken as it is and the others added to it.
     */
    private static Buckets reduce(Buckets origin, int delta) {
        if (origin.values.length == 0) {
            return origin;
        }
        int first = targetIndex(origin.offset, delta);
        int last = targetIndex(origin.offset + origin.values.length - 1, delta);
        double[] values = new double[last - first + 1];
        double[] compensation = new double[values.length];
        int lastTarget = Integer.MIN_VALUE;
        for (int i = 0; i < origin.values.length; i++) {
            int target = targetIndex(origin.offset + i, delta) - first;
            if (target != lastTarget) {
                values[target] = origin.values[i];
                compensation[target] = origin.compensation[i];
                lastTarget = target;
            } else {
                double[] next = PromQlAggregations.kahanInc(origin.values[i], values[target], compensation[target]);
                next = PromQlAggregations.kahanInc(origin.compensation[i], next[0], next[1]);
                values[target] = next[0];
                compensation[target] = next[1];
            }
        }
        return new Buckets(first, values, compensation);
    }

    private static int targetIndex(int index, int delta) {
        return ((index - 1) >> delta) + 1;
    }

    /**
     * {@code other}'s buckets added to {@code into}'s, each with its compensation, as {@code kahanAddBuckets} adds
     * them; other's first buckets within the zero threshold are skipped, the zero bucket already holding them.
     */
    private Buckets addBuckets(Buckets into, Buckets other) {
        int skip = 0;
        while (skip < other.values.length
                && PromQlHistogram.bound(other.offset + skip, schema) <= zeroThreshold) {
            skip++;
        }
        if (skip == other.values.length) {
            return into;
        }
        int otherFirst = other.offset + skip;
        int otherLast = other.offset + other.values.length - 1;
        int first = into.values.length == 0 ? otherFirst : Math.min(into.offset, otherFirst);
        int last = into.values.length == 0 ? otherLast : Math.max(into.offset + into.values.length - 1, otherLast);
        // The buckets between the two histograms' are built too: counted before they are.
        reserve((long) last - first + 1);
        double[] values = new double[last - first + 1];
        double[] compensation = new double[values.length];
        if (into.values.length > 0) {
            System.arraycopy(into.values, 0, values, into.offset - first, into.values.length);
            System.arraycopy(into.compensation, 0, compensation, into.offset - first, into.compensation.length);
        }
        for (int i = skip; i < other.values.length; i++) {
            int target = other.offset + i - first;
            double[] next = PromQlAggregations.kahanInc(other.values[i], values[target], compensation[target]);
            next = PromQlAggregations.kahanInc(other.compensation[i], next[0], next[1]);
            values[target] = next[0];
            compensation[target] = next[1];
        }
        return new Buckets(first, values, compensation);
    }
}
