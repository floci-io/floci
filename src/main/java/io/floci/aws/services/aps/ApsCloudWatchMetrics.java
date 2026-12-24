package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The metrics AMP vends to CloudWatch's {@code AWS/Prometheus} namespace, read once from the vendored
 * {@code aws/aps-cloudwatch-metrics.json}, which tools/aws/regen_aps_cloudwatch_metrics.py copies from the AMP user
 * guide's CloudWatch metrics page: each metric's unit, and its dimensions as the CloudWatch user guide's OTel
 * enrichment page gives them. A missing or malformed resource is a build defect, so loading fails with
 * {@link IllegalStateException}, as does asking for a metric the page does not list, or one it gives no unit or
 * dimensions.
 */
final class ApsCloudWatchMetrics {

    static final String RESOURCE_NAME = "aws/aps-cloudwatch-metrics.json";
    static final String NAMESPACE = "AWS/Prometheus";

    /** A metric of {@link #NAMESPACE}: its name, its unit and the names of its dimensions. */
    record Metric(String name, String unit, List<String> dimensions) {
    }

    private static final class Holder {
        static final ApsCloudWatchMetrics TABLE = VendoredResources.read(RESOURCE_NAME, "AMP CloudWatch metrics",
                ApsCloudWatchMetrics::parse);
    }

    private final Map<String, Metric> metrics;

    private ApsCloudWatchMetrics(Map<String, Metric> metrics) {
        this.metrics = Map.copyOf(metrics);
    }

    static ApsCloudWatchMetrics table() {
        return Holder.TABLE;
    }

    /** The metrics of {@link #NAMESPACE} the page gives a unit and dimensions; the others are left out. */
    static ApsCloudWatchMetrics parse(InputStream in) throws IOException {
        JsonNode root = JacksonConfig.jsonMapper().readTree(in);
        Map<String, Metric> metrics = new LinkedHashMap<>();
        for (JsonNode item : root.path("metrics")) {
            String name = JsonNodes.asText(item.path("metric"), null);
            String namespace = JsonNodes.asText(item.path("namespace"), null);
            if (name == null || namespace == null) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + item + ", which is not a metric");
            }
            String unit = JsonNodes.asText(item.path("unit"), null);
            if (!NAMESPACE.equals(namespace) || unit == null || !item.path("dimensions").isArray()) {
                continue;
            }
            List<String> dimensions = new ArrayList<>();
            for (JsonNode dimension : item.path("dimensions")) {
                dimensions.add(JsonNodes.asText(dimension, ""));
            }
            if (dimensions.isEmpty() || dimensions.contains("")
                    || metrics.put(name, new Metric(name, unit, List.copyOf(dimensions))) != null) {
                throw new IllegalStateException(RESOURCE_NAME + " gives the metric " + name
                        + " no dimensions, or twice");
            }
        }
        if (metrics.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " lists no metric of " + NAMESPACE);
        }
        return new ApsCloudWatchMetrics(metrics);
    }

    /** The metric of {@link #NAMESPACE} the page names {@code name}. */
    Metric metric(String name) {
        Metric metric = metrics.get(name);
        if (metric == null) {
            throw new IllegalStateException(RESOURCE_NAME + " lists no metric of " + NAMESPACE + " named " + name
                    + " with a unit and dimensions");
        }
        return metric;
    }
}
