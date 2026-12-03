package io.floci.aws.services.cloudwatch.metrics;

/**
 * An OTLP explicit-bucket histogram data point as a native exponential histogram, as the guide's "How CloudWatch
 * stores histogram metrics" says CloudWatch converts one at ingestion: the count and the sum are kept exactly, and the
 * count of each source bucket is placed in the exponential buckets that cover its range, weighted by how the density
 * of observations compares with the neighboring buckets rather than spread evenly. The guide does not give the
 * algorithm, so this is Floci's:
 * <ul>
 *   <li>Within a delta data point's source bucket the density runs linearly from its lower edge to its upper edge,
 *   each edge's density the mean of the two buckets it divides, or the bucket's own at the histogram's ends, so a
 *   denser neighbor draws observations toward it.</li>
 *   <li>A data point of any other temporality has its buckets spread evenly, as {@code histogram_quantile} assumes of
 *   a classic histogram's, and its minimum and maximum are not read. The guide's "Querying histogram metrics" reads a
 *   cumulative histogram's growth with {@code rate}, which finds a counter reset wherever a bucket falls, and a
 *   bucket weighted by its neighbors, or reaching a maximum, gives up observations from part of its range as they
 *   grow, though no observation was lost.</li>
 *   <li>The unbounded lowest bucket of a delta data point reaches down to its minimum when it records one. Otherwise
 *   the lowest bucket reaches down to zero when its bound is above zero, as {@code histogram_quantile} assumes of a
 *   classic histogram, and is held at its bound when that is not above zero. The unbounded highest bucket of a delta
 *   data point reaches up to its maximum when it records one; otherwise it is held just above its bound, where
 *   Prometheus's estimate of a quantile in it lies.</li>
 *   <li>A source bucket that reaches zero becomes the zero bucket, whose threshold is its other bound, the nearer one
 *   for a bucket across zero, so a quantile within it is interpolated linearly from zero, as Prometheus interpolates
 *   one in a classic histogram's lowest bucket.</li>
 *   <li>The schema is the finest, at most 8, that covers the source buckets in at most 160 exponential buckets, the
 *   OpenTelemetry SDKs' default size of an exponential histogram. The schema, the zero bucket and the buckets laid out
 *   depend on the bounds alone, and on a delta data point's minimum and maximum, never on the counts, so a cumulative
 *   series with fixed bounds keeps them from one data point to the next.</li>
 * </ul>
 */
final class PromQlExplicitHistogram {

    /** At most how many buckets a converted histogram has but its zero bucket, as an OpenTelemetry SDK's default. */
    static final int MAX_BUCKETS = 160;

    private PromQlExplicitHistogram() {
    }

    /**
     * The native histogram of an explicit-bucket data point with {@code count} observations summing to {@code sum},
     * {@code counts} in the buckets {@code bounds} divide, and the {@code min} and {@code max} it records, NaN when it
     * records none, {@code delta} if its temporality is delta. Null when the buckets are not ones OTLP allows: bounds
     * that are not finite and strictly increasing, or counts that are neither one more than the bounds nor none.
     */
    static PromQlHistogram convert(double count, double sum, double[] bounds, double[] counts, double min, double max,
                                   boolean delta) {
        if (!valid(bounds, counts)) {
            return null;
        }
        double least = delta ? min : Double.NaN;
        double most = delta ? max : Double.NaN;
        int n = counts.length;
        if (n == 0 || n == 1 && !(Double.isFinite(least) && Double.isFinite(most) && least <= most)) {
            return new PromQlHistogram(0, PromQlHistogram.OTLP_ZERO_THRESHOLD, 0, count, sum, 0, new double[0], 0,
                    new double[0]);
        }
        double[] lower = new double[n];
        double[] upper = new double[n];
        if (n == 1) {
            lower[0] = least;
            upper[0] = most;
        } else {
            for (int i = 0; i < n; i++) {
                lower[i] = i == 0 ? lowest(bounds[0], least) : bounds[i - 1];
                upper[i] = i == n - 1 ? highest(bounds[n - 2], most) : bounds[i];
            }
            if (upper[n - 1] == bounds[n - 2]) {
                lower[n - 1] = Math.nextUp(bounds[n - 2]);
                upper[n - 1] = lower[n - 1];
            }
        }
        double zero = zeroThreshold(lower, upper);
        Extent extent = new Extent(lower, upper, zero);
        Layout layout = null;
        for (int schema = PromQlHistogram.MAX_SCHEMA; schema >= PromQlHistogram.MIN_SCHEMA; schema--) {
            layout = new Layout(extent, zero, schema);
            if (layout.size() <= MAX_BUCKETS) {
                break;
            }
        }
        Placement placement = new Placement(layout);
        for (int i = 0; i < n; i++) {
            if (counts[i] == 0) {
                continue;
            }
            if (lower[i] == upper[i]) {
                placement.add(lower[i], counts[i]);
            } else {
                double left = delta ? edge(lower, upper, counts, i, i - 1) : 1;
                double right = delta ? edge(lower, upper, counts, i, i + 1) : 1;
                placement.spread(lower[i], upper[i], counts[i], left, right);
            }
        }
        return new PromQlHistogram(layout.schema, zero, placement.zero, count, sum, layout.positiveLow,
                placement.positive, layout.negativeLow, placement.negative);
    }

    private static boolean valid(double[] bounds, double[] counts) {
        if (counts.length != 0 && counts.length != bounds.length + 1) {
            return false;
        }
        for (int i = 0; i < bounds.length; i++) {
            if (!Double.isFinite(bounds[i]) || i > 0 && !(bounds[i] > bounds[i - 1])) {
                return false;
            }
        }
        return true;
    }

    private static double lowest(double bound, double min) {
        if (Double.isFinite(min) && min <= bound) {
            return min;
        }
        return bound > 0 ? 0 : bound;
    }

    private static double highest(double bound, double max) {
        return Double.isFinite(max) && max > bound ? max : bound;
    }

    /**
     * The zero bucket's threshold: Prometheus's own for OTLP, widened to the other bound of each source bucket that
     * reaches zero, the nearer one for a bucket on both sides of it.
     */
    private static double zeroThreshold(double[] lower, double[] upper) {
        double zero = PromQlHistogram.OTLP_ZERO_THRESHOLD;
        for (int i = 0; i < lower.length; i++) {
            if (lower[i] == upper[i] || lower[i] > 0 || upper[i] < 0) {
                continue;
            }
            double reach;
            if (lower[i] < 0 && upper[i] > 0) {
                reach = Math.min(-lower[i], upper[i]);
            } else {
                reach = lower[i] == 0 ? upper[i] : -lower[i];
            }
            zero = Math.max(zero, reach);
        }
        return zero;
    }

    /**
     * The density at the edge source bucket {@code i} shares with {@code neighbor}: the mean of the two buckets'
     * densities, or its own at the histogram's ends and beside a bucket held at a point. A density is taken over half a
     * bucket's length, which a double holds for any finite bounds, as only the ratio of two edges is read.
     */
    private static double edge(double[] lower, double[] upper, double[] counts, int i, int neighbor) {
        double own = counts[i] / halfLength(lower[i], upper[i]);
        if (neighbor < 0 || neighbor >= counts.length || lower[neighbor] == upper[neighbor]) {
            return own;
        }
        return (own + counts[neighbor] / halfLength(lower[neighbor], upper[neighbor])) / 2;
    }

    /** Half the length of {@code [from, to]}, which a double holds even when the length does not fit in one. */
    private static double halfLength(double from, double to) {
        return to / 2 - from / 2;
    }

    /** Where {@code x} lies in {@code [from, to]}, from 0 to 1, a length past the largest double taken by halves. */
    private static double position(double x, double from, double to) {
        double width = to - from;
        return Double.isInfinite(width) ? (x / 2 - from / 2) / halfLength(from, to) : (x - from) / width;
    }

    /**
     * The index of the bucket of {@code schema} holding {@code magnitude}, a bucket holding the magnitudes above the
     * bound below it up to its own: the first whose bound is not below it.
     */
    static int index(double magnitude, int schema) {
        double estimate = Math.ceil(Math.scalb(PromQlCalls.log2(magnitude), schema));
        int index = (int) Math.max(Math.min(estimate, 1 << 20), -(1 << 20));
        while (PromQlHistogram.bound(index - 1, schema) >= magnitude) {
            index--;
        }
        while (PromQlHistogram.bound(index, schema) < magnitude) {
            index++;
        }
        return index;
    }

    /**
     * How far the source buckets reach on each side of the zero bucket, as magnitudes: the lowest a spread bucket
     * reaches above, the lowest a bucket held at a point is at, and the highest either reaches.
     */
    private static final class Extent {

        private double positiveAbove = Double.POSITIVE_INFINITY;
        private double positiveAt = Double.POSITIVE_INFINITY;
        private double positiveTo = Double.NEGATIVE_INFINITY;
        private double negativeAbove = Double.POSITIVE_INFINITY;
        private double negativeAt = Double.POSITIVE_INFINITY;
        private double negativeTo = Double.NEGATIVE_INFINITY;

        Extent(double[] lower, double[] upper, double zero) {
            for (int i = 0; i < lower.length; i++) {
                if (lower[i] == upper[i]) {
                    if (lower[i] > zero) {
                        positiveAt = Math.min(positiveAt, lower[i]);
                        positiveTo = Math.max(positiveTo, lower[i]);
                    } else if (lower[i] < -zero) {
                        negativeAt = Math.min(negativeAt, -lower[i]);
                        negativeTo = Math.max(negativeTo, -lower[i]);
                    }
                    continue;
                }
                if (upper[i] > zero) {
                    positiveAbove = Math.min(positiveAbove, Math.max(lower[i], zero));
                    positiveTo = Math.max(positiveTo, upper[i]);
                }
                if (lower[i] < -zero) {
                    negativeAbove = Math.min(negativeAbove, Math.max(-upper[i], zero));
                    negativeTo = Math.max(negativeTo, -lower[i]);
                }
            }
        }
    }

    /** The buckets an extent reaches at a schema, on each side of the zero bucket. */
    private static final class Layout {

        private final double zero;
        private final int schema;
        private final int positiveLow;
        private final int positiveHigh;
        private final int negativeLow;
        private final int negativeHigh;

        Layout(Extent extent, double zero, int schema) {
            this.zero = zero;
            this.schema = schema;
            if (extent.positiveTo > Double.NEGATIVE_INFINITY) {
                positiveLow = low(extent.positiveAbove, extent.positiveAt);
                positiveHigh = index(extent.positiveTo, schema);
            } else {
                positiveLow = 0;
                positiveHigh = -1;
            }
            if (extent.negativeTo > Double.NEGATIVE_INFINITY) {
                negativeLow = low(extent.negativeAbove, extent.negativeAt);
                negativeHigh = index(extent.negativeTo, schema);
            } else {
                negativeLow = 0;
                negativeHigh = -1;
            }
        }

        private int low(double above, double at) {
            int low = Integer.MAX_VALUE;
            if (above < Double.POSITIVE_INFINITY) {
                low = lowestAbove(above);
            }
            if (at < Double.POSITIVE_INFINITY) {
                low = Math.min(low, index(at, schema));
            }
            return low;
        }

        /** The index of the first bucket holding magnitudes above {@code magnitude}. */
        int lowestAbove(double magnitude) {
            return index(Math.nextUp(magnitude), schema);
        }

        int size() {
            return positiveHigh - positiveLow + 1 + negativeHigh - negativeLow + 1;
        }
    }

    /** The counts placed in a layout's buckets. */
    private static final class Placement {

        private final Layout layout;
        private final double[] positive;
        private final double[] negative;
        private double zero;
        /** The piece of a source bucket placed with the next, its buckets null for the zero bucket. */
        private boolean pending;
        private double[] pendingBuckets;
        private int pendingIndex;
        private double pendingShare;
        private double placed;

        Placement(Layout layout) {
            this.layout = layout;
            positive = new double[layout.positiveHigh - layout.positiveLow + 1];
            negative = new double[layout.negativeHigh - layout.negativeLow + 1];
        }

        /** All of {@code count} at {@code value}. */
        void add(double value, double count) {
            if (value > layout.zero) {
                positive[index(value, layout.schema) - layout.positiveLow] += count;
            } else if (value < -layout.zero) {
                negative[index(-value, layout.schema) - layout.negativeLow] += count;
            } else {
                zero += count;
            }
        }

        /**
         * {@code count} over {@code (from, to]}, its density running linearly from {@code left} at {@code from} to
         * {@code right} at {@code to}, each bucket taking the share of it in the part of the range it covers. The last
         * bucket takes what the others leave, so the source bucket's count is placed whole. With {@code left} and
         * {@code right} equal, the count is spread evenly.
         */
        void spread(double from, double to, double count, double left, double right) {
            double total = left + right;
            double l = total > 0 && Double.isFinite(total) ? left / total : 0.5;
            double r = 1 - l;
            pending = false;
            placed = 0;
            double threshold = layout.zero;
            int schema = layout.schema;
            if (from < -threshold) {
                int low = layout.lowestAbove(Math.max(-to, threshold));
                for (int index = index(-from, schema); index >= low; index--) {
                    piece(negative, index - layout.negativeLow, from, to,
                            Math.max(from, -PromQlHistogram.bound(index, schema)),
                            Math.min(to, -Math.max(PromQlHistogram.bound(index - 1, schema), threshold)), count, l, r);
                }
            }
            piece(null, 0, from, to, Math.max(from, -threshold), Math.min(to, threshold), count, l, r);
            if (to > threshold) {
                int high = index(to, schema);
                for (int index = layout.lowestAbove(Math.max(from, threshold)); index <= high; index++) {
                    piece(positive, index - layout.positiveLow, from, to,
                            Math.max(from, Math.max(PromQlHistogram.bound(index - 1, schema), threshold)),
                            Math.min(to, PromQlHistogram.bound(index, schema)), count, l, r);
                }
            }
            if (pending) {
                put(pendingBuckets, pendingIndex, Math.max(0, count - placed));
            }
        }

        /** The share of {@code count} in {@code [pieceFrom, pieceTo]} of {@code [from, to]}, if it is not empty. */
        private void piece(double[] buckets, int index, double from, double to, double pieceFrom, double pieceTo,
                           double count, double l, double r) {
            if (!(pieceFrom < pieceTo)) {
                return;
            }
            if (pending) {
                put(pendingBuckets, pendingIndex, pendingShare);
                placed += pendingShare;
            }
            double a = position(pieceFrom, from, to);
            double b = position(pieceTo, from, to);
            pending = true;
            pendingBuckets = buckets;
            pendingIndex = index;
            pendingShare = count * (2 * l * (b - a) + (r - l) * (b * b - a * a));
        }

        private void put(double[] buckets, int index, double share) {
            if (buckets == null) {
                zero += share;
            } else {
                buckets[index] += share;
            }
        }
    }
}
