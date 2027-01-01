package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Reads the Input of a universal target, or the Parameters of a Step Functions task, as Jackson reads the request
 * classes of the AWS SDK for Java, which is how AWS reads it: in document order, the first value that does not read
 * being the failure. The members are named as the SDK names them.
 */
public final class SdkRequestReader {

    /**
     * The service that reads the request. Scheduler words two failures in its own way and takes no streamed member.
     * Step Functions names the nearest member for one it does not know, and gives a text or blob member the JSON text
     * of an object or an array.
     */
    public enum Reader {
        EVENTBRIDGE_V2, SCHEDULER, STEP_FUNCTIONS
    }

    /** A value that does not read, in Jackson's words, with the reference chain that leads to it. */
    public static final class UnreadableException extends RuntimeException {

        private final String referenceChain;

        private UnreadableException(String message, String referenceChain) {
            super(message);
            this.referenceChain = referenceChain;
        }

        public String referenceChain() {
            return referenceChain;
        }
    }

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final int MAX_DESCRIBED_PROPERTIES = 1000;
    private static final int MAX_SUGGESTED_DISTANCE = 5;

    private final Reader reader;
    private final String service;
    private final String action;
    private final JsonNode shapes;

    private SdkRequestReader(Reader reader, String service, String action, JsonNode shapes) {
        this.reader = reader;
        this.service = service;
        this.action = action;
        this.shapes = shapes;
    }

    /**
     * The request {@code input} gives for {@code action} of {@code service}, without its null members. An input that is
     * not an object gives an empty request.
     *
     * @throws UnreadableException the first value that does not read
     */
    public static ObjectNode read(Reader reader, String service, String action, JsonNode input) {
        if (!input.isObject()) {
            return NODES.objectNode();
        }
        JsonNode model = SdkModels.service(service)
                .orElseThrow(() -> new IllegalArgumentException("No request model for " + service));
        JsonNode operation = model.path("operations").path(action);
        String requestName = operation.path("sdkName").stringValue(SdkModels.operationName(action)) + "Request";
        SdkRequestReader request = new SdkRequestReader(reader, service, action, model.path("shapes"));
        return request.structure(model.path("shapes").path(operation.path("input").stringValue("")),
                request.className(requestName), input, "");
    }

    private String className(String shapeName) {
        return "software.amazon.awssdk.services." + service + ".model." + shapeName + "$BuilderImpl";
    }

    private ObjectNode structure(JsonNode shape, String className, JsonNode value, String chain) {
        Map<String, String> modelNames = SdkJsonRequest.modelNames(shape);
        ObjectNode read = NODES.objectNode();
        for (Map.Entry<String, JsonNode> given : value.properties()) {
            String name = given.getKey();
            String memberChain = link(chain, className + "[\"" + name + "\"]");
            JsonNode member = shape.path("members").path(modelNames.getOrDefault(name, ""));
            boolean streamed = member.path("streaming").asBoolean(false);
            if (reader == Reader.SCHEDULER && (member.isMissingNode() || streamed)) {
                throw unreadable("The field '" + name + "' is not supported by api '" + action
                        + "' for the service 'aws-sdk:" + service + "'", memberChain);
            }
            if (member.isMissingNode() && reader == Reader.STEP_FUNCTIONS) {
                throw unreadable("The field \"" + name + "\" is not supported by Step Functions"
                        + suggestion(name, names(shape)), memberChain);
            }
            if (member.isMissingNode()) {
                throw unreadable("Unrecognized field \"" + name + "\" (class " + className
                        + "), not marked as ignorable" + knownProperties(shape), memberChain);
            }
            JsonNode memberValue = given.getValue();
            JsonNode readValue = streamed && !memberValue.isNull()
                    ? NODES.stringNode(memberValue.toString())
                    : value(member.path("shape").stringValue(), name, memberValue, memberChain);
            if (!readValue.isNull()) {
                read.set(name, readValue);
            }
        }
        return read;
    }

    private JsonNode value(String shapeName, String field, JsonNode value, String chain) {
        if (value.isNull()) {
            return value;
        }
        JsonNode shape = shapes.path(shapeName);
        return switch (type(shapeName)) {
            case "string", "blob" -> reader == Reader.STEP_FUNCTIONS && value.isContainer()
                    ? NODES.stringNode(value.toString())
                    : required(value.isString(), field, "a STRING", value, chain);
            case "integer" -> integer(field, value, chain);
            case "long" -> longInteger(field, value, chain);
            case "double" -> required(value.isNumber(), field, "a NUMBER", value, chain);
            case "float" -> floating(value, chain);
            case "boolean" -> bool(value, chain);
            case "timestamp" -> timestamp(field, value, chain);
            case "list" -> list(shape, value, chain);
            case "map" -> map(shape, field, value, chain);
            default -> shape.path("document").asBoolean(false) ? value : nested(shapeName, shape, value, chain);
        };
    }

    private String type(String shapeName) {
        return shapes.path(shapeName).path("type").stringValue(shapeName);
    }

    private static JsonNode required(boolean reads, String field, String expected, JsonNode value, String chain) {
        if (!reads) {
            throw unreadable("The value for the field '" + field + "' must be " + expected, chain);
        }
        return value;
    }

    private static JsonNode integer(String field, JsonNode value, String chain) {
        required(value.isIntegralNumber(), field, "an INTEGER", value, chain);
        if (!JsonNodes.canConvertToInt(value)) {
            throw outOfRange("int", Integer.MIN_VALUE, Integer.MAX_VALUE, value, chain);
        }
        return value;
    }

    private static JsonNode longInteger(String field, JsonNode value, String chain) {
        required(value.isIntegralNumber(), field, "a LONG INTEGER", value, chain);
        if (!JsonNodes.canConvertToLong(value)) {
            throw outOfRange("long", Long.MIN_VALUE, Long.MAX_VALUE, value, chain);
        }
        return value;
    }

    private static UnreadableException outOfRange(String type, long min, long max, JsonNode value, String chain) {
        return unreadable("Numeric value (" + value + ") out of range of " + type + " (" + min + " - " + max + ")",
                chain);
    }

    private static JsonNode floating(JsonNode value, String chain) {
        if (value.isNumber()) {
            return value;
        }
        if (!value.isString()) {
            throw cannotDeserialize("java.lang.Float", value, chain);
        }
        String text = value.stringValue().strip();
        try {
            return text.isEmpty() ? NODES.nullNode() : NODES.numberNode(Float.parseFloat(text));
        } catch (NumberFormatException e) {
            throw unreadable("Cannot deserialize value of type `java.lang.Float` from String \"" + text
                    + "\": not a valid `Float` value", chain);
        }
    }

    private static JsonNode bool(JsonNode value, String chain) {
        if (value.isBoolean()) {
            return value;
        }
        if (value.isIntegralNumber()) {
            return NODES.booleanNode(value.bigIntegerValue().signum() != 0);
        }
        if (!value.isString()) {
            throw cannotDeserialize("java.lang.Boolean", value, chain);
        }
        String text = value.stringValue().strip();
        return switch (text) {
            case "" -> NODES.nullNode();
            case "true", "True", "TRUE" -> NODES.booleanNode(true);
            case "false", "False", "FALSE" -> NODES.booleanNode(false);
            default -> throw unreadable("Cannot deserialize value of type `java.lang.Boolean` from String \"" + text
                    + "\": only \"true\" or \"false\" recognized", chain);
        };
    }

    private static JsonNode timestamp(String field, JsonNode value, String chain) {
        required(value.isString(), field, "a TIMESTAMP STRING", value, chain);
        try {
            OffsetDateTime.parse(value.stringValue());
            return value;
        } catch (DateTimeParseException e) {
            throw unreadable("The value for the field '" + field + "' could not be parsed as a TIMESTAMP STRING",
                    chain);
        }
    }

    private JsonNode nested(String shapeName, JsonNode shape, JsonNode value, String chain) {
        String className = className(shapeName);
        if (value.isObject()) {
            return structure(shape, className, value, chain);
        }
        if (value.isArray()) {
            throw cannotDeserialize(className, value, chain);
        }
        if (isBlankText(value)) {
            throw unreadable("Cannot coerce empty String (\"\") to `" + className
                    + "` value (but could if coercion was enabled using `CoercionConfig`)", chain);
        }
        throw cannotConstruct(className, value, chain);
    }

    private JsonNode map(JsonNode shape, String field, JsonNode value, String chain) {
        if (isBlankText(value)) {
            throw blankTextToElement("java.util.LinkedHashMap", chain);
        }
        if (value.isString() && reader == Reader.EVENTBRIDGE_V2) {
            throw cannotConstruct("java.util.LinkedHashMap", value, chain);
        }
        required(value.isObject(), field, "an OBJECT but was " + token(value), value, chain);
        String valueShape = shape.path("value").stringValue();
        ObjectNode read = NODES.objectNode();
        for (Map.Entry<String, JsonNode> entry : value.properties()) {
            JsonNode entryValue = value(valueShape, entry.getKey(), entry.getValue(),
                    link(chain, "java.util.LinkedHashMap[\"" + entry.getKey() + "\"]"));
            if (!entryValue.isNull()) {
                read.set(entry.getKey(), entryValue);
            }
        }
        return read;
    }

    private JsonNode list(JsonNode shape, JsonNode value, String chain) {
        String elementShape = shape.path("member").stringValue();
        if (value.isString() && "string".equals(type(elementShape))) {
            throw isBlankText(value) ? blankTextToElement("java.util.ArrayList", chain)
                    : cannotConstruct("java.util.ArrayList", value, chain);
        }
        if (!value.isArray()) {
            throw cannotDeserialize("java.util.ArrayList<" + javaType(elementShape) + ">", value, chain);
        }
        ArrayNode read = NODES.arrayNode();
        for (int i = 0; i < value.size(); i++) {
            read.add(value(elementShape, "null", value.get(i), link(chain, "java.util.ArrayList[" + i + "]")));
        }
        if ("blob".equals(type(elementShape)) && read.valueStream().anyMatch(JsonNode::isNull)) {
            throw unreadable("byteBuffer must not be null.", chain);
        }
        return read;
    }

    private String javaType(String shapeName) {
        JsonNode shape = shapes.path(shapeName);
        return switch (type(shapeName)) {
            case "string" -> "java.lang.String";
            case "blob" -> "java.nio.ByteBuffer";
            case "integer" -> "java.lang.Integer";
            case "long" -> "java.lang.Long";
            case "double" -> "java.lang.Double";
            case "float" -> "java.lang.Float";
            case "boolean" -> "java.lang.Boolean";
            case "timestamp" -> "java.time.Instant";
            case "list" -> "java.util.Collection<" + javaType(shape.path("member").stringValue()) + ">";
            case "map" -> "java.util.Map<java.lang.String," + javaType(shape.path("value").stringValue()) + ">";
            default -> shape.path("document").asBoolean(false) ? "software.amazon.awssdk.core.document.Document"
                    : className(shapeName);
        };
    }

    private static UnreadableException cannotDeserialize(String type, JsonNode value, String chain) {
        return unreadable("Cannot deserialize value of type `" + type + "` from " + kind(value)
                + " value (token `JsonToken." + token(value) + "`)", chain);
    }

    private static UnreadableException cannotConstruct(String type, JsonNode value, String chain) {
        String constructor;
        String source;
        if (value.isString()) {
            constructor = "String";
            source = "String value ('" + value.stringValue() + "')";
        } else if (value.isBoolean()) {
            constructor = "boolean/Boolean";
            source = "boolean value (" + value + ")";
        } else {
            constructor = value.isIntegralNumber() ? "int/Int" : "double/Double";
            source = "Number value (" + value + ")";
        }
        return unreadable("Cannot construct instance of `" + type + "` (although at least one Creator exists): no "
                + constructor + "-argument constructor/factory method to deserialize from " + source, chain);
    }

    private static UnreadableException blankTextToElement(String type, String chain) {
        return unreadable("Cannot coerce empty String (\"\") to element of `" + type
                + "` (but could if coercion was enabled using `CoercionConfig`)", chain);
    }

    private static boolean isBlankText(JsonNode value) {
        return value.isString() && value.stringValue().isBlank();
    }

    private static String kind(JsonNode value) {
        return switch (token(value)) {
            case "VALUE_STRING" -> "String";
            case "VALUE_NUMBER_INT" -> "Integer";
            case "VALUE_NUMBER_FLOAT" -> "Floating-point";
            case "START_OBJECT" -> "Object";
            case "START_ARRAY" -> "Array";
            default -> "Boolean";
        };
    }

    private static String token(JsonNode value) {
        if (value.isArray()) {
            return "START_ARRAY";
        }
        if (value.isObject()) {
            return "START_OBJECT";
        }
        if (value.isString()) {
            return "VALUE_STRING";
        }
        if (value.isNumber()) {
            return value.isIntegralNumber() ? "VALUE_NUMBER_INT" : "VALUE_NUMBER_FLOAT";
        }
        return value.booleanValue() ? "VALUE_TRUE" : "VALUE_FALSE";
    }

    /** Jackson lists the properties in the order the JVM gives the methods, which no model holds. */
    private static String knownProperties(JsonNode shape) {
        List<String> names = names(shape);
        if (names.size() == 1) {
            return " (one known property: \"" + names.getFirst() + "\")";
        }
        StringBuilder text = new StringBuilder(" (" + names.size() + " known properties: ");
        for (int i = 0; i < names.size(); i++) {
            text.append(i == 0 ? "" : ", ").append('"').append(names.get(i)).append('"');
            if (MAX_DESCRIBED_PROPERTIES < text.length()) {
                text.append(" [truncated]");
                break;
            }
        }
        return text.append(")").toString();
    }

    private static List<String> names(JsonNode shape) {
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, JsonNode> member : shape.path("members").properties()) {
            names.add(member.getValue().path("sdkName").stringValue(member.getKey()));
            member.getValue().path("sdkAliases").forEach(alias -> names.add(alias.stringValue()));
        }
        return names;
    }

    private static String suggestion(String name, List<String> names) {
        String nearest = null;
        int least = MAX_SUGGESTED_DISTANCE + 1;
        for (String candidate : names) {
            if (Math.abs(name.length() - candidate.length()) >= least) {
                continue;
            }
            int distance = distance(name, candidate);
            if (distance < least) {
                nearest = candidate;
                least = distance;
            }
        }
        return nearest == null ? "" : ". Did you mean '" + nearest + "'?";
    }

    /** The Levenshtein distance. */
    private static int distance(String from, String to) {
        int[] previous = IntStream.rangeClosed(0, to.length()).toArray();
        for (int i = 1; i <= from.length(); i++) {
            int[] current = new int[to.length() + 1];
            current[0] = i;
            for (int j = 1; j <= to.length(); j++) {
                int substituted = previous[j - 1] + (from.charAt(i - 1) == to.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substituted, Math.min(previous[j], current[j - 1]) + 1);
            }
            previous = current;
        }
        return previous[to.length()];
    }

    private static String link(String chain, String reference) {
        return chain.isEmpty() ? reference : chain + "->" + reference;
    }

    private static UnreadableException unreadable(String message, String chain) {
        return new UnreadableException(message, chain);
    }
}
