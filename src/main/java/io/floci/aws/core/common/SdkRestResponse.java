package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Puts the headers, the status code and the body a REST JSON service answers an SDK action with into one object, which
 * is what {@link SdkResponseReader} reads. The members have their wire names, and a body that is a blob is binary.
 */
final class SdkRestResponse {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private SdkRestResponse() {
    }

    /**
     * @param action an action with an output
     * @param body   reads the body as JSON
     * @throws AwsException when a header does not read as its member
     */
    static JsonNode json(JsonNode model, String action, HttpResponse<byte[]> response, Supplier<JsonNode> body) {
        JsonNode shapes = model.path("shapes");
        JsonNode output = shapes.path(SdkModels.outputName(model, action));
        String payload = output.path("payload").stringValue(null);
        ObjectNode answer = NODES.objectNode();
        if (payload == null && body.get() instanceof ObjectNode members) {
            answer.setAll(members);
        }
        for (Map.Entry<String, JsonNode> member : output.path("members").properties()) {
            JsonNode reference = member.getValue();
            String name = reference.path("locationName").stringValue(member.getKey());
            String shape = reference.path("shape").stringValue();
            if (member.getKey().equals(payload)) {
                if ("blob".equals(shapes.path(shape).path("type").stringValue(shape))) {
                    answer.put(name, response.body());
                } else if (response.body().length > 0) {
                    answer.set(name, body.get());
                }
                continue;
            }
            switch (reference.path("location").stringValue("")) {
                case "statusCode" -> answer.put(name, response.statusCode());
                case "header" -> response.headers().firstValue(name)
                        .ifPresent(value -> answer.set(name, header(action, shape, value)));
                default -> { }
            }
        }
        return answer;
    }

    private static JsonNode header(String action, String shape, String value) {
        try {
            return SdkXmlResponse.scalar(shape, value);
        } catch (NumberFormatException e) {
            throw SdkActionCaller.unreadable(action, e.getMessage());
        }
    }
}
