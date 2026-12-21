package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The classic vended metrics CloudWatch's OTel enrichment republishes as OpenTelemetry time series, read once from
 * the vendored {@code aws/cloudwatch-otel-enrichment.json}, which tools/aws/regen_cloudwatch_otel_enrichment.py copies
 * from the user guide's "Supported resources and metrics" page.
 *
 * <p>The page lists, per namespace and resource, each metric with the dimension sets it is published with, so a
 * datapoint is enriched when its namespace, its metric, the resource it measures and the exact set of its dimension
 * names make one of those rows. A missing or malformed resource is a build defect, so loading fails with
 * {@link IllegalStateException}.
 */
final class OTelEnrichmentTable {

    static final String RESOURCE_NAME = "aws/cloudwatch-otel-enrichment.json";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * How a metric is republished: the instrumentation scope of its namespace, its OpenTelemetry name, whether it is
     * a histogram rather than a sum, and whether its resource's ARN and tags are added.
     */
    record Row(String scope, String otelName, boolean histogram, boolean resourceId, boolean tags) {
    }

    private record Key(String namespace, String metric, String resource, Set<String> dimensions) {
    }

    private static final class Holder {
        static final Map<Key, Row> ROWS = VendoredResources.read(RESOURCE_NAME, "CloudWatch OTel enrichment table",
                OTelEnrichmentTable::parse);
    }

    private OTelEnrichmentTable() {
    }

    /**
     * How the metric {@code metric} of {@code namespace}, measuring a resource of type {@code resource} with
     * dimensions named {@code dimensions}, is republished; null when the page lists no such row.
     */
    static Row row(String namespace, String metric, String resource, Set<String> dimensions) {
        return Holder.ROWS.get(new Key(namespace, metric, resource, Set.copyOf(dimensions)));
    }

    static Map<Key, Row> parse(InputStream in) throws IOException {
        JsonNode namespaces = MAPPER.readTree(in).path("namespaces");
        if (!namespaces.isObject() || namespaces.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " carries no namespaces");
        }
        Map<Key, Row> rows = new HashMap<>();
        namespaces.properties().forEach(namespace -> {
            String scope = JsonNodes.asText(namespace.getValue().path("scope"));
            for (JsonNode resource : namespace.getValue().path("resources")) {
                String type = JsonNodes.asText(resource.path("resource"));
                boolean resourceId = JsonNodes.asBoolean(resource.path("resourceId"), false);
                boolean tags = JsonNodes.asBoolean(resource.path("tags"), false);
                for (JsonNode metric : resource.path("metrics")) {
                    String name = JsonNodes.asText(metric.path("metric"));
                    Row row = new Row(scope, JsonNodes.asText(metric.path("otelName"), name),
                            "Histogram".equals(JsonNodes.asText(metric.path("instrument"))), resourceId, tags);
                    for (JsonNode dimensions : metric.path("dimensionSets")) {
                        rows.put(new Key(namespace.getKey(), name, type,
                                Set.copyOf(dimensions.valueStream().map(JsonNodes::asText).toList())), row);
                    }
                }
            }
        });
        if (rows.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " carries no metrics");
        }
        return Map.copyOf(rows);
    }
}
