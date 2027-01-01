package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Puts the headers, the status code and the body a REST service answers an SDK action with into one object, which is
 * what {@link SdkResponseReader} reads. The members have their wire names for REST JSON and those of the model for REST
 * XML, and a body that is a blob is binary.
 */
final class SdkRestResponse {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private SdkRestResponse() {
    }

    /**
     * @param action an action with an output
     * @param json   reads the body as JSON
     * @throws AwsException when a header does not read as its member, or an XML body as its shape
     */
    static JsonNode json(JsonNode model, String action, HttpResponse<byte[]> response, Supplier<JsonNode> json) {
        JsonNode shapes = model.path("shapes");
        String outputName = SdkModels.outputName(model, action);
        JsonNode output = shapes.path(outputName);
        boolean xml = "rest-xml".equals(model.path("metadata").path("protocol").stringValue(null));
        String payload = output.path("payload").stringValue(null);
        ObjectNode answer = NODES.objectNode();
        if (payload == null && body(model, action, outputName, xml, response, json) instanceof ObjectNode members) {
            answer.setAll(members);
        }
        for (Map.Entry<String, JsonNode> member : output.path("members").properties()) {
            JsonNode reference = member.getValue();
            String wireName = reference.path("locationName").stringValue(member.getKey());
            String name = xml ? member.getKey() : wireName;
            String shape = reference.path("shape").stringValue();
            if (member.getKey().equals(payload)) {
                switch (shapes.path(shape).path("type").stringValue(shape)) {
                    case "blob" -> answer.put(name, response.body());
                    case "string" -> answer.put(name, new String(response.body(), StandardCharsets.UTF_8));
                    default -> {
                        if (response.body().length > 0) {
                            answer.set(name, body(model, action, shape, xml, response, json));
                        }
                    }
                }
                continue;
            }
            switch (reference.path("location").stringValue("")) {
                case "statusCode" -> answer.put(name, response.statusCode());
                case "header" -> response.headers().firstValue(wireName)
                        .ifPresent(value -> answer.set(name, header(action, shape, value)));
                case "headers" -> answer.set(name, prefixed(response.headers(), wireName));
                default -> { }
            }
        }
        return answer;
    }

    private static JsonNode body(JsonNode model, String action, String shape, boolean xml,
                                 HttpResponse<byte[]> response, Supplier<JsonNode> json) {
        if (!xml) {
            return json.get();
        }
        return response.body().length == 0 ? NODES.objectNode()
                : SdkXmlResponse.body(model, action, shape, response.body());
    }

    /** A timestamp in a header is an HTTP date, unless its shape has a format of its own. */
    private static JsonNode header(String action, String shape, String value) {
        try {
            return "timestamp".equals(shape)
                    ? NODES.stringNode(DateTimeFormatter.RFC_1123_DATE_TIME.parse(value, Instant::from).toString())
                    : SdkXmlResponse.scalar(shape, value);
        } catch (NumberFormatException | DateTimeException e) {
            throw SdkActionCaller.unreadable(action, e.getMessage());
        }
    }

    private static ObjectNode prefixed(HttpHeaders headers, String prefix) {
        ObjectNode entries = NODES.objectNode();
        headers.map().forEach((name, values) -> {
            if (name.regionMatches(true, 0, prefix, 0, prefix.length())) {
                entries.put(name.substring(prefix.length()), values.getFirst());
            }
        });
        return entries;
    }
}
