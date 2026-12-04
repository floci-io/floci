package io.floci.aws.services.cloudwatch.metrics;

import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Histogram;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Instrument;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Metric;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Point;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Scope;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** How a service's OpenTelemetry metrics are stored, as PromQL then reads them. */
class VendedOtlpMetricsTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "eu-west-3";
    private static final long MILLIS = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli();
    private static final long NANOS = MILLIS * 1_000_000L;
    private static final long STARTED = NANOS - 3_600_000_000_000L;

    private final OtlpMetricsService otlp = mock(OtlpMetricsService.class);
    private final VendedOtlpMetrics metrics = new VendedOtlpMetrics(otlp);

    @Test
    void eachMetricIsLabelledWithItsResourceScopeAndDataPointAttributes() {
        Map<SortedMap<String, String>, Double> read = points(publish(resource(
                new Metric("valkey.clients.connected", "{client}", Instrument.UP_DOWN_COUNTER,
                        List.of(new Point(Map.of("valkey.role", "primary"), STARTED, NANOS, 4))))));

        assertEquals(Map.of(new TreeMap<>(Map.ofEntries(
                Map.entry("__name__", "valkey.clients.connected"),
                Map.entry("@aws.account", ACCOUNT),
                Map.entry("@aws.region", REGION),
                Map.entry("@resource.cloud.provider", "aws"),
                Map.entry("@resource.aws.elasticache.node.id", "orders-001"),
                Map.entry("@instrumentation.@name", "cloudwatch.aws/elasticache"),
                Map.entry("@instrumentation.@version", "1.0.0"),
                Map.entry("@instrumentation.cloudwatch.solution", "vended"),
                Map.entry("valkey.role", "primary"))), 4.0), read);
    }

    @Test
    void aCounterIsAMonotonicCumulativeSumFromTheTimeItStarted() {
        DynamicMessage metric = onlyMetric(publish(resource(new Metric("valkey.commands.processed", "{command}",
                Instrument.COUNTER, List.of(new Point(Map.of(), STARTED, NANOS, 12))))));

        DynamicMessage sum = (DynamicMessage) metric.getField(OtlpDescriptors.SUM_FIELD);
        assertEquals("{command}", metric.getField(OtlpDescriptors.METRIC_UNIT));
        assertTrue((Boolean) sum.getField(OtlpDescriptors.SUM_IS_MONOTONIC));
        assertEquals(2, ((EnumValueDescriptor) sum.getField(OtlpDescriptors.SUM_TEMPORALITY)).getNumber(),
                "cumulative");
        DynamicMessage point = (DynamicMessage) sum.getRepeatedField(OtlpDescriptors.SUM_DATA_POINTS, 0);
        assertEquals(STARTED, point.getField(OtlpDescriptors.NUMBER_POINT_START_TIME_UNIX_NANO));
        assertEquals(NANOS, point.getField(OtlpDescriptors.NUMBER_POINT_TIME_UNIX_NANO));
        assertEquals(12.0, point.getField(OtlpDescriptors.NUMBER_POINT_AS_DOUBLE));
    }

    @Test
    void anUpDownCounterIsACumulativeSumThatIsNotMonotonic() {
        DynamicMessage metric = onlyMetric(publish(resource(new Metric("valkey.memory.used", "By",
                Instrument.UP_DOWN_COUNTER, List.of(new Point(Map.of(), STARTED, NANOS, 1024))))));

        DynamicMessage sum = (DynamicMessage) metric.getField(OtlpDescriptors.SUM_FIELD);
        assertFalse((Boolean) sum.getField(OtlpDescriptors.SUM_IS_MONOTONIC));
        assertEquals(2, ((EnumValueDescriptor) sum.getField(OtlpDescriptors.SUM_TEMPORALITY)).getNumber());
    }

    @Test
    void aGaugeIsSampledWithoutAStartTime() {
        DynamicMessage metric = onlyMetric(publish(resource(new Metric("valkey.memory.fragmentation_ratio", "1",
                Instrument.GAUGE, List.of(new Point(Map.of(), STARTED, NANOS, 1.5))))));

        assertTrue(metric.hasField(OtlpDescriptors.GAUGE_FIELD));
        DynamicMessage point = (DynamicMessage) ((DynamicMessage) metric.getField(OtlpDescriptors.GAUGE_FIELD))
                .getRepeatedField(OtlpDescriptors.GAUGE_DATA_POINTS, 0);
        assertEquals(0L, point.getField(OtlpDescriptors.NUMBER_POINT_START_TIME_UNIX_NANO));
        assertEquals(1.5, point.getField(OtlpDescriptors.NUMBER_POINT_AS_DOUBLE));
    }

    @Test
    void anExponentialHistogramIsADeltaDistributionOverItsInterval() {
        long intervalStart = NANOS - 60_000_000_000L;
        Histogram histogram = new Histogram(4, 1000, 100, 400, 3, 1, 53, List.of(1L, 0L, 2L));
        DynamicMessage metric = onlyMetric(publish(resource(new Metric("system.network.io.rate", "By/s",
                Instrument.EXPONENTIAL_HISTOGRAM, List.of(new Point(Map.of("network.io.direction", "receive"),
                        intervalStart, NANOS, 0, histogram))))));

        DynamicMessage data = (DynamicMessage) metric.getField(OtlpDescriptors.EXPONENTIAL_HISTOGRAM_FIELD);
        assertEquals("By/s", metric.getField(OtlpDescriptors.METRIC_UNIT));
        assertEquals(1, ((EnumValueDescriptor) data.getField(OtlpDescriptors.EXP_HISTOGRAM_TEMPORALITY)).getNumber(),
                "delta");
        DynamicMessage point = (DynamicMessage) data.getRepeatedField(
                OtlpDescriptors.EXPONENTIAL_HISTOGRAM_DATA_POINTS, 0);
        assertEquals(intervalStart, point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_START_TIME_UNIX_NANO));
        assertEquals(NANOS, point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_TIME_UNIX_NANO));
        assertEquals(4L, point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_COUNT));
        assertEquals(1000.0, point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_SUM));
        assertEquals(100.0, point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_MIN));
        assertEquals(400.0, point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_MAX));
        assertEquals(3, point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_SCALE));
        assertEquals(1L, point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_ZERO_COUNT));
        DynamicMessage positive = (DynamicMessage) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_POSITIVE);
        assertEquals(53, positive.getField(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_OFFSET));
        assertEquals(List.of(1L, 0L, 2L), positive.getField(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_COUNTS));
    }

    @Test
    void noResourceStoresNoRequest() {
        metrics.publish(ACCOUNT, REGION, List.of());

        verify(otlp, never()).ingestEnriched(anyString(), anyString(), anyString(), any());
    }

    private byte[] publish(OtlpResourceMetrics resource) {
        metrics.publish(ACCOUNT, REGION, List.of(resource));
        ArgumentCaptor<byte[]> request = ArgumentCaptor.forClass(byte[].class);
        verify(otlp).ingestEnriched(eq(ACCOUNT), eq(REGION), anyString(), request.capture());
        return request.getValue();
    }

    private static OtlpResourceMetrics resource(Metric metric) {
        return new OtlpResourceMetrics(Map.of("cloud.provider", "aws", "aws.elasticache.node.id", "orders-001"),
                List.of(new Scope("cloudwatch.aws/elasticache", "1.0.0", Map.of("cloudwatch.solution", "vended"),
                        List.of(metric))));
    }

    private static DynamicMessage onlyMetric(byte[] request) {
        try {
            DynamicMessage decoded = new OtlpMetricsDecoder().decodeProtobuf(request);
            DynamicMessage resourceMetrics = (DynamicMessage) decoded.getRepeatedField(
                    OtlpDescriptors.RESOURCE_METRICS_LIST, 0);
            DynamicMessage scopeMetrics = (DynamicMessage) resourceMetrics.getRepeatedField(
                    OtlpDescriptors.SCOPE_METRICS_LIST, 0);
            assertEquals(1, scopeMetrics.getRepeatedFieldCount(OtlpDescriptors.METRICS_LIST));
            return (DynamicMessage) scopeMetrics.getRepeatedField(OtlpDescriptors.METRICS_LIST, 0);
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    private static Map<SortedMap<String, String>, Double> points(byte[] request) {
        Map<SortedMap<String, String>, Double> read = new LinkedHashMap<>();
        PromQlSeries.forEachPoint(List.of(new OtlpMetricsService.StoredRequest(request, true)), ACCOUNT, REGION,
                (labels, millis, value, histogram) -> {
                    assertEquals(MILLIS, millis);
                    read.put(labels, value);
                });
        return read;
    }
}
