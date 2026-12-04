package io.floci.aws.services.elasticache.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Histogram;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Instrument;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Metric;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Point;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Scope;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetrics.CommandClass;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetrics.Node;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsTable.Table;
import io.floci.aws.services.elasticache.metrics.NodeNetworkRates.Rates;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The metrics a Valkey node emits from its INFO, as the ElastiCache metrics reference gives them. */
class ElastiCacheOTelMetricsTest {

    private static final Table TABLE = ElastiCacheOTelMetricsTable.table();
    private static final String ARN = "arn:aws:elasticache:ap-south-2:246824682468:replicationgroup:orders";
    private static final Node NODE = new Node("246824682468", "ap-south-2", ARN, "orders", "orders-0001",
            "orders-001", "valkey", "8.1", "cache.r7g.large");
    private static final long NANOS = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli() * 1_000_000L;
    private static final long STARTED = NANOS - 3_600L * 1_000_000_000L;
    /** INFO everything of a primary, its fields as Valkey's INFO reference gives them. */
    private static final String PRIMARY = """
            # Server\r
            valkey_version:8.1.4\r
            uptime_in_seconds:3600\r
            io_threads_active:0\r
            \r
            # Clients\r
            connected_clients:4\r
            maxclients:10000\r
            tracking_clients:1\r
            \r
            # Memory\r
            used_memory:1048576\r
            mem_fragmentation_ratio:2.50\r
            \r
            # Stats\r
            total_commands_processed:120\r
            eventloop_duration_sum:2500000\r
            total_active_defrag_time:1500\r
            io_threaded_reads_processed:0\r
            acl_access_denied_auth:2\r
            acl_access_denied_cmd:0\r
            acl_access_denied_key:1\r
            acl_access_denied_channel:0\r
            \r
            # Replication\r
            role:master\r
            connected_slaves:0\r
            master_repl_offset:4096\r
            \r
            # Commandstats\r
            cmdstat_set:calls=7,usec=35,usec_per_call=5.00,rejected_calls=0,failed_calls=1\r
            cmdstat_get:calls=11,usec=22,usec_per_call=2.00,rejected_calls=2,failed_calls=0\r
            cmdstat_object|encoding:calls=1,usec=3,usec_per_call=3.00,rejected_calls=0,failed_calls=0\r
            cmdstat_ping:calls=5,usec=1,usec_per_call=0.20,rejected_calls=0,failed_calls=0\r
            \r
            # Errorstats\r
            errorstat_ERR:count=3\r
            errorstat_WRONGTYPE:count=1\r
            """;
    /** The primary, with its main thread's CPU time as Valkey's INFO gives it, in seconds. */
    private static final String PRIMARY_WITH_CPU = PRIMARY + """
            \r
            # CPU\r
            used_cpu_sys_main_thread:1.250000\r
            used_cpu_user_main_thread:2.500000\r
            """;
    /** A host as its kernel reports it: 3 major faults, 512 MiB available, 1 MiB of swap in use, and its traffic. */
    private static final NodeHost HOST = new NodeHost(3, 512L << 20, 1L << 20, 4096, 40, 8192, 60);
    private static final Map<String, CommandClass> COMMANDS = Map.of(
            "set", new CommandClass("write", "string"),
            "get", new CommandClass("read", "string"),
            "object|encoding", new CommandClass("read", "generic"),
            "ping", new CommandClass(null, "connection"));

    @Test
    void theVendedMetricsAreEmittedOnTheMinuteUnderTheVendedTier() {
        OtlpResourceMetrics metrics = emit(PRIMARY, Set.of(), true);

        assertEquals(List.of("vended"), metrics.scopes().stream()
                .map(scope -> scope.attributes().get("cloudwatch.solution")).toList());
        Scope scope = metrics.scopes().getFirst();
        assertEquals("cloudwatch.aws/elasticache", scope.name());
        assertEquals("1.0.0", scope.version());
        assertEquals(new Metric("valkey.clients.connected", "{client}", Instrument.UP_DOWN_COUNTER,
                List.of(new Point(Map.of("valkey.role", "primary"), STARTED, NANOS, 4))), metric(metrics,
                "valkey.clients.connected"));
        assertEquals(Instrument.COUNTER, metric(metrics, "valkey.commands.processed").instrument());
        assertEquals(Instrument.GAUGE, metric(metrics, "valkey.memory.fragmentation_ratio").instrument());
        assertNull(metric(metrics, "valkey.clients.tracking"), "detailed only");
    }

    @Test
    void theResourceNamesTheAccountRegionGroupShardNodeAndEngine() {
        assertEquals(Map.of("cloud.provider", "aws",
                "cloud.region", "ap-south-2",
                "cloud.account.id", "246824682468",
                "cloud.resource_id", ARN,
                "aws.elasticache.replication_group.id", "orders",
                "aws.elasticache.shard.id", "orders-0001",
                "aws.elasticache.node.id", "orders-001",
                "aws.elasticache.engine.name", "valkey",
                "aws.elasticache.engine.version", "8.1"), emit(PRIMARY, Set.of(), true).resource());
    }

    @Test
    void nothingIsDueBetweenMinutesWithoutASelection() {
        assertNull(emit(PRIMARY, Set.of(), false));
    }

    @Test
    void aSelectedMetricIsEmittedEveryQuarterAsDetailedAndOnlyOnceOnTheMinute() {
        Set<String> selected = Set.of("valkey.clients.tracking", "valkey.clients.connected");

        OtlpResourceMetrics quarter = emit(PRIMARY, selected, false);
        assertEquals(1, quarter.scopes().size());
        assertEquals("detailed", quarter.scopes().getFirst().attributes().get("cloudwatch.solution"));
        assertEquals(Set.of("valkey.clients.tracking", "valkey.clients.connected"), names(quarter.scopes().getFirst()));

        OtlpResourceMetrics minute = emit(PRIMARY, selected, true);
        Map<String, Set<String>> byTier = minute.scopes().stream().collect(Collectors.toMap(
                scope -> scope.attributes().get("cloudwatch.solution"), ElastiCacheOTelMetricsTest::names));
        assertEquals(Set.of("valkey.clients.tracking", "valkey.clients.connected"), byTier.get("detailed"));
        assertFalse(byTier.get("vended").contains("valkey.clients.connected"), "a selected vended metric is detailed");
        assertTrue(byTier.get("vended").contains("valkey.memory.used"));
    }

    @Test
    void aSelectionOfAMetricNoTableListsEmitsNothing() {
        assertNull(emit(PRIMARY, Set.of("valkey.clients.unheard_of", "CPUUtilization"), false));
    }

    @Test
    void eachCommandIsCountedWithItsUppercaseNameTypeAndCategory() {
        Metric calls = metric(emit(PRIMARY, Set.of("valkey.command.calls"), false), "valkey.command.calls");

        assertEquals(Map.of(
                Map.of("valkey.command", "SET", "valkey.command.type", "write", "valkey.command.category", "string",
                        "valkey.role", "primary"), 7.0,
                Map.of("valkey.command", "GET", "valkey.command.type", "read", "valkey.command.category", "string",
                        "valkey.role", "primary"), 11.0,
                Map.of("valkey.command", "OBJECT ENCODING", "valkey.command.type", "read",
                        "valkey.command.category", "generic", "valkey.role", "primary"), 1.0,
                Map.of("valkey.command", "PING", "valkey.command.category", "connection", "valkey.role", "primary"),
                5.0), values(calls));
    }

    @Test
    void aCommandsDurationIsItsMicrosecondsInSeconds() {
        Metric duration = metric(emit(PRIMARY, Set.of(), true), "valkey.command.duration");

        assertEquals(35e-6, values(duration).get(Map.of("valkey.command", "SET", "valkey.command.type", "write",
                "valkey.command.category", "string", "valkey.role", "primary")), 1e-12);
        assertEquals("s", duration.unit());
    }

    @Test
    void aCategoryThePageDoesNotListIsLeftOut() {
        Metric calls = metric(TABLE, PRIMARY, Map.of("get", new CommandClass("read", "module")),
                Set.of("valkey.command.calls"));

        assertEquals(Map.of("valkey.command", "GET", "valkey.command.type", "read", "valkey.role", "primary"),
                calls.points().stream().filter(point -> "GET".equals(point.attributes().get("valkey.command")))
                        .findFirst().orElseThrow().attributes());
    }

    @Test
    void aTimeInMicrosecondsOrMillisecondsIsEmittedInSeconds() {
        OtlpResourceMetrics metrics = emit(PRIMARY, Set.of("valkey.eventloop.duration", "valkey.defrag.duration"),
                false);

        assertEquals(2.5, metric(metrics, "valkey.eventloop.duration").points().getFirst().value(), 1e-12);
        assertEquals(1.5, metric(metrics, "valkey.defrag.duration").points().getFirst().value(), 1e-12);
    }

    @Test
    void eachAclDenialReasonAndErrorPrefixIsItsOwnSeries() {
        OtlpResourceMetrics metrics = emit(PRIMARY, Set.of(), true);

        assertEquals(Map.of(Map.of("valkey.acl.denied.reason", "auth", "valkey.role", "primary"), 2.0,
                Map.of("valkey.acl.denied.reason", "cmd", "valkey.role", "primary"), 0.0,
                Map.of("valkey.acl.denied.reason", "key", "valkey.role", "primary"), 1.0,
                Map.of("valkey.acl.denied.reason", "channel", "valkey.role", "primary"), 0.0),
                values(metric(metrics, "valkey.acl.denied")));
        assertEquals(Map.of(Map.of("valkey.error.type", "ERR", "valkey.role", "primary"), 3.0,
                Map.of("valkey.error.type", "WRONGTYPE", "valkey.role", "primary"), 1.0),
                values(metric(metrics, "valkey.errors")));
    }

    @Test
    void aPrimaryIsPrimaryAndHasNoLinkToAPrimary() {
        OtlpResourceMetrics metrics = emit(PRIMARY, Set.of(), true);

        assertEquals(1.0, metric(metrics, "valkey.replication.is_primary").points().getFirst().value());
        assertNull(metric(metrics, "valkey.replication.link_healthy"), "Emitted on replicas.");
    }

    @Test
    void aReplicaReportsItsRoleAndWhetherItsLinkIsUp() {
        String replica = PRIMARY.replace("role:master", "role:slave\r\nmaster_link_status:up");

        OtlpResourceMetrics metrics = emit(replica, Set.of(), true);

        assertEquals(new Point(Map.of("valkey.role", "replica"), STARTED, NANOS, 0),
                metric(metrics, "valkey.replication.is_primary").points().getFirst());
        assertEquals(1.0, metric(metrics, "valkey.replication.link_healthy").points().getFirst().value());
        assertEquals(0.0, metric(emit(replica.replace("master_link_status:up", "master_link_status:down"), Set.of(),
                true), "valkey.replication.link_healthy").points().getFirst().value());
    }

    @Test
    void theThreadedIoMetricsNeedActiveIoThreads() {
        Set<String> threaded = Set.of("valkey.io.threaded.reads_processed");

        assertNull(emit(PRIMARY, threaded, false));
        assertEquals(0.0, metric(emit(PRIMARY.replace("io_threads_active:0", "io_threads_active:1"), threaded, false),
                "valkey.io.threaded.reads_processed").points().getFirst().value());
    }

    @Test
    void trafficIsNeverThrottledAndNoDurabilityConfigurationIsKept() {
        OtlpResourceMetrics metrics = emit(PRIMARY, Set.of(), true);

        assertEquals(new Point(Map.of("valkey.role", "primary"), STARTED, NANOS, 0),
                metric(metrics, "valkey.throttling.active").points().getFirst());
        assertNull(metric(metrics, "valkey.durability.lag"));
        assertNull(metric(metrics, "valkey.durability.buffer_exceeded_errors"));
    }

    @Test
    void aFieldTheServerDoesNotReportIsLeftOut() {
        assertNull(metric(emit(PRIMARY, Set.of(), true), "valkey.keys.expired_fields"));
    }

    @Test
    void anAttributeValueTheTableFixesIsOnEveryPoint() throws IOException {
        Table table = ElastiCacheOTelMetricsTable.parse(new ByteArrayInputStream("""
                {"scope": {"name": "cloudwatch.aws/elasticache", "version": "1.0.0"},
                 "metrics": [{"metric": "valkey.clients.connected", "tier": "Vended", "type": "UpDownCounter",
                              "unit": "{client}", "infoField": "connected_clients",
                              "attributes": [{"name": "valkey.clients.state", "value": "connected"}]}]}"""
                .getBytes(StandardCharsets.UTF_8)));

        Metric connected = metric(table, PRIMARY, COMMANDS, Set.of("valkey.clients.connected"));

        assertEquals(Map.of(Map.of("valkey.clients.state", "connected", "valkey.role", "primary"), 4.0),
                values(connected));
    }

    @Test
    void theHostMetricsAreTheKernelsAndTheMainThreadsCpuTime() {
        OtlpResourceMetrics metrics = emit(PRIMARY_WITH_CPU, HOST, Set.of(), true);

        assertEquals(new Metric("process.cpu.time", "s", Instrument.COUNTER, List.of(
                new Point(Map.of("cpu.mode", "user", "thread.type", "main", "valkey.role", "primary"), STARTED, NANOS,
                        2.5),
                new Point(Map.of("cpu.mode", "system", "thread.type", "main", "valkey.role", "primary"), STARTED,
                        NANOS, 1.25))), metric(metrics, "process.cpu.time"));
        assertEquals(Map.of(Map.of("system.paging.fault.type", "major", "valkey.role", "primary"), 3.0),
                values(metric(metrics, "process.paging.faults")));
        assertEquals(Map.of(Map.of("system.memory.state", "free", "valkey.role", "primary"), 536_870_912.0),
                values(metric(metrics, "system.memory.usage")));
        assertEquals(Instrument.UP_DOWN_COUNTER, metric(metrics, "system.memory.usage").instrument());
        assertEquals(Map.of(Map.of("system.paging.state", "used", "valkey.role", "primary"), 1_048_576.0),
                values(metric(metrics, "system.paging.usage")));
        assertEquals(Map.of(direction("receive"), 4096.0, direction("transmit"), 8192.0),
                values(metric(metrics, "system.network.io")));
        assertEquals(Map.of(direction("receive"), 40.0, direction("transmit"), 60.0),
                values(metric(metrics, "system.network.packet.count")));
        assertEquals(Map.of(reason("bandwidth_in"), 0.0, reason("bandwidth_out"), 0.0, reason("pps"), 0.0,
                reason("conntrack"), 0.0), values(metric(metrics, "system.network.allowance_exceeded")));
        assertNull(metric(metrics, "system.network.io.rate"));
        assertNull(metric(metrics, "system.network.packet.rate"));
        assertEquals(new Metric("system.network.bandwidth.limit", "By/s", Instrument.GAUGE, List.of(
                new Point(Map.of("valkey.role", "primary"), STARTED, NANOS, 117_125_000))),
                metric(metrics, "system.network.bandwidth.limit"), "cache.r7g.large's 0.937 Gbps");
    }

    @Test
    void aNodeTypeTheNodeTypesPageDoesNotListHasNoBandwidthLimit() {
        Node unlisted = new Node("246824682468", "ap-south-2", ARN, "orders", "orders-0001", "orders-001", "valkey",
                "8.1", "cache.x99.huge");

        OtlpResourceMetrics metrics = ElastiCacheOTelMetrics.metrics(TABLE, unlisted, ValkeyInfo.parse(PRIMARY),
                COMMANDS, null, Map.of(), Set.of(), true, NANOS);

        assertNull(metric(metrics, "system.network.bandwidth.limit"));
    }

    @Test
    void theNetworkRatesAreTheDistributionOfThoseSampledOverTheirOwnInterval() {
        long intervalStart = NANOS - 60_000_000_000L;
        OtlpResourceMetrics metrics = emit(PRIMARY, null, Map.of("system.network.io.rate",
                new Rates(intervalStart, List.of(100.0, 300.0), List.of(50.0))), Set.of(), true);

        assertEquals(new Metric("system.network.io.rate", "By/s", Instrument.EXPONENTIAL_HISTOGRAM, List.of(
                new Point(direction("receive"), intervalStart, NANOS, 0, Histogram.of(List.of(100.0, 300.0))),
                new Point(direction("transmit"), intervalStart, NANOS, 0, Histogram.of(List.of(50.0))))),
                metric(metrics, "system.network.io.rate"));
        assertNull(metric(metrics, "system.network.packet.rate"), "no rates were drained for it");
    }

    @Test
    void aDirectionWithNoRateSampledHasNoDataPoint() {
        OtlpResourceMetrics metrics = emit(PRIMARY, null, Map.of("system.network.packet.rate",
                new Rates(STARTED, List.of(), List.of(7.0))), Set.of("system.network.packet.rate"), false);

        Metric rate = metric(metrics, "system.network.packet.rate");
        assertEquals(1, rate.points().size());
        assertEquals(direction("transmit"), rate.points().getFirst().attributes());
        assertEquals(1, rate.points().getFirst().histogram().count());
    }

    @Test
    void theRateMetricsDueAreThoseSelectedOrVendedOnTheMinute() {
        Set<String> rates = Set.of("system.network.io.rate", "system.network.packet.rate");

        assertEquals(rates, ElastiCacheOTelMetrics.due(TABLE, rates, Set.of(), true));
        assertEquals(Set.of("system.network.packet.rate"),
                ElastiCacheOTelMetrics.due(TABLE, rates, Set.of("system.network.packet.rate"), false));
        assertEquals(Set.of(), ElastiCacheOTelMetrics.due(TABLE, rates, Set.of("valkey.memory.used"), false));
    }

    @Test
    void aHostThatCouldNotBeReadLeavesOutWhatItWouldReport() {
        OtlpResourceMetrics metrics = emit(PRIMARY_WITH_CPU, null, Set.of(), true);

        assertEquals(2, metric(metrics, "process.cpu.time").points().size());
        assertEquals(4, metric(metrics, "system.network.allowance_exceeded").points().size());
        for (String name : List.of("process.paging.faults", "system.memory.usage", "system.paging.usage",
                "system.network.io", "system.network.packet.count")) {
            assertNull(metric(metrics, name), name);
        }
    }

    @Test
    void theHostsFilesAreDueOnTheMinuteOrWhenAMetricReadFromThemIsSelected() {
        assertTrue(ElastiCacheOTelMetrics.hostFilesDue(TABLE, Set.of(), true));
        assertFalse(ElastiCacheOTelMetrics.hostFilesDue(TABLE, Set.of(), false));
        assertFalse(ElastiCacheOTelMetrics.hostFilesDue(TABLE, Set.of("valkey.clients.connected"), false));
        assertFalse(ElastiCacheOTelMetrics.hostFilesDue(TABLE, Set.of("process.cpu.time"), false), "read from INFO");
        assertFalse(ElastiCacheOTelMetrics.hostFilesDue(TABLE, Set.of("system.network.allowance_exceeded"), false),
                "always 0");
        assertTrue(ElastiCacheOTelMetrics.hostFilesDue(TABLE, Set.of("system.network.io"), false));
        assertEquals(Set.of("system.network.io"), names(emit(PRIMARY_WITH_CPU, HOST, Set.of("system.network.io"),
                false).scopes().getFirst()));
    }

    private static Map<String, String> direction(String direction) {
        return Map.of("network.io.direction", direction, "valkey.role", "primary");
    }

    private static Map<String, String> reason(String reason) {
        return Map.of("network.allowance_exceeded.reason", reason, "valkey.role", "primary");
    }

    private static OtlpResourceMetrics emit(String info, Set<String> selected, boolean vendedDue) {
        return emit(info, null, selected, vendedDue);
    }

    private static OtlpResourceMetrics emit(String info, NodeHost host, Set<String> selected, boolean vendedDue) {
        return emit(info, host, Map.of(), selected, vendedDue);
    }

    private static OtlpResourceMetrics emit(String info, NodeHost host, Map<String, Rates> rates,
                                            Set<String> selected, boolean vendedDue) {
        return ElastiCacheOTelMetrics.metrics(TABLE, NODE, ValkeyInfo.parse(info), COMMANDS, host, rates, selected,
                vendedDue, NANOS);
    }

    private static Metric metric(Table table, String info, Map<String, CommandClass> commands, Set<String> selected) {
        return metric(ElastiCacheOTelMetrics.metrics(table, NODE, ValkeyInfo.parse(info), commands, null, Map.of(),
                selected, false, NANOS), selected.iterator().next());
    }

    private static Metric metric(OtlpResourceMetrics metrics, String name) {
        return metrics.scopes().stream().flatMap(scope -> scope.metrics().stream())
                .filter(metric -> metric.name().equals(name)).findFirst().orElse(null);
    }

    private static Set<String> names(Scope scope) {
        return scope.metrics().stream().map(Metric::name).collect(Collectors.toSet());
    }

    private static Map<Map<String, String>, Double> values(Metric metric) {
        Map<Map<String, String>, Double> values = new HashMap<>();
        metric.points().forEach(point -> values.put(point.attributes(), point.value()));
        return values;
    }
}
