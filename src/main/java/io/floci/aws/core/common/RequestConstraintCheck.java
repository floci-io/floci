package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Checks a JSON request against the constraints a {@code tools/aws/regen_*_shapes.py} generator
 * vendors from botocore through {@code request_shapes.build_constraints}: each member's type, the
 * members a structure requires, a string's length, a list's or map's size, a number's range, a
 * pattern and an enum. A service supplies its own {@link Messages}, so each answers with its own
 * error code and wording.
 *
 * <p>The check answers either way. {@link #check} throws the first violation in the service's own
 * wording, {@link #violations} collects all of them in the Smithy wording.
 *
 * <p>Paths start with the operation name: {@code PutReplicationConfiguration.replicationConfiguration.rules[]},
 * with {@code []} for a list element and {@code .key} for a map key. A service whose {@link Messages#element} says
 * otherwise has the elements {@link #check} names by their index.
 */
public final class RequestConstraintCheck {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final Set<String> SCALAR_TYPES =
            Set.of("string", "integer", "long", "boolean", "float", "double");

    /** How a service words each kind of violation. */
    public interface Messages {
        /** {@code value} at {@code path} is not of the shape's JSON {@code type}. */
        AwsException type(String path, String type);

        /** {@code size} (a length, a count or a number's value) is outside {@code min}..{@code max}. */
        AwsException bounds(String path, String type, Long min, Long max, Number size);

        /** A string does not match the shape's {@code pattern}. */
        AwsException pattern(String path, String pattern);

        /** The same violation, for a service that quotes the {@code value} sent. */
        default AwsException pattern(String path, String pattern, String value) {
            return pattern(path, pattern);
        }

        /** A value is not one of the shape's {@code values}. */
        AwsException enumValue(String path, List<String> values);

        /** The structure member at {@code path} is required but missing or null. */
        AwsException required(String path);

        /** The structure at {@code path} leaves out {@code missing}, for a service that names them all at once. */
        default AwsException required(String path, List<String> missing) {
            return required(path + "." + missing.getFirst());
        }

        /**
         * The union at {@code path} sets no member or more than one. Only a model generated with {@code union=True}
         * marks a union, so a service that does not opt in never reaches this.
         */
        default AwsException union(String path) {
            return type(path, "union");
        }

        /** The path of the element at {@code index} of the list at {@code path}, for a service that names it so. */
        default String element(String path, int index) {
            return path + "[]";
        }
    }

    /** Standard member-constraint messages, using the service's error code and HTTP 400. */
    public static Messages standardMessages(String errorCode) {
        return new StandardMessages(errorCode);
    }

    /** Smithy's wording of each kind of violation, for a service to answer in its own error and member naming. */
    public abstract static class SmithyMessages implements Messages {
        /** The error for the {@code rule} broken at {@code path}, such as {@code Operation.Member.Elements[]}. */
        protected abstract AwsException refuse(String path, String rule);

        @Override
        public AwsException type(String path, String type) {
            return refuse(path, "Member must be a " + type);
        }

        @Override
        public AwsException bounds(String path, String type, Long min, Long max, Number size) {
            boolean fractional = "float".equals(type) || "double".equals(type);
            String measure = fractional || "integer".equals(type) || "long".equals(type) ? "value" : "length";
            boolean below = min != null && (fractional ? size.doubleValue() < min : size.longValue() < min);
            return below
                    ? refuse(path, "Member must have " + measure + " greater than or equal to " + min)
                    : refuse(path, "Member must have " + measure + " less than or equal to " + max);
        }

        @Override
        public AwsException pattern(String path, String pattern) {
            return refuse(path, "Member must satisfy regular expression pattern: " + pattern);
        }

        @Override
        public AwsException enumValue(String path, List<String> values) {
            return refuse(path, "Member must satisfy enum value set: " + values);
        }

        @Override
        public AwsException required(String path) {
            return refuse(path, "Member must not be null");
        }
    }

    /**
     * The standard messages under a service's error code, for a service to extend, overriding only the kinds it words
     * differently.
     */
    public static class StandardMessages extends SmithyMessages {
        private final String errorCode;

        public StandardMessages(String errorCode) {
            this.errorCode = errorCode;
        }

        @Override
        public AwsException pattern(String path, String pattern) {
            return refuse(path, "must satisfy regular expression '" + pattern + "'");
        }

        @Override
        protected AwsException refuse(String path, String rule) {
            int dot = path.indexOf('.');
            String member = (dot < 0 ? "" : path.substring(dot + 1)).replace("[]", "");
            return new AwsException(errorCode,
                    "Invalid parameter at '" + member + "' failed to satisfy constraint: '" + rule + "'", 400);
        }
    }

    /**
     * What the vendored file cannot say of a violation list: its orders and one rule. A service measures them on AWS.
     *
     * @param patternBeforeLength a string reports its pattern before its length
     * @param mapsInHashOrder a map is quoted in the order of a {@link HashMap} sized for its entries, not in
     *                        request order
     * @param nullRuleAlways the rules of a list's elements or a map's values name "Member must not be null" whenever
     *                       one is broken, not only when one is null
     * @param nullElementsPass a null element of a list or a null value of a map breaks nothing, and the rules never
     *                         name it
     */
    public record ViolationOrder(boolean patternBeforeLength, boolean mapsInHashOrder, boolean nullRuleAlways,
                                 boolean nullElementsPass) {
        public static final ViolationOrder STANDARD = new ViolationOrder(false, false, true);

        public ViolationOrder(boolean patternBeforeLength, boolean mapsInHashOrder, boolean nullRuleAlways) {
            this(patternBeforeLength, mapsInHashOrder, nullRuleAlways, false);
        }
    }

    /** The text a structure is quoted as inside the violation of the list that holds it. */
    @FunctionalInterface
    public interface StructureText {
        String text(String shapeName, JsonNode value);

        /**
         * Whether the list shape {@code listShapeName} is quoted. A list it leaves unquoted is worded as without a
         * structure text.
         */
        default boolean quotes(String listShapeName) {
            return true;
        }
    }

    private final JsonNode model;
    private final Map<String, Pattern> patterns;
    private final Messages messages;
    private final ViolationOrder order;
    private final StructureText structureText;
    /** The form every member answers in, or {@code null} to follow each shape's {@code sensitive} flag. */
    private final SmithyValidationErrors.Violations memberForm;
    /** The form every list and map answers in, or {@code null} to follow each shape's {@code sensitive} flag. */
    private final SmithyValidationErrors.Violations collectionForm;
    private final Set<String> wordable = ConcurrentHashMap.newKeySet();
    /** {@link #canWord}'s answer for each operation, which the model never changes. */
    private final Map<String, Boolean> canWord = new ConcurrentHashMap<>();

    private RequestConstraintCheck(JsonNode model, Messages messages, ViolationOrder order,
                                   StructureText structureText, SmithyValidationErrors.Violations memberForm,
                                   SmithyValidationErrors.Violations collectionForm) {
        this.model = model;
        this.messages = messages;
        this.order = order;
        this.structureText = structureText;
        this.memberForm = memberForm;
        this.collectionForm = collectionForm;
        this.patterns = VendoredShapes.patterns(model.path("shapes"));
    }

    /** The vendored resource {@code name}; {@code description} names it in a failure. */
    public static RequestConstraintCheck load(String name, String description, Messages messages) {
        return load(name, description, messages, ViolationOrder.STANDARD);
    }

    public static RequestConstraintCheck load(String name, String description, Messages messages,
                                              ViolationOrder order) {
        return load(name, description, messages, order, null);
    }

    /** As above, quoting a list of structures with {@code structureText}, as EventBridge V2 does. */
    public static RequestConstraintCheck load(String name, String description, Messages messages,
                                              ViolationOrder order, StructureText structureText) {
        return load(name, description, messages, order, structureText, null);
    }

    /**
     * As above, every member answering in {@code memberForm} whatever its shape's {@code sensitive} flag says, as a
     * service that never quotes a member's value does. {@code null} follows each shape's flag.
     */
    public static RequestConstraintCheck load(String name, String description, Messages messages,
                                              ViolationOrder order, StructureText structureText,
                                              SmithyValidationErrors.Violations memberForm) {
        return VendoredResources.read(name, description,
                input -> new RequestConstraintCheck(MAPPER.readTree(input), messages, order, structureText,
                        memberForm, null));
    }

    public static RequestConstraintCheck of(JsonNode model, Messages messages) {
        return of(model, messages, ViolationOrder.STANDARD);
    }

    public static RequestConstraintCheck of(JsonNode model, Messages messages, ViolationOrder order) {
        return of(model, messages, order, null);
    }

    public static RequestConstraintCheck of(JsonNode model, Messages messages, ViolationOrder order,
                                            StructureText structureText) {
        return of(model, messages, order, structureText, null);
    }

    public static RequestConstraintCheck of(JsonNode model, Messages messages, ViolationOrder order,
                                            StructureText structureText,
                                            SmithyValidationErrors.Violations memberForm) {
        return new RequestConstraintCheck(model, messages, order, structureText, memberForm, null);
    }

    /** This check with every list and map answering in {@code form} too, as a service that quotes neither does. */
    public RequestConstraintCheck withCollectionForm(SmithyValidationErrors.Violations form) {
        return new RequestConstraintCheck(model, messages, order, structureText, memberForm, form);
    }

    /**
     * A copy of {@code value} that keeps only the members {@code shapeName} declares. Structures and lists are
     * walked and a map is copied as given.
     */
    public JsonNode modeled(String shapeName, JsonNode value) {
        JsonNode shape = model.path("shapes").path(shapeName);
        switch (JsonNodes.asText(shape.path("type"))) {
            case "structure" -> {
                if (!value.isObject()) {
                    return value.deepCopy();
                }
                ObjectNode copy = MAPPER.createObjectNode();
                for (Map.Entry<String, JsonNode> field : value.properties()) {
                    JsonNode member = shape.path("members").get(field.getKey());
                    if (member != null) {
                        copy.set(field.getKey(), modeled(JsonNodes.asText(member), field.getValue()));
                    }
                }
                return copy;
            }
            case "list" -> {
                if (!value.isArray()) {
                    return value.deepCopy();
                }
                ArrayNode copy = MAPPER.createArrayNode();
                for (JsonNode item : value) {
                    copy.add(modeled(JsonNodes.asText(shape.path("member")), item));
                }
                return copy;
            }
            default -> {
                return value.deepCopy();
            }
        }
    }

    /** Whether the vendored model declares an input for {@code operation}. */
    public boolean hasOperation(String operation) {
        return model.path("operations").has(operation);
    }

    /**
     * The type of the shape a member {@code operation} carries in the query string has, such as {@code integer} or
     * {@code list}: empty for a name the model does not put there, a member of the body included. Read from the
     * {@code query} block a generator vendors for a service that answers a REST protocol.
     */
    public Optional<String> queryMemberType(String operation, String member) {
        boolean located = false;
        for (JsonNode name : model.path("query").path(operation)) {
            located |= member.equals(JsonNodes.asText(name));
        }
        if (!located) {
            return Optional.empty();
        }
        String input = JsonNodes.asText(model.path("operations").path(operation));
        String shape = JsonNodes.asText(model.path("shapes").path(input).path("members").path(member));
        return Optional.of(JsonNodes.asText(model.path("shapes").path(shape).path("type")));
    }

    /** Checks {@code request}, the body of {@code operation}, against the operation's input shape. */
    public void check(String operation, JsonNode request) {
        checkValue(JsonNodes.asText(model.path("operations").path(operation)), request, operation);
    }

    /** Whether the model holds the input shape of {@code operation}. */
    public boolean holds(String operation) {
        return model.path("operations").has(operation);
    }

    /** Checks one modeled value without treating it as a whole request. */
    public void checkShape(String shapeName, JsonNode value) {
        checkValue(shapeName, value, shapeName);
    }

    /**
     * Checks {@code value}, the member {@code member} of {@code operation}'s request, against the member's shape,
     * naming each violation by its path in the whole request. The rest of the request is not checked.
     */
    public void checkMember(String operation, String member, JsonNode value) {
        String input = JsonNodes.asText(model.path("operations").path(operation));
        String shape = JsonNodes.asText(model.path("shapes").path(input).path("members").path(member));
        if (!model.path("shapes").has(shape)) {
            throw new IllegalArgumentException(operation + "." + member + " is not a modeled member");
        }
        checkValue(shape, value, operation + "." + member);
    }

    /** Checks a modeled request list's count without validating its members as one batch error. */
    public void checkListSize(String operation, String member, int size) {
        String input = JsonNodes.asText(model.path("operations").path(operation));
        String list = JsonNodes.asText(model.path("shapes").path(input).path("members").path(member));
        JsonNode shape = model.path("shapes").path(list);
        if (!"list".equals(JsonNodes.asText(shape.path("type")))) {
            throw new IllegalArgumentException(operation + "." + member + " is not a modeled list");
        }
        checkBounds(shape, operation + "." + member, "list", size);
    }

    private void checkValue(String name, JsonNode value, String path) {
        JsonNode shape = model.path("shapes").path(name);
        String type = JsonNodes.asText(shape.path("type"));
        boolean validType = value != null && switch (type) {
            case "structure", "map" -> value.isObject();
            case "list" -> value.isArray();
            case "string" -> value.isString();
            // Its bytes: a caller of a JSON protocol decodes the base64 text first, as the collected check takes it.
            case "blob" -> value.isBinary();
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isIntegralNumber() && JsonNodes.canConvertToInt(value);
            case "long" -> value.isIntegralNumber() && JsonNodes.canConvertToLong(value);
            case "float", "double" -> value.isNumber();
            default -> false;
        };
        if (!validType) {
            throw messages.type(path, type);
        }
        Number size = switch (type) {
            case "string" -> value.stringValue(null).codePointCount(0, value.stringValue(null).length());
            case "blob" -> value.binaryValue().length;
            case "integer", "long" -> JsonNodes.longValue(value);
            case "float", "double" -> JsonNodes.doubleValue(value);
            default -> value.size();
        };
        checkBounds(shape, path, type, size);
        if (patterns.containsKey(name) && !patterns.get(name).matcher(JsonNodes.asText(value)).matches()) {
            throw messages.pattern(path, VendoredPatterns.quoted(shape), JsonNodes.asText(value));
        }
        if (shape.has("enum")) {
            boolean known = false;
            List<String> values = new ArrayList<>();
            for (JsonNode choice : shape.get("enum")) {
                known |= choice.equals(value);
                values.add(JsonNodes.asText(choice));
            }
            if (!known) {
                throw messages.enumValue(path, values);
            }
        }
        switch (type) {
            case "structure" -> {
                if (JsonNodes.asBoolean(shape.path("union"), false)) {
                    // As the collected check does, before the members.
                    int set = 0;
                    for (String member : shape.path("members").propertyNames()) {
                        set += value.hasNonNull(member) ? 1 : 0;
                    }
                    if (set != 1) {
                        throw messages.union(path);
                    }
                }
                List<String> missing = new ArrayList<>();
                for (JsonNode required : shape.path("required")) {
                    if (!value.hasNonNull(JsonNodes.asText(required))) {
                        missing.add(JsonNodes.asText(required));
                    }
                }
                if (!missing.isEmpty()) {
                    throw messages.required(path, missing);
                }
                for (Map.Entry<String, JsonNode> field : value.properties()) {
                    JsonNode member = shape.path("members").get(field.getKey());
                    if (member != null && !field.getValue().isNull()) {
                        checkValue(JsonNodes.asText(member), field.getValue(), path + "." + field.getKey());
                    }
                }
            }
            case "list" -> {
                for (int i = 0; i < value.size(); i++) {
                    checkValue(JsonNodes.asText(shape.get("member")), value.get(i), messages.element(path, i));
                }
            }
            case "map" -> {
                for (Map.Entry<String, JsonNode> field : value.properties()) {
                    checkValue(JsonNodes.asText(shape.get("key")), StringNode.valueOf(field.getKey()), path + ".key");
                    checkValue(JsonNodes.asText(shape.get("value")), field.getValue(), path + "." + field.getKey());
                }
            }
            default -> {
            }
        }
    }

    private void checkBounds(JsonNode shape, String path, String type, Number size) {
        Long min = shape.has("min") ? JsonNodes.asLong(shape.get("min"), 0L) : null;
        Long max = shape.has("max") ? JsonNodes.asLong(shape.get("max"), 0L) : null;
        boolean outside;
        if ("float".equals(type) || "double".equals(type)) {
            double number = size.doubleValue();
            outside = !Double.isFinite(number) || min != null && number < min || max != null && number > max;
        } else {
            outside = min != null && size.longValue() < min || max != null && size.longValue() > max;
        }
        if (outside) {
            throw messages.bounds(path, type, min, max, size);
        }
    }

    /**
     * Every constraint {@code request} breaks for {@code operation}, worded as a Smithy validation
     * error. Members come in the order the vendored shape lists them in, which a generator may set. A string's
     * pattern and length, and the text a map is quoted as, follow the {@link ViolationOrder}. To be thrown with
     * {@link SmithyValidationErrors#exception(String, List)}. Paths join the member names with a dot,
     * each with its first letter lower-cased. A shape marked {@code sensitive} leaves its value out
     * of the wording, and a required member it leaves out is named without {@code null}. A check built with a fixed
     * member form answers every member, a missing one and a null element of a list of structures included, in that
     * form instead, whatever the shape's flag says. A list or a map is still quoted as its own shape says: Bedrock
     * leaves every member's value out, yet chooses per list whether to quote a list of structures whose size it
     * refuses. It quotes {@code contentPolicyConfig.filtersConfig} over its maximum and an empty
     * {@code wordPolicyConfig.wordsConfig} as {@code '[]'}, but not StartAutomatedReasoningPolicyBuildWorkflow's
     * {@code sourceContent.workflowContent.iterativeRefinementContent.documents}. A value of the wrong
     * JSON type is thrown at once through {@link Messages#type}. A list of
     * structures words each element's members at {@code list.N.member.field}, counting from 1, as AWS's JSON services
     * word a member of a filter list, and its own size without quoting it, as {@link
     * SmithyValidationErrors#sizeOutOfRange} does. A list of maps is worded the same way.
     * With a {@link StructureText}, a list of structures it {@linkplain StructureText#quotes quotes} is quoted
     * instead, and a null element is one violation.
     *
     * @throws IllegalArgumentException when the model holds no input for {@code operation}
     * @throws IllegalStateException when the operation's input holds a shape this walk cannot word yet
     */
    public List<String> violations(String operation, JsonNode request) {
        if (!hasOperation(operation)) {
            throw new IllegalArgumentException("No input shape for " + operation);
        }
        requireWordable(operation);
        JsonNode body = request == null || request.isNull() ? MAPPER.createObjectNode() : request;
        List<String> found = new ArrayList<>();
        collectStructure(JsonNodes.asText(model.path("operations").get(operation)), body, "", operation, found);
        return found;
    }

    /** Whether {@link #violations(String, JsonNode)} can word every shape {@code operation}'s input holds. */
    public boolean canWord(String operation) {
        return hasOperation(operation) && canWord.computeIfAbsent(operation, this::wordable);
    }

    private boolean wordable(String operation) {
        try {
            requireWordable(operation);
            return true;
        } catch (IllegalStateException unwordable) {
            // The walk names the shape it cannot word; a caller asking first only needs to know it cannot.
            return false;
        }
    }

    /**
     * The constraints {@code value} breaks as {@code operation}'s top-level {@code member}, worded as
     * {@link #violations(String, JsonNode)} words them. It works on an operation whose input holds a shape that walk
     * cannot word yet, such as a timestamp, as long as the member itself can be worded. A missing value breaks
     * nothing here, since whether it is required is the input's constraint, not the member's.
     *
     * @throws IllegalArgumentException when the model holds no input for {@code operation} or no such member
     */
    public List<String> violations(String operation, String member, JsonNode value) {
        String input = JsonNodes.asText(model.path("operations").path(operation), "");
        JsonNode shape = model.path("shapes").path(input).path("members").get(member);
        if (shape == null) {
            throw new IllegalArgumentException("No member " + member + " in the input of " + operation);
        }
        List<String> found = new ArrayList<>();
        if (value != null && !value.isNull()) {
            collectValue(JsonNodes.asText(shape), value, VendoredShapes.memberName(member), operation + "." + member,
                    found);
        }
        return found;
    }

    /**
     * The constraints {@code operation}'s top-level {@code members} break, in the order given: a required one that
     * is missing, or what its value breaks as {@link #violations(String, String, JsonNode)} words it. It suits a
     * service that lists violations in an order of its own, or checks only some members.
     */
    public List<String> violations(String operation, List<String> members, JsonNode request) {
        String input = JsonNodes.asText(model.path("operations").path(operation), "");
        JsonNode inputShape = model.path("shapes").path(input);
        Set<String> required = new HashSet<>();
        inputShape.path("required").forEach(name -> required.add(JsonNodes.asText(name)));
        List<String> found = new ArrayList<>();
        for (String member : members) {
            JsonNode shapeName = inputShape.path("members").get(member);
            if (shapeName == null) {
                throw new IllegalArgumentException("No member " + member + " in the input of " + operation);
            }
            JsonNode value = request == null ? null : request.get(member);
            if ((value == null || value.isNull()) && required.contains(member)) {
                JsonNode memberShape = model.path("shapes").path(JsonNodes.asText(shapeName));
                found.add(formOf(memberShape).notNull(VendoredShapes.memberName(member)));
            } else {
                found.addAll(violations(operation, member, value));
            }
        }
        return found;
    }

    private void requireWordable(String operation) {
        if (wordable.contains(operation)) {
            return;
        }
        Set<String> seen = new HashSet<>();
        String input = JsonNodes.asText(model.path("operations").get(operation));
        seen.add(input);
        for (Map.Entry<String, JsonNode> member : model.path("shapes").path(input).path("members").properties()) {
            requireWordableMember(operation, member.getKey(), JsonNodes.asText(member.getValue()), seen);
        }
        wordable.add(operation);
    }

    private void requireWordableMember(String operation, String member, String name, Set<String> seen) {
        JsonNode shape = model.path("shapes").path(name);
        String type = JsonNodes.asText(shape.path("type"));
        switch (type) {
            case "string", "integer", "long", "float", "double", "boolean", "blob" -> {
            }
            case "structure" -> {
                if (seen.add(name)) {
                    for (Map.Entry<String, JsonNode> field : shape.path("members").properties()) {
                        requireWordableMember(operation, member + "." + field.getKey(),
                                JsonNodes.asText(field.getValue()), seen);
                    }
                }
            }
            case "list" -> {
                String elementName = JsonNodes.asText(shape.path("member"));
                JsonNode element = model.path("shapes").path(elementName);
                String elementType = JsonNodes.asText(element.path("type"));
                if ("structure".equals(elementType) || "map".equals(elementType)
                        || "list".equals(elementType) && holdsStructures(element)) {
                    requireWordableMember(operation, member + "[]", elementName, seen);
                    return;
                }
                boolean bounded = element.has("min") || element.has("max");
                if (!SCALAR_TYPES.contains(elementType) || bounded && !"string".equals(elementType)) {
                    throw unwordable(operation, member + "[]", elementType);
                }
                if (JsonNodes.asBoolean(element.path("sensitive"), false)) {
                    throw unwordable(operation, member + "[]", "sensitive " + elementType);
                }
            }
            case "map" -> {
                for (String side : List.of("key", "value")) {
                    JsonNode sideShape = model.path("shapes").path(JsonNodes.asText(shape.path(side)));
                    String sideType = JsonNodes.asText(sideShape.path("type"));
                    if (!"string".equals(sideType)) {
                        throw unwordable(operation, member + "." + side, sideType);
                    }
                    if (JsonNodes.asBoolean(sideShape.path("sensitive"), false)) {
                        throw unwordable(operation, member + "." + side, "sensitive " + sideType);
                    }
                }
            }
            default -> throw unwordable(operation, member, type);
        }
    }

    private boolean holdsStructures(JsonNode list) {
        JsonNode element = model.path("shapes").path(JsonNodes.asText(list.path("member")));
        return "structure".equals(JsonNodes.asText(element.path("type")));
    }

    private static IllegalStateException unwordable(String operation, String member, String type) {
        return new IllegalStateException(operation + "'s " + member + " is a " + type
                + ", which this check does not word yet");
    }

    private void collectStructure(String name, JsonNode value, String path, String errorPath, List<String> found) {
        JsonNode shape = model.path("shapes").path(name);
        if (!value.isObject()) {
            throw messages.type(errorPath, "structure");
        }
        if (JsonNodes.asBoolean(shape.path("union"), false)) {
            int set = 0;
            for (String member : shape.path("members").propertyNames()) {
                set += value.hasNonNull(member) ? 1 : 0;
            }
            if (set != 1) {
                throw messages.union(errorPath);
            }
        }
        Set<String> required = new LinkedHashSet<>();
        shape.path("required").forEach(member -> required.add(JsonNodes.asText(member)));
        for (Map.Entry<String, JsonNode> member : shape.path("members").properties()) {
            String field = member.getKey();
            String memberPath = (path.isEmpty() ? "" : path + ".") + VendoredShapes.memberName(field);
            JsonNode child = value.get(field);
            if (child == null || child.isNull()) {
                if (required.contains(field)) {
                    JsonNode memberShape = model.path("shapes").path(JsonNodes.asText(member.getValue()));
                    found.add(formOf(memberShape).notNull(memberPath));
                }
                continue;
            }
            collectValue(JsonNodes.asText(member.getValue()), child, memberPath, errorPath + "." + field, found);
        }
        // A required member the generated model leaves out, a blob say, is still refused when it is missing.
        for (String field : required) {
            if (!shape.path("members").has(field) && !value.hasNonNull(field)) {
                found.add(formOf(shape).notNull((path.isEmpty() ? "" : path + ".") + VendoredShapes.memberName(field)));
            }
        }
    }

    private void collectValue(String name, JsonNode value, String path, String errorPath, List<String> found) {
        JsonNode shape = model.path("shapes").path(name);
        String type = JsonNodes.asText(shape.path("type"));
        SmithyValidationErrors.Violations form = formOf(shape);
        switch (type) {
            case "structure" -> collectStructure(name, value, path, errorPath, found);
            case "string" -> {
                if (!value.isString()) {
                    throw messages.type(errorPath, type);
                }
                found.addAll(VendoredShapes.stringViolations(shape, patterns.get(name), value.stringValue(null), path,
                        form, order.patternBeforeLength()));
            }
            case "integer", "long" -> collectInteger(shape, type, value, path, errorPath, form, found);
            case "float", "double" -> {
                if (!value.isNumber()) {
                    throw messages.type(errorPath, type);
                }
                BigDecimal number = JsonNodes.decimalValue(value);
                if (shape.has("min") && number.compareTo(BigDecimal.valueOf(JsonNodes.asLong(shape.get("min"), 0L))) < 0) {
                    found.add(form.valueTooSmall(path, JsonNodes.asText(value), JsonNodes.asLong(shape.get("min"), 0L)));
                } else if (shape.has("max") && number.compareTo(BigDecimal.valueOf(JsonNodes.asLong(shape.get("max"), 0L))) > 0) {
                    found.add(form.valueTooLarge(path, JsonNodes.asText(value), JsonNodes.asLong(shape.get("max"), 0L)));
                }
            }
            case "boolean" -> {
                if (!value.isBoolean()) {
                    throw messages.type(errorPath, type);
                }
            }
            case "blob" -> {
                if (!value.isBinary()) {
                    throw messages.type(errorPath, type);
                }
            }
            case "list" -> collectList(name, shape, value, path, errorPath, collectionFormOf(shape), found);
            case "map" -> collectMap(shape, value, path, errorPath, collectionFormOf(shape), found);
            default -> throw unwordable(errorPath, path, type);
        }
    }

    private void collectInteger(JsonNode shape, String type, JsonNode value, String path, String errorPath,
                                SmithyValidationErrors.Violations form, List<String> found) {
        boolean fits = "integer".equals(type) ? value.isIntegralNumber() && JsonNodes.canConvertToInt(value)
                : value.isIntegralNumber() && JsonNodes.canConvertToLong(value);
        if (!fits) {
            throw messages.type(errorPath, type);
        }
        long number = JsonNodes.longValue(value);
        if (shape.has("min") && number < JsonNodes.asLong(shape.get("min"), 0L)) {
            found.add(form.valueTooSmall(path, JsonNodes.asText(value), JsonNodes.asLong(shape.get("min"), 0L)));
        } else if (shape.has("max") && number > JsonNodes.asLong(shape.get("max"), 0L)) {
            found.add(form.valueTooLarge(path, JsonNodes.asText(value), JsonNodes.asLong(shape.get("max"), 0L)));
        }
    }

    private void collectList(String name, JsonNode shape, JsonNode value, String path, String errorPath,
                             SmithyValidationErrors.Violations form, List<String> found) {
        if (!value.isArray()) {
            throw messages.type(errorPath, "list");
        }
        String memberName = JsonNodes.asText(shape.path("member"));
        String memberType = JsonNodes.asText(model.path("shapes").path(memberName).path("type"));
        if (Set.of("structure", "list", "map").contains(memberType)) {
            collectStructures(name, shape, memberName, value, path, errorPath, form, found);
            return;
        }
        String listText = elementsText(value);
        String size = sizeViolation(shape, value.size());
        if (size != null) {
            found.add(form.constraint(path, listText, size));
        }
        boolean broken = false;
        boolean nullElement = false;
        for (JsonNode item : value) {
            nullElement |= item.isNull();
            broken |= elementBroken(memberName, item, errorPath + "[]");
        }
        if (broken) {
            found.add(form.constraint(path, listText,
                    "Member must satisfy constraint: " + elementRules(memberName, nullElement)));
        }
    }

    /**
     * A list of structures or maps, or of lists of structures: its size, unquoted unless the structure text quotes
     * the list shape {@code name}, then what each element breaks at {@code path.N.member}.
     */
    private void collectStructures(String name, JsonNode shape, String memberName, JsonNode value, String path,
                                   String errorPath, SmithyValidationErrors.Violations form, List<String> found) {
        if (structureText != null && structureText.quotes(name)) {
            collectQuotedStructures(shape, memberName, value, path, errorPath, form, found);
            return;
        }
        String size = sizeViolation(shape, value.size());
        if (size != null) {
            found.add((memberForm == SmithyValidationErrors.Violations.OF_THE_INPUT ? memberForm
                    : SmithyValidationErrors.Violations.WITHOUT_VALUES).constraint(path, null, size));
        }
        for (int i = 0; i < value.size(); i++) {
            String itemPath = path + "." + (i + 1) + ".member";
            if (value.get(i).isNull()) {
                if (!order.nullElementsPass()) {
                    found.add(memberForm != null ? memberForm.notNull(itemPath)
                            : SmithyValidationErrors.notNull(itemPath));
                }
            } else {
                collectValue(memberName, value.get(i), itemPath, errorPath + "[]", found);
            }
        }
    }

    private void collectQuotedStructures(JsonNode shape, String memberName, JsonNode value, String path,
                                         String errorPath, SmithyValidationErrors.Violations form,
                                         List<String> found) {
        List<String> texts = new ArrayList<>();
        boolean nullElement = false;
        for (JsonNode item : value) {
            nullElement |= item.isNull();
            texts.add(item.isNull() ? "null" : structureText.text(memberName, item));
        }
        String listText = texts.toString();
        String size = sizeViolation(shape, value.size());
        if (size != null) {
            found.add(form.constraint(path, listText, size));
        }
        if (nullElement && !order.nullElementsPass()) {
            found.add(form.constraint(path, listText, "Member must satisfy constraint: [Member must not be null]"));
        }
        for (int i = 0; i < value.size(); i++) {
            if (!value.get(i).isNull()) {
                collectStructure(memberName, value.get(i), path + "." + (i + 1) + ".member", errorPath + "[]", found);
            }
        }
    }

    private void collectMap(JsonNode shape, JsonNode value, String path, String errorPath,
                            SmithyValidationErrors.Violations form, List<String> found) {
        if (!value.isObject()) {
            throw messages.type(errorPath, "map");
        }
        String mapText = mapText(value);
        String size = sizeViolation(shape, value.size());
        if (size != null) {
            found.add(form.constraint(path, mapText, size));
        }
        String keyName = JsonNodes.asText(shape.path("key"));
        String valueName = JsonNodes.asText(shape.path("value"));
        boolean brokenKey = false;
        boolean brokenValue = false;
        boolean nullValue = false;
        for (Map.Entry<String, JsonNode> entry : value.properties()) {
            brokenKey |= scalarBroken(keyName, StringNode.valueOf(entry.getKey()), errorPath + ".key");
            nullValue |= entry.getValue().isNull();
            brokenValue |= elementBroken(valueName, entry.getValue(), errorPath + "." + entry.getKey());
        }
        if (brokenKey) {
            found.add(form.mapKeys(path, mapText, rulesOf(keyName)));
        }
        if (brokenValue) {
            found.add(form.mapValues(path, mapText, elementRules(valueName, nullValue)));
        }
    }

    private boolean elementBroken(String name, JsonNode item, String errorPath) {
        return item.isNull() ? !order.nullElementsPass() : scalarBroken(name, item, errorPath);
    }

    /** Whether a non-null scalar breaks its shape's rules. A value of another JSON type is a type error. */
    private boolean scalarBroken(String name, JsonNode item, String errorPath) {
        JsonNode shape = model.path("shapes").path(name);
        String type = JsonNodes.asText(shape.path("type"));
        boolean fits = switch (type) {
            case "string" -> item.isString();
            case "boolean" -> item.isBoolean();
            case "integer" -> item.isIntegralNumber() && JsonNodes.canConvertToInt(item);
            case "long" -> item.isIntegralNumber() && JsonNodes.canConvertToLong(item);
            default -> item.isNumber();
        };
        if (!fits) {
            throw messages.type(errorPath, type);
        }
        if (!"string".equals(type)) {
            return false;
        }
        return !VendoredShapes.stringViolations(shape, patterns.get(name), item.stringValue(null), errorPath,
                SmithyValidationErrors.Violations.WITHOUT_VALUES).isEmpty();
    }

    /** The rules a string shape declares, a minimum of zero included, in the order AWS lists them. */
    private List<String> rulesOf(String name) {
        JsonNode shape = model.path("shapes").path(name);
        List<String> rules = new ArrayList<>();
        if (shape.has("max")) {
            rules.add("Member must have length less than or equal to " + JsonNodes.asLong(shape.get("max"), 0L));
        }
        if (shape.has("min")) {
            rules.add("Member must have length greater than or equal to " + JsonNodes.asLong(shape.get("min"), 0L));
        }
        if (shape.has("pattern")) {
            rules.add("Member must satisfy regular expression pattern: " + VendoredPatterns.quoted(shape));
        }
        if (shape.has("enum")) {
            rules.add("Member must satisfy enum value set: " + VendoredShapes.enumValues(shape));
        }
        return rules;
    }

    private List<String> elementRules(String name, boolean nullElement) {
        List<String> rules = rulesOf(name);
        if (!order.nullElementsPass() && (order.nullRuleAlways() || nullElement)) {
            rules.add("Member must not be null");
        }
        return rules;
    }

    private static String sizeViolation(JsonNode shape, int size) {
        if (shape.has("min") && size < JsonNodes.asLong(shape.get("min"), 0L)) {
            return "Member must have length greater than or equal to " + JsonNodes.asLong(shape.get("min"), 0L);
        }
        if (shape.has("max") && size > JsonNodes.asLong(shape.get("max"), 0L)) {
            return "Member must have length less than or equal to " + JsonNodes.asLong(shape.get("max"), 0L);
        }
        return null;
    }

    private String mapText(JsonNode map) {
        return order.mapsInHashOrder() ? hashOrderedMapText(map) : mapText(map, new LinkedHashMap<>());
    }

    /** {@code map} quoted as a violation does with {@link ViolationOrder#mapsInHashOrder()}. */
    public static String hashOrderedMapText(JsonNode map) {
        return mapText(map, new HashMap<>(map.size()));
    }

    private static String mapText(JsonNode map, Map<String, String> quoted) {
        for (Map.Entry<String, JsonNode> entry : map.properties()) {
            quoted.put(entry.getKey(), elementText(entry.getValue()));
        }
        return quoted.toString();
    }

    private static String elementsText(JsonNode list) {
        List<String> texts = new ArrayList<>();
        list.forEach(item -> texts.add(elementText(item)));
        return texts.toString();
    }

    private static String elementText(JsonNode item) {
        return item.isNull() ? "null" : JsonNodes.asText(item);
    }

    /** The form a member of {@code shape} answers in: the fixed member form when there is one. */
    private SmithyValidationErrors.Violations formOf(JsonNode shape) {
        return memberForm != null ? memberForm : shapeFormOf(shape);
    }

    /** The form a list or a map of {@code shape} answers in: the fixed collection form when there is one. */
    private SmithyValidationErrors.Violations collectionFormOf(JsonNode shape) {
        return collectionForm != null ? collectionForm : shapeFormOf(shape);
    }

    /** The form {@code shape}'s own {@code sensitive} flag picks. */
    private static SmithyValidationErrors.Violations shapeFormOf(JsonNode shape) {
        return JsonNodes.asBoolean(shape.path("sensitive"), false)
                ? SmithyValidationErrors.Violations.WITHOUT_VALUES
                : SmithyValidationErrors.Violations.QUOTED;
    }
}
