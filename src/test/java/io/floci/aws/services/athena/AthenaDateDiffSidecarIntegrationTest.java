package io.floci.aws.services.athena;

import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.athena.TrinoSidecarQueries.row;
import static io.floci.aws.services.athena.TrinoSidecarQueries.types;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code date_diff} answered by the real floci-duck sidecar through {@link TrinoSqlCompatibility}, with the
 * values Athena engine version 3 gives: the whole units between two values, not the unit boundaries.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaDateDiffSidecarIntegrationTest {

    @Inject
    FlociDuckClient duck;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @Test
    void aBoundaryCrossedInLessThanAUnitCountsAsNone() {
        Map<String, Object> row = row(duck, "SELECT "
                + diff("hour", "2026-12-02 14:59:00", "2026-12-02 15:01:00") + " AS hours, "
                + diff("minute", "2026-12-02 14:59:59", "2026-12-02 15:00:01") + " AS minutes, "
                + diff("second", "2026-12-02 14:59:59.900", "2026-12-02 15:00:00.100") + " AS seconds, "
                + diff("millisecond", "2026-12-02 14:59:59.900", "2026-12-02 15:00:00.100") + " AS millis, "
                + diff("day", "2026-12-02 23:00:00", "2026-12-03 01:00:00") + " AS days, "
                + diff("week", "2026-12-06 23:00:00", "2026-12-07 01:00:00") + " AS weeks, "
                + diff("month", "2026-11-30 23:00:00", "2026-12-01 01:00:00") + " AS months, "
                + diff("quarter", "2026-09-30 23:00:00", "2026-10-01 01:00:00") + " AS quarters, "
                + diff("year", "2026-12-31 23:00:00", "2027-01-01 01:00:00") + " AS years");

        for (String unit : List.of("hours", "minutes", "seconds", "days", "weeks", "months", "quarters", "years")) {
            assertEquals(0L, number(row, unit), unit);
        }
        assertEquals(200L, number(row, "millis"));
    }

    @Test
    void aUnitCountsOnceItHasWhollyPassedInEitherDirection() {
        Map<String, Object> row = row(duck, "SELECT "
                + diff("day", "2026-12-02 10:00:00", "2026-12-03 10:00:00") + " AS day, "
                + diff("day", "2026-12-02 10:00:00", "2026-12-03 09:59:59") + " AS short_day, "
                + diff("day", "2026-12-03 10:00:00", "2026-12-02 10:00:00") + " AS day_back, "
                + diff("day", "2026-12-03 01:00:00", "2026-12-02 23:00:00") + " AS short_day_back, "
                + diff("week", "2026-12-01 10:00:00", "2026-12-08 10:00:00") + " AS week, "
                + diff("week", "2026-12-01 10:00:00", "2026-12-08 09:00:00") + " AS short_week, "
                + diff("quarter", "2026-01-15 00:00:00", "2026-07-14 00:00:00") + " AS quarter, "
                + diff("year", "2026-03-01 00:00:00", "2028-02-29 00:00:00") + " AS year");

        assertEquals(1L, number(row, "day"));
        assertEquals(0L, number(row, "short_day"));
        assertEquals(-1L, number(row, "day_back"));
        assertEquals(0L, number(row, "short_day_back"));
        assertEquals(1L, number(row, "week"));
        assertEquals(0L, number(row, "short_week"));
        assertEquals(1L, number(row, "quarter"));
        assertEquals(1L, number(row, "year"));
    }

    /** A month or a year from a day the target month lacks is whole on that month's last day. */
    @Test
    void aMonthEndAndALeapDayCountToTheLastDayOfAShorterMonth() {
        Map<String, Object> row = row(duck, "SELECT "
                + diff("month", "2026-01-31 00:00:00", "2026-02-28 00:00:00") + " AS to_feb_28, "
                + diff("month", "2026-01-31 00:00:00", "2026-02-27 00:00:00") + " AS to_feb_27, "
                + diff("month", "2026-01-31 00:00:00", "2026-03-30 00:00:00") + " AS to_mar_30, "
                + diff("month", "2026-01-31 00:00:00", "2026-03-31 00:00:00") + " AS to_mar_31, "
                + diff("month", "2026-02-28 00:00:00", "2026-01-31 00:00:00") + " AS feb_28_back, "
                + diff("month", "2026-03-31 00:00:00", "2026-02-28 00:00:00") + " AS mar_31_back, "
                + diff("month", "2026-01-31 12:00:00", "2026-02-28 11:00:00") + " AS an_hour_short, "
                + diff("year", "2024-02-29 00:00:00", "2025-02-28 00:00:00") + " AS leap_one, "
                + diff("year", "2024-02-29 00:00:00", "2028-02-28 00:00:00") + " AS leap_three");

        assertEquals(1L, number(row, "to_feb_28"));
        assertEquals(0L, number(row, "to_feb_27"));
        assertEquals(1L, number(row, "to_mar_30"));
        assertEquals(2L, number(row, "to_mar_31"));
        assertEquals(-1L, number(row, "feb_28_back"));
        assertEquals(-1L, number(row, "mar_31_back"));
        assertEquals(0L, number(row, "an_hour_short"));
        assertEquals(1L, number(row, "leap_one"));
        assertEquals(3L, number(row, "leap_three"));
    }

    @Test
    void datesTimesAndADateBesideATimestampCountTheSameWay() {
        Map<String, Object> row = row(duck, "SELECT "
                + "date_diff('day', DATE '2026-12-02', DATE '2026-12-03') AS day, "
                + "date_diff('week', DATE '2026-12-01', DATE '2026-12-07') AS six_days, "
                + "date_diff('week', DATE '2026-12-01', DATE '2026-12-08') AS seven_days, "
                + "date_diff('month', DATE '2026-11-30', DATE '2026-12-01') AS month, "
                + "date_diff('month', DATE '2026-01-31', DATE '2026-02-28') AS month_end, "
                + "date_diff('quarter', DATE '2026-09-30', DATE '2026-10-01') AS quarter, "
                + "date_diff('year', DATE '2026-12-31', DATE '2027-01-01') AS year, "
                + "date_diff('hour', DATE '2026-12-02', TIMESTAMP '2026-12-02 23:30:00') AS date_first, "
                + "date_diff('day', TIMESTAMP '2026-12-02 23:00:00', DATE '2026-12-03') AS date_second, "
                + "date_diff('hour', TIME '14:59:00', TIME '15:01:00') AS time_hours, "
                + "date_diff('minute', TIME '14:59:00', TIME '15:01:00') AS time_minutes");

        assertEquals(1L, number(row, "day"));
        assertEquals(0L, number(row, "six_days"));
        assertEquals(1L, number(row, "seven_days"));
        assertEquals(0L, number(row, "month"));
        assertEquals(1L, number(row, "month_end"));
        assertEquals(0L, number(row, "quarter"));
        assertEquals(0L, number(row, "year"));
        assertEquals(23L, number(row, "date_first"));
        assertEquals(0L, number(row, "date_second"));
        assertEquals(0L, number(row, "time_hours"));
        assertEquals(2L, number(row, "time_minutes"));
    }

    /** Athena counts a timestamp(6) from its milliseconds: 0.9995 seconds across two of them is a second. */
    @Test
    void aTimestampIsCutToMillisecondsBeforeItIsCounted() {
        Map<String, Object> row = row(duck, "SELECT "
                + diff("millisecond", "2026-12-02 10:00:00.000900", "2026-12-02 10:00:00.001100") + " AS next_milli, "
                + diff("millisecond", "2026-12-02 10:00:00.000100", "2026-12-02 10:00:00.000900") + " AS same_milli, "
                + diff("second", "2026-12-02 14:59:59.999500", "2026-12-02 15:00:00.999000") + " AS second, "
                + diff("day", "2026-12-02 00:00:00.000600", "2026-12-03 00:00:00.000400") + " AS day");

        assertEquals(1L, number(row, "next_milli"));
        assertEquals(0L, number(row, "same_milli"));
        assertEquals(1L, number(row, "second"));
        assertEquals(1L, number(row, "day"));
    }

    /** Athena cuts a value with a zone the same way, in UTC and beside a plain timestamp too. */
    @Test
    void aTimestampWithAZoneIsCutToMillisecondsBeforeItIsCounted() {
        String tokyo = " AT TIME ZONE 'Asia/Tokyo'";
        String utc = " AT TIME ZONE 'UTC'";
        String from = "TIMESTAMP '2026-12-02 10:00:00.000900'";
        String to = "TIMESTAMP '2026-12-02 10:00:00.001100'";
        Map<String, Object> row = row(duck, "SELECT "
                + "date_diff('millisecond', " + from + tokyo + ", " + to + tokyo + ") AS next_milli, "
                + "date_diff('millisecond', TIMESTAMP '2026-12-02 10:00:00.000100'" + tokyo + ", " + from + tokyo
                + ") AS same_milli, "
                + "date_diff('second', TIMESTAMP '2026-12-02 14:59:59.999500'" + tokyo
                + ", TIMESTAMP '2026-12-02 15:00:00.999000'" + tokyo + ") AS second, "
                + "date_diff('day', TIMESTAMP '2026-12-02 00:00:00.000600'" + tokyo
                + ", TIMESTAMP '2026-12-03 00:00:00.000400'" + tokyo + ") AS day, "
                + "date_diff('millisecond', " + from + ", " + to + tokyo + ") AS plain_first");

        assertEquals(1L, number(row, "next_milli"));
        assertEquals(0L, number(row, "same_milli"));
        assertEquals(1L, number(row, "second"));
        assertEquals(1L, number(row, "day"));
        assertEquals(1L, number(row, "plain_first"));
        assertEquals(1L, number(row(duck, "SELECT date_diff('millisecond', " + from + utc + ", " + to + utc
                + ") AS utc_only"), "utc_only"));
    }

    /**
     * A value is read once. An expression that gives other microseconds when it is read again would otherwise be
     * cut by the microseconds of the second reading, to a millisecond too early.
     */
    @Test
    void aValueThatChangesWhenItIsReadAgainIsCountedFromOneReading() {
        String changing = "CASE WHEN random() < 0.5 THEN TIMESTAMP '2026-01-01 00:00:01.000100' "
                + "ELSE TIMESTAMP '2026-01-01 00:00:01.000900' END";
        String before = "TIMESTAMP '2026-01-01 00:00:00'";
        String after = "TIMESTAMP '2026-01-01 00:00:02'";
        String tokyo = " AT TIME ZONE 'Asia/Tokyo'";
        for (String diff : List.of("date_diff('second', " + before + ", " + changing + ")",
                "date_diff('second', " + changing + ", " + after + ")",
                "date_diff('second', " + before + tokyo + ", (" + changing + ")" + tokyo + ")",
                "date_diff('second', (" + changing + ")" + tokyo + ", " + after + tokyo + ")")) {
            Map<String, Object> row = row(duck, "SELECT min(d) AS least, max(d) AS most FROM (SELECT " + diff
                    + " AS d FROM range(1000))");

            assertEquals(1L, number(row, "least"), diff);
            assertEquals(1L, number(row, "most"), diff);
        }
    }

    /** The values may be subqueries and window functions, with a zone and without. */
    @Test
    void theValuesMayBeSubqueriesAndWindowFunctions() {
        for (String zone : List.of("", " AT TIME ZONE 'UTC'", " AT TIME ZONE 'Asia/Tokyo'")) {
            Map<String, Object> row = row(duck, "SELECT max(a) AS subquery, max(b) AS lagged FROM (SELECT "
                    + "date_diff('day', (SELECT TIMESTAMP '2026-12-01 00:00:00')" + zone + ", ts" + zone + ") AS a, "
                    + "date_diff('day', (lag(ts) OVER (ORDER BY ts))" + zone + ", ts" + zone + ") AS b "
                    + "FROM (VALUES (TIMESTAMP '2026-12-02 00:00:00'), (TIMESTAMP '2026-12-04 00:00:00')) AS t (ts))");

            assertEquals(3L, number(row, "subquery"), zone);
            assertEquals(2L, number(row, "lagged"), zone);
        }
    }

    /** Athena counts a time(6) as it is: 200 microseconds across two milliseconds are no millisecond. */
    @Test
    void aTimeKeepsItsMicroseconds() {
        Map<String, Object> row = row(duck, "SELECT "
                + "date_diff('millisecond', TIME '10:00:00.000900', TIME '10:00:00.001100') AS next_milli, "
                + "date_diff('millisecond', TIME '10:00:00.000100', TIME '10:00:00.000900') AS same_milli, "
                + "date_diff('second', TIME '14:59:59.999500', TIME '15:00:00.999000') AS second, "
                + "date_diff('hour', TIME '10:00:00.000600', TIME '11:00:00.000400') AS hour");

        for (String column : List.of("next_milli", "same_milli", "second", "hour")) {
            assertEquals(0L, number(row, column), column);
        }
    }

    @Test
    void theResultIsABigint() {
        assertEquals(List.of("bigint"),
                types(duck, "SELECT " + diff("day", "2026-12-02 10:00:00", "2026-12-03 10:00:00")));
    }

    /** Athena names the unit in lower case however it was written. */
    @Test
    void twoDatesAreRefusedAUnitShorterThanADay() {
        for (String unit : List.of("hour", "minute", "second", "millisecond")) {
            RuntimeException refused = assertThrows(RuntimeException.class, () -> row(duck,
                    "SELECT date_diff('" + unit + "', DATE '2026-12-02', DATE '2026-12-03') AS d"));
            assertTrue(refused.getMessage().contains(
                    "INVALID_FUNCTION_ARGUMENT: '" + unit + "' is not a valid DATE field"), refused.getMessage());
        }
        RuntimeException upperCase = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT date_diff('HOUR', DATE '2026-12-02', DATE '2026-12-03') AS d"));
        assertTrue(upperCase.getMessage().contains("INVALID_FUNCTION_ARGUMENT: 'hour' is not a valid DATE field"),
                upperCase.getMessage());
    }

    /** Athena answers NULL here rather than refusing the unit. */
    @Test
    void aNullDateWithAUnitShorterThanADayIsNull() {
        assertNull(row(duck, "SELECT date_diff('hour', CAST(NULL AS DATE), DATE '2026-12-03') AS d").get("d"));
    }

    /**
     * A date that is NULL on one reading and a date on another is refused or gives NULL, never a number. A row
     * that is refused ends its query, so each query counts one row, and enough of them run to read it both ways.
     */
    @Test
    void aDateThatChangesWhenItIsReadAgainNeverCountsInAUnitShorterThanADay() {
        String changing = "CASE WHEN random() < 0.5 THEN DATE '2026-12-02' ELSE CAST(NULL AS DATE) END";
        String fixed = "DATE '2026-12-03'";
        for (String values : List.of(changing + ", " + fixed, fixed + ", " + changing)) {
            for (int i = 0; i < 40; i++) {
                Object counted;
                try {
                    counted = row(duck, "SELECT date_diff('hour', " + values + ") AS d").get("d");
                } catch (RuntimeException refused) {
                    assertTrue(refused.getMessage().contains(
                            "INVALID_FUNCTION_ARGUMENT: 'hour' is not a valid DATE field"), refused.getMessage());
                    continue;
                }
                assertNull(counted, values);
            }
        }
    }

    private static String diff(String unit, String from, String to) {
        return "date_diff('" + unit + "', TIMESTAMP '" + from + "', TIMESTAMP '" + to + "')";
    }

    private static long number(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).longValue();
    }
}
