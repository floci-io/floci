package io.floci.aws.services.athena;

import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.athena.AthenaResultSets.types;
import static io.floci.aws.services.athena.AthenaResultSets.values;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A {@code timestamp with time zone} that carries a zone is compared with a subquery's rows, and takes a
 * {@code lag} or {@code lead} default, of another zone or of none: the real floci-duck sidecar has no cast to a
 * zone's type from either. Every zoned value below is the instant 2026-12-02T20:07:08.946Z unless a test says
 * otherwise, and the answers are the ones Athena (engine version 3) gives, but where a test names a difference.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaZonedSubqueryComparisonSidecarIntegrationTest {

    private static final String TOKYO = "with_timezone(TIMESTAMP '2026-12-03 05:07:08.946', 'Asia/Tokyo')";
    private static final String NEW_YORK = "with_timezone(TIMESTAMP '2026-12-02 15:07:08.946', 'America/New_York')";
    private static final String UTC = "from_iso8601_timestamp('2026-12-02T20:07:08.946Z')";
    private static final String EARLIER = "with_timezone(TIMESTAMP '2026-12-01 15:07:08.946', 'America/New_York')";
    /** The instant 2026-01-01T05:00:00Z. */
    private static final String NEW_YEAR_IN_NEW_YORK = "with_timezone(TIMESTAMP '2026-01-01 00:00:00.000', 'America/New_York')";
    private static final String NEW_YEAR_IN_UTC = "from_iso8601_timestamp('2026-01-01T00:00:00Z')";
    private static final String TWO_ROWS = "(VALUES (1, 10, 10.5E0, 'a'), (2, 20, 20.5E0, 'b')) AS t (k, i, f, s)";

    @Inject
    AthenaSidecarQueryRunner athena;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createBucket() {
        athena.createBucket("athena-zoned-compare");
    }

    @AfterEach
    void deleteBucket() {
        athena.deleteBucket();
    }

    @Test
    void aZonedValueIsComparedWithASubquerysRowsByInstant() {
        ResultSet results = athena.results("SELECT x IN (SELECT " + NEW_YORK + ") AS other_zone, x IN (SELECT " + UTC
                + ") AS no_zone, x NOT IN (SELECT " + NEW_YORK + ") AS not_in, x = ANY (SELECT " + UTC + ") AS any_row, "
                + "x > ALL (SELECT " + EARLIER + ") AS all_rows, x <> SOME (SELECT " + NEW_YORK + " UNION ALL SELECT "
                + EARLIER + ") AS some_row, x IN (SELECT " + EARLIER + ") AS absent, x IN (VALUES (" + UTC
                + ")) AS listed FROM (SELECT " + TOKYO + " AS x)");

        assertEquals(List.of("true", "true", "false", "true", "true", "true", "false", "true"), values(results).get(1));
    }

    @Test
    void aRowWithAZonedValueIsComparedWithASubquerysRows() {
        ResultSet results = athena.results("SELECT (x, k) IN (SELECT " + NEW_YORK + ", 1) AS same, (x, k) IN (SELECT " + UTC
                + ", 2) AS other_number, ROW(k, x) NOT IN (SELECT 1, " + EARLIER + ") AS other_instant "
                + "FROM (SELECT " + TOKYO + " AS x, 1 AS k)");

        assertEquals(List.of("true", "false", "true"), values(results).get(1));
    }

    /** A row with a {@code NULL} neither equals nor differs from another, however many parentheses it is in. */
    @Test
    void aRowInMoreParenthesesComparesItsNullsAsOneInItsOwn() {
        String rows = " (SELECT q.i, q.s FROM (VALUES (10, 'a'), (NULL, NULL)) AS q (i, s))";
        String source = " FROM (VALUES (1, 10, 'a'), (2, 20, 'b'), (3, NULL, NULL)) AS t (k, i, s) ORDER BY k";
        List<List<String>> expected = Stream.of("true", null, null)
                .map(in -> Arrays.asList(in, in == null ? null : "false", in, null)).toList();

        for (String row : List.of("(i, s)", "((i, s))", "(((i, s)))", "(ROW(i, s))", "( /* a row */ (i, s) -- (\n )")) {
            ResultSet results = athena.results("SELECT " + row + " IN" + rows + " AS a, " + row + " NOT IN" + rows + " AS b, "
                    + row + " = ANY" + rows + " AS c, ((i, NULL)) IN" + rows + " AS d, " + TOKYO + " AS x" + source);
            assertEquals(expected, values(results).stream().skip(1).map(values -> values.subList(0, 4)).toList(), row);
        }
        assertEquals(List.of("true"), values(athena.results("SELECT ((x, 1)) IN (SELECT " + NEW_YORK + ", 1) AS a FROM (SELECT "
                + TOKYO + " AS x)")).get(1));
    }

    /** The type of a column that holds a zoned value inside keeps its zone, and the macros cannot take it apart. */
    @Test
    void aColumnThatHoldsAZonedValueIsComparedOnceItIsCastToATypeWithoutTheZone() {
        String source = " FROM (SELECT ARRAY[" + TOKYO + "] AS a, ROW(" + TOKYO + ", 1) AS r)";
        String rowType = " AS row(t timestamp with time zone, n integer))";
        ResultSet results = athena.results("SELECT a IN (SELECT ARRAY[" + TOKYO + "]) AS same_zone, "
                + "CAST(a AS array(timestamp with time zone)) IN (SELECT ARRAY[" + NEW_YORK + "]) AS array_cast, "
                + "CAST(r" + rowType + " IN (SELECT ROW(" + NEW_YORK + ", 1)) AS row_cast, lag(CAST(r" + rowType
                + ", 1, CAST(ROW(" + NEW_YORK + ", 1)" + rowType + ") OVER () = CAST(r" + rowType + " AS row_default" + source);

        assertEquals(List.of("true", "true", "true", "true"), values(results).get(1));
    }

    @Test
    void anAggregateOfZonedValuesIsComparedInAFilterOfGroups() {
        ResultSet results = athena.results("SELECT k, max(x) IN (SELECT " + UTC + ") AS latest FROM (SELECT k, CASE k WHEN 1 THEN "
                + TOKYO + " ELSE " + TOKYO + " - INTERVAL '1' DAY END AT TIME ZONE 'Asia/Tokyo' AS x FROM " + TWO_ROWS
                + ") WHERE x IN (SELECT " + NEW_YORK + " UNION ALL SELECT " + EARLIER + ") GROUP BY k HAVING min(x) "
                + "NOT IN (SELECT " + EARLIER + ") ORDER BY k");

        assertEquals(List.of(List.of("k", "latest"), List.of("1", "true")), values(results));
    }

    @Test
    void aValueWithoutAZoneIsComparedTheSameBesideAZonedOne() {
        String comparisons = "i IN (SELECT 10) AS a, s NOT IN (SELECT 'b') AS b, f > ALL (SELECT 15) AS c, "
                + "(i, s) IN (SELECT 20, 'b') AS d, CAST(i AS bigint) = ANY (SELECT 20) AS e, "
                + "DATE '2026-12-03' IN (SELECT DATE '2026-12-03') AS g";
        ResultSet alone = athena.results("SELECT " + comparisons + " FROM " + TWO_ROWS + " ORDER BY k");
        ResultSet beside = athena.results("SELECT " + comparisons + ", " + TOKYO + " AS x FROM " + TWO_ROWS + " ORDER BY k");

        assertEquals(List.of("true", "true", "false", "false", "false", "true"), values(alone).get(1));
        assertEquals(values(alone).subList(1, 3),
                values(beside).subList(1, 3).stream().map(row -> row.subList(0, 6)).toList());
    }

    /**
     * Athena shows a default in the zone it was written with (2026-01-01 00:00:00.000 America/New_York and
     * 2026-01-01 00:00:00.000 UTC here). The zone travels as the type of the expression, so it is shown in the
     * zone of the value it stands in for.
     */
    @Test
    void aLagOrLeadDefaultOfAnotherZoneOrOfNoneIsShownInTheValuesZone() {
        ResultSet results = athena.results("SELECT lag(x, 1, " + NEW_YEAR_IN_NEW_YORK + ") OVER (ORDER BY k) AS other_zone, "
                + "lead(x, 1, " + NEW_YEAR_IN_UTC + ") OVER (ORDER BY k) AS no_zone, "
                + "hour(lag(x, 1, " + NEW_YEAR_IN_NEW_YORK + ") OVER (ORDER BY k)) AS h, "
                + "lag(x, 1, DATE '2026-01-01') OVER (ORDER BY k) AS a_date "
                + "FROM (SELECT k, " + TOKYO + " AS x FROM " + TWO_ROWS + ") ORDER BY k");

        assertEquals("timestamp with time zone", results.getMetadata().getColumnInfo().getFirst().getType());
        assertEquals(List.of("2026-01-01 14:00:00.000 Asia/Tokyo", "2026-12-03 05:07:08.946 Asia/Tokyo", "14",
                "2026-01-01 09:00:00.000 Asia/Tokyo"), values(results).get(1));
        assertEquals(List.of("2026-12-03 05:07:08.946 Asia/Tokyo", "2026-01-01 09:00:00.000 Asia/Tokyo", "5",
                "2026-12-03 05:07:08.946 Asia/Tokyo"), values(results).get(2));
    }

    @Test
    void aValueWithoutAZoneTakesAZonedDefault() {
        ResultSet results = athena.results("SELECT lag(" + NEW_YEAR_IN_UTC + ", 1, x) OVER (ORDER BY k) AS no_zone "
                + "FROM (SELECT k, " + TOKYO + " AS x FROM " + TWO_ROWS + ") ORDER BY k");

        assertEquals(List.of(List.of("2026-12-02 20:07:08.946 UTC"), List.of("2026-01-01 00:00:00.000 UTC")),
                values(results).subList(1, 3));
    }

    /** A value of one of several zones, or of a computed one, has no zone's type and is carried with its zone. */
    @Test
    void aValueThatMixesZonesIsComparedByInstant() {
        String perRow = "CASE k WHEN 1 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE 'America/New_York' END";
        ResultSet results = athena.results("SELECT " + perRow + " IN (SELECT " + NEW_YORK + ") AS a_case, "
                + "ts AT TIME ZONE zone >= ALL (SELECT " + NEW_YORK + ") AS computed "
                + "FROM (SELECT k, TIMESTAMP '2026-12-02 20:07:08.946' AS ts, "
                + "CASE k WHEN 1 THEN 'Asia/Tokyo' ELSE 'America/New_York' END AS zone FROM " + TWO_ROWS + ") ORDER BY k");

        assertEquals(List.of(List.of("true", "true"), List.of("true", "true")),
                values(results).subList(1, 3));
    }

    /** Both sides of a comparison of rows are read alike, so a row equals the one it is written like. */
    @Test
    void aRowWithAValueThatMixesZonesEqualsItself() {
        String row = "(ts AT TIME ZONE zone, 1)";
        assertEquals(List.of("true", "true", "true", "true"), values(athena.results("SELECT " + row + " IN (" + row + ", ("
                + "ts, 2)), " + row + " BETWEEN " + row + " AND " + row + ", " + row + " IS NOT DISTINCT FROM " + row
                + ", ROW /* ( */ (n, 1) IN (SELECT 1, 1) FROM (SELECT TIMESTAMP '2026-12-02 20:07:08.946' AS ts, "
                + "'Asia/Tokyo' AS zone, 1 AS n, " + TOKYO + " AS x)")).get(1));
    }

    /** The zones of a value and a default that AT TIME ZONE moves are both seen, so each is read in its own. */
    @Test
    void aValueOrADefaultThatMixesZonesIsReadInItsOwn() {
        String perRow = "CASE k WHEN 1 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE 'America/New_York' END";
        ResultSet results = athena.results("SELECT hour(lag(" + perRow + ", 1, y) OVER (ORDER BY k)) AS a_value, "
                + "hour(lag(x, 1, ts AT TIME ZONE zone) OVER (ORDER BY k)) AS a_default, "
                + "hour(lead(" + perRow + ", 1, " + perRow + ") OVER (ORDER BY k)) AS both "
                + "FROM (SELECT k, " + TOKYO + " AS x, " + NEW_YEAR_IN_NEW_YORK + " AS y, "
                + "TIMESTAMP '2026-12-02 20:07:08.946' AS ts, 'America/New_York' AS zone FROM " + TWO_ROWS + ") ORDER BY k");

        assertEquals(List.of(List.of("0", "15", "15"), List.of("5", "5", "15")), values(results).subList(1, 3));
    }

    @Test
    void aSumThatKeepsTheZoneIsComparedByInstant() {
        assertEquals(List.of("true", "true"), values(athena.results("SELECT x - INTERVAL '1' DAY IN (SELECT " + EARLIER + "), "
                + "x + INTERVAL '1' MONTH > ALL (SELECT " + NEW_YORK + ") FROM (SELECT " + TOKYO + " AS x)")).get(1));
    }

    /** DuckDB refuses a subquery in the body of a lambda, which is where a macro would otherwise copy the value. */
    @Test
    void aScalarSubqueryTakesAZonedDefault() {
        ResultSet results = athena.results("SELECT lag((SELECT x), 1, y) OVER (ORDER BY k) AS correlated, "
                + "lag((SELECT " + NEW_YEAR_IN_UTC + "), 1, y) OVER (ORDER BY k) AS uncorrelated, "
                + "lag(x, 1, (SELECT y)) OVER (ORDER BY k) AS a_default FROM (SELECT k, " + TOKYO + " AS x, "
                + NEW_YEAR_IN_NEW_YORK + " AS y FROM " + TWO_ROWS + ") ORDER BY k");

        assertEquals(List.of(List.of("2026-01-01 14:00:00.000 Asia/Tokyo", "2026-01-01 05:00:00.000 UTC",
                        "2026-01-01 14:00:00.000 Asia/Tokyo"),
                List.of("2026-12-03 05:07:08.946 Asia/Tokyo", "2026-01-01 00:00:00.000 UTC",
                        "2026-12-03 05:07:08.946 Asia/Tokyo")), values(results).subList(1, 3));
    }

    @Test
    void aLineCommentThatEndsADefaultOrARowsFieldHidesNothing() {
        ResultSet results = athena.results("SELECT lag(i, 1, 0 -- fallback\n) OVER (ORDER BY k) AS a_default, "
                + "(x -- instant\n, k -- number\n) IN (SELECT " + NEW_YORK + ", 1) AS a_row "
                + "FROM (SELECT k, i, " + TOKYO + " AS x FROM " + TWO_ROWS + ") ORDER BY k");

        assertEquals(List.of(List.of("0", "true"), List.of("10", "false")), values(results).subList(1, 3));
    }

    @Test
    void anAggregateTakesADefaultThatIsAnAggregate() {
        ResultSet results = athena.results("SELECT lag(max(x), 1, min(y)) OVER (ORDER BY k) AS zoned, "
                + "lag(sum(i), 1, max(i)) OVER (ORDER BY k) AS number FROM (SELECT k, i, " + TOKYO + " AS x, "
                + NEW_YEAR_IN_NEW_YORK + " AS y FROM " + TWO_ROWS + ") GROUP BY k ORDER BY k");

        assertEquals(List.of(List.of("2026-01-01 14:00:00.000 Asia/Tokyo", "10"),
                List.of("2026-12-03 05:07:08.946 Asia/Tokyo", "10")), values(results).subList(1, 3));
    }

    /** DuckDB fails to plan a window function with a lambda in an argument where another lambda takes its type. */
    @Test
    void aWindowOverAValueReadThroughAMacroIsReadInItsZone() {
        ResultSet results = athena.results("SELECT hour(lag(date_trunc('day', x), 1, " + NEW_YEAR_IN_UTC + ") OVER (ORDER BY k)) AS h, "
                + "CAST(lead(x, 1, " + NEW_YEAR_IN_UTC + ") OVER (ORDER BY k) AS varchar) AS text "
                + "FROM (SELECT k, " + TOKYO + " AS x FROM " + TWO_ROWS + ") ORDER BY k");

        assertEquals(List.of(List.of("9", "2026-12-03 05:07:08.946 Asia/Tokyo"),
                List.of("0", "2026-01-01 09:00:00.000 Asia/Tokyo")), values(results).subList(1, 3));
    }

    /**
     * DuckDB gives each of these the type of the value, where Athena gives the type both widen to and refuses a
     * number for a text; a zone elsewhere in the statement changes neither answer.
     */
    @Test
    void aDefaultOfAnotherTypeIsTakenTheSameBesideAZonedValue() {
        String neighbours = "lag(i, 1, 1.5E0) OVER w AS a, lead(i, 1, BIGINT '99') OVER w AS b, lag(f, 1, 0) OVER w AS c, "
                + "lag(s, 1, NULL) OVER w AS d, lag(s, 1, 0) OVER w AS e, lead(s, 1, 'none') OVER w AS g, "
                + "lag(DATE '2026-12-03', 1, DATE '2026-01-01') OVER w AS h, lag(i, 2) OVER w AS j";
        String rest = " FROM " + TWO_ROWS + " WINDOW w AS (ORDER BY k) ORDER BY k";
        ResultSet alone = athena.results("SELECT " + neighbours + rest);
        ResultSet beside = athena.results("SELECT " + neighbours + ", " + TOKYO + " AS x" + rest);

        assertEquals(List.of("99", "10.5", "a", "a", "none", "2026-12-03"), values(alone).get(2).subList(1, 7));
        assertEquals(values(alone).subList(1, 3),
                values(beside).subList(1, 3).stream().map(row -> row.subList(0, 8)).toList());
        assertEquals(types(alone), types(beside).subList(0, 8));
    }

    /**
     * floci-duck casts between the types of 32 zones; the instant of a value needs no such cast. The first two
     * zones, Amsterdam and Andorra, keep the same time.
     */
    @Test
    void aStatementWithMoreZonesThanHaveCastsComparesAndTakesADefault() {
        List<String> zones = ZoneId.getAvailableZoneIds().stream().filter(zone -> zone.startsWith("Europe/")).sorted()
                .limit(33).toList();
        String columns = IntStream.range(0, zones.size())
                .mapToObj(n -> "with_timezone(TIMESTAMP '2026-12-02 20:07:08.946', '" + zones.get(n) + "') AS c" + n)
                .collect(Collectors.joining(", "));
        ResultSet results = athena.results("SELECT c0 IN (SELECT c1 FROM (SELECT " + columns + ")) AS same, c0 = ANY (SELECT "
                + UTC + ") AS no_zone, lag(c0, 1, c1) OVER () AS a_default FROM (SELECT " + columns + ")");

        assertEquals(List.of("true", "false", "2026-12-02 20:07:08.946 Europe/Amsterdam"), values(results).get(1));
    }
}
