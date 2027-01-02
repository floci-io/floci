package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnCreateOnlyProperties;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The {@code PatchDocument} of {@code UpdateResource}, "a JSON patch document that adheres to the RFC 6902 standard",
 * and what the schema of a resource type says about the properties it names. The refusals are worded as AWS's
 * evaluation suite records them and AWS's emulator of Cloud Control API states them.
 *
 * <p>Two operations differ from RFC 6902, as the suite records: a {@code move} or {@code copy} from a value that is not
 * there writes a null, which the schema then refuses, and a {@code remove} of a member its object does not have does
 * nothing.
 */
final class CloudControlPatch {

    /** The longest resource model {@code ResourceDescription.Properties} carries. */
    private static final int MAX_MODEL_LENGTH = 262_144;
    private static final int MAX_MODEL_DEPTH = 128;
    private static final String PROPERTIES = "/properties/";

    private enum Op { ADD, REMOVE, REPLACE, MOVE, COPY, TEST }

    /** A JSON pointer as the document writes it, whose leading slash the user guide's example leaves out. */
    private record Pointer(String text, List<String> tokens) {

        static Pointer of(String text) {
            if (text.isEmpty()) {
                return new Pointer(text, List.of());
            }
            String path = text.startsWith("/") ? text.substring(1) : text;
            return new Pointer(text, Arrays.stream(path.split("/", -1))
                    .map(token -> token.replace("~1", "/").replace("~0", "~")).toList());
        }

        boolean isRoot() {
            return tokens.isEmpty();
        }

        String last() {
            return tokens.getLast();
        }

        boolean contains(Pointer other) {
            return other.tokens.size() > tokens.size() && other.tokens.subList(0, tokens.size()).equals(tokens);
        }
    }

    private record Operation(Op op, Pointer path, Pointer from, JsonNode value) {

        /** The pointers whose value this changes. */
        List<Pointer> changed() {
            return switch (op) {
                case TEST -> List.of();
                case MOVE -> List.of(path, from);
                case ADD, REMOVE, REPLACE, COPY -> List.of(path);
            };
        }
    }

    private final List<Operation> operations;

    private CloudControlPatch(List<Operation> operations) {
        this.operations = operations;
    }

    /** @throws AwsException when {@code document} is not a list of patch operations */
    static CloudControlPatch parse(String document) {
        String text = document.stripLeading();
        if (!text.startsWith("[")) {
            throw invalidDocument(notAnArray(document, document.length() - text.length()));
        }
        JsonNode read;
        try {
            read = JacksonConfig.jsonMapper().readTree(document);
        } catch (JacksonException ignored) {
            // The refusal says which document could not be read; the parser's own message would quote its content.
            throw notAnOperation();
        }
        List<Operation> operations = new ArrayList<>();
        for (JsonNode operation : read) {
            operations.add(operation(operation));
        }
        return new CloudControlPatch(List.copyOf(operations));
    }

    private static Operation operation(JsonNode node) {
        String name = node.path("op").isString() ? JsonNodes.asText(node.path("op")) : null;
        Op op = Arrays.stream(Op.values()).filter(known -> known.name().toLowerCase(Locale.ROOT).equals(name))
                .findFirst().orElseThrow(CloudControlPatch::notAnOperation);
        boolean reads = op == Op.MOVE || op == Op.COPY;
        boolean states = op == Op.ADD || op == Op.REPLACE || op == Op.TEST;
        if (!node.path("path").isString() || (reads && !node.path("from").isString())
                || (states && !node.has("value"))) {
            throw notAnOperation();
        }
        return new Operation(op, Pointer.of(JsonNodes.asText(node.path("path"))),
                reads ? Pointer.of(JsonNodes.asText(node.path("from"))) : null, node.get("value"));
    }

    /**
     * The desired state this patch makes of {@code desired}, which stays as it is. The patch reads the model the
     * resource is known by: {@code desired}, and what {@code reported} adds to it of the type's schema, such as the
     * properties the service computes. None of those becomes part of the desired state unless the patch changes it.
     *
     * @throws AwsException when the patch names a property an update cannot change, does not apply, or leaves
     *                      something the schema of {@code typeName} does not allow
     */
    ObjectNode desiredState(String typeName, ObjectNode desired, ObjectNode reported) {
        CfnUpdateRules rules = CfnUpdateRules.of(typeName);
        ObjectNode current = desired.deepCopy();
        reported.properties().stream()
                .filter(property -> rules.types().containsKey(property.getKey()) && !desired.has(property.getKey()))
                .forEach(property -> current.set(property.getKey(), property.getValue()));
        Set<String> createOnly = createOnly(typeName, rules);
        refuse(named(createOnly, false), "NotUpdatableException", "createOnlyProperties", PROPERTIES,
                "cannot be updated");
        List<String> readOnly = rules.readOnly().stream()
                .filter(property -> !rules.primaryIdentifier().contains(property)).toList();
        refuse(named(readOnly, false), "ValidationException", "readOnlyProperties", PROPERTIES, "cannot be updated");
        refuse(named(rules.writeOnly(), true), "ValidationException", "writeOnlyProperties", "/",
                "can only be updated using 'add' operation");
        ObjectNode patched = apply(current);
        // A patch of a whole structure, or of the whole model, changes what it holds without naming it.
        Set<String> changed = new LinkedHashSet<>(createOnly.stream()
                .filter(property -> CfnCreateOnlyProperties.createOnlyPointerChanged(property, current, patched))
                .toList());
        changed.addAll(CfnCreateOnlyProperties.changedPointers(typeName, current, patched));
        refuse(changed, "NotUpdatableException", "createOnlyProperties", PROPERTIES, "cannot be updated");
        refuse(readOnly.stream()
                        .filter(property -> !CfnCreateOnlyProperties.subtreesAt(property, patched).isEmpty()
                                && CfnCreateOnlyProperties.createOnlyPointerChanged(property, current, patched))
                        .toList(),
                "ValidationException", "readOnlyProperties", PROPERTIES, "cannot be updated");
        requireValid(rules, current, patched);
        patched.properties().stream().map(Map.Entry::getKey).toList().stream()
                .filter(property -> !desired.has(property) && patched.get(property).equals(current.get(property)))
                .forEach(patched::remove);
        return patched;
    }

    /** The properties no update can change: those that identify the resource and those only its creation sets. */
    private static Set<String> createOnly(String typeName, CfnUpdateRules rules) {
        Set<String> declared = CfnCreateOnlyProperties.getCreateOnlyProperties(typeName);
        Set<String> properties = new LinkedHashSet<>();
        rules.primaryIdentifier().stream().filter(property -> !declared.contains(property)).forEach(properties::add);
        properties.addAll(declared);
        return properties;
    }

    /** Those of {@code properties} an operation changes, or, with {@code withoutAdd}, one that is no {@code add}. */
    private List<String> named(Collection<String> properties, boolean withoutAdd) {
        return properties.stream()
                .filter(property -> operations.stream()
                        .filter(operation -> !withoutAdd || operation.op() != Op.ADD)
                        .flatMap(operation -> operation.changed().stream())
                        .anyMatch(pointer -> CfnCreateOnlyProperties.leadsInto(pointer.tokens(), property)))
                .toList();
    }

    private static void refuse(Collection<String> properties, String code, String classification, String prefix,
                               String reason) {
        if (!properties.isEmpty()) {
            throw new AwsException(code, "Invalid patch update: " + classification + " ["
                    + String.join(", ", properties.stream().map(property -> prefix + property).toList()) + "] "
                    + reason, 400);
        }
    }

    /** Checks what the patch changed, so a resource whose other properties Floci accepted can still be updated. */
    private static void requireValid(CfnUpdateRules rules, ObjectNode current, ObjectNode patched) {
        List<String> violations = new ArrayList<>();
        rules.required().stream().filter(property -> current.has(property) && !patched.has(property))
                .forEach(property -> violations.add("#: required key [" + property + "] not found"));
        for (Map.Entry<String, JsonNode> property : patched.properties()) {
            String type = rules.types().get(property.getKey());
            JsonNode value = property.getValue();
            if (type != null && !value.equals(current.get(property.getKey())) && !isOfType(type, value)) {
                violations.add("#/" + property.getKey() + ": expected type: " + typeName(type) + ", found: "
                        + typeName(value) + ("integer".equals(type) && !value.isNull()
                        ? ". This may occur when a numeric value exceeds 32-bit integer max (2147483647). Consider "
                                + "using 'number' type or ensure value fits in integer range." : ""));
            }
        }
        if (!violations.isEmpty()) {
            throw validation("Model validation failed (" + String.join("\n", violations) + ")");
        }
    }

    private static boolean isOfType(String type, JsonNode value) {
        return switch (type) {
            case "string" -> value.isString();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "boolean" -> value.isBoolean();
            case "array" -> value.isArray();
            case "object" -> value.isObject();
            default -> true;
        };
    }

    private static String typeName(String type) {
        return switch (type) {
            case "array" -> "JSONArray";
            case "object" -> "JSONObject";
            default -> type.substring(0, 1).toUpperCase(Locale.ROOT) + type.substring(1);
        };
    }

    private static String typeName(JsonNode value) {
        return switch (value.getNodeType()) {
            case STRING -> "String";
            case BOOLEAN -> "Boolean";
            case ARRAY -> "JSONArray";
            case OBJECT -> "JSONObject";
            case NUMBER -> value.isIntegralNumber() ? "Integer" : "BigDecimal";
            default -> "Null";
        };
    }

    /** Each operation applied in turn to what the one before left. */
    private ObjectNode apply(ObjectNode current) {
        JsonNode model = current.deepCopy();
        for (Operation operation : operations) {
            model = apply(operation, model);
            // A copy of the model into itself doubles its depth and its length with a few bytes of document.
            if (operation.op() == Op.COPY) {
                requireBounded(model);
            }
        }
        requireBounded(model);
        if (!(model instanceof ObjectNode patched)) {
            throw invalidRequest("the patch document would leave a resource model that is not a JSON object");
        }
        return patched;
    }

    private static JsonNode apply(Operation operation, JsonNode model) {
        Pointer path = operation.path();
        return switch (operation.op()) {
            case ADD -> add(operation, model, operation.value().deepCopy());
            case REMOVE -> {
                remove(operation, path, model);
                yield model;
            }
            case REPLACE -> {
                if (path.isRoot()) {
                    yield operation.value().deepCopy();
                }
                if (find(model, path.tokens()) == null) {
                    throw noSuchPath(operation, path);
                }
                JsonNode parent = find(model, path.tokens().subList(0, path.tokens().size() - 1));
                if (parent instanceof ObjectNode object) {
                    object.set(path.last(), operation.value().deepCopy());
                } else {
                    ((ArrayNode) parent).set(index(path.last(), parent.size() - 1), operation.value().deepCopy());
                }
                yield model;
            }
            case MOVE, COPY -> {
                Pointer from = operation.from();
                JsonNode source = find(model, from.tokens());
                if (source == null) {
                    yield add(operation, model, JsonNodeFactory.instance.nullNode());
                }
                if (operation.op() == Op.MOVE && from.tokens().equals(path.tokens())) {
                    yield model;
                }
                JsonNode value = source.deepCopy();
                if (operation.op() == Op.MOVE) {
                    if (from.contains(path)) {
                        throw invalidDocument("the move operation at path '" + path.text()
                                + "' could not be applied to the resource model");
                    }
                    remove(operation, from, model);
                }
                yield add(operation, model, value);
            }
            case TEST -> {
                JsonNode found = find(model, path.tokens());
                if (found == null) {
                    throw noSuchPath(operation, path);
                }
                if (!found.equals(CloudControlPatch::compareNumbers, operation.value())) {
                    throw refused(operation, "value mismatch");
                }
                yield model;
            }
        };
    }

    /** RFC 6902 has numbers equal when "their values are numerically equal". */
    private static int compareNumbers(JsonNode one, JsonNode other) {
        if (one.isNumber() && other.isNumber()) {
            return one.decimalValue().compareTo(other.decimalValue());
        }
        return one.equals(other) ? 0 : 1;
    }

    private static JsonNode add(Operation operation, JsonNode model, JsonNode value) {
        Pointer path = operation.path();
        if (path.isRoot()) {
            return value;
        }
        JsonNode parent = find(model, path.tokens().subList(0, path.tokens().size() - 1));
        if (parent instanceof ObjectNode object) {
            object.set(path.last(), value);
            return model;
        }
        if (parent instanceof ArrayNode array) {
            int index = "-".equals(path.last()) ? array.size() : index(path.last(), array.size());
            if (index >= 0) {
                array.insert(index, value);
                return model;
            }
        }
        throw noSuchPath(operation, path);
    }

    private static void remove(Operation operation, Pointer target, JsonNode model) {
        if (!target.isRoot()) {
            JsonNode parent = find(model, target.tokens().subList(0, target.tokens().size() - 1));
            if (parent instanceof ObjectNode object) {
                object.remove(target.last());
                return;
            }
            if (parent instanceof ArrayNode array) {
                int index = index(target.last(), array.size() - 1);
                if (index >= 0) {
                    array.remove(index);
                    return;
                }
            }
        }
        throw noSuchPath(operation, target);
    }

    private static JsonNode find(JsonNode model, List<String> tokens) {
        JsonNode found = model;
        for (String token : tokens) {
            if (found.isObject()) {
                found = found.get(token);
            } else if (found.isArray()) {
                int index = index(token, found.size() - 1);
                found = index < 0 ? null : found.get(index);
            } else {
                found = null;
            }
            if (found == null) {
                return null;
            }
        }
        return found;
    }

    /** The array index {@code token} names, or -1 when it names none up to {@code last}. */
    private static int index(String token, int last) {
        if (!token.matches("0|[1-9][0-9]{0,8}")) {
            return -1;
        }
        int index = Integer.parseInt(token);
        return index <= last ? index : -1;
    }

    /** Measures the depth first and without recursion, since writing a model out recurses once a level. */
    private static void requireBounded(JsonNode model) {
        record Level(JsonNode node, int depth) {}
        Deque<Level> pending = new ArrayDeque<>();
        pending.push(new Level(model, 1));
        while (!pending.isEmpty()) {
            Level level = pending.pop();
            if (level.depth() > MAX_MODEL_DEPTH) {
                throw invalidRequest("the patch document would leave a resource model nested deeper than "
                        + MAX_MODEL_DEPTH + " levels");
            }
            for (JsonNode child : level.node()) {
                if (child.isContainer()) {
                    pending.push(new Level(child, level.depth() + 1));
                }
            }
        }
        if (model.toString().length() > MAX_MODEL_LENGTH) {
            throw invalidRequest("the patch document would leave a resource model longer than " + MAX_MODEL_LENGTH
                    + " characters");
        }
    }

    /** Where the reader found no list: the count of what it read, then the position after it and its line. */
    private static String notAnArray(String document, int skipped) {
        int read = skipped < document.length() ? 1 : 0;
        String before = document.substring(0, skipped);
        long line = 1 + before.chars().filter(character -> character == '\n').count();
        int position = skipped - (before.lastIndexOf('\n') + 1) + read + 1;
        return "A JSONArray text must start with '[' at " + (skipped + read) + " [character " + position + " line "
                + line + "]";
    }

    private static AwsException notAnOperation() {
        return invalidDocument("the document carries an operation that is not a JSON Patch operation");
    }

    private static AwsException invalidDocument(String reason) {
        return validation("Invalid PatchDocument: " + reason);
    }

    private static AwsException noSuchPath(Operation operation, Pointer pointer) {
        return refused(operation, "noSuchPath in source, path provided : /" + pointer.text());
    }

    private static AwsException refused(Operation operation, String reason) {
        return validation("[" + operation.op() + " Operation] " + reason);
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException invalidRequest(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }
}
