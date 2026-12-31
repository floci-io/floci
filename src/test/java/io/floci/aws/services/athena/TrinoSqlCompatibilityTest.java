package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import static io.floci.aws.services.athena.AthenaTestZones.MORE_THAN_HAVE_CASTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrinoSqlCompatibilityTest {

    /** A value of one of two zones, and what it is carried as with the instant and the zone of each. */
    private static final String IN_TOKYO = " AT TIME ZONE 'Asia/Tokyo'";
    private static final String TS_IN_TOKYO = "ts" + IN_TOKYO;
    private static final String ZONED_TS = "CAST(floci_at_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo)";
    private static final String MIXED = "COALESCE(" + TS_IN_TOKYO + ", ts AT TIME ZONE 'Europe/London')";
    private static final String CARRIED = "COALESCE(floci_zoned(" + ZONED_TS + "), "
            + "floci_zoned(CAST(floci_at_timezone(ts, 'Europe/London') AS tstz_Europe_sLondon)))";

    private static final String ZONED_CREATED = "CAST(floci_at_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo)";

    @Test
    void regexpLikeIsAMacroOverRegexpMatchesAndItsPatternIsLeftAsWritten() {
        assertTrue(TrinoSqlCompatibility.FUNCTION_MACROS.contains(
                "CREATE OR REPLACE MACRO regexp_like(s, p) AS regexp_matches(s, p);"));

        String sql = "SELECT id FROM t WHERE regexp_like(name, '(?i)^[a-z]+\\d{2}$')";
        assertEquals(sql, TrinoSqlCompatibility.translate(sql));
    }

    /** An unqualified call inside another macro would reach the one that hides DuckDB's {@code regexp_replace}. */
    @Test
    void theMacrosCallDuckDbsOwnRegexpReplaceByItsFullName() {
        String macros = TrinoSqlCompatibility.FUNCTION_MACROS;
        assertTrue(macros.contains("CREATE OR REPLACE MACRO regexp_replace(s, p) AS "
                + "system.main.regexp_replace(s, p, '', 'g'), (s, p, r) AS list_transform([system.main.regexp_replace(s, p, "));

        String others = macros.replace("MACRO regexp_replace(", "").replace("system.main.regexp_replace(", "");
        assertFalse(others.contains("regexp_replace("), others);

        String sql = "SELECT regexp_replace(name, '(a)', '\\$$1') FROM t";
        assertEquals(sql, TrinoSqlCompatibility.translate(sql));
    }

    @Test
    void dateParseBecomesStrptimeWithTheFormatInDuckDbSpecifiers() {
        assertEquals("SELECT date_trunc('millisecond', strptime(d, '%Y-%m-%d %H:%M:%S'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(d, '%Y-%m-%d %H:%i:%s')"));
        assertEquals("SELECT date_trunc('millisecond', strptime('June 3', '%B %-d'))",
                TrinoSqlCompatibility.translate("SELECT DATE_PARSE('June 3', '%M %e')"));
        assertEquals("SELECT date_trunc('millisecond', strptime(x, '%I:%M:%S %p %H:%M:%S %A %%'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%r %T %W %%')"));
    }

    @Test
    void dateParseTranslatesItsArgumentAndLeavesAComputedFormatAlone() {
        assertEquals("SELECT date_trunc('millisecond', strptime(CAST(x AS VARCHAR), '%Y'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(CAST(x AS VARCHAR), '%Y')"));
        assertEquals("SELECT date_parse(x, fmt)", TrinoSqlCompatibility.translate("SELECT date_parse(x, fmt)"));
        assertEquals("SELECT 'date_parse(x, ''%i'')'", TrinoSqlCompatibility.translate("SELECT 'date_parse(x, ''%i'')'"));
        assertEquals("SELECT my_date_parse(x, '%i')", TrinoSqlCompatibility.translate("SELECT my_date_parse(x, '%i')"));
    }

    @Test
    void dateParseReadsUpToNineFractionDigitsAndIsoWeekDates() {
        assertEquals("SELECT list_transform([x], lambda floci_s: coalesce(date_trunc('millisecond',"
                        + " try_strptime(floci_s, '%Y-%m-%d %H:%M:%S.%f')), date_trunc('millisecond',"
                        + " strptime(floci_s, '%Y-%m-%d %H:%M:%S.%n'))))[1]",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%Y-%m-%d %H:%i:%s.%f')"));
        assertEquals("SELECT date_trunc('millisecond', strptime(x, '%G-%V-%a'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%x-%v-%a')"));
    }

    @Test
    void dateParseWritesItsArgumentOnceSoNestedCallsGrowLinearly() {
        String sql = "x";
        for (int depth = 0; depth < 20; depth++) {
            sql = "CAST(date_parse(" + sql + ", '%y %H:%i:%s.%f') AS VARCHAR)";
        }

        assertTrue(TrinoSqlCompatibility.translate("SELECT " + sql).length() < 400 * 20);
    }

    @Test
    void dateParseTakesAnUnknownSpecifierAsItsLetter() {
        assertEquals("SELECT date_trunc('millisecond', strptime(x, '%Yz n G q A B - %%'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%Y%z %n %G %q %A %B %- %%')"));
        assertEquals("SELECT date_trunc('millisecond', strptime(x, '%Y'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%Y%')"));
        assertEquals("SELECT date_trunc('millisecond', strptime(x, '%Y%%f'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%Y%%f')"));
    }

    @Test
    void dateParseRefusesTheWeekSpecifiersTrinoRefuses() {
        for (char specifier : "wUuVXD".toCharArray()) {
            assertEquals("SELECT CASE WHEN (x) IS NULL THEN NULL ELSE CAST(error('INVALID_FUNCTION_ARGUMENT: %"
                            + specifier + " not supported in date format string') AS TIMESTAMP) END",
                    TrinoSqlCompatibility.translate("SELECT date_parse(x, '%Y-%" + specifier + "')"));
        }
    }

    @Test
    void dateParsePutsATwoDigitYearInTrinosCenturyAndATimeOnUnixEpochDay() {
        assertEquals("SELECT floci_two_digit_year(date_trunc('millisecond', strptime(x, '%y-%m-%d')))",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%y-%m-%d')"));
        assertEquals("SELECT (date_trunc('millisecond', strptime(x, '%H:%M')) + INTERVAL 70 YEAR)",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%H:%i')"));
        assertEquals("SELECT (date_trunc('millisecond', strptime(x, '%%Y%%%H')) + INTERVAL 70 YEAR)",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, '%%Y%%%H')"));
    }

    @Test
    void dateParseReadsAFormatWithACommentBesideIt() {
        assertEquals("SELECT date_trunc('millisecond', strptime(x, '%Y-%m-%d'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(x, /* format (iso) */ '%Y-%m-%d' -- day\n)"));
        assertEquals("SELECT date_trunc('millisecond', strptime(x -- input\n, '%Y'))",
                TrinoSqlCompatibility.translate("SELECT date_parse(x -- input\n, '%Y')"));
    }

    @Test
    void castToATrinoArrayTypeBecomesADuckDbList() {
        assertEquals("SELECT CAST(json_parse(col) AS JSON[]) FROM t",
                TrinoSqlCompatibility.translate("SELECT CAST(json_parse(col) AS ARRAY<JSON>) FROM t"));
        assertEquals("SELECT cast(x as BIGINT[])", TrinoSqlCompatibility.translate("SELECT cast(x as ARRAY(BIGINT))"));
    }

    @Test
    void mapsRowsAndNestingAreTranslatedToo() {
        assertEquals("SELECT TRY_CAST(x AS MAP(VARCHAR, BIGINT[]))",
                TrinoSqlCompatibility.translate("SELECT TRY_CAST(x AS MAP<VARCHAR, ARRAY(BIGINT)>)"));
        assertEquals("SELECT CAST(x AS STRUCT(a BIGINT, \"b c\" VARCHAR[]))",
                TrinoSqlCompatibility.translate("SELECT CAST(x AS ROW(a BIGINT, \"b c\" ARRAY<VARCHAR>))"));
        assertEquals("SELECT CAST(CAST(x AS JSON[]) AS VARCHAR[])",
                TrinoSqlCompatibility.translate("SELECT CAST(CAST(x AS ARRAY<JSON>) AS ARRAY<VARCHAR>)"));
    }

    @Test
    void typesDuckDbAlreadySpellsTheSameWayAreKept() {
        assertEquals("SELECT CAST(p AS DECIMAL(10,2)), CAST(s AS VARCHAR(5)), CAST(t AS TIMESTAMP)",
                TrinoSqlCompatibility.translate(
                        "SELECT CAST(p AS DECIMAL(10,2)), CAST(s AS VARCHAR(5)), CAST(t AS TIMESTAMP)"));
    }

    @Test
    void literalsQuotedIdentifiersCommentsAndLookalikeNamesAreLeftAlone() {
        String sql = "SELECT 'CAST(x AS ARRAY<JSON>)' AS s, \"cast(\" AS q, podcast(1), x AS y -- CAST(x AS ARRAY<JSON>)\n"
                + "FROM t /* CAST(y AS ARRAY<JSON>) */";

        assertEquals(sql, TrinoSqlCompatibility.translate(sql));
    }

    @Test
    void quotedRowFieldNamesKeepTheirEscapedQuotesAndCommas() {
        assertEquals("SELECT CAST(x AS STRUCT(\"a\"\"b\" INTEGER[], \"c,d\" BIGINT))",
                TrinoSqlCompatibility.translate("SELECT CAST(x AS ROW(\"a\"\"b\" ARRAY<INTEGER>, \"c,d\" BIGINT))"));
    }

    @Test
    void commentsInsideATargetTypeDoNotStopItsTranslation() {
        assertEquals("SELECT CAST(x AS JSON[])", TrinoSqlCompatibility.translate("SELECT CAST(x AS ARRAY /* note */ <JSON>)"));
        assertEquals("SELECT CAST(x AS STRUCT(a VARCHAR[]))",
                TrinoSqlCompatibility.translate("SELECT CAST(x AS ROW(a -- note\n ARRAY<VARCHAR>))"));
    }

    @Test
    void unnamedRowFieldsGetPositionalNames() {
        assertEquals("SELECT CAST(ROW(1, 'x') AS STRUCT(field0 BIGINT, field1 VARCHAR[], field2 DOUBLE PRECISION))",
                TrinoSqlCompatibility.translate(
                        "SELECT CAST(ROW(1, 'x') AS ROW(BIGINT, ARRAY<VARCHAR>, DOUBLE PRECISION))"));
    }

    @Test
    void anArrayTypeWrittenAfterItsElementBecomesADuckDbList() {
        assertEquals("SELECT CAST(x AS bigint[]), TRY_CAST(x AS bigint[][]), CAST(x AS json[][])",
                TrinoSqlCompatibility.translate(
                        "SELECT CAST(x AS bigint array), TRY_CAST(x AS bigint ARRAY /* of */ array), CAST(x AS array(json) array)"));
        assertEquals("SELECT CAST(x AS decimal(10,2)[]), CAST(x AS timestamp with time zone[]), CAST(x AS MAP(varchar, bigint[])[])",
                TrinoSqlCompatibility.translate("SELECT CAST(x AS decimal(10,2)array), "
                        + "CAST(x AS timestamp(3) with time zone array), CAST(x AS map(varchar, bigint array) array)"));
        assertEquals("SELECT CAST(x AS bigarray), CAST(x AS integer array[2])",
                TrinoSqlCompatibility.translate("SELECT CAST(x AS bigarray), CAST(x AS integer array[2])"));
    }

    @Test
    void aRowFieldThatIsOnlyAnArrayTypeHasNoName() {
        assertEquals("SELECT CAST(x AS STRUCT(field0 bigint[], field1 double precision[], field2 decimal(10,2)[][], field3 json[]))",
                TrinoSqlCompatibility.translate(
                        "SELECT CAST(x AS ROW(bigint array, double precision array, decimal(10,2) array array, array(json)))"));
        assertEquals("SELECT CAST(x AS STRUCT(a bigint[], \"b c\" json[][], array bigint, d timestamp with time zone[])[])",
                TrinoSqlCompatibility.translate("SELECT CAST(x AS ROW(a bigint array, \"b c\" array(json) array, "
                        + "array bigint, d timestamp(3) with time zone array) array)"));
    }

    @Test
    void aCommentMayStandBetweenAFunctionAndItsParenthesis() {
        assertEquals("SELECT CAST /* a (note) */ (x AS JSON[]), TRY_CAST -- a (note\n (x AS BIGINT[])",
                TrinoSqlCompatibility.translate(
                        "SELECT CAST /* a (note) */ (x AS ARRAY<JSON>), TRY_CAST -- a (note\n (x AS ARRAY(BIGINT))"));
        assertEquals("SELECT json_extract /* ( */ (col, '/a b'), date_trunc('millisecond', strptime(x, '%Y'))",
                TrinoSqlCompatibility.translate(
                        "SELECT json_extract /* ( */ (col, '$[\"a b\"]'), date_parse /* ( */ (x, '%Y')"));
        String sql = "SELECT cast /* (x AS ARRAY<JSON>) */, date_parse -- (x, '%Y')\n FROM t";
        assertEquals(sql, TrinoSqlCompatibility.translate(sql));
    }

    @Test
    void literalJsonPathsBecomeJsonPointersThatCanNameAnyMember() {
        assertEquals("SELECT json_extract_scalar(col, '/a/b c/0')",
                TrinoSqlCompatibility.translate("SELECT json_extract_scalar(col, '$.a[\"b c\"][0]')"));
        assertEquals("SELECT JSON_EXTRACT(col, '/a\"b'), json_size(col, '/x~1y~0z'), json_extract(col, '')",
                TrinoSqlCompatibility.translate(
                        "SELECT JSON_EXTRACT(col, '$[\"a\\\"b\"]'), json_size(col, '$[\"x/y~z\"]'), json_extract(col, '$')"));
        assertEquals("SELECT json_extract_scalar(col, '/it''s')",
                TrinoSqlCompatibility.translate("SELECT json_extract_scalar(col, '$[\"it''s\"]')"));
    }

    @Test
    void wildcardAndComputedPathsAreLeftForDuckDb() {
        String sql = "SELECT json_extract(col, '$.a[*]'), json_extract_scalar(col, p), json_size(col, '$..a')";

        assertEquals(sql, TrinoSqlCompatibility.translate(sql));
    }

    /** The shape of a facet query: one row per (column name, value) pair of each source row. */
    @Test
    void aMultiArgumentUnnestBecomesALateralSubqueryWithOneUnnestPerArray() {
        assertEquals("SELECT facet.column_name, facet.value FROM events "
                        + "CROSS JOIN LATERAL (SELECT unnest(ARRAY['region', 'status']), "
                        + "unnest(ARRAY[CAST(region AS VARCHAR), status])) AS facet (column_name, value) "
                        + "WHERE facet.value <> ''",
                TrinoSqlCompatibility.translate("SELECT facet.column_name, facet.value FROM events "
                        + "CROSS JOIN UNNEST(ARRAY['region', 'status'], ARRAY[CAST(region AS VARCHAR), status]) "
                        + "AS facet (column_name, value) WHERE facet.value <> ''"));
    }

    /** Access Graph's facet query writes the source over several lines, as some clients send CRLF. */
    @Test
    void aMultiLineUnnestIsRewrittenWhateverItsLineBreaks() {
        for (String lineBreak : List.of("\n", "\r\n")) {
            String sql = String.join(lineBreak, "FROM \"flagged_raw_data\"", "\tCROSS JOIN UNNEST(",
                    "\t\tARRAY['identity', 'target_resource'],", "\t\tARRAY[CAST(identity AS VARCHAR), target_resource]",
                    "\t) AS facet (column_name, value)", "\tWHERE facet.value <> ''");

            assertEquals("FROM \"flagged_raw_data\"" + lineBreak + "\tCROSS JOIN LATERAL (SELECT "
                            + "unnest(ARRAY['identity', 'target_resource']), "
                            + "unnest(ARRAY[CAST(identity AS VARCHAR), target_resource])) AS facet (column_name, value)"
                            + lineBreak + "\tWHERE facet.value <> ''",
                    TrinoSqlCompatibility.translate(sql));
        }
    }

    @Test
    void aFirstCommaOrLeftJoinSourceAndAnAliasWithoutAsAreRewrittenToo() {
        assertEquals("SELECT * FROM LATERAL (SELECT unnest(a), unnest(b)) AS u (x, y)",
                TrinoSqlCompatibility.translate("SELECT * FROM UNNEST(a, b) AS u (x, y)"));
        assertEquals("SELECT * FROM t, LATERAL (SELECT unnest(a), unnest(b)) AS u (x, y)",
                TrinoSqlCompatibility.translate("SELECT * FROM t, UNNEST(a, b) u (x, y)"));
        assertEquals("SELECT * FROM t LEFT JOIN LATERAL (SELECT unnest(a), unnest(b)) AS u (x, y) ON TRUE",
                TrinoSqlCompatibility.translate("SELECT * FROM t LEFT JOIN unnest (a, b) AS u (x, y) ON TRUE"));
    }

    /** Commas inside an array, a call, a literal or a CASE belong to that argument, not to UNNEST's list. */
    @Test
    void commasInsideAnUnnestArgumentDoNotSplitIt() {
        assertEquals("SELECT * FROM t CROSS JOIN LATERAL (SELECT unnest(ARRAY[f(a, b), 'c,d']), "
                        + "unnest(ARRAY[CASE WHEN k IN ('x', 'y') THEN NULL ELSE k END, z])) AS u (p, q)",
                TrinoSqlCompatibility.translate("SELECT * FROM t CROSS JOIN UNNEST(ARRAY[f(a, b), 'c,d'], "
                        + "ARRAY[CASE WHEN k IN ('x', 'y') THEN NULL ELSE k END, z]) AS u (p, q)"));
    }

    @Test
    void eachUnnestArgumentIsTranslatedItself() {
        assertEquals("SELECT * FROM t CROSS JOIN LATERAL (SELECT unnest(CAST(json_parse(a) AS JSON[])), "
                        + "unnest(b)) AS u (x, y)",
                TrinoSqlCompatibility.translate(
                        "SELECT * FROM t CROSS JOIN UNNEST(CAST(json_parse(a) AS ARRAY<JSON>), b) AS u (x, y)"));
    }

    /** A line comment in an argument would otherwise run on over the rest of the rewritten source. */
    @Test
    void commentsInAnUnnestSourceAreDroppedAndQuotedNamesKeepTheirQuoting() {
        assertEquals("SELECT * FROM t CROSS JOIN LATERAL (SELECT unnest(a), unnest(b)) AS \"U\" (\"Key\", \"v w\")",
                TrinoSqlCompatibility.translate("SELECT * FROM t CROSS JOIN UNNEST(a -- names\n, b /* values */) "
                        + "/* c */ AS -- d\n \"U\" (\"Key\" /* k */, \"v w\" -- v\n)"));
    }

    /**
     * Without a column list there is nothing to name the subquery's columns; with WITH ORDINALITY, a list that
     * doesn't name every array, a clause keyword where an alias would be, or an alias whose quote never closes, the
     * source is left for DuckDB to report. So is a function only named like it.
     */
    @Test
    void unnestSourcesTheRewriteCannotKeepFaithfulAreLeftAsWritten() {
        for (String sql : List.of(
                "SELECT * FROM t CROSS JOIN UNNEST(a, b) AS u",
                "SELECT * FROM t CROSS JOIN UNNEST(a, b) WHERE (x, y) = (1, 2)",
                "SELECT * FROM t CROSS JOIN UNNEST(a, b) WITH ORDINALITY AS u (x, y, n)",
                "SELECT * FROM t CROSS JOIN UNNEST(a, b) AS u (x)",
                "SELECT * FROM t CROSS JOIN UNNEST(a, b) AS u (x, y + 1)",
                "SELECT * FROM t CROSS JOIN UNNEST(a, b) AS \"u (x, y)",
                "SELECT * FROM t CROSS JOIN UNNEST(a) AS u (x)",
                "SELECT * FROM t CROSS JOIN my_unnest(a, b) AS u (x, y)",
                "SELECT * FROM t CROSS JOIN my_schema.unnest(a, b) AS u (x, y)",
                "SELECT * FROM t CROSS JOIN UNNEST(a, b")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
    }

    @Test
    void unnestInsideALiteralAQuotedIdentifierOrACommentIsNotRewritten() {
        String sql = "SELECT 'UNNEST(a, b) AS u (x, y)' AS \"UNNEST(a, b) AS u (x, y)\" "
                + "/* UNNEST(a, b) AS u (x, y) */ FROM t -- UNNEST(a, b) AS u (x, y)";

        assertEquals(sql, TrinoSqlCompatibility.translate(sql));
    }

    @Test
    void everyMultiArgumentUnnestInTheQueryIsRewritten() {
        assertEquals("SELECT * FROM t CROSS JOIN LATERAL (SELECT unnest(a), unnest(b)) AS u (x, y) "
                        + "CROSS JOIN LATERAL (SELECT unnest(c), unnest(d)) AS v (p, q)",
                TrinoSqlCompatibility.translate("SELECT * FROM t CROSS JOIN UNNEST(a, b) AS u (x, y) "
                        + "CROSS JOIN UNNEST(c, d) AS v (p, q)"));
    }

    @Test
    void aValueWrittenWithALiteralZoneIsCastToTheZonesType() {
        assertEquals("SELECT CAST(with_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo) FROM t",
                TrinoSqlCompatibility.translate("SELECT with_timezone(created, 'Asia/Tokyo') FROM t"));
        assertEquals("SELECT CAST(WITH_TIMEZONE (created /* wall */ , -- zone\n'+05:45') AS tstz__p05_c45)",
                TrinoSqlCompatibility.translate("SELECT WITH_TIMEZONE (created /* wall */ , -- zone\n'+05:45')"));
        assertEquals("SELECT CAST(from_iso8601_timestamp('2026-12-02T17:22:50.946+09:00') AS tstz__p09_c00)",
                TrinoSqlCompatibility.translate("SELECT from_iso8601_timestamp('2026-12-02T17:22:50.946+09:00')"));
        assertEquals("SELECT CAST(from_iso8601_timestamp('2026-12-02T17:22-05:00') AS tstz__m05_c00)",
                TrinoSqlCompatibility.translate("SELECT from_iso8601_timestamp('2026-12-02T17:22-05:00')"));
    }

    @Test
    void aZoneTypeIsGivenWhereverTheValueIsWritten() {
        assertEquals("WITH z AS (SELECT CAST(with_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo) AS ts FROM t) "
                        + "SELECT to_iso8601(max(ts)) FROM z",
                TrinoSqlCompatibility.translate("WITH z AS (SELECT with_timezone(created, 'Asia/Tokyo') AS ts FROM t) "
                        + "SELECT to_iso8601(max(ts)) FROM z"));
        assertEquals("SELECT to_iso8601(CAST(with_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo)), count(*) FROM t "
                        + "GROUP BY CAST(with_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo)",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(with_timezone(created, 'Asia/Tokyo')), count(*) FROM t "
                        + "GROUP BY with_timezone(created, 'Asia/Tokyo')"));
        assertEquals("SELECT CAST(with_timezone(CAST(CAST(from_iso8601_timestamp('2026-12-02T17:22+09:00') AS tstz__p09_c00)"
                        + " AS TIMESTAMP), 'America/New_York') AS tstz_America_sNew__York)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(CAST(from_iso8601_timestamp('2026-12-02T17:22+09:00')"
                        + " AS TIMESTAMP), 'America/New_York')"));
        assertEquals("SELECT to_iso8601(CAST(floci_at_timezone(CAST(with_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo),"
                        + " 'America/New_York') AS tstz_America_sNew__York))",
                TrinoSqlCompatibility.translate(
                        "SELECT to_iso8601(with_timezone(created, 'Asia/Tokyo') AT TIME ZONE 'America/New_York')"));
    }

    /** Probed on Athena engine version 3 (2026-12-16 and 2026-12-17), but for UTC+00:00. */
    @Test
    void aZoneIsNamedAsAthenaShowsIt() {
        for (String utc : List.of("utc", "Etc/UTC", "GMT", "Etc/GMT", "Zulu", "UCT", "UT", "Universal", "Greenwich",
                "GMT0", "Etc/GMT+0", "Z", "+00:00", "-00:00", "UTC+00:00", "Etc/UTC+0", "Etc/UTC-0", "Etc/UT+0", "UT+0",
                "UTC+0", "UTC-0", "GMT+0", "GMT-0", "Etc/GMT0", "Etc/GMT-0", "Etc/UT", "Etc/UCT", "Etc/Universal", "+0000",
                "z", "zulu", "ZULU", "etc/utc")) {
            assertEquals("SELECT with_timezone(created, 'UTC')",
                    TrinoSqlCompatibility.translate("SELECT with_timezone(created, '" + utc + "')"));
        }
        for (String tokyo : List.of("+09:00", "Etc/GMT-9", "UTC+09:00", "GMT+09:00", "gmt+09:00", "UTC+9",
                "UTC+09", "GMT+9", "UT+09:00", "Etc/UTC+09:00", "Etc/UT+9", "+0900", "+9")) {
            assertEquals("SELECT CAST(with_timezone(created, '+09:00') AS tstz__p09_c00)",
                    TrinoSqlCompatibility.translate("SELECT with_timezone(created, '" + tokyo + "')"));
        }
        assertEquals("SELECT CAST(with_timezone(created, '-05:00') AS tstz__m05_c00)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(created, 'Etc/GMT+5')"));
        assertEquals("SELECT CAST(with_timezone(created, '-09:00') AS tstz__m09_c00)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(created, 'Etc/GMT+09:00')"));
        assertEquals("SELECT CAST(with_timezone(created, 'Japan') AS tstz_Japan)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(created, 'Japan')"));
        assertEquals("SELECT floci_to_iso8601_zoned(with_timezone(created, 'UTC'), 'UTC')",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(with_timezone(created, 'Z'))"));
    }

    @Test
    void onlyTheArgumentIsRenamedWhenACommentRepeatsTheZone() {
        assertEquals("SELECT CAST(with_timezone(created, '+09:00' /* '+9' */) AS tstz__p09_c00)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(created, '+9' /* '+9' */)"));
        assertEquals("SELECT CAST(with_timezone(created, /* '+9' */ '+09:00' -- '+9'\n) AS tstz__p09_c00)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(created, /* '+9' */ '+9' -- '+9'\n)"));
        assertEquals("SELECT with_timezone(created, 'UTC' /* 'Z' */)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(created, 'Z' /* 'Z' */)"));
    }

    /** Athena refuses the first four (probed 2026-12-17), and the rest are no spelling of an offset. */
    @Test
    void aNameThatIsNotUtcOrAnOffsetIsLeftAsWritten() {
        for (String zone : List.of("Etc/Z", "Etc/Zulu", "Etc/Greenwich", "Nowhere/Zone", "GMT9", "+900", "+09:", "+09:60")) {
            assertEquals("SELECT CAST(with_timezone(created, '" + zone + "') AS " + ZonedTimestampTypes.aliasFor(zone) + ")",
                    TrinoSqlCompatibility.translate("SELECT with_timezone(created, '" + zone + "')"));
        }
    }

    /** A value without a zone type is shown in UTC. */
    @Test
    void aZoneShownAsUtcOrOneThatIsComputedGetsNoType() {
        for (String sql : List.of(
                "SELECT with_timezone(created, 'UTC')",
                "SELECT with_timezone(created, zone) FROM t",
                "SELECT with_timezone(created, 'Asia/' || city) FROM t",
                "SELECT with_timezone(created, 'it''s')",
                "SELECT with_timezone(created, '')",
                "SELECT with_timezone(created, 'Asia/Tokyo', 1)",
                "SELECT with_timezone(created)",
                "SELECT from_iso8601_timestamp(s) FROM t",
                "SELECT from_iso8601_timestamp('2026-12-02T08:22:50Z')",
                "SELECT from_iso8601_timestamp('2026-12-02T08:22:50+00:00')",
                "SELECT from_iso8601_timestamp('2026-12-02')",
                "SELECT from_iso8601_timestamp('2026-12-02T08:22:50')",
                "SELECT my_with_timezone(created, 'Asia/Tokyo'), s.with_timezone(created, 'Asia/Tokyo')",
                "SELECT 'with_timezone(created, ''Asia/Tokyo'')', \"with_timezone(a, 'Asia/Tokyo')\"",
                "SELECT 1 -- with_timezone(created, 'Asia/Tokyo')")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
    }

    /** The translation of {@code sql} in a statement that also holds a value of a zone type. */
    private static String translateBesideAZonedValue(String sql) {
        String typed = " UNION SELECT CAST(with_timezone(c, 'Japan') AS tstz_Japan)";
        String translated = TrinoSqlCompatibility.translate(sql + " UNION SELECT with_timezone(c, 'Japan')");
        assertTrue(translated.endsWith(typed), translated);
        return translated.substring(0, translated.length() - typed.length());
    }

    /** DuckDB skips row groups for CAST(ts AS DATE) = d, but not for the macro. */
    @Test
    void aCastToDateIsKeptInAStatementWithoutAZoneType() {
        for (String sql : List.of(
                "SELECT CAST(created AS DATE), date(created), TRY_CAST(s AS date) FROM t",
                "SELECT 1 FROM t WHERE CAST(created AS DATE) = DATE '2026-12-02'",
                "SELECT date(with_timezone(created, 'UTC')), date(with_timezone(created, zone)) FROM t",
                "SELECT CAST(created AS DATE), 'tstz_x', tstz_id FROM t")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
        assertEquals("SELECT CAST(a AS date[])", TrinoSqlCompatibility.translate("SELECT CAST(a AS ARRAY(date))"));
    }

    /** floci-duck's zone types have no cast to DATE, and DuckDB reads date(x) as that cast. */
    @Test
    void aCastToDateBecomesAMacroThatReadsAZoneType() {
        assertEquals("SELECT floci_date(created ), floci_date(created), floci_try_date(s ) FROM t",
                translateBesideAZonedValue("SELECT CAST(created AS DATE), date(created), TRY_CAST(s AS date) FROM t"));
        assertEquals("SELECT floci_date(CAST(with_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo) )",
                translateBesideAZonedValue("SELECT CAST(with_timezone(created, 'Asia/Tokyo') AS DATE)"));
        assertEquals("SELECT floci_date(CAST(a AS TIMESTAMP[])[1])",
                translateBesideAZonedValue("SELECT DATE (CAST(a AS ARRAY<TIMESTAMP>)[1])"));
        for (String sql : List.of(
                "SELECT DATE '2026-12-02', CAST(d AS VARCHAR[]), to_date(s), t.date FROM t",
                "SELECT CAST(a AS DATE[]), 'CAST(x AS DATE)', \"date(x)\"",
                "INSERT INTO date (d, n) SELECT d, n FROM date",
                "INSERT INTO main.date (d, n) SELECT 1, 2",
                "CREATE TABLE IF NOT EXISTS date (d, n) AS SELECT 1, 2",
                "WITH date (d) AS (SELECT 1) SELECT d FROM date",
                "WITH a (x) AS (SELECT 1), date (d) AS (SELECT 2) SELECT d FROM date",
                "SELECT d FROM UNNEST(a) AS date (d)",
                "SELECT d FROM UNNEST(a) date (d)",
                "SELECT d FROM UNNEST(a) AS /* alias */ date (d)",
                "SELECT d FROM UNNEST(a) -- alias\n date (d)",
                "INSERT INTO main. /* schema */ date (d, n) SELECT 1, 2")) {
            assertEquals(sql, translateBesideAZonedValue(sql));
        }
    }

    @Test
    void aCallOfDateAfterAKeywordIsStillACall() {
        assertEquals("SELECT floci_date_part('day', floci_date(created)), a IS DISTINCT FROM floci_date(created) FROM t",
                translateBesideAZonedValue(
                        "SELECT extract(day FROM date(created)), a IS DISTINCT FROM date(created) FROM t"));
        assertEquals("SELECT 1 FROM t JOIN u ON floci_date(t.created) = u.d WHERE floci_date(created) > DATE '2026-12-02'",
                translateBesideAZonedValue(
                        "SELECT 1 FROM t JOIN u ON date(t.created) = u.d WHERE date(created) > DATE '2026-12-02'"));
    }

    /** DuckDB skips row groups for a filter on these too, and the text it is given is the one it was. */
    @Test
    void aReaderOfWallTimeIsKeptInAStatementWithoutAZoneType() {
        for (String sql : List.of(
                "SELECT 1 FROM t WHERE year(created) = 2026 AND date_trunc('day', created) = TIMESTAMP '2026-12-02'",
                "SELECT extract(hour FROM created), CAST(created AS varchar), week(created) FROM t",
                "SELECT hour(with_timezone(created, 'UTC')), day(with_timezone(created, zone)) FROM t",
                "SELECT hour(created AT TIME ZONE zone), hour(at_timezone(created, zone)) FROM t")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
    }

    @Test
    void aReaderOfWallTimeBecomesAMacroThatReadsAZoneType() {
        for (String field : List.of("year", "quarter", "month", "week", "day", "hour", "minute", "timezone_hour",
                "timezone_minute")) {
            String macro = "SELECT floci_date_part('" + field + "', created) FROM t";
            assertEquals(macro, translateBesideAZonedValue("SELECT " + field + "(created) FROM t"));
            assertEquals(macro, translateBesideAZonedValue("SELECT " + field.toUpperCase(Locale.ROOT) + " (created) FROM t"));
            assertEquals(macro, translateBesideAZonedValue("SELECT extract(" + field + " FROM created) FROM t"));
        }
        assertEquals("SELECT floci_date_part('isodow', created), floci_date_part('doy', created) FROM t",
                translateBesideAZonedValue("SELECT extract(DOW FROM created), extract(doy FROM created) FROM t"));
        assertEquals("SELECT floci_date_part('hour', CAST(with_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo))",
                translateBesideAZonedValue("SELECT hour(with_timezone(created, 'Asia/Tokyo'))"));
        assertEquals("SELECT floci_date_part('day', floci_date_trunc('month', floci_date(created)))",
                translateBesideAZonedValue(
                        "SELECT EXTRACT ( /* field */ DAY from date_trunc('month', date(created)))"));
        assertEquals("SELECT floci_date_trunc(unit, created), floci_varchar(created ), floci_varchar(n ) FROM t",
                translateBesideAZonedValue("SELECT date_trunc(unit, created), CAST(created AS varchar), "
                        + "TRY_CAST(n AS VARCHAR (10)) FROM t"));
    }

    /** A comment that ends an argument keeps its line break, so it does not run on over the parenthesis. */
    @Test
    void aReaderOfWallTimeKeepsTheCommentsInItsArgument() {
        assertEquals("SELECT floci_date_part('hour', created -- utc\n), floci_varchar(created -- utc\n )",
                translateBesideAZonedValue("SELECT hour(created -- utc\n), CAST(created -- utc\n AS varchar)"));
    }

    @Test
    void whatOnlyLooksLikeAReaderOfWallTimeIsKept() {
        for (String sql : List.of(
                "SELECT second(created), millisecond(created), extract(second FROM created) FROM t",
                "SELECT t.hour, hour, \"year\"(created), my_hour(created), s.day(created), dow(created) FROM t",
                "SELECT 'hour(created)', created /* day(created) */",
                "SELECT CAST(a AS VARCHAR[]), CAST(a AS BIGINT), CAST(a AS timestamp) FROM t",
                "INSERT INTO year (a, b) SELECT a, b FROM month",
                "WITH day (d) AS (SELECT 1) SELECT d FROM day",
                "SELECT d FROM UNNEST(a) AS hour (d)",
                "SELECT d FROM days day (d)",
                "SELECT d FROM s.\"my days\" /* alias */ date (d)",
                "SELECT d FROM t JOIN days year (d) ON true",
                "SELECT d FROM t, days month (d)",
                "WITH date_trunc(x) AS (SELECT 1) SELECT x FROM date_trunc",
                "SELECT date_trunc.x FROM (SELECT 1) AS date_trunc(x)",
                "SELECT date_trunc.x FROM days date_trunc (x)")) {
            assertEquals(sql, translateBesideAZonedValue(sql));
        }
        assertEquals("SELECT floci_date(a), floci_date(b), floci_date_part('day', b) FROM t JOIN u "
                        + "ON floci_date_part('day', t.b) IN (1, floci_date_part('day', u.b)), v WHERE floci_date(b) = c "
                        + "ORDER BY a, floci_date(b)",
                translateBesideAZonedValue("SELECT date(a), date(b), day(b) FROM t JOIN u "
                        + "ON day(t.b) IN (1, day(u.b)), v WHERE date(b) = c ORDER BY a, date(b)"));
        assertEquals("SELECT a, CASE floci_date_part('day', b) WHEN 1 THEN floci_date(b) END FROM t",
                translateBesideAZonedValue("SELECT a, CASE day(b) WHEN 1 THEN date(b) END FROM t"));
        assertEquals("SELECT a, NOT floci_date_part('day', b) = 1, a IS DISTINCT FROM floci_date_part('day', b) FROM t",
                translateBesideAZonedValue("SELECT a, NOT day(b) = 1, a IS DISTINCT FROM day(b) FROM t"));
    }

    /** DuckDB's dow is 0 on a Sunday, Trino's 7. */
    @Test
    void extractOfDowReadsTheIsoWeekdayInAnyStatement() {
        assertEquals("SELECT extract(isodow FROM created), EXTRACT ( /* day */ isodow FROM date(extract(isodow FROM a))) FROM t",
                TrinoSqlCompatibility.translate(
                        "SELECT extract(dow FROM created), EXTRACT ( /* day */ DOW FROM date(extract(dow FROM a))) FROM t"));
        for (String sql : List.of(
                "SELECT extract(doy FROM created), dow, my_extract(dow), 'extract(dow FROM a)' FROM t",
                "SELECT extract(day FROM dow) FROM t")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
    }

    @Test
    void aZoneIsNamedAsTheZoneDatabaseSpellsIt() {
        assertEquals("SELECT CAST(with_timezone(c, 'Asia/Tokyo') AS tstz_Asia_sTokyo)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(c, 'ASIA/tokyo')"));
        assertEquals("SELECT CAST(with_timezone(c, 'nowhere/Zone') AS tstz_nowhere_sZone)",
                TrinoSqlCompatibility.translate("SELECT with_timezone(c, 'nowhere/Zone')"));
    }

    /** floci-duck's zone types have no cast DuckDB needs for such a frame; the sum has DuckDB's own type. */
    @Test
    void theSortKeyOfARangeOfAnIntervalLosesItsZoneType() {
        String range = " RANGE BETWEEN INTERVAL '6' DAY PRECEDING AND CURRENT ROW";
        assertEquals("SELECT sum(n) OVER (PARTITION BY k ORDER BY (floci_date_trunc('day', ts)) + INTERVAL '0' SECOND"
                        + range + ") FROM t",
                translateBesideAZonedValue("SELECT sum(n) OVER (PARTITION BY k ORDER BY date_trunc('day', ts)"
                        + range + ") FROM t"));
        assertEquals("SELECT sum(n) OVER w FROM t WINDOW w AS (ORDER BY (ts) + INTERVAL '0' SECOND DESC NULLS LAST"
                        + range + ")",
                translateBesideAZonedValue("SELECT sum(n) OVER w FROM t WINDOW w AS (ORDER BY ts DESC NULLS LAST"
                        + range + ")"));
        for (String bounds : List.of("BETWEEN (INTERVAL '1' DAY) PRECEDING AND CURRENT ROW",
                "BETWEEN CURRENT ROW AND ( /* a day */ (INTERVAL '1' DAY)) FOLLOWING", "(2 * (INTERVAL '1' DAY)) PRECEDING")) {
            assertEquals("SELECT sum(n) OVER (ORDER BY (ts) + INTERVAL '0' SECOND RANGE " + bounds + ") FROM t",
                    translateBesideAZonedValue("SELECT sum(n) OVER (ORDER BY ts RANGE " + bounds + ") FROM t"));
        }
        for (String sql : List.of(
                "SELECT sum(n) OVER (ORDER BY ts) FROM t ORDER BY ts",
                "SELECT sum(n) OVER (ORDER BY n RANGE (days_between(a, INTERVAL '1' DAY)) PRECEDING) FROM t",
                "SELECT sum(n) OVER (ORDER BY n RANGE (2 /* INTERVAL */) PRECEDING) FROM t",
                "SELECT sum(n) OVER (ORDER BY n RANGE BETWEEN 2 PRECEDING AND CURRENT ROW) FROM t",
                "SELECT sum(n) OVER (ORDER BY ts RANGE UNBOUNDED PRECEDING), INTERVAL '1' DAY FROM t",
                "SELECT sum(n) OVER (ORDER BY ts ROWS 2 PRECEDING) FROM t")) {
            assertEquals(sql, translateBesideAZonedValue(sql));
        }
        String plain = "SELECT sum(n) OVER (ORDER BY ts" + range + ") FROM t";
        assertEquals(plain, TrinoSqlCompatibility.translate(plain));
    }

    /** DuckDB's types with a time zone refuse a precision, and its plain timestamp takes one. */
    @Test
    void aCastToATypeWithATimeZoneLosesItsPrecision() {
        assertEquals("SELECT CAST(a AS timestamp with time zone), TRY_CAST(a AS TIMESTAMP WITH TIME ZONE), "
                        + "CAST(a AS time with time zone)",
                TrinoSqlCompatibility.translate("SELECT CAST(a AS timestamp(3) with time zone), "
                        + "TRY_CAST(a AS TIMESTAMP ( 6 ) WITH TIME ZONE), CAST(a AS time(3) with time zone)"));
        assertEquals("SELECT CAST(a AS timestamp with time zone[]), CAST(r AS STRUCT(t timestamp with time zone))",
                TrinoSqlCompatibility.translate("SELECT CAST(a AS ARRAY(timestamp(3) with time zone)), "
                        + "CAST(r AS ROW(t timestamp(3) with time zone))"));
        assertEquals("SELECT CAST(a AS timestamp(3))", TrinoSqlCompatibility.translate("SELECT CAST(a AS timestamp(3))"));
    }

    @Test
    void aCastToAnArrayOfDateReadsEachElementInTheZoneOfTheArraysType() {
        assertEquals("SELECT list_transform([a ], lambda floci_a: CASE WHEN floci_is_zone_type(typeof(floci_a)) THEN"
                        + " list_transform(CAST(floci_a AS TIMESTAMP WITH TIME ZONE[]), lambda floci_e1:"
                        + " floci_zone_date(floci_e1, typeof(floci_a))) ELSE CAST(floci_a AS DATE[]) END)[1]",
                translateBesideAZonedValue("SELECT CAST(a AS ARRAY(date))"));
        assertEquals("SELECT list_transform([a ], lambda floci_a: CASE WHEN floci_is_zone_type(typeof(floci_a)) THEN"
                        + " list_transform(CAST(floci_a AS TIMESTAMP WITH TIME ZONE[]), lambda floci_e1:"
                        + " floci_zone_date(floci_e1, typeof(floci_a))) ELSE TRY_CAST(floci_a AS DATE[]) END)[1]",
                translateBesideAZonedValue("SELECT TRY_CAST(a AS ARRAY<DATE>)"));
        assertEquals("SELECT list_transform([a ], lambda floci_a: CASE WHEN floci_is_zone_type(typeof(floci_a)) THEN"
                        + " list_transform(CAST(floci_a AS TIMESTAMP WITH TIME ZONE[][]), lambda floci_e1:"
                        + " list_transform(floci_e1, lambda floci_e2: floci_zone_date(floci_e2, typeof(floci_a))))"
                        + " ELSE CAST(floci_a AS DATE[][]) END)[1]",
                translateBesideAZonedValue("SELECT CAST(a AS array(array(date)))"));
        assertEquals(translateBesideAZonedValue("SELECT CAST(a AS ARRAY<DATE>)"),
                translateBesideAZonedValue("SELECT CAST(a AS ARRAY /* of */ <DATE>)"));
        assertEquals(translateBesideAZonedValue("SELECT CAST(a AS ARRAY<DATE>)"),
                translateBesideAZonedValue("SELECT CAST(a AS DATE array)"));
        assertEquals(translateBesideAZonedValue("SELECT CAST(a AS array(array(date)))"),
                translateBesideAZonedValue("SELECT CAST(a AS array(date) array)"));
        assertEquals("SELECT CAST(a AS TIMESTAMP[]), CAST(r AS STRUCT(d date))",
                translateBesideAZonedValue("SELECT CAST(a AS ARRAY(TIMESTAMP)), CAST(r AS ROW(d date))"));
    }

    @Test
    void toIso8601OfAValueWrittenWithItsZoneIsGivenTheZone() {
        assertEquals("SELECT floci_to_iso8601_zoned(with_timezone(created, 'UTC'), 'UTC') FROM t",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(with_timezone(created, 'UTC')) FROM t"));
        assertEquals("SELECT floci_to_iso8601_zoned(WITH_TIMEZONE (created, t.zone), t.zone) FROM t",
                TrinoSqlCompatibility.translate("SELECT TO_ISO8601 (WITH_TIMEZONE (created, t.zone)) FROM t"));
        assertEquals("SELECT floci_to_iso8601_zoned(from_iso8601_timestamp(s), floci_iso8601_zone(s)) FROM t",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(from_iso8601_timestamp(s)) FROM t"));
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(created, 'UTC'), t.zone) FROM t",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(at_timezone(created, t.zone)) FROM t"));
    }

    /** Trino's zoned timestamp keeps the zone AT TIME ZONE moves it to; here the zone's type carries it. */
    @Test
    void atTimeZoneWithALiteralZoneGivesTheInstantTheZonesType() {
        assertEquals("SELECT to_iso8601(%s), floci_date_part('hour', %s) FROM t".formatted(ZONED_CREATED, ZONED_CREATED),
                TrinoSqlCompatibility.translate("SELECT to_iso8601(created" + IN_TOKYO + "), hour(at_timezone(created, 'asia/tokyo')) FROM t"));
        assertEquals("SELECT CAST(floci_at_timezone(floci_at_timezone(created, 'UTC'), '+09:00') AS tstz__p09_c00), "
                        + "floci_at_timezone(with_timezone(created, 'UTC'), 'UTC')",
                TrinoSqlCompatibility.translate("SELECT created AT TIME ZONE 'UTC' at  time\nzone 'Etc/GMT-9', "
                        + "at_timezone(with_timezone(created, 'UTC'), 'Z')"));
        for (String operand : List.of("s.t.\"created\"", "TIMESTAMP '2026-12-02 20:00:00'", "(a + b)", "max(created) OVER w",
                "max(created) FILTER (WHERE c) OVER (PARTITION BY k)", "ARRAY[a, b][1]", "f(x)[1].created",
                "CASE WHEN c THEN CASE WHEN d THEN a END ELSE b END", "CAST(a AS timestamp)")) {
            assertEquals("SELECT a + CAST(floci_at_timezone(" + operand + ", 'Asia/Tokyo') AS tstz_Asia_sTokyo) AS v FROM t",
                    TrinoSqlCompatibility.translate("SELECT a + " + operand + IN_TOKYO + " AS v FROM t"), operand);
        }
        assertEquals("SELECT CAST(floci_at_timezone(f(created -- when\n), 'Asia/Tokyo') AS tstz_Asia_sTokyo), "
                        + "CASE WHEN c THEN a ELSE CAST(floci_at_timezone(b, 'Asia/Tokyo') AS tstz_Asia_sTokyo) END",
                TrinoSqlCompatibility.translate("SELECT f(created -- when\n) /* moved */" + IN_TOKYO
                        + ", CASE WHEN c THEN a ELSE b" + IN_TOKYO + " END"));
    }

    /** A computed zone has no type to name, and what is no value Trino takes there is left for DuckDB to refuse. */
    @Test
    void anyOtherAtTimeZoneIsKept() {
        for (String sql : List.of(
                "SELECT created AT TIME ZONE zone, at_timezone(created, zone), at_timezone(created) FROM t",
                "SELECT created AT TIME ZONE zone AT TIME ZONE 'UTC' FROM t",
                "SELECT created AT TIME ZONE zone = a FROM t",
                "SELECT created AT TIME ZONE 'Asia/' || city FROM t",
                "SELECT 5 AT TIME ZONE 'Asia/Tokyo', 'a' AT TIME ZONE 'Asia/Tokyo', INTERVAL '1' DAY AT TIME ZONE 'Asia/Tokyo'",
                "SELECT listagg(a) WITHIN GROUP (ORDER BY b) AT TIME ZONE 'Asia/Tokyo' FROM t",
                "SELECT 'created AT TIME ZONE ''Asia/Tokyo'' x', \"at_timezone(a, 'UTC')\" -- a AT TIME ZONE 'UTC'",
                "SELECT s.at_timezone(created, 'Asia/Tokyo'), created AT TIME ZONE 'not a zone' FROM t")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
    }

    /** A comment between an operator and the value does not hide the operator, which keeps the interval outside. */
    @Test
    void anIntervalIsNotMovedWhenACommentSeparatesTheValueFromAnOperatorBeforeIt() {
        assertEquals("SELECT a - /* c */ " + ZONED_CREATED + " + INTERVAL '1' DAY FROM t",
                TrinoSqlCompatibility.translate("SELECT a - /* c */ created AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' DAY FROM t"));
        assertEquals("SELECT a - -- c\n" + ZONED_CREATED + " + INTERVAL '1' DAY FROM t",
                TrinoSqlCompatibility.translate("SELECT a - -- c\ncreated AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' DAY FROM t"));
    }

    /** Months and years are added on a calendar, which is UTC's in DuckDB, so a macro adds them to the zone's wall time. */
    @Test
    void anIntervalOfMonthsOrYearsIsAddedOnTheZonesWallTime() {
        String moved = "floci_at_timezone(created, 'Asia/Tokyo')";
        assertEquals("SELECT CAST(floci_zone_add(" + moved + ", 'Asia/Tokyo', INTERVAL '1' MONTH) AS tstz_Asia_sTokyo) FROM t",
                TrinoSqlCompatibility.translate("SELECT created AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' MONTH FROM t"));
        assertEquals("SELECT CAST(floci_zone_add(" + moved + ", 'Asia/Tokyo', -INTERVAL '1' YEAR) AS tstz_Asia_sTokyo) FROM t",
                TrinoSqlCompatibility.translate("SELECT at_timezone(created, 'Asia/Tokyo') - /* c */ INTERVAL '1' YEAR FROM t"));
        assertEquals("SELECT floci_zone_add(floci_at_timezone(created, 'UTC'), 'UTC', INTERVAL '1' MONTH) FROM t",
                TrinoSqlCompatibility.translate("SELECT created AT TIME ZONE 'UTC' + INTERVAL '1' MONTH FROM t"));
    }

    /** Intervals are added left to right, so each month or year is added to the sum before it. */
    @Test
    void intervalsOfMonthsAndOfDaysAreAddedInTheOrderWritten() {
        String moved = "floci_at_timezone(created, 'Asia/Tokyo')";
        assertEquals("SELECT CAST(floci_zone_add(" + moved + ", 'Asia/Tokyo', INTERVAL '1' MONTH) + INTERVAL '1' DAY"
                        + " AS tstz_Asia_sTokyo), CAST(floci_zone_add(floci_zone_add(" + moved
                        + " + INTERVAL '1' DAY, 'Asia/Tokyo', -INTERVAL '1' MONTH), 'Asia/Tokyo', INTERVAL '2' YEAR)"
                        + " - INTERVAL '6' HOUR AS tstz_Asia_sTokyo) FROM t",
                TrinoSqlCompatibility.translate("SELECT created AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' MONTH"
                        + " + INTERVAL '1' DAY, created AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' DAY - INTERVAL '1' MONTH"
                        + " + INTERVAL '2' YEAR - INTERVAL '6' HOUR FROM t"));
    }

    /** As for days: not under another operator. YEAR TO MONTH, which DuckDB does not parse, is left as written. */
    @Test
    void anIntervalOfMonthsIsNotMovedWhereOneOfDaysIsNot() {
        assertEquals("SELECT a - %s + INTERVAL '1' MONTH, %s + INTERVAL '1-2' YEAR TO MONTH FROM t"
                        .formatted(ZONED_CREATED, ZONED_CREATED),
                TrinoSqlCompatibility.translate("SELECT a - created AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' MONTH,"
                        + " created AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1-2' YEAR TO MONTH FROM t"));
    }

    /** The date_trunc macro cannot take a subquery as its unit, so such a call is DuckDB's own beside a zone too. */
    @Test
    void dateTruncWithASubqueryAsItsUnitIsKeptBesideAZonedValue() {
        assertEquals("SELECT " + ZONED_CREATED + ", date_trunc((SELECT 'day'), a), floci_date_trunc(u, a) FROM t",
                TrinoSqlCompatibility.translate(
                        "SELECT created AT TIME ZONE 'Asia/Tokyo', date_trunc((SELECT 'day'), a), date_trunc(u, a) FROM t"));
    }

    /** UTC has no type to read, so a statement that names no other zone keeps its casts and fields as written. */
    @Test
    void dateDiffAloneIsBridgedInAStatementThatNamesOnlyUtc() {
        assertEquals("SELECT floci_date_diff('day', floci_at_timezone(a, 'UTC'), b), CAST(a AS DATE), hour(a) FROM t",
                TrinoSqlCompatibility.translate(
                        "SELECT date_diff('day', a AT TIME ZONE 'UTC', b), CAST(a AS DATE), hour(a) FROM t"));
        assertEquals("SELECT floci_date_diff('day', with_timezone(a, 'UTC'), b) FROM t",
                TrinoSqlCompatibility.translate("SELECT date_diff('day', with_timezone(a, 'Etc/UTC'), b) FROM t"));
        assertEquals("SELECT date_diff('day', a, b) FROM t",
                TrinoSqlCompatibility.translate("SELECT date_diff('day', a, b) FROM t"));
    }

    /** Only the ZONE of an AT TIME ZONE is the keyword; a column of that name is an operand like any other. */
    @Test
    void aColumnNamedZoneIsAnOperandOfAtTimeZone() {
        assertEquals("SELECT CAST(floci_at_timezone(t.zone, 'Asia/Tokyo') AS tstz_Asia_sTokyo), "
                        + "CAST(floci_at_timezone(zone, 'Asia/Tokyo') AS tstz_Asia_sTokyo), "
                        + "CAST(floci_at_timezone(zone(a), 'Asia/Tokyo') AS tstz_Asia_sTokyo) FROM t",
                TrinoSqlCompatibility.translate("SELECT t.zone AT TIME ZONE 'Asia/Tokyo', zone AT TIME ZONE 'Asia/Tokyo', "
                        + "zone(a) AT TIME ZONE 'Asia/Tokyo' FROM t"));
    }

    /** CASE names no function, so the parentheses after it hold the operand. */
    @Test
    void atTimeZoneOfAParenthesizedCaseOperandMovesThatOperand() {
        assertEquals("SELECT CASE CAST(floci_at_timezone((created), 'Asia/Tokyo') AS tstz_Asia_sTokyo) WHEN a THEN 1 END",
                TrinoSqlCompatibility.translate("SELECT CASE (created) AT TIME ZONE 'Asia/Tokyo' WHEN a THEN 1 END"));
    }

    /** DuckDB's sum of a zone's type and an interval has no zone, so the cast to the zone's type is around the sum. */
    @Test
    void anIntervalRightAfterAnAtTimeZoneIsAddedBeforeTheZonesTypeIsNamed() {
        assertEquals("SELECT CAST(floci_at_timezone(created, 'Asia/Tokyo') + INTERVAL '1' DAY - INTERVAL '6' HOUR"
                        + " AS tstz_Asia_sTokyo), CAST(floci_at_timezone(created, 'Asia/Tokyo') - INTERVAL '1' DAY"
                        + " AS tstz_Asia_sTokyo), floci_at_timezone(created, 'UTC') + INTERVAL '1' DAY FROM t",
                TrinoSqlCompatibility.translate("SELECT created AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' DAY"
                        + " - INTERVAL '6' HOUR, at_timezone(created, 'Asia/Tokyo') - INTERVAL '1' DAY,"
                        + " created AT TIME ZONE 'UTC' + INTERVAL '1' DAY FROM t"));
        assertEquals("SELECT a - %s + INTERVAL '1' DAY, %s + gap FROM t".formatted(ZONED_CREATED, ZONED_CREATED),
                TrinoSqlCompatibility.translate("SELECT a - created AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' DAY,"
                        + " created AT TIME ZONE 'Asia/Tokyo' + gap FROM t"));
    }

    @Test
    void dateDiffInAStatementWithAZonesTypeReadsThatZone() {
        assertEquals("SELECT floci_date_diff('day', a, " + ZONED_CREATED + ") FROM t",
                TrinoSqlCompatibility.translate("SELECT date_diff('day', a, created AT TIME ZONE 'Asia/Tokyo') FROM t"));
        assertEquals("SELECT date_diff('day', a, created AT TIME ZONE zone) FROM t",
                TrinoSqlCompatibility.translate("SELECT date_diff('day', a, created AT TIME ZONE zone) FROM t"));
    }

    /** One type for a CASE would read every row in one zone, so each value carries its own up to the result. */
    @Test
    void aCaseThatMovesValuesToSeveralZonesCarriesTheZoneOfEach() {
        assertEquals("SELECT floci_date_part('hour', CAST(floci_at_timezone(created, 'Asia/Tokyo') AS tstz_Asia_sTokyo)), "
                        + "floci_date_part('hour', floci_zoned_time(CASE z WHEN 'Europe/London' "
                        + "THEN floci_zoned(CAST(floci_at_timezone(ts, 'Europe/London') AS tstz_Europe_sLondon)) WHEN 'Asia/Tokyo' "
                        + "THEN floci_zoned(CAST(floci_at_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo)) END)) FROM t",
                TrinoSqlCompatibility.translate("SELECT hour(created AT TIME ZONE 'Asia/Tokyo'), "
                        + "hour(CASE z WHEN 'Europe/London' THEN ts AT TIME ZONE 'Europe/London' "
                        + "WHEN 'Asia/Tokyo' THEN at_timezone(ts, 'Asia/Tokyo') END) FROM t"));
    }

    @Test
    void aCallThatMergesSeveralZonesCarriesTheZoneOfEach() {
        String london = "floci_zoned(CAST(floci_at_timezone(a, 'Europe/London') AS tstz_Europe_sLondon))";
        String utc = "floci_zoned(floci_at_timezone(b, 'UTC'))";
        String arguments = "a AT TIME ZONE 'Europe/London', b AT TIME ZONE 'UTC')";

        assertEquals("SELECT floci_zoned_time(COALESCE(" + london + ", " + utc + ")) FROM t",
                TrinoSqlCompatibility.translate("SELECT COALESCE(" + arguments + " FROM t"));
        assertEquals("SELECT floci_zoned_time(if(c, " + london + ", " + utc + ")) FROM t",
                TrinoSqlCompatibility.translate("SELECT if(c, " + arguments + " FROM t"));
        assertEquals("SELECT floci_zoned_time(floci_zoned_greatest([" + london + ", " + utc + "])) FROM t",
                TrinoSqlCompatibility.translate("SELECT greatest(" + arguments + " FROM t"));
        assertEquals("SELECT floci_zoned_time(floci_zoned_LEAST ([" + london + ", " + utc + "])) FROM t",
                TrinoSqlCompatibility.translate("SELECT LEAST (" + arguments + " FROM t"));
    }

    @Test
    void aZoneThatReachesAMixedCaseThroughANestedExpressionCounts() {
        String tokyo = "floci_zoned(" + ZONED_TS + ")";
        String london = "floci_zoned(CAST(floci_at_timezone(ts, 'Europe/London') AS tstz_Europe_sLondon))";

        assertEquals("SELECT floci_zoned_time(CASE WHEN c THEN COALESCE(" + tokyo + ", floci_zoned(NULL)) ELSE (IF(d, "
                        + london + ", floci_zoned(NULL))) END) FROM t",
                TrinoSqlCompatibility.translate("SELECT CASE WHEN c THEN COALESCE(ts AT TIME ZONE 'Asia/Tokyo', NULL) "
                        + "ELSE (IF(d, ts AT TIME ZONE 'Europe/London', NULL)) END FROM t"));
        for (String call : List.of("MAX(%s)", "min(%s) FILTER (WHERE d) OVER (ORDER BY ts)", "max(%s) OVER w",
                "NULLIF(%s, ts)", "NULLIF((%s), ts)")) {
            String translated = TrinoSqlCompatibility.translate("SELECT CASE WHEN c THEN "
                    + call.formatted("ts AT TIME ZONE 'Asia/Tokyo'") + " ELSE ts AT TIME ZONE 'Europe/London' END FROM t");

            assertEquals("SELECT floci_zoned_time(CASE WHEN c THEN floci_zoned("
                    + call.formatted("CAST(floci_at_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo)") + ") ELSE " + london + " END) FROM t",
                    translated);
        }
        assertTrue(TrinoSqlCompatibility.translate("SELECT CASE WHEN c THEN date_trunc('day', ts AT TIME ZONE 'Asia/Tokyo') "
                + "ELSE ts AT TIME ZONE 'Europe/London' END FROM t").startsWith("SELECT floci_zoned_time(CASE"));
    }

    /** A further move takes the instant, not the wall time the fields of a mixed value are read from. */
    @Test
    void aMixedValueThatIsMovedAgainGivesItsInstant() {
        String instant = "floci_zoned_instant(" + CARRIED + ")";

        assertEquals("SELECT floci_at_timezone(" + instant + ", 'UTC'), floci_at_timezone((( " + instant + ")), 'UTC'), "
                        + "floci_at_timezone(" + instant + ", 'UTC'), " + "floci_zoned_time(floci_zoned_at(" + instant + ", z)), "
                        + "floci_zoned_time(floci_zoned_at((" + instant + "), z)) FROM t",
                TrinoSqlCompatibility.translate("SELECT " + MIXED + " AT TIME ZONE 'UTC', (( " + MIXED
                        + ")) AT TIME ZONE 'UTC', at_timezone(" + MIXED + ", 'UTC'), " + MIXED + " AT TIME ZONE z, "
                        + "at_timezone((" + MIXED + "), z) FROM t"));
    }

    /** Beside a zone that is a type, a value moved to a computed one is carried with its instant and that zone. */
    @Test
    void aComputedZoneBesideALiteralOneIsCarriedWithItsInstant() {
        String tokyo = "CAST(floci_at_timezone(a, 'Asia/Tokyo') AS tstz_Asia_sTokyo)";
        String at = "floci_zoned_at(b, z)";
        String instant = "floci_zoned_instant(" + at + ")";

        assertEquals("SELECT " + tokyo + ", floci_zoned_time(" + at + "), " + tokyo + " = " + instant + ", "
                        + tokyo + " - " + instant + ", " + instant + " - " + tokyo + ", floci_zoned_time(" + at + ") - gap FROM t",
                TrinoSqlCompatibility.translate("SELECT a AT TIME ZONE 'Asia/Tokyo', b AT TIME ZONE z, "
                        + "a AT TIME ZONE 'Asia/Tokyo' = at_timezone(b, z), a AT TIME ZONE 'Asia/Tokyo' - b AT TIME ZONE z, "
                        + "b AT TIME ZONE z - a AT TIME ZONE 'Asia/Tokyo', b AT TIME ZONE z - gap FROM t"));
        assertEquals("SELECT floci_zoned_time(CASE WHEN c THEN floci_zoned(" + tokyo + ") ELSE " + at + " END) FROM t",
                TrinoSqlCompatibility.translate("SELECT CASE WHEN c THEN a AT TIME ZONE 'Asia/Tokyo' "
                        + "ELSE b AT /* to */ TIME ZONE z END FROM t"));
        assertEquals("SELECT " + tokyo + ", floci_zoned_time(floci_zoned_add(floci_zoned_add(" + at
                        + ", INTERVAL '1' MONTH), -INTERVAL '2' HOUR)), floci_zoned_iso8601(" + at + ") FROM t",
                TrinoSqlCompatibility.translate("SELECT a AT TIME ZONE 'Asia/Tokyo', "
                        + "b AT TIME ZONE z + INTERVAL '1' MONTH - INTERVAL '2' HOUR, to_iso8601(b AT TIME ZONE z) FROM t"));
    }

    @Test
    void theZoneOfAnAtTimeZoneCanBeAnyOneValue() {
        for (String zone : List.of("t.z", "\"z\"", "zones[1]", "f(x).zone", "(SELECT z FROM u)", "CASE WHEN c THEN x ELSE y END")) {
            assertEquals("SELECT floci_zoned_instant(floci_zoned_at(b, " + zone + ")) = "
                            + "CAST(floci_at_timezone(a, 'Asia/Tokyo') AS tstz_Asia_sTokyo) FROM t",
                    TrinoSqlCompatibility.translate("SELECT b AT TIME ZONE " + zone + " = a AT TIME ZONE 'Asia/Tokyo' FROM t"));
        }
    }

    /** The operators apply from left to right, so each moves the instant of the one before it. */
    @Test
    void anAtTimeZoneAfterAnotherMovesItsInstant() {
        assertEquals("SELECT CAST(floci_at_timezone(floci_zoned_instant(floci_zoned_at(a, z)), 'Asia/Tokyo') "
                        + "AS tstz_Asia_sTokyo) FROM t",
                TrinoSqlCompatibility.translate("SELECT at_timezone(at_timezone(a, z), 'Asia/Tokyo') FROM t"));
        assertEquals("SELECT CAST(floci_at_timezone(floci_zoned_instant(floci_zoned_at(a, z)), 'Asia/Tokyo') "
                        + "AS tstz_Asia_sTokyo), floci_zoned_time(floci_zoned_at(floci_at_timezone(a, 'UTC'), z)) FROM t",
                TrinoSqlCompatibility.translate("SELECT a AT TIME ZONE z AT TIME ZONE 'Asia/Tokyo', "
                        + "a AT TIME ZONE 'UTC' AT TIME ZONE z FROM t"));
        assertEquals("SELECT floci_zoned_time(IF(c, floci_zoned(CAST(floci_at_timezone(floci_at_timezone(a, 'UTC'), "
                        + "'Asia/Tokyo') AS tstz_Asia_sTokyo)), "
                        + "floci_zoned(CAST(floci_at_timezone(a, 'Europe/London') AS tstz_Europe_sLondon)))) FROM t",
                TrinoSqlCompatibility.translate("SELECT IF(c, a AT TIME ZONE 'UTC' AT TIME ZONE 'Asia/Tokyo', "
                        + "a AT TIME ZONE 'Europe/London') FROM t"));
    }

    @Test
    void aMixedValueIsCarriedThroughTheCallsThatPassItsZoneOn() {

        assertEquals("SELECT floci_zoned_time(floci_zoned_GREATEST([floci_zoned_date_trunc('day', " + CARRIED + "), "
                        + "floci_zoned_NULLIF(" + CARRIED + ", floci_zoned(a)), max(" + CARRIED + ") OVER ()])) FROM t",
                TrinoSqlCompatibility.translate("SELECT GREATEST(date_trunc('day', " + MIXED + "), NULLIF(" + MIXED
                        + ", a), max(" + MIXED + ") OVER ()) FROM t"));
        assertEquals("SELECT floci_zoned_time(floci_zoned_date_trunc('day', " + CARRIED + ")), "
                        + "floci_zoned_time(max(" + CARRIED + ")) FROM t",
                TrinoSqlCompatibility.translate("SELECT date_trunc('day', " + MIXED + "), max(" + MIXED + ") FROM t"));
    }

    @Test
    void aCallThatPicksARowPassesTheZoneOfItsValueOn() {

        for (String call : List.of("any_value(%s)", "ARBITRARY(%s)", "max_by(%s, k)", "min_by(%s, k) FILTER (WHERE c)",
                "first_value(%s) OVER w", "last_value(%s) OVER w", "nth_value(%s, 2) OVER w", "lag(%s) OVER w",
                "lead(%s, 2) OVER w")) {
            assertEquals("SELECT floci_zoned_instant(" + call.formatted(CARRIED) + ") = a FROM t",
                    TrinoSqlCompatibility.translate("SELECT " + call.formatted(MIXED) + " = a FROM t"), call);
        }
        assertEquals("SELECT floci_zoned_time(lag(" + CARRIED + ", 1, floci_zoned(a)) OVER w), max_by(a, b, 2) FROM t",
                TrinoSqlCompatibility.translate("SELECT lag(" + MIXED + ", 1, a) OVER w, max_by(a, b, 2) FROM t"));
    }

    /** The cast would drop what is carried; one of a value with a single literal zone, which drops the zone, stays. */
    @Test
    void aCastOfAMixedValueToItsOwnTypeIsLeftOut() {
        String mixed = "COALESCE(ts AT TIME ZONE 'Asia/Tokyo', ts AT TIME ZONE z)";
        String carried = "COALESCE(floci_zoned(" + ZONED_TS + "), floci_zoned_at(ts, z))";

        for (String cast : List.of("CAST(%s AS timestamp with time zone)", "TRY_CAST((%s) AS TIMESTAMP(6) WITH TIME ZONE)",
                "cast(CAST(%s AS timestamp(3) with /* a */ time zone) AS timestamp with time zone)")) {
            assertEquals("SELECT floci_zoned_instant(" + carried + ") = a, floci_date_part('hour', floci_zoned_time("
                            + carried + ")) FROM t",
                    TrinoSqlCompatibility.translate("SELECT " + cast.formatted(mixed) + " = a, hour("
                            + cast.formatted(mixed) + ") FROM t"), cast);
        }
        assertEquals("SELECT CAST(" + ZONED_TS + " AS timestamp with time zone), CAST(floci_zoned_time(" + carried
                        + ") AS timestamp) FROM t",
                TrinoSqlCompatibility.translate("SELECT CAST(ts AT TIME ZONE 'Asia/Tokyo' AS timestamp with time zone), "
                        + "CAST(" + mixed + " AS timestamp) FROM t"));
    }

    /** Such a cast can fail or give NULL, so it is no value a zone is passed through. */
    @Test
    void aCastOfAValueWithoutAZoneStaysInAMixedCall() {
        assertEquals("SELECT floci_zoned_time(COALESCE(floci_zoned(TRY_CAST(raw AS timestamp with time zone)), "
                        + "floci_zoned_at(ts, z))), CAST(floci_at_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo) FROM t",
                TrinoSqlCompatibility.translate("SELECT COALESCE(TRY_CAST(raw AS timestamp with time zone), "
                        + "ts AT TIME ZONE z), ts AT TIME ZONE 'Asia/Tokyo' FROM t"));
    }

    @Test
    void aPositionInAGroupByStandsForTheCarriedValue() {
        String time = "floci_zoned_time(" + CARRIED + ")";
        for (String alias : List.of("", " AS m", " m")) {
            assertEquals("SELECT a, " + time + alias + ", count(*) FROM t GROUP BY 1, " + CARRIED + " HAVING floci_zoned_instant("
                            + CARRIED + ") = b ORDER BY 2",
                    TrinoSqlCompatibility.translate("SELECT a, " + MIXED + alias + ", count(*) FROM t GROUP BY 1, 2 HAVING "
                            + MIXED + " = b ORDER BY 2"), alias);
        }
        for (String read : List.of(" IS NULL", " IS NOT NULL", " = b", " = NULL", " - b", " >= b AS m")) {
            String grouped = TrinoSqlCompatibility.translate("SELECT " + MIXED + read + ", count(*) FROM t GROUP BY 1");
            assertTrue(grouped.endsWith(read + ", count(*) FROM t GROUP BY 1"), grouped);
        }
        assertEquals("SELECT (SELECT max(b) FROM u GROUP BY 1), " + time + " FROM t GROUP BY " + CARRIED,
                TrinoSqlCompatibility.translate("SELECT (SELECT max(b) FROM u GROUP BY 1), " + MIXED + " FROM t GROUP BY 2"));
        for (String kept : List.of("t.*, %s FROM t GROUP BY 1, 2", "floci_date_part('hour', %s) FROM t GROUP BY 1",
                "%s FROM t GROUP BY 3")) {
            assertEquals("SELECT " + kept.formatted(time),
                    TrinoSqlCompatibility.translate("SELECT " + kept.replace("floci_date_part('hour', ", "hour(").formatted(MIXED)));
        }
    }

    /** The sum of a zone's type and an interval has DuckDB's zoned type, so a macro gives it the zone's again. */
    @Test
    void anIntervalAddedToAnyValueBesideAZoneKeepsItsType() {
        assertEquals("SELECT floci_plus((" + ZONED_TS + "), INTERVAL '1' DAY), "
                        + "floci_plus_months(floci_plus(floci_date_trunc('day', " + ZONED_TS + "), INTERVAL '1' DAY), -INTERVAL '1' MONTH), "
                        + "floci_plus(s.x, -INTERVAL '2' HOUR) FROM t",
                TrinoSqlCompatibility.translate("SELECT (ts AT TIME ZONE 'Asia/Tokyo') + INTERVAL '1' DAY, "
                        + "date_trunc('day', ts AT TIME ZONE 'Asia/Tokyo') + INTERVAL '1' DAY - INTERVAL '1' MONTH, "
                        + "s.x - INTERVAL '2' HOUR FROM t"));
        for (String kept : List.of("current_timestamp - INTERVAL '1' DAY", "now() - INTERVAL '1' DAY",
                "TIMESTAMP '2026-12-02 20:00:00' + INTERVAL '1' DAY", "a - b + INTERVAL '1' DAY", "a + k * gap",
                "a + INTERVAL '1' DAY % 2", "INTERVAL '1' DAY + INTERVAL '2' HOUR", "'a + INTERVAL ''1'' DAY'")) {
            assertEquals("SELECT " + kept + ", " + ZONED_TS + " FROM t",
                    TrinoSqlCompatibility.translate("SELECT " + kept + ", ts AT TIME ZONE 'Asia/Tokyo' FROM t"));
        }
        String plain = "SELECT a + INTERVAL '1' DAY FROM t";
        assertEquals(plain, TrinoSqlCompatibility.translate(plain));
    }

    /** The literal in the product tells a length of time from months, whatever the number is and where it stands. */
    @Test
    void anIntervalLiteralTimesANumberKeepsTheZoneAsOneAloneDoes() {
        for (String days : List.of("k * INTERVAL '1' DAY", "INTERVAL '1' DAY * 2", "INTERVAL '4' DAY / 2", "(INTERVAL '1' DAY)",
                "-t.k * 1.5 * INTERVAL '1' DAY * f(a, 2)", "(k + 1) * (INTERVAL '1' DAY)", "CASE WHEN c THEN 1 ELSE 2 END * INTERVAL '1' DAY",
                "row_number() OVER (ORDER BY a) * INTERVAL '1' DAY", "row_number() OVER w * INTERVAL '1' DAY")) {
            String months = days.replace("DAY", "MONTH");
            assertEquals("SELECT CAST(floci_at_timezone(ts, 'Asia/Tokyo') + " + days + " AS tstz_Asia_sTokyo), "
                            + "CAST(floci_zone_add(floci_at_timezone(ts, 'Asia/Tokyo'), 'Asia/Tokyo', " + months + ") AS tstz_Asia_sTokyo), "
                            + "floci_plus(a, " + days + "), floci_plus_months(a, " + months + ") FROM t",
                    TrinoSqlCompatibility.translate("SELECT " + TS_IN_TOKYO + " + " + days + ", " + TS_IN_TOKYO + " + " + months
                            + ", a + " + days + ", a + " + months + " FROM t"), days);
        }
        assertEquals("SELECT " + ZONED_TS + ", floci_plus_months(a, -k * INTERVAL '1' MONTH), floci_plus(a, - -k * INTERVAL '1' DAY) FROM t",
                TrinoSqlCompatibility.translate("SELECT " + TS_IN_TOKYO + ", a - k * INTERVAL '1' MONTH, a - -k * INTERVAL '1' DAY FROM t"));
        assertEquals("SELECT floci_zoned_time(floci_zoned_add(floci_zoned_at(ts, z), k * INTERVAL '1' MONTH)), " + ZONED_TS + " FROM t",
                TrinoSqlCompatibility.translate("SELECT ts AT TIME ZONE z + k * INTERVAL '1' MONTH, " + TS_IN_TOKYO + " FROM t"));
    }

    /** A sign or a point inside a number does not end it: a Java double is printed as 1.0E-4. */
    @Test
    void theNumberAnIntervalIsMultipliedByIsReadWhole() {
        for (String number : List.of("1e+1", "1E+1", "1e-1", "1.0E-4", "1e1", "1.5", ".5", "2.", "2.e+0", ".5E-1", "1_000")) {
            for (String product : List.of("INTERVAL '1' DAY * " + number, number + " * INTERVAL '1' DAY",
                    "(INTERVAL '1' DAY * " + number + ")", "INTERVAL '1' DAY / " + number + " * k")) {
                assertEquals("SELECT CAST(floci_at_timezone(ts, 'Asia/Tokyo') + " + product + " - INTERVAL '1' HOUR AS tstz_Asia_sTokyo), "
                                + "floci_plus(floci_plus(a, " + product + "), -INTERVAL '1' HOUR), " + product + " FROM t",
                        TrinoSqlCompatibility.translate("SELECT " + TS_IN_TOKYO + " + " + product + " - INTERVAL '1' HOUR, a + " + product
                                + " - INTERVAL '1' HOUR, " + product + " FROM t"), product);
            }
        }
    }

    /** The number can read a zoned value itself. */
    @Test
    void theNumberAnIntervalIsMultipliedByIsTranslatedToo() {
        String hour = "floci_date_part('hour', " + ZONED_TS + ")";
        assertEquals("SELECT CAST(floci_at_timezone(ts, 'Asia/Tokyo') + " + hour + " * INTERVAL '1' HOUR AS tstz_Asia_sTokyo), "
                        + "floci_plus(a, floci_date_part('hour', floci_plus(b, INTERVAL '1' DAY)) * INTERVAL '1' HOUR) FROM t",
                TrinoSqlCompatibility.translate("SELECT at_timezone(ts, 'Asia/Tokyo') + hour(" + TS_IN_TOKYO + ") * INTERVAL '1' HOUR, "
                        + "a + hour(b + INTERVAL '1' DAY) * INTERVAL '1' HOUR FROM t"));
    }

    @Test
    void aMixedValueGivesItsInstantOnlyWhereItIsCompared() {
        String instant = "floci_zoned_instant(" + CARRIED + ")";
        String time = "floci_zoned_time(" + CARRIED + ")";

        for (String compared : List.of("%s = a", "DISTINCT (%s) = a", "a <= ((%s))", "a AND (%s) > b", "a IN (b, %s)", "a BETWEEN b AND %s",
                "NULLIF(a, %s)", "floci_date_diff('day', a, %s)", "x -> %s = a")) {
            assertEquals("SELECT " + compared.formatted(instant) + " FROM t",
                    TrinoSqlCompatibility.translate("SELECT " + compared.formatted(MIXED).replace("floci_date_diff", "date_diff")
                            + " FROM t"), compared);
        }
        for (String read : List.of("f(%s) = a", "\"f\"(%s) = a", "f(a, %s) IN (b)", "x -> %s", "f(a => %s)", "(%s)")) {
            assertEquals("SELECT " + read.formatted(time) + " FROM t",
                    TrinoSqlCompatibility.translate("SELECT " + read.formatted(MIXED) + " FROM t"), read);
        }
        assertEquals("SELECT " + time + " FROM t GROUP BY a, " + CARRIED + " HAVING " + instant + " = b",
                TrinoSqlCompatibility.translate("SELECT " + MIXED + " FROM t GROUP BY a, " + MIXED + " HAVING " + MIXED + " = b"));
    }

    @Test
    void aSubqueryKeepsItsParenthesesInAMixedCall() {
        assertEquals("SELECT floci_zoned_time(COALESCE(floci_zoned((SELECT a)), "
                        + "floci_zoned(CAST(floci_at_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo)), "
                        + "floci_zoned(CAST(floci_at_timezone(ts, 'Europe/London') AS tstz_Europe_sLondon)))) FROM t",
                TrinoSqlCompatibility.translate("SELECT COALESCE((SELECT a), ts AT TIME ZONE 'Asia/Tokyo', "
                        + "ts AT TIME ZONE 'Europe/London') FROM t"));
    }

    /** A condition compares instants, and gives no value of the CASE. */
    @Test
    void atTimeZoneInAConditionOfACaseKeepsItsZone() {
        assertEquals("SELECT CASE WHEN CAST(floci_at_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo) = "
                        + "floci_at_timezone(ts, 'UTC') THEN 1 ELSE 0 END, "
                        + "IF(CAST(floci_at_timezone(a, 'Europe/London') AS tstz_Europe_sLondon) > b, "
                        + "CAST(floci_at_timezone(a, 'Asia/Tokyo') AS tstz_Asia_sTokyo), NULL) FROM t",
                TrinoSqlCompatibility.translate("SELECT CASE WHEN ts AT TIME ZONE 'Asia/Tokyo' = ts AT TIME ZONE 'UTC' "
                        + "THEN 1 ELSE 0 END, IF(a AT TIME ZONE 'Europe/London' > b, a AT TIME ZONE 'Asia/Tokyo', NULL) "
                        + "FROM t"));
    }

    /** Only the zone a value ends in decides its type, so a zone it passed through keeps its own. */
    @Test
    void aZoneNestedInAMixedValueKeepsItsType() {
        assertEquals("SELECT COALESCE(CAST(floci_at_timezone(floci_at_timezone(ts, 'UTC'), 'Asia/Tokyo') "
                        + "AS tstz_Asia_sTokyo), NULL) FROM t",
                TrinoSqlCompatibility.translate("SELECT COALESCE(at_timezone(at_timezone(ts, 'UTC'), 'Asia/Tokyo'), NULL) "
                        + "FROM t"));
        assertEquals("SELECT floci_zoned_time(CASE WHEN b THEN "
                        + "floci_zoned(CAST(floci_at_timezone(floci_at_timezone(ts, 'UTC'), 'Asia/Tokyo') AS tstz_Asia_sTokyo)) "
                        + "ELSE floci_zoned(CAST(floci_at_timezone(ts, 'Europe/London') AS tstz_Europe_sLondon)) END) FROM t",
                TrinoSqlCompatibility.translate("SELECT CASE WHEN b THEN at_timezone(ts AT TIME ZONE 'UTC', 'Asia/Tokyo') "
                        + "ELSE ts AT TIME ZONE 'Europe/London' END FROM t"));
    }

    @Test
    void anOffsetAndAnIntervalAreCarriedInAMixedCase() {
        assertEquals("SELECT floci_zoned_time(CASE WHEN c THEN "
                        + "(floci_zoned(CAST(floci_at_timezone((ts), '+09:00') AS " + ZonedTimestampTypes.aliasFor("+09:00")
                        + "))) ELSE floci_zoned(CAST(floci_at_timezone(ts, 'Asia/Tokyo') + INTERVAL '1' HOUR "
                        + "AS tstz_Asia_sTokyo)) END) FROM t",
                TrinoSqlCompatibility.translate("SELECT CASE WHEN c THEN ((ts) AT TIME ZONE 'UTC+9') "
                        + "ELSE at_timezone(ts, 'asia/tokyo') + INTERVAL '1' HOUR END FROM t"));
    }

    @Test
    void atTimeZoneInACaseThatMovesValuesToOneZoneKeepsTheZone() {
        assertEquals("SELECT CASE WHEN c THEN CAST(floci_at_timezone(a, 'Asia/Tokyo') AS tstz_Asia_sTokyo) "
                        + "ELSE CAST(floci_at_timezone(b, 'Asia/Tokyo') AS tstz_Asia_sTokyo) END FROM t",
                TrinoSqlCompatibility.translate("SELECT CASE WHEN c THEN a AT TIME ZONE 'Asia/Tokyo' "
                        + "ELSE b AT TIME ZONE 'asia/tokyo' END FROM t"));
    }

    @Test
    void atTimeZoneOutsideACaseThatMixesZonesKeepsItsZone() {
        assertEquals("SELECT CAST(floci_at_timezone(a, 'Europe/London') AS tstz_Europe_sLondon), "
                        + "floci_zoned_time(CASE WHEN c THEN floci_zoned(CAST(floci_at_timezone(a, 'Europe/London') AS tstz_Europe_sLondon)) "
                        + "ELSE floci_zoned(CAST(floci_at_timezone(a, 'Asia/Tokyo') AS tstz_Asia_sTokyo)) END), "
                        + "CAST(floci_at_timezone(a, 'Asia/Tokyo') AS tstz_Asia_sTokyo) FROM t",
                TrinoSqlCompatibility.translate("SELECT a AT TIME ZONE 'Europe/London', "
                        + "CASE WHEN c THEN a AT TIME ZONE 'Europe/London' ELSE a AT TIME ZONE 'Asia/Tokyo' END, "
                        + "a AT TIME ZONE 'Asia/Tokyo' FROM t"));
    }

    /** floci-duck casts between the types of 32 zones, so a statement that names more keeps the timezone macro. */
    @Test
    void atTimeZoneIsKeptInAStatementThatNamesMoreZonesThanHaveCasts() {
        assertEquals(TrinoSqlCompatibility.CASTABLE_ZONE_TYPES + 1, MORE_THAN_HAVE_CASTS.size());
        String moved = MORE_THAN_HAVE_CASTS.stream().map(zone -> "created AT TIME ZONE '" + zone + "'")
                .collect(Collectors.joining(", "));
        String sql = "SELECT hour(created), " + moved + " FROM t";

        assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        String fewer = sql.substring(0, sql.lastIndexOf(", created")) + " FROM t";
        assertTrue(TrinoSqlCompatibility.translate(fewer).startsWith("SELECT floci_date_part('hour', created), CAST("),
                TrinoSqlCompatibility.translate(fewer));
    }

    @Test
    void toIso8601OfAnAtTimeZoneIsGivenItsOperandInUtcAndTheZone() {
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(created, 'UTC'), zone) FROM t",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(created AT TIME ZONE zone) FROM t"));
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(TIMESTAMP '2026-12-02 20:00:00', 'UTC'), t.\"zone\")",
                TrinoSqlCompatibility.translate(
                        "SELECT to_iso8601(TIMESTAMP '2026-12-02 20:00:00' at  time\nzone t.\"zone\")"));
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(floci_at_timezone(created, 'UTC'), 'UTC'), zone)",
                TrinoSqlCompatibility.translate(
                        "SELECT to_iso8601(created AT TIME ZONE 'UTC' AT TIME ZONE zone)"));
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(with_timezone(created, 'UTC'), 'UTC'), zone)",
                TrinoSqlCompatibility.translate(
                        "SELECT to_iso8601(with_timezone(created, 'UTC') AT TIME ZONE zone)"));
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(created[1], 'UTC'), zones['a, b'])",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(created[1] AT TIME ZONE zones['a, b'])"));
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(ARRAY[a, b][1], 'UTC'), zone)",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(ARRAY[a, b][1] AT TIME ZONE zone)"));
    }

    @Test
    void commentsAndParenthesesAroundAZonedArgumentAreDropped() {
        assertEquals("SELECT floci_to_iso8601_zoned(with_timezone(created, zone), zone)",
                TrinoSqlCompatibility.translate(
                        "SELECT to_iso8601 /* iso */ ( ( with_timezone(created, zone) ) )"));
        assertEquals("SELECT floci_to_iso8601_zoned(with_timezone(created  ,   zone), zone)",
                TrinoSqlCompatibility.translate(
                        "SELECT to_iso8601(with_timezone(created -- the wall time\n, /* zone */ zone))"));
    }

    @Test
    void theArgumentsOfAZonedToIso8601AreTranslatedThemselves() {
        assertEquals("SELECT floci_to_iso8601_zoned(with_timezone(CAST(a AS TIMESTAMP[])[1], "
                        + "json_extract_scalar(j, '/zone')), json_extract_scalar(j, '/zone'))",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(with_timezone(CAST(a AS ARRAY<TIMESTAMP>)[1], "
                        + "json_extract_scalar(j, '$.zone')))"));
    }

    @Test
    void toIso8601OfAnyOtherArgumentIsLeftAsWritten() {
        for (String sql : List.of(
                "SELECT to_iso8601(created) FROM t",
                "WITH z AS (SELECT with_timezone(created, zone) AS at FROM t) SELECT to_iso8601(at) FROM z",
                "SELECT to_iso8601((SELECT with_timezone(created, zone) FROM t))",
                "SELECT to_iso8601(with_timezone(created, zone) + INTERVAL '1' DAY)",
                "SELECT to_iso8601(date_trunc('day', with_timezone(created, zone)))",
                "SELECT to_iso8601(a + b AT TIME ZONE zone)",
                "SELECT to_iso8601(created AT TIME ZONE 'Asia/' || city)",
                "SELECT to_iso8601(CASE WHEN c THEN a ELSE b AT TIME ZONE zone END)",
                "SELECT to_iso8601(with_timezone(created))",
                "SELECT to_iso8601(with_timezone(created, ))",
                "SELECT to_iso8601(from_iso8601_timestamp(s, 'x'))",
                "SELECT my_to_iso8601(with_timezone(created, zone))",
                "SELECT s.to_iso8601(with_timezone(created, zone))",
                "SELECT to_iso8601(with_timezone(created, zone)",
                "SELECT 'to_iso8601(with_timezone(created, ''UTC''))', \"to_iso8601(at_timezone(a, b))\"",
                "SELECT 1 -- to_iso8601(with_timezone(created, 'UTC'))")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
    }

    /** DuckDB lets a grouped query name no column outside its grouping expressions, which the argument may be. */
    @Test
    void inAGroupedQueryOnlyARewriteNamingNoOtherColumnIsMade() {
        assertEquals("SELECT floci_to_iso8601_zoned(with_timezone(created, 'UTC'), 'UTC'), "
                        + "floci_to_iso8601_zoned(from_iso8601_timestamp('2026-12-02T08:22Z'), "
                        + "floci_iso8601_zone('2026-12-02T08:22Z')) FROM t GROUP BY with_timezone(created, 'UTC')",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(with_timezone(created, 'UTC')), "
                        + "to_iso8601(from_iso8601_timestamp('2026-12-02T08:22Z')) "
                        + "FROM t GROUP BY with_timezone(created, 'UTC')"));
        for (String sql : List.of(
                "SELECT to_iso8601(with_timezone(created, zone)) FROM t GROUP BY with_timezone(created, zone)",
                "SELECT to_iso8601(from_iso8601_timestamp(s)) FROM t GROUP BY from_iso8601_timestamp(s)",
                "SELECT to_iso8601(created AT TIME ZONE zone) FROM t group  by created AT TIME ZONE zone",
                "SELECT to_iso8601(at_timezone(created, zone)) FROM t GROUP /* key */ BY 1",
                "SELECT CAST(to_iso8601(created AT TIME ZONE zone) AS varchar) FROM t GROUP BY created, zone")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(created, 'UTC'), zone) AS \"group by\" FROM grouped_by",
                TrinoSqlCompatibility.translate(
                        "SELECT to_iso8601(created AT TIME ZONE zone) AS \"group by\" FROM grouped_by"));
        assertEquals("SELECT to_iso8601(%s) FROM t GROUP BY %s".formatted(ZONED_CREATED, ZONED_CREATED),
                TrinoSqlCompatibility.translate("SELECT to_iso8601(created AT TIME ZONE 'Asia/Tokyo') FROM t "
                        + "GROUP BY created AT TIME ZONE 'Asia/Tokyo'"));
    }

    /** A GROUP BY restricts the query it is written in and the subqueries of that query, and no other. */
    @Test
    void aGroupByBesideOrBelowACallLeavesItsRewriteWhole() {
        assertEquals("WITH keys AS (SELECT k FROM t GROUP BY k) "
                        + "SELECT floci_to_iso8601_zoned(with_timezone(created, zone), zone) FROM u",
                TrinoSqlCompatibility.translate("WITH keys AS (SELECT k FROM t GROUP BY k) "
                        + "SELECT to_iso8601(with_timezone(created, zone)) FROM u"));
        assertEquals("SELECT floci_to_iso8601_zoned(at_timezone(created, 'UTC'), zone), (SELECT max(k) FROM t GROUP BY g) "
                        + "FROM (SELECT created, zone FROM u GROUP BY created, zone) AS grouped",
                TrinoSqlCompatibility.translate("SELECT to_iso8601(created AT TIME ZONE zone), (SELECT max(k) FROM t GROUP BY g) "
                        + "FROM (SELECT created, zone FROM u GROUP BY created, zone) AS grouped"));
        for (String sql : List.of(
                "SELECT v FROM (SELECT to_iso8601(with_timezone(created, zone)) AS v FROM t GROUP BY 1) AS grouped",
                "SELECT (SELECT to_iso8601(with_timezone(t.created, t.zone))) FROM t GROUP BY with_timezone(t.created, t.zone)",
                "SELECT to_iso8601(with_timezone((SELECT max(created) FROM u), zone)) FROM t GROUP BY zone")) {
            assertEquals(sql, TrinoSqlCompatibility.translate(sql));
        }
        assertEquals("SELECT v FROM (SELECT to_iso8601(with_timezone(created, zone)) AS v FROM t GROUP BY 1) AS grouped "
                        + "WHERE v <> floci_to_iso8601_zoned(with_timezone(created, zone), zone)",
                TrinoSqlCompatibility.translate(
                        "SELECT v FROM (SELECT to_iso8601(with_timezone(created, zone)) AS v FROM t GROUP BY 1) AS grouped "
                                + "WHERE v <> to_iso8601(with_timezone(created, zone))"));
    }

    /** Brackets count when splitting arguments, so a JSON function given an array element still gets its path. */
    @Test
    void aJsonPathAfterAnArrayElementArgumentIsTranslated() {
        assertEquals("SELECT json_extract_scalar(ARRAY['{\"a\":1}', '{}'][1], '/a')",
                TrinoSqlCompatibility.translate("SELECT json_extract_scalar(ARRAY['{\"a\":1}', '{}'][1], '$.a')"));
    }

    @Test
    void anUnbalancedCastIsReturnedAsWritten() {
        assertEquals("SELECT CAST(x AS ARRAY<JSON>", TrinoSqlCompatibility.translate("SELECT CAST(x AS ARRAY<JSON>"));
    }

    @Test
    void theRecordedFormDropsTrailingSemicolonsAndTheWhitespaceAroundTheStatement() {
        assertEquals("SELECT 1", TrinoSqlCompatibility.recordedForm("SELECT 1;"));
        assertEquals("SELECT 1", TrinoSqlCompatibility.recordedForm("SELECT 1 ;"));
        assertEquals("SELECT 1", TrinoSqlCompatibility.recordedForm("\n  SELECT 1;; ;\n"));
        assertEquals("DROP TABLE t", TrinoSqlCompatibility.recordedForm("DROP TABLE t;;"));
        assertEquals("SELECT 1", TrinoSqlCompatibility.recordedForm(";SELECT 1"));
        assertEquals("SELECT 1", TrinoSqlCompatibility.recordedForm("SELECT 1"));
    }

    @Test
    void aQueryHoldingNoStatementIsRecordedAsGiven() {
        for (String sql : List.of("", "   \n", ";", "; ;")) {
            assertEquals(sql, TrinoSqlCompatibility.recordedForm(sql));
            assertFalse(TrinoSqlCompatibility.holdsSeveralStatements(sql));
        }
        assertEquals("-- only a comment", TrinoSqlCompatibility.recordedForm(" -- only a comment\n;"));
    }

    @Test
    void theRecordedFormKeepsCommentsAtEitherEndAndSemicolonsInsideTheStatement() {
        assertEquals("SELECT 1 -- done", TrinoSqlCompatibility.recordedForm("SELECT 1 -- done\r\n"));
        assertEquals("SELECT 1 -- done", TrinoSqlCompatibility.recordedForm("SELECT 1 -- done\r;"));
        assertEquals("SELECT 1 /* c */", TrinoSqlCompatibility.recordedForm("SELECT 1 /* c */;"));
        assertEquals("-- lead\nSELECT 1", TrinoSqlCompatibility.recordedForm("\n-- lead\nSELECT 1;"));
        assertEquals("SELECT 'a;b' AS \"c;\"", TrinoSqlCompatibility.recordedForm("SELECT 'a;b' AS \"c;\";"));
    }

    @Test
    void aSemicolonWithAStatementOnBothSidesSeparatesTwo() {
        assertTrue(TrinoSqlCompatibility.holdsSeveralStatements("SELECT 1; SELECT 2"));
        assertTrue(TrinoSqlCompatibility.holdsSeveralStatements("SELECT 1; -- done"));
        assertTrue(TrinoSqlCompatibility.holdsSeveralStatements("SELECT 1; /* done */"));
        assertTrue(TrinoSqlCompatibility.holdsSeveralStatements("-- lead\n; SELECT 1"));
        assertTrue(TrinoSqlCompatibility.holdsSeveralStatements("INSERT INTO t VALUES (3);INSERT INTO t VALUES (4)"));
        assertTrue(TrinoSqlCompatibility.holdsSeveralStatements("SELECT 1 -- a carriage return ends me\r; SELECT 2"));
        assertFalse(TrinoSqlCompatibility.holdsSeveralStatements("SELECT 1;; ;\n"));
        assertFalse(TrinoSqlCompatibility.holdsSeveralStatements(";SELECT 1"));
        assertFalse(TrinoSqlCompatibility.holdsSeveralStatements(
                "SELECT 'a; b' AS s, \"c;d\" AS q -- e; f\n/* g; h */"));
    }

    /** Athena (engine v3) runs this: a backtick-quoted name is one token, as in Trino's lexer. */
    @Test
    void aSemicolonInABacktickQuotedNameSeparatesNothing() {
        assertFalse(TrinoSqlCompatibility.holdsSeveralStatements(
                "CREATE EXTERNAL TABLE t (`a;b` int, `c``;d` int) LOCATION 's3://bucket/t/'"));
    }

    /**
     * Trino ends the comment at its first close, leaving a literal holding the semicolon; DuckDB nests it, leaving a
     * second INSERT. Either reading's second statement counts, and Athena (engine v3) rejects the query too.
     */
    @Test
    void aSecondStatementEitherTrinoOrDuckDbWouldReadCounts() {
        assertTrue(TrinoSqlCompatibility.holdsSeveralStatements(
                "INSERT INTO t VALUES (1) /* outer /* inner */ ' */; INSERT INTO t VALUES (2) -- '"));
        assertFalse(TrinoSqlCompatibility.holdsSeveralStatements("SELECT /* a /* b */ 1 AS a"));
    }

    /** Athena (engine v3) splits Hive DDL by the same rules, so it rejects this as two statements too. */
    @Test
    void aSemicolonAfterAHiveBackslashEscapeSeparatesStatementsAsOnAthena() {
        assertTrue(TrinoSqlCompatibility.holdsSeveralStatements(
                "CREATE EXTERNAL TABLE t (id string COMMENT 'a\\'; b') LOCATION 's3://bucket/t/'"));
    }

    @Test
    void parametersAreBoundInOrderEachAsAnExpressionOfItsOwn() {
        assertEquals("SELECT 'eu' AS s, (1 + 1) * 2 AS n FROM t WHERE d = date('2026-11-10')",
                TrinoSqlCompatibility.bindParameters("SELECT ? AS s, ? * 2 AS n FROM t WHERE d = date(?)",
                        List.of("'eu'", "1 + 1", "'2026-11-10'")));
        assertEquals("SELECT (ARRAY[1, 2]), (f(a, b)), 'x, y', 10, (-1)",
                TrinoSqlCompatibility.bindParameters("SELECT ?, ?, ?, ?, ?",
                        List.of("ARRAY[1, 2]", "f(a, b)", "'x, y'", "10", "-1")));
    }

    /** As on Athena (engine v3), which returns these values as the strings 1);SELECT(2, 1;SELECT2 and 1,2. */
    @Test
    void aValueThatIsNotOneExpressionIsBoundAsAStringOfItsTokens() {
        assertEquals("SELECT '1);SELECT(2' AS a, '1;SELECT2' AS b, '1,2' AS c, '''a b'',1' AS d",
                TrinoSqlCompatibility.bindParameters("SELECT ? AS a, ? AS b, ? AS c, ? AS d",
                        List.of("1); SELECT (2", "1; SELECT 2", "1, 2", "'a b', 1")));
    }

    /** Brackets as many as they close but not pairing up make no expression either; nested ones that pair do. */
    @Test
    void aValueWhoseBracketsDoNotPairUpIsBoundAsAStringOfItsTokens() {
        assertEquals("SELECT '(1]' AS a, '([)]' AS b, (f([1], (2))) AS c",
                TrinoSqlCompatibility.bindParameters("SELECT ? AS a, ? AS b, ? AS c",
                        List.of("(1]", "([ ) ]", "f([1], (2))")));
    }

    /**
     * An open quote would turn the literals after the placeholder inside out, so the semicolons in them would end
     * the statement. Athena (engine v3) returns {@code 'a} as the string {@code 'a}.
     */
    @Test
    void aValueLeavingAQuoteOpenIsBoundAsAStringAndAddsNoStatement() {
        String bound = TrinoSqlCompatibility.bindParameters(
                "INSERT INTO t VALUES (?, '); INSERT INTO t2 VALUES (9); --')", List.of("'a"));

        assertEquals("INSERT INTO t VALUES ('''a', '); INSERT INTO t2 VALUES (9); --')", bound);
        assertFalse(TrinoSqlCompatibility.holdsSeveralStatements(bound));
        assertEquals("INSERT INTO t VALUES ('''' || '); INSERT INTO t VALUES (9); --')",
                TrinoSqlCompatibility.bindParameters("INSERT INTO t VALUES (? || '); INSERT INTO t VALUES (9); --')",
                        List.of("'")));
    }

    /** As on Athena (engine v3): a lone name is a string, even where a column has it; TRUE, NULL and the like are not. */
    @Test
    void aLoneNameIsBoundAsAStringAndAKeywordAsAnExpression() {
        assertEquals("SELECT 'x' AS a, '\"x\"' AS b, (true) AS c, (null) AS d, (current_date) AS e, (abs(-3)) AS f",
                TrinoSqlCompatibility.bindParameters("SELECT ? AS a, ? AS b, ? AS c, ? AS d, ? AS e, ? AS f",
                        List.of("x", "\"x\"", "true", "null", "current_date", "abs(-3)")));
    }

    /** Athena (engine v3) returns 1 for both: the value is a token of its own. */
    @Test
    void aBoundValueIsSpacedFromTheTokensAroundIt() {
        assertEquals("SELECT 1 e2", TrinoSqlCompatibility.bindParameters("SELECT ?e2", List.of("1")));
        assertEquals("SELECT 1", TrinoSqlCompatibility.bindParameters("SELECT?", List.of("1")));
        assertEquals("SELECT (1 + 1)", TrinoSqlCompatibility.bindParameters("SELECT?", List.of("1 + 1")));
        assertEquals("SELECT 'a' || 'b'", TrinoSqlCompatibility.bindParameters("SELECT ? || 'b'", List.of("'a'")));
    }

    /** A literal goes in as if written in place, so a JSON path given as a parameter is translated too. */
    @Test
    void aLiteralValueIsBoundBareAndTranslatedAsIfWrittenInPlace() {
        assertEquals("SELECT json_extract_scalar(j, '/a b') AS v", TrinoSqlCompatibility.translate(
                TrinoSqlCompatibility.bindParameters("SELECT json_extract_scalar(j, ?) AS v",
                        List.of("'$[\"a b\"]'"))));
    }

    @Test
    void aQuestionMarkInALiteralAQuotedIdentifierOrACommentIsNotAPlaceholder() {
        assertEquals("SELECT '?' AS \"?\", 'x' AS v -- ?\n/* ? */",
                TrinoSqlCompatibility.bindParameters("SELECT '?' AS \"?\", ? AS v -- ?\n/* ? */", List.of("'x'")));
    }

    @Test
    void aStatementWithoutPlaceholdersRunsAsWrittenWhateverItsParameters() {
        assertEquals("SELECT 1 AS a", TrinoSqlCompatibility.bindParameters("SELECT 1 AS a", List.of("1")));
        assertEquals("SELECT 1 AS a", TrinoSqlCompatibility.bindParameters("SELECT 1 AS a", null));
    }

    @Test
    void aLineCommentInAValueRunsOnOverTheValuesAfterIt() {
        assertEquals("SELECT 1 AS a", TrinoSqlCompatibility.bindParameters("SELECT ? AS a", List.of("1 -- x")));
        assertEquals("INVALID_PARAMETER_USAGE: line 1:1: Incorrect number of parameters: expected 2 but found 1",
                assertThrows(AwsException.class, () -> TrinoSqlCompatibility.bindParameters("SELECT ? AS a, ? AS b",
                        List.of("1 -- x", "2"))).getMessage());
    }

    @Test
    void aParameterCountThatDoesNotMatchFailsAtWhereTheStatementStarts() {
        assertEquals("INVALID_PARAMETER_USAGE: line 1:1: Incorrect number of parameters: expected 1 but found 2",
                assertThrows(AwsException.class, () -> TrinoSqlCompatibility.bindParameters("SELECT ? AS a",
                        List.of("1", "2"))).getMessage());
        assertEquals("INVALID_PARAMETER_USAGE: line 1:1: Incorrect number of parameters: expected 1 but found 0",
                assertThrows(AwsException.class, () -> TrinoSqlCompatibility.bindParameters("SELECT ? AS a",
                        List.of())).getMessage());
        assertEquals("INVALID_PARAMETER_USAGE: line 2:1: Incorrect number of parameters: expected 1 but found 0",
                assertThrows(AwsException.class, () -> TrinoSqlCompatibility.bindParameters("-- lead\nSELECT ? AS a",
                        null)).getMessage());
    }
}
