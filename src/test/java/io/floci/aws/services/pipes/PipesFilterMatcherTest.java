package io.floci.aws.services.pipes;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PipesFilterMatcherTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String EVENT = "{\"source\":\"com.shop\",\"detail-type\":\"Order Placed\","
            + "\"resources\":[\"arn:aws:sqs:us-east-1:000000000000:a\",\"r2\"],"
            + "\"detail\":{\"total\":750,\"status\":\"NEW\",\"customer\":{\"tier\":\"gold\"},\"note\":null,"
            + "\"items\":[{\"sku\":\"A1\"},{\"sku\":\"B2\"}]}}";
    private PipesFilterMatcher matcher;

    @BeforeEach
    void setUp() {
        matcher = new PipesFilterMatcher(MAPPER);
    }

    // ──────────────────────────── applyFilterCriteria ────────────────────────────

    @Test
    void noFilterCriteria_returnsAllRecords() throws Exception {
        List<JsonNode> records = List.of(
                MAPPER.readTree("{\"body\": \"hello\"}"),
                MAPPER.readTree("{\"body\": \"world\"}")
        );
        List<JsonNode> result = matcher.applyFilterCriteria(records, null);
        assertEquals(2, result.size());
    }

    @Test
    void emptyFiltersArray_returnsAllRecords() throws Exception {
        List<JsonNode> records = List.of(MAPPER.readTree("{\"body\": \"hello\"}"));
        JsonNode sp = MAPPER.readTree("{\"FilterCriteria\": {\"Filters\": []}}");
        List<JsonNode> result = matcher.applyFilterCriteria(records, sp);
        assertEquals(1, result.size());
    }

    @Test
    void multipleFilters_orSemantics() throws Exception {
        List<JsonNode> records = List.of(
                MAPPER.readTree("{\"eventSource\": \"aws:sqs\"}"),
                MAPPER.readTree("{\"eventSource\": \"aws:kinesis\"}"),
                MAPPER.readTree("{\"eventSource\": \"aws:dynamodb\"}")
        );
        JsonNode sp = MAPPER.readTree("""
                {"FilterCriteria": {"Filters": [
                    {"Pattern": "{\\"eventSource\\": [\\"aws:sqs\\"]}"},
                    {"Pattern": "{\\"eventSource\\": [\\"aws:kinesis\\"]}"}
                ]}}""");
        List<JsonNode> result = matcher.applyFilterCriteria(records, sp);
        assertEquals(2, result.size());
        assertEquals("aws:sqs", result.get(0).get("eventSource").asString());
        assertEquals("aws:kinesis", result.get(1).get("eventSource").asString());
    }

    // ──────────────────────────── matchesRecord ────────────────────────────

    @Test
    void exactStringMatch() throws Exception {
        JsonNode record = MAPPER.readTree("{\"eventSource\": \"aws:sqs\", \"body\": \"hello\"}");
        assertTrue(matcher.matchesRecord(record, "{\"eventSource\": [\"aws:sqs\"]}"));
        assertFalse(matcher.matchesRecord(record, "{\"eventSource\": [\"aws:kinesis\"]}"));
    }

    @Test
    void nullPatternMatchesEverything() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": \"hello\"}");
        assertTrue(matcher.matchesRecord(record, null));
        assertTrue(matcher.matchesRecord(record, ""));
    }

    @Test
    void allFieldsMustMatch_andSemantics() throws Exception {
        JsonNode record = MAPPER.readTree("{\"eventSource\": \"aws:sqs\", \"awsRegion\": \"us-east-1\"}");
        assertTrue(matcher.matchesRecord(record,
                "{\"eventSource\": [\"aws:sqs\"], \"awsRegion\": [\"us-east-1\"]}"));
        assertFalse(matcher.matchesRecord(record,
                "{\"eventSource\": [\"aws:sqs\"], \"awsRegion\": [\"eu-west-1\"]}"));
    }

    @Test
    void nestedJsonBodyMatch_parsesStringField() throws Exception {
        ObjectNode record = MAPPER.createObjectNode();
        record.put("messageId", "msg-1");
        record.put("body", "{\"status\": \"active\", \"count\": 5}");
        record.put("eventSource", "aws:sqs");

        assertTrue(matcher.matchesRecord(record, "{\"body\": {\"status\": [\"active\"]}}"));
        assertFalse(matcher.matchesRecord(record, "{\"body\": {\"status\": [\"inactive\"]}}"));
    }

    @Test
    void nestedObjectMatch_recursesDirectly() throws Exception {
        JsonNode record = MAPPER.readTree("{\"detail\": {\"status\": \"active\", \"type\": \"order\"}}");
        assertTrue(matcher.matchesRecord(record, "{\"detail\": {\"status\": [\"active\"]}}"));
        assertFalse(matcher.matchesRecord(record, "{\"detail\": {\"status\": [\"inactive\"]}}"));
    }

    @Test
    void kafkaDecodedValueCanBeFilteredAsJson() throws Exception {
        JsonNode record = MAPPER.readTree("""
                {
                  "eventSource": "aws:kafka",
                  "topic": "orders",
                  "value": {"status": "active", "id": "order-1"}
                }
                """);

        assertTrue(matcher.matchesRecord(record, "{\"value\": {\"status\": [\"active\"]}}"));
        assertFalse(matcher.matchesRecord(record, "{\"value\": {\"status\": [\"inactive\"]}}"));
    }

    @Test
    void kafkaDecodedKeyCanBeFilteredAsString() throws Exception {
        JsonNode record = MAPPER.readTree("{\"key\": \"customer-123\", \"topic\": \"orders\"}");

        assertTrue(matcher.matchesRecord(record, "{\"key\": [{\"prefix\": \"customer-\"}]}"));
        assertFalse(matcher.matchesRecord(record, "{\"key\": [\"customer-999\"]}"));
    }

    // ──────────────────────────── Operators ────────────────────────────

    @Test
    void prefixOperator() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": \"order-12345\"}");
        assertTrue(matcher.matchesRecord(record, "{\"body\": [{\"prefix\": \"order-\"}]}"));
        assertFalse(matcher.matchesRecord(record, "{\"body\": [{\"prefix\": \"invoice-\"}]}"));
    }

    @Test
    void suffixOperator() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": \"report.json\"}");
        assertTrue(matcher.matchesRecord(record, "{\"body\": [{\"suffix\": \".json\"}]}"));
        assertFalse(matcher.matchesRecord(record, "{\"body\": [{\"suffix\": \".xml\"}]}"));
    }

    @Test
    void equalsIgnoreCase() throws Exception {
        JsonNode record = MAPPER.readTree("{\"status\": \"Active\"}");
        assertTrue(matcher.matchesRecord(record, "{\"status\": [{\"equals-ignore-case\": \"active\"}]}"));
        assertTrue(matcher.matchesRecord(record, "{\"status\": [{\"equals-ignore-case\": \"ACTIVE\"}]}"));
        assertFalse(matcher.matchesRecord(record, "{\"status\": [{\"equals-ignore-case\": \"inactive\"}]}"));
    }

    @Test
    void anythingBut_array() throws Exception {
        JsonNode record = MAPPER.readTree("{\"eventSource\": \"aws:sqs\"}");
        assertTrue(matcher.matchesRecord(record,
                "{\"eventSource\": [{\"anything-but\": [\"aws:kinesis\", \"aws:dynamodb\"]}]}"));
        assertFalse(matcher.matchesRecord(record,
                "{\"eventSource\": [{\"anything-but\": [\"aws:sqs\", \"aws:kinesis\"]}]}"));
    }

    @Test
    void anythingBut_string() throws Exception {
        JsonNode record = MAPPER.readTree("{\"eventSource\": \"aws:sqs\"}");
        assertTrue(matcher.matchesRecord(record,
                "{\"eventSource\": [{\"anything-but\": \"aws:kinesis\"}]}"));
        assertFalse(matcher.matchesRecord(record,
                "{\"eventSource\": [{\"anything-but\": \"aws:sqs\"}]}"));
    }

    @Test
    void anythingButPrefix() throws Exception {
        JsonNode record = MAPPER.readTree("{\"eventSource\": \"custom:source\"}");
        assertTrue(matcher.matchesRecord(record,
                "{\"eventSource\": [{\"anything-but\": {\"prefix\": \"aws:\"}}]}"));

        JsonNode awsRecord = MAPPER.readTree("{\"eventSource\": \"aws:sqs\"}");
        assertFalse(matcher.matchesRecord(awsRecord,
                "{\"eventSource\": [{\"anything-but\": {\"prefix\": \"aws:\"}}]}"));
    }

    @Test
    void existsTrue_matchesWhenPresent() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": \"hello\"}");
        assertTrue(matcher.matchesRecord(record, "{\"body\": [{\"exists\": true}]}"));
        assertFalse(matcher.matchesRecord(record, "{\"missingField\": [{\"exists\": true}]}"));
    }

    @Test
    void existsFalse_matchesWhenAbsent() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": \"hello\"}");
        assertTrue(matcher.matchesRecord(record, "{\"missingField\": [{\"exists\": false}]}"));
        assertFalse(matcher.matchesRecord(record, "{\"body\": [{\"exists\": false}]}"));
    }

    @Test
    void nullMatch() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": null}");
        assertTrue(matcher.matchesRecord(record, "{\"body\": [null]}"));

        JsonNode nonNull = MAPPER.readTree("{\"body\": \"hello\"}");
        assertFalse(matcher.matchesRecord(nonNull, "{\"body\": [null]}"));
    }

    @Test
    void nullMatch_doesNotMatchMissingField() throws Exception {
        JsonNode record = MAPPER.readTree("{\"other\": \"value\"}");
        assertFalse(matcher.matchesRecord(record, "{\"body\": [null]}"));
    }

    @Test
    void booleanMatch() throws Exception {
        JsonNode record = MAPPER.readTree("{\"flagged\": true}");
        assertTrue(matcher.matchesRecord(record, "{\"flagged\": [true]}"));
        assertFalse(matcher.matchesRecord(record, "{\"flagged\": [false]}"));
    }

    @Test
    void orAcrossFields() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": \"{\\\"day\\\": \\\"Monday\\\"}\"}");
        assertTrue(matcher.matchesRecord(record,
                "{\"$or\": [{\"body\": {\"location\": [\"New York\"]}}, {\"body\": {\"day\": [\"Monday\"]}}]}"));
        assertFalse(matcher.matchesRecord(record,
                "{\"$or\": [{\"body\": {\"location\": [\"New York\"]}}, {\"body\": {\"day\": [\"Friday\"]}}]}"));
    }

    @Test
    void numericExactMatch() throws Exception {
        JsonNode record = MAPPER.readTree("{\"count\": 42}");
        assertTrue(matcher.matchesRecord(record, "{\"count\": [42]}"));
        assertFalse(matcher.matchesRecord(record, "{\"count\": [99]}"));
    }

    @Test
    void numericRangeFilter() throws Exception {
        JsonNode record = MAPPER.readTree("{\"price\": 50}");
        assertTrue(matcher.matchesRecord(record, "{\"price\": [{\"numeric\": [\">\", 10, \"<\", 100]}]}"));
        assertFalse(matcher.matchesRecord(record, "{\"price\": [{\"numeric\": [\">\", 100]}]}"));
    }

    @Test
    void multipleValuesInArray_orWithinField() throws Exception {
        JsonNode record = MAPPER.readTree("{\"status\": \"pending\"}");
        assertTrue(matcher.matchesRecord(record, "{\"status\": [\"active\", \"pending\"]}"));
        assertFalse(matcher.matchesRecord(record, "{\"status\": [\"active\", \"completed\"]}"));
    }

    // ──────────────────────────── Blocker coverage ────────────────────────────

    @Test
    void scalarPatternValue_doesNotMatch() throws Exception {
        JsonNode record = MAPPER.readTree("{\"status\": \"active\"}");
        assertFalse(matcher.matchesRecord(record, "{\"status\": \"active\"}"));
    }

    @Test
    void anythingBut_array_doesNotMatchMissingField() throws Exception {
        JsonNode record = MAPPER.readTree("{\"other\": \"value\"}");
        assertFalse(matcher.matchesRecord(record,
                "{\"eventSource\": [{\"anything-but\": [\"aws:sqs\"]}]}"));
    }

    @Test
    void anythingBut_string_doesNotMatchMissingField() throws Exception {
        JsonNode record = MAPPER.readTree("{\"other\": \"value\"}");
        assertFalse(matcher.matchesRecord(record,
                "{\"eventSource\": [{\"anything-but\": \"aws:sqs\"}]}"));
    }

    @Test
    void anythingButPrefix_doesNotMatchMissingField() throws Exception {
        JsonNode record = MAPPER.readTree("{\"other\": \"value\"}");
        assertFalse(matcher.matchesRecord(record,
                "{\"eventSource\": [{\"anything-but\": {\"prefix\": \"aws:\"}}]}"));
    }

    @Test
    void existsTrue_matchesNullValue() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": null}");
        assertTrue(matcher.matchesRecord(record, "{\"body\": [{\"exists\": true}]}"));
    }

    @Test
    void prefixAgainstNonString_doesNotMatch() throws Exception {
        JsonNode record = MAPPER.readTree("{\"count\": 42}");
        assertFalse(matcher.matchesRecord(record, "{\"count\": [{\"prefix\": \"4\"}]}"));
    }

    @Test
    void invalidPattern_matchesNothing() throws Exception {
        JsonNode record = MAPPER.readTree("{\"count\": 42}");
        assertFalse(matcher.matchesRecord(record, "{\"count\": [{\"cidr\": \"10.0.0.0/24\"}]}"));
        assertFalse(matcher.matchesRecord(record, "{\"count\": [{\"numeric\": [\">\"]}]}"));
        assertFalse(matcher.matchesRecord(record, "not json"));
    }

    @Test
    void invalidPattern_isLeftToTheCaller() throws Exception {
        JsonNode record = MAPPER.readTree("{\"count\": 42}");
        assertThrows(IllegalArgumentException.class,
                () -> PipesFilterMatcher.matches(json("{\"count\": [{\"cidr\": \"10.0.0.0/24\"}]}"), record));
        assertThrows(IllegalArgumentException.class,
                () -> PipesFilterMatcher.matches(json("{\"count\": [{\"numeric\": [\">\", \"abc\"]}]}"), record));
        assertThrows(IllegalArgumentException.class,
                () -> PipesFilterMatcher.matches(json("{\"count\": 42}"), record));
    }

    @Test
    void eventPattern_doesNotParseStringFields() throws Exception {
        JsonNode record = MAPPER.readTree("{\"body\": \"{\\\"status\\\": \\\"active\\\"}\"}");
        assertFalse(PipesFilterMatcher.matches(json("{\"body\": {\"status\": [\"active\"]}}"), record));
    }

    // ──────────────────────────── EventBridge event patterns ────────────────────────────

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"source\":[\"com.shop\"]}|true",
            "{\"source\":[\"com.other\",\"com.shop\"]}|true",
            "{\"source\":[\"com.other\"]}|false",
            "{\"detail\":{\"total\":[{\"numeric\":[\">\",500]}]}}|true",
            "{\"detail\":{\"total\":[{\"numeric\":[\">\",500,\"<=\",750]}]}}|true",
            "{\"detail\":{\"total\":[{\"numeric\":[\">\",750]}]}}|false",
            "{\"detail\":{\"total\":[750.0]}}|true",
            "{\"detail\":{\"status\":[{\"prefix\":\"NE\"}]}}|true",
            "{\"detail\":{\"status\":[{\"suffix\":\"EW\"}]}}|true",
            "{\"detail\":{\"status\":[{\"prefix\":{\"equals-ignore-case\":\"ne\"}}]}}|true",
            "{\"detail\":{\"status\":[{\"equals-ignore-case\":\"new\"}]}}|true",
            "{\"detail\":{\"status\":[{\"anything-but\":[\"OLD\",\"VOID\"]}]}}|true",
            "{\"detail\":{\"status\":[{\"anything-but\":\"NEW\"}]}}|false",
            "{\"detail\":{\"status\":[{\"anything-but\":{\"prefix\":\"N\"}}]}}|false",
            "{\"detail\":{\"status\":[{\"anything-but\":{\"suffix\":\"EW\"}}]}}|false",
            "{\"detail\":{\"status\":[{\"anything-but\":{\"equals-ignore-case\":[\"new\"]}}]}}|false",
            "{\"detail\":{\"missing\":[{\"anything-but\":\"x\"}]}}|false",
            "{\"detail\":{\"missing\":[{\"exists\":false}]}}|true",
            "{\"detail\":{\"status\":[{\"exists\":false}]}}|false",
            "{\"detail\":{\"note\":[null]}}|true",
            "{\"detail\":{\"customer\":{\"tier\":[\"gold\"]}}}|true",
            "{\"detail\":{\"customer\":{\"tier\":[\"silver\"]}}}|false",
            "{\"detail\":{\"items\":{\"sku\":[\"B2\"]}}}|true",
            "{\"resources\":[\"r2\"]}|true",
            "{\"$or\":[{\"source\":[\"x\"]},{\"detail\":{\"status\":[\"NEW\"]}}]}|true",
            "{\"$or\":[{\"source\":[\"x\"]},{\"detail\":{\"status\":[\"OLD\"]}}]}|false"
    })
    void eventPattern_matchesAsEventBridgeDefinesIt(String pattern, boolean matches) throws Exception {
        assertEquals(matches, PipesFilterMatcher.matches(json(pattern), json(EVENT)), pattern);
    }

    @Test
    void affixObjectWithoutEqualsIgnoreCase_matchesNothing() throws Exception {
        JsonNode event = json(EVENT);
        assertFalse(PipesFilterMatcher.matches(
                json("{\"detail\":{\"status\":[{\"prefix\":{\"anything\":\"NE\"}}]}}"), event));
        assertFalse(PipesFilterMatcher.matches(json("{\"detail\":{\"status\":[{\"suffix\":{}}]}}"), event));
    }

    @Test
    void affixEqualsIgnoreCaseWithAnotherKey_matchesNothing() throws Exception {
        JsonNode event = json(EVENT);
        assertFalse(PipesFilterMatcher.matches(
                json("{\"detail\":{\"status\":[{\"prefix\":{\"equals-ignore-case\":\"ne\",\"extra\":1}}]}}"), event));
        assertFalse(PipesFilterMatcher.matches(
                json("{\"detail\":{\"status\":[{\"suffix\":{\"equals-ignore-case\":\"ew\",\"extra\":1}}]}}"), event));
    }

    @Test
    void numericFilter_withNonNumber_doesNotMatch() throws Exception {
        JsonNode record = MAPPER.readTree("{\"count\": \"not-a-number\"}");
        assertFalse(matcher.matchesRecord(record, "{\"count\": [{\"numeric\": [\"=\", 42]}]}"));
    }

    private static JsonNode json(String value) throws Exception {
        return MAPPER.readTree(value);
    }

    @Test
    void kinesisDataFilter_matchesDecodedJsonField() throws Exception {
        String data = Base64.getEncoder().encodeToString(
                "{\"id\": 7, \"status\": \"NEW\"}".getBytes(StandardCharsets.UTF_8));
        JsonNode record = MAPPER.readTree(
                "{\"eventSource\": \"aws:kinesis\", \"data\": \"" + data + "\"}");
        assertTrue(matcher.matchesRecord(record, "{\"data\": {\"id\": [7]}}"));
        assertFalse(matcher.matchesRecord(record, "{\"data\": {\"id\": [99]}}"));
    }

    @Test
    void kinesisDataFilter_matchesDecodedStringField() throws Exception {
        String data = Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8));
        JsonNode record = MAPPER.readTree(
                "{\"eventSource\": \"aws:kinesis\", \"data\": \"" + data + "\"}");
        assertTrue(matcher.matchesRecord(record, "{\"data\": [\"hello\"]}"));
    }

}
