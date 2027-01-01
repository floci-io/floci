package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.core.common.RequestShapeCheck.ByPosition;
import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.core.common.RequestShapeModel.Shape;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.function.UnaryOperator;

/**
 * Rejects a DynamoDB request member of the wrong JSON type, or a binary value DynamoDB cannot read as
 * Base64, with the SerializationException DynamoDB answers before it runs the operation. The input
 * shapes come from the vendored
 * {@code aws/dynamodb-request-shapes.json}, generated from botocore's DynamoDB model by
 * {@code tools/aws/regen_dynamodb_shapes.py}, and are walked by {@link RequestShapeCheck}.
 *
 * <p>AWS reads the body in order and reports the first bad member, without naming it.
 */
public final class DynamoDbRequestShapes {

    static final String RESOURCE_NAME = "aws/dynamodb-request-shapes.json";

    private static final String UNKNOWN_ERROR = "UnknownError";
    private static final String SEARCH_VECTORS = "SearchVectors";
    private static final String ATTRIBUTE_VALUE = "AttributeValue";
    private static final String TABLE_CREATION_PARAMETERS = "TableCreationParameters";
    // How the SearchVectors frontend names the type a null required member should have had.
    private static final Map<String, String> SEARCH_VECTORS_TYPE_NAMES = Map.of(
            "string", "a string", "list", "a sequence", "integer", "i32");
    private static final JsonFactory JSON = JsonFactory.builder()
            .build();
    private static final ByPosition SCALAR_FOR_CONTAINER = new ByPosition("Unexpected field type", UNKNOWN_ERROR);

    private static final RequestShapeCheck.Messages MESSAGES =
            messages(DynamoDbAttributeValueValidator::requireBase64Text);
    private static final RequestShapeCheck.Messages PADDED_MESSAGES =
            messages(DynamoDbAttributeValueValidator::padBase64Text);
    // These calls refuse a binary value that lacks its Base64 padding. The others read it padded.
    private static final Set<String> PADDING_REQUIRED =
            Set.of("BatchWriteItem", "ExecuteStatement", "BatchExecuteStatement", "ExecuteTransaction");

    private static final String STREAMS_RESOURCE = "aws/dynamodbstreams-request-shapes.json";
    private static final RequestShapeCheck.Operations STREAMS = new RequestShapeCheck.Operations(
            STREAMS_RESOURCE, "DynamoDB Streams request shapes", MESSAGES);
    private static final RequestConstraintCheck STREAMS_CONSTRAINTS = RequestConstraintCheck.load(
            STREAMS_RESOURCE, "DynamoDB Streams request constraints",
            RequestConstraintCheck.standardMessages("ValidationException"), RequestConstraintCheck.ViolationOrder.STANDARD,
            null, Violations.WITHOUT_VALUES);
    // The order AWS lists their violations in.
    private static final List<String> SHARD_ITERATOR_MEMBERS = List.of("SequenceNumber", "ShardIteratorType", "ShardId");

    private static final class Holder {
        static final RequestShapeModel MODEL = RequestShapeModel.load(RESOURCE_NAME, "DynamoDB request shapes");
    }

    private DynamoDbRequestShapes() {
    }

    private static RequestShapeCheck.Messages messages(UnaryOperator<String> blobText) {
        return new RequestShapeCheck.Messages(
                "SerializationException",
                "Start of structure or map found where not expected",
                UNKNOWN_ERROR,
                new ByPosition("Unexpected field type", "Unexpected value type in payload"),
                SCALAR_FOR_CONTAINER,
                SCALAR_FOR_CONTAINER,
                "%s cannot be converted to %s",
                true,
                "Unexpected token received from parser",
                "only base-64-encoded strings are convertible to bytes",
                Set.of("string", "integer", "long", "double", "timestamp", "boolean", "blob"),
                Map.of(),
                Map.of(),
                false,
                blobText);
    }

    /** Checks a DynamoDB request body against the input shape of {@code action}, if the model has one. */
    public static void check(String action, JsonNode request) {
        check(Holder.MODEL, action, request);
    }

    /** Checks a DynamoDB Streams request body against the input shape of {@code action}, if the model has one. */
    public static void checkStreams(String action, JsonNode request) {
        STREAMS.checkKnown(action, request);
    }

    /** Refuses a GetShardIterator request whose members break their constraints, every violation at once. */
    public static void checkShardIteratorConstraints(JsonNode request) {
        List<String> violations = STREAMS_CONSTRAINTS.violations("GetShardIterator", SHARD_ITERATOR_MEMBERS, request);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    static void check(RequestShapeModel model, String action, JsonNode request) {
        String input = model.operations().get(action);
        if (input == null) {
            return;
        }
        try {
            RequestShapeCheck.check(model, input, request, MESSAGES);
        } catch (AwsException refused) {
            if (PADDING_REQUIRED.contains(action) || !readPadded(model, input, request)) {
                throw refused;
            }
        }
    }

    // DynamoDB reads the body again with the missing padding added, and names the first refusal if that fails too.
    private static boolean readPadded(RequestShapeModel model, String input, JsonNode request) {
        try {
            RequestShapeCheck.check(model, input, request, PADDED_MESSAGES);
            return true;
        } catch (AwsException alsoRefused) {
            return false;
        }
    }

    /**
     * The request without the null members of its structures, which DynamoDB reads as absent. It keeps a null
     * list element, map value or attribute value type, and SearchVectors, which names the null member it refuses.
     */
    static JsonNode withoutNullMembers(String action, JsonNode request) {
        return rewritten(action, request, (structure, shape) -> holdsNullMember(structure),
                (structure, shape) -> dropNullMembers(structure));
    }

    /**
     * The request with every integer and long member as DynamoDB reads it, without a fraction and held to the range
     * of its type. SearchVectors refuses such a number.
     */
    static JsonNode withNumbersInRange(String action, JsonNode request) {
        return rewritten(action, request, DynamoDbRequestShapes::holdsNumberToConvert,
                DynamoDbRequestShapes::convertNumbers);
    }

    /** A rewritten copy of a request with a structure that needs it, or else the request itself. */
    private static JsonNode rewritten(String action, JsonNode request, BiPredicate<ObjectNode, Shape> needed,
                                      BiPredicate<ObjectNode, Shape> rewriter) {
        String input = Holder.MODEL.operations().get(action);
        if (input == null || SEARCH_VECTORS.equals(action) || !anyStructure(input, request, needed)) {
            return request;
        }
        JsonNode copy = request.deepCopy();
        anyStructure(input, copy, rewriter);
        return copy;
    }

    /** Visits the structures of a request, outermost first, until {@code visitor} answers true for one. */
    private static boolean anyStructure(String shapeName, JsonNode node, BiPredicate<ObjectNode, Shape> visitor) {
        if (!node.isContainer() || ATTRIBUTE_VALUE.equals(shapeName)) {
            return false;
        }
        Shape shape = Holder.MODEL.shapes().get(shapeName);
        if (shape.element() != null) {
            for (JsonNode element : node) {
                if (anyStructure(shape.element(), element, visitor)) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof ObjectNode structure && visitor.test(structure, shape)) {
            return true;
        }
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            String memberShape = shape.members().get(member.getKey());
            if (memberShape != null && anyStructure(memberShape, member.getValue(), visitor)) {
                return true;
            }
        }
        return false;
    }

    private static boolean holdsNullMember(ObjectNode structure) {
        for (JsonNode member : structure) {
            if (member.isNull()) {
                return true;
            }
        }
        return false;
    }

    private static boolean dropNullMembers(ObjectNode structure) {
        structure.properties().removeIf(member -> member.getValue().isNull());
        return false;
    }

    private static boolean holdsNumberToConvert(ObjectNode structure, Shape shape) {
        return structure.properties().stream()
                .anyMatch(member -> converted(shape, member) != member.getValue());
    }

    private static boolean convertNumbers(ObjectNode structure, Shape shape) {
        structure.properties().forEach(member -> member.setValue(converted(shape, member)));
        return false;
    }

    private static JsonNode converted(Shape shape, Map.Entry<String, JsonNode> member) {
        JsonNode value = member.getValue();
        String memberShape = value.isNumber() ? shape.members().get(member.getKey()) : null;
        if (memberShape == null) {
            return value;
        }
        return switch (Holder.MODEL.shapes().get(memberShape).type()) {
            case "integer" -> value.isIntegralNumber() && value.canConvertToInt() ? value
                    : IntNode.valueOf(Math.clamp(withoutFraction(value), Integer.MIN_VALUE, Integer.MAX_VALUE));
            case "long" -> value.isIntegralNumber() && value.canConvertToLong() ? value
                    : LongNode.valueOf(withoutFraction(value));
            default -> value;
        };
    }

    // A double would round the fraction of a decimal first. A number outside the long range becomes its closest end.
    private static long withoutFraction(JsonNode number) {
        return number.isBigDecimal() && JsonNodes.canConvertToLong(number)
                ? JsonNodes.longValue(number) : (long) JsonNodes.doubleValue(number);
    }

    /**
     * An ImportTable request without the table parameters an import does not have, such as LocalSecondaryIndexes.
     * DynamoDB ignores them.
     */
    static JsonNode withKnownTableParameters(JsonNode request) {
        if (!request.path(TABLE_CREATION_PARAMETERS).isObject()) {
            return request;
        }
        JsonNode copy = request.deepCopy();
        ((ObjectNode) copy.get(TABLE_CREATION_PARAMETERS))
                .retain(Holder.MODEL.shapes().get(TABLE_CREATION_PARAMETERS).members().keySet());
        return copy;
    }

    /**
     * As {@link #check(String, JsonNode)}, given the body as sent. SearchVectors has its own frontend,
     * which also refuses a null or omitted required member and names the line and byte column where
     * it stopped reading.
     */
    public static void check(String action, JsonNode request, String body) {
        if (SEARCH_VECTORS.equals(action) && !hasSearchVectorsMembers(Holder.MODEL, request)) {
            readSearchVectors(Holder.MODEL, request, body == null ? "" : body, true);
        } else {
            check(action, request);
        }
    }

    /**
     * Refuses a null or omitted required SearchVectors member of a request that reached the operation
     * without a JSON body, from AppSync, Step Functions or CBOR. The positions are those of the compact
     * JSON an SDK sends.
     */
    public static void requireSearchVectorsMembers(JsonNode request) {
        if (!hasSearchVectorsMembers(Holder.MODEL, request)) {
            readSearchVectors(Holder.MODEL, request, request.toString(), false);
        }
    }

    private static boolean hasSearchVectorsMembers(RequestShapeModel model, JsonNode request) {
        return searchVectorsInput(model).required().stream().allMatch(request::hasNonNull);
    }

    private static Shape searchVectorsInput(RequestShapeModel model) {
        return model.shapes().get(model.operations().get(SEARCH_VECTORS));
    }

    /** Reads {@code body} in order, checking each member's JSON type as well when {@code memberTypes}. */
    private static void readSearchVectors(RequestShapeModel model, JsonNode request, String body,
                                          boolean memberTypes) {
        if (body.isBlank()) {
            throw new AwsException("ValidationException", "EOF while parsing a value at line "
                    + (body.chars().filter(c -> c == '\n').count() + 1)
                    + " column " + (body.length() - body.lastIndexOf('\n') - 1), 400);
        }
        Shape input = searchVectorsInput(model);
        try (JsonParser parser = JSON.createParser(body.getBytes(StandardCharsets.UTF_8))) {
            parser.nextToken();
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String name = parser.currentName();
                String memberShape = input.members().get(name);
                if (parser.nextToken() == JsonToken.VALUE_NULL && input.required().contains(name)) {
                    throw new AwsException("SerializationException", "invalid type: null, expected "
                            + SEARCH_VECTORS_TYPE_NAMES.get(model.shapes().get(memberShape).type())
                            + " at " + position(parser.currentTokenLocation(), "null".length() - 1), 400);
                }
                parser.skipChildren();
                if (memberTypes && memberShape != null) {
                    RequestShapeCheck.check(model, memberShape, request.get(name), MESSAGES);
                }
            }
            for (String member : new TreeSet<>(input.required())) {
                if (!request.has(member)) {
                    throw new AwsException("ValidationException", "missing field `" + member + "` at "
                            + position(parser.currentTokenLocation(), 0), 400);
                }
            }
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    private static String position(TokenStreamLocation location, int columnOffset) {
        return "line " + location.getLineNr() + " column " + (location.getColumnNr() + columnOffset);
    }
}
