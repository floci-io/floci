package io.floci.aws.services.athena;

import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.athena.TrinoSidecarQueries.row;
import static io.floci.aws.services.athena.TrinoSidecarQueries.rows;
import static io.floci.aws.services.athena.TrinoSidecarQueries.types;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Trino JSON functions, {@code cardinality}, {@code regexp_like} and {@code regexp_replace} Athena queries call,
 * answered by the real floci-duck sidecar through {@link TrinoSqlCompatibility}, with the results Trino gives.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaTrinoJsonFunctionsSidecarIntegrationTest {

    @Inject
    FlociDuckClient duck;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @Test
    void jsonExtractScalarReturnsScalarsAsTextAndNullForAnythingElse() {
        Map<String, Object> row = row(duck, "SELECT json_extract_scalar('{\"a\":\"x\"}', '$.a') AS s, "
                + "json_extract_scalar('{\"a\":2}', '$.a') AS n, json_extract_scalar('{\"a\":true}', '$.a') AS b, "
                + "json_extract_scalar('{\"a\":{\"b\":1}}', '$.a') AS o, json_extract_scalar('{\"a\":[1]}', '$.a') AS arr, "
                + "json_extract_scalar('{\"a\":null}', '$.a') AS nul, json_extract_scalar('{\"a\":1}', '$.b') AS missing, "
                + "json_extract_scalar('{\"a b\":{\"c\":[5]}}', '$[\"a b\"].c[0]') AS bracket");

        assertEquals("x", row.get("s"));
        assertEquals("2", row.get("n"));
        assertEquals("true", row.get("b"));
        assertNull(row.get("o"));
        assertNull(row.get("arr"));
        assertNull(row.get("nul"));
        assertNull(row.get("missing"));
        assertEquals("5", row.get("bracket"));
    }

    @Test
    void jsonParseFormatSizeAndScalarCheckAnswerAsTrinoDoes() {
        Map<String, Object> row = row(duck, "SELECT json_format(json_parse('{ \"a\" : [1, 2] }')) AS f, "
                + "json_size('{\"x\":[1,2,3]}', '$.x') AS arr, json_size('{\"x\":{\"a\":1}}', '$.x') AS obj, "
                + "json_size('{\"x\":1}', '$.x') AS scalar, is_json_scalar('1') AS yes, is_json_scalar('[1]') AS no, "
                + "json_array_length('[1,2,3]') AS len, json_extract_scalar(json_extract('{\"a\":{\"b\":\"c\"}}', '$.a'), '$.b') AS e");

        assertEquals("{\"a\":[1,2]}", row.get("f"));
        assertEquals(3, ((Number) row.get("arr")).intValue());
        assertEquals(1, ((Number) row.get("obj")).intValue());
        assertEquals(0, ((Number) row.get("scalar")).intValue());
        assertEquals(true, row.get("yes"));
        assertEquals(false, row.get("no"));
        assertEquals(3, ((Number) row.get("len")).intValue());
        assertEquals("c", row.get("e"));
    }

    @Test
    void jsonSizeIsNullForANullArgumentOrAMissingPathAndZeroForAJsonNull() {
        Map<String, Object> row = row(duck, "SELECT json_size(NULL, '$.x') AS null_json, json_size('{\"x\":1}', NULL) AS null_path, "
                + "json_size('{\"x\":1}', '$.y') AS missing, json_size('{\"x\":null}', '$.x') AS json_null");

        assertNull(row.get("null_json"));
        assertNull(row.get("null_path"));
        assertNull(row.get("missing"));
        assertEquals(0, ((Number) row.get("json_null")).intValue());
    }

    @Test
    void aBracketedMemberNameCanHoldAnEscapedQuoteOrASlash() {
        Map<String, Object> row = row(duck, "SELECT json_extract_scalar('{\"a\\\"b\":7}', '$[\"a\\\"b\"]') AS quote, "
                + "json_extract_scalar('{\"a/b\":{\"c~d\":8}}', '$[\"a/b\"][\"c~d\"]') AS slash");

        assertEquals("7", row.get("quote"));
        assertEquals("8", row.get("slash"));
    }

    @Test
    void aTableNamedLikeAMacroKeepsBothItsViewAndTheFunction() {
        Map<String, Object> row = duck.query("SELECT (SELECT n FROM json_size) AS view_value, "
                        + "json_size('[1,2]', '$') AS function_value",
                TrinoSqlCompatibility.FUNCTION_MACROS + "CREATE OR REPLACE VIEW \"json_size\" AS SELECT 42 AS n;").getFirst();

        assertEquals(42, ((Number) row.get("view_value")).intValue());
        assertEquals(2, ((Number) row.get("function_value")).intValue());
    }

    @Test
    void aCastToAnUnnamedRowTypeRuns() {
        Map<String, Object> row = row(duck, "SELECT typeof(CAST(ROW(1, 'x') AS ROW(BIGINT, VARCHAR))) AS t");

        assertEquals("STRUCT(field0 BIGINT, field1 VARCHAR)", row.get("t"));
    }

    @Test
    void aCastToArrayOfJsonUnnestsIntoJsonValues() {
        List<Map<String, Object>> rows = rows(duck,
                "SELECT json_extract_scalar(item, '$.id') AS id "
                        + "FROM (VALUES ('[{\"id\":1},{\"id\":2}]')) AS t(col) "
                        + "CROSS JOIN UNNEST(CAST(json_parse(col) AS ARRAY<JSON>)) AS u(item) ORDER BY id");

        assertEquals(List.of("1", "2"), rows.stream().map(r -> r.get("id")).toList());
    }

    @Test
    void jsonResultColumnsAreTypedAsAthenaTypesThem() {
        List<String> types = types(duck,
                "SELECT json_parse('[1]') AS p, json_extract_scalar('{\"a\":1}', '$.a') AS s, "
                        + "json_array_length('[1]') AS n, json_size('[1]', '$') AS z, "
                        + "CAST(json_parse('[1]') AS ARRAY<JSON>) AS a");

        assertEquals(List.of("json", "varchar", "bigint", "bigint", "array"), types);
    }

    @Test
    void arrayTypesWrittenAfterTheirElementAndCallsWithACommentRun() {
        Map<String, Object> row = row(duck, "SELECT typeof(CAST(json_parse('[[1]]') AS bigint array array)) AS nested, "
                + "typeof(CAST(json_parse('[[1]]') AS array(json) array)) AS mixed, "
                + "typeof(CAST(NULL AS ROW(a bigint array, t timestamp(3) with time zone array) array)) AS named, "
                + "typeof(CAST(NULL AS ROW(bigint array, double precision array))) AS unnamed, "
                + "typeof(CAST /* a (note) */ (json_parse('[1]') AS ARRAY<JSON>)) AS commented, "
                + "json_extract_scalar -- a (note\n ('{\"a b\":1}', '$[\"a b\"]') AS path");

        assertEquals(Map.of("nested", "BIGINT[][]", "mixed", "JSON[][]",
                "named", "STRUCT(a BIGINT[], t TIMESTAMP WITH TIME ZONE[])[]",
                "unnamed", "STRUCT(field0 BIGINT[], field1 DOUBLE[])", "commented", "JSON[]", "path", "1"), row);
    }

    @Test
    void cardinalityCountsTheElementsOfAnArrayAndTheEntriesOfAMap() {
        Map<String, Object> row = row(duck, "SELECT cardinality(ARRAY[1, 2, 3]) AS arr, "
                + "cardinality(CAST(json_parse('[]') AS ARRAY(varchar))) AS empty_arr, "
                + "cardinality(CAST(NULL AS ARRAY(varchar))) AS null_arr, "
                + "cardinality(MAP(ARRAY['a', 'b'], ARRAY[1, 2])) AS entries, "
                + "cardinality(ARRAY[ARRAY[1, 2], ARRAY[3]]) AS nested, cardinality(NULL) AS untyped");

        assertEquals(3, ((Number) row.get("arr")).intValue());
        assertEquals(0, ((Number) row.get("empty_arr")).intValue());
        assertNull(row.get("null_arr"));
        assertEquals(2, ((Number) row.get("entries")).intValue());
        assertEquals(2, ((Number) row.get("nested")).intValue());
        assertNull(row.get("untyped"));
        for (String value : List.of("42", "'text'", "ROW(1, 2)", "json_parse('[1]')")) {
            RuntimeException refused = assertThrows(RuntimeException.class,
                    () -> row(duck, "SELECT cardinality(" + value + ") AS n"), value);
            assertTrue(refused.getMessage().contains("for function cardinality"), refused.getMessage());
        }
    }

    @Test
    void regexpLikeFindsThePatternAnywhereInTheString() {
        Map<String, Object> row = row(duck, "SELECT regexp_like('1a 2b 14m', '\\d+b') AS inside, "
                + "regexp_like('plan', '^[a-z]+$') AS anchored, regexp_like('plan 9', '^[a-z]+$') AS not_whole, "
                + "regexp_like('PLAN', 'plan') AS other_case, regexp_like('PLAN', '(?i)plan') AS any_case, "
                + "regexp_like('plan', '') AS empty_pattern, regexp_like(NULL, 'a') AS null_string, "
                + "regexp_like('a', NULL) AS null_pattern");

        assertEquals(true, row.get("inside"));
        assertEquals(true, row.get("anchored"));
        assertEquals(false, row.get("not_whole"));
        assertEquals(false, row.get("other_case"));
        assertEquals(true, row.get("any_case"));
        assertEquals(true, row.get("empty_pattern"));
        assertNull(row.get("null_string"));
        assertNull(row.get("null_pattern"));
        assertEquals(List.of("boolean"), types(duck, "SELECT regexp_like('a', 'a') AS m"));
    }

    @Test
    void regexpLikeFiltersRowsByAPatternFromAColumn() {
        List<Map<String, Object>> rows = rows(duck, "SELECT name FROM (VALUES ('plan', '^p'), ('order', '^p'), "
                + "('Trip', '(?i)^t'), (NULL, '^p'), ('none', NULL)) AS t(name, pattern) "
                + "WHERE regexp_like(name, pattern) ORDER BY name");

        assertEquals(List.of("Trip", "plan"), rows.stream().map(r -> r.get("name")).toList());
    }

    @Test
    void regexpReplaceReplacesOrRemovesEveryMatch() {
        Map<String, Object> row = row(duck, "SELECT regexp_replace('1a 2b 14m', '\\d+[ab] ') AS removed, "
                + "regexp_replace('1a 2b 14m', '(\\d+)([ab]) ', '3c$2 ') AS grouped, "
                + "regexp_replace('1a 2b 14m', '\\d', '#') AS plain, regexp_replace('plan', 'z', '#') AS unmatched, "
                + "regexp_replace('xxx', '', 'y') AS empty_pattern, regexp_replace('plan', 'l', '') AS empty_replacement");

        assertEquals("14m", row.get("removed"));
        assertEquals("3ca 3cb 14m", row.get("grouped"));
        assertEquals("#a #b ##m", row.get("plain"));
        assertEquals("plan", row.get("unmatched"));
        assertEquals("yxyxyxy", row.get("empty_pattern"));
        assertEquals("pan", row.get("empty_replacement"));
        assertEquals(List.of("varchar", "varchar"), types(duck,
                "SELECT regexp_replace('a', 'a') AS two, regexp_replace('a', 'a', 'b') AS three"));
    }

    @Test
    void regexpReplaceReadsTheReplacementAsTrinoDoes() {
        Map<String, Object> row = row(duck, "SELECT regexp_replace('abc', 'b', '[$0]') AS whole, "
                + "regexp_replace('ab', '(a)|(b)', '<$1|$2>') AS group_not_in_the_match, "
                + "regexp_replace('abc', 'b', '\\$1') AS escaped_dollar, "
                + "regexp_replace('abc', 'b', 'x\\\\y') AS escaped_backslash, "
                + "regexp_replace('abc', 'b', '\\\\$0') AS backslash_then_group, "
                + "regexp_replace('abc', '(b)', '\\1\\t') AS escaped_character, "
                + "regexp_replace('xxx', '(x)', '$01') AS leading_zero, "
                + "regexp_replace('xxx', 'x', '$05') AS zero_then_digit, "
                + "regexp_replace('xxx', '(x)', '$12') AS longest_group, "
                + "regexp_replace('123456789', '(1)(2)(3)(4)(5)(6)(7)(8)(9)', '$9$1a$10') AS nine_groups");

        assertEquals("a[b]c", row.get("whole"));
        assertEquals("<a|><|b>", row.get("group_not_in_the_match"));
        assertEquals("a$1c", row.get("escaped_dollar"));
        assertEquals("ax\\yc", row.get("escaped_backslash"));
        assertEquals("a\\bc", row.get("backslash_then_group"));
        assertEquals("a1tc", row.get("escaped_character"));
        assertEquals("xxx", row.get("leading_zero"));
        assertEquals("x5x5x5", row.get("zero_then_digit"));
        assertEquals("x2x2x2", row.get("longest_group"));
        assertEquals("91a10", row.get("nine_groups"));
    }

    /** DuckDB replaces nothing, without an error, when the replacement names a group the pattern lacks. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {"a; 0", "(a); 1", "((a)(b)); 3", "(?:a)(b); 1", "(?i)(a)(?i:b); 1",
            "(?P<n>a)(b); 2", "\\((a)\\); 1", "\\\\(a); 1", "[(](a)[^)(]; 1", "[]()](a); 1", "[^]()](a); 1",
            "[\\](](a); 1", "[[:alpha:](](a); 1", "\\Q(a)(\\E(b); 1", "\\Q((; 0", "()(a|(b))*; 3"})
    void aPatternsGroupsAreCounted(String pattern, int groups) {
        Map<String, Object> row = row(duck, "SELECT floci_regexp_groups('" + pattern + "') AS counted, "
                + "len(regexp_extract_all('', '|' || '" + pattern + "', " + groups + ")) AS taken");

        assertEquals(groups, ((Number) row.get("counted")).intValue());
        RuntimeException refused = assertThrows(RuntimeException.class, () -> row(duck,
                "SELECT regexp_extract_all('', '|' || '" + pattern + "', " + (groups + 1) + ") AS v"));
        assertTrue(refused.getMessage().contains("Pattern has " + groups + " groups"), refused.getMessage());
    }

    @Test
    void regexpReplaceIsNullForANullArgument() {
        Map<String, Object> row = row(duck, "SELECT regexp_replace(NULL, 'a') AS string_of_two, "
                + "regexp_replace('a', NULL) AS pattern_of_two, regexp_replace(NULL, 'a', 'b') AS string, "
                + "regexp_replace('a', NULL, 'b') AS pattern, regexp_replace('a', 'a', NULL) AS replacement");

        assertEquals(5, row.size());
        row.forEach((name, value) -> assertNull(value, name));
    }

    @Test
    void regexpReplaceReadsItsArgumentsFromColumnsAndSubqueries() {
        List<Map<String, Object>> rows = rows(duck, "SELECT regexp_replace(s, p, r) AS v FROM (VALUES "
                + "(1, 'aba', '(b)', '<$1>'), (2, 'aba', 'a', '$0$0'), (3, NULL, 'a', 'b')) AS t(id, s, p, r) ORDER BY id");

        assertEquals("a<b>a", rows.get(0).get("v"));
        assertEquals("aabaa", rows.get(1).get("v"));
        assertNull(rows.get(2).get("v"));
        assertEquals("a<b>c", row(duck,
                "SELECT regexp_replace((SELECT 'abc'), (SELECT '(b)'), (SELECT '<$1>')) AS v").get("v"));
    }

    @Test
    void regexpReplaceReadsTheReplacementOnlyWhereThePatternMatches() {
        List<Map<String, Object>> rows = rows(duck, "SELECT regexp_replace(s, p, r) AS v FROM (VALUES "
                + "(1, 'plan', 'z', '$1'), (2, NULL, 'a', 'a$'), (3, 'plan', NULL, '$a')) AS t(id, s, p, r) ORDER BY id");

        assertEquals("plan", rows.get(0).get("v"));
        assertNull(rows.get(1).get("v"));
        assertNull(rows.get(2).get("v"));
        assertEquals("plan", row(duck, "SELECT regexp_replace('plan', 'z', '${n}') AS v").get("v"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "(x);   $2;      INVALID_FUNCTION_ARGUMENT: Illegal replacement sequence: unknown group 2",
            "x;     a$;      INVALID_FUNCTION_ARGUMENT: Illegal replacement sequence: a$",
            "x;     $a;      INVALID_FUNCTION_ARGUMENT: Illegal replacement sequence: $a",
            "x;     a\\;     INVALID_FUNCTION_ARGUMENT: Illegal replacement sequence: a\\",
            "(?P<n>x); ${n}; NOT_SUPPORTED: A named group in a replacement is not bridged: ${n}",
            "(1)(2)(3)(4)(5)(6)(7)(8)(9)(0); $10; NOT_SUPPORTED: A group past 9 in a replacement is not bridged: $10"})
    void regexpReplaceRefusesAReplacementItCannotFollow(String pattern, String replacement, String message) {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> rows(duck,
                "SELECT regexp_replace('1234567890x', '" + pattern + "', '" + replacement + "') AS v"));

        String wholeMessage = "\"Invalid Input Error: " + message.replace("\\", "\\\\") + "\"";
        assertTrue(refused.getMessage().contains(wholeMessage), refused.getMessage());
    }
}
