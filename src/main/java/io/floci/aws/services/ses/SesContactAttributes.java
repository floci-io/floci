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

import java.io.IOException;
import java.io.StringReader;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import static io.floci.aws.services.ses.SesErrors.badRequest;

/**
 * The rules of a contact list's {@code AttributesSchema} and of the {@code AttributesData} its contacts
 * carry. The messages, the order of the checks and the accepted values were probed against real SES in
 * us-west-2 on 2026-12-25.
 */
final class SesContactAttributes {

    private static final String STRING = "STRING";
    private static final String NUMBER = "NUMBER";
    private static final String BOOLEAN = "BOOLEAN";
    private static final String DATE = "DATE";

    private static final String SCHEMA_PATH = "attributesSchema";
    // The order SES lists them in.
    private static final List<String> TYPES = List.of(BOOLEAN, NUMBER, DATE, STRING);
    private static final int MAX_ATTRIBUTES = 20;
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
            if (name.equals("*")) {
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
            case DATE -> value.isString() && isDate(value.stringValue());
            default -> false;
        };
    }

    private static boolean isDate(String value) {
        try {
            DATE_VALUE.parseBest(value, OffsetDateTime::from, LocalDateTime::from, LocalDate::from);
            return true;
        } catch (DateTimeException expected) {
            // Text that is not a date is the answer here, not a failure.
            return false;
        }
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
