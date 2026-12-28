package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.core.common.XmlParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

/**
 * Reads the XML bodies of the CIDR collection operations by the shapes {@code tools/aws/regen_route53_shapes.py}
 * generates, refusing what they do not allow in the words of Route 53's XML schema validation. A member outside the
 * body is refused in the words of its request validation.
 */
final class Route53RequestShapes {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final JsonNode MODEL = VendoredResources.read("aws/route53-request-shapes.json",
            "Route 53 request shapes", MAPPER::readTree);
    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.of(MODEL,
            RequestConstraintCheck.standardMessages("InvalidInput"));
    /** XML schema has no such class: Route 53 checks the pattern after it has read the body. */
    private static final String JAVA_ONLY_CLASS = "\\p{ASCII}";

    private Route53RequestShapes() {
    }

    /** The body of {@code operation} as its input shape's members. */
    static JsonNode body(String operation, String xml) {
        String root = operation + "Request";
        if (!root.equals(XmlParser.rootElementName(xml))) {
            throw invalidInput("The request body must be a " + root + " document.");
        }
        try {
            XMLStreamReader reader = XmlParser.newStreamReader(xml);
            reader.nextTag();
            JsonNode body = structure(reader, shape(JsonNodes.asText(MODEL.path("operations").path(operation))));
            reader.close();
            return body;
        } catch (XMLStreamException e) {
            throw invalidInput("The XML you provided was not well-formed.");
        }
    }

    /** Refuses a {@code value} that breaks the constraints of {@code operation}'s top-level {@code member}. */
    static void requireMember(String operation, String member, String value) {
        List<String> violations = CHECK.violations(operation, member, MAPPER.getNodeFactory().stringNode(value));
        if (!violations.isEmpty()) {
            throw invalidInput(SmithyValidationErrors.message(violations));
        }
    }

    /** Refuses {@code values} that are fewer or more than {@code operation}'s list {@code member} takes. */
    static void requireSize(String operation, String member, List<String> values) {
        JsonNode input = shape(JsonNodes.asText(MODEL.path("operations").path(operation)));
        JsonNode list = shape(JsonNodes.asText(input.path("members").path(member)));
        String violation = SmithyValidationErrors.Violations.QUOTED.sizeOutOfRange(
                Character.toLowerCase(member.charAt(0)) + member.substring(1), values.toString(), values.size(),
                JsonNodes.asInt(list.path("min"), 0), JsonNodes.asInt(list.path("max"), Integer.MAX_VALUE));
        if (violation != null) {
            throw invalidInput(SmithyValidationErrors.message(List.of(violation)));
        }
    }

    /** Refuses a {@code value} longer than {@code max}, for a limit the model does not declare. */
    static void requireLength(String path, String value, int max) {
        String violation = SmithyValidationErrors.Violations.QUOTED.lengthOutOfRange(path, value, 0, max);
        if (violation != null) {
            throw invalidInput(SmithyValidationErrors.message(List.of(violation)));
        }
    }

    static AwsException invalidInput(String message) {
        return new AwsException("InvalidInput", message, 400);
    }

    private static ObjectNode structure(XMLStreamReader reader, JsonNode shape) throws XMLStreamException {
        String element = reader.getLocalName();
        ObjectNode read = MAPPER.createObjectNode();
        while (reader.nextTag() == XMLStreamReader.START_ELEMENT) {
            String name = reader.getLocalName();
            JsonNode member = shape.path("members").path(name);
            if (member.isMissingNode() || read.has(name) || isLocated(shape, name)) {
                throw unexpected(reader, "a", "");
            }
            read.set(name, value(reader, JsonNodes.asText(member)));
        }
        for (JsonNode required : shape.path("required")) {
            String name = JsonNodes.asText(required);
            if (!read.has(name) && !isLocated(shape, name)) {
                throw incomplete(reader, element, name);
            }
        }
        return read;
    }

    private static boolean isLocated(JsonNode shape, String member) {
        return StreamSupport.stream(shape.path("located").spliterator(), false)
                .anyMatch(located -> member.equals(JsonNodes.asText(located)));
    }

    private static JsonNode value(XMLStreamReader reader, String shapeName) throws XMLStreamException {
        JsonNode shape = shape(shapeName);
        String type = JsonNodes.asText(shape.path("type"));
        return switch (type) {
            case "structure" -> structure(reader, shape);
            case "list" -> list(reader, shape);
            case "string" -> MAPPER.getNodeFactory().stringNode(text(reader, shapeName, shape));
            case "long" -> MAPPER.getNodeFactory().numberNode(number(reader, shapeName, shape));
            default -> throw new IllegalStateException(shapeName + " is a " + type + ", which this does not read");
        };
    }

    private static ArrayNode list(XMLStreamReader reader, JsonNode shape) throws XMLStreamException {
        String element = reader.getLocalName();
        String item = JsonNodes.asText(shape.path("element"));
        ArrayNode read = MAPPER.createArrayNode();
        while (reader.nextTag() == XMLStreamReader.START_ELEMENT) {
            if (read.size() == JsonNodes.asInt(shape.path("max"), Integer.MAX_VALUE)) {
                throw unexpected(reader, "d", " No child element is expected at this point.");
            }
            if (!item.equals(reader.getLocalName())) {
                throw unexpected(reader, "a", " One of '{" + item + "}' is expected.");
            }
            read.add(value(reader, JsonNodes.asText(shape.path("member"))));
        }
        if (read.size() < JsonNodes.asInt(shape.path("min"), 0)) {
            throw incomplete(reader, element, item);
        }
        return read;
    }

    private static String text(XMLStreamReader reader, String shapeName, JsonNode shape) throws XMLStreamException {
        String text = elementText(reader);
        int length = text.codePointCount(0, text.length());
        if (length < JsonNodes.asInt(shape.path("min"), 0)) {
            throw facet(reader, "minLength", text, " with length = '" + length + "'", shape.path("min"), shapeName);
        }
        if (length > JsonNodes.asInt(shape.path("max"), Integer.MAX_VALUE)) {
            throw facet(reader, "maxLength", text, " with length = '" + length + "'", shape.path("max"), shapeName);
        }
        String pattern = JsonNodes.asText(shape.path("pattern"), "");
        if (!pattern.isEmpty() && !pattern.contains(JAVA_ONLY_CLASS) && !Pattern.matches(pattern, text)) {
            throw facet(reader, "pattern", text, "", shape.path("pattern"), shapeName);
        }
        if (shape.has("enum")) {
            List<String> values = StreamSupport.stream(shape.path("enum").spliterator(), false)
                    .map(JsonNodes::asText).toList();
            if (!values.contains(text)) {
                throw invalidXml(reader, "cvc-enumeration-valid: Value '" + text + "' is not facet-valid with respect "
                        + "to enumeration '" + values + "'. It must be a value from the enumeration.");
            }
        }
        return text;
    }

    /** The text of the open element, read event by event so that the reader is left at its closing tag. */
    private static String elementText(XMLStreamReader reader) throws XMLStreamException {
        StringBuilder text = new StringBuilder();
        while (reader.next() != XMLStreamReader.END_ELEMENT) {
            if (reader.isStartElement()) {
                throw unexpected(reader, "a", "");
            }
            if (reader.isCharacters() || reader.getEventType() == XMLStreamReader.CDATA) {
                text.append(reader.getText());
            }
        }
        return text.toString();
    }

    private static long number(XMLStreamReader reader, String shapeName, JsonNode shape) throws XMLStreamException {
        String text = elementText(reader).strip();
        long number;
        try {
            number = Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw invalidXml(reader, "cvc-datatype-valid.1.2.1: '" + text + "' is not a valid value for 'long'.");
        }
        if (shape.has("min") && number < JsonNodes.asLong(shape.path("min"), 0L)) {
            throw facet(reader, "minInclusive", text, "", shape.path("min"), shapeName);
        }
        return number;
    }

    private static JsonNode shape(String name) {
        return MODEL.path("shapes").path(name);
    }

    private static AwsException facet(XMLStreamReader reader, String facet, String value, String measured,
                                      JsonNode limit, String shapeName) {
        return invalidXml(reader, "cvc-" + facet + "-valid: Value '" + value + "'" + measured
                + " is not facet-valid with respect to " + facet + " '" + JsonNodes.asText(limit) + "' for type '"
                + shapeName + "'.");
    }

    private static AwsException unexpected(XMLStreamReader reader, String rule, String expected) {
        String element = reader.getLocalName();
        // The schema validation reports where the tag ends, the reader where it starts.
        return invalidXml(reader, reader.getLocation().getColumnNumber() + element.length() + 2,
                "cvc-complex-type.2.4." + rule + ": Invalid content was found starting with element '" + element + "'."
                        + expected);
    }

    private static AwsException incomplete(XMLStreamReader reader, String element, String missing) {
        return invalidXml(reader, "cvc-complex-type.2.4.b: The content of element '" + element
                + "' is not complete. One of '{" + missing + "}' is expected.");
    }

    private static AwsException invalidXml(XMLStreamReader reader, String problem) {
        return invalidXml(reader, reader.getLocation().getColumnNumber(), problem);
    }

    private static AwsException invalidXml(XMLStreamReader reader, int column, String problem) {
        return invalidInput("Invalid XML ; javax.xml.stream.XMLStreamException: org.xml.sax.SAXParseException; "
                + "lineNumber: " + reader.getLocation().getLineNumber() + "; columnNumber: " + column + "; " + problem);
    }
}
