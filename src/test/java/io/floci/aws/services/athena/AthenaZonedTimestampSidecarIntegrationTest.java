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

import java.util.List;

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
    private static final String UTC = "with_timezone(TIMESTAMP '2026-12-02 20:00:00.946', 'UTC')";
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
                + "CAST(array_agg(" + OFFSET + ") AS ARRAY(date)) AS grouped");

        assertEquals(List.of("[[2026-12-03, NULL], NULL]", "[2026-12-02]", "[2026-12-02]", "[2026-12-03]"),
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
