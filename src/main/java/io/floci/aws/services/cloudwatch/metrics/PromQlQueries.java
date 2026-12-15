package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Matrix;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Series;
import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Vector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * CloudWatch's QueryMetrics, a PromQL expression evaluated at one time ({@code /api/v1/query}) or at each step of a
 * range ({@code /api/v1/query_range}) over the OTLP metrics of the caller's account in the request's Region, which
 * {@link OtlpMetricsService}'s account-aware store holds apart from every other account's.
 *
 * <p>The user guide requires an expression to select a metric by name ("Selecting series only by labels, without a
 * metric name, is not supported"), so each of its series selectors has to match the metric name exactly. A result
 * holds at most 500 series, fewer with {@code limit}: "When the result set exceeds the per-call cap, CloudWatch returns
 * a truncated result array and includes a message in the warnings field". The query reads the stored metrics once,
 * for every selector and the whole time it covers, bounded as {@link PromQlScan} bounds it.
 */
@ApplicationScoped
public class PromQlQueries {

    static final int MAX_SERIES = 500;

    private final OtlpMetricsService metrics;
    private final RequestContext requestContext;
    private final PromQlScan.Limits limits;

    /**
     * A query's result at its evaluation time, the warnings and informational annotations its envelope carries, and
     * the memory charge of what it holds, kept until the response holding it has been written ({@link #close}).
     */
    record Result(PromQlValue value, long millis, List<String> warnings, List<String> infos,
                  PromQlScan.Charge charge) implements AutoCloseable {

        @Override
        public void close() {
            charge.close();
        }
    }

    @Inject
    public PromQlQueries(OtlpMetricsService metrics, RequestContext requestContext) {
        this(metrics, requestContext, PromQlScan.Limits.GUIDE);
    }

    PromQlQueries(OtlpMetricsService metrics, RequestContext requestContext, PromQlScan.Limits limits) {
        this.metrics = metrics;
        this.requestContext = requestContext;
        this.limits = limits;
    }

    /**
     * {@code query} evaluated at {@code millis}. Once evaluated, the query gives back all it held but what its result
     * holds, which the result keeps counted until it is closed, as the response writing it does once written.
     */
    Result instant(String query, long millis, Integer limit) {
        // The selectors' regular expressions and label_replace's share the request's one budget.
        PromQlRegex.Budget regexes = new PromQlRegex.Budget();
        PromQlParser.Parsed parsed = parse(query, regexes, false);
        PromQlExpr expr = parsed.expr();
        PromQlAnnotations annotations = parsed.annotations();
        try (PromQlScan scan = new PromQlScan(limits, regexes)) {
            annotations.chargeTo(scan);
            PromQlData data = load(scan, PromQlEngine.reads(expr, millis, millis, millis, millis));
            PromQlValue value = new PromQlEngine(data, scan, millis, millis, annotations).eval(expr, millis);
            return capped(value, millis, limit == null ? MAX_SERIES : limit, scan, annotations);
        }
    }

    /**
     * {@code query} evaluated at each {@code step} from {@code start} to {@code end}, both included, as Prometheus
     * evaluates a range query: a matrix of each series' values at the steps it has one, a scalar's as a series with no
     * labels, in order of their labels, as Prometheus sorts a range query's result. The result keeps its charge as an
     * instant query's does.
     */
    Result range(String query, long start, long end, long step, Integer limit) {
        PromQlRegex.Budget regexes = new PromQlRegex.Budget();
        PromQlParser.Parsed parsed = parse(query, regexes, true);
        PromQlExpr expr = parsed.expr();
        PromQlAnnotations annotations = parsed.annotations();
        try (PromQlScan scan = new PromQlScan(limits, regexes)) {
            annotations.chargeTo(scan);
            PromQlData data = load(scan, PromQlEngine.reads(expr, start, end, start, end));
            List<Series> series = new ArrayList<>(new PromQlEngine(data, scan, start, end, annotations).steps(expr,
                    start, end, step));
            series.sort(Comparator.comparing(Series::labels, PromQlSeries.ORDER));
            return capped(new Matrix(series), end, limit == null ? MAX_SERIES : limit, scan, annotations);
        }
    }

    private PromQlData load(PromQlScan scan, List<PromQlEngine.Read> reads) {
        String region = requestContext.getRegion();
        return PromQlData.load(scan, metrics.eachRequest(region), requestContext.getAccountId(), region, reads);
    }

    /** A query's expression, refused unless each of its series selectors names a metric. */
    static PromQlExpr parse(String query) {
        return parse(query, new PromQlRegex.Budget(), false).expr();
    }

    /**
     * A query's expression, a {@code range} query's of a scalar or an instant vector. What Prometheus refuses in it is
     * refused as Prometheus's API refuses it, as an invalid {@code query} parameter.
     */
    private static PromQlParser.Parsed parse(String query, PromQlRegex.Budget regexes, boolean range) {
        PromQlParser.Parsed parsed;
        PromQlExpr expr;
        try {
            if (query == null || query.isBlank()) {
                throw PromQlException.badData("1:1: parse error: no expression found in input");
            }
            parsed = PromQlParser.parsed(query, regexes);
            expr = parsed.expr();
            PromQlExpr.Type type = expr.type();
            if (range && type != PromQlExpr.Type.SCALAR && type != PromQlExpr.Type.INSTANT_VECTOR) {
                throw PromQlException.badData("invalid expression type " + PromQlParameters.quote(type.text())
                        + " for range query, must be Scalar or instant Vector");
            }
        } catch (PromQlException e) {
            throw PromQlException.badData("invalid parameter \"query\": " + e.getMessage());
        }
        for (PromQlSelector selector : PromQlEngine.selectors(expr)) {
            if (!selector.namesMetric()) {
                throw PromQlException.badData("the expression must select a metric by name: selecting series only by "
                        + "labels, without a metric name, is not supported");
            }
        }
        return parsed;
    }

    /**
     * The result of a value, cut to {@code cap} series, a copy of those kept so the others can go, and its charge,
     * given out before the scan is closed.
     */
    private static Result capped(PromQlValue value, long millis, int cap, PromQlScan scan,
                                 PromQlAnnotations annotations) {
        String warning = "result truncated to the maximum of " + cap
                + " series; refine the query or use the limit parameter";
        PromQlValue kept = switch (value) {
            case Vector vector when vector.samples().size() > cap ->
                    new Vector(List.copyOf(vector.samples().subList(0, cap)));
            case Matrix matrix when matrix.series().size() > cap ->
                    new Matrix(List.copyOf(matrix.series().subList(0, cap)));
            default -> value;
        };
        // The evaluation's warnings, as Prometheus gives them, then the guide's own when the result was cut.
        List<String> warnings = new ArrayList<>(annotations.warnings());
        if (kept != value) {
            warnings.add(warning);
        }
        return new Result(kept, millis, warnings, annotations.infos(), scan.keep(PromQlScan.bytes(kept)));
    }
}
