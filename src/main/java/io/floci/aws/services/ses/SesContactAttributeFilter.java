package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactList;
import io.floci.aws.services.ses.model.Topic;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.ses.SesErrors.badRequest;

/**
 * The {@code AttributeFilter} of ListContacts. The messages, the matching rules and the order of the
 * checks were probed against real SES in us-west-2 on 2026-12-25, except where a comment says otherwise.
 */
record SesContactAttributeFilter(String logicalOperator, List<Group> groups) {

    private static final String PATH = "filter.attributeFilter";
    private static final String OR = "OR";
    // The order SES lists them in, here and in Kind.STRING.
    private static final List<String> LOGICAL_OPERATORS = List.of(OR, "AND");
    private static final int MAX_GROUPS = 5;
    private static final int MAX_EXPRESSIONS = 30;
    private static final int MAX_CONTAINS_VALUES = 30;
    private static final int MIN_CONTAINS_LENGTH = 3;
    private static final int MAX_VALUES = 10;
    private static final int MAX_VALUE_LENGTH = 256;

    private static final String BUILT_IN_PREFIX = "ses:";
    private static final String EMAIL = "ses:email";
    private static final String UNSUBSCRIBE_ALL = "ses:unsubscribeAll";
    private static final String CONTACT_EXPIRY_TIME = "ses:contactExpiryTime";
    private static final String OPTED_IN_TOPICS = "ses:optedInTopics";
    private static final String OPTED_OUT_TOPICS = "ses:optedOutTopics";

    private static final Set<String> TOPIC_ATTRIBUTES = Set.of(OPTED_IN_TOPICS, OPTED_OUT_TOPICS);
    private static final Map<String, BuiltIn> BUILT_INS = Map.of(
            EMAIL, new BuiltIn(Kind.STRING, Set.of("EQUALS", "NOT_EQUALS", "CONTAINS", "NOT_CONTAINS",
                    "EXISTS", "NOT_EXISTS")),
            UNSUBSCRIBE_ALL, new BuiltIn(Kind.BOOLEAN, Set.of("IS_TRUE", "IS_FALSE")),
            CONTACT_EXPIRY_TIME, new BuiltIn(Kind.DATE, Set.of("BEFORE", "AFTER", "EXISTS", "NOT_EXISTS")),
            OPTED_IN_TOPICS, new BuiltIn(Kind.STRING, Set.of("EQUALS", "NOT_EQUALS")),
            OPTED_OUT_TOPICS, new BuiltIn(Kind.STRING, Set.of("EQUALS", "NOT_EQUALS")));

    record Group(String logicalOperator, List<Expression> expressions) {}

    /** One entry of {@code Expressions}: a union, so more or fewer than one condition is an error. */
    record Expression(List<Condition> conditions) {}

    /**
     * @param strings the {@code Values} of a string condition
     * @param numbers the {@code Values} of a number condition
     * @param value   the {@code Value} of a number condition, or that of a date condition in epoch seconds
     */
    record Condition(Kind kind, String attributeName, String operator, List<String> strings,
                     List<Double> numbers, Double value) {}

    private record BuiltIn(Kind type, Set<String> operators) {}

    /** The union's members. Only the operator order of the string condition was observed. */
    enum Kind {
        STRING("StringExpression", List.of("NOT_CONTAINS", "NOT_EQUALS", "CONTAINS", "EQUALS")),
        NUMBER("NumberExpression", List.of("LESS_THAN_OR_EQUAL", "LESS_THAN", "GREATER_THAN_OR_EQUAL",
                "GREATER_THAN", "NOT_EQUALS", "EQUALS")),
        BOOLEAN("BooleanExpression", List.of("IS_FALSE", "IS_TRUE")),
        DATE("DateExpression", List.of("AFTER", "BEFORE")),
        EXISTENCE("ExistenceExpression", List.of("NOT_EXISTS", "EXISTS"));

        private final String member;
        private final List<String> operators;

        Kind(String member, List<String> operators) {
            this.member = member;
            this.operators = operators;
        }

        private String path() {
            return member.substring(0, 1).toLowerCase(Locale.ROOT) + member.substring(1);
        }
    }

    // ─────────────────────────── Parsing ───────────────────────────

    /** Reads an {@code AttributeFilter} member whose JSON types were checked; null when absent. */
    static SesContactAttributeFilter parse(JsonNode node) {
        if (isAbsent(node)) {
            return null;
        }
        List<Group> groups = null;
        if (!isAbsent(node.path("FilterGroups"))) {
            groups = new ArrayList<>();
            for (JsonNode group : node.path("FilterGroups")) {
                groups.add(parseGroup(group));
            }
        }
        return new SesContactAttributeFilter(JsonNodes.asText(node.path("LogicalOperator"), null), groups);
    }

    private static Group parseGroup(JsonNode node) {
        List<Expression> expressions = null;
        if (!isAbsent(node.path("Expressions"))) {
            expressions = new ArrayList<>();
            for (JsonNode expression : node.path("Expressions")) {
                List<Condition> conditions = new ArrayList<>();
                for (Kind kind : Kind.values()) {
                    JsonNode condition = expression.path(kind.member);
                    if (!isAbsent(condition)) {
                        conditions.add(parseCondition(kind, condition));
                    }
                }
                expressions.add(new Expression(conditions));
            }
        }
        return new Group(JsonNodes.asText(node.path("LogicalOperator"), null), expressions);
    }

    private static Condition parseCondition(Kind kind, JsonNode node) {
        List<String> strings = null;
        List<Double> numbers = null;
        Double value = null;
        JsonNode values = node.path("Values");
        if (kind == Kind.STRING && !isAbsent(values)) {
            strings = values.valueStream().map(item -> JsonNodes.asText(item, null)).toList();
        }
        if (kind == Kind.NUMBER) {
            numbers = isAbsent(values) ? null : values.valueStream().map(SesContactAttributeFilter::toDouble).toList();
            value = toDouble(node.path("Value"));
        }
        if (kind == Kind.DATE) {
            requireEpochSeconds(node.path("Value"));
            value = toDouble(node.path("Value"));
        }
        return new Condition(kind, JsonNodes.asText(node.path("AttributeName"), null),
                JsonNodes.asText(node.path("Operator"), null), strings, numbers, value);
    }

    // The shared shape check leaves timestamps to each operation. Only the string was probed.
    private static void requireEpochSeconds(JsonNode node) {
        if (node.isContainer()) {
            throw SesV2Json.unexpectedStartError(node);
        }
        if (!isAbsent(node) && !node.isNumber()) {
            String token = node.isString() ? "STRING_VALUE" : node.booleanValue(false) ? "TRUE_VALUE" : "FALSE_VALUE";
            throw new AwsException(SesV2Json.SERIALIZATION_EXCEPTION,
                    token + " can not be converted to milliseconds since epoch", 400);
        }
    }

    // Through Number, as JsonNode.doubleValue() refuses a value outside the range of a double.
    private static Double toDouble(JsonNode node) {
        return isAbsent(node) ? null : node.numberValue().doubleValue();
    }

    private static boolean isAbsent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    // ─────────────────────────── Validation ───────────────────────────

    /** The violations SES reports together with those of the request's other members. */
    List<String> violations() {
        List<String> violations = new ArrayList<>();
        enumViolation(violations, PATH + ".logicalOperator", logicalOperator, LOGICAL_OPERATORS);
        sizeViolation(violations, PATH + ".filterGroups", groups, MAX_GROUPS);
        for (int g = 0; groups != null && g < groups.size(); g++) {
            Group group = groups.get(g);
            String groupPath = PATH + ".filterGroups." + (g + 1) + ".member.";
            enumViolation(violations, groupPath + "logicalOperator", group.logicalOperator(), LOGICAL_OPERATORS);
            sizeViolation(violations, groupPath + "expressions", group.expressions(), MAX_EXPRESSIONS);
            for (int e = 0; group.expressions() != null && e < group.expressions().size(); e++) {
                for (Condition condition : group.expressions().get(e).conditions()) {
                    conditionViolations(violations,
                            groupPath + "expressions." + (e + 1) + ".member." + condition.kind().path() + ".", condition);
                }
            }
        }
        return violations;
    }

    // SES was seen reporting the values before the operator; where the name falls was not.
    private static void conditionViolations(List<String> violations, String path, Condition condition) {
        if (condition.kind() == Kind.STRING) {
            List<String> values = condition.strings();
            sizeViolation(violations, path + "values", values, MAX_VALUES);
            if (values != null && values.stream().anyMatch(value -> value == null || value.isEmpty()
                    || value.codePointCount(0, value.length()) > MAX_VALUE_LENGTH)) {
                violations.add(Violations.WITHOUT_VALUES.constraint(path + "values", null,
                        "Member must satisfy constraint: "
                                + SmithyValidationErrors.constraintSet(1, MAX_VALUE_LENGTH, null, null)));
            }
        }
        if (condition.numbers() != null) {
            sizeViolation(violations, path + "values", condition.numbers(), MAX_VALUES);
            if (condition.numbers().stream().anyMatch(Objects::isNull)) {
                violations.add(Violations.WITHOUT_VALUES.constraint(path + "values", null,
                        "Member must satisfy constraint: [Member must not be null]"));
            }
        }
        violations.addAll(SesContactAttributes.nameViolations(path + "attributeName", condition.attributeName()));
        if (condition.kind() == Kind.DATE && condition.value() == null) {
            violations.add(SmithyValidationErrors.notNullWithoutValue(path + "value"));
        }
        enumViolation(violations, path + "operator", condition.operator(), condition.kind().operators);
    }

    private static void enumViolation(List<String> violations, String path, String value, List<String> allowed) {
        if (value == null) {
            violations.add(SmithyValidationErrors.notNullWithoutValue(path));
        } else if (!allowed.contains(value)) {
            violations.add(Violations.WITHOUT_VALUES.notInEnum(value, path, allowed));
        }
    }

    private static void sizeViolation(List<String> violations, String path, List<?> list, int max) {
        String violation = list == null
                ? SmithyValidationErrors.notNullWithoutValue(path)
                : SmithyValidationErrors.sizeOutOfRange(path, list.size(), 1, max);
        if (violation != null) {
            violations.add(violation);
        }
    }

    /** The checks on the filter as a whole, which need no contact list. */
    void validateShape() {
        List<Expression> expressions = groups.stream().flatMap(group -> group.expressions().stream()).toList();
        if (expressions.stream().anyMatch(expression -> expression.conditions().size() != 1)) {
            throw badRequest("Each expression must set exactly one expression type.");
        }
        if (expressions.size() > MAX_EXPRESSIONS) {
            throw badRequest("The filter can't contain more than " + MAX_EXPRESSIONS
                    + " conditions across all filter groups.");
        }
        int containsValues = expressions.stream().map(expression -> expression.conditions().getFirst())
                .filter(condition -> isContains(condition) && !condition.attributeName().startsWith(BUILT_IN_PREFIX))
                .mapToInt(condition -> condition.strings().size()).sum();
        if (containsValues > MAX_CONTAINS_VALUES) {
            throw badRequest("The filter can't contain more than " + MAX_CONTAINS_VALUES
                    + " CONTAINS and NOT_CONTAINS values on custom attributes across all filter groups.");
        }
    }

    /** Checks each condition against {@code list}, in order. SES reports the first problem alone. */
    void validateConditions(ContactList list) {
        for (int g = 0; g < groups.size(); g++) {
            List<Expression> expressions = groups.get(g).expressions();
            for (int e = 0; e < expressions.size(); e++) {
                String problem = problem(expressions.get(e).conditions().getFirst(), list);
                if (problem != null) {
                    throw badRequest("Condition " + (e + 1) + " in filter group " + (g + 1) + ": " + problem);
                }
            }
        }
    }

    private static String problem(Condition condition, ContactList list) {
        String operands = operandProblem(condition);
        if (operands != null) {
            return operands;
        }
        String name = condition.attributeName();
        BuiltIn builtIn = BUILT_INS.get(name);
        if (builtIn == null && name.startsWith(BUILT_IN_PREFIX)) {
            return "The attribute is not a supported SES attribute.";
        }
        String type = builtIn != null ? builtIn.type().name() : list.getAttributesSchema().get(name);
        if (type == null) {
            return "The attribute is not in the list's attribute schema.";
        }
        if (condition.kind() != Kind.EXISTENCE && !condition.kind().name().equals(type)) {
            return "The attribute has type " + type + ", so it can't be used in a " + condition.kind() + " condition.";
        }
        if (builtIn != null && !builtIn.operators().contains(condition.operator())) {
            return "The attribute does not support this operator.";
        }
        if (TOPIC_ATTRIBUTES.contains(name)
                && !topics(list).map(Topic::getTopicName).collect(Collectors.toSet()).containsAll(condition.strings())) {
            return "Values must be names of topics in the list.";
        }
        return null;
    }

    private static String operandProblem(Condition condition) {
        String operator = condition.operator();
        if (condition.kind() == Kind.NUMBER) {
            boolean takesValues = operator.equals("EQUALS") || operator.equals("NOT_EQUALS");
            Object required = takesValues ? condition.numbers() : condition.value();
            Object refused = takesValues ? condition.value() : condition.numbers();
            if (required == null) {
                return operator + " requires " + (takesValues ? "Values." : "Value.");
            }
            if (refused != null) {
                return operator + " does not accept " + (takesValues ? "Value." : "Values.");
            }
        }
        if (isContains(condition) && condition.strings().stream()
                .anyMatch(value -> value.codePointCount(0, value.length()) < MIN_CONTAINS_LENGTH)) {
            return operator + " values must be at least " + MIN_CONTAINS_LENGTH + " characters.";
        }
        return null;
    }

    private static boolean isContains(Condition condition) {
        return condition.operator().equals("CONTAINS") || condition.operator().equals("NOT_CONTAINS");
    }

    private static Stream<Topic> topics(ContactList list) {
        return list.getTopics() == null ? Stream.empty() : list.getTopics().stream();
    }

    // ─────────────────────────── Paging ───────────────────────────

    /**
     * Tells one validated filter from another, for the page tokens SES binds to the filter. It is made
     * from what was parsed, so the member order or number format of the request's JSON does not matter.
     */
    String identity() {
        ArrayNode filter = JsonNodeFactory.instance.arrayNode().add(logicalOperator);
        for (Group group : groups) {
            ArrayNode expressions = filter.addArray().add(group.logicalOperator());
            for (Expression expression : group.expressions()) {
                Condition condition = expression.conditions().getFirst();
                ArrayNode operands = expressions.addArray().add(condition.kind().name())
                        .add(condition.attributeName()).add(condition.operator()).add(condition.value()).addArray();
                if (condition.strings() != null) {
                    condition.strings().forEach(value -> operands.add(value));
                }
                if (condition.numbers() != null) {
                    condition.numbers().forEach(value -> operands.add(value));
                }
            }
        }
        return Digests.sha256Hex(filter.toString());
    }

    // ─────────────────────────── Matching ───────────────────────────

    boolean matches(Contact contact, ContactList list) {
        JsonNode attributes = SesContactAttributes.readStored(contact.getAttributesData());
        return combine(logicalOperator, groups, group -> combine(group.logicalOperator(), group.expressions(),
                expression -> matches(expression.conditions().getFirst(), contact, list, attributes)));
    }

    private static <T> boolean combine(String logicalOperator, List<T> items, Predicate<T> matches) {
        return OR.equals(logicalOperator) ? items.stream().anyMatch(matches) : items.stream().allMatch(matches);
    }

    // Every operator but NOT_EXISTS matches only a contact that has the attribute.
    private static boolean matches(Condition condition, Contact contact, ContactList list, JsonNode attributes) {
        List<?> held = heldValues(condition.attributeName(), contact, list, attributes);
        if (held.isEmpty()) {
            return condition.operator().equals("NOT_EXISTS");
        }
        return switch (condition.operator()) {
            case "EXISTS" -> true;
            case "EQUALS" -> equalsAny(condition, held);
            case "NOT_EQUALS" -> !equalsAny(condition, held);
            case "CONTAINS" -> containsAny(condition, held);
            case "NOT_CONTAINS" -> !containsAny(condition, held);
            case "IS_TRUE" -> held.contains(Boolean.TRUE);
            case "IS_FALSE" -> held.contains(Boolean.FALSE);
            case "GREATER_THAN" -> (Double) held.getFirst() > condition.value();
            case "GREATER_THAN_OR_EQUAL" -> (Double) held.getFirst() >= condition.value();
            case "LESS_THAN" -> (Double) held.getFirst() < condition.value();
            case "LESS_THAN_OR_EQUAL" -> (Double) held.getFirst() <= condition.value();
            case "BEFORE" -> epochMillis((Instant) held.getFirst()) < valueMillis(condition);
            case "AFTER" -> isAfter((Instant) held.getFirst(), condition);
            default -> false;
        };
    }

    private static boolean equalsAny(Condition condition, List<?> held) {
        if (condition.kind() == Kind.NUMBER) {
            double number = (Double) held.getFirst();
            return condition.numbers().stream().anyMatch(value -> value == number);
        }
        if (TOPIC_ATTRIBUTES.contains(condition.attributeName())) {
            return condition.strings().stream().anyMatch(held::contains);
        }
        String text = foldCase((String) held.getFirst());
        return condition.strings().stream().anyMatch(value -> foldCase(value).equals(text));
    }

    private static boolean containsAny(Condition condition, List<?> held) {
        String text = foldCase((String) held.getFirst());
        return condition.strings().stream().anyMatch(value -> text.contains(foldCase(value)));
    }

    // By character: String.toLowerCase writes a capital sigma differently at the end of a word, so a word
    // would not contain its own beginning. Through upper case, which both small sigmas share.
    private static String foldCase(String text) {
        return text.codePoints().map(c -> Character.toLowerCase(Character.toUpperCase(c)))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    // SES leaves out the rest of the second when AFTER is given a whole one: 00:00:00.500 is not after 00:00:00.
    private static boolean isAfter(Instant held, Condition condition) {
        double millis = epochMillis(held);
        double value = valueMillis(condition);
        return value % 1000 == 0 ? millis >= value + 1000 : millis > value;
    }

    private static double valueMillis(Condition condition) {
        return Math.rint(condition.value() * 1000);
    }

    // As a double, since a stored date may lie outside what a long holds in milliseconds.
    private static double epochMillis(Instant instant) {
        return instant.getEpochSecond() * 1000.0 + instant.getNano() / 1_000_000;
    }

    /** What the contact holds for the attribute: nothing when it lacks it, several values only for topics. */
    private static List<?> heldValues(String name, Contact contact, ContactList list, JsonNode attributes) {
        return switch (name) {
            case EMAIL -> List.of(contact.getEmailAddress());
            case UNSUBSCRIBE_ALL -> List.of(contact.isUnsubscribeAll());
            // Floci gives no contact an expiry time.
            case CONTACT_EXPIRY_TIME -> List.of();
            case OPTED_IN_TOPICS -> topicsWithStatus(contact, list, "OPT_IN");
            case OPTED_OUT_TOPICS -> topicsWithStatus(contact, list, "OPT_OUT");
            default -> SesContactAttributes.typedValue(attributes, name, list.getAttributesSchema().get(name))
                    .map(List::of).orElseGet(List::of);
        };
    }

    private static List<String> topicsWithStatus(Contact contact, ContactList list, String status) {
        return topics(list).filter(Topic::isSubscriptionManaged).map(Topic::getTopicName)
                .filter(topicName -> status.equals(SesContactService.effectiveTopicStatus(contact, list, topicName)))
                .toList();
    }
}
