package io.floci.aws.core.common;

import io.floci.aws.core.common.XmlParser.XmlElement;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * Rewrites the XML answer of an AWS Query or EC2 service as a JSON protocol would write it, which is what
 * {@link SdkResponseReader} reads: the members under the names of the model, numbers and booleans as such.
 */
final class SdkXmlResponse {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final JsonNode shapes;
    private final boolean ec2;

    private SdkXmlResponse(JsonNode shapes, boolean ec2) {
        this.shapes = shapes;
        this.ec2 = ec2;
    }

    /** @throws AwsException when the action has an output and the answer does not read as it */
    static JsonNode json(JsonNode model, String action, String xml) {
        String output = model.path("operations").path(action).path("output").stringValue(null);
        if (output == null) {
            return NODES.objectNode();
        }
        XmlElement answer = XmlParser.parseDocumentElementTree(xml);
        if (answer == null) {
            throw unreadable(action, "it is not well-formed XML");
        }
        boolean ec2 = "ec2".equals(model.path("metadata").path("protocol").stringValue(null));
        XmlElement result = ec2 ? answer : answer.child(SdkModels.operationName(action) + "Result");
        try {
            return result == null ? NODES.objectNode()
                    : new SdkXmlResponse(model.path("shapes"), ec2).value(output, result);
        } catch (NumberFormatException e) {
            throw unreadable(action, e.getMessage());
        }
    }

    /** A client error, as the service has done what it was asked and a delivery must not ask it again. */
    private static AwsException unreadable(String action, String reason) {
        return new AwsException("InvalidResponse",
                "The response of " + SdkModels.operationName(action) + " could not be read: " + reason, 400);
    }

    private JsonNode value(String shapeName, XmlElement element) {
        JsonNode shape = shapes.path(shapeName);
        String type = shape.path("type").stringValue(shapeName);
        return switch (type) {
            case "structure" -> structure(shape, element);
            case "list" -> list(shape, element);
            case "map" -> map(shape, element);
            default -> scalar(type, element.rawText());
        };
    }

    private JsonNode structure(JsonNode shape, XmlElement element) {
        ObjectNode members = NODES.objectNode();
        for (Map.Entry<String, JsonNode> member : shape.path("members").properties()) {
            XmlElement given = element.child(wireName(member.getKey(), member.getValue()));
            if (given != null) {
                members.set(member.getKey(), value(member.getValue().path("shape").stringValue(), given));
            }
        }
        return members;
    }

    private String wireName(String modelName, JsonNode member) {
        String name = member.path("locationName").stringValue(modelName);
        return ec2 ? member.path("responseName").stringValue(Character.toLowerCase(name.charAt(0)) + name.substring(1))
                : name;
    }

    private JsonNode list(JsonNode shape, XmlElement element) {
        String itemName = shape.path("memberName").stringValue(ec2 ? "item" : "member");
        String member = shape.path("member").stringValue();
        ArrayNode items = NODES.arrayNode();
        for (XmlElement child : element.children()) {
            if (itemName.equals(child.name())) {
                items.add(value(member, child));
            }
        }
        return items;
    }

    private JsonNode map(JsonNode shape, XmlElement element) {
        String keyName = shape.path("keyName").stringValue("key");
        String valueName = shape.path("valueName").stringValue("value");
        String member = shape.path("value").stringValue();
        ObjectNode entries = NODES.objectNode();
        for (XmlElement entry : element.children()) {
            XmlElement key = entry.child(keyName);
            XmlElement value = entry.child(valueName);
            if (key != null && value != null) {
                entries.set(key.rawText(), value(member, value));
            }
        }
        return entries;
    }

    private static JsonNode scalar(String type, String text) {
        if ("string".equals(type)) {
            return NODES.stringNode(text);
        }
        String value = text.strip();
        if (value.isEmpty()) {
            return NODES.nullNode();
        }
        return switch (type) {
            case "integer", "long" -> NODES.numberNode(Long.parseLong(value));
            case "double", "float" -> NODES.numberNode(Double.parseDouble(value));
            case "boolean" -> NODES.booleanNode(Boolean.parseBoolean(value));
            default -> NODES.stringNode(value);
        };
    }
}
