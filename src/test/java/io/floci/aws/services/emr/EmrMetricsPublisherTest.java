package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.emr.model.EmrCluster;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmrMetricsPublisherTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "eu-west-1";

    private EmrService emr;
    private CloudWatchMetricsService cloudWatch;

    @BeforeEach
    void setUp() {
        emr = mock(EmrService.class);
        cloudWatch = mock(CloudWatchMetricsService.class);
        when(emr.onClusterMetrics(any(), any(), any())).thenReturn(ClusterStorage.OnClusterMetrics.NONE);
    }

    private static EmrService.MetricTarget target(String id) {
        EmrCluster cluster = new EmrCluster();
        cluster.setId(id);
        cluster.setClusterArn("arn:aws:elasticmapreduce:" + REGION + ":" + ACCOUNT + ":cluster/" + id);
        cluster.setTags(Map.of("team", "data"));
        cluster.setState("WAITING");
        return new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, false, 0);
    }

    private EmrMetricsPublisher publisher() {
        return new EmrMetricsPublisher(emr, cloudWatch, type -> Optional.empty(), Runnable::run, true, 0);
    }

    /**
     * The tick after 15:05 publishes the five minutes from 15:00, stamped 15:00, and asks the node for that window; the
     * ticks of the minutes between publish nothing, and look at no cluster.
     */
    @Test
    void eachFiveMinutesArePublishedAsTheyEndStampedWithTheirStart() {
        EmrService.MetricTarget target = target("j-ONE");
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        EmrMetricsPublisher publisher = publisher();

        for (int minute = 1; minute <= 4; minute++) {
            publisher.publish(Instant.parse("2026-12-06T15:00:01Z").plusSeconds(60L * minute));
        }
        verify(emr, never()).metricTargets(true);
        verify(cloudWatch, never()).putVendedMetricData(anyString(), anyString(), anyList(), anyString(), any());

        publisher.publish(Instant.parse("2026-12-06T15:05:01Z"));

        Instant start = Instant.parse("2026-12-06T15:00:00Z");
        verify(emr).onClusterMetrics(target, start, Instant.parse("2026-12-06T15:05:00Z"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<VendedResource> resource = ArgumentCaptor.forClass(VendedResource.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), resource.capture());
        assertEquals("IsIdle", written.getValue().getFirst().getMetricName());
        assertEquals(1, written.getValue().getFirst().getValue());
        assertEquals(start.getEpochSecond(), written.getValue().getFirst().getTimestamp());
        assertEquals(new VendedResource("AWS::EMR::Cluster", target.cluster().getClusterArn(), Map.of("team", "data")),
                resource.getValue());
    }

    /**
     * A tick that comes over half a minute late, read as the next minute's, still publishes the five minutes that ended
     * before it, and the next tick does not publish them again.
     */
    @Test
    void aLateTickStillPublishesTheFiveMinutesThatEndedOnce() {
        EmrService.MetricTarget target = target("j-LATE");
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        EmrMetricsPublisher publisher = publisher();
        publisher.publish(Instant.parse("2026-12-06T15:04:01Z"));

        publisher.publish(Instant.parse("2026-12-06T15:05:31Z"));
        publisher.publish(Instant.parse("2026-12-06T15:06:31Z"));

        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:00:00Z"),
                Instant.parse("2026-12-06T15:05:00Z"));
        verify(cloudWatch).putVendedMetricData(anyString(), anyString(), anyList(), anyString(), any());
    }

    /**
     * The first tick publishes only five minutes that ended in its minute: those that ended before Floci started may
     * have been published before it restarted. The next five minutes are.
     */
    @Test
    void theFirstTickDoesNotPublishFiveMinutesThatEndedBeforeIt() {
        EmrService.MetricTarget target = target("j-RESTART");
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        EmrMetricsPublisher publisher = publisher();

        publisher.publish(Instant.parse("2026-12-06T15:07:01Z"));
        verify(emr, never()).metricTargets(true);

        publisher.publish(Instant.parse("2026-12-06T15:10:01Z"));
        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:05:00Z"),
                Instant.parse("2026-12-06T15:10:00Z"));
    }

    /**
     * A cluster with auto-termination has its one-minute metrics at the end of each minute, stamped with it, from the
     * clusters that have them, and at the end of five minutes those too, from every cluster.
     */
    @Test
    void aClusterWithAutoTerminationHasItsOneMinuteMetricsEachMinute() {
        EmrCluster cluster = target("j-AUTO").cluster();
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setAutoTerminationPolicy("{}");
        EmrService.MetricTarget target = new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, true, 1);
        when(emr.metricTargets(false)).thenReturn(List.of(target));
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        EmrMetricsPublisher publisher = publisher();

        publisher.publish(Instant.parse("2026-12-06T15:04:01Z"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> minute = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), minute.capture(),
                eq(REGION), any());
        assertEquals(List.of("AutoTerminationIsClusterIdle", "TotalNotebookKernels"),
                minute.getValue().stream().map(MetricDatum::getMetricName).toList());
        assertEquals(0, minute.getValue().getFirst().getValue());
        assertEquals(Instant.parse("2026-12-06T15:03:00Z").getEpochSecond(),
                minute.getValue().getFirst().getTimestamp());
        verify(emr, never()).onClusterMetrics(any(), any(), any());

        publisher.publish(Instant.parse("2026-12-06T15:05:01Z"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> both = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch, times(3)).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), both.capture(),
                eq(REGION), any());
        List<String> names = both.getAllValues().subList(1, 3).stream().flatMap(List::stream)
                .map(MetricDatum::getMetricName).toList();
        assertTrue(names.containsAll(List.of("AutoTerminationIsClusterIdle", "IsIdle", "TotalNodesRequested")),
                names.toString());
        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:00:00Z"),
                Instant.parse("2026-12-06T15:05:00Z"));
    }

    /**
     * A cluster with auto-termination whose node does not answer at the end of five minutes has no metrics for them,
     * but still its one-minute ones, which auto-termination's own look gave.
     */
    @Test
    void aClusterWhoseNodeDoesNotAnswerKeepsItsOneMinuteMetrics() {
        EmrCluster cluster = target("j-AUTO").cluster();
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setAutoTerminationPolicy("{}");
        EmrService.MetricTarget target = new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, false, 0);
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        when(emr.onClusterMetrics(eq(target), any(), any())).thenThrow(new IllegalStateException("no answer"));

        publisher().publish(Instant.parse("2026-12-06T15:10:01Z"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        assertEquals(List.of("AutoTerminationIsClusterIdle", "TotalNotebookKernels"),
                written.getValue().stream().map(MetricDatum::getMetricName).toList());
        assertEquals(1, written.getValue().getFirst().getValue());
    }

    /**
     * The minute's tick publishes the one-minute metrics without waiting for the five-minute read of the node, whose
     * metrics are published once it answers.
     */
    @Test
    void theMinutesTickDoesNotWaitForTheFiveMinuteReadOfTheNode() {
        EmrCluster cluster = target("j-AUTO").cluster();
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setAutoTerminationPolicy("{}");
        EmrService.MetricTarget target = new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, false, 0);
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        List<Runnable> reads = new ArrayList<>();
        EmrMetricsPublisher publisher = new EmrMetricsPublisher(emr, cloudWatch, type -> Optional.empty(), reads::add,
                true, 0);

        publisher.publish(Instant.parse("2026-12-06T15:10:01Z"));

        verify(emr, never()).onClusterMetrics(any(), any(), any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        assertEquals(List.of("AutoTerminationIsClusterIdle", "TotalNotebookKernels"),
                written.getValue().stream().map(MetricDatum::getMetricName).toList());
        assertEquals(1, reads.size());

        reads.getFirst().run();

        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:05:00Z"),
                Instant.parse("2026-12-06T15:10:00Z"));
        verify(cloudWatch, times(2)).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        assertTrue(written.getValue().stream().map(MetricDatum::getMetricName).toList().contains("IsIdle"));
    }

    /** "If a cluster becomes unreachable, no metrics are reported until the cluster becomes available again." */
    @Test
    void aClusterWhoseNodeIsNotUpHasNoneNotEvenIsIdle() {
        EmrService.MetricTarget down = target("j-DOWN");
        EmrService.MetricTarget up = target("j-UP");
        when(emr.metricTargets(true)).thenReturn(List.of(down, up));
        when(emr.onClusterMetrics(eq(down), any(), any())).thenReturn(null);

        publisher().publish(Instant.parse("2026-12-06T15:10:01Z"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        assertEquals("j-UP", written.getValue().getFirst().getDimensions().getFirst().value());
    }

    /** "If a cluster becomes unreachable, no metrics are reported until the cluster becomes available again." */
    @Test
    void aClusterWhoseNodeDoesNotAnswerHasNoneAndTheOthersAreStillPublished() {
        EmrService.MetricTarget unreachable = target("j-GONE");
        EmrService.MetricTarget reachable = target("j-HERE");
        when(emr.metricTargets(true)).thenReturn(List.of(unreachable, reachable));
        when(emr.onClusterMetrics(eq(unreachable), any(), any())).thenThrow(new IllegalStateException("no answer"));

        publisher().publish(Instant.parse("2026-12-06T15:10:01Z"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        assertEquals("j-HERE", written.getValue().getFirst().getDimensions().getFirst().value());
    }

    @Test
    void itPublishesOnlyWithEmrItsMetricsAndCloudWatchMetricsEnabled() {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().emr().enabled()).thenReturn(true);
        when(config.services().emr().cloudwatchMetricsEnabled()).thenReturn(true);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(true);
        assertTrue(EmrMetricsPublisher.isEnabled(config));

        when(config.services().emr().cloudwatchMetricsEnabled()).thenReturn(false);
        assertFalse(EmrMetricsPublisher.isEnabled(config));
        when(config.services().emr().cloudwatchMetricsEnabled()).thenReturn(true);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(false);
        assertFalse(EmrMetricsPublisher.isEnabled(config));
    }
}
