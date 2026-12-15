package io.floci.aws.services.xray;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The parts of a segment document Floci indexes: one entry per segment and subsegment, flattened,
 * with the identifiers, timing, outcome flags and annotations the summaries and the service graph
 * are built from.
 *
 * <p>A document holds a root segment and, nested under {@code subsegments}, the calls it made.
 * Floci keeps the documents verbatim, so every reader walks them here rather than parsing twice.
 */
final class XraySegments {

    /** One segment or subsegment, as far as X-Ray's own readers need it. */
    record Node(String traceId, String id, String parentId, String name, double startTime,
                double endTime, boolean fault, boolean error, boolean throttle, Integer httpStatus,
                String httpMethod, String httpUrl, boolean hasAws, Map<String, Object> annotations) {

        double duration() {
            return endTime - startTime;
        }

        /** What the service graph calls this node's type, as far as a document can tell. */
        String type() {
            if (hasAws) {
                return null;
            }
            return httpStatus != null || httpUrl != null ? "client" : null;
        }
    }

    private XraySegments() {
    }

    /** Every segment and subsegment a document holds, parents before children. */
    static List<Node> flatten(String document, ObjectMapperHolder mapper) {
        List<Node> nodes = new ArrayList<>();
        JsonNode root;
        try {
            root = mapper.read(document);
        } catch (Exception e) {
            return nodes;
        }
        collect(root, null, null, nodes);
        return nodes;
    }

    private static void collect(JsonNode node, String traceId, String parentId, List<Node> out) {
        if (!node.isObject()) {
            return;
        }
        String resolvedTraceId = JsonNodes.asText(node.path("trace_id"), traceId == null ? "" : traceId);
        String id = JsonNodes.asText(node.path("id"), "");
        double start = JsonNodes.asDouble(node.path("start_time"), Double.NaN);
        double end = JsonNodes.asDouble(node.path("end_time"), Double.NaN);
        if (!id.isEmpty() && !Double.isNaN(start) && !Double.isNaN(end) && end >= start) {
            JsonNode http = node.path("http");
            JsonNode response = http.path("response");
            JsonNode request = http.path("request");
            out.add(new Node(resolvedTraceId, id,
                    JsonNodes.asText(node.path("parent_id"), parentId == null ? "" : parentId),
                    JsonNodes.asText(node.path("name"), ""), start, end,
                    JsonNodes.asBoolean(node.path("fault"), false), JsonNodes.asBoolean(node.path("error"), false),
                    JsonNodes.asBoolean(node.path("throttle"), false),
                    response.has("status") ? Integer.valueOf(JsonNodes.asInt(response.path("status"), 0)) : null,
                    JsonNodes.asText(request.path("method"), null), JsonNodes.asText(request.path("url"), null),
                    node.has("aws"), annotations(node.path("annotations"))));
        }
        for (JsonNode child : node.path("subsegments")) {
            collect(child, resolvedTraceId, id, out);
        }
    }

    /**
     * An annotation keeps the JSON type a segment gave it, because {@code AnnotationValue} answers
     * a number as {@code NumberValue} and a boolean as {@code BooleanValue}. A list or an object
     * is not an annotation AWS accepts, so it is dropped rather than flattened into text.
     */
    private static Map<String, Object> annotations(JsonNode node) {
        Map<String, Object> annotations = new LinkedHashMap<>();
        if (node.isObject()) {
            node.properties().iterator().forEachRemaining(entry -> {
                JsonNode value = entry.getValue();
                if (value.isString()) {
                    annotations.put(entry.getKey(), JsonNodes.asText(value));
                } else if (value.isNumber()) {
                    annotations.put(entry.getKey(), value.numberValue());
                } else if (value.isBoolean()) {
                    annotations.put(entry.getKey(), value.booleanValue());
                }
            });
        }
        return annotations;
    }

    /** Reads a document's JSON; kept behind an interface so this class stays free of Jackson wiring. */
    interface ObjectMapperHolder {
        JsonNode read(String document);
    }
}
