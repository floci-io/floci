package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.OTelEnrichment;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** How CloudWatch's OTel enrichment republishes the datapoints a service vends, as PromQL then reads them. */
class VendedMetricsEnrichmentTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:sqs:us-east-1:123456789012:jobs";
    private static final VendedResource QUEUE = new VendedResource("AWS::SQS::Queue", ARN, Map.of("Team", "backend"));
    private static final long SECONDS = Instant.parse("2026-12-04T10:00:00Z").getEpochSecond();

    private final OTelEnrichmentService enrichments = mock(OTelEnrichmentService.class);
    private final ObservabilityAdminService observabilityAdmin = mock(ObservabilityAdminService.class);
    private final OtlpMetricsService otlp = mock(OtlpMetricsService.class);
    private final VendedMetricsEnrichment enrichment = new VendedMetricsEnrichment(enrichments, observabilityAdmin,
            otlp);

    @Test
    void nothingIsRepublishedWhileEnrichmentIsStopped() {
        when(enrichments.get(ACCOUNT, REGION)).thenReturn(Optional.empty());

        enrichment.enrich(ACCOUNT, REGION, "AWS/SQS", List.of(sent(3)), QUEUE);

        verify(otlp, never()).ingestEnriched(anyString(), anyString(), anyString(), any());
    }

    @Test
    void aSumIsLabelledWithItsResourceScopeAndDimensions() {
        running(List.of(), List.of(), true, true);

        Map<SortedMap<String, String>, Double> read = sums(enrich(sent(3)));

        assertEquals(Map.of(new TreeMap<>(Map.ofEntries(
                Map.entry("__name__", "NumberOfMessagesSent"),
                Map.entry("@aws.account", ACCOUNT),
                Map.entry("@aws.region", REGION),
                Map.entry("@aws.tag.Team", "backend"),
                Map.entry("@resource.cloud.resource_id", ARN),
                Map.entry("@resource.cloud.provider", "aws"),
                Map.entry("@resource.cloud.region", REGION),
                Map.entry("@resource.cloud.account.id", ACCOUNT),
                Map.entry("@instrumentation.@name", "cloudwatch.aws/sqs"),
                Map.entry("@instrumentation.cloudwatch.source", "aws.sqs"),
                Map.entry("@instrumentation.cloudwatch.solution", "CloudWatchOTelEnrichment"),
                Map.entry("QueueName", "jobs"))), 3.0), read);
    }

    @Test
    void aGaugeIsAOneBucketDeltaHistogramOfItsSamples() {
        running(List.of(), List.of(), false, false);
        MetricDatum visible = datum("ApproximateNumberOfMessagesVisible", 3, 12, 2, 6);

        List<String> read = new ArrayList<>();
        PromQlSeries.forEachPoint(List.of(new OtlpMetricsService.StoredRequest(enrich(visible), true)), ACCOUNT,
                REGION, (labels, millis, value, histogram) -> {
                    assertEquals("histogram", labels.get("__type__"));
                    assertEquals("delta", labels.get("__temporality__"));
                    PromQlHistogram converted = histogram.convert();
                    read.add(millis + " " + converted.count() + " " + converted.sum());
                });

        assertEquals(List.of(SECONDS * 1000 + " 3.0 12.0"), read);
    }

    @Test
    void theFiltersKeepTheIncludedMetricsTheExcludedOnesDoNotName() {
        OTelEnrichment enrichment = new OTelEnrichment(
                List.of(new MetricStreamFilter("AWS/SQS", null), new MetricStreamFilter("AWS/EC2",
                        List.of("CPUUtilization"))),
                List.of(new MetricStreamFilter("AWS/SQS", List.of("NumberOfEmptyReceives"))), false, null, null);

        assertTrue(VendedMetricsEnrichment.inScope(enrichment, "AWS/SQS", "NumberOfMessagesSent"));
        assertFalse(VendedMetricsEnrichment.inScope(enrichment, "AWS/SQS", "NumberOfEmptyReceives"));
        assertTrue(VendedMetricsEnrichment.inScope(enrichment, "AWS/EC2", "CPUUtilization"));
        assertFalse(VendedMetricsEnrichment.inScope(enrichment, "AWS/EC2", "NetworkIn"));
        assertFalse(VendedMetricsEnrichment.inScope(enrichment, "aws/sqs", "NumberOfMessagesSent"));
        OTelEnrichment everything = new OTelEnrichment(List.of(),
                List.of(new MetricStreamFilter("AWS/SQS", List.of())), false, null, null);
        assertTrue(VendedMetricsEnrichment.inScope(everything, "AWS/EC2", "CPUUtilization"));
        assertFalse(VendedMetricsEnrichment.inScope(everything, "AWS/SQS", "NumberOfMessagesSent"));
    }

    @Test
    void aMetricTheFiltersOrTheTableLeaveOutIsNotRepublished() {
        running(List.of(new MetricStreamFilter("AWS/SQS", List.of("NumberOfMessagesSent"))), List.of(), false,
                false);

        Map<SortedMap<String, String>, Double> read = sums(enrich(sent(3),
                datum("NumberOfMessagesReceived", 1, 4, 4, 4),
                MetricDatum.of("NumberOfMessagesSent", "Count", 1, List.of(), SECONDS)));

        assertEquals(List.of("NumberOfMessagesSent"), read.keySet().stream().map(labels -> labels.get("__name__"))
                .toList());
        assertEquals(List.of(3.0), List.copyOf(read.values()));
    }

    @Test
    void nothingIsWrittenWhenNoDatapointIsKept() {
        running(List.of(new MetricStreamFilter("AWS/EC2", null)), List.of(), false, false);

        enrichment.enrich(ACCOUNT, REGION, "AWS/SQS", List.of(sent(3)), QUEUE);

        verify(otlp, never()).ingestEnriched(anyString(), anyString(), anyString(), any());
    }

    @Test
    void tagsAreAddedOnlyWithTagEnrichmentWhileResourceTagsOnTelemetryRun() {
        running(List.of(), List.of(), true, false);
        assertFalse(sums(enrich(sent(3))).keySet().iterator().next().containsKey("@aws.tag.Team"));

        running(List.of(), List.of(), false, true);
        assertFalse(sums(enrich(sent(3))).keySet().iterator().next().containsKey("@aws.tag.Team"));
    }

    @Test
    void aTagWithoutAValueIsNoLabel() {
        running(List.of(), List.of(), true, true);
        Map<String, String> tags = new HashMap<>();
        tags.put("Team", "backend");
        tags.put("Unset", null);
        VendedResource instance = new VendedResource("AWS::RDS::DBInstance",
                "arn:aws:rds:us-east-1:123456789012:db:paused", tags);
        clearInvocations(otlp);

        enrichment.enrich(ACCOUNT, REGION, "AWS/RDS", List.of(rds("ACUUtilization")), instance);

        ArgumentCaptor<byte[]> request = ArgumentCaptor.forClass(byte[].class);
        verify(otlp).ingestEnriched(eq(ACCOUNT), eq(REGION), anyString(), request.capture());
        List<SortedMap<String, String>> read = new ArrayList<>();
        PromQlSeries.forEachPoint(List.of(new OtlpMetricsService.StoredRequest(request.getValue(), true)), ACCOUNT,
                REGION, (labels, millis, value, histogram) -> read.add(labels));
        assertEquals("backend", read.getFirst().get("@aws.tag.Team"));
        assertFalse(read.getFirst().keySet().stream().anyMatch(label -> label.contains("Unset")));
    }

    @Test
    void aFailedRepublicationLeavesThePublicationAlone() {
        running(List.of(), List.of(), false, false);
        doThrow(new IllegalStateException("store closed")).when(otlp)
                .ingestEnriched(eq(ACCOUNT), eq(REGION), anyString(), any());

        assertDoesNotThrow(() -> enrichment.enrich(ACCOUNT, REGION, "AWS/SQS", List.of(sent(3)), QUEUE));
    }

    private void running(List<MetricStreamFilter> include, List<MetricStreamFilter> exclude, boolean tags,
                         boolean telemetry) {
        when(enrichments.get(ACCOUNT, REGION)).thenReturn(Optional.of(new OTelEnrichment(include, exclude, tags,
                Instant.EPOCH, Instant.EPOCH)));
        when(observabilityAdmin.telemetryEnrichmentRunning(ACCOUNT, REGION)).thenReturn(telemetry);
    }

    /** The request enrichment writes for the datums, which it must write. */
    private byte[] enrich(MetricDatum... datums) {
        clearInvocations(otlp);
        enrichment.enrich(ACCOUNT, REGION, "AWS/SQS", List.of(datums), QUEUE);
        ArgumentCaptor<byte[]> request = ArgumentCaptor.forClass(byte[].class);
        verify(otlp).ingestEnriched(eq(ACCOUNT), eq(REGION), anyString(), request.capture());
        return request.getValue();
    }

    private static Map<SortedMap<String, String>, Double> sums(byte[] request) {
        Map<SortedMap<String, String>, Double> read = new LinkedHashMap<>();
        PromQlSeries.forEachPoint(List.of(new OtlpMetricsService.StoredRequest(request, true)), ACCOUNT, REGION,
                (labels, millis, value, histogram) -> {
                    assertEquals(SECONDS * 1000, millis);
                    read.put(labels, value);
                });
        return read;
    }

    private static MetricDatum rds(String name) {
        MetricDatum datum = MetricDatum.of(name, "Percent", 0, List.of(new Dimension("DBInstanceIdentifier",
                "paused")), SECONDS);
        datum.setSampleCount(1);
        return datum;
    }

    private static MetricDatum sent(double sum) {
        return datum("NumberOfMessagesSent", 1, sum, sum, sum);
    }

    private static MetricDatum datum(String name, double count, double sum, double min, double max) {
        MetricDatum datum = MetricDatum.of(name, "Count", sum, List.of(new Dimension("QueueName", "jobs")), SECONDS);
        datum.setSampleCount(count);
        datum.setSum(sum);
        datum.setMinimum(min);
        datum.setMaximum(max);
        return datum;
    }
}
