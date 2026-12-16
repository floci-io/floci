package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Aggregate;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Sample;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * PromQL's aggregation operators over an instant vector's float samples, grouped {@code by} the labels listed or
 * {@code without} them and the metric name, as Prometheus 3.0's {@code promql/engine.go} aggregates: a group's
 * labels are its grouping labels, except for {@code topk} and {@code bottomk}, which keep each sample's own, and groups
 * come out in the order their first sample came in.
 */
final class PromQlAggregations {

    private PromQlAggregations() {
    }

    /** The aggregations that take a histogram sample: counting it, or adding it up. */
    private static final Set<String> COUNTING = Set.of("count", "group", "count_values", "sum", "avg");
    /** The aggregations that ignore a histogram sample with an informational annotation, as Prometheus does. */
    private static final Set<String> IGNORING_HISTOGRAMS =
            Set.of("min", "max", "stddev", "stdvar", "quantile", "topk", "bottomk");

    static List<Sample> aggregate(PromQlEngine engine, Aggregate aggregate, long t) {
        List<Sample> samples = engine.vector(aggregate.expr(), t).samples();
        String op = aggregate.op();
        double param = 0;
        String valueLabel = null;
        if ("count_values".equals(op)) {
            valueLabel = ((PromQlValue.Text) engine.eval(aggregate.param(), t)).value();
            if (valueLabel.isEmpty()) {
                throw PromQlEngine.execution("invalid label name " + PromQlParameters.quote(valueLabel));
            }
        } else if (aggregate.param() != null) {
            param = engine.scalar(aggregate.param(), t);
            if ("quantile".equals(op)) {
                PromQlCalls.warnIfNotQuantile(engine, param, aggregate.param());
            }
        }
        Map<SortedMap<String, String>, List<Sample>> groups = new LinkedHashMap<>();
        for (Sample sample : samples) {
            engine.scan().work();
            if (sample.histogram() != null && !COUNTING.contains(op)) {
                if (IGNORING_HISTOGRAMS.contains(op)) {
                    // As Prometheus notes it: about the aggregated expression, or for topk and bottomk about the
                    // aggregation.
                    engine.annotations().info("ignored histogram in " + op + " aggregation",
                            "topk".equals(op) || "bottomk".equals(op) ? aggregate : aggregate.expr());
                }
                continue;
            }
            SortedMap<String, String> labels = sample.labels();
            if (valueLabel != null) {
                // The value's label is set before grouping, as Prometheus sets it: without drops it, by keeps it. A
                // histogram's value is its text, as Prometheus writes a histogram.
                labels = new TreeMap<>(labels);
                if (sample.histogram() != null) {
                    // The text is counted at its length before it is built, as label_replace counts what it writes.
                    engine.scan().write(PromQlScan.ENTRY_BYTES + 2L * sample.histogram().textLength());
                }
                labels.put(valueLabel, sample.histogram() != null ? sample.histogram().toString()
                        : PromQlCalls.format(sample.value()));
            }
            SortedMap<String, String> key = groupLabels(labels, aggregate, valueLabel);
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(sample);
        }
        List<Sample> result = new ArrayList<>();
        for (Map.Entry<SortedMap<String, String>, List<Sample>> group : groups.entrySet()) {
            List<Sample> members = group.getValue();
            switch (op) {
                case "topk", "bottomk" -> result.addAll(top(members, param, "topk".equals(op)));
                case "sum", "avg" -> {
                    Sample added = added(engine, aggregate, op, group.getKey(), members, t);
                    if (added != null) {
                        result.add(added);
                    }
                }
                default -> result.add(new Sample(group.getKey(), t, value(op, members, param)));
            }
        }
        return result;
    }

    /**
     * A group's {@code sum} or {@code avg}: of its floats, or of its histograms; a group of both has none, with
     * Prometheus's warning, about the aggregated expression.
     */
    private static Sample added(PromQlEngine engine, Aggregate aggregate, String op,
                                SortedMap<String, String> labels, List<Sample> members, long t) {
        List<PromQlHistogram> histograms = new ArrayList<>();
        for (Sample member : members) {
            if (member.histogram() != null) {
                histograms.add(member.histogram());
            }
        }
        if (histograms.isEmpty()) {
            return new Sample(labels, t, value(op, members, 0));
        }
        if (histograms.size() < members.size()) {
            engine.annotations().warning("encountered a mix of histograms and floats for aggregation",
                    aggregate.expr());
            return null;
        }
        return new Sample(labels, t, 0, "sum".equals(op) ? histogramSum(histograms, engine.scan())
                : histogramMean(histograms, engine.scan()));
    }

    /**
     * The sum of histograms with Kahan compensation, as Prometheus's {@code sum} and {@code sum_over_time} add them.
     */
    static PromQlHistogram histogramSum(List<PromQlHistogram> histograms, PromQlScan scan) {
        PromQlHistogramSum sum = PromQlHistogramSum.of(histograms.getFirst(), scan);
        for (int i = 1; i < histograms.size(); i++) {
            sum.add(histograms.get(i));
        }
        return held(sum.total(), scan);
    }

    /** A histogram a function built, counted against the query as it is, before the next is built. */
    static PromQlHistogram held(PromQlHistogram histogram, PromQlScan scan) {
        if (scan != null) {
            scan.histogram(histogram);
        }
        return histogram;
    }

    /**
     * The mean of histograms, as Prometheus's {@code avg} and {@code avg_over_time} take it (v3.16): the Kahan sum
     * over the count while no component of the sum overflows, then a running mean.
     */
    static PromQlHistogram histogramMean(List<PromQlHistogram> histograms, PromQlScan scan) {
        PromQlHistogramSum sum = PromQlHistogramSum.of(histograms.getFirst(), scan);
        PromQlHistogramSum mean = null;
        for (int i = 1; i < histograms.size(); i++) {
            double count = i + 1;
            if (mean == null) {
                PromQlHistogramSum next = sum.copy();
                next.add(histograms.get(i));
                if (!next.overflows()) {
                    sum.discard();
                    sum = next;
                    continue;
                }
                next.discard();
                mean = sum.copy();
                mean.divide(count - 1);
            }
            mean.scale((count - 1) / count);
            mean.add(histograms.get(i).divided(count));
        }
        if (mean != null) {
            sum.discard();
            return held(mean.total(), scan);
        }
        sum.divide(histograms.size());
        return held(sum.total(), scan);
    }

    /** The labels of a sample's group; {@code count_values}'s value label, when not null, is grouped by too. */
    private static SortedMap<String, String> groupLabels(SortedMap<String, String> labels, Aggregate aggregate,
                                                         String valueLabel) {
        SortedMap<String, String> key = new TreeMap<>();
        if (aggregate.without()) {
            key.putAll(labels);
            // Without the metric name and __type__, as Prometheus removes both.
            key.remove(PromQlSeries.NAME);
            key.remove(PromQlSeries.TYPE);
            aggregate.grouping().forEach(key::remove);
        } else {
            for (String label : aggregate.grouping()) {
                String value = labels.get(label);
                if (value != null) {
                    key.put(label, value);
                }
            }
            if (valueLabel != null) {
                key.put(valueLabel, labels.get(valueLabel));
            }
        }
        return key;
    }

    private static double value(String op, List<Sample> members, double param) {
        double[] values = members.stream().mapToDouble(Sample::value).toArray();
        return switch (op) {
            case "sum" -> sum(values);
            case "avg" -> mean(values);
            case "count", "count_values" -> values.length;
            case "group" -> 1;
            case "min" -> extreme(values, false);
            case "max" -> extreme(values, true);
            case "stddev" -> Math.sqrt(variance(values));
            case "stdvar" -> variance(values);
            case "quantile" -> quantile(param, values);
            default -> throw new IllegalStateException("not an aggregation: " + op);
        };
    }

    /**
     * One step of a Kahan sum with Neumaier's improvement, as Prometheus's {@code kahansum.Inc} takes it: the new sum
     * and compensation, the compensation dropped once the sum is infinite.
     */
    static double[] kahanInc(double increment, double sum, double compensation) {
        double next = sum + increment;
        if (Double.isInfinite(next)) {
            return new double[] {next, 0};
        }
        double added = Math.abs(sum) >= Math.abs(increment) ? (sum - next) + increment : (increment - next) + sum;
        return new double[] {next, compensation + added};
    }

    /** The sum with Kahan compensation, as Prometheus sums. */
    static double sum(double[] values) {
        double sum = 0;
        double compensation = 0;
        for (double value : values) {
            double next = sum + value;
            if (Double.isInfinite(next)) {
                sum = next;
                compensation = 0;
                continue;
            }
            compensation += Math.abs(sum) >= Math.abs(value) ? (sum - next) + value : (value - next) + sum;
            sum = next;
        }
        return Double.isInfinite(sum) ? sum : sum + compensation;
    }

    /**
     * The mean, as Prometheus's {@code avg} and {@code avg_over_time} take it: the Kahan sum over the count while the
     * sum stays finite, and a running mean once it would overflow, so finite values never average to an infinity.
     */
    static double mean(double[] values) {
        double sum = 0;
        double compensation = 0;
        double mean = 0;
        int count = 0;
        boolean incremental = false;
        for (double value : values) {
            count++;
            if (!incremental) {
                double next = sum + value;
                double nextCompensation = Double.isInfinite(next) ? 0 : compensation
                        + (Math.abs(sum) >= Math.abs(value) ? (sum - next) + value : (value - next) + sum);
                if (count == 1 || !Double.isInfinite(next)) {
                    sum = next;
                    compensation = nextCompensation;
                    continue;
                }
                incremental = true;
                mean = sum / (count - 1);
                compensation /= count - 1;
            }
            if (Double.isInfinite(mean)) {
                if (Double.isInfinite(value) && (mean > 0) == (value > 0)) {
                    continue;
                }
                if (!Double.isInfinite(value) && !Double.isNaN(value)) {
                    continue;
                }
            }
            double corrected = mean + compensation;
            double increment = value / count - corrected / count;
            double next = mean + increment;
            compensation = Double.isInfinite(next) ? 0
                    : compensation + (Math.abs(mean) >= Math.abs(increment) ? (mean - next) + increment
                    : (increment - next) + mean);
            mean = next;
        }
        return incremental ? mean + compensation : (sum + compensation) / count;
    }

    /** The minimum or maximum, a NaN giving way to any other value, as Prometheus's {@code min} and {@code max}. */
    static double extreme(double[] values, boolean max) {
        double result = values[0];
        for (double value : values) {
            if (Double.isNaN(result) || (max ? value > result : value < result)) {
                result = value;
            }
        }
        return result;
    }

    /** The population variance, by Welford's method, as Prometheus's {@code stdvar}. */
    static double variance(double[] values) {
        double mean = 0;
        double squares = 0;
        int count = 0;
        for (double value : values) {
            count++;
            double delta = value - mean;
            mean += delta / count;
            squares += delta * (value - mean);
        }
        return squares / count;
    }

    /**
     * The φ-quantile of {@code values} by linear interpolation between the closest ranks, as Prometheus's
     * {@code quantile}: negative infinity below 0, positive above 1, NaN for none or a NaN φ. It sorts {@code values}
     * in place, with no copy of them.
     */
    static double quantile(double q, double[] values) {
        if (values.length == 0 || Double.isNaN(q)) {
            return Double.NaN;
        }
        if (q < 0) {
            return Double.NEGATIVE_INFINITY;
        }
        if (q > 1) {
            return Double.POSITIVE_INFINITY;
        }
        double[] sorted = values;
        Arrays.sort(sorted);
        // Prometheus sorts a NaN before every number: the NaNs a sort puts last go first.
        int nans = 0;
        while (nans < sorted.length && Double.isNaN(sorted[sorted.length - 1 - nans])) {
            nans++;
        }
        if (nans > 0) {
            System.arraycopy(sorted, 0, sorted, nans, sorted.length - nans);
            Arrays.fill(sorted, 0, nans, Double.NaN);
        }
        double rank = q * (sorted.length - 1);
        int lower = (int) Math.max(0, Math.floor(rank));
        int upper = (int) Math.min(sorted.length - 1, lower + 1);
        double weight = rank - Math.floor(rank);
        return sorted[lower] * (1 - weight) + sorted[upper] * weight;
    }

    /**
     * The {@code k} largest or smallest samples of a group, with their own labels, the largest first for
     * {@code topk} and the smallest first for {@code bottomk}; a NaN sorts after any number.
     */
    private static List<Sample> top(List<Sample> members, double k, boolean largest) {
        if (Double.isNaN(k)) {
            throw PromQlEngine.execution("Parameter value is NaN");
        }
        if (k < 1) {
            return List.of();
        }
        Comparator<Sample> order = (left, right) -> {
            boolean leftNaN = Double.isNaN(left.value());
            boolean rightNaN = Double.isNaN(right.value());
            if (leftNaN || rightNaN) {
                return Boolean.compare(leftNaN, rightNaN);
            }
            return largest ? Double.compare(right.value(), left.value()) : Double.compare(left.value(), right.value());
        };
        List<Sample> sorted = new ArrayList<>(members);
        sorted.sort(order);
        long count = Math.min((long) k, sorted.size());
        return sorted.subList(0, (int) count);
    }
}
