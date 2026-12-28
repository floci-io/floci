package io.floci.aws.core.common;

import io.floci.aws.core.common.auth.SigV4Canonicalization;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The call a Query service, or EC2, takes for an SDK action: the form written from a request whose members are named as
 * the AWS SDK for Java names them.
 */
record SdkQueryRequest(Map<String, List<String>> headers, byte[] body, String signingName) {

    private static final Set<String> PROTOCOLS = Set.of("query", "ec2");

    static boolean writes(JsonNode model, String action) {
        return PROTOCOLS.contains(model.path("metadata").path("protocol").stringValue(""))
                && model.path("operations").has(action);
    }

    static SdkQueryRequest of(JsonNode model, String action, JsonNode request) {
        JsonNode metadata = model.path("metadata");
        Form form = new Form(model.path("shapes"), "ec2".equals(metadata.path("protocol").stringValue()),
                new ArrayList<>());
        form.add("Action", Character.toUpperCase(action.charAt(0)) + action.substring(1));
        form.add("Version", metadata.path("apiVersion").stringValue());
        JsonNode operation = model.path("operations").path(action);
        if (operation.has("input")) {
            form.structure("", model.path("shapes").path(operation.path("input").stringValue()), request);
        }
        return new SdkQueryRequest(
                Map.of("content-type", List.of("application/x-www-form-urlencoded; charset=utf-8")),
                String.join("&", form.parameters()).getBytes(StandardCharsets.UTF_8),
                metadata.path("signingName").stringValue(metadata.path("endpointPrefix").stringValue()));
    }

    private record Form(JsonNode shapes, boolean ec2, List<String> parameters) {

        void add(String name, String value) {
            parameters.add(SigV4Canonicalization.uriEncode(name) + "=" + SigV4Canonicalization.uriEncode(value));
        }

        void value(String name, String shapeName, JsonNode value) {
            JsonNode shape = shapes.path(shapeName);
            switch (shape.path("type").stringValue(shapeName)) {
                case "structure" -> structure(name + ".", shape, value);
                case "list" -> list(name, shape, value);
                case "map" -> map(name, shape, value);
                case "blob" -> add(name, SdkRestJsonRequest.plain(SdkJsonRequest.base64(value)));
                default -> add(name, SdkRestJsonRequest.text(shapes, shapeName, value, "iso8601"));
            }
        }

        void structure(String prefix, JsonNode shape, JsonNode value) {
            Map<String, String> modelNames = SdkJsonRequest.modelNames(shape);
            for (Map.Entry<String, JsonNode> given : value.properties()) {
                String name = modelNames.get(given.getKey());
                if (name != null && !given.getValue().isNull()) {
                    JsonNode member = shape.path("members").path(name);
                    value(prefix + member.path("locationName").stringValue(name),
                            member.path("shape").stringValue(), given.getValue());
                }
            }
        }

        private void list(String name, JsonNode shape, JsonNode value) {
            if (value.isEmpty() && !ec2) {
                add(name, "");
            }
            String prefix = ec2 ? name + "." : name + "." + shape.path("memberName").stringValue("member") + ".";
            int index = 1;
            for (JsonNode item : value) {
                value(prefix + index++, shape.path("member").stringValue(), item);
            }
        }

        private void map(String name, JsonNode shape, JsonNode value) {
            int index = 1;
            for (Map.Entry<String, JsonNode> entry : value.properties()) {
                String prefix = name + ".entry." + index++ + ".";
                add(prefix + shape.path("keyName").stringValue("key"), entry.getKey());
                value(prefix + shape.path("valueName").stringValue("value"), shape.path("value").stringValue(),
                        entry.getValue());
            }
        }
    }
}
