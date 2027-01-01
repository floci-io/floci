package io.floci.aws.core.common;

import io.floci.aws.core.common.XmlParser.XmlElement;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Rewrites the XML answer of an AWS Query, EC2 or REST XML service as a JSON protocol would write it, which is what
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
        String output = SdkModels.outputName(model, action);
        if (output == null) {
            return NODES.objectNode();
        }
        XmlElement answer = parse(action, xml);
        boolean ec2 = "ec2".equals(model.path("metadata").path("protocol").stringValue(null));
        XmlElement result = ec2 ? answer : answer.child(SdkModels.operationName(action) + "Result");
        try {
            return result == null ? NODES.objectNode()
                    : new SdkXmlResponse(model.path("shapes"), ec2).value(output, result);
        } catch (NumberFormatException e) {
            throw SdkActionCaller.unreadable(action, e.getMessage());
        }
    }

    /**
     * Reads the body of a REST XML service, whose document element is {@code shape}.
     *
     * @throws AwsException when it does not read as the shape
     */
    static JsonNode body(JsonNode model, String action, String shape, byte[] body) {
        XmlElement root = parse(action, new String(body, StandardCharsets.UTF_8));
        SdkXmlResponse reader = new SdkXmlResponse(model.path("shapes"), false);
        try {
            // S3 answers GetBucketLocation with the member itself as the document element.
            for (Map.Entry<String, JsonNode> member : reader.shapes.path(shape).path("members").properties()) {
                if (root.children().isEmpty() && root.name().equals(reader.wireName(member.getKey(), member.getValue()))) {
                    return NODES.objectNode().set(member.getKey(),
                            reader.value(member.getValue().path("shape").stringValue(), root));
                }
            }
            return reader.value(shape, root);
        } catch (NumberFormatException e) {
            throw SdkActionCaller.unreadable(action, e.getMessage());
        }
    }

    private static XmlElement parse(String action, String xml) {
        XmlElement root = XmlParser.parseDocumentElementTree(xml);
        if (root == null) {
            throw SdkActionCaller.unreadable(action, "it is not well-formed XML");
        }
        return root;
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
            JsonNode reference = member.getValue();
            String name = wireName(member.getKey(), reference);
            String shapeName = reference.path("shape").stringValue();
            XmlElement given = element.child(name);
            if (reference.has("xmlAttribute")) {
                String attribute = element.attributes().get(name.substring(name.indexOf(':') + 1));
                if (attribute != null) {
                    members.set(member.getKey(), scalar(shapeName, attribute));
                }
            } else if (given != null) {
                members.set(member.getKey(), reference.has("flattened")
                        ? items(shapes.path(shapeName), name, element) : value(shapeName, given));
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
        return items(shape, shape.path("memberName").stringValue(ec2 ? "item" : "member"), element);
    }

    private JsonNode items(JsonNode shape, String itemName, XmlElement element) {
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

    static JsonNode scalar(String type, String text) {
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
