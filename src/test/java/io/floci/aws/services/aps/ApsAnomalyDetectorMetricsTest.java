package io.floci.aws.services.aps;

import io.floci.aws.services.aps.ApsAnomalyDetectorService.DetectorActivity;
import io.floci.aws.services.aps.model.AnomalyDetector;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApsAnomalyDetectorMetricsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String WORKSPACE_ID = "ws-detectors";
    private static final String WORKSPACE_ARN = "arn:aws:aps:us-east-1:000000000000:workspace/" + WORKSPACE_ID;
    /** A tick a second past 00:01, which stamps the minute that ended at it. */
    private static final Instant TICK = Instant.parse("2025-01-01T00:01:01Z");
    private static final long MINUTE = Instant.parse("2025-01-01T00:00:00Z").getEpochSecond();

    private final ApsAnomalyDetectorService detectors = Mockito.mock(ApsAnomalyDetectorService.class);
    private final ApsService workspaces = Mockito.mock(ApsService.class);
    private final CloudWatchMetricsService cloudWatch = Mockito.mock(CloudWatchMetricsService.class);
    private ApsAnomalyDetectorMetrics metrics;

    @BeforeEach
    void setUp() {
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(WORKSPACE_ID);
        workspace.setArn(WORKSPACE_ARN);
        workspace.setTags(Map.of("team", "observability"));
        when(workspaces.workspaceIn(ACCOUNT, REGION, WORKSPACE_ID)).thenReturn(Optional.of(workspace));
        metrics = new ApsAnomalyDetectorMetrics(detectors, workspaces, cloudWatch, true, 0,
                ApsCloudWatchMetrics.table());
    }

    @Test
    void theVendoredTableGivesTheDetectorMetricsTheirUnitsAndDimensions() {
        ApsCloudWatchMetrics table = ApsCloudWatchMetrics.table();
        assertEquals(new ApsCloudWatchMetrics.Metric("AnomalyDetectors", "Count", List.of("Workspace")),
                table.metric(ApsAnomalyDetectorMetrics.DETECTORS));
        assertEquals(new ApsCloudWatchMetrics.Metric("AnomalyDetectorEvaluations", "Count",
                List.of("AnomalyDetectorId", "Workspace")), table.metric(ApsAnomalyDetectorMetrics.EVALUATIONS));
        assertEquals("Seconds", table.metric(ApsAnomalyDetectorMetrics.DURATION).unit());
        assertEquals(List.of("Workspace", "AnomalyDetectorId"),
                table.metric(ApsAnomalyDetectorMetrics.MISSED).dimensions());
        assertThrows(IllegalStateException.class, () -> table.metric("OutOfOrderSampleAge"));
    }

    @Test
    void aMinutesEvaluationsAreSentForTheDetectorAndItsWorkspacesDetectorsAreCounted() {
        when(detectors.collectActivity()).thenReturn(List.of(
                activity("ad-busy", new AnomalyDetectorActivity.Snapshot(3, 1, 2, 3, 4.5, 0.5, 3.0)),
                activity("ad-idle", AnomalyDetectorActivity.Snapshot.NONE)));

        metrics.publish(TICK);

        ArgumentCaptor<List<MetricDatum>> datums = datums();
        ArgumentCaptor<VendedResource> resources = ArgumentCaptor.forClass(VendedResource.class);
        verify(cloudWatch, times(2)).putVendedMetricData(eq(ACCOUNT), eq("AWS/Prometheus"), datums.capture(),
                eq(REGION), resources.capture());
        List<Dimension> detector = List.of(new Dimension("AnomalyDetectorId", "ad-busy"),
                new Dimension("Workspace", WORKSPACE_ID));
        List<MetricDatum> sent = datums.getAllValues().get(0);
        assertEquals(List.of("AnomalyDetectorEvaluations", "AnomalyDetectorEvaluationFailures",
                "AnomalyDetectorMissedEvaluations", "AnomalyDetectorLastEvaluationDuration"),
                sent.stream().map(MetricDatum::getMetricName).toList());
        assertEquals(List.of(3.0, 1.0, 2.0), sent.subList(0, 3).stream().map(MetricDatum::getValue).toList());
        assertTrue(sent.stream().allMatch(datum -> datum.getTimestamp() == MINUTE));
        assertEquals(detector, sent.get(0).getDimensions());
        assertEquals(List.of(new Dimension("Workspace", WORKSPACE_ID), new Dimension("AnomalyDetectorId", "ad-busy")),
                sent.get(2).getDimensions());
        MetricDatum duration = sent.get(3);
        assertEquals("Seconds", duration.getUnit());
        assertEquals(List.of(3.0, 4.5, 0.5, 3.0), List.of(duration.getSampleCount(), duration.getSum(),
                duration.getMinimum(), duration.getMaximum()));
        assertEquals(new VendedResource("AWS::APS::AnomalyDetector", arn("ad-busy"), Map.of("env", "test")),
                resources.getAllValues().get(0));

        MetricDatum counted = datums.getAllValues().get(1).get(0);
        assertEquals("AnomalyDetectors", counted.getMetricName());
        assertEquals("Count", counted.getUnit());
        assertEquals(2.0, counted.getValue());
        assertEquals(List.of(new Dimension("Workspace", WORKSPACE_ID)), counted.getDimensions());
        assertEquals(new VendedResource("AWS::APS::Workspace", WORKSPACE_ARN, Map.of("team", "observability")),
                resources.getAllValues().get(1));
    }

    @Test
    void aMinuteWithNothingToCountSendsNothing() {
        AnomalyDetectorActivity.Snapshot evaluated = new AnomalyDetectorActivity.Snapshot(1, 0, 0, 1, 2.0, 2.0, 2.0);
        when(detectors.collectActivity()).thenReturn(List.of(activity("ad-ok", evaluated)));

        metrics.publish(TICK);

        ArgumentCaptor<List<MetricDatum>> datums = datums();
        verify(cloudWatch, times(2)).putVendedMetricData(anyString(), anyString(), datums.capture(), anyString(),
                any());
        assertEquals(List.of("AnomalyDetectorEvaluations", "AnomalyDetectorLastEvaluationDuration"),
                datums.getAllValues().get(0).stream().map(MetricDatum::getMetricName).toList());

        Mockito.reset(cloudWatch);
        when(workspaces.workspaceIn(ACCOUNT, REGION, WORKSPACE_ID)).thenReturn(Optional.empty());
        when(detectors.collectActivity()).thenReturn(List.of(activity("ad-ok", AnomalyDetectorActivity.Snapshot.NONE)));
        metrics.publish(TICK.plusSeconds(60));
        when(detectors.collectActivity()).thenReturn(List.of());
        metrics.publish(TICK.plusSeconds(120));

        verify(cloudWatch, never()).putVendedMetricData(anyString(), anyString(), anyList(), anyString(), any());
    }

    @Test
    void aTableGivingADimensionFlociHasNoValueForIsRefused() throws IOException {
        ApsCloudWatchMetrics renamed = table("""
                {"metrics": [
                  {"metric": "AnomalyDetectors", "namespace": "AWS/Prometheus", "unit": "Count",
                   "dimensions": ["WorkspaceId"]}
                ]}""");

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> new ApsAnomalyDetectorMetrics(detectors, workspaces, cloudWatch, true, 0, renamed));

        assertEquals("aws/aps-cloudwatch-metrics.json gives the metric AnomalyDetectors the dimensions [WorkspaceId],"
                + " which Floci has no value for", refused.getMessage());
        assertThrows(IllegalStateException.class, () -> table("""
                {"metrics": [{"metric": "AnomalyDetectors", "namespace": "AWS/Prometheus", "unit": "Count",
                              "dimensions": []}]}"""));
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<MetricDatum>> datums() {
        return ArgumentCaptor.forClass(List.class);
    }

    private static DetectorActivity activity(String detectorId, AnomalyDetectorActivity.Snapshot snapshot) {
        AnomalyDetector detector = new AnomalyDetector();
        detector.setAnomalyDetectorId(detectorId);
        detector.setWorkspaceId(WORKSPACE_ID);
        detector.setArn(arn(detectorId));
        detector.setTags(Map.of("env", "test"));
        return new DetectorActivity(ACCOUNT, REGION, detector, snapshot);
    }

    private static String arn(String detectorId) {
        return "arn:aws:aps:us-east-1:000000000000:anomalydetector/" + WORKSPACE_ID + "/" + detectorId;
    }

    private static ApsCloudWatchMetrics table(String json) throws IOException {
        return ApsCloudWatchMetrics.parse(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }
}
