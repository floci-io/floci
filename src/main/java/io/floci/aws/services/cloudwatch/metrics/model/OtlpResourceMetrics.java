package io.floci.aws.services.cloudwatch.metrics.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The OpenTelemetry metrics an AWS service emits to CloudWatch for one of its resources, as ElastiCache emits a
 * replication group node's: the resource's attributes and, per instrumentation scope, its metrics, each a gauge or a
 * cumulative sum of number data points, or an exponential histogram of the values sampled over an interval.
 */
public record OtlpResourceMetrics(Map<String, String> resource, List<Scope> scopes) {

    public OtlpResourceMetrics {
        resource = Map.copyOf(resource);
        scopes = List.copyOf(scopes);
    }

    /** An instrumentation scope, its attributes, and the metrics emitted under it. */
    public record Scope(String name, String version, Map<String, String> attributes, List<Metric> metrics) {

        public Scope {
            attributes = Map.copyOf(attributes);
            metrics = List.copyOf(metrics);
        }
    }

    /** A metric: its name, its unit, the OpenTelemetry instrument it is emitted as, and its data points. */
    public record Metric(String name, String unit, Instrument instrument, List<Point> points) {

        public Metric {
            points = List.copyOf(points);
        }
    }

    /**
     * The instruments a metric is emitted as: a counter is a cumulative sum that only increases, an up-down counter
     * one that can also decrease, a gauge a value sampled at a point in time, and an exponential histogram the
     * distribution of the values sampled over the interval each data point covers.
     */
    public enum Instrument {
        COUNTER, UP_DOWN_COUNTER, GAUGE, EXPONENTIAL_HISTOGRAM
    }

    /**
     * A data point: its attributes, the time a cumulative sum started accumulating or a histogram's interval began
     * (unused by a gauge), the time it was sampled, and its value, or, for an exponential histogram, its distribution
     * (its value then unused).
     */
    public record Point(Map<String, String> attributes, long startTimeUnixNano, long timeUnixNano, double value,
                        Histogram histogram) {

        public Point {
            attributes = Map.copyOf(attributes);
        }

        /** A data point of a number. */
        public Point(Map<String, String> attributes, long startTimeUnixNano, long timeUnixNano, double value) {
            this(attributes, startTimeUnixNano, timeUnixNano, value, null);
        }
    }

    /**
     * The distribution of values none of which is negative, as OpenTelemetry's exponential histogram gives it: how many
     * there are, their sum, the least and the greatest, the scale, how many are 0, and the count in each bucket from
     * {@code offset}. At scale {@code s} the bucket {@code i} holds the values above {@code 2^(i / 2^s)} up to and
     * including {@code 2^((i + 1) / 2^s)}.
     */
    public record Histogram(long count, double sum, double min, double max, int scale, long zeroCount, int offset,
                            List<Long> bucketCounts) {

        /** OpenTelemetry's default greatest scale and bucket count for an exponential histogram. */
        static final int MAX_SCALE = 20;
        static final int MAX_BUCKETS = 160;
        private static final int MIN_SCALE = -10;

        public Histogram {
            bucketCounts = List.copyOf(bucketCounts);
        }

        /**
         * The distribution of {@code values}, at the greatest scale that holds them in {@value #MAX_BUCKETS} buckets.
         *
         * @throws IllegalArgumentException when there are no values, or one is negative
         */
        public static Histogram of(List<Double> values) {
            if (values.isEmpty()) {
                throw new IllegalArgumentException("a histogram needs a value");
            }
            double sum = 0;
            double min = Double.MAX_VALUE;
            double max = 0;
            double lowest = Double.MAX_VALUE;
            long zeroCount = 0;
            for (double value : values) {
                if (!Double.isFinite(value) || value < 0) {
                    throw new IllegalArgumentException("not a value a histogram of rates holds: " + value);
                }
                sum += value;
                min = Math.min(min, value);
                max = Math.max(max, value);
                if (value == 0) {
                    zeroCount++;
                } else {
                    lowest = Math.min(lowest, value);
                }
            }
            if (zeroCount == values.size()) {
                return new Histogram(values.size(), sum, min, max, MAX_SCALE, zeroCount, 0, List.of());
            }
            int scale = MAX_SCALE;
            while (scale > MIN_SCALE && index(max, scale) - index(lowest, scale) + 1 > MAX_BUCKETS) {
                scale--;
            }
            int offset = index(lowest, scale);
            long[] counts = new long[index(max, scale) - offset + 1];
            for (double value : values) {
                if (value > 0) {
                    counts[index(value, scale) - offset]++;
                }
            }
            List<Long> bucketCounts = new ArrayList<>(counts.length);
            for (long count : counts) {
                bucketCounts.add(count);
            }
            return new Histogram(values.size(), sum, min, max, scale, zeroCount, offset, bucketCounts);
        }

        /**
         * The bucket a positive {@code value} falls in at {@code scale}, as OpenTelemetry's exponent and logarithm
         * mappings find it: a power of two exactly, from its exponent, as the upper bound of the bucket below the one
         * a logarithm rounded up would give.
         */
        static int index(double value, int scale) {
            int exponent = Math.getExponent(value);
            boolean powerOfTwo = value == Math.scalb(1.0, exponent);
            if (scale <= 0) {
                return (powerOfTwo ? exponent - 1 : exponent) >> -scale;
            }
            if (powerOfTwo) {
                return (exponent << scale) - 1;
            }
            return (int) Math.ceil(Math.log(value) * Math.scalb(1.0, scale) / Math.log(2)) - 1;
        }
    }
}
