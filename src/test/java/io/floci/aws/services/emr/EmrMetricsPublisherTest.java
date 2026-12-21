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
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.emr.EmrServiceFixture.group;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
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
        when(emr.onClusterMetrics(any(), any(), any(), anyBoolean())).thenReturn(ClusterStorage.OnClusterMetrics.NONE);
    }

    private static EmrService.MetricTarget target(String id) {
        EmrCluster cluster = new EmrCluster();
        cluster.setId(id);
        cluster.setClusterArn("arn:aws:elasticmapreduce:" + REGION + ":" + ACCOUNT + ":cluster/" + id);
        cluster.setTags(Map.of("team", "data"));
        cluster.setState("WAITING");
        return new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, false, 0, false);
    }

    // A cluster of emr-7.5.0 whose ManagedScalingPolicy enables managed scaling.
    private static EmrService.MetricTarget scaled(String id) {
        EmrCluster cluster = target(id).cluster();
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setManagedScalingPolicy("{}");
        return new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, false, 0, true);
    }

    private EmrMetricsPublisher publisher() {
        return new EmrMetricsPublisher(emr, cloudWatch, type -> Optional.empty(), Runnable::run, Runnable::run, true,
                0);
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
        verify(emr).onClusterMetrics(target, start, Instant.parse("2026-12-06T15:05:00Z"), true);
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
                Instant.parse("2026-12-06T15:05:00Z"), true);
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
                Instant.parse("2026-12-06T15:10:00Z"), true);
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
        EmrService.MetricTarget target = new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, true, 1, false);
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
        verify(emr, never()).onClusterMetrics(any(), any(), any(), anyBoolean());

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
                Instant.parse("2026-12-06T15:05:00Z"), true);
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
        EmrService.MetricTarget target = new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, false, 0, false);
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        when(emr.onClusterMetrics(eq(target), any(), any(), anyBoolean()))
                .thenThrow(new IllegalStateException("no answer"));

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
        EmrService.MetricTarget target = new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false, false, 0, false);
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        List<Runnable> reads = new ArrayList<>();
        EmrMetricsPublisher publisher = new EmrMetricsPublisher(emr, cloudWatch, type -> Optional.empty(), reads::add,
                Runnable::run, true, 0);

        publisher.publish(Instant.parse("2026-12-06T15:10:01Z"));

        verify(emr, never()).onClusterMetrics(any(), any(), any(), anyBoolean());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        assertEquals(List.of("AutoTerminationIsClusterIdle", "TotalNotebookKernels"),
                written.getValue().stream().map(MetricDatum::getMetricName).toList());
        assertEquals(1, reads.size());

        reads.getFirst().run();

        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:05:00Z"),
                Instant.parse("2026-12-06T15:10:00Z"), true);
        verify(cloudWatch, times(2)).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        assertTrue(written.getValue().stream().map(MetricDatum::getMetricName).toList().contains("IsIdle"));
    }

    /**
     * A cluster managed scaling resizes has its capacity and usage metrics read from its node for each minute, and
     * published stamped with it; at the end of five minutes, its others for them, without those.
     */
    @Test
    void aClusterWithManagedScalingHasItsCapacityAndUsageMetricsEachMinute() {
        EmrService.MetricTarget target = scaled("j-SCALED");
        EmrCluster cluster = target.cluster();
        cluster.setInstanceCollectionType("INSTANCE_GROUP");
        cluster.getInstanceGroups().add(group("CORE", 2));
        cluster.setManagedScalingPolicy("{\"ComputeLimits\":{\"UnitType\":\"Instances\","
                + "\"MinimumCapacityUnits\":1,\"MaximumCapacityUnits\":4}}");
        when(emr.metricTargets(false)).thenReturn(List.of(target));
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        EmrMetricsPublisher publisher = publisher();

        publisher.publish(Instant.parse("2026-12-06T15:04:01Z"));

        Instant minute = Instant.parse("2026-12-06T15:03:00Z");
        verify(emr).onClusterMetrics(target, minute, Instant.parse("2026-12-06T15:04:00Z"), false);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        assertEquals(List.of("IsIdle", "CoreNodesRunning", "TotalNodesRequested", "TotalNodesRunning",
                "CoreNodesRequested"), written.getValue().stream().map(MetricDatum::getMetricName).toList());
        assertEquals(minute.getEpochSecond(), written.getValue().getFirst().getTimestamp());

        publisher.publish(Instant.parse("2026-12-06T15:05:01Z"));

        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:00:00Z"),
                Instant.parse("2026-12-06T15:05:00Z"), true);
        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:04:00Z"),
                Instant.parse("2026-12-06T15:05:00Z"), false);
        verify(cloudWatch, times(3)).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        List<List<MetricDatum>> later = written.getAllValues().subList(written.getAllValues().size() - 2,
                written.getAllValues().size());
        assertEquals(List.of("CoreNodesPending"), later.getFirst().stream().map(MetricDatum::getMetricName).toList());
        assertEquals(Instant.parse("2026-12-06T15:00:00Z").getEpochSecond(),
                later.getFirst().getFirst().getTimestamp());
        assertEquals("IsIdle", later.getLast().getFirst().getMetricName());
        assertEquals(Instant.parse("2026-12-06T15:04:00Z").getEpochSecond(),
                later.getLast().getFirst().getTimestamp());
    }

    /**
     * Its YARN containers' and nodes' resources over each minute come with the minute's other metrics, not with the
     * five minutes', and its nodes are sampled for the minute alone.
     */
    @Test
    void aClusterWithManagedScalingHasItsYarnContainersAndNodesOverEachMinute() {
        EmrService.MetricTarget target = scaled("j-SCALED");
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        JsonNode yarn = EmrService.SNAPSHOT_MAPPER.readTree("{\"allocatedMB\":5632,\"totalMB\":8192,"
                + "\"allocatedVirtualCores\":3,\"totalVirtualCores\":8}");
        when(emr.onClusterMetrics(eq(target), any(), any(), anyBoolean()))
                .thenReturn(new ClusterStorage.OnClusterMetrics(yarn, List.of(), List.of(), List.of(), null));
        when(emr.yarnNodes(target)).thenReturn(new EmrService.YarnNodes(4096, 4,
                new ClusterStorage.NodesInUse(2, 3072, 1.5)));

        publisher().publish(Instant.parse("2026-12-06T15:05:01Z"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch, times(2)).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        List<MetricDatum> fiveMinutes = written.getAllValues().getFirst();
        List<MetricDatum> minute = written.getAllValues().getLast();
        assertTrue(fiveMinutes.stream().noneMatch(datum -> datum.getMetricName().startsWith("Yarn")),
                fiveMinutes.toString());
        List<MetricDatum> yarnSeconds = minute.stream().filter(datum -> datum.getMetricName().startsWith("Yarn"))
                .toList();
        assertEquals(8, yarnSeconds.size());
        assertEquals(90, yarnSeconds.stream().filter(datum -> datum.getMetricName().equals("YarnNodesUsedVCPUSeconds"))
                .findFirst().orElseThrow().getValue(), 1e-9);
        verify(emr, times(1)).yarnNodes(target);
    }

    /** Where sampling its nodes fails, the minute still has its other metrics, the containers' among them. */
    @Test
    void aClusterWhoseNodesCannotBeSampledKeepsItsMinutesOtherMetrics() {
        EmrService.MetricTarget target = scaled("j-SCALED");
        when(emr.metricTargets(false)).thenReturn(List.of(target));
        JsonNode yarn = EmrService.SNAPSHOT_MAPPER.readTree("{\"allocatedMB\":1024,\"totalMB\":4096}");
        when(emr.onClusterMetrics(eq(target), any(), any(), anyBoolean()))
                .thenReturn(new ClusterStorage.OnClusterMetrics(yarn, List.of(), List.of(), List.of(), null));
        when(emr.yarnNodes(target)).thenThrow(new IllegalStateException("Docker could not tell whether it runs"));

        publisher().publish(Instant.parse("2026-12-06T15:04:01Z"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> written = ArgumentCaptor.forClass(List.class);
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), written.capture(),
                eq(REGION), any());
        List<String> names = written.getValue().stream().map(MetricDatum::getMetricName).toList();
        assertTrue(names.containsAll(List.of("IsIdle", "MemoryAvailableMB", "YarnContainersUsedMemoryGBSeconds",
                "YarnContainersTotalVCPUSeconds")), names.toString());
        assertTrue(names.stream().noneMatch(name -> name.startsWith("YarnNodes")), names.toString());
    }

    /**
     * A minute whose read would wait on the last minute's, not yet done, has none, and once that one is done the next
     * minute is read again.
     */
    @Test
    void aMinuteWhoseReadWouldWaitOnTheLastOnesHasNone() {
        EmrService.MetricTarget target = scaled("j-SLOW");
        when(emr.metricTargets(false)).thenReturn(List.of(target));
        List<Runnable> reads = new ArrayList<>();
        EmrMetricsPublisher publisher = new EmrMetricsPublisher(emr, cloudWatch, type -> Optional.empty(),
                Runnable::run, reads::add, true, 0);

        publisher.publish(Instant.parse("2026-12-06T15:02:01Z"));
        publisher.publish(Instant.parse("2026-12-06T15:03:01Z"));
        assertEquals(1, reads.size());

        reads.getFirst().run();
        publisher.publish(Instant.parse("2026-12-06T15:04:01Z"));

        assertEquals(2, reads.size());
        reads.getLast().run();
        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:01:00Z"),
                Instant.parse("2026-12-06T15:02:00Z"), false);
        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:03:00Z"),
                Instant.parse("2026-12-06T15:04:00Z"), false);
        verify(emr, times(2)).onClusterMetrics(any(), any(), any(), anyBoolean());
    }

    /**
     * The minute reads run apart from the five-minute ones, so a five-minute read still waiting, as behind a node slow
     * to answer, does not hold up the minute's; and the minute's asks for no job counters.
     */
    @Test
    void aMinuteReadDoesNotWaitOnTheFiveMinuteReads() {
        EmrService.MetricTarget target = scaled("j-SCALED");
        when(emr.metricTargets(true)).thenReturn(List.of(target));
        List<Runnable> fiveMinuteReads = new ArrayList<>();
        EmrMetricsPublisher publisher = new EmrMetricsPublisher(emr, cloudWatch, type -> Optional.empty(),
                fiveMinuteReads::add, Runnable::run, true, 0);

        publisher.publish(Instant.parse("2026-12-06T15:10:01Z"));

        assertEquals(1, fiveMinuteReads.size());
        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:09:00Z"),
                Instant.parse("2026-12-06T15:10:00Z"), false);
        verify(emr, times(1)).onClusterMetrics(any(), any(), any(), anyBoolean());
        verify(cloudWatch).putVendedMetricData(eq(ACCOUNT), eq("AWS/ElasticMapReduce"), anyList(), eq(REGION), any());
    }

    /** "If a cluster becomes unreachable, no metrics are reported until the cluster becomes available again." */
    @Test
    void aClusterWhoseNodeIsNotUpHasNoneNotEvenIsIdle() {
        EmrService.MetricTarget down = target("j-DOWN");
        EmrService.MetricTarget up = target("j-UP");
        when(emr.metricTargets(true)).thenReturn(List.of(down, up));
        when(emr.onClusterMetrics(eq(down), any(), any(), anyBoolean())).thenReturn(null);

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
        when(emr.onClusterMetrics(eq(unreachable), any(), any(), anyBoolean()))
                .thenThrow(new IllegalStateException("no answer"));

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
