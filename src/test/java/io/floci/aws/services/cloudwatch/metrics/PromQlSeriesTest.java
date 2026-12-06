package io.floci.aws.services.cloudwatch.metrics;

import com.google.protobuf.ByteString;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.ArrayValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.common.v1.KeyValueList;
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
import io.opentelemetry.proto.metrics.v1.Sum;
import io.opentelemetry.proto.metrics.v1.Summary;
import io.opentelemetry.proto.metrics.v1.SummaryDataPoint;
import io.opentelemetry.proto.resource.v1.Resource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromQlSeriesTest {

    private static final long MILLIS = 1_780_662_000_000L;

    @Test
    void aDataPointIsLabelledByScopeAsTheUserGuideFlattensOtlp() {
        ExportMetricsServiceRequest request = request(ResourceMetrics.newBuilder()
                .setResource(Resource.newBuilder().addAttributes(attribute("service.name", text("myservice"))))
                .setSchemaUrl("https://opentelemetry.io/schemas/1.26.0")
                .addScopeMetrics(ScopeMetrics.newBuilder()
                        .setScope(InstrumentationScope.newBuilder().setName("otel-go/metrics").setVersion("1.2.0")
                                .addAttributes(attribute("library.kind", text("http"))))
                        .setSchemaUrl("https://opentelemetry.io/schemas/1.27.0")
                        .addMetrics(gauge("http.server.active_requests",
                                point(MILLIS, 3, attribute("cpu", text("cpu0")))))));

        Map<SortedMap<String, String>, Map<Long, Double>> series = read("123456789012", "us-east-1",
                request.toByteArray());

        assertEquals(1, series.size());
        SortedMap<String, String> labels = series.keySet().iterator().next();
        assertEquals(new TreeMap<>(Map.of(
                "__name__", "http.server.active_requests",
                "@aws.account", "123456789012",
                "@aws.region", "us-east-1",
                "@resource.service.name", "myservice",
                "@resource.@schema_url", "https://opentelemetry.io/schemas/1.26.0",
                "@instrumentation.@name", "otel-go/metrics",
                "@instrumentation.@version", "1.2.0",
                "@instrumentation.@schema_url", "https://opentelemetry.io/schemas/1.27.0",
                "@instrumentation.library.kind", "http",
                "cpu", "cpu0")), labels);
        assertEquals(Map.of(MILLIS, 3.0), series.get(labels));
        assertEquals("http.server.active_requests", PromQlSeries.label(labels, "@datapoint.@name"));
        assertEquals("cpu0", PromQlSeries.label(labels, "@datapoint.cpu"));
        assertNull(PromQlSeries.label(labels, "@datapoint.@resource.service.name"));
    }

    @Test
    void dataPointsWithTheSameLabelsAreOneSeriesAndOthersAreSortedAsPrometheusSortsThem() {
        ExportMetricsServiceRequest first = request(ResourceMetrics.newBuilder().addScopeMetrics(
                ScopeMetrics.newBuilder().addMetrics(sum("requests", point(MILLIS, 1, attribute("route", text("/b"))),
                        point(MILLIS, 2, attribute("route", text("/a")))))));
        ExportMetricsServiceRequest second = request(ResourceMetrics.newBuilder().addScopeMetrics(
                ScopeMetrics.newBuilder().addMetrics(sum("requests", point(MILLIS + 1000, 4,
                        attribute("route", text("/b")))))));

        Map<SortedMap<String, String>, Map<Long, Double>> series = read("1", "r", first.toByteArray(),
                second.toByteArray());

        List<SortedMap<String, String>> sorted = new ArrayList<>(series.keySet());
        sorted.sort(PromQlSeries.ORDER);
        assertEquals(List.of("/a", "/b"), sorted.stream().map(labels -> labels.get("route")).toList());
        assertEquals(Map.of(MILLIS, 1.0, MILLIS + 1000, 4.0), series.get(sorted.get(1)));
        // A shorter label set sorts first, and labels are compared name by name, then value by value.
        assertTrue(PromQlSeries.ORDER.compare(new TreeMap<>(Map.of("a", "1")),
                new TreeMap<>(Map.of("a", "1", "b", "0"))) < 0);
        assertTrue(PromQlSeries.ORDER.compare(new TreeMap<>(Map.of("a", "2")),
                new TreeMap<>(Map.of("b", "1"))) < 0);
    }

    @Test
    void attributeValuesThatAreNotStringsAreRenderedAsTheCollectorRendersThem() {
        AnyValue array = AnyValue.newBuilder().setArrayValue(ArrayValue.newBuilder()
                .addValues(text("a")).addValues(AnyValue.newBuilder().setIntValue(2))).build();
        AnyValue map = AnyValue.newBuilder().setKvlistValue(KeyValueList.newBuilder()
                .addValues(attribute("z", AnyValue.newBuilder().setBoolValue(true).build()))
                .addValues(attribute("a", text("x")))).build();
        ExportMetricsServiceRequest request = request(ResourceMetrics.newBuilder().addScopeMetrics(
                ScopeMetrics.newBuilder().addMetrics(gauge("m", point(MILLIS, 1,
                        attribute("bool", AnyValue.newBuilder().setBoolValue(false).build()),
                        attribute("int", AnyValue.newBuilder().setIntValue(-42).build()),
                        attribute("double", AnyValue.newBuilder().setDoubleValue(0.25).build()),
                        attribute("bytes", AnyValue.newBuilder().setBytesValue(ByteString.copyFromUtf8("hi")).build()),
                        attribute("array", array), attribute("map", map),
                        attribute("empty", text("")), attribute("@scoped", text("dropped")))))));

        Map<String, String> labels = read("1", "r", request.toByteArray()).keySet().iterator().next();

        assertEquals("false", labels.get("bool"));
        assertEquals("-42", labels.get("int"));
        assertEquals("0.25", labels.get("double"));
        assertEquals("aGk=", labels.get("bytes"));
        assertEquals("[\"a\",2]", labels.get("array"));
        assertEquals("{\"a\":\"x\",\"z\":true}", labels.get("map"));
        // An empty value is no label, and a bare key that would read as a scoped label is no data point attribute.
        assertFalse(labels.containsKey("empty"));
        assertFalse(labels.containsKey("@scoped"));
    }

    @Test
    void aDoubleIsPrintedAsJavaScriptPrintsANumber() {
        assertEquals("1", PromQlSeries.number(1.0));
        assertEquals("-2.5", PromQlSeries.number(-2.5));
        assertEquals("0.0000001", PromQlSeries.number(1e-7));
        assertEquals("1e-8", PromQlSeries.number(1e-8));
        assertEquals("1.5e-8", PromQlSeries.number(1.5e-8));
        assertEquals("100000000000000000000", PromQlSeries.number(1e20));
        assertEquals("1e+21", PromQlSeries.number(1e21));
        assertEquals("-1.25e+22", PromQlSeries.number(-1.25e22));
        assertEquals("0", PromQlSeries.number(-0.0));
        assertEquals("NaN", PromQlSeries.number(Double.NaN));
        assertEquals("+Inf", PromQlSeries.number(Double.POSITIVE_INFINITY));
    }

    @Test
    void onlyRecordedDataPointsOfTheStoredMetricTypesCarrySamples() {
        NumberDataPoint unrecorded = point(MILLIS, 7).toBuilder().setFlags(1).build();
        Metric histogram = Metric.newBuilder().setName("latency").setHistogram(Histogram.newBuilder()
                .addDataPoints(HistogramDataPoint.newBuilder().setTimeUnixNano(MILLIS * 1_000_000L).setCount(1)
                        .setFlags(1)))
                .build();
        Metric summary = Metric.newBuilder().setName("rpc").setSummary(Summary.newBuilder()
                .addDataPoints(SummaryDataPoint.newBuilder().setTimeUnixNano(MILLIS * 1_000_000L).setCount(1)))
                .build();
        ExportMetricsServiceRequest request = request(ResourceMetrics.newBuilder().addScopeMetrics(
                ScopeMetrics.newBuilder().addMetrics(gauge("gaps", unrecorded, point(MILLIS + 1000, 8)))
                        .addMetrics(histogram).addMetrics(summary)));

        Map<SortedMap<String, String>, Map<Long, Double>> series = read("1", "r", request.toByteArray(),
                new byte[] {(byte) 0xff});

        assertEquals(1, series.size());
        assertEquals(Map.of(MILLIS + 1000, 8.0), series.values().iterator().next());
    }

    @Test
    void anExponentialHistogramIsReadAsNativeHistogramsLabelledWithItsTypeAndTemporality() {
        Metric latency = Metric.newBuilder().setName("latency").setExponentialHistogram(ExponentialHistogram
                .newBuilder().setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                .addDataPoints(exponential(MILLIS, 0, 4).setPositive(ExponentialHistogramDataPoint.Buckets
                        .newBuilder().setOffset(0).addBucketCounts(1).addBucketCounts(3)))
                // Prometheus refuses a scale below -4, and a point flagged as having no recorded value has none.
                .addDataPoints(exponential(MILLIS + 1000, -5, 1))
                .addDataPoints(exponential(MILLIS + 2000, 0, 1).setFlags(1)))
                .build();
        Map<SortedMap<String, String>, List<String>> read = new LinkedHashMap<>();
        PromQlSeries.forEachPoint(List.of(new OtlpMetricsService.StoredRequest(request(ResourceMetrics.newBuilder()
                        .addScopeMetrics(ScopeMetrics.newBuilder().addMetrics(latency))).toByteArray(), false)),
                "111111111111", "eu-west-1",
                (labels, millis, value, histogram) -> {
                    // A point whose conversion Prometheus refuses has no sample.
                    PromQlHistogram converted = histogram.convert();
                    if (converted != null) {
                        read.computeIfAbsent(labels, key -> new ArrayList<>()).add(millis + " " + converted);
                    }
                });

        assertEquals(1, read.size());
        SortedMap<String, String> labels = read.keySet().iterator().next();
        assertEquals("histogram", labels.get("__type__"));
        assertEquals("delta", labels.get("__temporality__"));
        assertEquals("latency", labels.get("__name__"));
        assertEquals(List.of(MILLIS + " {count:4, sum:6, (1,2]:1, (2,4]:3}"), read.get(labels));
    }

    @Test
    void aResourceTagReadsAsAnAwsTagOnlyInARequestOTelEnrichmentWrote() {
        byte[] request = request(ResourceMetrics.newBuilder()
                .setResource(Resource.newBuilder()
                        .addAttributes(attribute("cloud.resource_id", text("arn:aws:sqs:us-east-1:123456789012:jobs")))
                        .addAttributes(attribute("tag.Team", text("backend"))))
                .addScopeMetrics(ScopeMetrics.newBuilder().addMetrics(gauge("NumberOfMessagesSent",
                        point(MILLIS, 1))))).toByteArray();

        SortedMap<String, String> enriched = read("123456789012", "us-east-1", true, request).keySet().iterator()
                .next();
        SortedMap<String, String> sent = read("123456789012", "us-east-1", false, request).keySet().iterator().next();

        assertEquals("backend", enriched.get("@aws.tag.Team"));
        assertEquals("arn:aws:sqs:us-east-1:123456789012:jobs", enriched.get("@resource.cloud.resource_id"));
        assertFalse(enriched.containsKey("@resource.tag.Team"));
        assertEquals("backend", sent.get("@resource.tag.Team"));
        assertFalse(sent.containsKey("@aws.tag.Team"));
    }

    private static ExponentialHistogramDataPoint.Builder exponential(long millis, int scale, long count) {
        return ExponentialHistogramDataPoint.newBuilder().setTimeUnixNano(millis * 1_000_000L).setScale(scale)
                .setCount(count).setSum(6);
    }

    /** Each series' samples, as the stored requests' data points give them. */
    private static Map<SortedMap<String, String>, Map<Long, Double>> read(String account, String region,
                                                                         byte[]... requests) {
        return read(account, region, false, requests);
    }

    /** As {@link #read(String, String, byte[]...)}, for requests a caller sent or OTel enrichment wrote. */
    private static Map<SortedMap<String, String>, Map<Long, Double>> read(String account, String region,
                                                                         boolean enriched, byte[]... requests) {
        Map<SortedMap<String, String>, Map<Long, Double>> series = new LinkedHashMap<>();
        List<OtlpMetricsService.StoredRequest> stored = new ArrayList<>();
        for (byte[] request : requests) {
            stored.add(new OtlpMetricsService.StoredRequest(request, enriched));
        }
        PromQlSeries.forEachPoint(stored, account, region,
                (labels, millis, value, histogram) -> series.computeIfAbsent(labels, key -> new TreeMap<>())
                        .put(millis, value));
        return series;
    }

    private static ExportMetricsServiceRequest request(ResourceMetrics.Builder resource) {
        return ExportMetricsServiceRequest.newBuilder().addResourceMetrics(resource).build();
    }

    private static Metric gauge(String name, NumberDataPoint... points) {
        return Metric.newBuilder().setName(name).setGauge(Gauge.newBuilder().addAllDataPoints(List.of(points)))
                .build();
    }

    private static Metric sum(String name, NumberDataPoint... points) {
        return Metric.newBuilder().setName(name).setSum(Sum.newBuilder().addAllDataPoints(List.of(points))).build();
    }

    private static NumberDataPoint point(long millis, long value, KeyValue... attributes) {
        return NumberDataPoint.newBuilder().setTimeUnixNano(millis * 1_000_000L).setAsInt(value)
                .addAllAttributes(List.of(attributes)).build();
    }

    private static KeyValue attribute(String key, AnyValue value) {
        return KeyValue.newBuilder().setKey(key).setValue(value).build();
    }

    private static AnyValue text(String value) {
        return AnyValue.newBuilder().setStringValue(value).build();
    }
}
