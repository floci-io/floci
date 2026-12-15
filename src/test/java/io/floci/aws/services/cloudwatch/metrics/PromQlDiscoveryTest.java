package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.StorageFactories;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.Gauge;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The user guide's scan limits, "Max series scanned per 24h window" and "Max samples scanned per 24h window", both
 * refused with a 422, checked here with smaller limits than the guide's 100,000 series and 300,000,000 samples.
 */
class PromQlDiscoveryTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "eu-west-1";
    private static final long DAY = Duration.ofDays(1).toMillis();
    private static final long MILLIS = 1_780_617_600_000L;

    @TempDir
    Path directory;

    @Test
    void aRequestScanningMoreSeriesInADayThanTheLimitIsRefused() {
        OtlpMetricsService metrics = metrics();
        metrics.ingest(REGION, request(point(MILLIS, "a"), point(MILLIS + 1, "b"), point(MILLIS + DAY, "c"),
                point(MILLIS + DAY + 1, "d")).toByteArray());
        // Two series in each day are within a limit of two, though the request scans four.
        assertEquals(4, discovery(metrics, 2, 100).series(List.of(selector()), MILLIS, MILLIS + DAY + 1, null)
                .data().size());
        metrics.ingest(REGION, request(point(MILLIS + 2, "e")).toByteArray());

        PromQlException refused = assertThrows(PromQlException.class,
                () -> discovery(metrics, 2, 100).labels(List.of(), null, null, null));

        assertEquals(422, refused.status());
        assertEquals("execution", refused.errorType());
        assertEquals("the query would scan more than 2 series in a 24-hour window", refused.getMessage());
        // Series the selectors do not select, or outside the range, are not scanned.
        assertEquals(2, discovery(metrics, 2, 100).series(List.of(PromQlSelector.parse("{\"m\", host=~\"a|b\"}")),
                MILLIS, MILLIS + DAY + 1, null).data().size());
        assertEquals(2, discovery(metrics, 2, 100).series(List.of(selector()), MILLIS + DAY, MILLIS + DAY + 1, null)
                .data().size());
    }

    @Test
    void aRequestScanningMoreSamplesInADayThanTheLimitIsRefused() {
        OtlpMetricsService metrics = metrics();
        metrics.ingest(REGION, request(point(MILLIS, "a"), point(MILLIS + 1, "a"), point(MILLIS + DAY, "a"))
                .toByteArray());
        assertEquals(1, discovery(metrics, 100, 2).series(List.of(selector()), MILLIS, MILLIS + DAY, null)
                .data().size());
        metrics.ingest(REGION, request(point(MILLIS + 2, "a")).toByteArray());

        PromQlException refused = assertThrows(PromQlException.class,
                () -> discovery(metrics, 100, 2).labelValues("host", List.of(), null, null, null));

        assertEquals(422, refused.status());
        assertEquals("the query would scan more than 2 samples in a 24-hour window", refused.getMessage());
    }

    /**
     * "Execution timeout: 20 seconds", whatever the request selects: a request whose selectors select none of many
     * series is refused once the clock it reads every so often has passed the timeout.
     */
    @Test
    void aRequestRunningPastTheExecutionTimeoutIsRefusedWhateverItSelects() {
        OtlpMetricsService metrics = metrics();
        NumberDataPoint[] points = new NumberDataPoint[600];
        for (int i = 0; i < points.length; i++) {
            points[i] = point(MILLIS + i, "host-" + i);
        }
        metrics.ingest(REGION, request(points).toByteArray());
        List<PromQlSelector> nothing = List.of(PromQlSelector.parse("{\"m\", host=\"none\"}"),
                PromQlSelector.parse("{\"other\"}"));
        assertEquals(List.of(), discovery(metrics, 100, 100).labels(nothing, null, null, null).data());
        AtomicLong reads = new AtomicLong();
        LongSupplier pastTheTimeout = () -> reads.getAndIncrement() == 0 ? 0L
                : PromQlScan.Limits.GUIDE.executionTimeout().plusSeconds(1).toNanos();

        PromQlException refused = assertThrows(PromQlException.class,
                () -> discovery(metrics, 100, 100, pastTheTimeout).labels(nothing, null, null, null));

        assertEquals(422, refused.status());
        assertEquals("the query exceeded the execution timeout of 20 seconds", refused.getMessage());
    }

    @Test
    void theScansBookkeepingCountsAgainstTheMemoryBudgetAndIsGivenBack() {
        OtlpMetricsService metrics = metrics();
        NumberDataPoint[] points = new NumberDataPoint[200];
        for (int i = 0; i < points.length; i++) {
            points[i] = point(MILLIS + i * DAY, "h" + i);
        }
        metrics.ingest(REGION, request(points).toByteArray());
        AtomicLong pool = new AtomicLong();
        // 200 days, a series in each: about 200 windows and 600 entries of bookkeeping, some 110 kB.
        PromQlException refused = assertThrows(PromQlException.class,
                () -> discovery(metrics, 50_000, pool).labels(List.of(selector()), null, null, null));
        assertEquals(422, refused.status());
        assertEquals(0, pool.get());

        assertEquals(List.of("@aws.account", "@aws.region", "__name__", "host"),
                discovery(metrics, 500_000, pool).labels(List.of(selector()), null, null, null).data());
        assertEquals(0, pool.get());
    }

    @Test
    void aResultKeepsItsSmallestEntriesInOrderAndSaysWhenItDroppedOthers() {
        OtlpMetricsService metrics = metrics();
        metrics.ingest(REGION, request(point(MILLIS, "e"), point(MILLIS, "c"), point(MILLIS, "a"), point(MILLIS, "d"),
                point(MILLIS, "b"), point(MILLIS + 1, "a")).toByteArray());
        PromQlDiscovery discovery = discovery(metrics, 100, 100);

        PromQlDiscovery.Discovered<SortedMap<String, String>> series =
                discovery.series(List.of(selector()), MILLIS, MILLIS + 1, 2);
        assertEquals(List.of("a", "b"), series.data().stream().map(labels -> labels.get("host")).toList());
        assertEquals(List.of(PromQlDiscovery.TRUNCATED), series.warnings());
        PromQlDiscovery.Discovered<String> values = discovery.labelValues("host", List.of(), null, null, 3);
        assertEquals(List.of("a", "b", "c"), values.data());
        assertEquals(List.of(PromQlDiscovery.TRUNCATED), values.warnings());
        PromQlDiscovery.Discovered<String> all = discovery.labelValues("host", List.of(), null, null, 5);
        assertEquals(List.of("a", "b", "c", "d", "e"), all.data());
        assertEquals(List.of(), all.warnings());
    }

    @Test
    void aLabelNameOverFiveThousandBytesIsRefused() {
        PromQlException refused = assertThrows(PromQlException.class,
                () -> discovery(metrics(), 100, 100).labelValues("a".repeat(5001), List.of(), null, null, null));
        assertEquals(400, refused.status());
        assertEquals("label name exceeds the maximum length of 5000 bytes", refused.getMessage());
    }

    private OtlpMetricsService metrics() {
        StorageFactory factory = StorageFactories.open(directory, "memory", ACCOUNT);
        return new OtlpMetricsService(factory);
    }

    private static PromQlDiscovery discovery(OtlpMetricsService metrics, int maxSeries, long maxSamples) {
        return discovery(metrics, maxSeries, maxSamples, () -> 0L);
    }

    private static PromQlDiscovery discovery(OtlpMetricsService metrics, int maxSeries, long maxSamples,
                                             LongSupplier nanoTime) {
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        context.setRegion(REGION);
        return new PromQlDiscovery(metrics, context, new PromQlScan.Limits(maxSeries, maxSamples,
                PromQlScan.Limits.GUIDE.executionTimeout(), nanoTime));
    }

    private static PromQlDiscovery discovery(OtlpMetricsService metrics, long maxBytes, AtomicLong pool) {
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        context.setRegion(REGION);
        PromQlScan.Limits guide = PromQlScan.Limits.GUIDE;
        return new PromQlDiscovery(metrics, context, new PromQlScan.Limits(guide.maxSeriesPerWindow(),
                guide.maxSamplesPerWindow(), guide.executionTimeout(), guide.nanoTime(), guide.maxSamplesInMemory(),
                maxBytes, pool));
    }

    private static PromQlSelector selector() {
        return PromQlSelector.parse("{\"m\"}");
    }

    private static ExportMetricsServiceRequest request(NumberDataPoint... points) {
        return ExportMetricsServiceRequest.newBuilder().addResourceMetrics(ResourceMetrics.newBuilder()
                .addScopeMetrics(ScopeMetrics.newBuilder().addMetrics(Metric.newBuilder().setName("m")
                        .setGauge(Gauge.newBuilder().addAllDataPoints(List.of(points)))))).build();
    }

    private static NumberDataPoint point(long millis, String host) {
        return NumberDataPoint.newBuilder().setTimeUnixNano(millis * 1_000_000L).setAsDouble(1)
                .addAttributes(KeyValue.newBuilder().setKey("host")
                        .setValue(AnyValue.newBuilder().setStringValue(host))).build();
    }
}
