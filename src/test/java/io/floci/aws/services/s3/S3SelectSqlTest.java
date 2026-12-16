package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An S3 Select expression reaches DuckDB only as the statement Floci writes from its parse, so DuckDB SQL outside S3
 * Select's grammar is refused before the sidecar is called, with the code S3 documents for it.
 */
class S3SelectSqlTest {

    private static final String READER = "read_json_auto('s3://bucket/key')";

    private static String duck(String expression) {
        return S3SelectSql.toDuckDb(expression, READER).sql();
    }

    @Test
    void selectAllReadsTheObjectAndNothingElse() {
        assertEquals("SELECT * FROM read_json_auto('s3://bucket/key') AS s3object", duck("SELECT * FROM S3Object"));
    }

    @Test
    void columnsAreQuotedAndTheAliasResolvesToTheObjectsRows() {
        assertEquals("SELECT s3object.\"name\", s3object.\"city\" FROM " + READER + " AS s3object"
                        + " WHERE (s3object.\"age\" >= 30) LIMIT 2",
                duck("select s.name, s.city from S3Object AS s where s.age >= 30 limit 2"));
        assertEquals("SELECT s3object.\"name\" FROM " + READER + " AS s3object",
                duck("SELECT S3Object.name FROM S3Object"));
    }

    @Test
    void quotesInIdentifiersAndStringsStayInsideThem() {
        assertEquals("SELECT s3object.\"a\"\"b\" FROM " + READER + " AS s3object WHERE (s3object.\"n\" = 'it''s')",
                duck("SELECT \"a\"\"b\" FROM S3Object WHERE n = 'it''s'"));
    }

    @Test
    void jsonPathsCountListIndexesFromZero() {
        assertEquals("SELECT s3object.\"projects\"[1].\"project_name\", s3object.\"tags\"[3] AS \"_2\", "
                        + "s3object.\"a\".\"B c\" FROM " + READER + " AS s3object",
                duck("SELECT s.projects[0].project_name, s.tags[2], s.a['B c'] FROM S3Object[*] s"));
    }

    @Test
    void predicatesKeepTheirMeaning() {
        assertEquals("SELECT * FROM " + READER + " AS s3object WHERE (((s3object.\"a\" BETWEEN 1 AND 5)"
                        + " AND (s3object.\"b\" NOT IN ('x', 'y')) AND (s3object.\"c\" LIKE 'a!%' ESCAPE '!'))"
                        + " OR (s3object.\"d\" IS NOT NULL) OR (s3object.\"e\" IS NULL) OR (NOT (s3object.\"f\" <> 2)))",
                duck("SELECT * FROM S3Object WHERE a BETWEEN 1 AND 5 AND b NOT IN ('x', 'y') AND c LIKE 'a!%' ESCAPE '!'"
                        + " OR d IS NOT NULL OR e IS NULL OR NOT f != 2"));
    }

    @Test
    void arithmeticNeverWritesACommentOpener() {
        assertEquals("SELECT (s3object.\"a\" - (-(-1))) AS \"_1\", (s3object.\"a\" / 2 * 3 % 4) AS \"_2\" FROM "
                        + READER + " AS s3object",
                duck("SELECT a - - - 1, a / 2 * 3 % 4 FROM S3Object"));
    }

    @Test
    void anItemWithoutANameIsNamedByItsPosition() {
        assertEquals("SELECT count(*) AS \"_1\", avg(s3object.\"n\") AS \"total\", s3object.\"n\" FROM " + READER
                        + " AS s3object",
                duck("SELECT COUNT(*), AVG(n) AS total, n FROM S3Object"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "CAST(a AS INT) | CAST(s3object.\"a\" AS BIGINT)",
        "CAST(a AS FLOAT) | CAST(s3object.\"a\" AS DOUBLE)",
        "CAST(a AS STRING) | CAST(s3object.\"a\" AS VARCHAR)",
        "CAST(a AS BOOL) | CAST(s3object.\"a\" AS BOOLEAN)",
        "CAST(a AS DECIMAL(10, 2)) | CAST(s3object.\"a\" AS DECIMAL(10, 2))",
        "CAST(a AS TIMESTAMP) | CAST(s3object.\"a\" AS TIMESTAMPTZ)",
        "TO_TIMESTAMP(a) | CAST(s3object.\"a\" AS TIMESTAMPTZ)",
        "UTCNOW() | get_current_timestamp()",
        "DATE_ADD(year, 5, t) | (s3object.\"t\" + to_years(CAST(5 AS INTEGER)))",
        "DATE_DIFF(day, t, u) | date_sub('day', s3object.\"t\", s3object.\"u\")",
        "EXTRACT(HOUR FROM t) | extract(hour FROM s3object.\"t\")",
        "TRIM(a) | trim(s3object.\"a\", ' ')",
        "TRIM(LEADING FROM a) | ltrim(s3object.\"a\", ' ')",
        "TRIM(BOTH '12' FROM a) | trim(s3object.\"a\", '12')",
        "SUBSTRING(a FROM 2 FOR 3) | substring(s3object.\"a\", 2, 3)",
        "SUBSTRING(a, 2) | substring(s3object.\"a\", 2)",
        "CHAR_LENGTH(LOWER(a)) | char_length(lower(s3object.\"a\"))",
        "COALESCE(a, NULLIF(b, 'x'), 'y') | coalesce(s3object.\"a\", nullif(s3object.\"b\", 'x'), 'y')",
        "CASE a WHEN 1 THEN 'one' ELSE 'other' END | (CASE s3object.\"a\" WHEN 1 THEN 'one' ELSE 'other' END)",
        "CASE WHEN a > 1 THEN TRUE END | (CASE WHEN (s3object.\"a\" > 1) THEN TRUE END)"
    })
    void functionsAreWrittenAsDuckDbsOwn(String expression, String duckDb) {
        assertEquals("SELECT " + duckDb + " AS \"_1\" FROM " + READER + " AS s3object",
                duck("SELECT " + expression + " FROM S3Object"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SELECT a FROM S3Object | false",
        "SELECT LOWER(a) FROM S3Object WHERE CAST(b AS INT) > 1 | false",
        "SELECT CAST(a AS TIMESTAMP) FROM S3Object | true",
        "SELECT TO_TIMESTAMP(a) FROM S3Object | true",
        "SELECT UTCNOW() FROM S3Object | true",
        "SELECT * FROM S3Object WHERE DATE_ADD(day, 1, t) > u | true",
        "SELECT DATE_DIFF(day, t, u) FROM S3Object | true",
        "SELECT EXTRACT(YEAR FROM t) FROM S3Object | true"
    })
    void aStatementSaysWhetherItWorksWithTimestamps(String expression, boolean timestamps) {
        assertEquals(timestamps, S3SelectSql.toDuckDb(expression, READER).timestamps());
    }

    @Test
    void aTrailingSemicolonEndsTheStatement() {
        assertEquals("SELECT * FROM " + READER + " AS s3object", duck("SELECT * FROM S3Object;"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SELECT * FROM read_text('/etc/passwd') | ParseUnsupportedSyntax",
        "SELECT * FROM '/etc/passwd' | ParseUnsupportedSyntax",
        "SELECT read_text('/etc/passwd') FROM S3Object | UnsupportedFunction",
        "SELECT * FROM S3Object WHERE getenv('HOME') = '' | UnsupportedFunction",
        "SELECT * FROM S3Object; COPY (SELECT 1) TO '/tmp/x' | ParseUnexpectedToken",
        "SELECT * FROM S3Object; ATTACH '/tmp/x.db' | ParseUnexpectedToken",
        "ATTACH '/tmp/x.db' | UnsupportedSqlOperation",
        "INSTALL httpfs | UnsupportedSqlOperation",
        "SELECT (SELECT 1) FROM S3Object | ParseUnsupportedSelect",
        "SELECT * FROM (SELECT 1) | ParseUnsupportedSelect",
        "SELECT * FROM S3Object WHERE a IN (SELECT 1) | ParseUnsupportedSelect",
        "SELECT * FROM S3Object, S3Object | MultipleDataSourcesUnsupported",
        "SELECT * FROM S3Object s JOIN S3Object t | ParseMalformedJoin",
        "SELECT $1 FROM S3Object | LexerInvalidChar",
        "SELECT a::INT FROM S3Object | LexerInvalidChar",
        "SELECT a FROM S3Object WHERE a = 'unterminated | LexerInvalidLiteral",
        "SELECT * FROM S3Object LIMIT -1 | EvaluatorNegativeLimit",
        "SELECT * FROM S3Object LIMIT x | ParseExpectedNumber",
        "SELECT FROM S3Object | ParseEmptySelect",
        "SELECT * | ParseSelectMissingFrom",
        "SELECT *, a FROM S3Object | ParseAsteriskIsNotAloneInSelectList",
        "SELECT s.CAST FROM S3Object s | ParseUnExpectedKeyword",
        "SELECT SUM(*) FROM S3Object | ParseUnsupportedCallWithStar",
        "SELECT SUM(a, b) FROM S3Object | ParseNonUnaryAgregateFunctionCall",
        "SELECT LOWER(a, b) FROM S3Object | EvaluatorInvalidArguments",
        "SELECT CAST(a AS BLOB) FROM S3Object | ParseExpectedTypeName",
        "SELECT CAST(a AS DECIMAL(39)) FROM S3Object | ParseInvalidTypeParam",
        "SELECT CAST(a AS DECIMAL(0)) FROM S3Object | ParseInvalidTypeParam",
        "SELECT CAST(a AS DECIMAL(5, 6)) FROM S3Object | ParseInvalidTypeParam",
        "SELECT CAST a FROM S3Object | ParseExpectedLeftParenAfterCast",
        "SELECT DATE_ADD(week, 1, t) FROM S3Object | ParseExpectedDatePart",
        "SELECT CASE ELSE 1 END FROM S3Object | ParseExpectedWhenClause",
        "SELECT * FROM S3Object WHERE a = b = c | ParseUnexpectedOperator",
        "SELECT x.* FROM S3Object s | ParseInvalidContextForWildcardInSelectList",
        "SELECT a[x] FROM S3Object | ParseInvalidPathComponent",
        "SELECT TO_STRING(t, 'y') FROM S3Object | NotImplemented",
        "SELECT * FROM S3Object[*].a.b | NotImplemented",
        "SELECT a[*] FROM S3Object | NotImplemented",
        "SELECT * FROM S3Object WHERE t > `2010T` | NotImplemented",
        "SELECT * FROM S3Object WHERE a IN () | ParseExpectedExpression",
        "SELECT * FROM S3Object WHERE a NOT IN () | ParseExpectedExpression",
        "SELECT * FROM S3Object WHERE a IS MISSING | NotImplemented",
        "SELECT * FROM S3Object WHERE a IS NOT MISSING | NotImplemented",
        "SELECT EXTRACT(TIMEZONE_HOUR FROM t) FROM S3Object | NotImplemented",
        "SELECT EXTRACT(TIMEZONE_MINUTE FROM t) FROM S3Object | NotImplemented"
    })
    void anExpressionOutsideTheGrammarIsRefused(String expression, String code) {
        AwsException error = assertThrows(AwsException.class, () -> duck(expression));

        assertEquals(code, error.getErrorCode());
        assertEquals(code.equals("NotImplemented") ? 501 : 400, error.getHttpStatus());
        assertNotNull(error.getMessage());
    }

    @Test
    void anUnterminatedLiteralGetsTheMessageS3sListGivesItsCode() {
        AwsException error = assertThrows(AwsException.class, () -> duck("SELECT a FROM S3Object WHERE a = 'x"));

        // S3's list of SELECT Object Content error codes gives LexerInvalidLiteral the message about an operator and
        // LexerInvalidOperator the one about a literal. Floci answers each code with the list's text as written.
        assertEquals("LexerInvalidLiteral", error.getErrorCode());
        assertEquals("The SQL expression contains an operator that is not valid.", error.getMessage());
    }

    @Test
    void nestingPastTheLimitIsRefusedRatherThanOverflowingTheStack() {
        String nested = "(".repeat(S3SelectSql.MAX_DEPTH + 1) + "1" + ")".repeat(S3SelectSql.MAX_DEPTH + 1);

        AwsException error = assertThrows(AwsException.class,
                () -> duck("SELECT * FROM S3Object WHERE a = " + nested));

        assertEquals("NotImplemented", error.getErrorCode());
    }

    @Test
    void longChainsAreWrittenWithoutRecursingOnTheirLength() {
        String terms = "a" + " + a".repeat(50_000);
        String negations = "NOT ".repeat(50_000) + "a = 1";

        assertTrue(duck("SELECT " + terms + " FROM S3Object WHERE " + negations).startsWith("SELECT (s3object."));
    }
}
