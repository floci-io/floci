package io.floci.aws.services.elasticache.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Instrument;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsTable.Row;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsTable.Table;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The vendored table of the OpenTelemetry metrics ElastiCache emits. */
class ElastiCacheOTelMetricsTableTest {

    private static final Table TABLE = ElastiCacheOTelMetricsTable.table();

    @Test
    void theMetricsAreEmittedUnderTheElastiCacheScope() {
        assertEquals("cloudwatch.aws/elasticache", TABLE.scopeName());
        assertEquals("1.0.0", TABLE.scopeVersion());
    }

    @Test
    void eachRowKeepsItsTierInstrumentUnitInfoFieldAndAttributes() {
        assertTrue(TABLE.rows().contains(new Row("valkey.memory.used", true, Instrument.UP_DOWN_COUNTER, "By",
                "used_memory", List.of(), Map.of())));
        assertTrue(TABLE.rows().contains(new Row("valkey.command.rejected_calls", false, Instrument.COUNTER, "{call}",
                "cmdstat_<command>: rejected_calls",
                List.of("valkey.command", "valkey.command.type", "valkey.command.category"), Map.of())));
        assertTrue(TABLE.rows().contains(new Row("valkey.throttling.active", true, Instrument.GAUGE, "{state}", null,
                List.of(), Map.of())));
    }

    @Test
    void anExponentialHistogramIsEmittedAsOne() {
        assertTrue(TABLE.rows().contains(new Row("system.network.io.rate", true, Instrument.EXPONENTIAL_HISTOGRAM,
                "By/s", null,
                List.of("network.io.direction"), Map.of())));
    }

    @Test
    void eachValkeyNodeTypesBaselineBandwidthIsInBytesASecond() {
        assertEquals(117_125_000.0, TABLE.bandwidthLimits().get("cache.r7g.large"), "0.937 Gbps");
        assertEquals(8_000_000.0, TABLE.bandwidthLimits().get("cache.t4g.micro"), "0.064 Gbps");
        assertEquals(1_500_000_000.0, TABLE.bandwidthLimits().get("cache.r5.12xlarge"),
                "the Valkey section's 12 Gbps, not the Memcached section's 20");
    }

    @Test
    void anAttributeThePageFixesKeepsItsValue() {
        assertTrue(TABLE.rows().contains(new Row("system.memory.usage", true, Instrument.UP_DOWN_COUNTER, "By", null,
                List.of("system.memory.state"), Map.of("system.memory.state", "free"))));
        assertTrue(TABLE.rows().contains(new Row("system.paging.usage", true, Instrument.UP_DOWN_COUNTER, "By", null,
                List.of("system.paging.state"), Map.of("system.paging.state", "used"))));
    }

    @Test
    void eachAttributeKeepsTheValuesItTakes() {
        assertEquals(List.of("read", "write"), TABLE.values().get("valkey.command.type"));
        assertEquals(List.of("auth", "cmd", "channel", "key", "tls_cert"),
                TABLE.values().get("valkey.acl.denied.reason"));
    }

    @Test
    void aTableWithoutAScopeOrMetricsOrWithAnUnknownTypeIsABuildDefect() {
        assertThrows(IllegalStateException.class, () -> ElastiCacheOTelMetricsTable.parse(stream("""
                {"metrics": [{"metric": "valkey.memory.used", "tier": "Vended", "type": "Gauge"}]}""")));
        assertThrows(IllegalStateException.class, () -> ElastiCacheOTelMetricsTable.parse(stream("""
                {"scope": {"name": "cloudwatch.aws/elasticache", "version": "1.0.0"}, "metrics": []}""")));
        assertThrows(IllegalStateException.class, () -> ElastiCacheOTelMetricsTable.parse(stream("""
                {"scope": {"name": "cloudwatch.aws/elasticache", "version": "1.0.0"},
                 "metrics": [{"metric": "valkey.memory.used", "tier": "Vended", "type": "Sum"}]}""")));
    }

    private static ByteArrayInputStream stream(String json) {
        return new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
    }
}
