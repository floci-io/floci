package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * The call an AWS JSON protocol service takes for an SDK action: its headers, and the body written from a request whose
 * members are named as the AWS SDK for Java names them.
 */
record SdkJsonRequest(Map<String, List<String>> headers, JsonNode body, String signingName) {

    /** How a protocol writes a blob, given as text, and a timestamp, given as ISO-8601 text. */
    record Scalars(UnaryOperator<JsonNode> blob, UnaryOperator<JsonNode> timestamp) {
    }

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Scalars JSON = new Scalars(SdkJsonRequest::base64, SdkJsonRequest::epochSeconds);

    static boolean writes(JsonNode model, String action) {
        return "json".equals(model.path("metadata").path("protocol").stringValue(null))
                && model.path("operations").has(action);
    }

    static SdkJsonRequest of(JsonNode model, String action, JsonNode request) {
        JsonNode metadata = model.path("metadata");
        JsonNode operation = model.path("operations").path(action);
        JsonNode body = operation.has("input")
                ? wire(model.path("shapes"), operation.path("input").stringValue(), request)
                : NODES.objectNode();
        Map<String, List<String>> headers = Map.of(
                "content-type", List.of("application/x-amz-json-" + metadata.path("jsonVersion").stringValue()),
                "x-amz-target", List.of(metadata.path("targetPrefix").stringValue() + "."
                        + SdkModels.operationName(action)));
        return new SdkJsonRequest(headers, body, SdkModels.signingName(model));
    }

    static JsonNode wire(JsonNode shapes, String shapeName, JsonNode value) {
        return wire(shapes, shapeName, value, JSON);
    }

    static JsonNode wire(JsonNode shapes, String shapeName, JsonNode value, Scalars scalars) {
        if (value.isNull()) {
            return value;
        }
        if ("timestamp".equals(shapeName)) {
            return scalars.timestamp().apply(value);
        }
        if ("blob".equals(shapeName)) {
            return scalars.blob().apply(value);
        }
        JsonNode shape = shapes.path(shapeName);
        return switch (shape.path("type").stringValue("")) {
            case "structure" -> value.isObject() ? structure(shapes, shape, value, scalars) : value;
            case "list" -> value.isArray() ? list(shapes, shape, value, scalars) : value;
            case "map" -> value.isObject() ? map(shapes, shape, value, scalars) : value;
            case "timestamp" -> "iso8601".equals(shape.path("timestampFormat").stringValue(null))
                    ? value : scalars.timestamp().apply(value);
            case "blob" -> scalars.blob().apply(value);
            default -> value;
        };
    }

    /** The model's name of each member of {@code shape}, by the names the AWS SDK for Java gives it. */
    static Map<String, String> modelNames(JsonNode shape) {
        Map<String, String> modelNames = new HashMap<>();
        for (Map.Entry<String, JsonNode> member : shape.path("members").properties()) {
            modelNames.put(member.getValue().path("sdkName").stringValue(member.getKey()), member.getKey());
            member.getValue().path("sdkAliases").forEach(alias -> modelNames.put(alias.stringValue(), member.getKey()));
        }
        return modelNames;
    }

    private static JsonNode structure(JsonNode shapes, JsonNode shape, JsonNode value, Scalars scalars) {
        Map<String, String> modelNames = modelNames(shape);
        ObjectNode wire = NODES.objectNode();
        for (Map.Entry<String, JsonNode> given : value.properties()) {
            String name = modelNames.get(given.getKey());
            if (name == null) {
                wire.set(given.getKey(), given.getValue());
                continue;
            }
            if (given.getValue().isNull()) {
                continue;
            }
            JsonNode member = shape.path("members").path(name);
            wire.set(member.path("locationName").stringValue(name),
                    wire(shapes, member.path("shape").stringValue(), given.getValue(), scalars));
        }
        return wire;
    }

    private static JsonNode list(JsonNode shapes, JsonNode shape, JsonNode value, Scalars scalars) {
        ArrayNode wire = NODES.arrayNode();
        String member = shape.path("member").stringValue();
        value.forEach(item -> wire.add(wire(shapes, member, item, scalars)));
        return wire;
    }

    private static JsonNode map(JsonNode shapes, JsonNode shape, JsonNode value, Scalars scalars) {
        ObjectNode wire = NODES.objectNode();
        String member = shape.path("value").stringValue();
        value.properties().forEach(entry -> wire.set(entry.getKey(), wire(shapes, member, entry.getValue(), scalars)));
        return wire;
    }

    /** AWS reads the text of a blob as its bytes, where an AWS JSON protocol carries them in base64. */
    static JsonNode base64(JsonNode value) {
        if (!value.isString()) {
            return value;
        }
        byte[] bytes = value.stringValue().getBytes(StandardCharsets.UTF_8);
        return NODES.stringNode(Base64.getEncoder().encodeToString(bytes));
    }

    /** An SDK request writes a timestamp as ISO-8601 text, and an AWS JSON protocol as seconds since the epoch. */
    static JsonNode epochSeconds(JsonNode value) {
        return instant(value).map(SdkJsonRequest::epochSeconds).orElse(value);
    }

    static JsonNode epochSeconds(Instant instant) {
        if (instant.getNano() == 0) {
            return NODES.numberNode(instant.getEpochSecond());
        }
        return NODES.numberNode(BigDecimal.valueOf(instant.getEpochSecond())
                .add(BigDecimal.valueOf(instant.getNano(), 9).stripTrailingZeros()));
    }

    /** The time an SDK request writes as ISO-8601 text, empty for any other value, which is sent as it is. */
    static Optional<Instant> instant(JsonNode value) {
        if (!value.isString()) {
            return Optional.empty();
        }
        try {
            return Optional.of(OffsetDateTime.parse(value.stringValue()).toInstant());
        } catch (DateTimeParseException notATime) {
            return Optional.empty();
        }
    }
}
