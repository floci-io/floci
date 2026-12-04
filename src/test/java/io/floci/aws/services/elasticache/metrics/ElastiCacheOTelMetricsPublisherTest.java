package io.floci.aws.services.elasticache.metrics;

import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudwatch.metrics.ResourceMetricsConfigurationService;
import io.floci.aws.services.cloudwatch.metrics.VendedOtlpMetrics;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Histogram;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration.ResourceMetricSelection;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.ElastiCacheService.EngineNode;
import io.floci.aws.services.elasticache.ElastiCacheService.RunningGroup;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation.RespError;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsTable.Row;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** When the publisher reads each node, and what it emits for a replication group. */
class ElastiCacheOTelMetricsPublisherTest {

    private static final String ACCOUNT = "135791357913";
    private static final String REGION = "eu-south-2";
    private static final String ARN = "arn:aws:elasticache:eu-south-2:135791357913:replicationgroup:carts";
    private static final Instant MINUTE = Instant.parse("2026-12-04T10:00:00.100Z");
    private static final Instant QUARTER = Instant.parse("2026-12-04T10:00:15.100Z");
    private static final String INFO = """
            uptime_in_seconds:60\r
            process_id:1\r
            role:master\r
            used_cpu_user_main_thread:0.500000\r
            connected_clients:2\r
            tracking_clients:0\r
            """;
    private static final EngineNode PRIMARY = new EngineNode("carts-0001-001", "carts-0001", "127.0.0.1", 16379,
            "carts-0001-001", "container-1");
    private static final EngineNode SECOND = new EngineNode("carts-0002-001", "carts-0002", "127.0.0.1", 16380,
            "carts-0002-001", "container-2");
    private static final NodeHost HOST = new NodeHost(3, 512L << 20, 0, 4096, 40, 8192, 60);
    private static final long MINUTE_NANOS = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli() * 1_000_000L;

    private final ElastiCacheService elastiCache = mock(ElastiCacheService.class);
    private final ElastiCacheProxyManager proxies = mock(ElastiCacheProxyManager.class);
    private final ResourceMetricsConfigurationService configurations = mock(ResourceMetricsConfigurationService.class);
    private final VendedOtlpMetrics otlp = mock(VendedOtlpMetrics.class);
    private final List<String> reads = new ArrayList<>();
    private final List<List<String>> credentialsRead = new ArrayList<>();
    private ElastiCacheOTelMetricsPublisher.NodeReader reader = (node, credentials) -> {
        reads.add(node.nodeId());
        credentialsRead.add(credentials);
        return new ValkeyNodeReader.Reading(ValkeyInfo.parse(INFO), Map.of());
    };
    private final List<String> hostReads = new ArrayList<>();
    private final Map<String, Consumer<Statistics>> statsStreams = new LinkedHashMap<>();
    private final NodeNetworkRates networkRates = new NodeNetworkRates((containerId, onSample, onEnd) -> {
        statsStreams.put(containerId, onSample);
        return () -> {
        };
    });
    private ElastiCacheOTelMetricsPublisher.HostReader hostReader = (node, processId) -> {
        hostReads.add(node.containerId() + " " + processId);
        return HOST;
    };

    @Test
    void theVendedMetricsOfEveryNodeAreEmittedOnTheMinuteAsOneRequest() {
        running("valkey", PRIMARY, SECOND);

        publisher().publish(MINUTE);

        List<OtlpResourceMetrics> emitted = emitted();
        assertEquals(List.of("carts-0001-001", "carts-0002-001"), emitted.stream()
                .map(metrics -> metrics.resource().get("aws.elasticache.node.id")).toList());
        assertEquals(Instant.parse("2026-12-04T10:00:00Z").toEpochMilli() * 1_000_000L, emitted.getFirst().scopes()
                .getFirst().metrics().getFirst().points().getFirst().timeUnixNano(), "stamped with the quarter");
        assertEquals("vended", emitted.getFirst().scopes().getFirst().attributes().get("cloudwatch.solution"));
        assertEquals(8_000_000.0, metric(emitted.getFirst(), "system.network.bandwidth.limit").points().getFirst()
                .value(), "the group's cache.t4g.micro, 0.064 Gbps");
    }

    @Test
    void noNodeIsReadBetweenMinutesWithoutAConfiguration() {
        running("valkey", PRIMARY);

        publisher().publish(QUARTER);

        assertTrue(reads.isEmpty());
        verify(otlp, never()).publish(anyString(), anyString(), any());
    }

    @Test
    void aConfigurationsMetricsAreEmittedEveryQuarterAsDetailed() {
        running("valkey", PRIMARY);
        configured(List.of(new ResourceMetricSelection(List.of("valkey.clients.tracking"))));

        publisher().publish(QUARTER);

        OtlpResourceMetrics emitted = emitted().getFirst();
        assertEquals(1, emitted.scopes().size());
        assertEquals("detailed", emitted.scopes().getFirst().attributes().get("cloudwatch.solution"));
        assertEquals(List.of("valkey.clients.tracking"), emitted.scopes().getFirst().metrics().stream()
                .map(OtlpResourceMetrics.Metric::name).toList());
    }

    @Test
    void aConfigurationWithoutSelectionsSelectsEveryMetric() {
        assertEquals(ElastiCacheOTelMetricsTable.table().rows().stream().map(Row::metric).collect(Collectors.toSet()),
                ElastiCacheOTelMetricsPublisher.selected(ElastiCacheOTelMetricsTable.table(),
                        new ResourceMetricsConfiguration(ARN, null, MINUTE, MINUTE)));
    }

    @Test
    void eachNodesHostIsReadInItsContainerOnTheMinuteForTheProcessItsServerReports() {
        running("valkey", PRIMARY, SECOND);

        publisher().publish(MINUTE);

        assertEquals(List.of("container-1 1", "container-2 1"), hostReads);
        assertTrue(emitted().stream().allMatch(metrics -> names(metrics).contains("system.network.io")));
    }

    @Test
    void aNodeWhoseHostCannotBeReadEmitsItsOtherMetrics() {
        running("valkey", PRIMARY);
        hostReader = (node, processId) -> {
            throw new IOException("cat: not found");
        };

        publisher().publish(MINUTE);

        Set<String> names = names(emitted().getFirst());
        assertTrue(names.contains("valkey.clients.connected"));
        assertFalse(names.contains("system.memory.usage"));
    }

    @Test
    void noHostIsReadOnAQuarterThatSelectsNoHostMetric() {
        running("valkey", PRIMARY);
        configured(List.of(new ResourceMetricSelection(List.of("valkey.clients.tracking"))));

        publisher().publish(QUARTER);

        assertTrue(hostReads.isEmpty());
        assertEquals(1, emitted().size());
    }

    @Test
    void noHostIsReadForSelectedMetricsThatNeedNoFile() {
        running("valkey", PRIMARY);
        configured(List.of(new ResourceMetricSelection(List.of("process.cpu.time",
                "system.network.allowance_exceeded"))));

        publisher().publish(QUARTER);

        assertTrue(hostReads.isEmpty());
        assertEquals(Set.of("process.cpu.time", "system.network.allowance_exceeded"), names(emitted().getFirst()));
    }

    @Test
    void aGroupOfAnotherEngineEmitsNothing() {
        running("redis", PRIMARY);

        publisher().publish(MINUTE);

        assertTrue(reads.isEmpty());
        assertTrue(statsStreams.isEmpty(), "nor is its network sampled");
        verify(otlp, never()).publish(anyString(), anyString(), any());
    }

    @Test
    void everyRunningNodesNetworkIsSampledFromItsContainerWhateverIsDue() {
        running("valkey", PRIMARY, SECOND);

        publisher().publish(QUARTER);

        assertEquals(Set.of("container-1", "container-2"), statsStreams.keySet());
    }

    @Test
    void aRateDataPointIsTheDistributionOfTheRatesSampledSinceThePreviousOne() {
        running("valkey", PRIMARY);
        ElastiCacheOTelMetricsPublisher publisher = publisher();
        publisher.publish(MINUTE);
        statsStreams.get("container-1").accept(sample(1, 0));
        statsStreams.get("container-1").accept(sample(2, 300));

        publisher.publish(MINUTE.plusSeconds(60));

        OtlpResourceMetrics.Point receive = metric(emittedEach(2).get(1).getFirst(), "system.network.io.rate")
                .points().getFirst();
        assertEquals(Map.of("network.io.direction", "receive", "valkey.role", "primary"), receive.attributes());
        assertEquals(MINUTE_NANOS, receive.startTimeUnixNano(), "from the previous data point, on the minute before");
        assertEquals(Histogram.of(List.of(300.0)), receive.histogram());
    }

    @Test
    void aQuarterThatSelectsNoRateMetricLeavesItsRatesToItsNextDataPoint() {
        running("valkey", PRIMARY);
        configured(List.of(new ResourceMetricSelection(List.of("valkey.clients.tracking"))));
        ElastiCacheOTelMetricsPublisher publisher = publisher();
        publisher.publish(MINUTE);
        Consumer<Statistics> stream = statsStreams.get("container-1");
        stream.accept(sample(1, 0));
        stream.accept(sample(2, 300));
        publisher.publish(QUARTER);
        stream.accept(sample(3, 500));

        publisher.publish(MINUTE.plusSeconds(60));

        List<List<OtlpResourceMetrics>> requests = emittedEach(3);
        assertFalse(names(requests.get(1).getFirst()).contains("system.network.io.rate"));
        OtlpResourceMetrics.Point receive = metric(requests.get(2).getFirst(), "system.network.io.rate")
                .points().getFirst();
        assertEquals(MINUTE_NANOS, receive.startTimeUnixNano());
        assertEquals(Histogram.of(List.of(300.0, 200.0)), receive.histogram());
    }

    @Test
    void aQuarterIsEmittedOnceHoweverOftenItsTickRuns() {
        running("valkey", PRIMARY);
        ElastiCacheOTelMetricsPublisher publisher = publisher();

        publisher.publish(MINUTE);
        publisher.publish(MINUTE.plusSeconds(5));

        verify(otlp, times(1)).publish(eq(ACCOUNT), eq(REGION), any());
    }

    @Test
    void aNodeThatCannotBeReadMissesTheTickAndTheOthersStillEmit() {
        running("valkey", PRIMARY, SECOND);
        ElastiCacheOTelMetricsPublisher.NodeReader working = reader;
        reader = (node, credentials) -> {
            if (node == PRIMARY) {
                throw new IOException("Connection refused");
            }
            return working.read(node, credentials);
        };

        publisher().publish(MINUTE);

        assertEquals(List.of("carts-0002-001"), emitted().stream()
                .map(metrics -> metrics.resource().get("aws.elasticache.node.id")).toList());
    }

    @Test
    void aNodeIsReadAsItsBackendsAdministratorOnceItsProxyTurnedTheDefaultUserOff() {
        running("valkey", PRIMARY);
        when(proxies.backendAdministrator(PRIMARY.proxyKey())).thenReturn(List.of("floci-admin", "secret"));

        publisher().publish(MINUTE);

        assertEquals(List.of(List.of("floci-admin", "secret")), credentialsRead);
    }

    @Test
    void aRefusalForWantOfCredentialsTheProxyHasJustSetIsRetriedWithThem() {
        running("valkey", PRIMARY);
        when(proxies.backendAdministrator(PRIMARY.proxyKey())).thenReturn(List.of(),
                List.of("floci-admin", "secret"));
        ElastiCacheOTelMetricsPublisher.NodeReader working = reader;
        reader = (node, credentials) -> {
            if (credentials.isEmpty()) {
                credentialsRead.add(credentials);
                throw new RespError("NOAUTH Authentication required.");
            }
            return working.read(node, credentials);
        };

        publisher().publish(MINUTE);

        assertEquals(List.of(List.of(), List.of("floci-admin", "secret")), credentialsRead);
        assertEquals(1, emitted().size());
    }

    private ElastiCacheOTelMetricsPublisher publisher() {
        return new ElastiCacheOTelMetricsPublisher(elastiCache, proxies, configurations, otlp, true,
                (node, credentials) -> reader.read(node, credentials),
                (node, processId) -> hostReader.read(node, processId), networkRates, Clock.systemUTC(),
                mock(ScheduledExecutorService.class));
    }

    private void running(String engine, EngineNode... nodes) {
        ReplicationGroup group = new ReplicationGroup();
        group.setReplicationGroupId("carts");
        group.setArn(ARN);
        group.setRegion(REGION);
        group.setEngine(engine);
        group.setEngineVersion("8.1");
        group.setCacheNodeType("cache.t4g.micro");
        when(elastiCache.runningGroups()).thenReturn(List.of(new RunningGroup(ACCOUNT, group, List.of(nodes))));
        when(configurations.find(ACCOUNT, REGION, ARN)).thenReturn(Optional.empty());
        when(proxies.backendAdministrator(anyString())).thenReturn(List.of());
    }

    private void configured(List<ResourceMetricSelection> selections) {
        when(configurations.find(ACCOUNT, REGION, ARN)).thenReturn(Optional.of(
                new ResourceMetricsConfiguration(ARN, selections, MINUTE, MINUTE)));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> names(OtlpResourceMetrics metrics) {
        return metrics.scopes().stream().flatMap(scope -> scope.metrics().stream())
                .map(OtlpResourceMetrics.Metric::name).collect(Collectors.toSet());
    }

    private static OtlpResourceMetrics.Metric metric(OtlpResourceMetrics metrics, String name) {
        return metrics.scopes().stream().flatMap(scope -> scope.metrics().stream())
                .filter(metric -> metric.name().equals(name)).findFirst().orElseThrow();
    }

    private static Statistics sample(long second, long receivedBytes) {
        return JacksonConfig.jsonMapperBuilder().build().readValue("""
                {"read": "%s", "networks": {"eth0": {"rx_bytes": %d, "tx_bytes": 0, "rx_packets": 0,
                 "tx_packets": 0}}}""".formatted(Instant.parse("2026-12-04T10:00:00Z").plusSeconds(second),
                receivedBytes), Statistics.class);
    }

    @SuppressWarnings("unchecked")
    private List<List<OtlpResourceMetrics>> emittedEach(int requests) {
        ArgumentCaptor<List<OtlpResourceMetrics>> request = ArgumentCaptor.forClass(List.class);
        verify(otlp, times(requests)).publish(eq(ACCOUNT), eq(REGION), request.capture());
        return request.getAllValues();
    }

    private List<OtlpResourceMetrics> emitted() {
        ArgumentCaptor<List<OtlpResourceMetrics>> request = ArgumentCaptor.forClass(List.class);
        verify(otlp).publish(eq(ACCOUNT), eq(REGION), request.capture());
        return request.getValue();
    }
}
