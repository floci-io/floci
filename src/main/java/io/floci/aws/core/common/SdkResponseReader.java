package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads a service's answer to an SDK action as AWS gives it to a Step Functions task: the members the model has, under
 * the names of the AWS SDK for Java and in the order of those names, a timestamp as ISO-8601 text and a blob as its text.
 */
final class SdkResponseReader {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final JsonNode shapes;

    private SdkResponseReader(JsonNode shapes) {
        this.shapes = shapes;
    }

    static JsonNode read(JsonNode model, String action, JsonNode answer) {
        String output = model.path("operations").path(action).path("output").stringValue(null);
        return output == null || !answer.isObject()
                ? NODES.objectNode()
                : new SdkResponseReader(model.path("shapes")).value(output, answer);
    }

    private JsonNode value(String shapeName, JsonNode value) {
        if (value.isNull()) {
            return value;
        }
        JsonNode shape = shapes.path(shapeName);
        return switch (shape.path("type").stringValue(shapeName)) {
            case "structure" -> value.isObject() && !shape.path("document").asBoolean(false)
                    ? structure(shape, value) : value;
            case "list" -> list(shape, value);
            case "map" -> map(shape, value);
            case "timestamp" -> timestamp(value);
            case "blob" -> value.isString() ? text(value.stringValue()) : value;
            case "double" -> value.isNumber() ? NODES.numberNode(value.doubleValue()) : value;
            case "float" -> value.isNumber() ? singlePrecision(value.doubleValue()) : value;
            default -> value;
        };
    }

    private JsonNode structure(JsonNode shape, JsonNode value) {
        Map<String, JsonNode> members = new TreeMap<>();
        for (Map.Entry<String, JsonNode> member : shape.path("members").properties()) {
            JsonNode given = value.path(member.getKey());
            if (!given.isMissingNode() && !given.isNull()) {
                members.put(member.getValue().path("sdkName").stringValue(member.getKey()),
                        value(member.getValue().path("shape").stringValue(), given));
            }
        }
        ObjectNode read = NODES.objectNode();
        members.forEach(read::set);
        return read;
    }

    private JsonNode list(JsonNode shape, JsonNode value) {
        ArrayNode read = NODES.arrayNode();
        String member = shape.path("member").stringValue();
        value.forEach(item -> read.add(value(member, item)));
        return read;
    }

    private JsonNode map(JsonNode shape, JsonNode value) {
        ObjectNode read = NODES.objectNode();
        String member = shape.path("value").stringValue();
        value.properties().forEach(entry -> read.set(entry.getKey(), value(member, entry.getValue())));
        return read;
    }

    private static JsonNode timestamp(JsonNode value) {
        if (value.isNumber()) {
            return NODES.stringNode(AwsJsonTimestamp.instant(value.doubleValue()).toString());
        }
        try {
            return NODES.stringNode(OffsetDateTime.parse(value.stringValue("")).toInstant().toString());
        } catch (DateTimeParseException notIso) {
            return value;
        }
    }

    /** A double with the digits of the float, so that later arithmetic starts from the number AWS writes. */
    private static JsonNode singlePrecision(double value) {
        return NODES.numberNode(Double.parseDouble(Float.toString((float) value)));
    }

    private static JsonNode text(String base64) {
        return NODES.stringNode(new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8));
    }
}
