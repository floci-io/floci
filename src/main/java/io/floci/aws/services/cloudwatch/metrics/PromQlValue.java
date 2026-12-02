package io.floci.aws.services.cloudwatch.metrics;

import java.util.List;
import java.util.SortedMap;

/** What a PromQL expression evaluates to: a scalar, a string, an instant vector or a range vector. */
sealed interface PromQlValue {

    record Scalar(double value) implements PromQlValue {
    }

    record Text(String value) implements PromQlValue {
    }

    /** An instant vector element: a series' labels and its value, sampled at {@code millis}. */
    record Sample(SortedMap<String, String> labels, long millis, double value) {
    }

    record Vector(List<Sample> samples) implements PromQlValue {
    }

    /** A range vector element: a series' labels and its samples in time order. */
    record Series(SortedMap<String, String> labels, long[] millis, double[] values) {

        int size() {
            return millis.length;
        }
    }

    record Matrix(List<Series> series) implements PromQlValue {
    }
}
