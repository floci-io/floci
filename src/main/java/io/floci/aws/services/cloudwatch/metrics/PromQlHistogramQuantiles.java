package io.floci.aws.services.cloudwatch.metrics;

import java.util.Arrays;

/**
 * What {@code histogram_quantile}, {@code histogram_fraction}, {@code histogram_stddev} and {@code histogram_stdvar}
 * estimate from a histogram, as Prometheus v3.16 estimates it ({@code promql/quantile.go},
 * {@code promql/functions.go}): from a native histogram's buckets, and from a classic histogram's, the float samples
 * of its {@code le} buckets.
 */
final class PromQlHistogramQuantiles {

    /** The label that holds a classic histogram bucket's upper bound. */
    static final String BUCKET_LABEL = "le";
    /** How close two counts of a classic histogram's buckets are taken as the same, Prometheus's tolerance. */
    private static final double SMALL_DELTA_TOLERANCE = 1e-12;
    private static final String NAN_RESULT = "input to histogram_quantile has NaN observations, result is NaN";
    private static final String NAN_SKEW = "input to histogram_quantile has NaN observations, result is skewed higher";
    private static final String NAN_FRACTION =
            "input to histogram_fraction has NaN observations, which are excluded from all fractions";

    private PromQlHistogramQuantiles() {
    }

    /** An estimate, with the info Prometheus gives about it, null for none. */
    record Estimate(double value, String info) {
    }

    /**
     * A classic histogram's quantile, and when its bucket counts had to be raised to never fall, the lowest and highest
     * bounds raised and the most any was raised by, as Prometheus's {@code BucketQuantile} returns them.
     */
    record ClassicQuantile(double value, boolean forcedMonotonic, double minBucket, double maxBucket,
                           double maxDiff) {
    }

    /**
     * The {@code q}-quantile of a native histogram, as Prometheus's {@code HistogramQuantile} estimates it: the bucket
     * the rank falls in, found from the lowest bucket for a quantile below 0.5 or a NaN sum and from the highest
     * otherwise, and the place in it interpolated exponentially, linearly in the zero bucket, which reaches only to
     * zero when the histogram has buckets on one side only.
     */
    static Estimate quantile(double q, PromQlHistogram histogram) {
        if (q < 0) {
            return new Estimate(Double.NEGATIVE_INFINITY, null);
        }
        if (q > 1) {
            return new Estimate(Double.POSITIVE_INFINITY, null);
        }
        if (histogram.count() == 0 || Double.isNaN(q)) {
            return new Estimate(Double.NaN, null);
        }
        boolean nanSum = Double.isNaN(histogram.sum());
        boolean forward = nanSum || q < 0.5;
        double rank = forward ? q * histogram.count() : (1 - q) * histogram.count();
        int places = histogram.places();
        PromQlHistogram.Bucket bucket = new PromQlHistogram.Bucket(0, 0, 0);
        double count = 0;
        int step = 0;
        for (; step < places; step++) {
            int place = forward ? step : places - 1 - step;
            if (!listed(histogram, place)) {
                continue;
            }
            bucket = histogram.bucketAt(place);
            if (bucket.count() == 0) {
                continue;
            }
            count += bucket.count();
            if (count >= rank) {
                break;
            }
        }
        double lower = bucket.lower();
        double upper = bucket.upper();
        if (lower < 0 && upper > 0) {
            if (histogram.negativeBuckets().length == 0 && histogram.positiveBuckets().length > 0) {
                lower = 0;
            } else if (histogram.positiveBuckets().length == 0 && histogram.negativeBuckets().length > 0) {
                upper = 0;
            }
        }
        if (count > histogram.count()) {
            count = histogram.count();
        }
        if (count < rank) {
            return nanSum ? new Estimate(Double.NaN, NAN_RESULT) : new Estimate(upper, null);
        }
        rank = forward ? rank - (count - bucket.count()) : count - rank;
        String info = null;
        if (nanSum) {
            // The buckets after the one the rank fell in, walked from the lowest as a NaN sum is: NaN observations
            // are in none.
            for (int place = step + 1; place < places; place++) {
                if (listed(histogram, place)) {
                    count += histogram.bucketAt(place).count();
                }
            }
            if (count < histogram.count()) {
                info = NAN_SKEW;
            }
        }
        double fraction = rank / bucket.count();
        if (lower <= 0 && upper >= 0) {
            return new Estimate(lower + (upper - lower) * fraction, info);
        }
        double logLower = PromQlCalls.log2(Math.abs(lower));
        double logUpper = PromQlCalls.log2(Math.abs(upper));
        if (lower > 0) {
            return new Estimate(exp2(logLower + (logUpper - logLower) * fraction), info);
        }
        return new Estimate(-exp2(logUpper + (logLower - logUpper) * (1 - fraction)), info);
    }

    /** Whether Prometheus's iterators list the bucket at {@code place}: the zero bucket only with a count above 0. */
    private static boolean listed(PromQlHistogram histogram, int place) {
        return place != histogram.zeroPlace() || histogram.zeroCount() > 0;
    }

    /**
     * The fraction of a native histogram's observations between {@code lower} and {@code upper}, as Prometheus's
     * {@code HistogramFraction} estimates it: the rank of each bound, interpolated exponentially within its bucket and
     * linearly within the zero bucket, NaN observations, which a NaN sum tells of, counted in no fraction.
     */
    static Estimate fraction(double lower, double upper, PromQlHistogram histogram) {
        if (histogram.count() == 0 || Double.isNaN(lower) || Double.isNaN(upper)) {
            return new Estimate(Double.NaN, null);
        }
        if (lower >= upper) {
            return new Estimate(0, null);
        }
        double count = 0;
        double rank = 0;
        double lowerRank = 0;
        double upperRank = 0;
        boolean lowerSet = false;
        boolean upperSet = false;
        int places = histogram.places();
        int place = 0;
        for (; place < places; place++) {
            if (!listed(histogram, place)) {
                continue;
            }
            PromQlHistogram.Bucket bucket = histogram.bucketAt(place);
            count += bucket.count();
            double bucketLower = bucket.lower();
            double bucketUpper = bucket.upper();
            boolean zeroBucket = false;
            if (bucketLower <= 0 && bucketUpper >= 0) {
                zeroBucket = true;
                if (histogram.negativeBuckets().length == 0 && histogram.positiveBuckets().length > 0) {
                    bucketLower = 0;
                } else if (histogram.positiveBuckets().length == 0 && histogram.negativeBuckets().length > 0) {
                    bucketUpper = 0;
                }
            }
            if (!lowerSet && bucketLower >= lower) {
                lowerRank = rank;
                lowerSet = true;
            }
            if (!upperSet && bucketLower >= upper) {
                upperRank = rank;
                upperSet = true;
            }
            if (lowerSet && upperSet) {
                break;
            }
            if (!lowerSet && bucketLower < lower && bucketUpper > lower) {
                lowerRank = rank + bucket.count() * below(lower, bucketLower, bucketUpper, zeroBucket);
                lowerSet = true;
            }
            if (!upperSet && bucketLower < upper && bucketUpper > upper) {
                upperRank = rank + bucket.count() * below(upper, bucketLower, bucketUpper, zeroBucket);
                upperSet = true;
            }
            if (lowerSet && upperSet) {
                break;
            }
            rank += bucket.count();
        }
        String info = null;
        if (Double.isNaN(histogram.sum())) {
            for (place++; place < places; place++) {
                if (listed(histogram, place)) {
                    count += histogram.bucketAt(place).count();
                }
            }
            if (count < histogram.count()) {
                info = NAN_FRACTION;
            }
        } else {
            count = histogram.count();
        }
        if (!lowerSet || lowerRank > count) {
            lowerRank = count;
        }
        if (!upperSet || upperRank > count) {
            upperRank = count;
        }
        return new Estimate((upperRank - lowerRank) / histogram.count(), info);
    }

    /**
     * The part of a bucket below {@code value}, as Prometheus's {@code FractionBelow} takes it: linearly in the zero
     * bucket, and otherwise by the logarithms of the bounds, for a negative bucket from its upper bound down.
     */
    private static double below(double value, double lower, double upper, boolean linear) {
        if (linear) {
            return (value - lower) / (upper - lower);
        }
        double logLower = PromQlCalls.log2(Math.abs(lower));
        double logUpper = PromQlCalls.log2(Math.abs(upper));
        double logValue = PromQlCalls.log2(Math.abs(value));
        if (value > 0) {
            return (logValue - logLower) / (logUpper - logLower);
        }
        return 1 - (logValue - logUpper) / (logLower - logUpper);
    }

    /**
     * The variance of a native histogram's observations, as Prometheus's {@code histogramVariance} estimates it: each
     * bucket's observations taken at the geometric mean of its bounds, the zero bucket's at zero, their squared
     * distances from the mean summed with Kahan's compensation.
     */
    static double variance(PromQlHistogram histogram) {
        double mean = histogram.sum() / histogram.count();
        double[] variance = {0, 0};
        histogram.forEachBucket((rule, lower, upper, count) -> {
            double value;
            if (lower <= 0 && upper >= 0) {
                value = 0;
            } else {
                value = Math.sqrt(upper * lower);
                if (upper < 0) {
                    value = -value;
                }
            }
            double delta = value - mean;
            double[] next = PromQlAggregations.kahanInc(count * delta * delta, variance[0], variance[1]);
            variance[0] = next[0];
            variance[1] = next[1];
        });
        return (variance[0] + variance[1]) / histogram.count();
    }

    /**
     * The {@code q}-quantile of a classic histogram's first {@code size} buckets, their upper {@code bounds} and their
     * cumulative {@code counts}, as Prometheus's {@code BucketQuantile} estimates it: the buckets sorted by bound, ones
     * of the same bound added together, and the counts raised where they fall; then the rank interpolated linearly in
     * the bucket it falls in, the lowest bucket starting at zero. NaN without a {@code +Inf} bucket or two buckets.
     * The arrays are sorted in place.
     */
    static ClassicQuantile bucketQuantile(double q, double[] bounds, double[] counts, int size) {
        if (Double.isNaN(q)) {
            return new ClassicQuantile(Double.NaN, false, 0, 0, 0);
        }
        if (q < 0) {
            return new ClassicQuantile(Double.NEGATIVE_INFINITY, false, 0, 0, 0);
        }
        if (q > 1) {
            return new ClassicQuantile(Double.POSITIVE_INFINITY, false, 0, 0, 0);
        }
        if (size == 0) {
            return new ClassicQuantile(Double.NaN, false, 0, 0, 0);
        }
        sort(bounds, counts, size);
        if (bounds[size - 1] != Double.POSITIVE_INFINITY) {
            return new ClassicQuantile(Double.NaN, false, 0, 0, 0);
        }
        int n = coalesce(bounds, counts, size);
        // Raised to never fall, and a count within the tolerance of the one before taken as it.
        boolean forced = false;
        double minBucket = Double.POSITIVE_INFINITY;
        double maxBucket = Double.NEGATIVE_INFINITY;
        double maxDiff = 0;
        double previous = counts[0];
        for (int i = 1; i < n; i++) {
            double current = counts[i];
            if (current == previous) {
                continue;
            }
            if (almostEqual(previous, current)) {
                counts[i] = previous;
                continue;
            }
            if (current < previous) {
                counts[i] = previous;
                forced = true;
                if (bounds[i] < minBucket) {
                    minBucket = bounds[i];
                }
                if (bounds[i] > maxBucket) {
                    maxBucket = bounds[i];
                }
                if (previous - current > maxDiff) {
                    maxDiff = previous - current;
                }
                continue;
            }
            previous = current;
        }
        double observations = counts[n - 1];
        if (n < 2 || observations == 0) {
            return new ClassicQuantile(Double.NaN, forced, minBucket, maxBucket, maxDiff);
        }
        double rank = q * observations;
        // Go's sort.Search over all but the +Inf bucket: the first whose count reaches the rank.
        int from = 0;
        int to = n - 1;
        while (from < to) {
            int middle = (from + to) >>> 1;
            if (counts[middle] >= rank) {
                to = middle;
            } else {
                from = middle + 1;
            }
        }
        int b = from;
        double quantile;
        if (b == n - 1) {
            quantile = bounds[n - 2];
        } else if (b == 0 && bounds[0] <= 0) {
            quantile = bounds[0];
        } else {
            double start = 0;
            double count = counts[b];
            if (b > 0) {
                start = bounds[b - 1];
                count -= counts[b - 1];
                rank -= counts[b - 1];
            }
            quantile = start + (bounds[b] - start) * (rank / count);
        }
        return new ClassicQuantile(quantile, forced, minBucket, maxBucket, maxDiff);
    }

    /**
     * The fraction of a classic histogram's observations between {@code lower} and {@code upper}, as Prometheus's
     * {@code BucketFraction} estimates it: the buckets sorted and added together as for a quantile, and the rank of
     * each bound interpolated linearly in its bucket, the lowest bucket starting at zero, or below it, where it has no
     * start, at its count. NaN without a {@code +Inf} bucket or observations. The arrays are sorted in place.
     */
    static double bucketFraction(double lower, double upper, double[] bounds, double[] counts, int size) {
        if (size == 0) {
            return Double.NaN;
        }
        sort(bounds, counts, size);
        if (bounds[size - 1] != Double.POSITIVE_INFINITY) {
            return Double.NaN;
        }
        int n = coalesce(bounds, counts, size);
        double count = counts[n - 1];
        if (count == 0 || Double.isNaN(lower) || Double.isNaN(upper)) {
            return Double.NaN;
        }
        if (lower >= upper) {
            return 0;
        }
        double rank = 0;
        double lowerRank = 0;
        double upperRank = 0;
        boolean lowerSet = false;
        boolean upperSet = false;
        double lowerBound = bounds[0] <= 0 ? Double.NEGATIVE_INFINITY : 0;
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                lowerBound = bounds[i - 1];
            }
            double upperBound = bounds[i];
            if (!lowerSet && lowerBound >= lower) {
                lowerRank = rank;
                lowerSet = true;
            }
            if (!upperSet && lowerBound >= upper) {
                upperRank = rank;
                upperSet = true;
            }
            if (lowerSet && upperSet) {
                break;
            }
            if (!lowerSet && lowerBound < lower && upperBound > lower) {
                lowerRank = linear(lower, lowerBound, upperBound, rank, counts[i]);
                lowerSet = true;
            }
            if (!upperSet && lowerBound < upper && upperBound > upper) {
                upperRank = linear(upper, lowerBound, upperBound, rank, counts[i]);
                upperSet = true;
            }
            if (lowerSet && upperSet) {
                break;
            }
            rank = counts[i];
        }
        if (!lowerSet || lowerRank > count) {
            lowerRank = count;
        }
        if (!upperSet || upperRank > count) {
            upperRank = count;
        }
        return (upperRank - lowerRank) / count;
    }

    /** The rank of {@code value} in a classic bucket, interpolated from the rank below it to its cumulative count. */
    private static double linear(double value, double lowerBound, double upperBound, double rank, double count) {
        if (lowerBound == Double.NEGATIVE_INFINITY) {
            return count;
        }
        return rank + (count - rank) * (value - lowerBound) / (upperBound - lowerBound);
    }

    /** Sorts the first {@code size} buckets by bound, as Go's {@code <} orders them. */
    private static void sort(double[] bounds, double[] counts, int size) {
        Integer[] order = new Integer[size];
        for (int i = 0; i < size; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (left, right) -> bounds[left] < bounds[right] ? -1 : bounds[left] > bounds[right] ? 1 : 0);
        double[] sortedBounds = new double[size];
        double[] sortedCounts = new double[size];
        for (int i = 0; i < size; i++) {
            sortedBounds[i] = bounds[order[i]];
            sortedCounts[i] = counts[order[i]];
        }
        System.arraycopy(sortedBounds, 0, bounds, 0, size);
        System.arraycopy(sortedCounts, 0, counts, 0, size);
    }

    /** Adds sorted buckets of the same bound together, as Prometheus's {@code coalesceBuckets}; how many are left. */
    private static int coalesce(double[] bounds, double[] counts, int size) {
        int last = 0;
        for (int i = 1; i < size; i++) {
            if (bounds[i] == bounds[last]) {
                counts[last] += counts[i];
            } else {
                last++;
                bounds[last] = bounds[i];
                counts[last] = counts[i];
            }
        }
        return last + 1;
    }

    /** Whether two counts are within Prometheus's tolerance of each other, as its {@code almost.Equal} tells. */
    private static boolean almostEqual(double a, double b) {
        if (Double.isNaN(a) && Double.isNaN(b) || a == b) {
            return true;
        }
        double absSum = Math.abs(a) + Math.abs(b);
        double diff = Math.abs(a - b);
        if (a == 0 || b == 0 || absSum < Double.MIN_NORMAL) {
            return diff < SMALL_DELTA_TOLERANCE * Double.MIN_NORMAL;
        }
        return diff / Math.min(absSum, Double.MAX_VALUE) < SMALL_DELTA_TOLERANCE;
    }

    /**
     * Go's {@code math.Exp2}: {@code x} split into an integer and a remainder within a half, and two to the remainder
     * computed as Go computes it, then scaled by two to the integer.
     */
    static double exp2(double x) {
        final double ln2Hi = 6.93147180369123816490e-01;
        final double ln2Lo = 1.90821492927058770002e-10;
        if (Double.isNaN(x) || x == Double.POSITIVE_INFINITY) {
            return x;
        }
        if (x == Double.NEGATIVE_INFINITY) {
            return 0;
        }
        if (x > 1.0239999999999999e+03) {
            return Double.POSITIVE_INFINITY;
        }
        if (x < -1.0740e+03) {
            return 0;
        }
        int k = x > 0 ? (int) (x + 0.5) : x < 0 ? (int) (x - 0.5) : 0;
        double t = x - k;
        double hi = t * ln2Hi;
        double lo = -t * ln2Lo;
        double r = hi - lo;
        double rr = r * r;
        double c = r - rr * (1.66666666666666657415e-01 + rr * (-2.77777777770155933842e-03
                + rr * (6.61375632143793436117e-05 + rr * (-1.65339022054652515390e-06
                + rr * 4.13813679705723846039e-08))));
        double y = 1 - ((lo - (r * c) / (2 - c)) - hi);
        return Math.scalb(y, k);
    }

    /**
     * A bucket bound as Go's {@code strconv.ParseFloat} reads one: decimal or hexadecimal, digits optionally split by
     * underscores, or {@code Inf}, {@code Infinity} or {@code NaN} in any case, a sign only before a number or an
     * infinity. Null for what it refuses, a value past a double's range too.
     */
    static Double parseGoFloat(String text) {
        int length = text.length();
        if (length == 0) {
            return null;
        }
        int signed = text.charAt(0) == '+' || text.charAt(0) == '-' ? 1 : 0;
        String word = asciiLower(text.substring(signed));
        if ("inf".equals(word) || "infinity".equals(word)) {
            return text.charAt(0) == '-' ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        if (signed == 0 && "nan".equals(word)) {
            return Double.NaN;
        }
        int i = signed;
        boolean hex = i + 2 < length && text.charAt(i) == '0' && (text.charAt(i + 1) | 0x20) == 'x';
        if (hex) {
            i += 2;
        }
        boolean underscores = false;
        boolean sawDot = false;
        boolean sawDigits = false;
        for (; i < length; i++) {
            char c = text.charAt(i);
            if (c == '_') {
                underscores = true;
            } else if (c == '.' && !sawDot) {
                sawDot = true;
            } else if (c >= '0' && c <= '9' || hex && (c | 0x20) >= 'a' && (c | 0x20) <= 'f') {
                sawDigits = true;
            } else {
                break;
            }
        }
        if (!sawDigits) {
            return null;
        }
        if (i < length && (text.charAt(i) | 0x20) == (hex ? 'p' : 'e')) {
            i++;
            if (i < length && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
                i++;
            }
            if (i >= length || text.charAt(i) < '0' || text.charAt(i) > '9') {
                return null;
            }
            for (; i < length && (text.charAt(i) >= '0' && text.charAt(i) <= '9' || text.charAt(i) == '_'); i++) {
                underscores |= text.charAt(i) == '_';
            }
        } else if (hex) {
            // A hexadecimal mantissa needs a 'p' exponent.
            return null;
        }
        if (i != length || underscores && !underscoresBetweenDigits(text)) {
            return null;
        }
        double value;
        try {
            value = Double.parseDouble(text.replace("_", ""));
        } catch (NumberFormatException e) {
            return null;
        }
        return Double.isInfinite(value) ? null : value;
    }

    /**
     * Whether each underscore of a number sits between digits, or between a base prefix and a digit, as Go's
     * {@code underscoreOK} allows them.
     */
    private static boolean underscoresBetweenDigits(String text) {
        int i = text.charAt(0) == '+' || text.charAt(0) == '-' ? 1 : 0;
        char saw = '^';
        boolean hex = false;
        if (text.length() - i >= 2 && text.charAt(i) == '0' && "box".indexOf(text.charAt(i + 1) | 0x20) >= 0) {
            hex = (text.charAt(i + 1) | 0x20) == 'x';
            saw = '0';
            i += 2;
        }
        for (; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9' || hex && (c | 0x20) >= 'a' && (c | 0x20) <= 'f') {
                saw = '0';
            } else if (c == '_') {
                if (saw != '0') {
                    return false;
                }
                saw = '_';
            } else if (saw == '_') {
                return false;
            } else {
                saw = '!';
            }
        }
        return saw != '_';
    }

    /** ASCII letters lowered and nothing else, as Go compares the words of a special float. */
    private static String asciiLower(String text) {
        StringBuilder lowered = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            lowered.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return lowered.toString();
    }
}
