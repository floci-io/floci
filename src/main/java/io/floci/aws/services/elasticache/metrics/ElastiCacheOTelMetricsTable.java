package io.floci.aws.services.elasticache.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Instrument;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The OpenTelemetry metrics ElastiCache emits for node-based Valkey replication groups, read once from the vendored
 * {@code aws/elasticache-otel-metrics.json}, which tools/aws/regen_elasticache_otel_metrics.py copies from the user
 * guide's "OpenTelemetry metrics reference for Amazon ElastiCache" page: the instrumentation scope they are emitted
 * under, each metric's tier, type, unit, INFO field and additional attributes, and the values each attribute takes. A
 * missing or malformed resource is a build defect, so loading fails with {@link IllegalStateException}.
 */
final class ElastiCacheOTelMetricsTable {

    static final String RESOURCE_NAME = "aws/elasticache-otel-metrics.json";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** A gigabit a second, 10^9 bits, in bytes. */
    private static final BigDecimal BYTES_PER_SECOND_PER_GBPS = BigDecimal.valueOf(125_000_000);
    private static final Map<String, Instrument> INSTRUMENTS = Map.of("Counter", Instrument.COUNTER,
            "UpDownCounter", Instrument.UP_DOWN_COUNTER, "Gauge", Instrument.GAUGE,
            "ExponentialHistogram", Instrument.EXPONENTIAL_HISTOGRAM);

    /**
     * A metric: its name, whether it is vended ("Emitted automatically") rather than detailed only ("Emitted only
     * while the metric is selected in a resource metrics configuration"), the instrument it is emitted as, its unit,
     * the INFO field it is collected from (null where the page gives none), the names of its additional attributes,
     * and the value the page fixes for any of them, as {@code system.memory.usage} is documented with
     * {@code system.memory.state} {@code free}.
     */
    record Row(String metric, boolean vended, Instrument instrument, String unit, String infoField,
               List<String> attributes, Map<String, String> fixedValues) {
    }

    /**
     * The scope's name and version, the metrics, each attribute's values, and each node type's baseline bandwidth in
     * bytes a second, the page's Gbps of decimal gigabits a second.
     */
    record Table(String scopeName, String scopeVersion, List<Row> rows, Map<String, List<String>> values,
                 Map<String, Double> bandwidthLimits) {
    }

    private static final class Holder {
        static final Table TABLE = VendoredResources.read(RESOURCE_NAME, "ElastiCache OpenTelemetry metrics table",
                ElastiCacheOTelMetricsTable::parse);
    }

    private ElastiCacheOTelMetricsTable() {
    }

    static Table table() {
        return Holder.TABLE;
    }

    static Table parse(InputStream in) throws IOException {
        JsonNode root = MAPPER.readTree(in);
        String scopeName = JsonNodes.asText(root.path("scope").path("name"), null);
        String scopeVersion = JsonNodes.asText(root.path("scope").path("version"), null);
        if (scopeName == null || scopeVersion == null) {
            throw new IllegalStateException(RESOURCE_NAME + " gives no instrumentation scope name and version");
        }
        List<Row> rows = new ArrayList<>();
        for (JsonNode metric : root.path("metrics")) {
            String type = JsonNodes.asText(metric.path("type"));
            if (!INSTRUMENTS.containsKey(type)) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + metric.path("metric") + " the type "
                        + type + ", which is not an OpenTelemetry instrument");
            }
            List<String> attributes = new ArrayList<>();
            Map<String, String> fixedValues = new LinkedHashMap<>();
            for (JsonNode attribute : metric.path("attributes")) {
                String name = JsonNodes.asText(attribute.path("name"));
                attributes.add(name);
                String value = JsonNodes.asText(attribute.path("value"), null);
                if (value != null) {
                    fixedValues.put(name, value);
                }
            }
            rows.add(new Row(JsonNodes.asText(metric.path("metric")),
                    "Vended".equals(JsonNodes.asText(metric.path("tier"))), INSTRUMENTS.get(type),
                    JsonNodes.asText(metric.path("unit")), JsonNodes.asText(metric.path("infoField"), null),
                    List.copyOf(attributes), Map.copyOf(fixedValues)));
        }
        if (rows.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " carries no metrics");
        }
        Map<String, List<String>> values = new LinkedHashMap<>();
        root.path("attributeValues").properties().forEach(attribute -> values.put(attribute.getKey(),
                attribute.getValue().valueStream().map(JsonNodes::asText).toList()));
        Map<String, Double> bandwidthLimits = new LinkedHashMap<>();
        root.path("baselineBandwidthGbps").properties().forEach(nodeType -> bandwidthLimits.put(nodeType.getKey(),
                nodeType.getValue().decimalValue().multiply(BYTES_PER_SECOND_PER_GBPS).doubleValue()));
        return new Table(scopeName, scopeVersion, List.copyOf(rows), Map.copyOf(values), Map.copyOf(bandwidthLimits));
    }
}
