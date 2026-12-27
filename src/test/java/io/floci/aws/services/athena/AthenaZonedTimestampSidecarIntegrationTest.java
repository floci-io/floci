package io.floci.aws.services.athena;

import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionState;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static io.floci.aws.services.athena.AthenaResultSets.values;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code timestamp with time zone} written with a literal zone keeps that zone through a query, as Athena's
 * does: the real floci-duck sidecar carries it as the value's type, and {@code GetQueryResults},
 * {@code to_iso8601} and {@code date} read it there. Every value below is the instant
 * 2026-12-02T20:00:00.946Z unless a test says otherwise, and the expected strings are the ones Athena (engine
 * version 3) returns, but where a test names a difference.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaZonedTimestampSidecarIntegrationTest {

    private static final String TOKYO = "with_timezone(TIMESTAMP '2026-12-03 05:00:00.946', 'Asia/Tokyo')";
    private static final String NEW_YORK = "with_timezone(TIMESTAMP '2026-12-02 15:00:00.946', 'America/New_York')";
    private static final String OFFSET = "from_iso8601_timestamp('2026-12-03T05:00:00.946+09:00')";
    private static final String KATHMANDU = "with_timezone(TIMESTAMP '2026-12-03 01:45:00.946', '+05:45')";
    /** The instant 2026-12-02T20:07:08.946Z. */
    private static final String MORNING = "with_timezone(TIMESTAMP '2026-12-03 05:07:08.946', 'Asia/Tokyo')";
    private static final String UTC = "with_timezone(TIMESTAMP '2026-12-02 20:00:00.946', 'UTC')";
    private static final String IN_TOKYO = " AT TIME ZONE 'Asia/Tokyo'";
    private static final String TS_IN_TOKYO = "ts" + IN_TOKYO;
    private static final String ZONED = "timestamp with time zone";

    @Inject
    AthenaSidecarQueryRunner athena;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createBucket() {
        athena.createBucket("athena-zoned");
    }

    @AfterEach
    void deleteBucket() {
        athena.deleteBucket();
    }

    @Test
    void aValueIsShownInTheZoneItWasWrittenWith() {
        ResultSet results = results("SELECT " + TOKYO + " AS tokyo, " + NEW_YORK + " AS new_york, " + OFFSET
                + " AS offset_zone, " + UTC + " AS utc, with_timezone(TIMESTAMP '2026-12-03 01:45:00.946', '+05:45') AS kathmandu");

        assertEquals(List.of(ZONED, ZONED, ZONED, ZONED, ZONED), types(results));
        assertEquals(List.of("2026-12-03 05:00:00.946 Asia/Tokyo", "2026-12-02 15:00:00.946 America/New_York",
                        "2026-12-03 05:00:00.946 +09:00", "2026-12-02 20:00:00.946 UTC", "2026-12-03 01:45:00.946 +05:45"),
                values(results).get(1));
    }

    @Test
    void aZoneIsShownByTheNameAthenaGivesIt() {
        String zoned = "with_timezone(TIMESTAMP '2026-12-03 05:00:00.946', '";
        ResultSet results = results("SELECT " + zoned + "Z') AS z, " + zoned + "UT') AS ut, " + zoned + "Zulu') AS zulu, "
                + zoned + "Etc/GMT-9') AS etc_gmt, " + zoned + "UTC+09:00') AS utc_offset, " + zoned
                + "GMT+09:00') AS gmt_offset, " + zoned + "asia/tokyo') AS lower, " + zoned + "Japan') AS link");

        assertEquals(List.of("2026-12-03 05:00:00.946 UTC", "2026-12-03 05:00:00.946 UTC", "2026-12-03 05:00:00.946 UTC",
                "2026-12-03 05:00:00.946 +09:00", "2026-12-03 05:00:00.946 +09:00", "2026-12-03 05:00:00.946 +09:00",
                "2026-12-03 05:00:00.946 Asia/Tokyo", "2026-12-03 05:00:00.946 Japan"), values(results).get(1));
    }

    @Test
    void aShortOffsetIsReadAsAthenaReadsIt() {
        String zoned = "with_timezone(TIMESTAMP '2026-12-03 05:00:00.946', '";
        ResultSet results = results("SELECT " + zoned + "Etc/UTC+0') AS utc_zero, " + zoned + "+0000') AS zero, "
                + zoned + "UTC+9') AS utc_nine, " + zoned + "Etc/UT+9') AS ut_nine, " + zoned + "+0900') AS nine, "
                + zoned + "Etc/GMT+09:00') AS reversed, to_iso8601(" + zoned + "Etc/UTC+0')) AS zero_iso, to_iso8601("
                + zoned + "UTC+9')) AS nine_iso");

        assertEquals(List.of("2026-12-03 05:00:00.946 UTC", "2026-12-03 05:00:00.946 UTC", "2026-12-03 05:00:00.946 +09:00",
                "2026-12-03 05:00:00.946 +09:00", "2026-12-03 05:00:00.946 +09:00", "2026-12-03 05:00:00.946 -09:00",
                "2026-12-03T05:00:00.946Z", "2026-12-03T05:00:00.946+09:00"), values(results).get(1));
    }

    @Test
    void aCommentBesideAZoneOrBeforeAnAliasNamedDateChangesNothing() {
        ResultSet results = results("SELECT date.d AS d, with_timezone(TIMESTAMP '2026-12-03 05:00:00.946', '+9' /* '+9' */) AS ts "
                + "FROM (VALUES (1)) AS /* alias */ date(d)");

        assertEquals(List.of("1", "2026-12-03 05:00:00.946 +09:00"), values(results).get(1));
    }

    /** The message is DuckDB's, where Athena says {@code 'Etc/Z' is not a valid time zone}. */
    @Test
    void aZoneAthenaDoesNotKnowIsRefused() {
        for (String zone : List.of("Etc/Z", "Nowhere/Zone")) {
            QueryExecution execution = athena.execute(
                    "SELECT with_timezone(TIMESTAMP '2026-12-03 05:00:00', '" + zone + "')", null);

            assertEquals(QueryExecutionState.FAILED, execution.getStatus().getState());
            assertTrue(execution.getStatus().getStateChangeReason().contains("Unknown TimeZone '" + zone + "'"),
                    execution.getStatus().getStateChangeReason());
        }
    }

    @Test
    void theZoneSurvivesACteAGroupByAndAnAggregate() {
        ResultSet results = results("WITH e AS (SELECT " + TOKYO + " AS ts) "
                + "SELECT ts, to_iso8601(ts) AS iso, max(ts) AS mx, to_iso8601(max(ts)) AS mxiso, date(ts) AS d "
                + "FROM e GROUP BY ts");

        assertEquals(List.of(ZONED, "varchar", ZONED, "varchar", "date"), types(results));
        assertEquals(List.of("2026-12-03 05:00:00.946 Asia/Tokyo", "2026-12-03T05:00:00.946+09:00",
                        "2026-12-03 05:00:00.946 Asia/Tokyo", "2026-12-03T05:00:00.946+09:00", "2026-12-03"),
                values(results).get(1));
    }

    @Test
    void theZoneSurvivesASubqueryAWindowAndConditionalFunctions() {
        ResultSet results = results("SELECT COALESCE(NULL, ts) AS filled, NULLIF(ts, later) AS kept, "
                + "greatest(ts, ts) AS top, to_iso8601(first_value(ts) OVER (ORDER BY tag)) AS first_iso, "
                + "CASE WHEN tag = 'a' THEN ts END AS chosen "
                + "FROM (SELECT 'a' AS tag, " + NEW_YORK + " AS ts, "
                + "with_timezone(TIMESTAMP '2026-12-02 16:00:00.946', 'America/New_York') AS later)");

        String newYork = "2026-12-02 15:00:00.946 America/New_York";
        assertEquals(List.of(newYork, newYork, newYork, "2026-12-02T15:00:00.946-05:00", newYork), values(results).get(1));
    }

    @Test
    void aDateIsReadInTheValuesZone() {
        ResultSet results = results("SELECT date(" + TOKYO + ") AS d, CAST(" + TOKYO + " AS date) AS cd, "
                + "TRY_CAST(" + TOKYO + " AS date) AS tcd, date(" + NEW_YORK + ") AS nd, date(" + OFFSET + ") AS od, "
                + "date(" + UTC + ") AS ud, CAST(" + TOKYO + " AS timestamp) AS cts");

        assertEquals(List.of("date", "date", "date", "date", "date", "date", "timestamp"), types(results));
        assertEquals(List.of("2026-12-03", "2026-12-03", "2026-12-03", "2026-12-02", "2026-12-03", "2026-12-02",
                "2026-12-02 20:00:00.946"), values(results).get(1));
    }

    /** Athena was not asked for the array: each element is the date it gives for that value alone. */
    @Test
    void aDateIsReadInTheValuesZoneAfterAKeywordAndInAnArray() {
        ResultSet results = results("SELECT extract(day FROM date(" + TOKYO + ")) AS day, "
                + "CAST(ARRAY[" + TOKYO + "] AS ARRAY(date)) AS days");

        assertEquals(List.of("bigint", "array"), types(results));
        assertEquals(List.of("3", "[2026-12-03]"), values(results).get(1));
    }

    @Test
    void aFieldIsReadInTheValuesZone() {
        ResultSet results = results("SELECT hour(ts) AS h, minute(ts) AS mi, second(ts) AS s, day(ts) AS d, "
                + "month(ts) AS mo, year(ts) AS y, quarter(ts) AS q, week(ts) AS w, extract(hour FROM ts) AS eh, "
                + "extract(day FROM ts) AS ed, hour(" + KATHMANDU + ") AS kh, minute(" + KATHMANDU + ") AS kmi, "
                + "timezone_hour(" + KATHMANDU + ") AS tzh, timezone_minute(" + KATHMANDU + ") AS tzm, "
                + "extract(TIMEZONE_HOUR FROM ts) AS etzh, extract(dow FROM ts) AS edow, extract(doy FROM ts) AS edoy FROM (SELECT " + MORNING + " AS ts)");

        assertEquals(List.of("5", "7", "8", "3", "12", "2026", "4", "49", "5", "3", "1", "45", "5", "45", "9", "4", "337"),
                values(results).get(1));
    }

    /** 2026-12-06 is a Sunday: the zoned value is still on Saturday in UTC. The numbering is Trino's documented one. */
    @Test
    void extractOfDowIsSevenOnASunday() {
        String sunday = "with_timezone(TIMESTAMP '2026-12-06 00:30:00', 'Asia/Tokyo')";
        String plain = "SELECT extract(dow FROM TIMESTAMP '2026-12-06 00:30:00') AS ts, extract(dow FROM DATE '2026-12-06') AS d, "
                + "extract(dow FROM DATE '2026-12-07') AS monday";

        assertEquals(List.of("7", "7", "1"), values(results(plain)).get(1));
        assertEquals(List.of("7", "7", "1", "7"),
                values(results(plain + ", extract(DOW FROM " + sunday + ") AS zoned")).get(1));
    }

    @Test
    void dateTruncTruncatesInTheValuesZoneAndKeepsIt() {
        ResultSet results = results("SELECT date_trunc('day', ts) AS d, to_iso8601(date_trunc('day', ts)) AS iso, "
                + "date(date_trunc('day', ts)) AS dt, hour(date_trunc('hour', ts)) AS h, "
                + "date_trunc('month', date_trunc('day', ts)) AS nested FROM (SELECT " + MORNING + " AS ts)");

        assertEquals(List.of(ZONED, "varchar", "date", "bigint", ZONED), types(results));
        assertEquals(List.of("2026-12-03 00:00:00.000 Asia/Tokyo", "2026-12-03T00:00:00.000+09:00", "2026-12-03", "5",
                "2026-12-01 00:00:00.000 Asia/Tokyo"), values(results).get(1));
    }

    /** New York's clocks go forward on 2026-03-08 and back on 2026-11-01, when 01:30 comes twice. */
    @Test
    void dateTruncFollowsAClockChange() {
        ResultSet results = results("SELECT to_iso8601(date_trunc('day', spring)) AS spring_day, "
                + "to_iso8601(date_trunc('day', autumn)) AS autumn_day, "
                + "to_iso8601(date_trunc('hour', first_pass)) AS first_hour, "
                + "to_iso8601(date_trunc('hour', second_pass)) AS second_hour "
                + "FROM (SELECT with_timezone(TIMESTAMP '2026-03-08 12:00:00', 'America/New_York') AS spring, "
                + "with_timezone(TIMESTAMP '2026-11-01 12:00:00', 'America/New_York') AS autumn, "
                + "COALESCE(NULLIF(" + NEW_YORK + ", " + NEW_YORK + "), TIMESTAMP '2026-11-01 05:30:00') AS first_pass, "
                + "COALESCE(NULLIF(" + NEW_YORK + ", " + NEW_YORK + "), TIMESTAMP '2026-11-01 06:30:00') AS second_pass)");

        assertEquals(List.of("2026-03-08T00:00:00.000-05:00", "2026-11-01T00:00:00.000-04:00",
                "2026-11-01T01:00:00.000-04:00", "2026-11-01T01:00:00.000-05:00"), values(results).get(1));
    }

    @Test
    void aCastToVarcharNamesTheValuesZone() {
        ResultSet results = results("SELECT CAST(" + TOKYO + " AS varchar) AS named, CAST(" + OFFSET
                + " AS varchar) AS offset_zone, CAST(CAST(" + TOKYO + " AS varchar) AS varchar) AS twice, "
                + "CAST(42 AS varchar) AS n, CAST(TIME '05:06:07' AS varchar) AS t, CAST(ARRAY[1, 2] AS varchar) AS a");

        assertEquals(List.of("2026-12-03 05:00:00.946 Asia/Tokyo", "2026-12-03 05:00:00.946 +09:00",
                "2026-12-03 05:00:00.946 Asia/Tokyo", "42", "05:06:07", "[1, 2]"), values(results).get(1));
    }

    /** Athena was asked for the result column of such a name, not for the cast: both show the same text. */
    @Test
    void aCastToVarcharSpellsTheZoneAsTheResultColumnDoes() {
        ResultSet results = results("SELECT ts, CAST(ts AS varchar) AS v FROM (SELECT "
                + "with_timezone(TIMESTAMP '2026-12-03 05:00:00.946', 'asia/tokyo') AS ts)");

        assertEquals(List.of("2026-12-03 05:00:00.946 Asia/Tokyo", "2026-12-03 05:00:00.946 Asia/Tokyo"),
                values(results).get(1));
    }

    /** Athena was not asked for a value past milliseconds: the cast writes the digits the result column shows. */
    @Test
    void aCastToVarcharKeepsDigitsPastMilliseconds() {
        ResultSet results = results("SELECT ts, CAST(ts AS varchar) AS v FROM (SELECT "
                + "with_timezone(TIMESTAMP '2026-12-03 05:00:00.946123', 'Asia/Tokyo') AS ts)");

        assertEquals(List.of("2026-12-03 05:00:00.946123 Asia/Tokyo", "2026-12-03 05:00:00.946123 Asia/Tokyo"),
                values(results).get(1));
    }

    /** Athena writes each element in its zone; DuckDB writes the array, whose elements show in UTC. */
    @Test
    void aCastToVarcharOfAnArrayOfZonedValuesRuns() {
        ResultSet results = results("SELECT CAST(ARRAY[" + TOKYO + "] AS varchar) AS a, CAST(array_agg(ts) AS varchar) AS agg "
                + "FROM (SELECT TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo' AS ts)");

        assertEquals(List.of("['2026-12-02 20:00:00.946+00']", "['2026-12-02 20:00:00+00']"), values(results).get(1));
    }

    @Test
    void wallTimeGroupsRowsByTheValuesZone() {
        ResultSet results = results("WITH e AS (SELECT with_timezone(ts, 'Asia/Tokyo') AS ts "
                + "FROM (VALUES (TIMESTAMP '2026-12-02 23:30:00'), (TIMESTAMP '2026-12-03 05:00:00'), "
                + "(TIMESTAMP '2026-12-03 08:30:00')) AS t (ts)) "
                + "SELECT date_trunc('day', ts) AS d, day(ts) AS n, CAST(max(ts) AS varchar) AS latest, count(*) AS c FROM e "
                + "GROUP BY date_trunc('day', ts), day(ts) HAVING day(ts) > 1 ORDER BY date_trunc('day', ts)");

        assertEquals(List.of(List.of("d", "n", "latest", "c"),
                List.of("2026-12-02 00:00:00.000 Asia/Tokyo", "2", "2026-12-02 23:30:00.000 Asia/Tokyo", "1"),
                List.of("2026-12-03 00:00:00.000 Asia/Tokyo", "3", "2026-12-03 08:30:00.000 Asia/Tokyo", "2")),
                values(results));
    }

    /** DuckDB takes no name but the grouping column's in such a query, the macros' own included. */
    @Test
    void wallTimeIsReadFromAGroupingColumn() {
        ResultSet results = results("SELECT hour(ts) AS h, date_trunc('day', ts) AS d, CAST(ts AS varchar) AS v "
                + "FROM (SELECT " + MORNING + " AS ts) GROUP BY ts");

        assertEquals(List.of("5", "2026-12-03 00:00:00.000 Asia/Tokyo", "2026-12-03 05:07:08.946 Asia/Tokyo"),
                values(results).get(1));
    }

    /** The zoned column is what brings the macros in; the first query has none and runs DuckDB's own functions. */
    @Test
    void aValueWithoutAZoneReadsTheSameBesideAZonedOne() {
        String plain = "SELECT hour(TIMESTAMP '2026-12-02 20:07:08') AS ts, hour(TIME '05:06:07') AS t, "
                + "day(DATE '2026-12-03') AS d, day(INTERVAL '3' DAY) AS i, "
                + "hour(with_timezone(TIMESTAMP '2026-12-02 20:07:08', 'UTC')) AS utc, "
                + "date_trunc('day', TIMESTAMP '2026-12-02 20:07:08') AS tts, date_trunc('month', DATE '2026-12-03') AS td, "
                + "date_trunc('day', with_timezone(TIMESTAMP '2026-12-02 20:07:08', 'UTC')) AS tutc, "
                + "hour(TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo') AS at_zone, "
                + "CAST(TIMESTAMP '2026-12-02 20:07:08' AS varchar) AS v, CAST(NULL AS varchar) AS missing";
        ResultSet alone = results(plain);
        ResultSet beside = results(plain + ", " + TOKYO + " AS zoned");

        assertEquals(List.of("20", "5", "3", "3", "20", "2026-12-02 00:00:00.000", "2026-12-01 00:00:00.000",
                "2026-12-02 00:00:00.000 UTC", "5", "2026-12-02 20:07:08"), values(alone).get(1).subList(0, 10));
        assertEquals(values(alone).get(1), values(beside).get(1).subList(0, 11));
        assertEquals(types(alone), types(beside).subList(0, 11));
    }

    /** The frame of a day before holds the row of the day before and not the one two days before. */
    @Test
    void aRangeOfAnIntervalTakesAZonedSortKey() {
        String frame = " RANGE BETWEEN INTERVAL '1' DAY PRECEDING AND CURRENT ROW)";
        ResultSet results = results("SELECT count(*) OVER (ORDER BY date_trunc('day', ts)" + frame + " AS by_day, "
                + "count(*) OVER (ORDER BY ts DESC" + frame + " AS by_instant, count(*) OVER (ORDER BY d" + frame
                + " AS by_date FROM (SELECT with_timezone(d, 'Asia/Tokyo') AS ts, d FROM (VALUES (DATE '2026-12-01'), "
                + "(DATE '2026-12-02'), (DATE '2026-12-04')) AS t (d)) ORDER BY d");

        assertEquals(List.of(List.of("by_day", "by_instant", "by_date"), List.of("1", "2", "1"), List.of("2", "1", "2"),
                List.of("1", "1", "1")), values(results));
    }

    @Test
    void aRangeOfAnIntervalInParenthesesTakesAZonedSortKey() {
        for (String offset : List.of("INTERVAL '1' DAY", "(INTERVAL '1' DAY)", "((INTERVAL '1' DAY))")) {
            ResultSet results = results("SELECT count(*) OVER (ORDER BY ts RANGE BETWEEN " + offset
                    + " PRECEDING AND CURRENT ROW) AS n FROM (SELECT " + TOKYO + " AS ts)");

            assertEquals("1", values(results).get(1).getFirst(), offset);
        }
    }

    @Test
    void aRelationNamedDateTruncIsNoCall() {
        assertEquals("5", values(results("WITH date_trunc(x) AS (SELECT " + TOKYO + ") SELECT hour(x) AS h FROM date_trunc"))
                .get(1).getFirst());
        assertEquals("5", values(results("SELECT hour(date_trunc.x) AS h FROM (SELECT " + TOKYO + ") AS date_trunc(x)"))
                .get(1).getFirst());
    }

    @Test
    void aTableAliasNamedLikeAFunctionIsNoCall() {
        ResultSet results = results("WITH days AS (SELECT 1 AS n) SELECT d, hour(" + TOKYO + ") AS h FROM days day (d)");

        assertEquals(List.of("1", "5"), values(results).get(1));
    }

    @Test
    void anIntervalAddedToAValueKeepsItsZone() {
        ResultSet results = results("SELECT " + TOKYO + " + INTERVAL '1' DAY AS later");

        assertEquals(List.of("2026-12-04 05:00:00.946 Asia/Tokyo"), values(results).get(1));
    }

    /** Nothing but the column beside them differs: a JSON value is no list until it is cast. */
    @Test
    void aJsonValueIsCastToAnArrayOfDateWithAndWithoutAZonedValueBesideIt() {
        String days = "SELECT CAST(json_parse('[\"2026-12-03\", null]') AS ARRAY(DATE)) AS days, "
                + "TRY_CAST(json_parse('[\"2026-12-03\", \"x\"]') AS ARRAY(DATE)) AS tried, "
                + "CAST(json_parse('[[\"2026-12-03\"]]') AS ARRAY(ARRAY(DATE))) AS nested";
        List<String> alone = values(results(days)).get(1);

        assertEquals(List.of("[2026-12-03, NULL]", "[2026-12-03, NULL]", "[[2026-12-03]]"), alone);
        assertEquals(alone, values(results(days + ", " + TOKYO + " AS ts")).get(1).subList(0, 3));
    }

    @Test
    void anArrayOfDateReadsAZoneAtAnyDepthAndLeavesOtherValuesAlone() {
        ResultSet results = results("SELECT CAST(ARRAY[ARRAY[" + TOKYO + ", NULL], NULL] AS ARRAY(ARRAY(date))) AS nested, "
                + "TRY_CAST(ARRAY[" + NEW_YORK + "] AS ARRAY(date)) AS tried, "
                + "CAST(ARRAY[TIMESTAMP '2026-12-02 20:00:00'] AS ARRAY(date)) AS plain, "
                + "CAST(array_agg(" + OFFSET + ") AS ARRAY(date)) AS grouped, "
                + "CAST(ARRAY[" + TOKYO + "] AS date array) AS postfix");

        assertEquals(List.of("[[2026-12-03, NULL], NULL]", "[2026-12-02]", "[2026-12-02]", "[2026-12-03]", "[2026-12-03]"),
                values(results).get(1));
    }

    /** The cast drops the zone here, where Athena keeps it. */
    @Test
    void aCastToATimestampWithTimeZoneTakesAPrecision() {
        ResultSet results = results("SELECT CAST(" + TOKYO + " AS timestamp(3) with time zone) AS t, "
                + "CAST(ARRAY[" + TOKYO + "] AS ARRAY(timestamp(3) with time zone))[1] AS element");

        assertEquals(List.of(ZONED, ZONED), types(results));
        assertEquals(List.of("2026-12-02 20:00:00.946 UTC", "2026-12-02 20:00:00.946 UTC"), values(results).get(1));
    }

    /** The last two wall times are still 2026-12-02 in UTC. */
    @Test
    void aDateGroupsRowsByTheDayInTheValuesZone() {
        ResultSet results = results("SELECT date(with_timezone(ts, 'Asia/Tokyo')) AS d, count(*) AS n "
                + "FROM (VALUES (TIMESTAMP '2026-12-02 23:30:00'), (TIMESTAMP '2026-12-03 05:00:00'), "
                + "(TIMESTAMP '2026-12-03 08:30:00')) AS t (ts) "
                + "GROUP BY date(with_timezone(ts, 'Asia/Tokyo')) ORDER BY 1");

        assertEquals(List.of(List.of("d", "n"), List.of("2026-12-02", "1"), List.of("2026-12-03", "2")), values(results));
    }

    @Test
    void comparisonAndOrderingStayByInstant() {
        ResultSet results = results("SELECT " + TOKYO + " = " + NEW_YORK + " AS zones, "
                + TOKYO + " = TIMESTAMP '2026-12-02 20:00:00.946' AS plain, " + TOKYO + " = " + UTC + " AS utc, "
                + "(SELECT count(DISTINCT ts) FROM (SELECT " + TOKYO + " AS ts UNION ALL SELECT " + NEW_YORK + ")) AS n");

        assertEquals(List.of("true", "true", "true", "1"), values(results).get(1));
    }

    /**
     * Athena keeps a zone on each value, so every row of a union shows its own. Here the zone is the column's
     * type, which DuckDB takes from the first branch: the instants are right and each is shown in that zone.
     */
    @Test
    void aColumnMixingZonesIsShownInTheFirstOne() {
        ResultSet results = results("SELECT tag, ts, to_iso8601(ts) AS iso FROM (SELECT 'w' AS tag, " + TOKYO + " AS ts "
                + "UNION ALL SELECT 'n', with_timezone(TIMESTAMP '2026-12-02 16:00:00.946', 'America/New_York')) "
                + "ORDER BY ts");

        assertEquals(List.of(List.of("tag", "ts", "iso"),
                        List.of("w", "2026-12-03 05:00:00.946 Asia/Tokyo", "2026-12-03T05:00:00.946+09:00"),
                        List.of("n", "2026-12-03 06:00:00.946 Asia/Tokyo", "2026-12-03T06:00:00.946+09:00")),
                values(results));
    }

    /**
     * Athena shows these as 2026-12-03 05:00:00 Asia/Tokyo and 2026-12-03T05:00:00+09:00, without the fraction a
     * timestamp(0) has none of.
     */
    @Test
    void atTimeZoneReadsATimestampAsAUtcInstantAndKeepsTheZone() {
        String moved = "TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo'";
        ResultSet results = results("SELECT " + moved + " AS e, to_iso8601(" + moved + ") AS iso, date(" + moved
                + ") AS d, hour(" + moved + ") AS h, CAST(" + moved + " AS varchar) AS v, CAST(" + moved
                + " AS timestamp) AS ts, " + moved + " = TIMESTAMP '2026-12-02 20:00:00' AS same, "
                + "at_timezone(TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo') AS f, "
                + "TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE '+09:00' AS o, "
                + "TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Etc/GMT-9' AS gmt");

        assertEquals(List.of(ZONED, "varchar", "date", "bigint", "varchar", "timestamp", "boolean", ZONED, ZONED, ZONED),
                types(results));
        assertEquals(List.of("2026-12-03 05:00:00.000 Asia/Tokyo", "2026-12-03T05:00:00.000+09:00", "2026-12-03", "5",
                        "2026-12-03 05:00:00.000 Asia/Tokyo", "2026-12-02 20:00:00.000", "true",
                        "2026-12-03 05:00:00.000 Asia/Tokyo", "2026-12-03 05:00:00.000 +09:00", "2026-12-03 05:00:00.000 +09:00"),
                values(results).get(1));
    }

    @Test
    void atTimeZoneChangesOnlyTheZoneOfAZonedValueAndTheLastOneWins() {
        ResultSet results = results("SELECT " + MORNING + " AT TIME ZONE 'America/New_York' AS moved, "
                + MORNING + " AT TIME ZONE 'America/New_York' = " + MORNING + " AS same, "
                + MORNING + " AT TIME ZONE 'UTC' AT TIME ZONE 'America/New_York' AS twice, "
                + "at_timezone(" + MORNING + ", 'UTC') AS utc");

        assertEquals(List.of("2026-12-02 15:07:08.946 America/New_York", "true", "2026-12-02 15:07:08.946 America/New_York",
                "2026-12-02 20:07:08.946 UTC"), values(results).get(1));
    }

    @Test
    void theZoneOfAnAtTimeZoneSurvivesACteAnAggregateAndAWindow() {
        ResultSet results = results("WITH z AS (SELECT k, ts AT TIME ZONE 'Asia/Tokyo' AS moved FROM (VALUES "
                + "(1, TIMESTAMP '2026-12-02 20:00:00'), (1, TIMESTAMP '2026-12-02 14:00:00')) AS t (k, ts)) "
                + "SELECT max(moved) AS latest, hour(min(moved)) AS h, max(max(moved)) OVER () AT TIME ZONE 'America/New_York' AS w "
                + "FROM z GROUP BY k");

        assertEquals(List.of("2026-12-03 05:00:00.000 Asia/Tokyo", "23", "2026-12-02 15:00:00.000 America/New_York"),
                values(results).get(1));
    }

    /** Athena keeps the zone across an interval; DuckDB's sum has none, so the zone's type is named after it. */
    @Test
    void anIntervalRightAfterAnAtTimeZoneKeepsTheZone() {
        String moved = "TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo'";
        ResultSet results = results("SELECT " + moved + " + INTERVAL '1' DAY AS later, date(" + moved
                + " + INTERVAL '1' DAY) AS d, hour(" + moved + " - INTERVAL '6' HOUR) AS h, "
                + "at_timezone(TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo') + INTERVAL '1' DAY - INTERVAL '30' MINUTE AS f");

        assertEquals(List.of("2026-12-04 05:00:00.000 Asia/Tokyo", "2026-12-04", "23", "2026-12-04 04:30:00.000 Asia/Tokyo"),
                values(results).get(1));
    }

    /**
     * Beside a zoned value date_diff counts whole units, as Athena does: two hours across a midnight, a month end
     * or a year end are no day, month or year, and 14:59 to 15:01 is no hour. The instants are written in UTC:
     * 14:00 and 16:00 are 23:00 and 01:00 the next day in Tokyo.
     */
    @Test
    void dateDiffOfAZonedValueCountsWholeUnits() {
        ResultSet results = results("SELECT "
                + "date_diff('day', TIMESTAMP '2026-12-02 14:00:00' AT TIME ZONE 'Asia/Tokyo', "
                + "TIMESTAMP '2026-12-02 16:00:00' AT TIME ZONE 'Asia/Tokyo') AS d, "
                + "date_diff('month', TIMESTAMP '2026-11-30 14:00:00' AT TIME ZONE 'Asia/Tokyo', "
                + "TIMESTAMP '2026-11-30 16:00:00' AT TIME ZONE 'Asia/Tokyo') AS m, "
                + "date_diff('year', TIMESTAMP '2026-12-31 14:00:00' AT TIME ZONE 'Asia/Tokyo', "
                + "TIMESTAMP '2026-12-31 16:00:00' AT TIME ZONE 'Asia/Tokyo') AS y, "
                + "date_diff('hour', TIMESTAMP '2026-12-02 14:59:00' AT TIME ZONE 'Asia/Tokyo', "
                + "TIMESTAMP '2026-12-02 15:01:00' AT TIME ZONE 'Asia/Tokyo') AS h, "
                + "date_diff('day', DATE '2026-12-01', DATE '2026-12-03') AS dates, "
                + "date_diff('hour', TIME '10:00:00', TIME '12:30:00') AS times");

        assertEquals(List.of("0", "0", "0", "0", "2", "2"), values(results).get(1));
    }

    /**
     * A value moved to UTC is zoned too, with or without another zone in the statement: two hours across UTC's
     * midnight are no day. Two plain timestamps keep DuckDB's count of the midnights between them.
     */
    @Test
    void dateDiffOfAValueInUtcCountsWholeUnits() {
        String utc = "date_diff('day', TIMESTAMP '2026-12-02 23:00:00' AT TIME ZONE 'UTC', "
                + "TIMESTAMP '2026-12-03 01:00:00' AT TIME ZONE 'UTC')";
        String plain = "date_diff('day', TIMESTAMP '2026-12-02 23:00:00', TIMESTAMP '2026-12-03 01:00:00')";

        assertEquals(List.of("0", "1"), values(results("SELECT " + utc + " AS utc, " + plain + " AS plain")).get(1));
        assertEquals(List.of("2026-12-03 08:00:00.000 Asia/Tokyo", "0", "1"), values(results("SELECT "
                + "TIMESTAMP '2026-12-02 23:00:00' AT TIME ZONE 'Asia/Tokyo' AS moved, " + utc + " AS utc, "
                + plain + " AS plain")).get(1));
    }

    /**
     * Days and longer units are counted on the clock of the first argument's zone, and on UTC's when that is a
     * plain timestamp or a date. From noon in New York on 2026-10-31 to 11:30 the next day, the day the clocks go
     * back, is 24.5 hours: no day in New York, one anywhere else.
     */
    @Test
    void dateDiffCountsDaysOnTheClockOfItsFirstArgumentsZone() {
        String start = "TIMESTAMP '2026-10-31 16:00:00'";
        String end = "TIMESTAMP '2026-11-01 16:30:00'";
        String newYork = " AT TIME ZONE 'America/New_York'";
        ResultSet results = results("SELECT "
                + "date_diff('day', " + start + newYork + ", " + end + newYork + ") AS ny_ny, "
                + "date_diff('day', " + start + newYork + ", " + end + IN_TOKYO + ") AS ny_tokyo, "
                + "date_diff('day', " + start + IN_TOKYO + ", " + end + newYork + ") AS tokyo_ny, "
                + "date_diff('day', " + start + " AT TIME ZONE 'UTC', " + end + " AT TIME ZONE 'UTC') AS utc_utc, "
                + "date_diff('day', " + start + ", " + end + newYork + ") AS plain_ny, "
                + "date_diff('day', " + start + newYork + ", " + end + ") AS ny_plain, "
                + "date_diff('day', DATE '2026-10-31', TIMESTAMP '2026-11-01 17:00:00'" + newYork + ") AS date_ny");

        assertEquals(List.of("0", "0", "1", "1", "1", "0", "1"), values(results).get(1));
    }

    /** Noon to noon over a clock change is one day of 25 or 23 hours; a month runs on the first zone's calendar. */
    @Test
    void dateDiffCountsADayOverAClockChangeAndAMonthInTheFirstZone() {
        String newYork = " AT TIME ZONE 'America/New_York'";
        String autumn = "TIMESTAMP '2026-10-31 16:00:00'" + newYork + ", TIMESTAMP '2026-11-01 17:00:00'" + newYork;
        String spring = "TIMESTAMP '2026-03-07 17:00:00'" + newYork + ", TIMESTAMP '2026-03-08 16:00:00'" + newYork;
        String monthStart = "TIMESTAMP '2026-02-28 15:30:00'";
        String monthEnd = "TIMESTAMP '2026-03-31 14:00:00'";
        ResultSet results = results("SELECT date_diff('day', " + autumn + ") AS d25, date_diff('hour', " + autumn
                + ") AS h25, date_diff('day', " + spring + ") AS d23, date_diff('hour', " + spring + ") AS h23, "
                + "date_diff('month', " + monthStart + IN_TOKYO + ", " + monthEnd + IN_TOKYO + ") AS tokyo_tokyo, "
                + "date_diff('month', " + monthStart + newYork + ", " + monthEnd + IN_TOKYO + ") AS ny_tokyo, "
                + "date_diff('month', " + monthStart + IN_TOKYO + ", " + monthEnd + newYork + ") AS tokyo_ny, "
                + "date_diff('month', " + monthStart + ", " + monthEnd + IN_TOKYO + ") AS plain_tokyo, "
                + "date_diff('month', " + monthStart + IN_TOKYO + ", " + monthEnd + ") AS tokyo_plain");

        assertEquals(List.of("1", "25", "1", "23", "0", "1", "0", "1", "0"), values(results).get(1));
    }

    /**
     * An hour that a clock change repeats is still an hour: 01:30 comes twice in New York on 2026-11-01, and the
     * two are an hour apart, which the zone's clock alone would count as none.
     */
    @Test
    void dateDiffCountsHoursAndSmallerUnitsByTheInstants() {
        String first = "TIMESTAMP '2026-11-01 05:30:00' AT TIME ZONE 'America/New_York'";
        String second = "TIMESTAMP '2026-11-01 06:30:00' AT TIME ZONE 'America/New_York'";
        ResultSet results = results("SELECT date_diff('hour', " + first + ", " + second + ") AS h, date_diff('minute', "
                + first + ", " + second + ") AS m, date_diff('second', " + first + ", " + second + ") AS s, "
                + "date_diff('millisecond', " + first + ", " + second + ") AS ms, date_diff('day', " + first + ", "
                + second + ") AS d");

        assertEquals(List.of("1", "60", "3600", "3600000", "0"), values(results).get(1));
    }

    /**
     * A month is added on the zone's calendar and a day is 24 hours, as on Athena: New York's clocks go forward
     * on 2026-03-08, so noon on the 7th plus a month is noon, and plus a day is 13:00. The sum keeps the zone.
     */
    @Test
    void anIntervalOfMonthsAfterAnAtTimeZoneIsAddedOnTheZonesCalendar() {
        String noon = "TIMESTAMP '2026-03-07 17:00:00' AT TIME ZONE 'America/New_York'";
        ResultSet results = results("SELECT " + noon + " + INTERVAL '1' MONTH AS month, " + noon
                + " + INTERVAL '1' DAY AS day, hour(" + noon + " + INTERVAL '1' MONTH) AS h, "
                + "to_iso8601(" + noon + " + INTERVAL '1' MONTH) AS iso, "
                + "TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' MONTH AS tokyo");

        assertEquals(List.of(ZONED, ZONED, "bigint", "varchar", ZONED), types(results));
        assertEquals(List.of("2026-04-07 12:00:00.000 America/New_York", "2026-03-08 13:00:00.000 America/New_York", "12",
                "2026-04-07T12:00:00.000-04:00", "2027-01-03 05:00:00.000 Asia/Tokyo"), values(results).get(1));
    }

    /** Each interval is added to the sum before it, a month or a year on the zone's calendar. */
    @Test
    void intervalsOfMonthsYearsAndDaysAfterAnAtTimeZoneAreAddedInTheOrderWritten() {
        String noon = "TIMESTAMP '2026-03-07 17:00:00' AT TIME ZONE 'America/New_York'";
        ResultSet results = results("SELECT " + noon + " + INTERVAL '1' MONTH + INTERVAL '1' DAY AS month_day, " + noon
                + " + INTERVAL '1' DAY + INTERVAL '1' MONTH AS day_month, " + noon + " - INTERVAL '1' YEAR AS year, "
                + noon + " + INTERVAL '1' YEAR + INTERVAL '2' MONTH AS year_month, "
                + "at_timezone(TIMESTAMP '2026-03-07 17:00:00', 'America/New_York') - INTERVAL '4' MONTH AS call");

        assertEquals(List.of("2026-04-08 12:00:00.000 America/New_York", "2026-04-08 13:00:00.000 America/New_York",
                "2025-03-07 12:00:00.000 America/New_York", "2027-05-07 12:00:00.000 America/New_York",
                "2025-11-07 12:00:00.000 America/New_York"), values(results).get(1));
    }

    /** The value can be a scalar subquery, a column of a grouped query or NULL. */
    @Test
    void anIntervalOfMonthsIsAddedToASubqueryAGroupedColumnAndNull() {
        ResultSet results = results("SELECT (SELECT TIMESTAMP '2026-03-07 17:00:00') AT TIME ZONE 'America/New_York'"
                + " + INTERVAL '1' MONTH AS subquery, ts AT TIME ZONE 'America/New_York' + INTERVAL '1' MONTH AS grouped, "
                + "CAST(NULL AS timestamp) AT TIME ZONE 'America/New_York' + INTERVAL '1' MONTH AS nothing, count(*) AS n "
                + "FROM (VALUES (TIMESTAMP '2026-03-07 17:00:00'), (TIMESTAMP '2026-03-07 17:00:00')) AS t (ts) GROUP BY ts");

        assertEquals(Arrays.asList("2026-04-07 12:00:00.000 America/New_York",
                "2026-04-07 12:00:00.000 America/New_York", null, "2"), values(results).get(1));
    }

    /** The zone stays with the sum whatever the interval is added to, as on Athena. */
    @Test
    void anIntervalKeepsTheZoneOfAnyValueItIsAddedTo() {
        String noon = "TIMESTAMP '2026-03-07 17:00:00' AT TIME ZONE 'America/New_York'";
        ResultSet results = results("SELECT (" + noon + ") + INTERVAL '1' MONTH, x + INTERVAL '1' DAY, hour(x + INTERVAL '1' DAY), "
                + "date_trunc('day', x) + INTERVAL '1' MONTH, max(x) OVER () - INTERVAL '1' YEAR, "
                + "with_timezone(TIMESTAMP '2026-03-07 12:00:00', 'America/New_York') + INTERVAL '1' MONTH, "
                + "(SELECT x) + INTERVAL '1' HOUR FROM (SELECT " + noon + " AS x) AS s");

        assertEquals(List.of("2026-04-07 12:00:00.000 America/New_York", "2026-03-08 13:00:00.000 America/New_York", "13",
                "2026-04-07 00:00:00.000 America/New_York", "2025-03-07 12:00:00.000 America/New_York",
                "2026-04-07 12:00:00.000 America/New_York", "2026-03-07 13:00:00.000 America/New_York"), values(results).get(1));
    }

    /** The number is a column, a literal, a window function, an aggregate or a subquery, and months are the zone's. */
    @Test
    void anIntervalTimesANumberKeepsTheZoneAsOneAloneDoes() {
        String noon = "TIMESTAMP '2026-03-07 17:00:00' AT TIME ZONE 'America/New_York'";
        for (String value : List.of(noon, "x", "(" + noon + ")")) {
            for (String one : List.of("k * %s", "%s * 2 / k", "row_number() OVER () * %s", "(SELECT 1) * %s", "(%s)")) {
                ResultSet results = results("SELECT " + value + " + " + one.formatted("INTERVAL '1' MONTH") + ", hour(" + value + " - "
                        + one.formatted("INTERVAL '1' HOUR") + ") FROM (SELECT " + noon + " AS x, " + (one.contains("/") ? 2 : 1) + " AS k) AS s");
                assertEquals(List.of("2026-04-07 12:00:00.000 America/New_York", "11"), values(results).get(1), value + " " + one);
            }
        }
        ResultSet grouped = results("SELECT max(x) + count(*) * INTERVAL '1' MONTH, hour(x + k * INTERVAL '1' HOUR) FROM (SELECT "
                + noon + " AS x, 1 AS k) AS s GROUP BY 2, x, k");
        assertEquals(List.of("2026-04-07 12:00:00.000 America/New_York", "13"), values(grouped).get(1));
    }

    /** Ten hours in every form of a number: 13:00 in Tokyo becomes 23:00. */
    @Test
    void anIntervalTimesANumberWithAnExponentOrABarePointKeepsTheZone() {
        String moved = "TIMESTAMP '2026-12-02 04:00:00' AT TIME ZONE 'Asia/Tokyo'";
        List<String> sums = new ArrayList<>();
        for (String product : List.of("INTERVAL '1' HOUR * 1e+1", "INTERVAL '1' HOUR * 1.0E+1", "1e+1 * INTERVAL '1' HOUR",
                "(INTERVAL '1' HOUR * 1E+1)", "INTERVAL '1' HOUR / 1e-1", "INTERVAL '20' HOUR * .5", ".5 * INTERVAL '20' HOUR",
                "INTERVAL '5' HOUR * 2.", "INTERVAL '5' HOUR * 2.e+0", "2.e+0 * INTERVAL '5' HOUR")) {
            sums.add("hour(" + moved + " + " + product + ")");
            sums.add("hour(x + " + product + ")");
        }
        ResultSet results = results("SELECT " + String.join(", ", sums) + " FROM (SELECT " + moved + " AS x) AS s");
        assertEquals(Collections.nCopies(sums.size(), "23"), values(results).get(1));
    }

    /** A number that is NULL gives no sum, so COALESCE takes the value after it. */
    @Test
    void anIntervalTimesNullGivesNullForAComputedZoneToo() {
        for (String product : List.of("k * INTERVAL '1' HOUR", "INTERVAL '1' MONTH * k")) {
            for (String moved : List.of("ts AT TIME ZONE z", "at_timezone(ts, z)")) {
                ResultSet results = results("SELECT hour(COALESCE(" + moved + " + " + product + ", " + TS_IN_TOKYO + ")) "
                        + "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00', 'Europe/London', CAST(NULL AS bigint)), "
                        + "(2, TIMESTAMP '2026-12-02 20:00:00', 'Europe/London', 0)) AS t (id, ts, z, k) ORDER BY id");
                assertEquals(List.of(List.of("5"), List.of("20")), values(results).subList(1, 3), moved + " + " + product);
            }
        }
    }

    @Test
    void anIntervalAddedToAPlainValueBesideAZonedOneKeepsItsType() {
        String sums = "SELECT d + INTERVAL '1' DAY, d - INTERVAL '1' MONTH, p + INTERVAL '1' MONTH, "
                + "CAST(t + INTERVAL '1' HOUR AS varchar), CAST(i + INTERVAL '1' MONTH AS varchar), "
                + "CAST(i + INTERVAL '1' HOUR AS varchar)";
        String from = " FROM (SELECT DATE '2026-12-02' AS d, TIMESTAMP '2026-12-02 20:00:00' AS p, TIME '10:00:00' AS t, "
                + "INTERVAL '2' HOUR AS i) AS s";
        ResultSet alone = results(sums + from);
        ResultSet beside = results(sums + ", p AT TIME ZONE 'Asia/Tokyo'" + from);

        assertEquals(types(alone), types(beside).subList(0, 6));
        assertEquals(values(alone).get(1), values(beside).get(1).subList(0, 6));
    }

    /** A unit that is a subquery or a column still truncates beside a zoned value. */
    @Test
    void dateTruncBesideAZonedValueTakesAComputedUnit() {
        ResultSet results = results("SELECT TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo' AS moved, "
                + "date_trunc((SELECT 'day'), ts) AS subquery, date_trunc(u, ts) AS col_unit "
                + "FROM (VALUES ('day', TIMESTAMP '2026-12-02 20:00:00')) AS t (u, ts)");

        assertEquals(List.of("2026-12-03 05:00:00.000 Asia/Tokyo", "2026-12-02 00:00:00.000", "2026-12-02 00:00:00.000"),
                values(results).get(1));
    }

    /** A zone elsewhere in the statement sends every date_diff through the bridge, a subquery argument included. */
    @Test
    void dateDiffBesideAZonedValueTakesAScalarSubquery() {
        ResultSet results = results("SELECT TIMESTAMP '2024-01-01 00:00:00' AT TIME ZONE 'Asia/Tokyo' AS moved, "
                + "date_diff('day', DATE '2024-01-01', (SELECT DATE '2024-01-03')) AS second, "
                + "date_diff('day', (SELECT DATE '2024-01-01'), DATE '2024-01-03') AS first, "
                + "date_diff('day', (SELECT DATE '2024-01-01'), (SELECT DATE '2024-01-03')) AS both");

        assertEquals(List.of("2024-01-01 09:00:00.000 Asia/Tokyo", "2", "2", "2"), values(results).get(1));
    }

    @Test
    void atTimeZoneMovesAColumnNamedZone() {
        ResultSet results = results("SELECT t.zone AT TIME ZONE 'Asia/Tokyo' AS moved, "
                + "t.zone AT TIME ZONE 'Asia/Tokyo' = t.zone AS same "
                + "FROM (VALUES (TIMESTAMP '2026-12-02 20:00:00')) AS t (zone)");

        assertEquals(List.of("2026-12-03 05:00:00.000 Asia/Tokyo", "true"), values(results).get(1));
    }

    /** The per-row zone idiom reads each row in the zone of the branch it takes, beside a value that keeps its zone. */
    @Test
    void aCaseThatMovesRowsToSeveralZonesReadsEachRowInItsOwn() {
        ResultSet results = results("SELECT hour(CASE z WHEN 'Europe/London' THEN ts AT TIME ZONE 'Europe/London' "
                + "WHEN 'Asia/Tokyo' THEN ts AT TIME ZONE 'Asia/Tokyo' END) AS h, "
                + "hour(IF(z = 'Asia/Tokyo', ts AT TIME ZONE 'Asia/Tokyo', ts AT TIME ZONE 'Europe/London')) AS c, "
                + "ts AT TIME ZONE 'Asia/Tokyo' AS moved "
                + "FROM (VALUES (TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), "
                + "(TIMESTAMP '2026-12-02 20:00:00', 'Europe/London')) AS t (ts, z) ORDER BY 1");

        assertEquals(List.of(List.of("5", "5", "2026-12-03 05:00:00.000 Asia/Tokyo"),
                List.of("20", "20", "2026-12-03 05:00:00.000 Asia/Tokyo")), values(results).subList(1, 3));
    }

    /** An offset, a condition and a zone a value passed through, in an expression that mixes zones. */
    @Test
    void anExpressionThatMixesZonesTakesOffsetsConditionsAndNestedMoves() {
        ResultSet results = results("SELECT hour(CASE z WHEN 'Asia/Tokyo' THEN ts AT TIME ZONE '+0900' "
                + "ELSE ts AT TIME ZONE 'UTC' END) AS h, "
                + "CASE WHEN ts AT TIME ZONE 'Asia/Tokyo' = ts AT TIME ZONE 'UTC' THEN 1 ELSE 0 END AS same, "
                + "COALESCE(at_timezone(at_timezone(ts, 'UTC'), 'Asia/Tokyo'), NULL) AS kept, "
                + "hour(CASE WHEN z = 'Asia/Tokyo' THEN at_timezone(ts AT TIME ZONE 'UTC', 'Asia/Tokyo') "
                + "ELSE ts AT TIME ZONE 'Europe/London' END) AS nested "
                + "FROM (VALUES (TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), "
                + "(TIMESTAMP '2026-12-02 20:00:00', 'Europe/London')) AS t (ts, z) ORDER BY 1");

        assertEquals(List.of(List.of("5", "1", "2026-12-03 05:00:00.000 Asia/Tokyo", "5"),
                List.of("20", "1", "2026-12-03 05:00:00.000 Asia/Tokyo", "20")), values(results).subList(1, 3));
    }

    /** Wrapping the value a CASE takes, or the one it does not, changes no field of it. */
    @Test
    void aNestedBranchOfACaseThatMixesZonesIsReadInItsOwnZone() {
        String london = "ts AT TIME ZONE 'Europe/London'";
        for (String wrapped : List.of("%s", "COALESCE(%s, NULL)", "IF(k < 3, %s, NULL)", "(COALESCE(NULL, (%s)))",
                "date_trunc('hour', %s)", "NULLIF(%s, TIMESTAMP '2020-01-01 00:00:00')", "max(%s) OVER ()")) {
            ResultSet results = results("SELECT hour(CASE WHEN k = 1 THEN " + wrapped.formatted(TS_IN_TOKYO) + " ELSE " + london
                    + " END) AS a, hour(CASE WHEN k = 1 THEN " + TS_IN_TOKYO + " ELSE " + wrapped.formatted(london)
                    + " END) AS b FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00'), "
                    + "(2, TIMESTAMP '2026-12-02 20:00:00')) AS t (k, ts) ORDER BY k");

            assertEquals(List.of(List.of("5", "5"), List.of("20", "20")), values(results).subList(1, 3), wrapped);
        }
    }

    /** The later instant has the earlier wall time, so comparing wall times would take the other value. */
    @Test
    void greatestAndLeastOverSeveralZonesCompareTheInstants() {
        String london = "(ts + INTERVAL '1' HOUR) AT TIME ZONE 'Europe/London'";
        ResultSet results = results("SELECT hour(GREATEST(" + TS_IN_TOKYO + ", " + london + ")), "
                + "hour(GREATEST(" + london + ", " + TS_IN_TOKYO + ")), "
                + "hour(LEAST(" + TS_IN_TOKYO + ", " + london + ")), "
                + "hour(LEAST(" + london + ", " + TS_IN_TOKYO + ")), "
                + "hour(GREATEST(CASE WHEN k = 1 THEN " + TS_IN_TOKYO + " ELSE " + london + " END, " + london + ")), "
                + "hour(CASE WHEN k = 1 THEN GREATEST(" + TS_IN_TOKYO + ", " + london + ") ELSE " + TS_IN_TOKYO + " END), "
                + "hour(GREATEST((SELECT TIMESTAMP '2026-12-02 22:00:00'), " + TS_IN_TOKYO + ", " + london + ")) "
                + "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00')) AS t (k, ts)");

        assertEquals(List.of("21", "21", "5", "5", "21", "21", "22"), values(results).get(1));
    }

    /** Passing the Tokyo value of a mixed CASE through another function does not change which instant wins. */
    @Test
    void greatestAndLeastCompareTheInstantOfAWrappedMixedCase() {
        String london = "(ts + INTERVAL '1' HOUR) AT TIME ZONE 'Europe/London'";
        String mixed = "CASE WHEN k = 1 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE " + london + " END";
        for (String wrapped : List.of("%s", "COALESCE(%s, NULL)", "date_trunc('hour', %s)",
                "NULLIF(%s, TIMESTAMP '2000-01-01 00:00:00')", "max(%s) OVER ()",
                "date_trunc('hour', NULLIF((%s), TIMESTAMP '2000-01-01 00:00:00'))")) {
            String value = wrapped.formatted(mixed);
            ResultSet results = results("SELECT hour(GREATEST(" + value + ", " + london + ")), "
                    + "hour(GREATEST(" + london + ", " + value + ")), "
                    + "hour(LEAST(" + value + ", " + london + ")), "
                    + "hour(LEAST(" + london + ", " + value + ")) "
                    + "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00')) AS t (k, ts)");

            assertEquals(List.of("21", "21", "5", "5"), values(results).get(1), wrapped);
        }
    }

    @Test
    void maxMinAndNullifOfAMixedCaseCompareTheInstants() {
        String mixed = "CASE WHEN k = 1 THEN ts AT TIME ZONE 'Asia/Tokyo' "
                + "ELSE (ts + INTERVAL '1' HOUR) AT TIME ZONE 'Europe/London' END";
        ResultSet results = results("SELECT hour(max(" + mixed + ")), hour(min(" + mixed + ")), "
                + "hour(max(" + mixed + ") FILTER (WHERE k = 1)), "
                + "count(NULLIF(" + mixed + ", TIMESTAMP '2026-12-02 20:00:00')), "
                + "count(NULLIF(" + mixed + ", (SELECT TIMESTAMP '2026-12-02 21:00:00'))), "
                + "count(NULLIF(" + mixed + ", NULL)) "
                + "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00'), (2, TIMESTAMP '2026-12-02 20:00:00')) AS t (k, ts)");

        assertEquals(List.of("21", "5", "5", "1", "1", "2"), values(results).get(1));
    }

    @Test
    void aMixedCaseIsComparedByItsInstant() {
        String london = "(ts + INTERVAL '1' HOUR) AT TIME ZONE 'Europe/London'";
        String mixed = "CASE WHEN k = 1 THEN " + TS_IN_TOKYO + " ELSE " + london + " END";
        String from = " FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00')) AS t (k, ts)";
        for (String same : List.of("%2$s = %1$s", "%1$s = %2$s", "(%1$s) = ts", "%1$s < %3$s", "%3$s > (%1$s)",
                "%1$s IN (%2$s)", "%2$s IN (%3$s, %1$s)", "%1$s BETWEEN %2$s AND %3$s", "%2$s BETWEEN %1$s AND %1$s",
                "%1$s IS NOT DISTINCT FROM %2$s", "%2$s IS NOT DISTINCT FROM %1$s",
                "CASE %1$s WHEN %2$s THEN true ELSE false END", "CASE %2$s WHEN %1$s THEN true ELSE false END",
                "%1$s + INTERVAL '1' HOUR = %3$s", "NULLIF(%1$s, %2$s) IS NULL", "NULLIF(%2$s, %1$s) IS NULL",
                "NULLIF(ts, %1$s) IS NULL", "date_diff('minute', %1$s, %3$s) = 60",
                "date_diff('minute', %2$s, %1$s) = 0")) {
            assertEquals(List.of("true"), values(results("SELECT " + same.formatted(mixed, TS_IN_TOKYO, london) + from)).get(1), same);
        }
        for (String different : List.of("%1$s <> %2$s", "%1$s NOT IN (%2$s)", "NULLIF(%3$s, %1$s) IS NULL")) {
            assertEquals(List.of("false"),
                    values(results("SELECT " + different.formatted(mixed, TS_IN_TOKYO, london) + from)).get(1), different);
        }
    }

    @Test
    void aMixedCaseAQueryGroupsByCanBeComparedAndMovedInIt() {
        String mixed = "CASE WHEN k = 1 THEN " + TS_IN_TOKYO + " ELSE (ts + INTERVAL '1' HOUR) AT TIME ZONE 'Europe/London' END";
        ResultSet results = results("SELECT hour(" + mixed + "), hour(" + mixed + " AT TIME ZONE 'UTC'), "
                + "hour(GREATEST(" + mixed + ", max(" + TS_IN_TOKYO + "))), "
                + "hour(date_trunc('day', " + mixed + ") AT TIME ZONE 'UTC'), count(*) "
                + "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00'), (2, TIMESTAMP '2026-12-02 20:00:00')) AS t (k, ts) "
                + "GROUP BY " + mixed + " HAVING " + mixed + " >= max(" + TS_IN_TOKYO + ") ORDER BY " + mixed + " DESC");

        assertEquals(List.of(List.of("5", "20", "5", "15", "1"), List.of("21", "21", "21", "0", "1")),
                values(results).subList(1, 3));
    }

    /** The day starts on the zone's clock, at 15:00 UTC in Tokyo. */
    @Test
    void dateTruncOfAMixedCaseThatIsMovedAgainKeepsItsInstant() {
        String mixed = "CASE WHEN k = 1 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE 'Europe/London' END";
        ResultSet results = results("SELECT hour(date_trunc('day', " + mixed + ")), "
                + "hour(date_trunc('day', " + mixed + ") AT TIME ZONE 'UTC') "
                + "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00'), (2, TIMESTAMP '2026-12-02 20:00:00')) AS t (k, ts) "
                + "GROUP BY k, ts ORDER BY k");

        assertEquals(List.of(List.of("0", "15"), List.of("0", "0")), values(results).subList(1, 3));
    }

    @Test
    void greatestAndLeastOverSeveralZonesTakeTheFirstOfEqualInstantsAndNullForANull() {
        String london = "ts AT TIME ZONE 'Europe/London'";
        ResultSet results = results("SELECT hour(GREATEST(" + TS_IN_TOKYO + ", " + london + ")), "
                + "hour(GREATEST(" + london + ", " + TS_IN_TOKYO + ")), "
                + "hour(LEAST(" + TS_IN_TOKYO + ", " + london + ")), "
                + "hour(LEAST(" + london + ", " + TS_IN_TOKYO + ")), "
                + "GREATEST(" + TS_IN_TOKYO + ", " + london + ", NULL) IS NULL, "
                + "LEAST(NULL, " + TS_IN_TOKYO + ", " + london + ") IS NULL "
                + "FROM (VALUES (TIMESTAMP '2026-12-02 20:00:00')) AS t (ts)");

        assertEquals(List.of("5", "20", "5", "20", "true", "true"), values(results).get(1));
    }

    @Test
    void aMixedCaseThatIsMovedAgainKeepsItsInstant() {
        String mixed = "CASE WHEN k = 1 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE 'Europe/London' END";
        ResultSet results = results("SELECT " + mixed + " AT TIME ZONE 'UTC' = ts, "
                + "(" + mixed + ") AT TIME ZONE 'Asia/Tokyo', "
                + "hour(at_timezone(" + mixed + ", 'America/New_York')), "
                + "hour(" + mixed + " AT TIME ZONE z), "
                + "hour(CASE WHEN k < 3 THEN (" + mixed + ") AT TIME ZONE 'Asia/Tokyo' "
                + "ELSE ts AT TIME ZONE 'Europe/London' END) "
                + "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00', 'America/New_York'), "
                + "(2, TIMESTAMP '2026-12-02 20:00:00', 'America/New_York')) AS t (k, ts, z) ORDER BY k");

        List<String> moved = List.of("true", "2026-12-03 05:00:00.000 Asia/Tokyo", "15", "15", "5");
        assertEquals(List.of(moved, moved), values(results).subList(1, 3));
    }

    @Test
    void aMixedCaseCanBeGroupedAndOrderedBy() {
        String hour = "hour(CASE WHEN k = 1 THEN ts AT TIME ZONE 'Asia/Tokyo' "
                + "ELSE COALESCE(ts AT TIME ZONE 'Europe/London', NULL) END)";
        ResultSet results = results("SELECT " + hour + ", count(*) FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00'), "
                + "(2, TIMESTAMP '2026-12-02 20:00:00'), (2, TIMESTAMP '2026-12-02 20:30:00')) AS t (k, ts) "
                + "GROUP BY " + hour + " ORDER BY " + hour);

        assertEquals(List.of(List.of("5", "1"), List.of("20", "2")), values(results).subList(1, 3));

        String moved = "CASE WHEN k = 1 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE 'Europe/London' END "
                + "AT TIME ZONE 'Asia/Tokyo'";
        ResultSet again = results("SELECT " + moved + ", count(*) FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00'), "
                + "(2, TIMESTAMP '2026-12-02 20:00:00')) AS t (k, ts) GROUP BY " + moved);

        assertEquals(List.of("2026-12-03 05:00:00.000 Asia/Tokyo", "2"), values(again).get(1));
    }

    @Test
    void aWindowFunctionOverAMovedValueIsReadInItsZone() {
        String last = "max(ts AT TIME ZONE 'Asia/Tokyo') OVER ()";
        ResultSet results = results("SELECT hour(" + last + "), date(" + last + "), CAST(" + last + " AS varchar) "
                + "FROM (VALUES (TIMESTAMP '2026-12-02 20:00:00')) AS t (ts)");

        assertEquals(List.of("5", "2026-12-03", "2026-12-03 05:00:00.000 Asia/Tokyo"), values(results).get(1));
    }

    /** The per-row zone idiom: with more zones than floci-duck has casts between, each row is still read in its own. */
    @Test
    void aCaseOverMoreZonesThanHaveCastsStillRuns() {
        List<String> zones = ZoneId.getAvailableZoneIds().stream().filter(zone -> zone.startsWith("Europe/")).sorted()
                .limit(32).toList();
        String branches = zones.stream().map(zone -> "WHEN '" + zone + "' THEN ts AT TIME ZONE '" + zone + "' ")
                .collect(Collectors.joining());
        ResultSet results = results("SELECT hour(CASE z " + branches + "WHEN 'Asia/Tokyo' THEN ts AT TIME ZONE 'Asia/Tokyo' "
                + "END) AS h FROM (VALUES (TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), "
                + "(TIMESTAMP '2026-12-02 20:00:00', 'Europe/London')) AS t (ts, z) ORDER BY 1");

        assertEquals(List.of(List.of("5"), List.of("20")), values(results).subList(1, 3));
    }

    private static final String PER_ROW_ZONE = "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), "
            + "(2, TIMESTAMP '2026-12-02 20:00:00', 'Europe/London')) AS t (k, ts, z) ";

    @Test
    void aZoneFromAColumnIsComparedByItsInstantWithALiteralOne() {
        for (String column : List.of("ts AT TIME ZONE z", "at_timezone(ts, z)", "(ts AT TIME ZONE 'UTC') AT TIME ZONE z",
                "ts AT TIME ZONE 'UTC' AT TIME ZONE z")) {
            for (String same : List.of("%1$s = %2$s", "%2$s = %1$s", "(%1$s) IN (%2$s)", "NULLIF(%1$s, %2$s) IS NULL",
                    "NULLIF(%2$s, %1$s) IS NULL", "date_diff('second', %2$s, %1$s) = 0",
                    "%1$s - %2$s = INTERVAL '0' SECOND", "%2$s - (%1$s) = INTERVAL '0' SECOND",
                    "%1$s = ts AND %2$s = ts", "date_trunc('hour', %1$s) = %2$s")) {
                ResultSet results = results("SELECT " + same.formatted(column, TS_IN_TOKYO) + " " + PER_ROW_ZONE);

                assertEquals(List.of(List.of("true"), List.of("true")), values(results).subList(1, 3), column + " in " + same);
            }
        }
    }

    @Test
    void aZoneFromAColumnMixedWithALiteralOneIsReadPerRow() {
        for (String mixed : List.of("CASE WHEN k = 1 THEN " + TS_IN_TOKYO + " ELSE ts AT TIME ZONE z END",
                "COALESCE(ts AT TIME ZONE z, " + TS_IN_TOKYO + ")", "IF(k = 1, " + TS_IN_TOKYO + ", at_timezone(ts, z))",
                "CASE WHEN k = 1 THEN ts AT TIME ZONE 'UTC' AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE 'Europe/London' END")) {
            ResultSet results = results("SELECT hour(" + mixed + "), to_iso8601(" + mixed + "), " + mixed + " = ts, "
                    + "hour(" + mixed + " AT TIME ZONE 'Asia/Tokyo') " + PER_ROW_ZONE + "ORDER BY k");

            assertEquals(List.of(List.of("5", "2026-12-03T05:00:00.000+09:00", "true", "5"),
                    List.of("20", "2026-12-02T20:00:00.000Z", "true", "5")), values(results).subList(1, 3), mixed);
        }
    }

    @Test
    void aRowPickedFromAMixedValueKeepsItsInstantAndItsZone() {
        String rows = "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), "
                + "(2, TIMESTAMP '2026-12-02 21:00:00', 'Europe/London')) AS t (k, ts, z) ";
        for (String value : List.of("CASE WHEN k = 1 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE 'Europe/London' END",
                "ts AT TIME ZONE z")) {
            for (String call : List.of("any_value(%s) FILTER (WHERE k = 1)", "arbitrary(%s) FILTER (WHERE k = 1)",
                    "max_by(%s, -k)", "min_by(%s, k)")) {
                String picked = call.formatted(value);
                ResultSet results = results("SELECT hour(" + picked + "), NULLIF(" + picked
                        + ", min(ts AT TIME ZONE 'Asia/Tokyo')) IS NULL, NULLIF(" + picked
                        + ", max(ts AT TIME ZONE 'Asia/Tokyo')) IS NULL " + rows);

                assertEquals(List.of("5", "true", "false"), values(results).get(1), picked);
            }
            for (String call : List.of("first_value(%s) OVER w", "last_value(%s) OVER w", "nth_value(%s, 1) OVER w",
                    "lag(%s, k - 1) OVER w", "lead(%s, 1 - k) OVER w")) {
                String picked = call.formatted(value);
                boolean last = call.startsWith("last");
                ResultSet results = results("SELECT hour(" + picked + "), NULLIF(" + picked
                        + ", TIMESTAMP '2026-12-02 20:00:00') IS NULL, "
                        + "ts AT TIME ZONE 'Asia/Tokyo' = " + picked + " " + rows + "WINDOW w AS (ORDER BY k) ORDER BY k");

                assertEquals(List.of(List.of("5", "true", "true"),
                        last ? List.of("21", "false", "true") : List.of("5", "true", "false")),
                        values(results).subList(1, 3), picked);
            }
            String lag = "lag(" + value + ", 1, TIMESTAMP '2026-12-02 19:00:00') OVER (ORDER BY k)";
            String lead = "lead(" + value + ") OVER (ORDER BY k)";
            ResultSet results = results("SELECT hour(" + lag + "), " + lag + " < ts AT TIME ZONE 'Asia/Tokyo', hour("
                    + lead + "), " + lead + " IS NULL " + rows + "ORDER BY k");

            assertEquals(Arrays.asList(Arrays.asList("19", "true", "21", "false"), Arrays.asList("5", "true", null, "true")),
                    values(results).subList(1, 3), value);
        }
    }

    @Test
    void aCastOfAMixedValueToItsOwnTypeKeepsItsInstantAndItsZone() {
        for (String value : List.of("CASE WHEN k = 1 THEN " + TS_IN_TOKYO + " ELSE ts AT TIME ZONE 'Europe/London' END",
                "ts AT TIME ZONE z", "CASE WHEN k = 1 THEN CAST(" + TS_IN_TOKYO + " AS timestamp with time zone) "
                        + "ELSE ts AT TIME ZONE 'Europe/London' END")) {
            for (String cast : List.of("CAST(%s AS timestamp with time zone)", "TRY_CAST((%s) AS timestamp(3) with time zone)",
                    "first_value(CAST(%s AS timestamp with time zone)) OVER (PARTITION BY k)")) {
                String same = cast.formatted(value);
                ResultSet results = results("SELECT hour(" + same + "), NULLIF(" + TS_IN_TOKYO + ", " + same + ") IS NULL, NULLIF("
                        + same + ", " + TS_IN_TOKYO + ") IS NULL, " + same + " = ts + INTERVAL '1' HOUR "
                        + PER_ROW_ZONE + "ORDER BY k");

                assertEquals(List.of(List.of("5", "true", "true", "false"), List.of("20", "true", "true", "false")),
                        values(results).subList(1, 3), same);
            }
        }
        ResultSet nothing = results("SELECT CAST(ts AT TIME ZONE CAST(NULL AS varchar) AS timestamp with time zone) IS NULL, "
                + TS_IN_TOKYO + " = ts " + PER_ROW_ZONE);
        assertEquals(List.of("true", "true"), values(nothing).get(1));
    }

    @Test
    void aTextThatIsNoTimestampIsNullInAMixedCoalesce() {
        ResultSet results = results("SELECT hour(COALESCE(TRY_CAST(raw AS timestamp with time zone), ts AT TIME ZONE z)), "
                + "hour(ts AT TIME ZONE 'Asia/Tokyo') FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo', 'none'), "
                + "(2, TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo', '2026-12-02 21:00:00+00')) AS t (k, ts, z, raw) ORDER BY k");

        assertEquals(List.of(List.of("5", "5"), List.of("21", "5")), values(results).subList(1, 3));
    }

    @Test
    void aQueryGroupedByThePositionOfAMixedValueCanCompareIt() {
        for (String mixed : List.of("COALESCE(" + TS_IN_TOKYO + ", ts AT TIME ZONE 'UTC')", "ts AT TIME ZONE z")) {
            ResultSet results = results("SELECT " + mixed + " AS m, count(*) " + PER_ROW_ZONE + "WHERE k = 1 GROUP BY 1 HAVING "
                    + mixed + " = TIMESTAMP '2026-12-02 20:00:00' AND " + mixed + " = max(" + TS_IN_TOKYO + ")");

            assertEquals(List.of("2026-12-03 05:00:00.000 UTC", "1"), values(results).get(1), mixed);
        }
    }

    @Test
    void aQueryGroupedByThePositionOfWhatAMixedValueIsReadByCountsThat() {
        for (String mixed : List.of("COALESCE(" + TS_IN_TOKYO + ", ts AT TIME ZONE 'UTC')", "ts AT TIME ZONE z")) {
            for (String read : List.of(" IS NULL", " = NULL", " = ts", " - ts")) {
                ResultSet results = results("SELECT " + mixed + read + ", count(*), max(" + TS_IN_TOKYO + ") FROM (VALUES "
                        + "(TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), (TIMESTAMP '2026-12-03 20:00:00', 'Asia/Tokyo')) "
                        + "AS t (ts, z) GROUP BY 1");

                assertEquals(2, values(results).size(), mixed + read);
                assertEquals("2", values(results).get(1).get(1), mixed + read);
            }
        }
    }

    @Test
    void aZoneFromAColumnAQueryGroupsByCanBeComparedInIt() {
        String column = "ts AT TIME ZONE z";
        ResultSet results = results("SELECT hour(" + column + "), to_iso8601(" + column + "), count(*) " + PER_ROW_ZONE
                + "GROUP BY " + column + " HAVING " + column + " = max(ts AT TIME ZONE 'Asia/Tokyo') ORDER BY 1");

        assertEquals(List.of(List.of("5", "2026-12-03T05:00:00.000+09:00", "1"),
                List.of("20", "2026-12-02T20:00:00.000Z", "1")), values(results).subList(1, 3));
    }

    /** As with a literal zone, a month is added on the zone's calendar and a day is 24 hours. */
    @Test
    void anIntervalAfterAZoneFromAColumnIsAddedInThatZone() {
        ResultSet results = results("SELECT hour(ts AT TIME ZONE z + INTERVAL '1' MONTH), "
                + "hour(ts AT TIME ZONE z + INTERVAL '1' DAY), "
                + "hour(CASE WHEN k = 2 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE z + INTERVAL '1' MONTH END) "
                + "FROM (VALUES (1, TIMESTAMP '2026-03-07 17:00:00', 'America/New_York')) AS t (k, ts, z)");

        assertEquals(List.of("12", "13", "12"), values(results).get(1));
    }

    @Test
    void aNullOrAnUnknownZoneFromAColumnAnswersAsItDoesAlone() {
        ResultSet results = results("SELECT ts AT TIME ZONE CAST(NULL AS varchar) IS NULL, "
                + "CAST(NULL AS timestamp) AT TIME ZONE z IS NULL, "
                + "COALESCE(ts AT TIME ZONE CAST(NULL AS varchar), ts AT TIME ZONE 'Asia/Tokyo') = ts " + PER_ROW_ZONE);
        assertEquals(List.of("true", "true", "true"), values(results).get(1));

        QueryExecution execution = athena.execute("SELECT ts AT TIME ZONE concat('No/', z) = ts AT TIME ZONE 'Asia/Tokyo' "
                + PER_ROW_ZONE, null);
        assertEquals(QueryExecutionState.FAILED, execution.getStatus().getState());
        assertTrue(execution.getStatus().getStateChangeReason().contains("Unknown TimeZone"),
                execution.getStatus().getStateChangeReason());
    }

    @Test
    void atTimeZoneRefusesADate() {
        QueryExecution execution = athena.execute("SELECT DATE '2026-12-02' AT TIME ZONE 'Asia/Tokyo'", null);

        assertEquals(QueryExecutionState.FAILED, execution.getStatus().getState());
        assertTrue(execution.getStatus().getStateChangeReason().contains("TYPE_MISMATCH: Type of value must be a time or "
                + "timestamp with or without time zone (actual date)"), execution.getStatus().getStateChangeReason());
    }

    @Test
    void aZoneThatIsComputedIsShownInUtc() {
        ResultSet results = results("SELECT with_timezone(TIMESTAMP '2026-12-03 05:00:00.946', zone) AS ts "
                + "FROM (VALUES ('Asia/Tokyo')) AS t (zone)");

        assertEquals(List.of("2026-12-02 20:00:00.946 UTC"), values(results).get(1));
    }

    private ResultSet results(String sql) {
        QueryExecution execution = athena.execute(sql, null);
        assertEquals(QueryExecutionState.SUCCEEDED, execution.getStatus().getState(),
                execution.getStatus().getStateChangeReason());
        return athena.results(execution);
    }

    private static List<String> types(ResultSet results) {
        return results.getMetadata().getColumnInfo().stream().map(ResultSet.ColumnInfo::getType).toList();
    }
}
