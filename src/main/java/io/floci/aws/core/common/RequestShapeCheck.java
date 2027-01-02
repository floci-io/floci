package io.floci.aws.core.common;

import io.floci.aws.core.common.RequestShapeModel.Shape;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * Walks a request value against a {@link RequestShapeModel} as AWS's JSON deserializers read a body,
 * before an operation validates anything, and refuses the first member of the wrong JSON type. The
 * walk is the same for every service: a JSON null is an absent member (a null list element is left
 * to the operation), a member the model does not know is skipped, a structure's values are read as
 * members and a list's or a map's as elements, and a boolean also reads from "true" or "false" in
 * any case. What a service's deserializer says at each point is its {@link Messages}. They also say
 * how it names a scalar of the wrong kind, by its JSON token ({@code NUMBER_VALUE},
 * {@code TRUE_VALUE}, ...) unless the service gives it another name, and whether it reads a
 * structure's members and a map's entries in body order or in name order, which decides the value
 * reported when several are wrong. A list is always read in its own order. A service that checks
 * whole request bodies holds its model and messages in an {@link Operations}.
 */
public final class RequestShapeCheck {

    private static final Logger LOG = Logger.getLogger(RequestShapeCheck.class);

    /** A message that depends on whether the value was read as a member or as an element. */
    public record ByPosition(String member, String element) {

        public static ByPosition same(String message) {
            return new ByPosition(message, message);
        }

        String at(boolean asMember) {
            return asMember ? member : element;
        }
    }

    /**
     * One deserializer's wording, as measured on its service. A null message is answered with the
     * error code alone.
     *
     * @param errorCode          the exception every mismatch answers with, as HTTP 400
     * @param objectNotExpected  an object where a list or a scalar is expected
     * @param listNotExpected    a list where a structure, a map or a scalar is expected
     * @param scalarForStructure a scalar where a structure is expected
     * @param scalarForList      a scalar where a list is expected
     * @param scalarForMap       a scalar where a map is expected
     * @param conversion         a scalar of the wrong kind, formatted with its name (its token, or its
     *                           {@code scalarNames} entry) and the target type ({@code String},
     *                           {@code Integer}, {@code Long}, {@code Double}, {@code Date},
     *                           {@code Boolean}, {@code Blob})
     * @param decimalToken       whether a non-integral number is {@code DECIMAL_VALUE} rather than
     *                           {@code NUMBER_VALUE}
     * @param invalidBoolean     text other than true or false where a boolean is expected
     * @param blobNotText        a scalar that is not text where a blob is expected, or null to word
     *                           it as {@code conversion} does
     * @param scalarTypes        the scalar shape types the service was measured on; a value of any
     *                           other scalar type passes unchecked
     * @param scalarNames        how a scalar of the wrong kind is named in a conversion message, keyed
     *                           by its JSON token ({@code NUMBER_VALUE}, {@code DECIMAL_VALUE},
     *                           {@code TRUE_VALUE}, {@code FALSE_VALUE}, {@code STRING_VALUE}); a
     *                           token the map leaves out is named by itself
     * @param conversionByType   a conversion wording per scalar shape type, such as {@code double},
     *                           used in place of {@code conversion} for that type and formatted the
     *                           same way, with the name and then the target; a wording may leave the
     *                           target out
     * @param sortedMembers      whether a structure's members and a map's entries are read in name
     *                           order (Java {@code String} order) rather than body order, so that the
     *                           first bad value by name is reported
     * @param blobText           checks a blob sent as text, throws to refuse it, and returns the text the
     *                           service reads in its place
     */
    public record Messages(String errorCode, String objectNotExpected, String listNotExpected,
                           ByPosition scalarForStructure, ByPosition scalarForList, ByPosition scalarForMap,
                           String conversion, boolean decimalToken, String invalidBoolean, String blobNotText,
                           Set<String> scalarTypes, Map<String, String> scalarNames,
                           Map<String, String> conversionByType, boolean sortedMembers, UnaryOperator<String> blobText) {

        public Messages(String errorCode, String objectNotExpected, String listNotExpected,
                        ByPosition scalarForStructure, ByPosition scalarForList, ByPosition scalarForMap,
                        String conversion, boolean decimalToken, String invalidBoolean, String blobNotText,
                        Set<String> scalarTypes, Map<String, String> scalarNames,
                        Map<String, String> conversionByType, boolean sortedMembers) {
            this(errorCode, objectNotExpected, listNotExpected, scalarForStructure, scalarForList, scalarForMap,
                    conversion, decimalToken, invalidBoolean, blobNotText, scalarTypes, scalarNames, conversionByType,
                    sortedMembers, UnaryOperator.identity());
        }

        public Messages(String errorCode, String objectNotExpected, String listNotExpected,
                        ByPosition scalarForStructure, ByPosition scalarForList, ByPosition scalarForMap,
                        String conversion, boolean decimalToken, String invalidBoolean, String blobNotText,
                        Set<String> scalarTypes) {
            this(errorCode, objectNotExpected, listNotExpected, scalarForStructure, scalarForList, scalarForMap,
                    conversion, decimalToken, invalidBoolean, blobNotText, scalarTypes, Map.of(), Map.of(), false);
        }

        /**
         * DynamoDB's deserializer wording, as measured on DynamoDB, checking {@code scalarTypes}, with no
         * wording of its own for a boolean or a blob: what a JSON service whose own answers have not been
         * measured is given.
         */
        public static Messages dynamoDbWording(Set<String> scalarTypes) {
            return dynamoDbWording(scalarTypes, null, null, UnaryOperator.identity());
        }

        /**
         * DynamoDB's deserializer wording, as measured on DynamoDB, checking {@code scalarTypes}, with
         * {@code invalidBoolean}, {@code blobNotText} and {@code blobText} as {@link Messages} describes them.
         */
        public static Messages dynamoDbWording(Set<String> scalarTypes, String invalidBoolean, String blobNotText,
                                               UnaryOperator<String> blobText) {
            ByPosition scalarForContainer = new ByPosition("Unexpected field type", "UnknownError");
            return new Messages("SerializationException", "Start of structure or map found where not expected",
                    "UnknownError", new ByPosition("Unexpected field type", "Unexpected value type in payload"),
                    scalarForContainer, scalarForContainer, "%s cannot be converted to %s", true, invalidBoolean,
                    blobNotText, scalarTypes, Map.of(), Map.of(), false, blobText);
        }
    }

    /**
     * One service's request bodies: its vendored model, loaded on first use, and its {@link Messages}.
     * A body is walked against the input shape of the operation it was sent to. An operation the model
     * does not know is a wiring defect in Floci, so it is logged and answered as AWS answers a fault,
     * a 500 {@code InternalFailure}.
     */
    public static final class Operations {

        private final String resourceName;
        private final String description;
        private final Messages messages;
        private volatile RequestShapeModel model;

        /**
         * @param resourceName the vendored model on the classpath, such as
         *                     {@code aws/sesv2-request-shapes.json}
         * @param description  names the model in a failure to load it
         * @param messages     the service's deserializer wording
         */
        public Operations(String resourceName, String description, Messages messages) {
            this.resourceName = resourceName;
            this.description = description;
            this.messages = messages;
        }

        /** Checks {@code request} against the input shape of {@code operation} in the vendored model. */
        public void check(String operation, JsonNode request) {
            check(model(), operation, request);
        }

        /** Checks {@code request} against the input shape of {@code operation} in {@code model}. */
        public void check(RequestShapeModel model, String operation, JsonNode request) {
            String input = model.operations().get(operation);
            if (input == null) {
                LOG.errorv("No input shape for operation {0} in {1}", operation, resourceName);
                throw new AwsException("InternalFailure",
                        "The request processing has failed because of an unknown error.", 500);
            }
            RequestShapeCheck.check(model, input, request, messages);
        }

        /**
         * Checks {@code request} against the input shape of {@code operation} where the vendored model has the
         * operation, and passes it where it does not: a handler answers an operation its service does not have itself,
         * as one it does not support.
         */
        public void checkKnown(String operation, JsonNode request) {
            RequestShapeModel loaded = model();
            String input = loaded.operations().get(operation);
            if (input != null) {
                RequestShapeCheck.check(loaded, input, request, messages);
            }
        }

        private RequestShapeModel model() {
            RequestShapeModel loaded = model;
            if (loaded == null) {
                synchronized (this) {
                    loaded = model;
                    if (loaded == null) {
                        loaded = RequestShapeModel.load(resourceName, description);
                        model = loaded;
                    }
                }
            }
            return loaded;
        }
    }

    /**
     * The wording of a JSON deserializer whose own has not been measured, which checks a boolean member's scalar alone:
     * a {@code SerializationException} naming the JSON token it could not convert, as KMS's JSON 1.1 deserializer was
     * measured to word a number, a list and a structure given for a boolean ("NUMBER_VALUE can not be converted to a
     * Boolean", {@link JsonBooleanCoercion#fromJson}) and as the REST JSON deserializers of API Gateway and SES v2 were
     * measured to answer. A structure, list or map of the wrong kind is refused too; any other scalar is left to the
     * operation. A service using it says so in its documentation as Floci's reading.
     */
    public static final Messages UNMEASURED_WORDING = new Messages(
            "SerializationException",
            "Start of structure or map found where not expected.",
            "Start of list found where not expected",
            ByPosition.same("Expected null"),
            ByPosition.same("Expected list or null"),
            ByPosition.same("Expected map or null"),
            "%s can not be converted to a %s",
            false,
            null,
            null,
            Set.of("boolean"));

    private static final Map<String, String> TARGETS = Map.of("string", "String", "integer", "Integer",
            "long", "Long", "double", "Double", "timestamp", "Date", "boolean", "Boolean", "blob", "Blob");

    private RequestShapeCheck() {
    }

    /** Checks {@code value}, read as a member, against the shape {@code shapeName} of {@code model}. */
    public static void check(RequestShapeModel model, String shapeName, JsonNode value, Messages messages) {
        checkValue(model, model.shapes().get(shapeName), value, true, messages);
    }

    private static JsonNode checkValue(RequestShapeModel model, Shape shape, JsonNode value, boolean member,
                                       Messages messages) {
        if (value == null || value.isNull()) {
            return value;
        }
        switch (shape.type()) {
            case "structure" -> checkStructure(model, shape, value, member, messages);
            case "list" -> checkList(model, shape, value, member, messages);
            case "map" -> checkMap(model, shape, value, member, messages);
            default -> {
                return checkScalar(shape.type(), value, messages);
            }
        }
        return value;
    }

    private static void checkStructure(RequestShapeModel model, Shape shape, JsonNode value, boolean member,
                                       Messages messages) {
        if (value.isArray()) {
            throw refusal(messages, messages.listNotExpected());
        }
        if (!(value instanceof ObjectNode object)) {
            throw refusal(messages, messages.scalarForStructure().at(member));
        }
        for (Map.Entry<String, JsonNode> field : fields(object, messages)) {
            String memberShape = shape.members().get(field.getKey());
            if (memberShape != null) {
                keep(object, field, checkValue(model, model.shapes().get(memberShape), field.getValue(), true, messages));
            }
        }
    }

    /** An object's fields, in body order or, with {@code sortedMembers}, in name order. */
    private static Iterable<Map.Entry<String, JsonNode>> fields(JsonNode value, Messages messages) {
        if (!messages.sortedMembers()) {
            return value.properties();
        }
        Map<String, JsonNode> byName = new TreeMap<>();
        for (Map.Entry<String, JsonNode> field : value.properties()) {
            byName.put(field.getKey(), field.getValue());
        }
        return byName.entrySet();
    }

    private static void checkList(RequestShapeModel model, Shape shape, JsonNode value, boolean member,
                                  Messages messages) {
        if (value.isObject()) {
            throw refusal(messages, messages.objectNotExpected());
        }
        if (!(value instanceof ArrayNode array)) {
            throw refusal(messages, messages.scalarForList().at(member));
        }
        checkElements(model, shape, array, messages);
    }

    private static void checkMap(RequestShapeModel model, Shape shape, JsonNode value, boolean member,
                                 Messages messages) {
        if (value.isArray()) {
            throw refusal(messages, messages.listNotExpected());
        }
        if (!(value instanceof ObjectNode object)) {
            throw refusal(messages, messages.scalarForMap().at(member));
        }
        Shape element = model.shapes().get(shape.element());
        for (Map.Entry<String, JsonNode> entry : fields(object, messages)) {
            keep(object, entry, checkValue(model, element, entry.getValue(), false, messages));
        }
    }

    private static void keep(ObjectNode object, Map.Entry<String, JsonNode> field, JsonNode read) {
        if (read != field.getValue()) {
            object.set(field.getKey(), read);
        }
    }

    private static void checkElements(RequestShapeModel model, Shape shape, ArrayNode array, Messages messages) {
        Shape element = model.shapes().get(shape.element());
        for (int i = 0; i < array.size(); i++) {
            JsonNode item = array.get(i);
            JsonNode read = checkValue(model, element, item, false, messages);
            if (read != item) {
                array.set(i, read);
            }
        }
    }

    private static JsonNode checkScalar(String type, JsonNode value, Messages messages) {
        if (!messages.scalarTypes().contains(type)) {
            return value;
        }
        if (value.isObject()) {
            throw refusal(messages, messages.objectNotExpected());
        }
        if (value.isArray()) {
            throw refusal(messages, messages.listNotExpected());
        }
        switch (type) {
            case "string" -> requireToken(value.isString(), value, type, messages);
            case "integer", "long", "double", "timestamp" -> requireToken(value.isNumber(), value, type, messages);
            case "boolean" -> checkBoolean(value, messages);
            case "blob" -> {
                return checkBlob(value, messages);
            }
            default -> {
            }
        }
        return value;
    }

    private static void checkBoolean(JsonNode value, Messages messages) {
        if (value.isString()) {
            String text = value.stringValue(null);
            if (!"true".equalsIgnoreCase(text) && !"false".equalsIgnoreCase(text)) {
                throw refusal(messages, messages.invalidBoolean());
            }
            return;
        }
        requireToken(value.isBoolean(), value, "boolean", messages);
    }

    private static JsonNode checkBlob(JsonNode value, Messages messages) {
        if (value.isString()) {
            String text = value.stringValue(null);
            String read = messages.blobText().apply(text);
            return read.equals(text) ? value : StringNode.valueOf(read);
        }
        if (!value.isBinary() && messages.blobNotText() != null) {
            throw refusal(messages, messages.blobNotText());
        }
        requireToken(value.isBinary(), value, "blob", messages);
        return value;
    }

    private static void requireToken(boolean accepted, JsonNode value, String type, Messages messages) {
        if (!accepted) {
            String token = token(value, messages);
            String format = messages.conversionByType().getOrDefault(type, messages.conversion());
            throw refusal(messages, format.formatted(messages.scalarNames().getOrDefault(token, token),
                    TARGETS.get(type)));
        }
    }

    private static String token(JsonNode value, Messages messages) {
        if (value.isNumber()) {
            return messages.decimalToken() && !value.isIntegralNumber() ? "DECIMAL_VALUE" : "NUMBER_VALUE";
        }
        if (value.isBoolean()) {
            return value.booleanValue() ? "TRUE_VALUE" : "FALSE_VALUE";
        }
        return "STRING_VALUE";
    }

    private static AwsException refusal(Messages messages, String message) {
        return new AwsException(messages.errorCode(), message, 400);
    }
}
