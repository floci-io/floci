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
import static io.floci.aws.services.athena.TrinoSidecarQueries.rows;
import static io.floci.aws.services.athena.TrinoSidecarQueries.types;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Trino date and time functions Athena queries call, answered by the real floci-duck sidecar
 * through {@link TrinoSqlCompatibility}, with the results Trino gives.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaTrinoDateTimeFunctionsSidecarIntegrationTest {

    @Inject
    FlociDuckClient duck;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @Test
    void dateParseReadsAStringByAMySqlStyleFormat() {
        Map<String, Object> row = row(duck, "SELECT "
                + "date_parse('2026-06-01', '%Y-%m-%d') = TIMESTAMP '2026-06-01 00:00:00' AS date_only, "
                + "date_parse('2026-06-01 13:45:09', '%Y-%m-%d %H:%i:%s') = TIMESTAMP '2026-06-01 13:45:09' AS time, "
                + "date_parse('June 3, 2026 1:05 PM', '%M %e, %Y %l:%i %p') = TIMESTAMP '2026-06-03 13:05:00' AS words, "
                + "date_parse('2026-06-01 10:11:12.345', '%Y-%m-%d %H:%i:%s.%f') = TIMESTAMP '2026-06-01 10:11:12.345' AS millis");

        assertEquals(true, row.get("date_only"));
        assertEquals(true, row.get("time"));
        assertEquals(true, row.get("words"));
        assertEquals(true, row.get("millis"));
    }

    @Test
    void dateParseReadsATwoDigitYearInTrinosWindowFrom1970To2069() {
        Map<String, Object> row = row(duck, "SELECT "
                + "date_parse('68-01-01', '%y-%m-%d') = TIMESTAMP '2068-01-01 00:00:00' AS y68, "
                + "date_parse('69-01-01', '%y-%m-%d') = TIMESTAMP '2069-01-01 00:00:00' AS y69, "
                + "date_parse('70-01-01', '%y-%m-%d') = TIMESTAMP '1970-01-01 00:00:00' AS y70, "
                + "date_parse('1969-01-01', '%Y-%m-%d') = TIMESTAMP '1969-01-01 00:00:00' AS four_digits");

        assertEquals(true, row.get("y68"));
        assertEquals(true, row.get("y69"));
        assertEquals(true, row.get("y70"));
        assertEquals(true, row.get("four_digits"));
    }

    @Test
    void dateParseReadsUpToNineFractionDigitsCutToMilliseconds() {
        Map<String, Object> row = row(duck, "SELECT "
                + "date_parse('2026-06-01 10:11:12.1', '%Y-%m-%d %H:%i:%s.%f') = TIMESTAMP '2026-06-01 10:11:12.100' AS one, "
                + "date_parse('2026-06-01 10:11:12.123456', '%Y-%m-%d %H:%i:%s.%f') = TIMESTAMP '2026-06-01 10:11:12.123' AS six, "
                + "date_parse('2026-06-01 10:11:12.123456789', '%Y-%m-%d %H:%i:%s.%f') = TIMESTAMP '2026-06-01 10:11:12.123' AS nine, "
                + "date_parse('2026-06-01 10:11:12.999999999', '%Y-%m-%d %H:%i:%s.%f') = TIMESTAMP '2026-06-01 10:11:12.999' AS below, "
                + "date_parse('9999-12-31 23:59:59.999', '%Y-%m-%d %H:%i:%s.%f') = TIMESTAMP '9999-12-31 23:59:59.999' AS late, "
                + "date_parse('1600-01-01 00:00:00.1', '%Y-%m-%d %H:%i:%s.%f') = TIMESTAMP '1600-01-01 00:00:00.100' AS early");

        assertEquals(true, row.get("one"));
        assertEquals(true, row.get("six"));
        assertEquals(true, row.get("nine"));
        assertEquals(true, row.get("below"));
        assertEquals(true, row.get("late"));
        assertEquals(true, row.get("early"));
    }

    @Test
    void dateParseReadsAnIsoWeekDateAndATimeOnUnixEpochDay() {
        Map<String, Object> row = row(duck, "SELECT "
                + "date_parse('2020-01-Mon', '%x-%v-%a') = TIMESTAMP '2019-12-30 00:00:00' AS week_date, "
                + "date_parse('10:11', '%H:%i') = TIMESTAMP '1970-01-01 10:11:00' AS time_only, "
                + "date_parse('2026z', '%Y%z') = TIMESTAMP '2026-01-01 00:00:00' AS literal_letter, "
                + "date_parse('2026-06-01', /* format */ '%Y-%m-%d') = TIMESTAMP '2026-06-01 00:00:00' AS commented, "
                + "date_parse(NULL, '%Y-%U-%w') IS NULL AS refused_null");

        assertEquals(true, row.get("week_date"));
        assertEquals(true, row.get("time_only"));
        assertEquals(true, row.get("literal_letter"));
        assertEquals(true, row.get("commented"));
        assertEquals(true, row.get("refused_null"));
    }

    @Test
    void dateParseRefusesAWeekSpecifierTrinoDoesNotSupport() {
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT date_parse('2026-05-3', '%Y-%U-%w') AS t"));

        assertTrue(e.getMessage().contains("INVALID_FUNCTION_ARGUMENT: %U not supported in date format string"),
                e.getMessage());
    }

    @Test
    void fromIso8601TimestampReadsADateTimeWithAnOffsetAsThatInstant() {
        Map<String, Object> row = row(duck, "SELECT "
                + "from_iso8601_timestamp('2026-12-02T08:22:50Z') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS utc, "
                + "from_iso8601_timestamp('2026-12-02T17:22:50+09:00') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS ahead, "
                + "from_iso8601_timestamp('2026-12-02T03:22:50-05:00') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS behind, "
                + "from_iso8601_timestamp('2026-12-02T08:22:50.946Z') = TIMESTAMP '2026-12-02 08:22:50.946 UTC' AS millis, "
                + "from_iso8601_timestamp('2026-12-02T08:22:50.9Z') = TIMESTAMP '2026-12-02 08:22:50.900 UTC' AS tenths");

        assertEquals(true, row.get("utc"));
        assertEquals(true, row.get("ahead"));
        assertEquals(true, row.get("behind"));
        assertEquals(true, row.get("millis"));
        assertEquals(true, row.get("tenths"));
    }

    @Test
    void fromIso8601TimestampReadsAValueWithoutAnOffsetAsUtc() {
        Map<String, Object> row = row(duck, "SELECT "
                + "from_iso8601_timestamp('2026-12-02T08:22:50') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS date_time, "
                + "from_iso8601_timestamp('2026-12-02') = TIMESTAMP '2026-12-02 00:00:00 UTC' AS date_only");

        assertEquals(true, row.get("date_time"));
        assertEquals(true, row.get("date_only"));
    }

    /** The macros pin the session to UTC, so a sidecar whose session starts in another zone still reads UTC. */
    @Test
    void fromIso8601TimestampReadsAValueWithoutAnOffsetAsUtcWhateverZoneTheSessionStartsIn() {
        Map<String, Object> row = duck.query("SELECT "
                + "CAST(from_iso8601_timestamp('2026-12-02T08:22:50') AS VARCHAR) AS date_time, "
                + "CAST(from_iso8601_timestamp('2026-12-02') AS VARCHAR) AS date_only",
                "SET TimeZone = 'Asia/Tokyo';\n" + TrinoSqlCompatibility.FUNCTION_MACROS).getFirst();

        assertEquals("2026-12-02 08:22:50+00", row.get("date_time"));
        assertEquals("2026-12-02 00:00:00+00", row.get("date_only"));
    }

    @Test
    void fromIso8601TimestampReadsATimeWrittenToTheMinute() {
        Map<String, Object> row = row(duck, "SELECT "
                + "from_iso8601_timestamp('2026-12-02T08:22Z') = TIMESTAMP '2026-12-02 08:22:00 UTC' AS utc, "
                + "from_iso8601_timestamp('2026-12-02T17:22+09:00') = TIMESTAMP '2026-12-02 08:22:00 UTC' AS ahead, "
                + "from_iso8601_timestamp('2026-12-02T03:22-05:00') = TIMESTAMP '2026-12-02 08:22:00 UTC' AS behind, "
                + "from_iso8601_timestamp('2026-12-02T08:22') = TIMESTAMP '2026-12-02 08:22:00 UTC' AS no_offset");

        assertEquals(true, row.get("utc"));
        assertEquals(true, row.get("ahead"));
        assertEquals(true, row.get("behind"));
        assertEquals(true, row.get("no_offset"));
    }

    /** Trino's result is a {@code timestamp(3) with time zone}: Athena returns {@code .946} for {@code .946123}. */
    @Test
    void fromIso8601TimestampTruncatesAFractionToMilliseconds() {
        Map<String, Object> row = row(duck, "SELECT "
                + "from_iso8601_timestamp('2026-12-02T08:22:50.946123Z') = from_iso8601_timestamp('2026-12-02T08:22:50.946Z') AS micros, "
                + "from_iso8601_timestamp('2026-12-02T08:22:50.9469Z') = from_iso8601_timestamp('2026-12-02T08:22:50.946Z') AS not_rounded, "
                + "from_iso8601_timestamp('1969-12-31T23:59:59.9995Z') = from_iso8601_timestamp('1969-12-31T23:59:59.999Z') AS before_epoch, "
                + "CAST(from_iso8601_timestamp('2026-12-02T17:22:50.946123+09:00') AS VARCHAR) AS text");

        assertEquals(true, row.get("micros"));
        assertEquals(true, row.get("not_rounded"));
        assertEquals(true, row.get("before_epoch"));
        assertEquals("2026-12-02 17:22:50.946 +09:00", row.get("text"));
    }

    @Test
    void fromIso8601TimestampIsNullForANullArgument() {
        assertNull(row(duck, "SELECT from_iso8601_timestamp(NULL) AS t").get("t"));
    }

    @Test
    void fromIso8601TimestampRejectsATextThatIsNotATimestamp() {
        assertThrows(RuntimeException.class, () -> row(duck, "SELECT from_iso8601_timestamp('not a timestamp') AS t"));
    }

    @Test
    void fromIso8601TimestampComparesAVarcharColumnWithABoundOfAnotherOffset() {
        List<Map<String, Object>> rows = rows(duck,
                "SELECT id FROM (VALUES (1, '2026-12-01T14:59:59.999Z'), (2, '2026-12-01T15:00:00Z'), "
                        + "(3, '2026-12-02T08:22:50.946Z'), (4, '2026-12-02T15:00:00Z')) AS t(id, created_at) "
                        + "WHERE from_iso8601_timestamp(created_at) >= from_iso8601_timestamp('2026-12-02T00:00:00+09:00') "
                        + "AND from_iso8601_timestamp(created_at) < from_iso8601_timestamp('2026-12-03T00:00:00+09:00') "
                        + "ORDER BY id");

        assertEquals(List.of(2, 3), rows.stream().map(r -> ((Number) r.get("id")).intValue()).toList());
    }

    @Test
    void fromIso8601TimestampIsTypedTimestampWithTimeZone() {
        assertEquals(List.of("timestamp with time zone"),
                types(duck, "SELECT from_iso8601_timestamp('2026-12-02T08:22:50Z') AS t"));
    }

    @Test
    void withTimezoneReadsATimestampAsTheWallTimeOfTheZone() {
        Map<String, Object> row = row(duck, "SELECT "
                + "with_timezone(TIMESTAMP '2026-12-02 08:22:50.946', 'UTC') = TIMESTAMP '2026-12-02 08:22:50.946 UTC' AS utc, "
                + "with_timezone(TIMESTAMP '2026-12-02 17:22:50', 'Asia/Tokyo') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS ahead, "
                + "with_timezone(TIMESTAMP '2026-12-02 03:22:50', 'America/New_York') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS behind");

        assertEquals(true, row.get("utc"));
        assertEquals(true, row.get("ahead"));
        assertEquals(true, row.get("behind"));
    }

    @Test
    void withTimezoneIsTypedTimestampWithTimeZone() {
        assertEquals(List.of("timestamp with time zone"),
                types(duck, "SELECT with_timezone(TIMESTAMP '2026-12-02 08:22:50', 'UTC') AS t"));
    }

    /**
     * New York's clocks go back at 02:00 on 2026-11-01 and forward at 02:00 on 2026-03-08. Athena reads 01:30 on
     * the first, which happens twice, as the earlier instant ({@code -04:00}), and 02:30 on the second, which never
     * happens, as 03:30 {@code -04:00}.
     */
    @Test
    void withTimezoneReadsAWallTimeAClockChangeRepeatsOrSkipsAsAthenaDoes() {
        Map<String, Object> row = row(duck, "SELECT "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-11-01 00:30:00', 'America/New_York')) AS before_repeat, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-11-01 01:30:00', 'America/New_York')) AS repeated, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-11-01 02:30:00', 'America/New_York')) AS after_repeat, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-03-08 01:30:00', 'America/New_York')) AS before_skip, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-03-08 02:30:00', 'America/New_York')) AS skipped, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-03-08 03:30:00', 'America/New_York')) AS after_skip");

        assertEquals("2026-11-01T00:30:00.000-04:00", row.get("before_repeat"));
        assertEquals("2026-11-01T01:30:00.000-04:00", row.get("repeated"));
        assertEquals("2026-11-01T02:30:00.000-05:00", row.get("after_repeat"));
        assertEquals("2026-03-08T01:30:00.000-05:00", row.get("before_skip"));
        assertEquals("2026-03-08T03:30:00.000-04:00", row.get("skipped"));
        assertEquals("2026-03-08T03:30:00.000-04:00", row.get("after_skip"));
    }

    /** DuckDB's ICU takes no zone written as an offset, and reads {@code UTC+05:45} as five hours. */
    @Test
    void withTimezoneReadsATimestampAsTheWallTimeOfAnOffset() {
        Map<String, Object> row = row(duck, "SELECT "
                + "with_timezone(TIMESTAMP '2026-12-02 17:22:50.946', '+09:00') = TIMESTAMP '2026-12-02 08:22:50.946 UTC' AS ahead, "
                + "with_timezone(TIMESTAMP '2026-12-02 14:07:50', '+05:45') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS minutes, "
                + "with_timezone(TIMESTAMP '2026-12-02 03:22:50', '-05:00') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS behind, "
                + "with_timezone(TIMESTAMP '2026-12-02 08:22:50', '+00:00') = TIMESTAMP '2026-12-02 08:22:50 UTC' AS zero, "
                + "with_timezone(DATE '2026-12-02', '+09:00') = TIMESTAMP '2026-12-01 15:00:00 UTC' AS date_only, "
                + "with_timezone(CAST(NULL AS TIMESTAMP), '+09:00') IS NULL AS no_timestamp");

        assertEquals(true, row.get("ahead"));
        assertEquals(true, row.get("minutes"));
        assertEquals(true, row.get("behind"));
        assertEquals(true, row.get("zero"));
        assertEquals(true, row.get("date_only"));
        assertEquals(true, row.get("no_timestamp"));
        assertEquals(List.of("timestamp with time zone"),
                types(duck, "SELECT with_timezone(TIMESTAMP '2026-12-02 08:22:50', '+09:00') AS t"));
    }

    @Test
    void withTimezoneTakesItsZoneFromAColumnOfNamesAndOffsets() {
        List<Map<String, Object>> rows = rows(duck, "SELECT to_iso8601(with_timezone(created, zone)) AS text, "
                + "with_timezone(created, zone) = TIMESTAMP '2026-12-02 08:22:50 UTC' AS same_instant "
                + "FROM (VALUES (1, TIMESTAMP '2026-12-02 17:22:50', 'Asia/Tokyo'), "
                + "(2, TIMESTAMP '2026-12-02 17:22:50', '+09:00'), "
                + "(3, TIMESTAMP '2026-12-02 03:22:50', 'America/New_York'), "
                + "(4, TIMESTAMP '2026-12-02 14:07:50', '+05:45'), "
                + "(5, TIMESTAMP '2026-12-02 08:22:50', 'UTC'), "
                + "(6, CAST(NULL AS TIMESTAMP), 'Asia/Tokyo'), "
                + "(7, TIMESTAMP '2026-12-02 08:22:50', CAST(NULL AS VARCHAR))) AS t(id, created, zone) ORDER BY id");

        assertEquals("2026-12-02T17:22:50.000+09:00", rows.get(0).get("text"));
        assertEquals("2026-12-02T17:22:50.000+09:00", rows.get(1).get("text"));
        assertEquals("2026-12-02T03:22:50.000-05:00", rows.get(2).get("text"));
        assertEquals("2026-12-02T14:07:50.000+05:45", rows.get(3).get("text"));
        assertEquals("2026-12-02T08:22:50.000Z", rows.get(4).get("text"));
        assertNull(rows.get(5).get("text"));
        assertNull(rows.get(6).get("text"));
        assertEquals(List.of(true, true, true, true, true),
                rows.subList(0, 5).stream().map(r -> r.get("same_instant")).toList());
    }

    /** Trino's offsets end at fourteen hours; past that, and past 59 minutes, the zone is unknown as any other is. */
    @Test
    void withTimezoneTakesAnOffsetUpToFourteenHoursOnly() {
        Map<String, Object> row = row(duck, "SELECT "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 22:22:50', '+14:00')) AS most_ahead, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-01 18:22:50', '-14:00')) AS most_behind");

        assertEquals("2026-12-02T22:22:50.000+14:00", row.get("most_ahead"));
        assertEquals("2026-12-01T18:22:50.000-14:00", row.get("most_behind"));
        for (String zone : List.of("+14:01", "-15:00", "+09:60", "+99:99", "+1401", "-15")) {
            assertThrows(RuntimeException.class,
                    () -> row(duck, "SELECT with_timezone(TIMESTAMP '2026-12-02 08:22:50', '" + zone + "') AS t"), zone);
            assertThrows(RuntimeException.class, () -> row(duck,
                    "SELECT to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50', '" + zone + "')) AS t"), zone);
        }
    }

    /** Athena coerces a date to a timestamp at midnight. */
    @Test
    void withTimezoneReadsADateAsItsMidnight() {
        Map<String, Object> row = row(duck, "SELECT "
                + "with_timezone(DATE '2026-12-02', 'UTC') = TIMESTAMP '2026-12-02 00:00:00 UTC' AS utc, "
                + "with_timezone(DATE '2026-12-02', 'Asia/Tokyo') = TIMESTAMP '2026-12-01 15:00:00 UTC' AS ahead");

        assertEquals(true, row.get("utc"));
        assertEquals(true, row.get("ahead"));
    }

    /** Athena has no {@code with_timezone} for these, where DuckDB would cast them to a timestamp. */
    @Test
    void withTimezoneRejectsATextAndAZonedTimestamp() {
        RuntimeException text = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT with_timezone('2026-12-02 08:22:50', 'UTC') AS t"));
        assertTrue(text.getMessage().contains("FUNCTION_NOT_FOUND: Unexpected parameters (varchar, varchar) for"
                + " function with_timezone. Expected: with_timezone(timestamp(p), varchar(x))"), text.getMessage());
        RuntimeException zoned = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT with_timezone(from_iso8601_timestamp('2026-12-02T08:22:50Z'), 'Asia/Tokyo') AS t"));
        assertTrue(zoned.getMessage().contains("Unexpected parameters (timestamp with time zone, varchar) for"
                + " function with_timezone."), zoned.getMessage());
    }

    @Test
    void withTimezoneIsNullForANullTimestamp() {
        assertNull(row(duck, "SELECT with_timezone(CAST(NULL AS TIMESTAMP), 'UTC') AS t").get("t"));
    }

    @Test
    void withTimezoneRejectsAZoneThatDoesNotExist() {
        assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT with_timezone(TIMESTAMP '2026-12-02 08:22:50', 'Nowhere/Zone') AS t"));
    }

    /**
     * Athena reads the timestamp as a UTC instant and shows it in the zone, where DuckDB reads it as the zone's
     * wall time. The value is still that instant, so it equals the timestamp it was made from.
     */
    @Test
    void atTimeZoneShowsATimestampWithoutAZoneReadAsUtcInTheZone() {
        Map<String, Object> row = row(duck, "SELECT "
                + "TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo' = TIMESTAMP '2026-12-02 20:00:00' AS ahead, "
                + "hour(TIMESTAMP '2026-07-01 12:00:00.946' AT TIME ZONE 'America/New_York') = 8 AS behind, "
                + "TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'UTC' = TIMESTAMP '2026-12-02 20:00:00' AS utc, "
                + "date(TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo') = DATE '2026-12-03' AS day, "
                + "hour(TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo') = 5 AS hour");

        assertEquals(true, row.get("ahead"));
        assertEquals(true, row.get("behind"));
        assertEquals(true, row.get("utc"));
        assertEquals(true, row.get("day"));
        assertEquals(true, row.get("hour"));
    }

    @Test
    void atTimeZoneShowsAZonedTimestampInTheZone() {
        Map<String, Object> row = row(duck, "SELECT "
                + "hour(with_timezone(TIMESTAMP '2026-12-02 20:00:00', 'UTC') AT TIME ZONE 'Asia/Tokyo') = 5 AS from_utc, "
                + "with_timezone(TIMESTAMP '2026-12-02 15:00:00', 'America/New_York') AT TIME ZONE 'Asia/Tokyo'"
                + " = with_timezone(TIMESTAMP '2026-12-02 15:00:00', 'America/New_York') AS from_another_zone, "
                + "date(from_iso8601_timestamp('2026-12-02T20:00:00Z') AT TIME ZONE 'Asia/Tokyo') = DATE '2026-12-03' AS day");

        assertEquals(true, row.get("from_utc"));
        assertEquals(true, row.get("from_another_zone"));
        assertEquals(true, row.get("day"));
    }

    @Test
    void atTimeZoneTakesItsOperandAndZoneFromColumns() {
        List<Map<String, Object>> rows = rows(duck, "SELECT CAST(date(created AT TIME ZONE zone) AS varchar) AS day "
                + "FROM (VALUES (1, TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), "
                + "(2, TIMESTAMP '2026-12-02 03:00:00', 'America/New_York'), "
                + "(3, CAST(NULL AS TIMESTAMP), 'UTC')) AS t(id, created, zone) ORDER BY id");

        assertEquals("2026-12-03", rows.get(0).get("day"));
        assertEquals("2026-12-01", rows.get(1).get("day"));
        assertNull(rows.get(2).get("day"));
    }

    @Test
    void atTimezoneIsTheOperatorAsAFunction() {
        Map<String, Object> row = row(duck, "SELECT "
                + "at_timezone(TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo')"
                + " = TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo' AS plain, "
                + "hour(at_timezone(with_timezone(TIMESTAMP '2026-12-02 20:00:00', 'UTC'), 'Asia/Tokyo')) = 5 AS zoned");

        assertEquals(true, row.get("plain"));
        assertEquals(true, row.get("zoned"));
    }

    @Test
    void atTimeZoneIsNullForANullTimestamp() {
        assertNull(row(duck, "SELECT CAST(NULL AS TIMESTAMP) AT TIME ZONE 'Asia/Tokyo' AS t").get("t"));
    }

    @Test
    void atTimeZoneIsTypedTimestampWithTimeZone() {
        assertEquals(List.of("timestamp with time zone", "timestamp with time zone"),
                types(duck, "SELECT TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo' AS plain, "
                        + "from_iso8601_timestamp('2026-12-02T20:00:00Z') AT TIME ZONE 'Asia/Tokyo' AS zoned"));
    }

    /** Athena writes these without a fraction, the timestamps being {@code timestamp(0)}. */
    @Test
    void toIso8601WritesAnAtTimeZoneInItsZone() {
        Map<String, Object> row = row(duck, "SELECT "
                + "to_iso8601(TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'UTC') AS utc, "
                + "to_iso8601(TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo') AS plain, "
                + "to_iso8601(TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'UTC' AT TIME ZONE 'Asia/Tokyo') AS chained, "
                + "to_iso8601(at_timezone(TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo')) AS function, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 15:00:00', 'America/New_York')"
                + " AT TIME ZONE 'Asia/Tokyo') AS zoned, "
                + "to_iso8601(TIMESTAMP '2026-07-01 12:00:00' AT TIME ZONE 'Europe/London') AS summer, "
                + "to_iso8601(CAST(NULL AS TIMESTAMP) AT TIME ZONE 'Asia/Tokyo') AS no_timestamp");

        assertEquals("2026-12-02T20:00:00.000Z", row.get("utc"));
        assertEquals("2026-12-03T05:00:00.000+09:00", row.get("plain"));
        assertEquals("2026-12-03T05:00:00.000+09:00", row.get("chained"));
        assertEquals("2026-12-03T05:00:00.000+09:00", row.get("function"));
        assertEquals("2026-12-03T05:00:00.000+09:00", row.get("zoned"));
        assertEquals("2026-07-01T13:00:00.000+01:00", row.get("summer"));
        assertNull(row.get("no_timestamp"));
    }

    @Test
    void toIso8601OfADateAtTimeZoneIsRejectedAsTheOperatorAloneIs() {
        RuntimeException date = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT to_iso8601(DATE '2026-12-02' AT TIME ZONE 'Asia/Tokyo') AS t"));
        assertTrue(date.getMessage().contains("TYPE_MISMATCH: Type of value must be a time or timestamp with or"
                + " without time zone (actual date)"), date.getMessage());
    }

    /** Athena refuses a date here. A text, which DuckDB would cast to a timestamp, is refused the same way. */
    @Test
    void atTimeZoneRejectsADateAndAText() {
        RuntimeException date = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT DATE '2026-12-02' AT TIME ZONE 'Asia/Tokyo' AS t"));
        assertTrue(date.getMessage().contains("TYPE_MISMATCH: Type of value must be a time or timestamp with or"
                + " without time zone (actual date)"), date.getMessage());
        RuntimeException text = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT at_timezone('2026-12-02 20:00:00', 'Asia/Tokyo') AS t"));
        assertTrue(text.getMessage().contains("(actual varchar)"), text.getMessage());
    }

    /** Athena takes a time here; Floci does not bridge it. */
    @Test
    void atTimeZoneRejectsATime() {
        RuntimeException time = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT TIME '10:00:00' AT TIME ZONE 'Asia/Tokyo' AS t"));
        assertTrue(time.getMessage().contains("NOT_SUPPORTED: AT TIME ZONE is not bridged for a time value"),
                time.getMessage());
    }

    @Test
    void atTimeZoneRejectsAZoneThatDoesNotExist() {
        assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Nowhere/Zone' AS t"));
    }

    @Test
    void toIso8601WritesAZonedTimestampInItsZoneWithMilliseconds() {
        Map<String, Object> row = row(duck, "SELECT "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50', 'UTC')) AS seconds, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50.946', 'UTC')) AS millis, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 17:22:50', 'Asia/Tokyo')) AS named, "
                + "to_iso8601(from_iso8601_timestamp('2026-12-02T17:22:50.946123+09:00')) AS parsed");

        assertEquals("2026-12-02T08:22:50.000Z", row.get("seconds"));
        assertEquals("2026-12-02T08:22:50.946Z", row.get("millis"));
        assertEquals("2026-12-02T17:22:50.000+09:00", row.get("named"));
        assertEquals("2026-12-02T17:22:50.946+09:00", row.get("parsed"));
    }

    /** Athena writes {@code Z} whenever the offset is zero, whatever the zone is called. */
    @Test
    void toIso8601WritesAZeroOffsetAsZ() {
        Map<String, Object> row = row(duck, "SELECT "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50.946', 'Europe/London')) AS london_in_winter, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50.946', '+00:00')) AS ahead_by_nothing, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50.946', '-00:00')) AS behind_by_nothing, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50.946', 'Etc/UTC')) AS etc_utc, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50.946', 'GMT')) AS gmt, "
                + "to_iso8601(from_iso8601_timestamp('2026-12-02T08:22:50.946+00:00')) AS parsed, "
                + "to_iso8601(from_iso8601_timestamp('2026-12-02T08:22:50.946Z')) AS parsed_z, "
                + "to_iso8601(from_iso8601_timestamp('2026-12-02')) AS parsed_date");

        assertEquals("2026-12-02T08:22:50.946Z", row.get("london_in_winter"));
        assertEquals("2026-12-02T08:22:50.946Z", row.get("ahead_by_nothing"));
        assertEquals("2026-12-02T08:22:50.946Z", row.get("behind_by_nothing"));
        assertEquals("2026-12-02T08:22:50.946Z", row.get("etc_utc"));
        assertEquals("2026-12-02T08:22:50.946Z", row.get("gmt"));
        assertEquals("2026-12-02T08:22:50.946Z", row.get("parsed"));
        assertEquals("2026-12-02T08:22:50.946Z", row.get("parsed_z"));
        assertEquals("2026-12-02T00:00:00.000Z", row.get("parsed_date"));
    }

    @Test
    void toIso8601WritesAnOffsetZoneAndAParsedOffsetAsWritten() {
        Map<String, Object> row = row(duck, "SELECT "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 17:22:50.946', '+09:00')) AS ahead, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 14:07:50', '+05:45')) AS minutes, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 03:22:50', '-05:00')) AS behind, "
                + "to_iso8601(from_iso8601_timestamp('2026-12-02T03:22-05:00')) AS parsed_behind, "
                + "to_iso8601(from_iso8601_timestamp('2026-12-02T14:07:50.9+05:45')) AS parsed_minutes");

        assertEquals("2026-12-02T17:22:50.946+09:00", row.get("ahead"));
        assertEquals("2026-12-02T14:07:50.000+05:45", row.get("minutes"));
        assertEquals("2026-12-02T03:22:50.000-05:00", row.get("behind"));
        assertEquals("2026-12-02T03:22:00.000-05:00", row.get("parsed_behind"));
        assertEquals("2026-12-02T14:07:50.900+05:45", row.get("parsed_minutes"));
    }

    /** Tokyo was 9:18:59 ahead of UTC until 1888, which hh:mm cannot say, so the instant is written in UTC. */
    @Test
    void toIso8601WritesAZoneOffByAFractionOfAMinuteInUtc() {
        Map<String, Object> row = row(duck, "SELECT "
                + "to_iso8601(with_timezone(TIMESTAMP '1880-01-01 00:00:00', 'Asia/Tokyo')) AS named, "
                + "to_iso8601(TIMESTAMP '1880-01-01 00:00:00' AT TIME ZONE 'Asia/Tokyo') AS shown");

        assertEquals("1879-12-31T14:41:01.000Z", row.get("named"));
        assertEquals("1880-01-01T00:00:00.000Z", row.get("shown"));
    }

    /**
     * DuckDB lets a grouped query name no column outside its grouping expressions, so a zone that is computed
     * stays in UTC there.
     */
    @Test
    void toIso8601OfAGroupingExpressionStillRuns() {
        String rows = " FROM (VALUES (TIMESTAMP '2026-12-02 17:22:50', 'Asia/Tokyo', '2026-12-02T17:22:50+09:00'))"
                + " AS t(created, zone, text) GROUP BY ";

        assertEquals("2026-12-02T17:22:50.000+09:00", row(duck, "SELECT to_iso8601(with_timezone(created, 'Asia/Tokyo')) AS v"
                + rows + "with_timezone(created, 'Asia/Tokyo')").get("v"));
        assertEquals("2026-12-02T08:22:50.000Z", row(duck, "SELECT to_iso8601(with_timezone(created, zone)) AS v"
                + rows + "with_timezone(created, zone)").get("v"));
        assertEquals("2026-12-02T08:22:50.000Z", row(duck, "SELECT to_iso8601(from_iso8601_timestamp(text)) AS v"
                + rows + "from_iso8601_timestamp(text)").get("v"));
        assertEquals("2026-12-03T02:22:50.000+09:00", row(duck, "SELECT to_iso8601(created AT TIME ZONE 'Asia/Tokyo') AS v"
                + rows + "created AT TIME ZONE 'Asia/Tokyo'").get("v"));
    }

    /** A GROUP BY in a subquery or a CTE groups that query alone, so the query around it keeps its zones. */
    @Test
    void toIso8601BesideAGroupedSubqueryIsWrittenInItsZone() {
        Map<String, Object> row = row(duck, "WITH keys AS (SELECT zone FROM (VALUES ('Asia/Tokyo')) AS z(zone) GROUP BY zone) "
                + "SELECT to_iso8601(with_timezone(TIMESTAMP '2026-12-02 17:22:50', zone)) AS from_cte, "
                + "to_iso8601(TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE zone) AS shown, "
                + "(SELECT to_iso8601(with_timezone(TIMESTAMP '2026-12-02 17:22:50', k)) FROM (VALUES ('Asia/Tokyo')) AS g(k) "
                + "GROUP BY with_timezone(TIMESTAMP '2026-12-02 17:22:50', k)) AS grouped "
                + "FROM keys");

        assertEquals("2026-12-02T17:22:50.000+09:00", row.get("from_cte"));
        assertEquals("2026-12-03T05:00:00.000+09:00", row.get("shown"));
        assertEquals("2026-12-02T08:22:50.000Z", row.get("grouped"));
    }

    @Test
    void toIso8601OfAnArrayElementAtTimeZoneIsWrittenInItsZone() {
        Map<String, Object> row = row(duck, "SELECT to_iso8601(created[1] AT TIME ZONE zones[1]) AS v "
                + "FROM (VALUES (ARRAY[TIMESTAMP '2026-12-02 20:00:00'], ARRAY['Asia/Tokyo'])) AS t(created, zones)");

        assertEquals("2026-12-03T05:00:00.000+09:00", row.get("v"));
    }

    /**
     * A zone a literal gives travels as the value's type, through a column too. One that is computed, and a value
     * another function made of a zoned one, reach to_iso8601 without it and are written in UTC.
     */
    @Test
    void toIso8601WritesAValueThatPassedThroughAColumnInTheZoneALiteralGaveIt() {
        Map<String, Object> row = row(duck, "WITH zoned AS (SELECT "
                + "with_timezone(TIMESTAMP '2026-12-02 17:22:50', 'Asia/Tokyo') AS named, "
                + "from_iso8601_timestamp('2026-12-02T17:22:50.946+09:00') AS parsed, "
                + "with_timezone(TIMESTAMP '2026-12-02 17:22:50', zone) AS computed "
                + "FROM (VALUES ('Asia/Tokyo')) AS zones (zone)) "
                + "SELECT to_iso8601(named) AS named, to_iso8601(parsed) AS parsed, to_iso8601(computed) AS computed, "
                + "to_iso8601(date_trunc('hour', with_timezone(TIMESTAMP '2026-12-02 17:22:50', 'Asia/Tokyo'))) AS truncated "
                + "FROM zoned");

        assertEquals("2026-12-02T17:22:50.000+09:00", row.get("named"));
        assertEquals("2026-12-02T17:22:50.946+09:00", row.get("parsed"));
        assertEquals("2026-12-02T08:22:50.000Z", row.get("computed"));
        assertEquals("2026-12-02T17:00:00.000+09:00", row.get("truncated"));
    }

    @Test
    void toIso8601WritesATimestampWithoutAZoneAndADate() {
        Map<String, Object> row = row(duck, "SELECT "
                + "to_iso8601(TIMESTAMP '2026-12-02 08:22:50.946') AS plain, "
                + "to_iso8601(TIMESTAMP '1969-12-31 23:59:59.9995') AS before_epoch, "
                + "to_iso8601(DATE '2026-12-02') AS date_only");

        assertEquals("2026-12-02T08:22:50.946", row.get("plain"));
        assertEquals("1969-12-31T23:59:59.999", row.get("before_epoch"));
        assertEquals("2026-12-02", row.get("date_only"));
    }

    @Test
    void toIso8601IsNullForANullArgument() {
        Map<String, Object> row = row(duck, "SELECT to_iso8601(NULL) AS untyped, "
                + "to_iso8601(with_timezone(CAST(NULL AS TIMESTAMP), 'UTC')) AS zoned, "
                + "to_iso8601(with_timezone(NULL, 'Asia/Tokyo')) AS untyped_in_a_zone, "
                + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50', CAST(NULL AS VARCHAR))) AS no_zone, "
                + "to_iso8601(from_iso8601_timestamp(NULL)) AS parsed, "
                + "to_iso8601(TIMESTAMP '2026-12-02 08:22:50' AT TIME ZONE CAST(NULL AS VARCHAR)) AS shown_in_no_zone, "
                + "to_iso8601(at_timezone(TIMESTAMP '2026-12-02 08:22:50', CAST(NULL AS VARCHAR))) AS moved_to_no_zone");

        assertNull(row.get("untyped"));
        assertNull(row.get("zoned"));
        assertNull(row.get("untyped_in_a_zone"));
        assertNull(row.get("no_zone"));
        assertNull(row.get("parsed"));
        assertNull(row.get("shown_in_no_zone"));
        assertNull(row.get("moved_to_no_zone"));
    }

    /** A text column too, which DuckDB would cast to a timestamp, and not only a literal. */
    @Test
    void toIso8601RejectsATextArgument() {
        String expected = "FUNCTION_NOT_FOUND: Unexpected parameters (varchar) for function to_iso8601. Expected:"
                + " to_iso8601(date), to_iso8601(timestamp(p) with time zone), to_iso8601(timestamp(p))";
        RuntimeException literal = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT to_iso8601('2026-12-02') AS t"));
        assertTrue(literal.getMessage().contains(expected), literal.getMessage());
        RuntimeException column = assertThrows(RuntimeException.class,
                () -> row(duck, "SELECT to_iso8601(c) AS t FROM (VALUES ('2026-12-02')) AS v(c)"));
        assertTrue(column.getMessage().contains(expected), column.getMessage());
    }

    /** A timestamp column written the way a varchar column of ISO 8601 text is, so the two union and sort together. */
    @Test
    void toIso8601OfATimestampColumnSortsWithIso8601Text() {
        List<Map<String, Object>> rows = rows(duck,
                "SELECT * FROM ("
                        + "SELECT 'text' AS source, created_at FROM (VALUES ('2026-12-02T08:22:50.946Z')) AS i(created_at) "
                        + "UNION ALL "
                        + "SELECT 'timestamp' AS source, to_iso8601(with_timezone(created, 'UTC')) AS created_at "
                        + "FROM (VALUES (TIMESTAMP '2026-12-02 09:00:00'), (TIMESTAMP '2026-12-01 23:59:59.999')) AS j(created)"
                        + ") archives ORDER BY from_iso8601_timestamp(created_at) DESC");

        assertEquals(List.of("2026-12-02T09:00:00.000Z", "2026-12-02T08:22:50.946Z", "2026-12-01T23:59:59.999Z"),
                rows.stream().map(r -> r.get("created_at")).toList());
    }
}
