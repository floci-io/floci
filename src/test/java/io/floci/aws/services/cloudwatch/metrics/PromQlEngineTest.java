package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.testing.StorageFactories;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogram;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Gauge;
import io.opentelemetry.proto.metrics.v1.Histogram;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.metrics.v1.Summary;
import io.opentelemetry.proto.metrics.v1.SummaryDataPoint;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.StreamingOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The engine's results on small, known data, checked against what Prometheus 3.0's algorithms give for it: a counter
 * {@code requests} sampled every 15 seconds, {@code job="a"} rising by 10 and {@code job="b"} flat at 5, and a gauge
 * {@code temp} per {@code host}.
 */
class PromQlEngineTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "eu-west-1";
    private static final long T0 = 1_780_617_600_000L;
    private static final long STEP = 15_000;
    private static final AggregationTemporality CUMULATIVE = AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE;
    private static final AggregationTemporality DELTA = AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA;

    @TempDir
    Path directory;

    private PromQlQueries queries;
    private OtlpMetricsService metrics;

    @BeforeEach
    void ingest() {
        metrics = new OtlpMetricsService(StorageFactories.open(directory, "memory", ACCOUNT));
        List<NumberDataPoint> points = new ArrayList<>();
        for (int i = 0; i <= 4; i++) {
            points.add(point(T0 + i * STEP, 10 * i, "job", "a"));
            points.add(point(T0 + i * STEP, 5, "job", "b"));
        }
        List<NumberDataPoint> temps = List.of(point(T0 + 60_000, 20, "host", "x"), point(T0 + 60_000, 30, "host", "y"),
                point(T0 + 60_000, 25, "host", "z"));
        metrics.ingest(REGION, request(gauge("requests", points), gauge("temp", temps)).toByteArray());
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        context.setRegion(REGION);
        queries = new PromQlQueries(metrics, context);
    }

    @Test
    void aSelectorTakesEachSeriesLatestSampleWithinTheLookback() {
        assertEquals(Map.of("requests{job=a}", 40.0, "requests{job=b}", 5.0), vector("{\"requests\"}", T0 + 60_000));
        assertEquals(Map.of("requests{job=a}", 20.0), vector("{\"requests\", job=\"a\"}", T0 + 44_000));
        // A sample more than five minutes old is stale, and offset and @ move the time read.
        assertEquals(Map.of(), vector("{\"requests\"}", T0 + 60_000 + 300_000));
        assertEquals(Map.of("requests{job=a}", 10.0), vector("{\"requests\", job=\"a\"} offset 45s", T0 + 60_000));
        assertEquals(Map.of("requests{job=a}", 30.0), vector("{\"requests\", job=\"a\"} @ " + (T0 + 45_000) / 1000,
                T0 + 600_000));
    }

    @Test
    void rateIncreaseAndDeltaExtrapolateAsPrometheusDoes() {
        // (t-1m, t] holds 10, 20, 30, 40 at 15 s spacing: increase 30 extrapolated by 60/45.
        assertEquals(40.0, vector("increase({\"requests\", job=\"a\"}[1m])", T0 + 60_000).get("{job=a}"), 1e-9);
        assertEquals(40.0 / 60, vector("rate({\"requests\", job=\"a\"}[1m])", T0 + 60_000).get("{job=a}"), 1e-12);
        assertEquals(0.0, vector("rate({\"requests\", job=\"b\"}[1m])", T0 + 60_000).get("{job=b}"));
        assertEquals(40.0, vector("delta({\"requests\", job=\"a\"}[1m])", T0 + 60_000).get("{job=a}"), 1e-9);
        assertEquals(10.0 / 15, vector("irate({\"requests\", job=\"a\"}[1m])", T0 + 60_000).get("{job=a}"), 1e-12);
        assertEquals(10.0, vector("idelta({\"requests\", job=\"a\"}[1m])", T0 + 60_000).get("{job=a}"));
        assertEquals(10.0 / 15, vector("deriv({\"requests\", job=\"a\"}[2m])", T0 + 60_000).get("{job=a}"), 1e-12);
        assertEquals(40.0 + 600 * 10.0 / 15, vector("predict_linear({\"requests\", job=\"a\"}[2m], 600)",
                T0 + 60_000).get("{job=a}"), 1e-9);
    }

    @Test
    void overTimeFunctionsReduceEachSeries() {
        long t = T0 + 60_000;
        assertEquals(25.0, vector("avg_over_time({\"requests\", job=\"a\"}[1m])", t).get("{job=a}"));
        assertEquals(100.0, vector("sum_over_time({\"requests\", job=\"a\"}[1m])", t).get("{job=a}"));
        assertEquals(5.0, vector("count_over_time({\"requests\", job=\"a\"}[2m])", t).get("{job=a}"));
        assertEquals(10.0, vector("min_over_time({\"requests\", job=\"a\"}[1m])", t).get("{job=a}"));
        assertEquals(40.0, vector("max_over_time({\"requests\", job=\"a\"}[1m])", t).get("{job=a}"));
        assertEquals(Math.sqrt(125), vector("stddev_over_time({\"requests\", job=\"a\"}[1m])", t).get("{job=a}"),
                1e-12);
        assertEquals(32.5, vector("quantile_over_time(0.75, {\"requests\", job=\"a\"}[1m])", t).get("{job=a}"));
        assertEquals(3.0, vector("changes({\"requests\", job=\"a\"}[1m])", t).get("{job=a}"));
        // last_over_time keeps the metric name.
        assertEquals(Map.of("requests{job=a}", 40.0), vector("last_over_time({\"requests\", job=\"a\"}[1m])", t));
        assertEquals(Map.of("{job=c}", 1.0), vector("absent_over_time({\"requests\", job=\"c\"}[1m])", t));
    }

    @Test
    void aggregationsGroupByOrWithoutLabels() {
        long t = T0 + 60_000;
        assertEquals(Map.of("{}", 75.0), vector("sum({\"temp\"})", t));
        assertEquals(Map.of("{}", 25.0), vector("avg({\"temp\"})", t));
        assertEquals(Map.of("{}", 3.0), vector("count({\"temp\"})", t));
        assertEquals(Map.of("{job=a}", 40.0, "{job=b}", 5.0), vector("max by (job) ({\"requests\"})", t));
        assertEquals(Map.of("{job=a}", 40.0, "{job=b}", 5.0), vector("min without () ({\"requests\"})", t));
        assertEquals(List.of("temp{host=y}", "temp{host=z}"), keys(queries.instant("topk(2, {\"temp\"})", t, null)));
        assertEquals(List.of("temp{host=x}"), keys(queries.instant("bottomk(1, {\"temp\"})", t, null)));
        assertEquals(Map.of("{}", 27.5), vector("quantile(0.75, {\"temp\"})", t));
        assertEquals(Map.of("{}", Math.sqrt(50.0 / 3)), vector("stddev({\"temp\"})", t));
        assertEquals(Map.of("{v=5}", 1.0, "{v=40}", 1.0), vector("count_values(\"v\", {\"requests\"})", t));
    }

    @Test
    void binaryOperatorsMatchVectorsAndDropTheMetricName() {
        long t = T0 + 60_000;
        assertEquals(Map.of("{job=a}", 80.0, "{job=b}", 10.0), vector("{\"requests\"} * 2", t));
        // A comparison filters and keeps the name; with bool it answers 1 or 0 without it.
        assertEquals(Map.of("requests{job=a}", 40.0), vector("{\"requests\"} > 10", t));
        assertEquals(Map.of("requests{job=a}", 40.0), vector("10 < {\"requests\"}", t));
        assertEquals(Map.of("{job=a}", 1.0, "{job=b}", 0.0), vector("{\"requests\"} > bool 10", t));
        assertEquals(Map.of("{job=a}", 8.0, "{job=b}", 1.0),
                vector("{\"requests\"} / ignoring () {\"requests\"} offset 0s * 0 + {\"requests\"} / 5", t));
        assertEquals(Map.of("requests{job=a}", 40.0), vector("{\"requests\"} and {\"requests\"} > 10", t));
        assertEquals(Map.of("requests{job=b}", 5.0), vector("{\"requests\"} unless {\"requests\"} > 10", t));
        assertEquals(Map.of("{job=a}", 40.0 / 75, "{job=b}", 5.0 / 75),
                vector("{\"requests\"} / on () group_left sum({\"temp\"})", t));
        assertEquals(1.0, scalar("1 == bool 1", t));
        assertEquals(8.0, scalar("2 ^ 3", t));
    }

    @Test
    void anOperationPrometheusCannotEvaluateIsAnExecutionError() {
        long t = T0 + 60_000;
        PromQlException manyToMany = assertThrows(PromQlException.class,
                () -> queries.instant("{\"requests\"} + on () {\"requests\"}", t, null));
        assertEquals(422, manyToMany.status());
        assertEquals("execution", manyToMany.errorType());
        assertTrue(manyToMany.getMessage().startsWith("found duplicate series for the match group {}"),
                manyToMany.getMessage());
        // Both series become requests{job="x"}.
        PromQlException sameLabels = assertThrows(PromQlException.class, () -> queries.instant(
                "label_replace({\"requests\"}, \"job\", \"x\", \"job\", \".*\")", t, null));
        assertEquals("vector cannot contain metrics with the same labelset", sameLabels.getMessage());
    }

    @Test
    void labelFunctionsSortingAndScalars() {
        long t = T0 + 60_000;
        assertEquals(Map.of("requests{job=a, team=team-a}", 40.0), vector("label_replace({\"requests\", job=\"a\"}, "
                + "\"team\", \"team-$1\", \"job\", \"(.*)\")", t));
        assertEquals(Map.of("requests{job=a, pair=a/requests}", 40.0), vector("label_join({\"requests\", job=\"a\"}, "
                + "\"pair\", \"/\", \"job\", \"__name__\")", t));
        assertEquals(List.of("temp{host=x}", "temp{host=z}", "temp{host=y}"),
                keys(queries.instant("sort({\"temp\"})", t, null)));
        assertEquals(List.of("temp{host=y}", "temp{host=z}", "temp{host=x}"),
                keys(queries.instant("sort_desc({\"temp\"})", t, null)));
        assertEquals((T0 + 60_000) / 1000.0, scalar("time()", t));
        assertEquals(40.0, scalar("scalar({\"requests\", job=\"a\"})", t));
        assertTrue(Double.isNaN(scalar("scalar({\"requests\"})", t)));
        assertEquals(Map.of("{}", 3.0), vector("vector(3)", t));
        assertEquals(Map.of("{job=a}", 30.0, "{job=b}", 10.0), vector("clamp({\"requests\"}, 10, 30)", t));
        assertEquals(Map.of("{host=x}", 20.0), vector("round({\"temp\", host=\"x\"} + 0.4)", t));
        assertEquals(Map.of("{}", 1.0), vector("absent({\"nosuch\"})", t));
        assertEquals(Map.of(), vector("absent({\"temp\"})", t));
        assertEquals(Map.of("{}", 5.0), vector("day_of_month(vector(" + T0 / 1000 + "))", t));
        assertEquals((T0 + 60_000) / 1000.0, vector("timestamp({\"temp\", host=\"x\"})", T0 + 90_000)
                .get("{host=x}"));
        assertEquals((T0 + 90_000) / 1000.0, vector("timestamp({\"temp\", host=\"x\"} * 1)", T0 + 90_000)
                .get("{host=x}"));
    }

    @Test
    void aSubqueryEvaluatesItsExpressionAtEachStep() {
        long t = T0 + 60_000;
        PromQlValue value = queries.instant("{\"requests\", job=\"a\"}[1m:15s]", t, null).value();
        PromQlValue.Series series = ((PromQlValue.Matrix) value).series().getFirst();
        assertEquals(List.of(10.0, 20.0, 30.0, 40.0), Arrays.stream(series.values()).boxed().toList());
        // Steps at :30 and :60 sum to 25 and 45.
        assertEquals(45.0, vector("max_over_time(sum({\"requests\"})[1m:30s])", t).get("{}"));
    }

    @Test
    void aQueryHoldingMoreSamplesThanPrometheusAllowsIsRefused(@TempDir Path other) {
        OtlpMetricsService metrics = new OtlpMetricsService(StorageFactories.open(other, "memory", ACCOUNT));
        metrics.ingest(REGION, request(gauge("requests", List.of(point(T0, 1, "job", "a"), point(T0 + STEP, 2, "job",
                "a"), point(T0 + 2 * STEP, 3, "job", "a")))).toByteArray());
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        context.setRegion(REGION);
        PromQlScan.Limits limits = PromQlScan.Limits.GUIDE;
        PromQlQueries small = new PromQlQueries(metrics, context, new PromQlScan.Limits(limits.maxSeriesPerWindow(),
                limits.maxSamplesPerWindow(), limits.executionTimeout(), limits.nanoTime(), 5, 0, new AtomicLong()));
        assertEquals(1, ((PromQlValue.Vector) small.instant("{\"requests\"}", T0 + 30_000, null).value())
                .samples().size());

        PromQlException refused = assertThrows(PromQlException.class,
                () -> small.instant("max_over_time({\"requests\"}[1m:5s])", T0 + 30_000, null));

        assertEquals(422, refused.status());
        assertEquals("query processing would load too many samples into memory in query execution",
                refused.getMessage());
    }

    @Test
    void aDateOutsideWhatATimestampHoldsIsNaN() {
        assertTrue(Double.isNaN(vector("day_of_month(vector(1e300))", T0).get("{}")));
        assertTrue(Double.isNaN(vector("year(vector(-Inf))", T0).get("{}")));
    }

    @Test
    void parenthesesAroundAnArgumentChangeNothing() {
        long t = T0 + 60_000;
        assertEquals(40.0 / 60, vector("rate(({\"requests\", job=\"a\"}[1m]))", t).get("{job=a}"), 1e-12);
        assertEquals(t / 1000.0, vector("timestamp(({\"temp\", host=\"x\"}))", t + 30_000).get("{host=x}"));
        assertEquals(Map.of("{job=c}", 1.0), vector("absent(({\"requests\", job=\"c\"}))", t));
    }

    @Test
    void absentLabelsFollowPrometheus() {
        long t = T0 + 60_000;
        // A label another matcher also names, however, is dropped, as is the metric name.
        assertEquals(Map.of("{env=x}", 1.0), vector("absent({\"nosuch\", job=\"a\", job!=\"b\", env=\"x\"})", t));
        assertEquals(Map.of("{}", 1.0), vector("absent({\"nosuch\", job=\"a\", job=\"b\"})", t));
    }

    @Test
    void matchingAgainstAnEmptySideIsEmptyBeforeAnyDuplicateIsFound() {
        assertEquals(Map.of(), vector("{\"nosuch\"} + on () {\"requests\"}", T0 + 60_000));
    }

    @Test
    void mathAndMeansFollowGoAndPrometheus() {
        assertEquals(-23.718998110500402, vector("asinh(vector(-1e10))", T0).get("{}"), 1e-12);
        assertEquals(23.718998110500402, vector("acosh(vector(1e10))", T0).get("{}"), 1e-12);
        assertEquals(1e-10, vector("atanh(vector(1e-10))", T0).get("{}"), 1e-24);
        assertEquals(3.0, vector("log2(vector(8))", T0).get("{}"));
        assertEquals(-1074.0, vector("log2(vector(4.9e-324))", T0).get("{}"));
        assertEquals(1023.0, vector("log2(vector(8.98846567431158e307))", T0).get("{}"));
        assertEquals(1024.0, vector("log2(vector(1.7976931348623157e308))", T0).get("{}"));
        // Two finite values averaging to a finite mean, though their sum overflows.
        assertEquals(1e308, vector("avg(vector(1e308) or label_replace(vector(1e308), \"a\", \"b\", \"\", \"\"))",
                T0).get("{}"));
        assertEquals(1.0, vector("quantile(1, vector(1) or label_replace(vector(NaN), \"a\", \"b\", \"\", \"\"))", T0)
                .get("{}"));
        assertEquals(Double.NaN, vector("quantile(0, vector(1) or label_replace(vector(NaN), \"a\", \"b\", \"\", "
                + "\"\"))", T0).get("{}"));
    }

    @Test
    void aReservationIsRefusedPastTheBudgetAndGivenBackOnce() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        AtomicLong pool = new AtomicLong();
        PromQlScan.Limits limits = new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 1_000, pool);
        assertEquals(422, assertThrows(PromQlException.class, () -> PromQlScan.reserve(limits, 2_000)).status());
        assertEquals(0, pool.get());
        PromQlScan.Charge charge = PromQlScan.reserve(limits, 600);
        assertEquals(600, pool.get());
        charge.close();
        charge.close();
        assertEquals(0, pool.get());
    }

    @Test
    void aQueryMayHoldNoMoreMemoryThanItsBudget(@TempDir Path other) {
        OtlpMetricsService metrics = new OtlpMetricsService(StorageFactories.open(other, "memory", ACCOUNT));
        List<NumberDataPoint> points = new ArrayList<>();
        for (int i = 0; i <= 4; i++) {
            points.add(point(T0 + i * STEP, i, "job", "a"));
            points.add(point(T0 + i * STEP, i, "job", "b"));
        }
        metrics.ingest(REGION, request(gauge("requests", points)).toByteArray());
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        context.setRegion(REGION);
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        // Each inner subquery's samples are given back once reduced: counted for good they would pass 30.
        PromQlQueries thirty = new PromQlQueries(metrics, context, new PromQlScan.Limits(guide.maxSeriesPerWindow(),
                guide.maxSamplesPerWindow(), guide.executionTimeout(), guide.nanoTime(), 30, 0, new AtomicLong()));
        assertEquals(2, ((PromQlValue.Matrix) thirty.instant(
                "max_over_time({\"requests\"}[1m:15s])[2m:30s]", T0 + 60_000, null).value()).series().size());
        PromQlQueries tiny = new PromQlQueries(metrics, context, new PromQlScan.Limits(guide.maxSeriesPerWindow(),
                guide.maxSamplesPerWindow(), guide.executionTimeout(), guide.nanoTime(), 1_000, 100, new AtomicLong()));
        PromQlException refused = assertThrows(PromQlException.class,
                () -> tiny.instant("{\"requests\"}", T0 + 60_000, null));
        assertEquals("query processing would load too many samples into memory in query execution",
                refused.getMessage());
    }

    @Test
    void queriesRunningAtOnceShareOneMemoryBudget() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlScan.Limits shared = new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 1_000, new AtomicLong());
        PromQlScan first = new PromQlScan(shared);
        PromQlScan second = new PromQlScan(shared);
        first.hold(0, 600);

        assertThrows(PromQlException.class, () -> second.hold(0, 600));
        second.close();
        first.close();

        assertEquals(0, shared.heldBytes().get());
        try (PromQlScan third = new PromQlScan(shared)) {
            third.hold(0, 600);
        }
        assertEquals(0, shared.heldBytes().get());
    }

    @Test
    void aRefusedQueryGivesBackAllItHeldWhicheverLimitRefusedIt() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        AtomicLong pool = new AtomicLong();
        PromQlQueries fewSamples = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(),
                guide.maxSamplesPerWindow(), guide.executionTimeout(), guide.nanoTime(), 3, 0, pool));
        assertThrows(PromQlException.class, () -> fewSamples.instant("{\"requests\"}[1m]", T0 + 60_000, null));
        assertEquals(0, pool.get());
        PromQlQueries fewBytes = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 100, pool));
        assertThrows(PromQlException.class, () -> fewBytes.instant("{\"requests\"}", T0 + 60_000, null));
        assertEquals(0, pool.get());
    }

    @Test
    void theLabelsLabelFunctionsWriteCountAgainstTheBudget() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries budget = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 20_000, new AtomicLong()));
        budget.instant("label_replace({\"requests\"}, \"team\", \"x\", \"job\", \".*\")", T0 + 60_000, null);
        // Labels written at each step of a subquery are given back as the step ends, so the 61 steps' do not add up
        // to the 60 kB they would take together.
        String perStep = "x".repeat(200);
        budget.instant("count_over_time(label_replace({\"requests\"}, \"team\", \"" + perStep
                + "\", \"job\", \".*\")[1h:1s])", T0 + 60_000, null);
        // Two 5,000-character labels take about 20 kB.
        PromQlException refused = assertThrows(PromQlException.class, () -> budget.instant(
                "label_replace({\"requests\"}, \"team\", \"" + "x".repeat(5_000) + "\", \"job\", \".*\")",
                T0 + 60_000, null));
        assertEquals("query processing would load too many samples into memory in query execution",
                refused.getMessage());
    }

    @Test
    void anExpansionIsChargedBeforeItIsBuiltAndLabelsASubqueryKeepsUntilItIsReleased() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries budget = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 30_000, new AtomicLong()));
        // 2,500 references to an eight-character name expand to 20,000 characters for each series.
        String references = "$1".repeat(2_500);
        assertThrows(PromQlException.class, () -> budget.instant("label_replace({\"requests\"}, \"copy\", \""
                + references + "\", \"__name__\", \"(.*)\")", T0 + 60_000, null));
        // A new tick label at each of 600 steps, each with a 4,000-character payload, kept by the subquery.
        PromQlQueries roomy = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 200_000, new AtomicLong()));
        PromQlException kept = assertThrows(PromQlException.class, () -> roomy.instant(
                "count_over_time(label_replace(count_values(\"tick\", vector(time())), \"payload\", \""
                        + "x".repeat(4_000) + "\", \"\", \"\")[10m:1s])", T0 + 60_000, null));
        assertEquals("query processing would load too many samples into memory in query execution",
                kept.getMessage());
    }

    @Test
    void aRegularExpressionGoWouldFindTooLargeIsRefusedBeforeItIsCompiled() {
        PromQlException replace = assertThrows(PromQlException.class, () -> assertTimeoutPreemptively(
                Duration.ofSeconds(10), () -> queries.instant("label_replace({\"requests\"}, \"d\", \"x\", "
                        + "\"job\", \"((a{1000}){1000}){1000}\")", T0 + 60_000, null)));
        assertEquals("invalid regular expression in label_replace(): ((a{1000}){1000}){1000}", replace.getMessage());
    }

    @Test
    void aResultKeepsItsMemoryChargeUntilItsResponseIsWritten() throws IOException {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        AtomicLong pool = new AtomicLong();
        PromQlQueries charged = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 0, pool));
        PromQlQueries.Result result = charged.instant("{\"requests\", job=\"a\"}", T0 + 60_000, null);
        assertTrue(pool.get() > 0);

        Object entity = PromQlResponses.query(result).getEntity();
        StreamingOutput body = (StreamingOutput) (entity instanceof GenericEntity<?> generic ? generic.getEntity()
                : entity);
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        body.write(written);

        assertEquals(0, pool.get());
        assertTrue(written.toString(StandardCharsets.UTF_8).contains("\"value\":[1780617660.000,\"40\"]"),
                written.toString(StandardCharsets.UTF_8));
        // Closing again, as the request's end does, gives back nothing more.
        result.close();
        assertEquals(0, pool.get());
        assertEquals("-1.005", PromQlResponses.seconds(-1_005));
    }

    @Test
    void labelsWrittenByNestedCallsAddUpUntilTheQueryEnds() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries budget = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 45_000, new AtomicLong()));
        String value = "x".repeat(3_000);
        String inner = "label_replace({\"requests\"}, \"a\", \"" + value + "\", \"job\", \".*\")";
        // One call's two labels take about 12 kB, and its vector as much again, which fits; the second call's add
        // twice that again.
        budget.instant(inner, T0 + 60_000, null).close();
        assertThrows(PromQlException.class, () -> budget.instant("label_replace(" + inner + ", \"b\", \"" + value
                + "\", \"job\", \".*\")", T0 + 60_000, null));
    }

    @Test
    void aSampleExactlyTheLookbackOldIsStale() {
        // "most recent sample is less than the lookback period ago": the last sample is at T0 + 60 s.
        assertEquals(Map.of(), vector("{\"requests\", job=\"a\"}", T0 + 60_000 + 300_000));
        assertEquals(Map.of("requests{job=a}", 40.0), vector("{\"requests\", job=\"a\"}", T0 + 60_000 + 299_999));
    }

    @Test
    void aRequestsRegularExpressionsShareOneBudgetAndCompileOnce() {
        long t = T0 + 60_000;
        // Each pattern is about 60,000 instructions: one fits a request's 100,000, two do not.
        String large = "(a{1000}){60}";
        queries.instant("{\"requests\", job=~\"" + large + "|a\"}", t, null).close();
        PromQlException two = assertThrows(PromQlException.class, () -> queries.instant(
                "{\"requests\", job=~\"" + large + "|a\", job!~\"" + large + "|c\"}", t, null));
        assertEquals(400, two.status());
        assertTrue(two.getMessage().contains("may compile to at most 100000 instructions"), two.getMessage());
        // The selectors' patterns and label_replace's share the request's budget.
        PromQlException shared = assertThrows(PromQlException.class, () -> queries.instant("label_replace("
                + "{\"requests\", job=~\"" + large + "|a\"}, \"t\", \"x\", \"job\", \"" + large + "\")", t, null));
        assertEquals("invalid regular expression in label_replace(): " + large, shared.getMessage());
        // label_replace's pattern is compiled once for the query, however many steps evaluate it.
        assertEquals(2, ((PromQlValue.Vector) queries.instant("count_over_time(label_replace({\"requests\"}, \"t\", "
                + "\"x\", \"job\", \"" + large + "\")[1m:1s])", t, null).value()).samples().size());
    }

    @Test
    void labelsAReducedRangePassesOnStayCharged() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries budget = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 3_000_000, new AtomicLong()));
        String arm = "last_over_time(label_replace(count_values(\"tick\", vector(time())), \"%s\", \""
                + "x".repeat(4_000) + "\", \"\", \"\")[2m:1s])";
        // 120 tick label sets of about 8 kB each, kept by the range and by the vector reducing it: one arm fits, both
        // arms' do not.
        budget.instant(arm.formatted("p"), T0 + 60_000, null).close();
        assertThrows(PromQlException.class, () -> budget.instant(arm.formatted("p") + " or " + arm.formatted("q"),
                T0 + 60_000, null));
    }

    @Test
    void countValuesSetsItsLabelBeforeGrouping() {
        long t = T0 + 60_000;
        String values = "vector(1) or label_replace(vector(2), \"x\", \"y\", \"\", \"\")";
        // without drops the value's label, so both samples count in one group.
        assertEquals(Map.of("{}", 2.0), vector("count_values without (v, x) (\"v\", " + values + ")", t));
        // by keeps it beside its grouping.
        assertEquals(Map.of("{v=1}", 1.0, "{v=2, x=y}", 1.0),
                vector("count_values by (x) (\"v\", " + values + ")", t));
    }

    @Test
    void theVectorsAQueryComputesCountAgainstItsBudget() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries budget = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 12_000, new AtomicLong()));
        String selector = "{\"requests\"}";
        budget.instant(selector, T0 + 60_000, null).close();
        // Two hundred levels of and each hold their two samples, the label sets they carry on counted once.
        assertThrows(PromQlException.class, () -> budget.instant(
                (selector + " and ").repeat(200) + selector, T0 + 60_000, null));
    }

    @Test
    void aLabelSetCarriedOnIsCountedOnce() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries budget = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 45_000, new AtomicLong()));
        String large = "label_replace({\"requests\"}, \"big\", \"" + "x".repeat(3_000) + "\", \"\", \"\")";
        // Two 6 kB label sets, carried through a hundred sorts, which count only their samples again.
        assertEquals(2, ((PromQlValue.Vector) budget.instant("sort(".repeat(100) + large + ")".repeat(100),
                T0 + 60_000, null).value()).samples().size());
    }

    @Test
    void aSelectorKeepsOnlyTheSamplesItReads() {
        List<NumberDataPoint> day = new ArrayList<>();
        for (long minute = 0; minute <= 1_440; minute++) {
            day.add(point(T0 - 86_400_000L + minute * 60_000, minute, "job", "busy"));
        }
        metrics.ingest(REGION, request(gauge("busy", day)).toByteArray());
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries few = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), 100, 0, new AtomicLong()));
        // Each side reads its own five minutes, a dozen samples, not the day between them.
        assertEquals(Map.of("{job=busy}", 1_440.0), vectorOf(few,
                "{\"busy\"} + {\"busy\"} offset 1d", T0));
        assertThrows(PromQlException.class, () -> few.instant("{\"busy\"}[1d]", T0, null));
    }

    @Test
    void aRangeQueryEvaluatesEachStepAndSortsItsSeries() {
        List<PromQlValue.Series> series = range("{\"requests\"}", T0, T0 + 60_000);
        assertEquals(List.of("requests{job=a}", "requests{job=b}"),
                series.stream().map(each -> text(each.labels())).toList());
        assertArrayEquals(new long[] {T0, T0 + 15_000, T0 + 30_000, T0 + 45_000, T0 + 60_000}, series.get(0).millis());
        assertArrayEquals(new double[] {0, 10, 20, 30, 40}, series.get(0).values());
        assertArrayEquals(new double[] {5, 5, 5, 5, 5}, series.get(1).values());
        // A scalar's values are a series with no labels.
        List<PromQlValue.Series> time = range("time()", T0, T0 + 30_000);
        assertEquals(Map.of(), time.getFirst().labels());
        assertArrayEquals(new double[] {T0 / 1000.0, T0 / 1000.0 + 15, T0 / 1000.0 + 30}, time.getFirst().values());
        // @ end() reads at the range's end at every step.
        assertArrayEquals(new double[] {40, 40, 40}, range("{\"requests\", job=\"a\"} @ end()", T0 + 30_000,
                T0 + 60_000).getFirst().values(), 0);
        // A series has values only at the steps it has one: the last sample, at T0 + 60 s, is stale from T0 + 360 s.
        assertArrayEquals(new long[] {T0 + 345_000, T0 + 359_999}, queriesRange("{\"requests\", job=\"a\"}",
                T0 + 345_000, T0 + 374_999, 14_999).getFirst().millis());
    }

    @Test
    void aRangeQueryIsOfAScalarOrAnInstantVectorAndItsErrorsNameTheQueryParameter() {
        PromQlException matrix = assertThrows(PromQlException.class,
                () -> queries.range("{\"requests\"}[1m]", T0, T0, STEP, null));
        assertEquals("invalid parameter \"query\": invalid expression type \"range vector\" for range query, must be "
                + "Scalar or instant Vector", matrix.getMessage());
        PromQlException string = assertThrows(PromQlException.class,
                () -> queries.range("\"text\"", T0, T0, STEP, null));
        assertTrue(string.getMessage().contains("invalid expression type \"string\""), string.getMessage());
        PromQlException parse = assertThrows(PromQlException.class, () -> queries.instant("sum(", T0, null));
        assertEquals(400, parse.status());
        assertTrue(parse.getMessage().startsWith("invalid parameter \"query\": 1:5: parse error"), parse.getMessage());
    }

    @Test
    void aHistogramIsSelectedReadByTheHistogramFunctionsAndIgnoredByTheOthers() {
        long t = T0 + 60_000;
        metrics.ingest(REGION, request(exponential("latency", t)).toByteArray());
        PromQlValue.Sample selected = ((PromQlValue.Vector) queries.instant("{\"latency\"}", t, null).value())
                .samples().getFirst();
        assertEquals("histogram", selected.labels().get("__type__"));
        assertEquals("cumulative", selected.labels().get("__temporality__"));
        assertEquals("{count:4, sum:6, (1,2]:1, (2,4]:3}", selected.histogram().toString());

        // The histogram functions drop the name and __type__, and keep __temporality__.
        assertEquals(Map.of("{__temporality__=cumulative}", 4.0), vector("histogram_count({\"latency\"})", t));
        assertEquals(Map.of("{__temporality__=cumulative}", 6.0), vector("histogram_sum({\"latency\"})", t));
        assertEquals(Map.of("{__temporality__=cumulative}", 1.5), vector("histogram_avg({\"latency\"})", t));
        assertEquals(Map.of(), vector("histogram_count({\"requests\"})", t));
        // A function that does not mention native histograms ignores them; counting counts them.
        assertEquals(Map.of(), vector("abs({\"latency\"})", t));
        assertEquals(Map.of("{}", 1.0), vector("count({\"latency\"})", t));
        assertEquals(Map.of("{__temporality__=cumulative}", 1.0), vector("count without () ({\"latency\"})", t));
        assertEquals(Map.of("{v={count:4, sum:6, (1,2]:1, (2,4]:3}}", 1.0),
                vector("count_values(\"v\", {\"latency\"})", t));
        assertEquals(Map.of("{__temporality__=cumulative}", 1.0), vector("count_over_time({\"latency\"}[5m])", t));
        assertEquals("{count:4, sum:6, (1,2]:1, (2,4]:3}", ((PromQlValue.Vector) queries.instant(
                "last_over_time({\"latency\"}[5m])", t, null).value()).samples().getFirst().histogram().toString());
        PromQlValue.Sample relabelled = ((PromQlValue.Vector) queries.instant(
                "label_replace({\"latency\"}, \"a\", \"b\", \"\", \"\")", t, null).value()).samples().getFirst();
        assertEquals("b", relabelled.labels().get("a"));
        assertEquals(4, relabelled.histogram().count());
    }

    @Test
    void anAggregationThatIgnoresAHistogramSaysSoWhereTheQueryNamesIt() {
        long t = T0 + 60_000;
        metrics.ingest(REGION, request(exponential("latency", t)).toByteArray());
        PromQlQueries.Result min = queries.instant("min({\"latency\"})", t, null);
        assertEquals(List.of(), ((PromQlValue.Vector) min.value()).samples());
        // About the aggregated expression for min, about the aggregation for topk, as Prometheus places them.
        assertEquals(List.of("PromQL info: ignored histogram in min aggregation (1:5)"), min.infos());
        assertEquals(List.of("PromQL info: ignored histogram in topk aggregation (1:1)"),
                queries.instant("topk(1, {\"latency\"})", t, null).infos());
        assertEquals(List.of(), queries.instant("count({\"latency\"})", t, null).infos());
    }

    @Test
    void aHistogramSubqueryGivesBackItsSamplesOnceReduced() {
        long t = T0 + 60_000;
        metrics.ingest(REGION, request(exponential("latency", t)).toByteArray());
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries few = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), 300, 0, new AtomicLong()));
        // 31 steps each reduce a subquery of 61 histogram samples: together past 300, one at a time within it.
        assertEquals(31, ((PromQlValue.Matrix) few.range("count_over_time({\"latency\"}[1m:1s])", t, t + 30_000,
                1_000, null).value()).series().getFirst().size());
    }

    @Test
    void aStoredHistogramIsConvertedOnlyOnceKeptAndCountedAsItIs() {
        long t = T0 + 60_000;
        long[] counts = new long[100_000];
        Arrays.fill(counts, 1);
        metrics.ingest(REGION, request(exponential("wide", t, counts)).toByteArray());
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        AtomicLong pool = new AtomicLong();
        PromQlScan.Limits small = new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 1_000_000, pool);
        // Converting 100,000 bucket counts takes about 3.2 MB, past a 1 MB budget.
        assertEquals(422, assertThrows(PromQlException.class,
                () -> queries(small).instant("{\"wide\"}", t, null)).status());
        // Other queries and discovery read past it without converting it.
        try (PromQlQueries.Result result = queries(small).instant("{\"requests\", job=\"a\"}", t, null)) {
            assertEquals(1, ((PromQlValue.Vector) result.value()).samples().size());
        }
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        context.setRegion(REGION);
        assertTrue(new PromQlDiscovery(metrics, context, small).labels(List.of(), null, null, null).data()
                .contains("__type__"));
        assertEquals(0, pool.get());
    }

    @Test
    void countValuesCountsAHistogramsTextBeforeWritingIt() {
        long t = T0 + 60_000;
        long[] counts = new long[1_000];
        Arrays.fill(counts, 1);
        metrics.ingest(REGION, request(exponential("wide", t, counts)).toByteArray());
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        PromQlQueries small = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 120_000, new AtomicLong()));
        assertEquals(1, ((PromQlValue.Vector) small.instant("count({\"wide\"})", t, null).value()).samples().size());
        // Its text, about 80,000 characters, takes about 160 kB.
        assertThrows(PromQlException.class, () -> small.instant("count_values(\"v\", {\"wide\"})", t, null));
    }

    @Test
    void aResultCountsAHistogramItsStepsShareOnce() {
        PromQlHistogram histogram = PromQlHistogram.fromOtlpExponential(0, 0, 3, 1, 0, new long[] {1, 2}, 0,
                new long[0]);
        long[] millis = new long[100];
        PromQlHistogram[] shared = new PromQlHistogram[100];
        Arrays.fill(shared, histogram);
        PromQlValue.Series series = new PromQlValue.Series(new TreeMap<>(), new long[0], new double[0], millis,
                shared);
        assertEquals(PromQlScan.SERIES_BYTES + PromQlScan.labelBytes(new TreeMap<>()) + 100 * PromQlScan.SAMPLE_BYTES
                + histogram.bytes(), PromQlScan.bytes(new PromQlValue.Matrix(List.of(series))));
    }

    @Test
    void anInfoKeptIsCountedAgainstTheQuerysBudget() {
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        AtomicLong pool = new AtomicLong();
        PromQlAnnotations annotations = PromQlAnnotations.none();
        try (PromQlScan scan = new PromQlScan(new PromQlScan.Limits(guide.maxSeriesPerWindow(),
                guide.maxSamplesPerWindow(), guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(),
                10_000, pool))) {
            annotations.chargeTo(scan);
            annotations.info("x".repeat(1_000), null);
            annotations.info("x".repeat(1_000), null);
            assertEquals(PromQlScan.ENTRY_BYTES + 2_000, pool.get());
            assertThrows(PromQlException.class, () -> {
                for (int i = 0; i < 10; i++) {
                    annotations.info(i + "x".repeat(1_000), null);
                }
            });
        }
        assertEquals(0, pool.get());
    }

    @Test
    void histogramsAreAddedSubtractedScaledAndComparedAsPrometheusDoes() {
        long t = T0 + 60_000;
        metrics.ingest(REGION, request(exponential("latency", t)).toByteArray());
        assertEquals("{count:8, sum:12, (1,2]:2, (2,4]:6}", histogram("{\"latency\"} * 2", t));
        assertEquals("{count:8, sum:12, (1,2]:2, (2,4]:6}", histogram("2 * {\"latency\"}", t));
        assertEquals("{count:2, sum:3, (1,2]:0.5, (2,4]:1.5}", histogram("{\"latency\"} / 2", t));
        assertEquals("{count:8, sum:12, (1,2]:2, (2,4]:6}", histogram("{\"latency\"} + {\"latency\"}", t));
        assertEquals("{count:0, sum:0}", histogram("{\"latency\"} - {\"latency\"}", t));
        assertEquals("{count:-4, sum:-6, (1,2]:-1, (2,4]:-3}", histogram("-{\"latency\"}", t));
        // == compares two histograms, and keeps the left one with its name.
        PromQlValue.Sample equal = ((PromQlValue.Vector) queries.instant("{\"latency\"} == {\"latency\"}", t, null)
                .value()).samples().getFirst();
        assertEquals("latency", equal.labels().get("__name__"));
        assertEquals(Map.of("{__temporality__=cumulative}", 1.0),
                vector("{\"latency\"} == bool {\"latency\"}", t));
        // A histogram and a float do not add, nor do two histograms compare by size, bool or not, as Prometheus notes.
        PromQlQueries.Result scalar = queries.instant("{\"latency\"} + 1", t, null);
        assertEquals(List.of(), ((PromQlValue.Vector) scalar.value()).samples());
        assertEquals(List.of("PromQL info: incompatible sample types encountered for binary operator \"+\": histogram "
                + "+ float (1:1)"), scalar.infos());
        assertEquals(Map.of(), vector("{\"latency\"} < bool {\"latency\"}", t));
        assertEquals(Map.of(), vector("1 < bool {\"latency\"}", t));
        PromQlQueries.Result mixed = queries.instant("{\"latency\"} + on () vector(1)", t, null);
        assertEquals(List.of(), ((PromQlValue.Vector) mixed.value()).samples());
        assertEquals(List.of("PromQL info: incompatible sample types encountered for binary operator \"+\": histogram "
                + "+ float (1:1)"), mixed.infos());
    }

    @Test
    void histogramsAreSummedAndAveragedAcrossSeriesAndOverTime() {
        long t = T0 + 60_000;
        metrics.ingest(REGION, request(exponential("latency", t), exponential("other", t)).toByteArray());
        metrics.ingest(REGION, request(exponential("latency", t - 30_000)).toByteArray());
        assertEquals("{count:8, sum:12, (1,2]:2, (2,4]:6}",
                histogram("sum({\"latency\"} or label_replace({\"other\"}, \"x\", \"y\", \"\", \"\"))", t));
        assertEquals("{count:4, sum:6, (1,2]:1, (2,4]:3}",
                histogram("avg({\"latency\"} or label_replace({\"other\"}, \"x\", \"y\", \"\", \"\"))", t));
        assertEquals("{count:8, sum:12, (1,2]:2, (2,4]:6}", histogram("sum_over_time({\"latency\"}[1m])", t));
        assertEquals("{count:4, sum:6, (1,2]:1, (2,4]:3}", histogram("avg_over_time({\"latency\"}[1m])", t));
        // A group of floats and histograms has no sum, as Prometheus warns.
        PromQlQueries.Result mixed = queries.instant("sum({\"latency\"} or {\"requests\"})", t, null);
        assertEquals(List.of(), ((PromQlValue.Vector) mixed.value()).samples());
        assertEquals(List.of("PromQL warning: encountered a mix of histograms and floats for aggregation (1:5)"),
                mixed.warnings());
    }

    @Test
    void theBucketsBetweenTwoHistogramsAreCountedBeforeTheirSumBuildsThem() {
        long t = T0 + 60_000;
        // One bucket each at schema 8, 200,000 buckets apart: their sum spans every bucket between.
        metrics.ingest(REGION, request(exponential("near", t, 8, 0, new long[] {1}),
                exponential("far", t, 8, 200_000, new long[] {1})).toByteArray());
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        AtomicLong pool = new AtomicLong();
        PromQlQueries small = queries(new PromQlScan.Limits(guide.maxSeriesPerWindow(), guide.maxSamplesPerWindow(),
                guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(), 4_000_000, pool));
        String both = "{\"near\"} or label_replace({\"far\"}, \"x\", \"y\", \"\", \"\")";
        assertEquals(2, ((PromQlValue.Vector) small.instant(both, t, null).value()).samples().size());
        // The sum is about 1.6 MB, but building it takes about 6.4 MB of buckets and compensation, past 4 MB.
        assertEquals(422, assertThrows(PromQlException.class, () -> small.instant("sum(" + both + ")", t, null))
                .status());
    }

    @Test
    void theRateOfAHistogramCounterIsItsExtrapolatedChangeResetsAddedBack() {
        long t = T0 + 60_000;
        metrics.ingest(REGION, request(exponential("lat", t - 30_000, 150, new long[] {40, 60}),
                exponential("restarted", t - 30_000, 150, new long[] {40, 60})).toByteArray());
        metrics.ingest(REGION, request(exponential("lat", t, 160, new long[] {42, 64}),
                exponential("restarted", t, 30, new long[] {10, 20})).toByteArray());
        // A change of 6 over 30 s of a 1 m range, extrapolated over the 30 s before: twice the change.
        assertEquals("{count:12, sum:20, (1,2]:4, (2,4]:8}", histogram("increase({\"lat\"}[1m])", t));
        assertEquals(0.2, vector("histogram_count(rate({\"lat\"}[1m]))", t).values().iterator().next(), 1e-12);
        // A reset after the first sample takes the first as empty: the second histogram is the change.
        assertEquals("{count:60, sum:60, (1,2]:20, (2,4]:40}", histogram("increase({\"restarted\"}[1m])", t));
        assertEquals(Map.of("{__temporality__=cumulative}", 1.0), vector("resets({\"restarted\"}[1m])", t));
        assertEquals(Map.of("{__temporality__=cumulative}", 0.0), vector("resets({\"lat\"}[1m])", t));
        assertEquals(Map.of("{__temporality__=cumulative}", 1.0), vector("changes({\"lat\"}[1m])", t));
        // irate is the last change per second, or the last histogram after a reset.
        assertEquals("{count:0.2, sum:0.3333333333333333, (1,2]:0.06666666666666667, (2,4]:0.13333333333333333}",
                histogram("irate({\"lat\"}[1m])", t));
        assertEquals("{count:1, sum:1, (1,2]:0.3333333333333333, (2,4]:0.6666666666666666}",
                histogram("irate({\"restarted\"}[1m])", t));
    }

    @Test
    void aRangeOfFloatsAndHistogramsHasNoRateAndSaysWhy() {
        long t = T0 + 60_000;
        // A histogram seen only at the subquery's step T0 - 5 m and a float only at its step T0, of one label set
        // once __type__ and __temporality__ are dropped: the subquery holds both kinds, the last two of each.
        metrics.ingest(REGION, request(exponential("lat", T0 - 310_000)).toByteArray());
        metrics.ingest(REGION, request(Metric.newBuilder().setName("lat").setGauge(Gauge.newBuilder()
                .addDataPoints(NumberDataPoint.newBuilder().setTimeUnixNano((T0 - 10_000) * 1_000_000L)
                        .setAsDouble(1)))
                .build()).toByteArray());
        String both = "label_replace(label_replace({\"lat\"}, \"__type__\", \"\", \"\", \"\"), \"__temporality__\", "
                + "\"\", \"\", \"\")[10m:5m]";
        String warning = "PromQL warning: encountered a mix of histograms and floats for metric name \"lat\" (1:";
        for (String function : List.of("rate", "increase", "delta", "irate", "idelta")) {
            PromQlQueries.Result result = queries.instant(function + "(" + both + ")", t, null);
            assertEquals(List.of(), ((PromQlValue.Vector) result.value()).samples(), function);
            assertEquals(List.of(warning + (function.length() + 2) + ")"), result.warnings(), function);
        }
    }

    @Test
    void deltaOfHistogramsTakesNoResetAndWarnsThatTheyAreNotGauges() {
        long t = T0 + 60_000;
        metrics.ingest(REGION, request(exponential("lat", t - 30_000, 150, new long[] {40, 60})).toByteArray());
        metrics.ingest(REGION, request(exponential("lat", t, 30, new long[] {10, 20})).toByteArray());
        PromQlQueries.Result delta = queries.instant("delta({\"lat\"}[1m])", t, null);
        assertEquals("{count:-140, sum:-240, (1,2]:-60, (2,4]:-80}",
                ((PromQlValue.Vector) delta.value()).samples().getFirst().histogram().toString());
        assertEquals(List.of("PromQL warning: this native histogram metric is not a gauge: \"lat\" (1:7)"),
                delta.warnings());
        PromQlQueries.Result idelta = queries.instant("idelta({\"lat\"}[1m])", t, null);
        assertEquals("{count:-70, sum:-120, (1,2]:-30, (2,4]:-40}",
                ((PromQlValue.Vector) idelta.value()).samples().getFirst().histogram().toString());
        assertEquals(List.of("PromQL warning: this native histogram metric is not a gauge: \"lat\" (1:8)"),
                idelta.warnings());
    }

    @Test
    void histogramQuantileInterpolatesANativeHistogramsBucketExponentially() {
        metrics.ingest(REGION, request(exponential("lat", T0, new long[] {40, 60})).toByteArray());
        // (1,2]:40 and (2,4]:60: the median is a sixth of the way into (2,4] from its top, 2^(1 + 1/6).
        assertEquals(2.244924096618746, single("histogram_quantile(0.5, {\"lat\"})"), 1e-12);
        assertEquals(1.5422108254079407, single("histogram_quantile(0.25, {\"lat\"})"), 1e-12);
        assertEquals(Map.of("{__temporality__=cumulative}", 4.0), vector("histogram_quantile(1, {\"lat\"})", T0));
        assertEquals(Map.of("{__temporality__=cumulative}", 1.0), vector("histogram_quantile(0, {\"lat\"})", T0));
        PromQlQueries.Result above = queries.instant("histogram_quantile(1.5, {\"lat\"})", T0, null);
        assertEquals(Double.POSITIVE_INFINITY, ((PromQlValue.Vector) above.value()).samples().getFirst().value());
        assertEquals(List.of("PromQL warning: quantile value should be between 0 and 1, got 1.5 (1:20)"),
                above.warnings());
        // Below 2 is the first bucket; between 1.5 and 3 each bound is interpolated exponentially in its bucket.
        assertEquals(Map.of("{__temporality__=cumulative}", 0.4), vector("histogram_fraction(0, 2, {\"lat\"})",
                T0));
        assertEquals(0.5169925001442313, single("histogram_fraction(1.5, 3, {\"lat\"})"), 1e-12);
        // Each bucket's observations at the geometric mean of its bounds, about the mean, 6 / 100.
        assertEquals(5.332070996024367, single("histogram_stdvar({\"lat\"})"), 1e-12);
        assertEquals(2.3091277565401978, single("histogram_stddev({\"lat\"})"), 1e-12);
    }

    @Test
    void histogramQuantileReadsAClassicHistogramFromItsLeBuckets() {
        metrics.ingest(REGION, request(gauge("x", List.of(point(T0, 10, "le", "1"), point(T0, 30, "le", "2"),
                point(T0, 40, "le", "+Inf"))), gauge("odd", List.of(point(T0, 1, "le", "abc"))),
                gauge("not_a_bound", List.of(point(T0, 1, "le", "NaN")))).toByteArray());
        assertEquals(Map.of("{}", 1.5), vector("histogram_quantile(0.5, x)", T0));
        assertEquals(Map.of("{}", 2.0), vector("histogram_quantile(0.9, x)", T0));
        assertEquals(Map.of("{}", 0.4), vector("histogram_quantile(0.1, x)", T0));
        assertEquals(Map.of("{}", 0.25), vector("histogram_fraction(0, 1, x)", T0));
        for (String bad : List.of("odd", "not_a_bound")) {
            PromQlQueries.Result result = queries.instant("histogram_quantile(0.5, " + bad + ")", T0, null);
            assertEquals(List.of(), ((PromQlValue.Vector) result.value()).samples());
            String le = "odd".equals(bad) ? "abc" : "NaN";
            assertEquals(List.of("PromQL warning: bucket label \"le\" is missing or has a malformed value of \"" + le
                    + "\" (1:25)"), result.warnings());
        }
    }

    @Test
    void bucketCountsRaisedToNeverFallAreNotedOnceForEverySample() {
        metrics.ingest(REGION, request(gauge("fixed", List.of(point(T0 - 60_000, 10, "le", "1"),
                point(T0 - 60_000, 8, "le", "2"), point(T0 - 60_000, 40, "le", "+Inf"), point(T0, 10, "le", "1"),
                point(T0, 7, "le", "2"), point(T0, 40, "le", "+Inf")))).toByteArray());
        String info = "PromQL info: input to histogram_quantile needed to be fixed for monotonicity (see "
                + "https://prometheus.io/docs/prometheus/latest/querying/functions/#histogram_quantile), from buckets "
                + "2 to 2, with a max diff of ";
        PromQlQueries.Result once = queries.instant("histogram_quantile(0.5, fixed)", T0, null);
        assertEquals(Map.of("{}", 2.0), vector("histogram_quantile(0.5, fixed)", T0));
        assertEquals(List.of(info + "3, over 1 samples from 2026-06-05T00:00:00Z to 2026-06-05T00:00:00Z (1:25)"),
                once.infos());
        String steps = "max_over_time(histogram_quantile(0.5, fixed)[2m:1m])";
        assertEquals(List.of(info + "3, over 2 samples from 2026-06-04T23:59:00Z to 2026-06-05T00:00:00Z (1:"
                + (steps.indexOf("fixed") + 1) + ")"), queries.instant(steps, T0, null).infos());
    }

    @Test
    void aNativeAndAClassicHistogramOfTheSameLabelsHaveNoQuantile() {
        metrics.ingest(REGION, request(exponential("lat", T0, new long[] {1, 1}), gauge("lat",
                List.of(point(T0, 1, "le", "1"), point(T0, 2, "le", "+Inf")))).toByteArray());
        // Apart, each has its quantile: the histogram's labels keep __temporality__.
        assertEquals(Map.of("{__temporality__=cumulative}", 2.0, "{}", 1.0),
                vector("histogram_quantile(0.5, {\"lat\"})", T0));
        String same = "histogram_quantile(0.5, label_replace(label_replace({\"lat\"}, \"__type__\", \"\", \"\", "
                + "\"\"), \"__temporality__\", \"\", \"\", \"\"))";
        PromQlQueries.Result mixed = queries.instant(same, T0, null);
        assertEquals(List.of(), ((PromQlValue.Vector) mixed.value()).samples());
        assertEquals(List.of("PromQL warning: vector contains a mix of classic and native histograms (1:25)"),
                mixed.warnings());
    }

    @Test
    void aQuantileOutsideZeroToOneIsWarnedOfByEveryQuantileFunction() {
        long t = T0 + 60_000;
        assertEquals(List.of("PromQL warning: quantile value should be between 0 and 1, got 2 (1:10)"),
                queries.instant("quantile(2, temp)", t, null).warnings());
        assertEquals(List.of("PromQL warning: quantile value should be between 0 and 1, got -1 (1:20)"),
                queries.instant("quantile_over_time(-1, temp[5m])", t, null).warnings());
        assertEquals(List.of(), queries.instant("quantile(0.5, temp)", t, null).warnings());
    }

    @Test
    void anExplicitBucketHistogramIsQueriedAsTheExponentialHistogramItIsConvertedTo() {
        metrics.ingest(REGION, request(explicit("latency", T0, CUMULATIVE, new double[] {0, 5, 10},
                new long[] {0, 6, 4, 0}, 40), summary("rpc", T0)).toByteArray());
        assertEquals(List.of("latency{__temporality__=cumulative, __type__=histogram}"),
                keys(queries.instant("{\"latency\"}", T0, null)));
        assertEquals(Map.of("{__temporality__=cumulative}", 10.0), vector("histogram_count({\"latency\"})", T0));
        assertEquals(Map.of("{__temporality__=cumulative}", 40.0), vector("histogram_sum({\"latency\"})", T0));
        // 2.5 of the 6 observations in (0, 5], interpolated from zero as a classic histogram's lowest bucket is.
        assertEquals(5 * 2.5 / 6, single("histogram_quantile(0.25, {\"latency\"})"), 1e-12);
        // A summary is not among the metric types the guide lists, and carries no sample.
        assertEquals(Map.of(), vector("{\"rpc\"}", T0));
    }

    @Test
    void aGrowingCumulativeExplicitBucketHistogramIsNoCounterReset() {
        long t = T0 + 60_000;
        double[] bounds = {1, 2, 4};
        metrics.ingest(REGION, request(explicit("latency", t - 30_000, CUMULATIVE, bounds,
                new long[] {0, 100, 100, 0}, 400)).toByteArray());
        metrics.ingest(REGION, request(explicit("latency", t, CUMULATIVE, bounds, new long[] {0, 100, 190, 0}, 700))
                .toByteArray());
        assertEquals(Map.of("{__temporality__=cumulative}", 0.0), vector("resets({\"latency\"}[1m])", t));
        // A change of 90 over 30 s of a 1 m range, extrapolated over the 30 s before: twice the change.
        assertEquals(180.0, vector("histogram_count(increase({\"latency\"}[1m]))", t)
                .get("{__temporality__=cumulative}"), 1e-9);
    }

    @Test
    void aDeltaExplicitBucketHistogramLeansTowardTheDenserNeighborAsTheGuideSays() {
        double[] bounds = {1, 2, 4};
        long[] counts = {0, 10, 30, 0};
        metrics.ingest(REGION, request(explicit("latency", T0, CUMULATIVE, bounds, counts, 100),
                explicit("latency", T0, DELTA, bounds, counts, 100)).toByteArray());
        Map<String, Double> medians = vector("histogram_quantile(0.125, {\"latency\"})", T0);
        // Spread evenly, (1, 2]'s middle observation is about 1.5. Weighted, its density runs from 5 beside the empty
        // (0, 1] to 12.5 beside (2, 4], whose density is 15: the middle at 1 + t, where (4t + 3t * t) / 7 is a half.
        assertEquals(1.5, medians.get("{__temporality__=cumulative}"), 0.01);
        assertEquals(1 + (Math.sqrt(4 + 10.5) - 2) / 3, medians.get("{__temporality__=delta}"), 0.01);
    }

    @Test
    void aRangeQueryKeepsHistogramSamplesApartFromFloats() {
        long t = T0 + 60_000;
        metrics.ingest(REGION, request(exponential("latency", t)).toByteArray());
        PromQlValue.Series series = queriesRange("{\"latency\"}", t, t + 30_000, STEP).getFirst();
        assertEquals(0, series.size());
        assertEquals(3, series.histograms().length);
        assertArrayEquals(new long[] {t, t + 15_000, t + 30_000}, series.histogramMillis());
    }

    @Test
    void labelFunctionsCheckTheirLabelNamesAsPrometheusDoes() {
        long t = T0 + 60_000;
        PromQlException replace = assertThrows(PromQlException.class, () -> queries.instant(
                "label_replace({\"requests\"}, \"bad label\", \"x\", \"job\", \".*\")", t, null));
        assertEquals(422, replace.status());
        assertEquals("invalid destination label name in label_replace(): bad label", replace.getMessage());
        PromQlException join = assertThrows(PromQlException.class, () -> queries.instant(
                "label_join({\"requests\"}, \"d\", \",\", \"\")", t, null));
        assertEquals("invalid source label name in label_join(): ", join.getMessage());
        // label_join takes a UTF-8 name, as Prometheus 3 does.
        assertEquals(2, ((PromQlValue.Vector) queries.instant(
                "label_join({\"requests\"}, \"@team.name\", \",\", \"job\")", t, null).value()).samples().size());
    }

    private PromQlQueries queries(PromQlScan.Limits limits) {
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        context.setRegion(REGION);
        return new PromQlQueries(metrics, context, limits);
    }

    @Test
    void aResultOverTheLimitIsTruncatedWithTheGuidesWarning() {
        PromQlQueries.Result result = queries.instant("{\"temp\"}", T0 + 60_000, 2);
        assertEquals(2, ((PromQlValue.Vector) result.value()).samples().size());
        assertEquals(List.of("result truncated to the maximum of 2 series; refine the query or use the limit "
                + "parameter"), result.warnings());
        assertInstanceOf(PromQlValue.Scalar.class, queries.instant("1 + 1", T0, null).value());
        assertInstanceOf(PromQlValue.Text.class, queries.instant("\"text\"", T0, null).value());
    }

    /** The text of the one histogram sample a query gives. */
    private String histogram(String query, long t) {
        List<PromQlValue.Sample> samples = ((PromQlValue.Vector) queries.instant(query, t, null).value()).samples();
        assertEquals(1, samples.size(), samples.toString());
        return samples.getFirst().histogram().toString();
    }

    private List<PromQlValue.Series> range(String query, long start, long end) {
        return queriesRange(query, start, end, STEP);
    }

    private List<PromQlValue.Series> queriesRange(String query, long start, long end, long step) {
        return ((PromQlValue.Matrix) queries.range(query, start, end, step, null).value()).series();
    }

    private Map<String, Double> vector(String query, long t) {
        return vectorOf(queries, query, t);
    }

    private static Map<String, Double> vectorOf(PromQlQueries queries, String query, long t) {
        Map<String, Double> values = new LinkedHashMap<>();
        for (PromQlValue.Sample sample : ((PromQlValue.Vector) queries.instant(query, t, null).value()).samples()) {
            values.put(text(sample.labels()), sample.value());
        }
        return values;
    }

    /** The value of the one sample a query gives at {@code T0}. */
    private double single(String query) {
        Map<String, Double> values = vector(query, T0);
        assertEquals(1, values.size(), values.toString());
        return values.values().iterator().next();
    }

    private double scalar(String query, long t) {
        return ((PromQlValue.Scalar) queries.instant(query, t, null).value()).value();
    }

    private static List<String> keys(PromQlQueries.Result result) {
        return ((PromQlValue.Vector) result.value()).samples().stream().map(sample -> text(sample.labels())).toList();
    }

    /** A label set as {@code name{label=value, ...}}, its account and Region labels left out. */
    private static String text(Map<String, String> labels) {
        StringBuilder text = new StringBuilder(labels.getOrDefault(PromQlSeries.NAME, "")).append('{');
        boolean first = true;
        for (Map.Entry<String, String> label : labels.entrySet()) {
            if (label.getKey().equals(PromQlSeries.NAME) || label.getKey().startsWith("@aws.")) {
                continue;
            }
            text.append(first ? "" : ", ").append(label.getKey()).append('=').append(label.getValue());
            first = false;
        }
        return text.append('}').toString();
    }

    private static ExportMetricsServiceRequest request(Metric... metrics) {
        return ExportMetricsServiceRequest.newBuilder().addResourceMetrics(ResourceMetrics.newBuilder()
                .addScopeMetrics(ScopeMetrics.newBuilder().addAllMetrics(List.of(metrics)))).build();
    }

    /** An exponential histogram of one cumulative data point: 4 observations summing to 6, 3 of them in (2, 4]. */
    private static Metric exponential(String name, long millis) {
        return exponential(name, millis, new long[] {1, 3});
    }

    private static Metric exponential(String name, long millis, long[] counts) {
        return exponential(name, millis, 0, 0, counts);
    }

    private static Metric exponential(String name, long millis, double sum, long[] counts) {
        Metric metric = exponential(name, millis, 0, 0, counts);
        return metric.toBuilder().setExponentialHistogram(metric.getExponentialHistogram().toBuilder()
                .setDataPoints(0, metric.getExponentialHistogram().getDataPoints(0).toBuilder().setSum(sum))).build();
    }

    private static Metric exponential(String name, long millis, int scale, int offset, long[] counts) {
        ExponentialHistogramDataPoint.Buckets.Builder buckets = ExponentialHistogramDataPoint.Buckets.newBuilder()
                .setOffset(offset);
        long count = 0;
        for (long bucket : counts) {
            buckets.addBucketCounts(bucket);
            count += bucket;
        }
        return Metric.newBuilder().setName(name).setExponentialHistogram(ExponentialHistogram.newBuilder()
                .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                .addDataPoints(ExponentialHistogramDataPoint.newBuilder().setTimeUnixNano(millis * 1_000_000L)
                        .setScale(scale).setCount(count).setSum(6).setPositive(buckets))).build();
    }

    /** An explicit-bucket histogram of one data point. */
    private static Metric explicit(String name, long millis, AggregationTemporality temporality, double[] bounds,
                                   long[] counts, double sum) {
        HistogramDataPoint.Builder point = HistogramDataPoint.newBuilder().setTimeUnixNano(millis * 1_000_000L)
                .setSum(sum);
        long count = 0;
        for (long bucket : counts) {
            point.addBucketCounts(bucket);
            count += bucket;
        }
        for (double bound : bounds) {
            point.addExplicitBounds(bound);
        }
        return Metric.newBuilder().setName(name).setHistogram(Histogram.newBuilder()
                .setAggregationTemporality(temporality).addDataPoints(point.setCount(count))).build();
    }

    private static Metric summary(String name, long millis) {
        return Metric.newBuilder().setName(name).setSummary(Summary.newBuilder().addDataPoints(SummaryDataPoint
                .newBuilder().setTimeUnixNano(millis * 1_000_000L).setCount(2).setSum(3)
                .addQuantileValues(SummaryDataPoint.ValueAtQuantile.newBuilder().setQuantile(0.5).setValue(1))))
                .build();
    }

    private static Metric gauge(String name, List<NumberDataPoint> points) {
        return Metric.newBuilder().setName(name).setGauge(Gauge.newBuilder().addAllDataPoints(points)).build();
    }

    private static NumberDataPoint point(long millis, double value, String key, String label) {
        return NumberDataPoint.newBuilder().setTimeUnixNano(millis * 1_000_000L).setAsDouble(value)
                .addAttributes(KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(label)))
                .build();
    }
}
