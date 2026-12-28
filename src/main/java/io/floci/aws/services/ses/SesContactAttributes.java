package io.floci.aws.services.ses;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.util.RawValue;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static io.floci.aws.services.ses.SesErrors.badRequest;

/**
 * The rules of a contact list's {@code AttributesSchema} and of the {@code AttributesData} its contacts
 * carry, and what ListContacts reads from that data. The messages, the order of the checks and the
 * accepted values were probed against real SES in us-west-2 on 2026-12-25.
 */
final class SesContactAttributes {

    private static final String STRING = "STRING";
    private static final String NUMBER = "NUMBER";
    private static final String BOOLEAN = "BOOLEAN";
    private static final String DATE = "DATE";

    private static final String SCHEMA_PATH = "attributesSchema";
    private static final String NAMES_PATH = "attributesToGet";
    private static final String ALL_ATTRIBUTES = "*";
    // The order SES lists them in.
    private static final List<String> TYPES = List.of(BOOLEAN, NUMBER, DATE, STRING);
    private static final int MAX_ATTRIBUTES = 20;
    private static final int MAX_NAMES_TO_GET = 20;
    private static final int MAX_NAME_LENGTH = 64;
    private static final int MAX_LEVELS = 5;
    private static final int MAX_DATA_LENGTH = 1000;
    private static final String NAME_PATTERN = "\\A[^\\p{C}\\p{Z}$]+\\z";
    private static final Pattern NAME = Pattern.compile(NAME_PATTERN);
    private static final Pattern RESERVED_CHARACTERS = Pattern.compile("[\\[\\]\\\\]");

    private static final DateTimeFormatter DATE_VALUE = new DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE)
            .optionalStart()
            .appendLiteral('T')
            .append(DateTimeFormatter.ISO_LOCAL_TIME)
            .optionalStart()
            .appendOffsetId()
            .toFormatter(Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    private static final ObjectMapper DISTINCT_KEYS = JacksonConfig.jsonMapperBuilder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private SesContactAttributes() {}

    /** The violations SES reports together with those of the request's other members. */
    static List<String> schemaViolations(Map<String, String> schema) {
        List<String> violations = new ArrayList<>();
        if (schema == null) {
            return violations;
        }
        String size = SmithyValidationErrors.sizeOutOfRange(SCHEMA_PATH, schema.size(), 0, MAX_ATTRIBUTES);
        if (size != null) {
            violations.add(size);
        }
        if (!schema.keySet().stream().allMatch(SesContactAttributes::isName)) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapKeys(SCHEMA_PATH, null,
                    SmithyValidationErrors.constraintSet(1, MAX_NAME_LENGTH, NAME_PATTERN, null)));
        }
        // SES answers a null type with a 500, which Floci replaces with the violation it stands for.
        if (schema.values().stream().anyMatch(Objects::isNull)) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapValues(SCHEMA_PATH, null,
                    List.of("Member must not be null")));
        }
        if (schema.values().stream().anyMatch(type -> type != null && !TYPES.contains(type))) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapValues(SCHEMA_PATH, null,
                    SmithyValidationErrors.constraintSet(0, Integer.MAX_VALUE, null, TYPES)));
        }
        return violations;
    }

    private static boolean isName(String name) {
        return name.codePointCount(0, name.length()) <= MAX_NAME_LENGTH && NAME.matcher(name).matches();
    }

    /** The checks SES runs on a schema without {@link #schemaViolations}, after the other members. */
    static void validateSchema(Map<String, String> schema) {
        if (schema == null) {
            return;
        }
        for (String name : schema.keySet()) {
            if (name.startsWith("ses:")) {
                throw badRequest("Attribute names in the attribute schema can't start with ses:");
            }
            if (name.equals(ALL_ATTRIBUTES)) {
                throw badRequest("Contact attribute name <*> is reserved for ListContacts AttributesToGet.");
            }
            validatePath(name);
        }
        for (String name : schema.keySet()) {
            if (schema.keySet().stream().anyMatch(parent -> name.startsWith(parent + "."))) {
                throw badRequest("Attribute " + name + " is nested under another attribute, and an attribute "
                        + "can't also hold nested attributes");
            }
        }
    }

    private static void validatePath(String name) {
        String[] levels = name.split("\\.", -1);
        if (levels.length > MAX_LEVELS) {
            throw invalidName(name, "TOO_MANY_SEGMENTS. A valid name has at most " + MAX_LEVELS + " segments.");
        }
        for (String level : levels) {
            if (level.isEmpty()) {
                throw invalidName(name, "EMPTY_SEGMENT. A valid name has no empty segment, so no leading, "
                        + "trailing or double '.'.");
            }
        }
        if (RESERVED_CHARACTERS.matcher(name).find()) {
            throw invalidName(name, "RESERVED_CHARACTER. A valid name has no \\[] characters, which are "
                    + "reserved for a later escape syntax.");
        }
    }

    private static AwsException invalidName(String name, String reason) {
        return badRequest("Attribute name \"" + name + "\" is invalid: " + reason);
    }

    /**
     * Checks the {@code AttributesData} of a contact written to {@code listName}. Without a schema SES
     * keeps almost any text; with one the data must be an object that fits the schema.
     */
    static void validateData(String data, String listName, Map<String, String> schema) {
        if (data == null) {
            return;
        }
        if (data.length() > MAX_DATA_LENGTH || !isLenientJson(data)) {
            throw badRequest("Attributes must be valid JSON and it can contain up to 1000 characters.");
        }
        if (schema == null || schema.isEmpty()) {
            return;
        }
        List<String> problems = new ArrayList<>();
        JsonNode attributes = data.isBlank() ? null : readDistinctKeys(data, listName);
        if (attributes == null || !attributes.isObject()) {
            problems.add("must be a JSON object [AttributesData]");
        } else {
            Mismatches mismatches = new Mismatches(schema);
            mismatches.collect("", attributes);
            mismatches.describe(problems);
        }
        if (!problems.isEmpty()) {
            throw badRequest("AttributesData doesn't match the attribute schema of list " + listName + ": "
                    + String.join("; ", problems));
        }
    }

    // Gson's lenient reader accepts and refuses the same texts as SES in every case probed, such as
    // {name:'x'} and [1,] against {"a":1,} and two bare words.
    private static boolean isLenientJson(String data) {
        if (data.isBlank()) {
            return true;
        }
        try (JsonReader reader = new JsonReader(new StringReader(data))) {
            reader.setStrictness(Strictness.LENIENT);
            reader.skipValue();
            return reader.peek() == JsonToken.END_DOCUMENT;
        } catch (IOException expected) {
            // Text that is not JSON is the answer here, not a failure.
            return false;
        }
    }

    private static JsonNode readDistinctKeys(String data, String listName) {
        try {
            return DISTINCT_KEYS.readTree(data);
        } catch (JacksonException e) {
            throw badRequest("AttributesData must be a single JSON object with no duplicate keys for list "
                    + listName);
        }
    }

    private static boolean hasType(JsonNode value, String type) {
        return switch (type) {
            case STRING -> value.isString();
            case NUMBER -> value.isNumber() && Double.isFinite(value.decimalValue().doubleValue());
            case BOOLEAN -> value.isBoolean();
            case DATE -> value.isString() && parseDate(value.stringValue()) != null;
            default -> false;
        };
    }

    // A date without a time is midnight, and one without an offset is UTC.
    private static Instant parseDate(String value) {
        try {
            TemporalAccessor date = DATE_VALUE.parseBest(value, OffsetDateTime::from, LocalDateTime::from,
                    LocalDate::from);
            return switch (date) {
                case OffsetDateTime offset -> offset.toInstant();
                case LocalDateTime local -> local.toInstant(ZoneOffset.UTC);
                default -> LocalDate.from(date).atStartOfDay().toInstant(ZoneOffset.UTC);
            };
        } catch (DateTimeException expected) {
            // Text that is not a date is the answer here, not a failure.
            return null;
        }
    }

    /**
     * The attributes of stored {@code AttributesData}, or null when it holds no JSON object. ListContacts
     * reads the data as leniently as it was accepted: <code>{name:'x',b:TRUE}</code> is
     * <code>{"name":"x","b":true}</code>, and of a repeated key the last counts (probed 2026-12-28).
     */
    static JsonNode readStored(String data) {
        if (data == null || data.isBlank()) {
            return null;
        }
        try (JsonReader reader = new JsonReader(new StringReader(data))) {
            reader.setStrictness(Strictness.LENIENT);
            return reader.peek() == JsonToken.BEGIN_OBJECT ? readValue(reader) : null;
        } catch (IOException expected) {
            // Text that is not JSON is the answer here, not a failure.
            return null;
        }
    }

    private static JsonNode readValue(JsonReader reader) throws IOException {
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                ObjectNode object = nodes.objectNode();
                reader.beginObject();
                while (reader.hasNext()) {
                    object.set(reader.nextName(), readValue(reader));
                }
                reader.endObject();
                yield object;
            }
            case BEGIN_ARRAY -> {
                ArrayNode array = nodes.arrayNode();
                reader.beginArray();
                while (reader.hasNext()) {
                    array.add(readValue(reader));
                }
                reader.endArray();
                yield array;
            }
            case NUMBER -> readNumber(reader.nextString());
            case BOOLEAN -> nodes.booleanNode(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                yield nodes.nullNode();
            }
            // Also a bare word, and what looks like a number but is none in JSON, such as 01 or NaN.
            default -> nodes.stringNode(reader.nextString());
        };
    }

    private static JsonNode readNumber(String number) {
        try {
            return JsonNodeFactory.instance.numberNode(new BigDecimal(number));
        } catch (NumberFormatException expected) {
            // An exponent beyond what BigDecimal holds: returned as written, and of no schema type.
            return JsonNodeFactory.instance.rawValueNode(new RawValue(number));
        }
    }

    /**
     * The value a contact holds for a schema attribute: a String, Double, Boolean or Instant. A stored
     * value that does not fit the type, as one written before the schema may not, counts as absent.
     */
    static Optional<Object> typedValue(JsonNode attributes, String name, String type) {
        JsonNode value = attributes == null ? null : find(attributes, name);
        if (value == null || type == null || !hasType(value, type)) {
            return Optional.empty();
        }
        return Optional.of(switch (type) {
            case NUMBER -> value.decimalValue().doubleValue();
            case BOOLEAN -> value.booleanValue();
            case DATE -> parseDate(value.stringValue());
            default -> value.stringValue();
        });
    }

    private static JsonNode find(JsonNode attributes, String name) {
        JsonNode value = attributes;
        for (String level : name.split("\\.")) {
            value = value.path(level);
        }
        return value.isMissingNode() || value.isNull() ? null : value;
    }

    /** The violations of one attribute name standing as a member of its own, a form that was not probed. */
    static List<String> nameViolations(String path, String name) {
        List<String> violations = new ArrayList<>();
        if (name == null) {
            violations.add(SmithyValidationErrors.notNullWithoutValue(path));
            return violations;
        }
        String length = SmithyValidationErrors.Violations.WITHOUT_VALUES.lengthOutOfRange(path, name, 1,
                MAX_NAME_LENGTH);
        if (length != null) {
            violations.add(length);
        }
        if (!NAME.matcher(name).matches()) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.pattern(path, name, NAME_PATTERN));
        }
        return violations;
    }

    /** The violations of {@code AttributesToGet}, reported together with those of the other members. */
    static List<String> namesToGetViolations(List<String> names) {
        List<String> violations = new ArrayList<>();
        if (names == null) {
            return violations;
        }
        String size = SmithyValidationErrors.sizeOutOfRange(NAMES_PATH, names.size(), 0, MAX_NAMES_TO_GET);
        if (size != null) {
            violations.add(size);
        }
        if (!names.stream().allMatch(name -> name != null && isName(name))) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.constraint(NAMES_PATH, null,
                    "Member must satisfy constraint: "
                            + SmithyValidationErrors.constraintSet(1, MAX_NAME_LENGTH, NAME_PATTERN, null)));
        }
        return violations;
    }

    /** Checks {@code AttributesToGet} against the list: with a schema it may name only what that holds. */
    static void validateNamesToGet(List<String> names, String listName, Map<String, String> schema) {
        if (names == null || names.isEmpty()) {
            return;
        }
        if (names.contains(ALL_ATTRIBUTES)) {
            if (names.size() > 1) {
                throw badRequest("AttributesToGet can't combine \"*\" with other attribute names.");
            }
            return;
        }
        if (schema.isEmpty()) {
            names.forEach(SesContactAttributes::validatePath);
            return;
        }
        List<String> unknown = names.stream().filter(name -> !schema.containsKey(name)).distinct().toList();
        if (!unknown.isEmpty()) {
            throw badRequest("AttributesToGet names attributes that are not in the attribute schema of list "
                    + listName + ": " + String.join(", ", unknown));
        }
    }

    /**
     * The {@code AttributesData} ListContacts returns for {@code AttributesToGet}: the named attributes
     * in name order, or null when the contact holds none of them. {@code *} is every schema attribute, or
     * without a schema the whole object. A value is returned even when it does not fit its type.
     */
    static String select(String data, List<String> names, Map<String, String> schema) {
        if (names == null || names.isEmpty()) {
            return null;
        }
        JsonNode attributes = readStored(data);
        if (attributes == null) {
            return null;
        }
        boolean all = names.contains(ALL_ATTRIBUTES);
        if (all && schema.isEmpty()) {
            return attributes.isEmpty() ? null : JSON.writeValueAsString(attributes);
        }
        ObjectNode selected = JSON.createObjectNode();
        for (String name : new TreeSet<>(all ? schema.keySet() : names)) {
            JsonNode value = find(attributes, name);
            if (value != null) {
                put(selected, name, value.deepCopy());
            }
        }
        return selected.isEmpty() ? null : JSON.writeValueAsString(selected);
    }

    private static void put(ObjectNode target, String name, JsonNode value) {
        String[] levels = name.split("\\.");
        ObjectNode parent = target;
        for (int i = 0; i < levels.length - 1; i++) {
            // A parent named beside its child is already there, holding the child.
            parent = parent.get(levels[i]) instanceof ObjectNode existing ? existing : parent.putObject(levels[i]);
        }
        parent.set(levels[levels.length - 1], value);
    }

    /** What keeps attribute data from fitting a schema, by kind, as SES groups it in one message. */
    private static final class Mismatches {
        private final Map<String, String> schema;
        private final List<String> unknown = new ArrayList<>();
        private final List<String> wrongType = new ArrayList<>();
        private final List<String> dotted = new ArrayList<>();

        private Mismatches(Map<String, String> schema) {
            this.schema = schema;
        }

        private void collect(String parent, JsonNode object) {
            for (Map.Entry<String, JsonNode> member : object.properties()) {
                String path = parent + member.getKey();
                JsonNode value = member.getValue();
                String type = schema.get(path);
                boolean holdsAttributes = schema.keySet().stream().anyMatch(name -> name.startsWith(path + "."));
                if (type == null && !holdsAttributes) {
                    unknown.add(path);
                } else if (member.getKey().contains(".")) {
                    dotted.add(path);
                } else if (value.isNull()) {
                    continue;
                } else if (type != null) {
                    if (!hasType(value, type)) {
                        wrongType.add(path);
                    }
                } else if (value.isObject()) {
                    collect(path + ".", value);
                } else {
                    unknown.add(path);
                }
            }
        }

        private void describe(List<String> problems) {
            if (!unknown.isEmpty()) {
                problems.add("not in the schema " + unknown);
            }
            if (!wrongType.isEmpty()) {
                problems.add("not of the declared type " + wrongType);
            }
            if (!dotted.isEmpty()) {
                problems.add("a nested attribute sent as one dotted key " + dotted + ". Dotted schema names are "
                        + "paths of nested objects, so send each of those keys nested: {\"a\":{\"b\":value}} for a.b, "
                        + "not {\"a.b\":value}");
            }
        }
    }
}
