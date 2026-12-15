package io.floci.aws.services.cloudwatch.metrics;

import java.util.List;
import java.util.SortedMap;

/** What a PromQL expression evaluates to: a scalar, a string, an instant vector or a range vector. */
sealed interface PromQlValue {

    record Scalar(double value) implements PromQlValue {
    }

    record Text(String value) implements PromQlValue {
    }

    /**
     * An instant vector element: a series' labels and its value, sampled at {@code millis}; a histogram sample's
     * {@code histogram}, its float {@code value} being 0, as Prometheus leaves a histogram sample's float.
     */
    record Sample(SortedMap<String, String> labels, long millis, double value, PromQlHistogram histogram) {

        Sample(SortedMap<String, String> labels, long millis, double value) {
            this(labels, millis, value, null);
        }

        /** The same sample with other labels. */
        Sample withLabels(SortedMap<String, String> other) {
            return new Sample(other, millis, value, histogram);
        }
    }

    record Vector(List<Sample> samples) implements PromQlValue {
    }

    /**
     * A range vector element: a series' labels and its samples in time order, its float samples apart from its
     * histogram samples, as Prometheus keeps them.
     */
    record Series(SortedMap<String, String> labels, long[] millis, double[] values, long[] histogramMillis,
                  PromQlHistogram[] histograms) {

        private static final long[] NO_MILLIS = new long[0];
        private static final PromQlHistogram[] NO_HISTOGRAMS = new PromQlHistogram[0];

        Series(SortedMap<String, String> labels, long[] millis, double[] values) {
            this(labels, millis, values, NO_MILLIS, NO_HISTOGRAMS);
        }

        /** How many float samples the series has. */
        int size() {
            return millis.length;
        }

        /** How many samples the series has, floats and histograms. */
        int samples() {
            return millis.length + histogramMillis.length;
        }
    }

    record Matrix(List<Series> series) implements PromQlValue {
    }
}
