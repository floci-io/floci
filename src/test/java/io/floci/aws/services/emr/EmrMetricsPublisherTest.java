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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        return new EmrService.MetricTarget(ACCOUNT, REGION, cluster, false);
    }

    private EmrMetricsPublisher publisher() {
        return new EmrMetricsPublisher(emr, cloudWatch, true, 0);
    }

    /**
     * The tick after 15:05 publishes the five minutes from 15:00, stamped 15:00, and asks the node for that window; the
     * ticks of the minutes between publish nothing, and look at no cluster.
     */
    @Test
    void eachFiveMinutesArePublishedAsTheyEndStampedWithTheirStart() {
        EmrService.MetricTarget target = target("j-ONE");
        when(emr.metricTargets()).thenReturn(List.of(target));
        EmrMetricsPublisher publisher = publisher();

        for (int minute = 1; minute <= 4; minute++) {
            publisher.publish(Instant.parse("2026-12-06T15:00:01Z").plusSeconds(60L * minute));
        }
        verify(emr, never()).metricTargets();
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
        when(emr.metricTargets()).thenReturn(List.of(target));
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
        when(emr.metricTargets()).thenReturn(List.of(target));
        EmrMetricsPublisher publisher = publisher();

        publisher.publish(Instant.parse("2026-12-06T15:07:01Z"));
        verify(emr, never()).metricTargets();

        publisher.publish(Instant.parse("2026-12-06T15:10:01Z"));
        verify(emr).onClusterMetrics(target, Instant.parse("2026-12-06T15:05:00Z"),
                Instant.parse("2026-12-06T15:10:00Z"));
    }

    /** "If a cluster becomes unreachable, no metrics are reported until the cluster becomes available again." */
    @Test
    void aClusterWhoseNodeIsNotUpHasNoneNotEvenIsIdle() {
        EmrService.MetricTarget down = target("j-DOWN");
        EmrService.MetricTarget up = target("j-UP");
        when(emr.metricTargets()).thenReturn(List.of(down, up));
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
        when(emr.metricTargets()).thenReturn(List.of(unreachable, reachable));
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
