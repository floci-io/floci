package io.floci.aws.services.cloudwatch.metrics;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Call;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.MatrixSelector;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Subquery;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.VectorSelector;
import io.floci.aws.services.cloudwatch.metrics.PromQlSelector.Op;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Sample;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Scalar;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Series;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Text;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Vector;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/**
 * PromQL's functions over float samples, as Prometheus 3.0's {@code promql/functions.go} evaluates them. A function
 * of an instant vector maps each sample, one of a range vector reduces each series' samples, and both drop the metric
 * name, save {@code last_over_time}, {@code sort}, {@code sort_desc}, {@code label_replace} and {@code label_join},
 * which keep it.
 */
final class PromQlCalls {

    private PromQlCalls() {
    }

    static PromQlValue call(PromQlEngine engine, Call call, long t) {
        String name = call.function().name();
        List<PromQlExpr> args = call.args();
        return switch (name) {
            case "time" -> new Scalar(t / 1000.0);
            case "pi" -> new Scalar(Math.PI);
            case "scalar" -> {
                // Of the float samples only, as Prometheus reads them.
                List<Sample> samples = floats(engine.vector(args.getFirst(), t).samples());
                yield new Scalar(samples.size() == 1 ? samples.getFirst().value() : Double.NaN);
            }
            case "vector" -> new Vector(List.of(new Sample(new TreeMap<>(), t, engine.scalar(args.getFirst(), t))));
            case "absent" -> new Vector(absent(engine.vector(args.getFirst(), t).samples().isEmpty(), args.getFirst(),
                    t));
            case "absent_over_time" -> new Vector(reduced(engine, args.getFirst(), t,
                    range -> absent(range.isEmpty(), args.getFirst(), t)));
            case "sort", "sort_desc" -> new Vector(sort(floats(engine.vector(args.getFirst(), t).samples()),
                    "sort_desc".equals(name)));
            case "label_replace" -> new Vector(labelReplace(engine, args, t));
            case "label_join" -> new Vector(labelJoin(engine, args, t));
            // A selector's samples keep their own time, which timestamp() gives; anything else is of the evaluation
            // time, as Prometheus evaluates it.
            case "timestamp" -> new Vector(mapAll(engine.vector(args.getFirst(), t).samples(), t,
                    sample -> (args.getFirst() instanceof VectorSelector ? sample.millis() : t) / 1000.0));
            case "histogram_count", "histogram_sum", "histogram_avg" ->
                    new Vector(histogramValues(engine.vector(args.getFirst(), t).samples(), t, name));
            case "clamp" -> {
                double min = engine.scalar(args.get(1), t);
                double max = engine.scalar(args.get(2), t);
                yield new Vector(max < min ? List.of() : map(engine.vector(args.getFirst(), t).samples(), t,
                        sample -> Math.max(min, Math.min(max, sample.value()))));
            }
            case "clamp_min" -> {
                double min = engine.scalar(args.get(1), t);
                yield new Vector(map(engine.vector(args.getFirst(), t).samples(), t,
                        sample -> Math.max(min, sample.value())));
            }
            case "clamp_max" -> {
                double max = engine.scalar(args.get(1), t);
                yield new Vector(map(engine.vector(args.getFirst(), t).samples(), t,
                        sample -> Math.min(max, sample.value())));
            }
            case "round" -> {
                double toNearest = args.size() > 1 ? engine.scalar(args.get(1), t) : 1;
                double inverse = 1 / toNearest;
                yield new Vector(map(engine.vector(args.getFirst(), t).samples(), t,
                        sample -> Math.floor(sample.value() * inverse + 0.5) / inverse));
            }
            case "day_of_month", "day_of_week", "day_of_year", "days_in_month", "hour", "minute", "month", "year" ->
                    new Vector(date(name, args.isEmpty() ? List.of(new Sample(new TreeMap<>(), t, t / 1000.0))
                            : engine.vector(args.getFirst(), t).samples(), t));
            case "rate", "increase", "delta" -> new Vector(extrapolated(engine, args.getFirst(), t, name));
            case "quantile_over_time" -> {
                double q = engine.scalar(args.getFirst(), t);
                yield new Vector(overTime(engine, args.get(1), t, 1, true,
                        series -> quantileOfCopy(engine, q, series.values())));
            }
            case "predict_linear" -> {
                double seconds = engine.scalar(args.get(1), t);
                yield new Vector(overTime(engine, args.getFirst(), t, 2, true, series -> {
                    double[] fit = regression(series, t);
                    return fit[1] + fit[0] * seconds;
                }));
            }
            default -> {
                DoubleUnaryOperator math = math(name);
                if (math != null) {
                    yield new Vector(map(engine.vector(args.getFirst(), t).samples(), t,
                            sample -> math.applyAsDouble(sample.value())));
                }
                yield new Vector(rangeFunction(engine, name, args.getFirst(), t));
            }
        };
    }

    // ---------------------------------------------------------------------------------------------- instant vectors

    private static DoubleUnaryOperator math(String name) {
        return switch (name) {
            case "abs" -> Math::abs;
            case "ceil" -> Math::ceil;
            case "floor" -> Math::floor;
            case "exp" -> Math::exp;
            case "sqrt" -> Math::sqrt;
            case "ln" -> Math::log;
            case "log2" -> PromQlCalls::log2;
            case "log10" -> Math::log10;
            case "sgn" -> value -> value > 0 ? 1 : value < 0 ? -1 : value;
            case "deg" -> Math::toDegrees;
            case "rad" -> Math::toRadians;
            case "acos" -> Math::acos;
            case "asin" -> Math::asin;
            case "atan" -> Math::atan;
            case "cos" -> Math::cos;
            case "sin" -> Math::sin;
            case "tan" -> Math::tan;
            case "cosh" -> Math::cosh;
            case "sinh" -> Math::sinh;
            case "tanh" -> Math::tanh;
            case "acosh" -> PromQlCalls::acosh;
            case "asinh" -> PromQlCalls::asinh;
            case "atanh" -> PromQlCalls::atanh;
            default -> null;
        };
    }

    private static final double LN2 = 0.693147180559945309417232121458176568;
    private static final double NEAR_ZERO = 0x1p-28;
    private static final double LARGE = 0x1p28;

    /** Go's {@code math.Log2}: exact for a power of two. */
    static double log2(double x) {
        if (Double.isNaN(x) || x < 0) {
            return Double.NaN;
        }
        if (x == 0) {
            return Double.NEGATIVE_INFINITY;
        }
        if (Double.isInfinite(x)) {
            return x;
        }
        int exponent = Math.getExponent(x);
        double scaled = x;
        int shift = 0;
        if (exponent < Double.MIN_EXPONENT) {
            scaled = x * 0x1p54;
            shift = 54;
            exponent = Math.getExponent(scaled);
        }
        // Scaled down by the exponent, never divided by a power of two a double cannot hold.
        double fraction = Math.scalb(scaled, -(exponent + 1));
        int power = exponent + 1 - shift;
        return fraction == 0.5 ? power - 1 : Math.log(fraction) * (1 / LN2) + power;
    }

    /** Go's {@code math.Asinh}, stable for small and large arguments. */
    static double asinh(double x) {
        if (Double.isNaN(x) || Double.isInfinite(x)) {
            return x;
        }
        double magnitude = Math.abs(x);
        double result;
        if (magnitude > LARGE) {
            result = Math.log(magnitude) + LN2;
        } else if (magnitude > 2) {
            result = Math.log(2 * magnitude + 1 / (Math.sqrt(magnitude * magnitude + 1) + magnitude));
        } else if (magnitude < NEAR_ZERO) {
            result = magnitude;
        } else {
            result = Math.log1p(magnitude + magnitude * magnitude / (1 + Math.sqrt(1 + magnitude * magnitude)));
        }
        return x < 0 ? -result : result;
    }

    /** Go's {@code math.Acosh}, stable for large arguments and those near 1. */
    static double acosh(double x) {
        if (x < 1 || Double.isNaN(x)) {
            return Double.NaN;
        }
        if (x == 1) {
            return 0;
        }
        if (x >= LARGE) {
            return Math.log(x) + LN2;
        }
        if (x > 2) {
            return Math.log(2 * x - 1 / (x + Math.sqrt(x * x - 1)));
        }
        double t = x - 1;
        return Math.log1p(t + Math.sqrt(2 * t + t * t));
    }

    /** Go's {@code math.Atanh}, stable for small arguments. */
    static double atanh(double x) {
        if (x < -1 || x > 1 || Double.isNaN(x)) {
            return Double.NaN;
        }
        if (x == 1 || x == -1) {
            return x * Double.POSITIVE_INFINITY;
        }
        double magnitude = Math.abs(x);
        double result;
        if (magnitude < NEAR_ZERO) {
            result = magnitude;
        } else if (magnitude < 0.5) {
            double doubled = magnitude + magnitude;
            result = 0.5 * Math.log1p(doubled + doubled * magnitude / (1 - magnitude));
        } else {
            result = 0.5 * Math.log1p((magnitude + magnitude) / (1 - magnitude));
        }
        return x < 0 ? -result : result;
    }

    /**
     * Each float sample's new value, at the evaluation time, without its metric name: a function that does not
     * mention native histograms ignores histogram samples, as Prometheus's documentation says.
     */
    private static List<Sample> map(List<Sample> samples, long t, ToDoubleFunction<Sample> value) {
        return mapAll(floats(samples), t, value);
    }

    /** Each sample's new value, histogram samples' too, at the evaluation time, without its metric name. */
    private static List<Sample> mapAll(List<Sample> samples, long t, ToDoubleFunction<Sample> value) {
        List<Sample> result = new ArrayList<>(samples.size());
        for (Sample sample : samples) {
            result.add(new Sample(PromQlEngine.withoutName(sample.labels()), t, value.applyAsDouble(sample)));
        }
        return PromQlEngine.unique(result);
    }

    /** The float samples of a vector, its histogram samples left out. */
    static List<Sample> floats(List<Sample> samples) {
        List<Sample> floats = new ArrayList<>(samples.size());
        for (Sample sample : samples) {
            if (sample.histogram() == null) {
                floats.add(sample);
            }
        }
        return floats;
    }

    /**
     * {@code histogram_count}, {@code histogram_sum} and {@code histogram_avg}: a histogram sample's count of
     * observations, their sum, or their mean, without its metric name; float samples are ignored.
     */
    private static List<Sample> histogramValues(List<Sample> samples, long t, String name) {
        List<Sample> result = new ArrayList<>();
        for (Sample sample : samples) {
            PromQlHistogram histogram = sample.histogram();
            if (histogram != null) {
                double value = switch (name) {
                    case "histogram_count" -> histogram.count();
                    case "histogram_sum" -> histogram.sum();
                    default -> histogram.sum() / histogram.count();
                };
                result.add(new Sample(PromQlEngine.withoutName(sample.labels()), t, value));
            }
        }
        return PromQlEngine.unique(result);
    }

    private static List<Sample> sort(List<Sample> samples, boolean descending) {
        List<Sample> sorted = new ArrayList<>(samples);
        sorted.sort((left, right) -> {
            boolean leftNaN = Double.isNaN(left.value());
            boolean rightNaN = Double.isNaN(right.value());
            if (leftNaN || rightNaN) {
                return Boolean.compare(leftNaN, rightNaN);
            }
            return descending ? Double.compare(right.value(), left.value())
                    : Double.compare(left.value(), right.value());
        });
        return sorted;
    }

    private static List<Sample> date(String name, List<Sample> samples, long t) {
        return map(samples, t, sample -> {
            double seconds = sample.value();
            if (!Double.isFinite(seconds)) {
                return Double.NaN;
            }
            ZonedDateTime time;
            try {
                time = Instant.ofEpochSecond((long) Math.floor(seconds)).atZone(ZoneOffset.UTC);
            } catch (DateTimeException e) {
                return Double.NaN;
            }
            return switch (name) {
                case "day_of_month" -> time.getDayOfMonth();
                case "day_of_week" -> time.getDayOfWeek().getValue() % 7;
                case "day_of_year" -> time.getDayOfYear();
                case "days_in_month" -> YearMonth.from(time).lengthOfMonth();
                case "hour" -> time.getHour();
                case "minute" -> time.getMinute();
                case "month" -> time.getMonthValue();
                default -> time.getYear();
            };
        });
    }

    /**
     * A sample labelled with the equality matchers of the absent selector, but the metric name, a label two of them
     * name dropped, as Prometheus's {@code absent} labels it; none when the argument has samples.
     */
    private static List<Sample> absent(boolean empty, PromQlExpr arg, long t) {
        if (!empty) {
            return List.of();
        }
        PromQlSelector selector = switch (arg) {
            case VectorSelector vector -> vector.selector();
            case MatrixSelector matrix -> matrix.vector().selector();
            default -> null;
        };
        SortedMap<String, String> labels = new TreeMap<>();
        if (selector != null) {
            Set<String> has = new HashSet<>();
            for (PromQlSelector.Matcher matcher : selector.matchers()) {
                if (PromQlSeries.NAME.equals(matcher.name())) {
                    continue;
                }
                if (matcher.op() == Op.EQUAL && has.add(matcher.name())) {
                    labels.put(matcher.name(), matcher.value());
                } else {
                    labels.remove(matcher.name());
                }
            }
        }
        return List.of(new Sample(labels, t, 1));
    }

    private static List<Sample> labelReplace(PromQlEngine engine, List<PromQlExpr> args, long t) {
        String destination = text(engine, args.get(1), t);
        String replacement = text(engine, args.get(2), t);
        String source = text(engine, args.get(3), t);
        String regex = text(engine, args.get(4), t);
        Pattern pattern;
        try {
            pattern = engine.scan().pattern(regex);
        } catch (IllegalArgumentException e) {
            throw PromQlEngine.execution("invalid regular expression in label_replace(): " + regex);
        }
        if (!LEGACY_LABEL_NAME.matcher(destination).matches()) {
            throw PromQlEngine.execution("invalid destination label name in label_replace(): " + destination);
        }
        List<Sample> result = new ArrayList<>();
        for (Sample sample : engine.vector(args.getFirst(), t).samples()) {
            engine.scan().work();
            String value = sample.labels().getOrDefault(source, "");
            Matcher matcher = pattern.matcher(value);
            if (!matcher.matches()) {
                result.add(sample);
                continue;
            }
            // The expansion is charged at its length before it is built.
            write(engine, destination, expandInto(matcher, replacement, null));
            String expanded = expand(matcher, replacement);
            result.add(sample.withLabels(relabelled(sample.labels(), destination, expanded)));
        }
        return PromQlEngine.unique(result);
    }

    /**
     * Counts a label a function writes, of a value of {@code length} characters not yet built, against what the query
     * may hold: until it ends, or until the step of a subquery it is written in does ({@link PromQlScan#write}).
     */
    private static void write(PromQlEngine engine, String name, long length) {
        engine.scan().write(96 + 2L * (name.length() + length));
    }

    private static SortedMap<String, String> relabelled(SortedMap<String, String> original, String name,
                                                        String value) {
        SortedMap<String, String> labels = new TreeMap<>(original);
        if (value.isEmpty()) {
            labels.remove(name);
        } else {
            labels.put(name, value);
        }
        return labels;
    }

    /**
     * {@code template} with Go's {@code regexp.Expand} references to the match's groups: {@code $1}, {@code ${1}},
     * {@code $name}, {@code ${name}}, and {@code $$} for a dollar sign; a group that does not exist is empty.
     */
    static String expand(Matcher matcher, String template) {
        StringBuilder out = new StringBuilder();
        expandInto(matcher, template, out);
        return out.toString();
    }

    /** The length of {@link #expand}'s expansion, appended to {@code out} unless it is null. */
    private static long expandInto(Matcher matcher, String template, StringBuilder out) {
        long length = 0;
        int i = 0;
        while (i < template.length()) {
            char c = template.charAt(i);
            if (c != '$' || i + 1 >= template.length()) {
                length += append(out, String.valueOf(c));
                i++;
                continue;
            }
            char next = template.charAt(i + 1);
            if (next == '$') {
                length += append(out, "$");
                i += 2;
                continue;
            }
            String name;
            int end;
            if (next == '{') {
                int close = template.indexOf('}', i + 2);
                if (close < 0) {
                    length += append(out, String.valueOf(c));
                    i++;
                    continue;
                }
                name = template.substring(i + 2, close);
                end = close + 1;
            } else {
                end = i + 1;
                while (end < template.length() && (Character.isLetterOrDigit(template.charAt(end))
                        || template.charAt(end) == '_')) {
                    end++;
                }
                name = template.substring(i + 1, end);
            }
            if (name.isEmpty()) {
                length += append(out, String.valueOf(c));
                i++;
                continue;
            }
            length += append(out, group(matcher, name));
            i = end;
        }
        return length;
    }

    private static long append(StringBuilder out, String text) {
        if (out != null) {
            out.append(text);
        }
        return text.length();
    }

    private static String group(Matcher matcher, String name) {
        String value;
        try {
            if (name.chars().allMatch(Character::isDigit)) {
                int index = Integer.parseInt(name);
                value = index <= matcher.groupCount() ? matcher.group(index) : null;
            } else {
                value = matcher.group(name);
            }
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            value = null;
        }
        return value == null ? "" : value;
    }

    private static List<Sample> labelJoin(PromQlEngine engine, List<PromQlExpr> args, long t) {
        String destination = text(engine, args.get(1), t);
        String separator = text(engine, args.get(2), t);
        List<String> sources = new ArrayList<>();
        for (PromQlExpr source : args.subList(3, args.size())) {
            String label = text(engine, source, t);
            if (label.isEmpty()) {
                throw PromQlEngine.execution("invalid source label name in label_join(): " + label);
            }
            sources.add(label);
        }
        if (destination.isEmpty()) {
            throw PromQlEngine.execution("invalid destination label name in label_join(): " + destination);
        }
        List<Sample> result = new ArrayList<>();
        for (Sample sample : engine.vector(args.getFirst(), t).samples()) {
            engine.scan().work();
            List<String> values = new ArrayList<>();
            long length = (long) separator.length() * Math.max(0, sources.size() - 1);
            for (String source : sources) {
                String value = sample.labels().getOrDefault(source, "");
                values.add(value);
                length += value.length();
            }
            // The joined value is charged at its length before it is built.
            write(engine, destination, length);
            String joined = String.join(separator, values);
            result.add(sample.withLabels(relabelled(sample.labels(), destination, joined)));
        }
        return PromQlEngine.unique(result);
    }

    /**
     * The label names {@code label_replace} writes to, as Prometheus 3.0 checks them: {@code model.LabelNameRE},
     * {@code ^[a-zA-Z_][a-zA-Z0-9_]*$}. {@code label_join} takes any name that is not empty, and every name a query can
     * spell is valid UTF-8.
     */
    private static final Pattern LEGACY_LABEL_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");

    /** The quantile of a range's values, sorted in a copy that is held while it is. */
    private static double quantileOfCopy(PromQlEngine engine, double q, double[] values) {
        long bytes = (long) Double.BYTES * values.length;
        engine.scan().hold(0, bytes);
        try {
            return PromQlAggregations.quantile(q, values.clone());
        } finally {
            engine.scan().release(0, bytes);
        }
    }

    private static String text(PromQlEngine engine, PromQlExpr expr, long t) {
        return ((Text) engine.eval(expr, t)).value();
    }

    // ---------------------------------------------------------------------------------------------- range vectors

    /** A range argument reduced, its samples given back to the query once reduced. */
    private static List<Sample> reduced(PromQlEngine engine, PromQlExpr arg, long t,
                                        Function<List<Series>, List<Sample>> reduce) {
        List<Series> range = ((PromQlValue.Matrix) engine.eval(arg, t)).series();
        try {
            return reduce.apply(range);
        } finally {
            engine.release(range);
        }
    }

    private static List<Sample> rangeFunction(PromQlEngine engine, String name, PromQlExpr arg, long t) {
        return switch (name) {
            case "avg_over_time", "sum_over_time" -> addedOverTime(engine, arg, t, "sum_over_time".equals(name));
            case "count_over_time" -> allOverTime(engine, arg, t, series -> series.samples());
            case "min_over_time" -> overTime(engine, arg, t, 1, true,
                    series -> PromQlAggregations.extreme(series.values(), false));
            case "max_over_time" -> overTime(engine, arg, t, 1, true,
                    series -> PromQlAggregations.extreme(series.values(), true));
            case "stddev_over_time" -> overTime(engine, arg, t, 1, true,
                    series -> Math.sqrt(PromQlAggregations.variance(series.values())));
            case "stdvar_over_time" -> overTime(engine, arg, t, 1, true,
                    series -> PromQlAggregations.variance(series.values()));
            case "present_over_time" -> allOverTime(engine, arg, t, series -> 1);
            case "last_over_time" -> reduced(engine, arg, t, range -> {
                List<Sample> result = new ArrayList<>();
                for (Series series : range) {
                    result.add(last(series, t));
                }
                return result;
            });
            case "changes", "resets" -> allOverTime(engine, arg, t,
                    series -> transitions(engine, series, "resets".equals(name)));
            case "irate", "idelta" -> instant(engine, arg, t, "irate".equals(name));
            case "deriv" -> overTime(engine, arg, t, 2, true, series -> regression(series, series.millis()[0])[0]);
            default -> throw new IllegalStateException("not a function: " + name);
        };
    }

    private static List<Sample> overTime(PromQlEngine engine, PromQlExpr arg, long t,
                                         ToDoubleFunction<Series> reduce) {
        return overTime(engine, arg, t, 1, false, reduce);
    }

    private static List<Sample> overTime(PromQlEngine engine, PromQlExpr arg, long t, int least,
                                         ToDoubleFunction<Series> reduce) {
        return overTime(engine, arg, t, least, false, reduce);
    }

    /**
     * Each series with at least {@code least} float samples reduced to a value, without its metric name; its
     * histogram samples are ignored, and with {@code notesMixed} a series of both kinds gets Prometheus's note that
     * they were, about the range.
     */
    private static List<Sample> overTime(PromQlEngine engine, PromQlExpr arg, long t, int least, boolean notesMixed,
                                         ToDoubleFunction<Series> reduce) {
        return reduced(engine, arg, t, range -> {
            List<Sample> result = new ArrayList<>();
            for (Series series : range) {
                engine.scan().work();
                if (series.size() >= least) {
                    if (notesMixed && series.histograms().length > 0) {
                        engine.annotations().info("ignored histograms in a range containing both floats and "
                                + "histograms for metric name " + PromQlParameters.quote(metricName(series)), arg);
                    }
                    result.add(new Sample(PromQlEngine.withoutName(series.labels()), t,
                            reduce.applyAsDouble(series)));
                }
            }
            return PromQlEngine.unique(result);
        });
    }

    /**
     * {@code sum_over_time} or {@code avg_over_time} of each series: of its floats, or of its histograms; a series of
     * both has none, with Prometheus's warning, about the range.
     */
    private static List<Sample> addedOverTime(PromQlEngine engine, PromQlExpr arg, long t, boolean sum) {
        return reduced(engine, arg, t, range -> {
            List<Sample> result = new ArrayList<>();
            for (Series series : range) {
                engine.scan().work();
                SortedMap<String, String> labels = PromQlEngine.withoutName(series.labels());
                if (series.size() > 0 && series.histograms().length > 0) {
                    engine.annotations().warning("encountered a mix of histograms and floats for metric name "
                            + PromQlParameters.quote(metricName(series)), arg);
                } else if (series.size() > 0) {
                    result.add(new Sample(labels, t, sum ? PromQlAggregations.sum(series.values())
                            : PromQlAggregations.mean(series.values())));
                } else {
                    List<PromQlHistogram> histograms = List.of(series.histograms());
                    result.add(new Sample(labels, t, 0, sum ? PromQlAggregations.histogramSum(histograms, engine.scan())
                            : PromQlAggregations.histogramMean(histograms, engine.scan())));
                }
            }
            return PromQlEngine.unique(result);
        });
    }

    /** Each series reduced to a value of all its samples, floats and histograms, without its metric name. */
    private static List<Sample> allOverTime(PromQlEngine engine, PromQlExpr arg, long t,
                                            ToDoubleFunction<Series> reduce) {
        return reduced(engine, arg, t, range -> {
            List<Sample> result = new ArrayList<>();
            for (Series series : range) {
                engine.scan().work();
                result.add(new Sample(PromQlEngine.withoutName(series.labels()), t, reduce.applyAsDouble(series)));
            }
            return PromQlEngine.unique(result);
        });
    }

    /** A series' latest sample in its range, a float or a histogram, as {@code last_over_time} takes it. */
    private static Sample last(Series series, long t) {
        int floats = series.size();
        int histograms = series.histograms().length;
        if (histograms == 0 || floats > 0 && series.histogramMillis()[histograms - 1] < series.millis()[floats - 1]) {
            return new Sample(series.labels(), t, series.values()[floats - 1]);
        }
        return new Sample(series.labels(), t, 0, series.histograms()[histograms - 1]);
    }

    private static String metricName(Series series) {
        return series.labels().getOrDefault(PromQlSeries.NAME, "");
    }

    /**
     * {@code changes} or {@code resets} over a series' samples in time order, floats and histograms, as Prometheus
     * counts them (v3.16): a float to a float that differs or falls, a histogram to one that differs or follows a
     * counter reset ({@link PromQlHistogram#resetSince}), and a float to a histogram or back, each time.
     */
    private static double transitions(PromQlEngine engine, Series series, boolean resets) {
        int count = 0;
        int nextFloat = 0;
        int nextHistogram = 0;
        boolean first = true;
        double previousValue = 0;
        PromQlHistogram previousHistogram = null;
        while (nextFloat < series.size() || nextHistogram < series.histograms().length) {
            boolean takeFloat = nextHistogram >= series.histograms().length || nextFloat < series.size()
                    && series.millis()[nextFloat] < series.histogramMillis()[nextHistogram];
            double value = takeFloat ? series.values()[nextFloat++] : 0;
            PromQlHistogram histogram = takeFloat ? null : series.histograms()[nextHistogram++];
            if (!first) {
                // A pair of histograms compares every bucket: the clock is read at each pair.
                engine.scan().work();
                if (previousHistogram == null && histogram == null) {
                    boolean changed = resets ? value < previousValue
                            : value != previousValue && !(Double.isNaN(value) && Double.isNaN(previousValue));
                    count += changed ? 1 : 0;
                } else if (previousHistogram == null || histogram == null) {
                    count++;
                } else {
                    count += (resets ? histogram.resetSince(previousHistogram, engine.scan())
                            : !histogram.sameAs(previousHistogram)) ? 1 : 0;
                }
            }
            first = false;
            previousValue = value;
            previousHistogram = histogram;
        }
        return count;
    }

    /**
     * {@code irate} and {@code idelta}: the change between a series' last two samples, as Prometheus's
     * {@code instantValue} takes it (v3.16), floats or histograms; {@code irate} takes a fall, or a histogram's counter
     * reset, as a counter starting again, and per second. Two of different kinds have none, with Prometheus's
     * warning, as {@code idelta} of histograms warns that they are not gauges.
     */
    private static List<Sample> instant(PromQlEngine engine, PromQlExpr arg, long t, boolean rate) {
        return reduced(engine, arg, t, range -> {
            List<Sample> result = new ArrayList<>();
            for (Series series : range) {
                engine.scan().work();
                if (series.samples() < 2) {
                    continue;
                }
                // The last two samples, of either kind, by time.
                long[] times = new long[2];
                double[] values = new double[2];
                PromQlHistogram[] histograms = new PromQlHistogram[2];
                lastTwo(series, times, values, histograms);
                double seconds = (times[1] - times[0]) / 1000.0;
                if (seconds == 0) {
                    continue;
                }
                SortedMap<String, String> labels = PromQlEngine.withoutName(series.labels());
                if (histograms[0] == null && histograms[1] == null) {
                    double difference = rate && values[1] < values[0] ? values[1] : values[1] - values[0];
                    result.add(new Sample(labels, t, rate ? difference / seconds : difference));
                } else if (histograms[0] != null && histograms[1] != null) {
                    if (!rate) {
                        notGauge(engine, series, arg);
                    }
                    PromQlHistogram difference = rate && histograms[1].resetSince(histograms[0], engine.scan())
                            ? histograms[1] : histograms[1].minus(histograms[0], engine.scan());
                    PromQlHistogram value = rate ? difference.divided(seconds) : difference;
                    result.add(new Sample(labels, t, 0, PromQlAggregations.held(value, engine.scan())));
                } else {
                    mixed(engine, series, arg);
                }
            }
            return PromQlEngine.unique(result);
        });
    }

    /** A series' last two samples by time, floats and histograms together. */
    private static void lastTwo(Series series, long[] times, double[] values, PromQlHistogram[] histograms) {
        int floats = series.size();
        int histogramCount = series.histograms().length;
        int nextFloat = floats - 1;
        int nextHistogram = histogramCount - 1;
        for (int slot = 1; slot >= 0; slot--) {
            boolean takeFloat = nextHistogram < 0 || nextFloat >= 0
                    && series.millis()[nextFloat] > series.histogramMillis()[nextHistogram];
            if (takeFloat) {
                times[slot] = series.millis()[nextFloat];
                values[slot] = series.values()[nextFloat--];
            } else {
                times[slot] = series.histogramMillis()[nextHistogram];
                histograms[slot] = series.histograms()[nextHistogram--];
            }
        }
    }

    private static void mixed(PromQlEngine engine, Series series, PromQlExpr arg) {
        engine.annotations().warning("encountered a mix of histograms and floats for metric name "
                + PromQlParameters.quote(metricName(series)), arg);
    }

    /** A histogram here has no counter reset hint, so none is a gauge histogram, which delta and idelta warn of. */
    private static void notGauge(PromQlEngine engine, Series series, PromQlExpr arg) {
        engine.annotations().warning("this native histogram metric is not a gauge: "
                + PromQlParameters.quote(metricName(series)), arg);
    }

    /**
     * {@code rate}, {@code increase} and {@code delta}: the change over the samples in range, counter resets added
     * back for a counter, extrapolated to the range's boundaries as Prometheus's {@code extrapolatedRate} does, and
     * for {@code rate} per second of the range; of floats or of histograms, a series of both having none, with
     * Prometheus's warning.
     */
    private static List<Sample> extrapolated(PromQlEngine engine, PromQlExpr arg, long t, String name) {
        boolean counter = !"delta".equals(name);
        long rangeMillis;
        long end;
        switch (arg) {
            case MatrixSelector matrix -> {
                rangeMillis = matrix.rangeMillis();
                end = engine.timeOf(matrix.vector().at(), matrix.vector().offsetMillis(), t);
            }
            case Subquery subquery -> {
                rangeMillis = subquery.rangeMillis();
                end = engine.timeOf(subquery.at(), subquery.offsetMillis(), t);
            }
            default -> throw new IllegalStateException("not a range: " + arg);
        }
        long start = end - rangeMillis;
        boolean rate = "rate".equals(name);
        return reduced(engine, arg, t, range -> {
            List<Sample> result = new ArrayList<>();
            for (Series series : range) {
                engine.scan().work();
                SortedMap<String, String> labels = PromQlEngine.withoutName(series.labels());
                int histograms = series.histograms().length;
                if (series.size() > 0 && histograms > 0) {
                    mixed(engine, series, arg);
                } else if (histograms >= 2) {
                    PromQlHistogram change = histogramChange(engine, series, counter, arg);
                    double factor = factor(series.histogramMillis(), start, end, rangeMillis, rate, counter,
                            series.histograms()[0].count(), change.count());
                    result.add(new Sample(labels, t, 0, PromQlAggregations.held(change.scaled(factor),
                            engine.scan())));
                } else if (series.size() >= 2) {
                    int last = series.size() - 1;
                    double change = series.values()[last] - series.values()[0];
                    if (counter) {
                        double previous = series.values()[0];
                        for (int i = 1; i < series.size(); i++) {
                            double current = series.values()[i];
                            if (current < previous) {
                                change += previous;
                            }
                            previous = current;
                        }
                    }
                    result.add(new Sample(labels, t, change * factor(series.millis(), start, end, rangeMillis, rate,
                            counter, series.values()[0], change)));
                }
            }
            return PromQlEngine.unique(result);
        });
    }

    /**
     * What a change over samples at {@code millis} is multiplied by to extrapolate it to the range's boundaries, as
     * Prometheus's {@code extrapolatedRate} computes it: a gap to a boundary up to 1.1 times the average interval is
     * extrapolated over, a longer one only by half an interval, and a counter no further back than it would take to
     * fall to zero, its first value, a float's or a histogram's count, against its change; per second for a rate.
     */
    private static double factor(long[] millis, long start, long end, long rangeMillis, boolean rate, boolean counter,
                                 double first, double change) {
        int last = millis.length - 1;
        double toStart = (millis[0] - start) / 1000.0;
        double toEnd = (end - millis[last]) / 1000.0;
        double sampled = (millis[last] - millis[0]) / 1000.0;
        double average = sampled / last;
        double threshold = average * 1.1;
        if (toStart >= threshold) {
            toStart = average / 2;
        }
        if (counter && change > 0 && first >= 0) {
            double toZero = sampled * (first / change);
            if (toZero < toStart) {
                toStart = toZero;
            }
        }
        if (toEnd >= threshold) {
            toEnd = average / 2;
        }
        double factor = sampled != 0 ? (sampled + toStart + toEnd) / sampled : 1;
        if (rate) {
            factor /= rangeMillis / 1000.0;
        }
        return factor;
    }

    /**
     * The change of a series' histograms over the range, as Prometheus's {@code histogramRate} takes it (v3.16): the
     * last at the coarsest schema of the range less the first, for a counter the first taken as empty when the second
     * follows a reset, and each histogram before a reset added back; {@code delta} takes no reset and warns that the
     * histograms are not gauges.
     */
    private static PromQlHistogram histogramChange(PromQlEngine engine, Series series, boolean counter,
                                                   PromQlExpr arg) {
        PromQlHistogram[] points = series.histograms();
        PromQlHistogram previous = points[0];
        PromQlHistogram last = points[points.length - 1];
        if (counter && points[1].resetSince(previous, engine.scan())) {
            previous = new PromQlHistogram(points[1].schema(), 0, 0, 0, 0, 0, new double[0], 0, new double[0]);
        }
        int minSchema = Math.min(last.schema(), previous.schema());
        if (counter) {
            for (int i = 1; i < points.length - 1; i++) {
                minSchema = Math.min(minSchema, points[i].schema());
            }
        }
        // The last histogram's buckets merged to the coarsest schema are counted while they are taken from.
        long merged = last.schema() > minSchema ? last.bytes() : 0;
        engine.scan().hold(0, merged);
        PromQlHistogram change;
        try {
            change = last.atSchema(minSchema).minus(previous, engine.scan());
        } finally {
            engine.scan().release(0, merged);
        }
        if (counter) {
            for (int i = 1; i < points.length; i++) {
                engine.scan().work();
                if (points[i].resetSince(previous, engine.scan())) {
                    change = change.plus(previous, engine.scan());
                }
                previous = points[i];
            }
        } else {
            notGauge(engine, series, arg);
        }
        return change;
    }

    /**
     * The least-squares slope per second of a series' samples and their value at {@code interceptMillis}, as
     * Prometheus's {@code linearRegression}.
     */
    private static double[] regression(Series series, long interceptMillis) {
        double n = 0;
        double sumX = 0;
        double sumY = 0;
        double sumXY = 0;
        double sumX2 = 0;
        boolean constant = true;
        double first = series.values()[0];
        for (int i = 0; i < series.size(); i++) {
            double x = (series.millis()[i] - interceptMillis) / 1000.0;
            double y = series.values()[i];
            constant &= y == first;
            n++;
            sumX += x;
            sumY += y;
            sumXY += x * y;
            sumX2 += x * x;
        }
        if (constant && Double.isFinite(first)) {
            return new double[] {0, first};
        }
        double covXY = sumXY - sumX * sumY / n;
        double varX = sumX2 - sumX * sumX / n;
        double slope = covXY / varX;
        double intercept = sumY / n - slope * sumX / n;
        return new double[] {slope, intercept};
    }

    /**
     * A float as Prometheus writes a sample value ({@code strconv.FormatFloat(v, 'f', -1, 64)}): the shortest decimal
     * that reads back as it, never in exponent notation; {@code NaN}, {@code +Inf} and {@code -Inf} as Prometheus
     * spells them.
     */
    /**
     * A value as Prometheus's API writes one ({@code jsonutil.MarshalFloat}): as {@link #format} does, but with an
     * exponent, as Go's {@code 'e'} format writes one, below 1e-6 and from 1e21 on.
     */
    static String formatJson(double value) {
        double magnitude = Math.abs(value);
        if (magnitude != 0 && Double.isFinite(value) && (magnitude < 1e-6 || magnitude >= 1e21)) {
            return exponential(value);
        }
        return format(value);
    }

    /** A finite, non-zero double in Go's shortest {@code 'e'} format: {@code 1.5e-07}, {@code 1e+21}. */
    static String exponential(double value) {
        BigDecimal decimal = new BigDecimal(Double.toString(Math.abs(value))).stripTrailingZeros();
        String digits = decimal.unscaledValue().toString();
        int exponent = digits.length() - decimal.scale() - 1;
        String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
        String power = String.valueOf(Math.abs(exponent));
        return (value < 0 ? "-" : "") + mantissa + "e" + (exponent < 0 ? "-" : "+") + (power.length() < 2 ? "0" : "")
                + power;
    }

    static String format(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "+Inf" : "-Inf";
        }
        if (value == 0) {
            return 1 / value < 0 ? "-0" : "0";
        }
        return new BigDecimal(Double.toString(value)).stripTrailingZeros().toPlainString();
    }
}
