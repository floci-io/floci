package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A structure as AWS quotes it inside the violation of the list that holds it:
 * {@code GuardrailContentFilterConfig(type=*** REDACTED ***, ..., inputEnabled=null)}. Every member of the vendored
 * shape is named, in the model's order and with its first letter lower-cased, a sensitive one redacted whether it was
 * sent or not and an absent one {@code null}.
 */
public final class SmithyStructureText {

    private static final String REDACTED = "*** REDACTED ***";

    private SmithyStructureText() {
    }

    /** {@code value} as a structure of the shape {@code shapeName} of {@code shapes}, the vendored file's shapes. */
    public static String of(JsonNode shapes, String shapeName, JsonNode value) {
        List<String> members = new ArrayList<>();
        for (Map.Entry<String, JsonNode> member : shapes.path(shapeName).path("members").properties()) {
            String memberShape = JsonNodes.asText(member.getValue());
            JsonNode memberValue = value.get(member.getKey());
            String text;
            if (JsonNodes.asBoolean(shapes.path(memberShape).path("sensitive"), false)) {
                text = REDACTED;
            } else if (memberValue == null || memberValue.isNull()) {
                text = "null";
            } else {
                text = valueText(shapes, memberShape, memberValue);
            }
            String name = member.getKey();
            members.add(Character.toLowerCase(name.charAt(0)) + name.substring(1) + "=" + text);
        }
        return shapeName + "(" + String.join(", ", members) + ")";
    }

    private static String valueText(JsonNode shapes, String shapeName, JsonNode value) {
        JsonNode shape = shapes.path(shapeName);
        return switch (JsonNodes.asText(shape.path("type"))) {
            case "structure" -> of(shapes, shapeName, value);
            case "list" -> {
                List<String> items = new ArrayList<>();
                for (JsonNode item : value) {
                    items.add(item.isNull() ? "null" : valueText(shapes, JsonNodes.asText(shape.path("member")), item));
                }
                yield items.toString();
            }
            default -> JsonNodes.asText(value);
        };
    }
}
