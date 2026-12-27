package io.floci.aws.services.ses;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.ses.SesAssertions.assertBadRequest;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The expected answers were probed against real SES in us-west-2 on 2026-12-25 unless a test says otherwise. */
class SesContactAttributesTest {

    private static final String LIST = "news";
    private static final Map<String, String> SCHEMA = Map.of("s", "STRING", "n", "NUMBER", "b", "BOOLEAN",
            "d", "DATE", "address.city", "STRING");
    private static final String KEYS = "Value at 'attributesSchema' failed to satisfy constraint: Map keys must "
            + "satisfy constraint: [Member must have length less than or equal to 64, Member must have length "
            + "greater than or equal to 1, Member must satisfy regular expression pattern: \\A[^\\p{C}\\p{Z}$]+\\z]";
    private static final String VALUES = "Value at 'attributesSchema' failed to satisfy constraint: Map value must "
            + "satisfy constraint: [Member must satisfy enum value set: [BOOLEAN, NUMBER, DATE, STRING]]";
    private static final String NOT_JSON = "Attributes must be valid JSON and it can contain up to 1000 characters.";
    private static final String NOT_SINGLE_OBJECT =
            "AttributesData must be a single JSON object with no duplicate keys for list news";
    private static final String MISMATCH = "AttributesData doesn't match the attribute schema of list news: ";

    @Test
    void schemaViolations_namesKeysAndTypesOnceEach() {
        Map<String, String> schema = new LinkedHashMap<>();
        schema.put("a b", "STRING");
        schema.put("c$", "TEXT");
        schema.put("", "string");

        assertEquals(List.of(KEYS, VALUES), SesContactAttributes.schemaViolations(schema));
        assertEquals(List.of(KEYS), SesContactAttributes.schemaViolations(Map.of("a".repeat(65), "STRING")));
    }

    @Test
    void schemaViolations_allowsTwentyAttributes() {
        Map<String, String> schema = new HashMap<>();
        for (int i = 0; i < 20; i++) {
            schema.put("a" + i, "STRING");
        }
        assertEquals(List.of(), SesContactAttributes.schemaViolations(schema));

        schema.put("a20", "STRING");
        assertEquals(List.of("Value at 'attributesSchema' failed to satisfy constraint: "
                + "Member must have length less than or equal to 20"), SesContactAttributes.schemaViolations(schema));
    }

    // SES answers 500 here; Floci's own choice.
    @Test
    void schemaViolations_nullType_isAViolation() {
        assertEquals(List.of("Value at 'attributesSchema' failed to satisfy constraint: Map value must satisfy "
                        + "constraint: [Member must not be null]"),
                SesContactAttributes.schemaViolations(Collections.singletonMap("a", null)));
    }

    static Stream<Arguments> refusedNames() {
        String reserved = "RESERVED_CHARACTER. A valid name has no \\[] characters, which are reserved for a "
                + "later escape syntax.";
        String empty = "EMPTY_SEGMENT. A valid name has no empty segment, so no leading, trailing or double '.'.";
        return Stream.of(
                Arguments.of("ses:x", "Attribute names in the attribute schema can't start with ses:"),
                Arguments.of("*", "Contact attribute name <*> is reserved for ListContacts AttributesToGet."),
                Arguments.of("a.b.c.d.e.f", "Attribute name \"a.b.c.d.e.f\" is invalid: TOO_MANY_SEGMENTS. "
                        + "A valid name has at most 5 segments."),
                Arguments.of("a..b", "Attribute name \"a..b\" is invalid: " + empty),
                Arguments.of(".a", "Attribute name \".a\" is invalid: " + empty),
                Arguments.of("a[0]", "Attribute name \"a[0]\" is invalid: " + reserved),
                Arguments.of("a\\b", "Attribute name \"a\\b\" is invalid: " + reserved));
    }

    @ParameterizedTest
    @MethodSource("refusedNames")
    void validateSchema_refusesName(String name, String message) {
        assertBadRequest(message, () -> SesContactAttributes.validateSchema(Map.of(name, "STRING")));
    }

    @Test
    void validateSchema_refusesAnAttributeUnderAnother() {
        assertBadRequest("Attribute address.city is nested under another attribute, and an attribute can't also hold "
                        + "nested attributes",
                () -> SesContactAttributes.validateSchema(Map.of("address", "STRING", "address.city", "STRING")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SES:x", "a.b.c.d.e", "x-y_z@", "日本語"})
    void validateSchema_acceptsName(String name) {
        assertEquals(List.of(), SesContactAttributes.schemaViolations(Map.of(name, "STRING")));
        assertDoesNotThrow(() -> SesContactAttributes.validateSchema(Map.of(name, "STRING")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "[1]", "", "{\"s\":\"a\",\"s\":\"b\"}", "{\"zzz\":1}", "{name:'x'}", "[1,]",
            "{a=1;b=2}", "{\"a\":tru}"})
    void validateData_withoutSchema_keepsTheText(String data) {
        assertDoesNotThrow(() -> SesContactAttributes.validateData(data, LIST, Map.of()));
    }

    @ParameterizedTest
    @MethodSource("unreadableData")
    void validateData_refusesUnreadableAndLongDataWithAndWithoutSchema(String data) {
        assertBadRequest(NOT_JSON, () -> SesContactAttributes.validateData(data, LIST, Map.of()));
        assertBadRequest(NOT_JSON, () -> SesContactAttributes.validateData(data, LIST, SCHEMA));
    }

    static Stream<String> unreadableData() {
        // The last one is 1001 UTF-16 units but fewer characters.
        return Stream.of("{} x", "hello world", "{\"a\":", "{\"a\":1", "{\"a\" 1}", "{\"a\":1,}", "\"abc", stringOfLength(1001),
                "{\"s\":\"" + "\uD83D\uDE00".repeat(496) + "b\"}");
    }

    static Stream<String> fittingData() {
        return Stream.of("{}", stringOfLength(1000), "{\"s\":null,\"address\":null}", "{\"address\":{}}",
                "{ \"n\" : 1.50,  \"s\":\"x\"}", "{\"n\":9007199254740993}", "{\"b\":false}",
                "{\"address\":{\"city\":\"Tokyo\"}}", "{\"s\":\"" + "あ".repeat(400) + "\"}",
                "{\"d\":\"2026-01-02\"}", "{\"d\":\"2026-01-02T03:04:05\"}", "{\"d\":\"2026-01-02T03:04:05Z\"}",
                "{\"d\":\"2026-01-02T03:04:05.123Z\"}", "{\"d\":\"2026-01-02T03:04:05+09:00\"}");
    }

    @ParameterizedTest
    @MethodSource("fittingData")
    void validateData_acceptsWhatFitsTheSchema(String data) {
        assertDoesNotThrow(() -> SesContactAttributes.validateData(data, LIST, SCHEMA));
    }

    @Test
    void validateData_absentData_fitsAnySchema() {
        assertDoesNotThrow(() -> SesContactAttributes.validateData(null, LIST, SCHEMA));
    }

    static Stream<Arguments> mismatches() {
        String notObject = MISMATCH + "must be a JSON object [AttributesData]";
        return Stream.of(
                Arguments.of("abc", NOT_SINGLE_OBJECT),
                Arguments.of("{\"s\":\"a\",\"s\":\"b\"}", NOT_SINGLE_OBJECT),
                Arguments.of("[]", notObject),
                Arguments.of("", notObject),
                Arguments.of(" ", notObject),
                Arguments.of("{\"zzz\":null}", MISMATCH + "not in the schema [zzz]"),
                Arguments.of("{\"address\":{\"zip\":\"1\"}}", MISMATCH + "not in the schema [address.zip]"),
                Arguments.of("{\"address\":\"x\"}", MISMATCH + "not in the schema [address]"),
                Arguments.of("{\"s\":1}", MISMATCH + "not of the declared type [s]"),
                Arguments.of("{\"s\":[\"a\"]}", MISMATCH + "not of the declared type [s]"),
                Arguments.of("{\"s\":{\"x\":1}}", MISMATCH + "not of the declared type [s]"),
                Arguments.of("{\"n\":\"1\"}", MISMATCH + "not of the declared type [n]"),
                Arguments.of("{\"n\":1e400}", MISMATCH + "not of the declared type [n]"),
                Arguments.of("{\"b\":\"true\"}", MISMATCH + "not of the declared type [b]"),
                Arguments.of("{\"d\":1767323045}", MISMATCH + "not of the declared type [d]"),
                Arguments.of("{\"d\":\"1767323045\"}", MISMATCH + "not of the declared type [d]"),
                Arguments.of("{\"d\":\"2026-02-30T00:00:00Z\"}", MISMATCH + "not of the declared type [d]"),
                Arguments.of("{\"d\":\"\"}", MISMATCH + "not of the declared type [d]"),
                Arguments.of("{\"n\":\"1\",\"zzz\":1}",
                        MISMATCH + "not in the schema [zzz]; not of the declared type [n]"),
                Arguments.of("{\"address.city\":\"X\"}", MISMATCH + "a nested attribute sent as one dotted key "
                        + "[address.city]. Dotted schema names are paths of nested objects, so send each of those keys "
                        + "nested: {\"a\":{\"b\":value}} for a.b, not {\"a.b\":value}"));
    }

    @ParameterizedTest
    @MethodSource("mismatches")
    void validateData_refusesWhatDoesNotFitTheSchema(String data, String message) {
        assertBadRequest(message, () -> SesContactAttributes.validateData(data, LIST, SCHEMA));
    }

    private static String stringOfLength(int length) {
        return "{\"s\":\"" + "a".repeat(length - 8) + "\"}";
    }
}
