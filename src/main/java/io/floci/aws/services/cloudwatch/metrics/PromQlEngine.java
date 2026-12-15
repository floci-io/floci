package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Aggregate;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.At;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Binary;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Call;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Matching;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.MatrixSelector;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.NumberLiteral;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Paren;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.StringLiteral;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Subquery;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Unary;
import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.VectorSelector;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Matrix;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Sample;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Scalar;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Series;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Text;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Vector;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Evaluates a PromQL expression at a time as Prometheus 3.0 does over float samples: a selector takes each series'
 * latest sample in the 5 minutes up to the evaluation time ({@code --query.lookback-delta}'s default), a range
 * selector or subquery the samples in its range, left-open, and operators, aggregations and functions follow
 * Prometheus's {@code promql/engine.go}, dropping the metric name where it does. An operation that cannot be
 * evaluated, such as vector matching that finds several series on its "one" side, is refused with a 422
 * {@code execution} error and Prometheus's message.
 */
final class PromQlEngine {

    static final long LOOKBACK_MILLIS = Duration.ofMinutes(5).toMillis();
    /** The step of a subquery that gives none: Prometheus's default evaluation interval. */
    static final long DEFAULT_STEP_MILLIS = Duration.ofMinutes(1).toMillis();
    /** The labels of a scalar's values over a range: none. */
    private static final SortedMap<String, String> NO_LABELS = Collections.unmodifiableSortedMap(new TreeMap<>());

    private final PromQlData data;
    private final PromQlScan scan;
    private final long queryStart;
    private final long queryEnd;
    /** The samples each range a selector or subquery built holds, until {@link #release}. */
    private final Map<List<Series>, Long> held = new IdentityHashMap<>();

    private final PromQlAnnotations annotations;

    PromQlEngine(PromQlData data, PromQlScan scan, long queryStart, long queryEnd) {
        this(data, scan, queryStart, queryEnd, PromQlAnnotations.none());
    }

    PromQlEngine(PromQlData data, PromQlScan scan, long queryStart, long queryEnd, PromQlAnnotations annotations) {
        this.data = data;
        this.scan = scan;
        this.queryStart = queryStart;
        this.queryEnd = queryEnd;
        this.annotations = annotations;
    }

    PromQlScan scan() {
        return scan;
    }

    PromQlAnnotations annotations() {
        return annotations;
    }

    PromQlValue eval(PromQlExpr expr, long t) {
        scan.work();
        PromQlValue value = switch (expr) {
            case NumberLiteral number -> new Scalar(number.value());
            case StringLiteral string -> new Text(string.value());
            case Paren paren -> eval(paren.expr(), t);
            case VectorSelector vector -> new Vector(instant(vector, t));
            case MatrixSelector matrix -> new Matrix(range(matrix, t));
            case Subquery subquery -> new Matrix(subquery(subquery, t));
            case Unary unary -> unary(unary, t);
            case Binary binary -> binary(binary, t);
            case Aggregate aggregate -> new Vector(PromQlAggregations.aggregate(this, aggregate, t));
            case Call call -> PromQlCalls.call(this, call, t);
        };
        // Each vector computed is held, as Prometheus's --query.max-samples counts the samples a query computes, its
        // label sets counted once however many vectors carry them on.
        if (value instanceof Vector vector && !(expr instanceof Paren)) {
            scan.write((long) vector.samples().size() * PromQlScan.COMPUTED_SAMPLE_BYTES);
            for (Sample sample : vector.samples()) {
                scan.labels(sample.labels());
                if (sample.histogram() != null) {
                    scan.histogram(sample.histogram());
                }
            }
        }
        return value;
    }

    Vector vector(PromQlExpr expr, long t) {
        return (Vector) eval(expr, t);
    }

    double scalar(PromQlExpr expr, long t) {
        return ((Scalar) eval(expr, t)).value();
    }

    // ---------------------------------------------------------------------------------------------- selectors

    /** The time a selector or subquery with these modifiers reads at, for an evaluation at {@code t}. */
    long timeOf(At at, long offsetMillis, long t) {
        long base = at == null ? t : at.start() ? queryStart : at.end() ? queryEnd : at.millis();
        return minus(base, offsetMillis);
    }

    /** {@code a - b}, held at the bounds of a {@code long} rather than wrapping around. */
    static long minus(long a, long b) {
        try {
            return Math.subtractExact(a, b);
        } catch (ArithmeticException e) {
            return b > 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    private List<Sample> instant(VectorSelector vector, long t) {
        long at = timeOf(vector.at(), vector.offsetMillis(), t);
        List<Sample> samples = new ArrayList<>();
        for (Series series : data.select(vector.selector(), scan::work)) {
            int last = PromQlData.after(series.millis(), at) - 1;
            int lastHistogram = PromQlData.after(series.histogramMillis(), at) - 1;
            long floatTime = last >= 0 ? series.millis()[last] : Long.MIN_VALUE;
            long histogramTime = lastHistogram >= 0 ? series.histogramMillis()[lastHistogram] : Long.MIN_VALUE;
            // "Time series are only returned if their most recent sample is less than the lookback period ago":
            // left-open in Prometheus 3, a sample exactly the lookback period old is stale. The latest sample is a
            // float or a histogram, whichever is later.
            if (histogramTime > floatTime && histogramTime > at - LOOKBACK_MILLIS) {
                samples.add(new Sample(series.labels(), histogramTime, 0, series.histograms()[lastHistogram]));
            } else if (last >= 0 && floatTime > at - LOOKBACK_MILLIS) {
                samples.add(new Sample(series.labels(), floatTime, series.values()[last]));
            }
        }
        return samples;
    }

    /**
     * The samples of each series a range selector selects in {@code (time - range, time]}, held against what the query
     * may hold until {@link #release} gives them back.
     */
    List<Series> range(MatrixSelector matrix, long t) {
        long end = timeOf(matrix.vector().at(), matrix.vector().offsetMillis(), t);
        long start = minus(end, matrix.rangeMillis());
        List<Series> result = new ArrayList<>();
        long samples = 0;
        for (Series series : data.select(matrix.vector().selector(), scan::work)) {
            int from = PromQlData.after(series.millis(), start);
            int to = PromQlData.after(series.millis(), end);
            int histogramFrom = PromQlData.after(series.histogramMillis(), start);
            int histogramTo = PromQlData.after(series.histogramMillis(), end);
            int count = (to - from) + (histogramTo - histogramFrom);
            if (count > 0) {
                // A range shares its histograms with the loaded series, so only its sample arrays are its own.
                scan.hold(count, 0);
                samples += count;
                result.add(new Series(series.labels(), Arrays.copyOfRange(series.millis(), from, to),
                        Arrays.copyOfRange(series.values(), from, to),
                        Arrays.copyOfRange(series.histogramMillis(), histogramFrom, histogramTo),
                        Arrays.copyOfRange(series.histograms(), histogramFrom, histogramTo)));
            }
        }
        held.put(result, samples);
        return result;
    }

    /**
     * Gives back the samples of a range the query no longer holds, once a function has reduced it; its label sets
     * stay counted, as what the function made of it may carry them.
     */
    void release(List<Series> range) {
        Long samples = held.remove(range);
        if (samples != null) {
            scan.release(samples, 0);
        }
    }

    /**
     * The inner expression evaluated at each multiple of the step in {@code (time - range, time]}, each series' values
     * gathered in time order and held against what the query may hold until {@link #release} gives them back.
     */
    List<Series> subquery(Subquery subquery, long t) {
        long end = timeOf(subquery.at(), subquery.offsetMillis(), t);
        long step = subquery.stepMillis() > 0 ? subquery.stepMillis() : DEFAULT_STEP_MILLIS;
        long start = minus(end, subquery.rangeMillis());
        long first = Math.floorDiv(start, step) * step;
        if (first <= start) {
            first += step;
        }
        List<Series> result = steps(subquery.expr(), first, end, step);
        long samples = 0;
        for (Series series : result) {
            // Histogram samples too, which the steps gathered as they did floats.
            samples += series.samples();
        }
        held.put(result, samples);
        return result;
    }

    /**
     * {@code expr} evaluated at each step from {@code first} to {@code end}, both included, as a range query and a
     * subquery evaluate it: each series' values at the steps it has one, a scalar's as a series with no labels. What
     * a step builds is given back once its values are taken, and the samples and label sets kept are counted.
     */
    List<Series> steps(PromQlExpr expr, long first, long end, long step) {
        Map<SortedMap<String, String>, PromQlPoints> points = new LinkedHashMap<>();
        for (long time = first; time <= end; time += step) {
            PromQlScan.Mark mark = scan.mark();
            List<Sample> samples;
            try {
                samples = switch (eval(expr, time)) {
                    case Scalar scalar -> List.of(new Sample(NO_LABELS, time, scalar.value()));
                    case Vector vector -> vector.samples();
                    default -> throw new IllegalStateException("not a scalar or an instant vector: " + expr);
                };
            } finally {
                // What this step built is kept only as far as the steps keep it, counted below.
                scan.forgetSince(mark);
            }
            for (Sample sample : samples) {
                scan.gather();
                PromQlPoints series = points.get(sample.labels());
                if (series == null) {
                    // A label set the steps keep is counted until the query ends.
                    scan.labels(sample.labels());
                    series = new PromQlPoints();
                    points.put(sample.labels(), series);
                }
                if (sample.histogram() != null) {
                    // As is a histogram they keep.
                    scan.histogram(sample.histogram());
                }
                series.add(time, sample.value(), sample.histogram());
            }
            if (time > Long.MAX_VALUE - step) {
                break;
            }
        }
        List<Series> result = new ArrayList<>(points.size());
        for (Map.Entry<SortedMap<String, String>, PromQlPoints> entry : points.entrySet()) {
            result.add(entry.getValue().series(entry.getKey()));
            scan.gathered(entry.getValue().size());
        }
        return result;
    }

    // ---------------------------------------------------------------------------------------------- operators

    private PromQlValue unary(Unary unary, long t) {
        PromQlValue operand = eval(unary.expr(), t);
        if (!unary.negate()) {
            return operand;
        }
        if (operand instanceof Scalar scalar) {
            return new Scalar(-scalar.value());
        }
        List<Sample> negated = new ArrayList<>();
        for (Sample sample : ((Vector) operand).samples()) {
            // A histogram negated, as Prometheus negates one: each component times -1.
            negated.add(sample.histogram() == null
                    ? new Sample(withoutName(sample.labels()), sample.millis(), -sample.value())
                    : new Sample(withoutName(sample.labels()), sample.millis(), 0, sample.histogram().scaled(-1)));
        }
        return new Vector(unique(negated));
    }

    private PromQlValue binary(Binary binary, long t) {
        PromQlValue lhs = eval(binary.lhs(), t);
        PromQlValue rhs = eval(binary.rhs(), t);
        String op = binary.op();
        if (lhs instanceof Scalar left && rhs instanceof Scalar right) {
            Double result = apply(op, left.value(), right.value());
            return new Scalar(isComparison(op) ? (result == null ? 0 : 1) : result);
        }
        if (lhs instanceof Vector left && rhs instanceof Scalar right) {
            return new Vector(vectorScalar(binary, left, right.value(), false, t));
        }
        if (lhs instanceof Scalar left && rhs instanceof Vector right) {
            return new Vector(vectorScalar(binary, right, left.value(), true, t));
        }
        Vector left = (Vector) lhs;
        Vector right = (Vector) rhs;
        return new Vector(switch (op) {
            case "and" -> and(left, right, binary.matching());
            case "or" -> or(left, right, binary.matching());
            case "unless" -> unless(left, right, binary.matching());
            default -> vectorVector(binary, left, right);
        });
    }

    /**
     * A binary operator on two vector elements, either of which may be a histogram, as Prometheus's
     * {@code vectorElemBinop} applies it (v3.16): a histogram may be added to or taken from another, compared with
     * {@code ==} or {@code !=}, multiplied by a float or divided by one; any other pairing, {@code incompatible},
     * gives no element at all, {@code bool} or not, and names the incompatible types in {@code info}. A histogram it
     * builds is counted against the query as it is built.
     */
    record Element(double value, PromQlHistogram histogram, boolean keep, String info) {

        boolean incompatible() {
            return info != null;
        }
    }

    private Element element(String op, double lhs, double rhs, PromQlHistogram lhsHistogram,
                            PromQlHistogram rhsHistogram) {
        if (lhsHistogram == null && rhsHistogram == null) {
            Double value = apply(op, lhs, rhs);
            return new Element(value == null ? 0 : value, null, value != null, null);
        }
        if (lhsHistogram == null) {
            return "*".equals(op) ? built(rhsHistogram.scaled(lhs)) : incompatible("float", op, "histogram");
        }
        if (rhsHistogram == null) {
            return switch (op) {
                case "*" -> built(lhsHistogram.scaled(rhs));
                case "/" -> built(lhsHistogram.divided(rhs));
                default -> incompatible("histogram", op, "float");
            };
        }
        return switch (op) {
            case "+" -> built(lhsHistogram.plus(rhsHistogram, scan));
            case "-" -> built(lhsHistogram.minus(rhsHistogram, scan));
            case "==" -> new Element(0, lhsHistogram, lhsHistogram.sameAs(rhsHistogram), null);
            case "!=" -> new Element(0, lhsHistogram, !lhsHistogram.sameAs(rhsHistogram), null);
            default -> incompatible("histogram", op, "histogram");
        };
    }

    private Element built(PromQlHistogram histogram) {
        return new Element(0, PromQlAggregations.held(histogram, scan), true, null);
    }

    private static Element incompatible(String lhsType, String op, String rhsType) {
        return new Element(0, null, false, "incompatible sample types encountered for binary operator "
                + PromQlParameters.quote(op) + ": " + lhsType + " " + op + " " + rhsType);
    }

    /**
     * {@code lhs op rhs} on floats: the result of an arithmetic operator, or for a comparison the left value when it
     * holds and null when it does not.
     */
    static Double apply(String op, double lhs, double rhs) {
        return switch (op) {
            case "+" -> lhs + rhs;
            case "-" -> lhs - rhs;
            case "*" -> lhs * rhs;
            case "/" -> lhs / rhs;
            case "%" -> lhs % rhs;
            case "^" -> Math.pow(lhs, rhs);
            case "atan2" -> Math.atan2(lhs, rhs);
            case "==" -> lhs == rhs ? lhs : null;
            case "!=" -> lhs != rhs ? lhs : null;
            case ">" -> lhs > rhs ? lhs : null;
            case "<" -> lhs < rhs ? lhs : null;
            case ">=" -> lhs >= rhs ? lhs : null;
            case "<=" -> lhs <= rhs ? lhs : null;
            default -> throw new IllegalStateException("not a float operator: " + op);
        };
    }

    static boolean isComparison(String op) {
        return switch (op) {
            case "==", "!=", ">", "<", ">=", "<=" -> true;
            default -> false;
        };
    }

    private static boolean dropsName(String op) {
        return switch (op) {
            case "+", "-", "*", "/", "%", "^", "atan2" -> true;
            default -> false;
        };
    }

    private List<Sample> vectorScalar(Binary binary, Vector vector, double scalar, boolean swap, long t) {
        String op = binary.op();
        boolean returnBool = binary.returnBool();
        List<Sample> result = new ArrayList<>();
        for (Sample sample : vector.samples()) {
            scan.work();
            double left = swap ? scalar : sample.value();
            double right = swap ? sample.value() : scalar;
            PromQlHistogram leftHistogram = swap ? null : sample.histogram();
            PromQlHistogram rightHistogram = swap ? sample.histogram() : null;
            Element element = element(op, left, right, leftHistogram, rightHistogram);
            if (element.incompatible()) {
                // As Prometheus's VectorscalarBinop: no element, and the note, about the operation.
                annotations.info(element.info(), binary);
                continue;
            }
            boolean keep = element.keep();
            double out = element.value();
            PromQlHistogram histogram = element.histogram();
            if (isComparison(op) && swap) {
                // A scalar on the left of a comparison still yields the vector element's value.
                out = right;
                histogram = rightHistogram;
            }
            if (returnBool) {
                out = keep ? 1 : 0;
                keep = true;
            }
            if (keep) {
                SortedMap<String, String> labels = dropsName(op) || returnBool ? withoutName(sample.labels())
                        : sample.labels();
                result.add(new Sample(labels, t, out, histogram));
            }
        }
        return dropsName(op) || returnBool ? unique(result) : result;
    }

    private List<Sample> vectorVector(Binary binary, Vector lhs, Vector rhs) {
        String op = binary.op();
        Matching matching = binary.matching();
        boolean returnBool = binary.returnBool();
        if (lhs.samples().isEmpty() || rhs.samples().isEmpty()) {
            // Nothing can match, as Prometheus short-circuits before looking for duplicates.
            return List.of();
        }
        boolean oneToMany = matching.card() == Matching.Card.ONE_TO_MANY;
        List<Sample> many = oneToMany ? rhs.samples() : lhs.samples();
        List<Sample> one = oneToMany ? lhs.samples() : rhs.samples();
        long[] charged = {0};
        try {
            String[] info = new String[1];
            List<Sample> result = vectorVector(op, many, one, oneToMany, matching, returnBool, charged, info);
            if (info[0] != null) {
                // The last incompatible pairing, as Prometheus's VectorBinop returns it, about the operation.
                annotations.info(info[0], binary);
            }
            return result;
        } finally {
            scan.release(0, charged[0]);
        }
    }

    /** Matches {@code many} with {@code one}, holding the signatures it keeps while it runs, counted in charged. */
    private List<Sample> vectorVector(String op, List<Sample> many, List<Sample> one, boolean oneToMany,
                                      Matching matching, boolean returnBool, long[] charged, String[] info) {
        Map<SortedMap<String, String>, Sample> ones = new HashMap<>();
        for (Sample sample : one) {
            scan.work();
            SortedMap<String, String> signature = kept(signature(sample.labels(), matching), charged);
            Sample duplicate = ones.put(signature, sample);
            if (duplicate != null) {
                throw execution("found duplicate series for the match group " + labelsText(signature) + " on the "
                        + (oneToMany ? "left" : "right") + " hand-side of the operation: ["
                        + labelsText(sample.labels()) + ", " + labelsText(duplicate.labels())
                        + "];many-to-many matching not allowed: matching labels must be unique on one side");
            }
        }
        Map<SortedMap<String, String>, Set<SortedMap<String, String>>> matched = new HashMap<>();
        List<Sample> result = new ArrayList<>();
        for (Sample sample : many) {
            scan.work();
            SortedMap<String, String> signature = signature(sample.labels(), matching);
            Sample other = ones.get(signature);
            if (other == null) {
                continue;
            }
            double left = oneToMany ? other.value() : sample.value();
            double right = oneToMany ? sample.value() : other.value();
            Element element = element(op, left, right, oneToMany ? other.histogram() : sample.histogram(),
                    oneToMany ? sample.histogram() : other.histogram());
            if (element.incompatible()) {
                info[0] = element.info();
                continue;
            }
            boolean keep = element.keep();
            double out = element.value();
            PromQlHistogram histogram = element.histogram();
            if (returnBool) {
                out = keep ? 1 : 0;
                histogram = null;
            } else if (!keep) {
                continue;
            }
            SortedMap<String, String> labels = resultLabels(sample.labels(), other.labels(), op, matching);
            if (returnBool) {
                labels = withoutName(labels);
            }
            Set<SortedMap<String, String>> seen = matched.get(signature);
            if (matching.card() == Matching.Card.ONE_TO_ONE) {
                if (seen != null) {
                    throw execution("multiple matches for labels: many-to-one matching must be explicit "
                            + "(group_left/group_right)");
                }
                matched.put(kept(signature, charged), Set.of());
            } else {
                if (seen == null) {
                    seen = new HashSet<>();
                    matched.put(kept(signature, charged), seen);
                }
                if (!seen.add(labels)) {
                    throw execution("multiple matches for labels: grouping labels must ensure unique matches");
                }
            }
            result.add(new Sample(labels, sample.millis(), out, histogram));
        }
        return unique(result);
    }

    private static SortedMap<String, String> resultLabels(SortedMap<String, String> many,
                                                          SortedMap<String, String> one, String op, Matching matching) {
        SortedMap<String, String> labels = new TreeMap<>(many);
        if (dropsName(op)) {
            labels.remove(PromQlSeries.NAME);
            labels.remove(PromQlSeries.TYPE);
        }
        if (matching.card() == Matching.Card.ONE_TO_ONE) {
            if (matching.on()) {
                labels.keySet().retainAll(matching.labels());
            } else {
                matching.labels().forEach(labels::remove);
            }
        }
        for (String label : matching.include()) {
            String value = one.get(label);
            if (value != null && !value.isEmpty()) {
                labels.put(label, value);
            } else {
                labels.remove(label);
            }
        }
        return labels;
    }

    private List<Sample> and(Vector lhs, Vector rhs, Matching matching) {
        return filtered(lhs, rhs, matching, true);
    }

    private List<Sample> or(Vector lhs, Vector rhs, Matching matching) {
        long[] charged = {0};
        try {
            Set<SortedMap<String, String>> left = signatures(lhs, matching, charged);
            List<Sample> result = new ArrayList<>(lhs.samples());
            for (Sample sample : rhs.samples()) {
                if (!left.contains(signature(sample.labels(), matching))) {
                    result.add(sample);
                }
            }
            return result;
        } finally {
            scan.release(0, charged[0]);
        }
    }

    private List<Sample> unless(Vector lhs, Vector rhs, Matching matching) {
        return filtered(lhs, rhs, matching, false);
    }

    /** The samples of {@code lhs} whose signature {@code rhs} has, for {@code and}, or has not, for {@code unless}. */
    private List<Sample> filtered(Vector lhs, Vector rhs, Matching matching, boolean having) {
        long[] charged = {0};
        try {
            Set<SortedMap<String, String>> right = signatures(rhs, matching, charged);
            List<Sample> result = new ArrayList<>();
            for (Sample sample : lhs.samples()) {
                if (right.contains(signature(sample.labels(), matching)) == having) {
                    result.add(sample);
                }
            }
            return result;
        } finally {
            scan.release(0, charged[0]);
        }
    }

    /** The signatures of a vector's samples, held while the operation building them runs, counted in charged. */
    private Set<SortedMap<String, String>> signatures(Vector vector, Matching matching, long[] charged) {
        Set<SortedMap<String, String>> signatures = new HashSet<>();
        for (Sample sample : vector.samples()) {
            scan.work();
            SortedMap<String, String> signature = signature(sample.labels(), matching);
            if (!signatures.contains(signature)) {
                signatures.add(kept(signature, charged));
            }
        }
        return signatures;
    }

    /** Holds a signature an operation keeps until it ends, adding what it takes to {@code charged}. */
    private SortedMap<String, String> kept(SortedMap<String, String> signature, long[] charged) {
        long bytes = PromQlScan.labelBytes(signature) + PromQlScan.ENTRY_BYTES;
        scan.hold(0, bytes);
        charged[0] += bytes;
        return signature;
    }

    /**
     * The labels two series are matched on: those {@code on} lists, or all but those {@code ignoring} lists and the
     * metric name.
     */
    static SortedMap<String, String> signature(SortedMap<String, String> labels, Matching matching) {
        SortedMap<String, String> signature = new TreeMap<>();
        if (matching.on()) {
            for (String label : matching.labels()) {
                String value = labels.get(label);
                if (value != null) {
                    signature.put(label, value);
                }
            }
        } else {
            signature.putAll(labels);
            signature.remove(PromQlSeries.NAME);
            matching.labels().forEach(signature::remove);
        }
        return signature;
    }

    // ---------------------------------------------------------------------------------------------- helpers

    /**
     * {@code labels} without the metric name, and without {@code __type__}, which Prometheus drops with the name as
     * one of the labels describing the metric.
     */
    static SortedMap<String, String> withoutName(SortedMap<String, String> labels) {
        if (!labels.containsKey(PromQlSeries.NAME) && !labels.containsKey(PromQlSeries.TYPE)) {
            return labels;
        }
        SortedMap<String, String> without = new TreeMap<>(labels);
        without.remove(PromQlSeries.NAME);
        without.remove(PromQlSeries.TYPE);
        return without;
    }

    /** {@code samples}, refused as Prometheus refuses a vector holding two series of the same labels. */
    static List<Sample> unique(List<Sample> samples) {
        Set<SortedMap<String, String>> seen = new HashSet<>();
        for (Sample sample : samples) {
            if (!seen.add(sample.labels())) {
                throw execution("vector cannot contain metrics with the same labelset");
            }
        }
        return samples;
    }

    static PromQlException execution(String message) {
        return new PromQlException(422, PromQlException.EXECUTION, message);
    }

    /** Labels as Prometheus prints a label set: {@code {a="1", b="2"}}. */
    static String labelsText(SortedMap<String, String> labels) {
        StringBuilder text = new StringBuilder("{");
        for (Map.Entry<String, String> label : labels.entrySet()) {
            if (text.length() > 1) {
                text.append(", ");
            }
            text.append(label.getKey()).append('=').append(PromQlParameters.quote(label.getValue()));
        }
        return text.append('}').toString();
    }

    /** Samples ordered by their labels, as Prometheus orders a selector's series. */
    static final Comparator<Sample> BY_LABELS = (left, right) -> PromQlSeries.ORDER.compare(left.labels(),
            right.labels());

    // ---------------------------------------------------------------------------------------------- planning

    /** Every series selector of an expression, those of range selectors and subqueries included. */
    static List<PromQlSelector> selectors(PromQlExpr expr) {
        List<PromQlSelector> selectors = new ArrayList<>();
        collect(expr, selectors);
        return selectors;
    }

    private static void collect(PromQlExpr expr, List<PromQlSelector> selectors) {
        switch (expr) {
            case VectorSelector vector -> selectors.add(vector.selector());
            case MatrixSelector matrix -> selectors.add(matrix.vector().selector());
            case Subquery subquery -> collect(subquery.expr(), selectors);
            case Paren paren -> collect(paren.expr(), selectors);
            case Unary unary -> collect(unary.expr(), selectors);
            case Binary binary -> {
                collect(binary.lhs(), selectors);
                collect(binary.rhs(), selectors);
            }
            case Aggregate aggregate -> {
                collect(aggregate.expr(), selectors);
                if (aggregate.param() != null) {
                    collect(aggregate.param(), selectors);
                }
            }
            case Call call -> call.args().forEach(arg -> collect(arg, selectors));
            case NumberLiteral ignored -> {
            }
            case StringLiteral ignored -> {
            }
        }
    }

    /** A selector of an expression and the times, from and to inclusive, it reads samples at. */
    record Read(PromQlSelector selector, long from, long to) {
    }

    /**
     * What each selector of an expression evaluated from {@code start} to {@code end} reads, with {@code queryStart}
     * and {@code queryEnd} the times an {@code @ start()} or {@code @ end()} names.
     */
    static List<Read> reads(PromQlExpr expr, long start, long end, long queryStart, long queryEnd) {
        List<Read> reads = new ArrayList<>();
        span(expr, start, end, queryStart, queryEnd, reads);
        return reads;
    }

    private static void span(PromQlExpr expr, long start, long end, long queryStart, long queryEnd,
                             List<Read> reads) {
        switch (expr) {
            case VectorSelector vector -> cover(vector.selector(), vector.at(), vector.offsetMillis(), LOOKBACK_MILLIS,
                    start, end, queryStart, queryEnd, reads);
            case MatrixSelector matrix -> cover(matrix.vector().selector(), matrix.vector().at(),
                    matrix.vector().offsetMillis(), matrix.rangeMillis(), start, end, queryStart, queryEnd, reads);
            case Subquery subquery -> {
                long[] inner = shifted(subquery.at(), subquery.offsetMillis(), start, end, queryStart, queryEnd);
                span(subquery.expr(), minus(inner[0], subquery.rangeMillis()), inner[1], queryStart, queryEnd,
                        reads);
            }
            case Paren paren -> span(paren.expr(), start, end, queryStart, queryEnd, reads);
            case Unary unary -> span(unary.expr(), start, end, queryStart, queryEnd, reads);
            case Binary binary -> {
                span(binary.lhs(), start, end, queryStart, queryEnd, reads);
                span(binary.rhs(), start, end, queryStart, queryEnd, reads);
            }
            case Aggregate aggregate -> {
                span(aggregate.expr(), start, end, queryStart, queryEnd, reads);
                if (aggregate.param() != null) {
                    span(aggregate.param(), start, end, queryStart, queryEnd, reads);
                }
            }
            case Call call -> call.args().forEach(arg -> span(arg, start, end, queryStart, queryEnd, reads));
            case NumberLiteral ignored -> {
            }
            case StringLiteral ignored -> {
            }
        }
    }

    private static void cover(PromQlSelector selector, At at, long offsetMillis, long rangeMillis, long start,
                              long end, long queryStart, long queryEnd, List<Read> reads) {
        long[] times = shifted(at, offsetMillis, start, end, queryStart, queryEnd);
        reads.add(new Read(selector, minus(times[0], rangeMillis), times[1]));
    }

    private static long[] shifted(At at, long offsetMillis, long start, long end, long queryStart, long queryEnd) {
        if (at == null) {
            return new long[] {minus(start, offsetMillis), minus(end, offsetMillis)};
        }
        long pinned = at.start() ? queryStart : at.end() ? queryEnd : at.millis();
        return new long[] {minus(pinned, offsetMillis), minus(pinned, offsetMillis)};
    }
}
