package io.floci.aws.core.common;

import io.floci.core.xml.XmlBuilder;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** The body of a REST XML request, written from a value whose members are named as the AWS SDK for Java names them. */
final class SdkXmlBody {

    private final JsonNode shapes;
    private final XmlBuilder xml = new XmlBuilder();

    private SdkXmlBody(JsonNode shapes) {
        this.shapes = shapes;
    }

    /** {@code value} of the shape {@code shape} as the element {@code name}, which {@code reference} describes. */
    static String of(JsonNode shapes, String name, JsonNode reference, String shape, JsonNode value) {
        SdkXmlBody body = new SdkXmlBody(shapes);
        body.element(name, reference, shape, value);
        return body.xml.build();
    }

    private void element(String name, JsonNode reference, String shapeName, JsonNode value) {
        JsonNode shape = shapes.path(shapeName);
        switch (shape.path("type").stringValue(shapeName)) {
            case "structure" -> structure(name, reference, shape, value);
            case "list" -> list(name, reference, shape, value);
            case "map" -> map(name, shape, value);
            case "blob" -> xml.elem(name, SdkRestRequest.plain(SdkJsonRequest.base64(value)));
            default -> xml.elem(name, SdkRestRequest.text(shapes, shapeName, value, "iso8601"));
        }
    }

    private void structure(String name, JsonNode reference, JsonNode shape, JsonNode value) {
        Map<String, String> modelNames = SdkJsonRequest.modelNames(shape);
        JsonNode members = shape.path("members");
        StringBuilder attributes = new StringBuilder();
        reference.path("xmlNamespace").properties()
                .forEach(namespace -> attribute(attributes, namespace.getKey(), namespace.getValue()));
        for (Map.Entry<String, JsonNode> given : value.properties()) {
            JsonNode member = members.path(modelNames.getOrDefault(given.getKey(), ""));
            if (member.has("xmlAttribute") && !given.getValue().isNull()) {
                attribute(attributes, member.path("locationName").stringValue(), given.getValue());
            }
        }
        xml.raw("<" + name + attributes + ">");
        for (Map.Entry<String, JsonNode> given : value.properties()) {
            String modelName = modelNames.getOrDefault(given.getKey(), "");
            JsonNode member = members.path(modelName);
            if (!member.isMissingNode() && !member.has("xmlAttribute") && !given.getValue().isNull()) {
                element(member.path("locationName").stringValue(modelName), member,
                        member.path("shape").stringValue(), given.getValue());
            }
        }
        xml.end(name);
    }

    private static void attribute(StringBuilder attributes, String name, JsonNode value) {
        attributes.append(' ').append(name).append("=\"").append(XmlBuilder.escape(SdkRestRequest.plain(value)))
                .append('"');
    }

    private void list(String name, JsonNode reference, JsonNode shape, JsonNode value) {
        boolean flattened = reference.has("flattened");
        String item = flattened ? name : shape.path("memberName").stringValue("member");
        if (!flattened) {
            xml.start(name);
        }
        value.forEach(each -> element(item, shape, shape.path("member").stringValue(), each));
        if (!flattened) {
            xml.end(name);
        }
    }

    private void map(String name, JsonNode shape, JsonNode value) {
        xml.start(name);
        for (Map.Entry<String, JsonNode> entry : value.properties()) {
            xml.start("entry").elem(shape.path("keyName").stringValue("key"), entry.getKey());
            element(shape.path("valueName").stringValue("value"), shape, shape.path("value").stringValue(),
                    entry.getValue());
            xml.end("entry");
        }
        xml.end(name);
    }
}
