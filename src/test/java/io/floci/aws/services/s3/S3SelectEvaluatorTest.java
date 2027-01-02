package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Java evaluator runs the statement S3 Select's parser reads, as floci-duck does, over the CSV and JSON objects
 * Floci reads itself. The expected values of functions are the S3 Select SQL reference's own examples.
 */
class S3SelectEvaluatorTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String PEOPLE = "name,age,city\nAlice,30,NY\nBob,25\nCharlie,35,LA\n";
    private static final String PEOPLE_JSON = "{\"name\":\"Alice\",\"age\":30,\"tags\":[\"x\",\"y\"],"
            + "\"address\":{\"City\":\"NY\"}}\n{\"name\":\"Bob\",\"age\":25.5}\n{\"name\":\"Eve\",\"age\":null}\n";
    // The S3 Inventory report of the SQL reference's SUM example.
    private static final String INVENTORY = "\"DOC-EXAMPLE-BUCKET\",\"example-folder/\",\"0\"\n"
            + "\"DOC-EXAMPLE-BUCKET\",\"example-folder/object1\",\"2011267\"\n"
            + "\"DOC-EXAMPLE-BUCKET\",\"example-folder/object2\",\"1570024\"\n";

    private static String csv(String expression, String fileHeaderInfo, String outputFormat, String object)
            throws IOException {
        List<String> records = new ArrayList<>();
        S3SelectEvaluator.evaluateCsv(new BufferedReader(new StringReader(object)), S3SelectEvaluator.parse(expression),
                fileHeaderInfo, ",", MAPPER, S3SelectOutput.of(outputFormat), records::add);
        return String.join("\n", records);
    }

    private static String json(String expression, String outputFormat, String object) throws IOException {
        List<String> records = new ArrayList<>();
        S3SelectEvaluator.evaluateJson(new BufferedReader(new StringReader(object)), S3SelectEvaluator.parse(expression),
                MAPPER, S3SelectOutput.of(outputFormat), records::add);
        return String.join("\n", records);
    }

    private static String people(String expression) throws IOException {
        return csv(expression, "USE", "CSV", PEOPLE);
    }

    private static String value(String expression) throws IOException {
        return csv(expression, "NONE", "CSV", "row\n");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SELECT s.name FROM S3Object AS s WHERE s.age > 30 | Charlie",
        "SELECT S3Object.name FROM S3Object WHERE NAME = 'Bob' | Bob",
        "SELECT name FROM S3Object WHERE \"NAME\" = 'Bob' | ~~",
        "SELECT name FROM S3Object WHERE city IS NULL | Bob",
        "SELECT name FROM S3Object WHERE NOT city = 'NY' | Charlie",
        "SELECT name FROM S3Object WHERE name LIKE 'A%' OR name IN ('Bob') | ~Alice\nBob~",
        "SELECT name FROM S3Object WHERE age BETWEEN 26 AND 34 | Alice",
        "SELECT name FROM S3Object WHERE age NOT IN (25, 30) | Charlie",
        "SELECT name, CASE WHEN CAST(age AS INT) >= 30 THEN 'senior' ELSE 'junior' END FROM S3Object LIMIT 2"
                + " | ~Alice,senior\nBob,junior~",
        "SELECT CASE city WHEN 'NY' THEN 'east' WHEN 'LA' THEN 'west' END FROM S3Object | ~east\n\nwest~",
        "SELECT age * 2, age / 4, age % 7, -age, age - 0.5 FROM S3Object WHERE name = 'Alice' | 60,7.5,2,-30,29.5",
        "SELECT age / 0, age % 0 FROM S3Object WHERE name = 'Alice' | ~,~",
        "SELECT COALESCE(city, 'none'), NULLIF(name, 'Bob') FROM S3Object WHERE name = 'Bob' | ~none,~",
        "SELECT COUNT(*) FROM S3Object | 3",
        "SELECT COUNT(city), MIN(age), MAX(name) FROM S3Object | 2,25,Charlie",
        "SELECT SUM(CAST(age AS INT)), AVG(CAST(age AS INT)) FROM S3Object | 90,30",
        "SELECT AVG(CAST(age AS INT)) FROM S3Object WHERE age < 35 | 27.5",
        "SELECT COUNT(*) * 10 + 1, 'total' FROM S3Object | 31,total",
        "SELECT COUNT(*) FROM S3Object WHERE age > 99 | 0",
        "SELECT COUNT(*) FROM S3Object LIMIT 0 | ~~"
    })
    void aCsvObjectWithAHeaderRow(String expression, String expected) throws IOException {
        assertEquals(expected, people(expression));
    }

    @Test
    void theSqlReferencesSumExampleTotalsTheFolder() throws IOException {
        assertEquals("3581291", csv("SELECT SUM(CAST(_3 as INT)) FROM s3object s WHERE _2 LIKE 'example-folder/%'"
                + " AND _2 != 'example-folder/'", "NONE", "CSV", INVENTORY));
    }

    @Test
    void anAggregateOverAHeaderAloneCountsNothing() throws IOException {
        assertEquals("0", csv("SELECT COUNT(*) FROM S3Object", "USE", "CSV", "name,age\n"));
    }

    @Test
    void aCsvRecordIsWrittenBackWithItsFieldsQuotedAsTheyNeed() throws IOException {
        assertEquals("\"a,b\",c", csv("SELECT * FROM S3Object", "NONE", "CSV", "\"a,b\",c\n"));
        assertEquals("\"a,b\"", csv("SELECT _1 FROM S3Object", "NONE", "CSV", "\"a,b\",c\n"));
    }

    @Test
    void aCsvRecordWithoutAHeaderIsWrittenAsJsonByPosition() throws IOException {
        assertEquals("{\"_1\":\"Alice\",\"_2\":\"30\"}", csv("SELECT * FROM S3Object", "NONE", "JSON", "Alice,30\n"));
        assertEquals("{\"name\":\"Bob\",\"age\":\"25\",\"city\":null}",
                csv("SELECT * FROM S3Object WHERE name = 'Bob'", "USE", "JSON", PEOPLE));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SELECT s.name, s.tags[1], s.address.city FROM S3Object s | JSON"
                + " | ~{\"name\":\"Alice\",\"_2\":\"y\",\"city\":\"NY\"}\n{\"name\":\"Bob\"}\n{\"name\":\"Eve\"}~",
        "SELECT s.address.\"city\" AS c FROM S3Object s WHERE s.name = 'Alice' | JSON | {}",
        "SELECT s.address.\"City\" AS c FROM S3Object s WHERE s.name = 'Alice' | JSON | {\"c\":\"NY\"}",
        "SELECT name, age FROM S3Object | JSON | ~{\"name\":\"Alice\",\"age\":30}\n{\"name\":\"Bob\",\"age\":25.5}"
                + "\n{\"name\":\"Eve\",\"age\":null}~",
        "SELECT COUNT(age), SUM(age), AVG(age), MAX(age) FROM S3Object | CSV | 2,55.5,27.75,30",
        "SELECT name FROM S3Object WHERE age IS NULL | CSV | Eve",
        "SELECT name FROM S3Object WHERE NOT age > 26 | CSV | Bob"
    })
    void aJsonObject(String expression, String output, String expected) throws IOException {
        assertEquals(expected, json(expression, output, PEOPLE_JSON));
    }

    @Test
    void aJsonBooleanComparesWithTrue() throws IOException {
        assertEquals("{\"ok\":true}", json("SELECT * FROM S3Object WHERE ok = TRUE", "JSON",
                "{\"ok\":true}\n{\"ok\":false}\n"));
    }

    @Test
    void anAggregateReadsAJsonArray() throws IOException {
        assertEquals("3", json("SELECT SUM(a) FROM S3Object", "CSV", "[{\"a\":1},{\"a\":2}]"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SUBSTRING('123456789', 0) | 123456789",
        "SUBSTRING('123456789', 1) | 123456789",
        "SUBSTRING('123456789', 2) | 23456789",
        "SUBSTRING('123456789', -4) | 123456789",
        "SUBSTRING('123456789', 0, 999) | 123456789",
        "SUBSTRING('123456789', 1, 5) | 12345",
        "SUBSTRING('123456789', 0, 2) | 1",
        "SUBSTRING('123456789', -4, 3) | ~~",
        "SUBSTRING('123456789' FROM 3 FOR 2) | 34",
        "TRIM('       foobar              ') | foobar",
        "TRIM(LEADING FROM '            foobar         ') | ~foobar         ~",
        "TRIM(TRAILING FROM '       foobar         ') | ~       foobar~",
        "TRIM(BOTH FROM '       foobar         ') | foobar",
        "TRIM(BOTH '12' FROM '1112211foobar22211122') | foobar",
        "UPPER('AbCdEfG!@#$') | ABCDEFG!@#$",
        "LOWER('AbCdEfG!@#$') | abcdefg!@#$",
        "CHAR_LENGTH('') | 0",
        "CHARACTER_LENGTH('abcdefg') | 7",
        "COALESCE(1) | 1",
        "COALESCE(null, null) | ~~",
        "COALESCE(missing, 1) | 1",
        "COALESCE(null, 'string') | string",
        "NULLIF(1, 1) | ~~",
        "NULLIF(1, 2) | 1",
        "CAST('2.5' AS INT) | 3",
        "CAST(2.5 AS INT) | 3",
        "CAST(-2.5 AS INT) | -3",
        "CAST(2.5e0 AS INT) | 2",
        "CAST(3.5e0 AS INT) | 4",
        "CAST(-2.5e0 AS INT) | -2",
        "CAST('2.5' AS FLOAT) | 2.5",
        "CAST(1 AS STRING) | 1",
        "CAST(' TRUE ' AS BOOL) | true",
        "CAST(1e309 AS BOOL) | true",
        "CAST(0e0 AS BOOL) | false",
        "CAST('3.14159' AS DECIMAL(5, 2)) | 3.14",
        "CAST(30 AS DECIMAL) | 30.000",
        "-(-9223372036854775807) | 9223372036854775807",
        "-9223372036854775808 | -9223372036854775808",
        "12345678901234567890123456789012345678 + 1 | 12345678901234567890123456789012345679",
        "12345678901234567890123456789012345678 * 10 | 1.2345678901234568E38",
        "123456789012345678901234567890123456789 | 1.2345678901234568E38",
        "'01234' = '1234' | false",
        "'1.0' = '1' | false",
        "'10' > '9' | false",
        "'10' > 9 | true",
        "7 / 2 | 3.5",
        "1e2 + 1 | 101.0",
        "'abc' LIKE 'a_c' | true",
        "'ab' LIKE 'a_c' | false",
        "'' LIKE '%' | true",
        "'a%c' LIKE 'a%%c' | true",
        "'50%' LIKE '50!%' ESCAPE '!' | true",
        "'50x' LIKE '50!%' ESCAPE '!' | false",
        "'a_c' LIKE 'a!_c' ESCAPE '!' | true",
        "'abc' LIKE 'a!_c' ESCAPE '!' | false",
        "'abcabd' LIKE '%abd' | true",
        "'aab' LIKE '%ab' | true",
        "'aaab' LIKE '%aab%' | true",
        "'abacabab' LIKE '%abab' | true",
        "'aXbXc' LIKE 'a%b%c' | true",
        "'abc' LIKE 'a%bc%c' | false",
        "'abab' LIKE 'ab%ab' | true",
        "'aba' LIKE 'ab%ab' | false",
        "'abcab' LIKE '%ab%ab%' | true",
        "'ab' LIKE '%ab%ab%' | false",
        "'xaybz' LIKE '%a_b%' | true",
        "'xaybz' LIKE '%a__b%' | false"
    })
    void aValue(String expression, String expected) throws IOException {
        assertEquals(expected, value("SELECT " + expression + " FROM S3Object"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SELECT CAST(name AS INT) FROM S3Object | CastFailed"
                + " | An attempt to convert from one data type to another using CAST failed in the SQL expression.",
        "SELECT CAST(age AS DECIMAL(3, 2)) FROM S3Object | CastFailed"
                + " | An attempt to convert from one data type to another using CAST failed in the SQL expression.",
        "SELECT 9223372036854775807 + 1 FROM S3Object | IntegerOverflow"
                + " | An integer overflow or underflow occurred in the SQL expression.",
        "SELECT -9223372036854775808 - 1 FROM S3Object | IntegerOverflow"
                + " | An integer overflow or underflow occurred in the SQL expression.",
        "SELECT name FROM S3Object WHERE name LIKE 'A%' ESCAPE 'ab' | LikeInvalidInputs"
                + " | The argument given to the LIKE clause in the SQL expression is not valid.",
        "SELECT name FROM S3Object WHERE name LIKE 'A!' ESCAPE '!' | LikeInvalidInputs"
                + " | The argument given to the LIKE clause in the SQL expression is not valid.",
        "SELECT SUM(name) FROM S3Object | IncorrectSqlFunctionArgumentType"
                + " | An incorrect argument type was specified in a function call in the SQL expression.",
        "SELECT SUBSTRING(name, 'x') FROM S3Object | IncorrectSqlFunctionArgumentType"
                + " | An incorrect argument type was specified in a function call in the SQL expression."
    })
    void aValueTheStatementCannotHaveFailsWithS3sCode(String expression, String code, String message) {
        AwsException error = assertThrows(AwsException.class, () -> people(expression));
        assertEquals(code, error.getErrorCode());
        assertEquals(message, error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void aNameMatchingTwoHeadersInAnyCaseIsAmbiguousUnlessQuoted() throws IOException {
        String object = "NAME,name\nupper,lower\n";
        AwsException error = assertThrows(AwsException.class,
                () -> csv("SELECT s.name FROM S3Object s", "USE", "CSV", object));
        assertEquals("AmbiguousFieldName", error.getErrorCode());
        assertEquals("The field name matches to multiple fields in the file. "
                + "Check the SQL expression and the file, and try again.", error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertEquals("upper,lower", csv("SELECT s.\"NAME\", s.\"name\" FROM S3Object s", "USE", "CSV", object));
    }

    @Test
    void aNameMatchingTwoJsonFieldsInAnyCaseIsAmbiguousUnlessQuoted() throws IOException {
        String object = "{\"NAME\":\"upper\",\"name\":\"lower\"}\n";
        AwsException error = assertThrows(AwsException.class,
                () -> json("SELECT s.name FROM S3Object s", "CSV", object));
        assertEquals("AmbiguousFieldName", error.getErrorCode());
        assertEquals("upper,lower", json("SELECT s.\"NAME\", s.\"name\" FROM S3Object s", "CSV", object));
    }

    @Test
    void aPositionWrittenWithLeadingZeroesNamesTheSameField() throws IOException {
        assertEquals("a,b,a,", csv("SELECT _01, _002, _00000000001, _0 FROM S3Object", "NONE", "CSV", "a,b\n"));
    }

    @Test
    void aCarriageReturnInAFieldIsQuotedInCsvOutput() throws IOException {
        assertEquals("\"x\ry\"", json("SELECT s.a FROM S3Object s", "CSV", "{\"a\":\"x\\ry\"}\n"));
    }

    @Test
    void stringsCompareAsTextInMinAndMax() throws IOException {
        assertEquals("10,2", csv("SELECT MIN(v), MAX(v) FROM S3Object", "USE", "CSV", "v\n2\n10\n1x\n"));
        assertEquals("10,2", csv("SELECT MIN(v), MAX(v) FROM S3Object", "USE", "CSV", "v\n1x\n10\n2\n"));
    }

    @Test
    void anAggregateOverAMalformedJsonArrayFailsRatherThanTotalTheRecordsBeforeIt() {
        AwsException error = assertThrows(AwsException.class,
                () -> json("SELECT COUNT(*) FROM S3Object", "CSV", "[{\"a\":1},{\"a\":"));
        assertEquals("JSONParsingError", error.getErrorCode());
        assertEquals("An error occurred while parsing the JSON file. Check the file and try again.",
                error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void aCsvResultPastTheRecordLimitIsRefusedAsItIsBuilt() {
        String field = "x,".repeat(300_000);
        AwsException error = assertThrows(AwsException.class, () -> csv("SELECT s._1, s._1 FROM S3Object s",
                "NONE", "CSV", "\"" + field + "\"\n"));
        assertEquals("OverMaxRecordSize", error.getErrorCode());
    }

    @Test
    void aJsonResultPastTheRecordLimitIsRefusedAsItIsBuilt() {
        String text = "x".repeat(600_000);
        AwsException error = assertThrows(AwsException.class, () -> csv("SELECT _1 AS a, _1 AS b FROM S3Object",
                "NONE", "JSON", text + "\n"));
        assertEquals("OverMaxRecordSize", error.getErrorCode());
        String object = "{\"o\":{\"k\":\"" + text + "\"}}\n";
        error = assertThrows(AwsException.class, () -> json("SELECT s.o AS a, s.o AS b FROM S3Object s", "JSON",
                object));
        assertEquals("OverMaxRecordSize", error.getErrorCode());
    }

    @Test
    void aNumberLongerThanADecimalIsReadAsAFloatWithoutReadingEveryDigit() {
        String record = "7".repeat(1_000_000) + "\n";
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> assertEquals("10", csv(
                "SELECT COUNT(*) FROM S3Object WHERE _1 > 5", "NONE", "CSV", record.repeat(10))));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "DESCRIBE S3Object | UnsupportedSqlOperation",
        "SELECT * FROM S3Object WHERE name = 'unterminated | LexerInvalidLiteral",
        "SELECT x.* FROM S3Object s | ParseInvalidContextForWildcardInSelectList",
        "SELECT * FROM S3Object s WHERE TO_TIMESTAMP(s.t) > UTCNOW() | NotImplemented",
        "SELECT EXTRACT(YEAR FROM CAST(t AS TIMESTAMP)) FROM S3Object | NotImplemented",
        "SELECT * FROM S3Object WHERE COUNT(*) > 1 | NotImplemented",
        "SELECT name, COUNT(*) FROM S3Object | NotImplemented",
        "SELECT s.*, COUNT(*) FROM S3Object s | NotImplemented",
        "SELECT SUM(COUNT(*)) FROM S3Object | NotImplemented"
    })
    void aStatementTheEvaluatorDoesNotRunIsRefusedBeforeTheObjectIsRead(String expression, String code) {
        AwsException error = assertThrows(AwsException.class, () -> S3SelectEvaluator.parse(expression));
        assertEquals(code, error.getErrorCode());
        assertEquals(code.equals("NotImplemented") ? 501 : 400, error.getHttpStatus());
    }

    @Test
    void aLongChainOfConditionsIsEvaluatedWithoutRecursingOnItsLength() throws IOException {
        StringBuilder where = new StringBuilder("age = 0");
        for (int i = 1; i < 10_000; i++) {
            where.append(" OR age = ").append(i);
        }
        assertEquals("Alice\nBob\nCharlie", people("SELECT name FROM S3Object WHERE " + where));
    }

    @Test
    void aLikePatternOfManyWildcardsMatchesWithoutBacktrackingThroughThem() {
        String record = "a".repeat(200_000);
        String pattern = "%a".repeat(20) + "%b";
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> assertEquals("", csv(
                "SELECT _1 FROM S3Object WHERE _1 LIKE '" + pattern + "'", "NONE", "CSV", record + "\n")));
    }

    @Test
    void aLikePatternWithALongPieceMatchesWithoutRescanningIt() {
        String record = "a".repeat(1_000_000);
        String pattern = "%" + "a".repeat(200_000) + "b%";
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> assertEquals("", csv(
                "SELECT _1 FROM S3Object WHERE _1 LIKE '" + pattern + "'", "NONE", "CSV", record + "\n")));
    }

    @Test
    void nestingPastTheParsersLimitIsRefusedBeforeTheObjectIsRead() {
        String nested = "(".repeat(S3SelectSql.MAX_DEPTH + 1) + "age = 1" + ")".repeat(S3SelectSql.MAX_DEPTH + 1);
        AwsException error = assertThrows(AwsException.class,
                () -> S3SelectEvaluator.parse("SELECT * FROM S3Object WHERE " + nested));
        assertEquals("NotImplemented", error.getErrorCode());
    }
}
