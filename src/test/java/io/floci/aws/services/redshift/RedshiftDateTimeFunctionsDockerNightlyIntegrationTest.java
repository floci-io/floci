package io.floci.aws.services.redshift;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The date and time functions PostgreSQL does not have, with the examples of the Amazon Redshift documentation. */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftDateTimeFunctionsDockerNightlyIntegrationTest extends RedshiftSqlFunctionsTestSupport {

    private Connection connect() throws SQLException {
        return connect("datetime");
    }

    @Test
    void getdateIsATimestampInWholeSecondsThatTruncReadsAsADate() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("timestamp without time zone", text(statement, "pg_typeof(GETDATE())"));
            assertEquals("true", text(statement, "GETDATE() = date_trunc('second', GETDATE())"));
            assertEquals("date", text(statement, "pg_typeof(TRUNC(GETDATE()))"));
        }
    }

    @Test
    void getdateMovesOnBetweenTheStatementsOfATransaction() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            String started = text(statement, "now()");
            // now() stays at the start of the transaction; a statement that starts in a later second has GETDATE() past it.
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertEquals("true",
                    text(statement, "GETDATE() > date_trunc('second', now()::timestamp)")));

            assertEquals(started, text(statement, "now()"));
            connection.rollback();
        }
    }

    @Test
    void aColumnDefaultsToGetdate() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE audited (id INT, created TIMESTAMP DEFAULT GETDATE())");
            statement.execute("INSERT INTO audited (id) VALUES (1)");

            assertEquals("true", text(statement, "(SELECT created = date_trunc('second', created) FROM audited)"));
            assertEquals("true", text(statement,
                    "(SELECT GETDATE() - created BETWEEN INTERVAL '0' AND INTERVAL '1 minute' FROM audited)"));
        }
    }

    @Test
    void convertTimezoneReadsTheValueInUtcWhenNoSourceZoneIsGiven() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("2008-08-20 23:23:54", text(statement, "CONVERT_TIMEZONE('PST', '2008-08-21 07:23:54')"));
            // An abbreviation is a fixed offset, a name follows daylight saving time.
            assertEquals("2008-08-24 01:36:12",
                    text(statement, "CONVERT_TIMEZONE('PST', TIMESTAMP '2008-08-24 09:36:12')"));
            assertEquals("2008-08-24 02:36:12",
                    text(statement, "CONVERT_TIMEZONE('US/Pacific', TIMESTAMP '2008-08-24 09:36:12')"));
            assertEquals("2013-02-01 03:00:00",
                    text(statement, "CONVERT_TIMEZONE('America/New_York', '2013-02-01 08:00:00')"));
            assertEquals("2013-06-01 04:00:00",
                    text(statement, "CONVERT_TIMEZONE('America/New_York', '2013-06-01 08:00:00')"));
            assertEquals("timestamp without time zone",
                    text(statement, "pg_typeof(CONVERT_TIMEZONE('PST', '2008-08-21 07:23:54'))"));
            assertNull(text(statement, "CONVERT_TIMEZONE('PST', NULL::timestamp)"));
            assertEquals("2008-08-20 23:23:54", text(statement, "CONVERT_TIMEZONE('PST', '2008-08-21 07:23:54'::varchar)"));
        }
    }

    @Test
    void convertTimezoneReadsATimestampWithTimeZoneInTheSessionTimeZone() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("SET timezone TO 'America/Sao_Paulo'");

            // A TIMESTAMPTZ converts to a TIMESTAMP in the session time zone, 03:00 here, which is then read in UTC.
            assertEquals("2020-05-31 20:00:00",
                    text(statement, "CONVERT_TIMEZONE('US/Pacific', TIMESTAMPTZ '2020-06-01 03:00:00-03')"));
            assertEquals("2020-05-31 20:00:00",
                    text(statement, "CONVERT_TIMEZONE('US/Pacific', TIMESTAMPTZ '2020-06-01 06:00:00+00')"));
            // Midnight in UTC is 21:00 the day before in Sao Paulo, which is then read in EST.
            assertEquals("2020-05-31 18:00:00",
                    text(statement, "CONVERT_TIMEZONE('EST', 'PST', TIMESTAMPTZ '2020-06-01 00:00:00+00')"));
            // A literal, a TIMESTAMP and a DATE are read as written, not in the session time zone.
            assertEquals("2008-08-20 23:23:54", text(statement, "CONVERT_TIMEZONE('PST', '2008-08-21 07:23:54')"));
            assertEquals("2008-03-05 09:25:29", text(statement, "CONVERT_TIMEZONE('EST', 'PST', '20080305 12:25:29')"));
            assertEquals("2020-05-31 17:00:00",
                    text(statement, "CONVERT_TIMEZONE('US/Pacific', TIMESTAMP '2020-06-01 00:00:00')"));
            assertEquals("2020-05-31 17:00:00", text(statement, "CONVERT_TIMEZONE('US/Pacific', DATE '2020-06-01')"));
            assertEquals("2020-05-31 17:00:00", text(statement, "CONVERT_TIMEZONE('UTC', 'US/Pacific', DATE '2020-06-01')"));
        }
    }

    @Test
    void convertTimezoneConvertsBetweenTwoZonesGivenAsNamesAbbreviationsOrPosixOffsets() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("2008-03-05 09:25:29", text(statement, "CONVERT_TIMEZONE('EST', 'PST', '20080305 12:25:29')"));
            assertEquals("2014-05-17 10:00:00",
                    text(statement, "CONVERT_TIMEZONE('GMT', 'NEWZONE +2', '2014-05-17 12:00:00')"));
            assertEquals("2014-05-17 14:15:00",
                    text(statement, "CONVERT_TIMEZONE('GMT', 'NEWZONE-2:15', '2014-05-17 12:00:00')"));
            assertEquals("2014-05-17 10:00:00",
                    text(statement, "CONVERT_TIMEZONE('GMT', 'America/Los_Angeles+2', '2014-05-17 12:00:00')"));
            assertEquals("2014-05-17 10:00:00", text(statement, "CONVERT_TIMEZONE('GMT', 'GMT+2', '2014-05-17 12:00:00')"));
            assertEquals("2020-05-31 17:00:00", text(statement, "CONVERT_TIMEZONE('UTC', 'US/Pacific', DATE '2020-06-01')"));
            assertEquals("2020-05-31 17:00:00",
                    text(statement, "CONVERT_TIMEZONE('US/Pacific', TIMESTAMPTZ '2020-06-01 00:00:00+00')"));
        }
    }

    @Test
    void aDateIsReadAsWrittenWhereTheSessionTimeZoneSkipsItsMidnight() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            // Daylight saving time started at midnight on 2018-11-04 in Sao Paulo, so that day starts at 01:00 there.
            statement.execute("SET timezone TO 'America/Sao_Paulo'");
            assertEquals("2018-12-04 00:00:00", text(statement, "ADD_MONTHS(DATE '2018-11-04', 1)"));
            assertEquals("true", text(statement, "MONTHS_BETWEEN(DATE '2018-11-04', DATE '2018-10-05')"
                    + " = MONTHS_BETWEEN(TIMESTAMP '2018-11-04 00:00:00', TIMESTAMP '2018-10-05 00:00:00')"));
            assertEquals("2018-11-30", text(statement, "LAST_DAY(DATE '2018-11-04')"));
            assertEquals("2018", text(statement, "DATE_PART_YEAR(DATE '2018-11-04')"));

            // Samoa skipped the whole of 2011-12-30 when it crossed the date line.
            statement.execute("SET timezone TO 'Pacific/Apia'");
            assertEquals("2011-12-30", text(statement, "TRUNC(DATE '2011-12-30')"));
            assertEquals("2011-12-31", text(statement, "NEXT_DAY(DATE '2011-12-30', 'Saturday')"));
        }
    }

    @Test
    void lastDayIsTheDateThatEndsTheMonth() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("2014-01-31", text(statement, "LAST_DAY('2014-01-15')"));
            assertEquals("2024-02-29", text(statement, "LAST_DAY(DATE '2024-02-10')"));
            assertEquals("2023-02-28", text(statement, "LAST_DAY(TIMESTAMP '2023-02-10 23:59:59')"));
            assertEquals("2023-12-31", text(statement, "LAST_DAY(TIMESTAMPTZ '2023-12-31 23:59:59+00')"));
            assertEquals("date", text(statement, "pg_typeof(LAST_DAY(GETDATE()))"));
            assertNull(text(statement, "LAST_DAY(NULL::date)"));
        }
    }

    @Test
    void addMonthsKeepsTheLastDayOfAMonthTheLastDay() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("2008-02-01 05:07:30", text(statement, "ADD_MONTHS('2008-01-01 05:07:30', 1)"));
            assertEquals("2008-04-30 00:00:00", text(statement, "ADD_MONTHS('2008-03-31', 1)"));
            assertEquals("2008-05-31 00:00:00", text(statement, "ADD_MONTHS('2008-04-30', 1)"));
            assertEquals("2008-03-31 00:00:00", text(statement, "ADD_MONTHS(DATE '2008-02-29', 1)"));
            // A shorter result month ends the value on its last day; a negative count goes back.
            assertEquals("2008-02-29 00:00:00", text(statement, "ADD_MONTHS(DATE '2008-01-30', 1)"));
            assertEquals("2008-02-29 10:11:12.5", text(statement, "ADD_MONTHS(TIMESTAMP '2008-05-31 10:11:12.5', -3)"));
            assertEquals("2010-02-15 00:00:00", text(statement, "ADD_MONTHS(DATE '2008-12-15', 14)"));
            assertEquals("2009-01-01", text(statement, "TRUNC(ADD_MONTHS(DATE '2008-01-01', 12))"));
            assertEquals("timestamp without time zone", text(statement, "pg_typeof(ADD_MONTHS(DATE '2008-01-01', 12))"));
        }
    }

    @Test
    void monthsBetweenCountsWholeMonthsAndAFractionOfA31DayMonth() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("-2", text(statement, "MONTHS_BETWEEN('1969-01-18', '1969-03-18')"));
            assertEquals("0", text(statement, "MONTHS_BETWEEN('1969-01-18', '1969-01-18')"));
            assertEquals("11.12", text(statement,
                    "round(MONTHS_BETWEEN(TIMESTAMP '2008-12-25 15:00:00', TIMESTAMP '2008-01-21 19:30:00')::numeric, 2)"));
            assertEquals("10.94", text(statement,
                    "round(MONTHS_BETWEEN(TIMESTAMP '2008-12-01 19:30:00', TIMESTAMP '2008-01-03 15:00:00')::numeric, 2)"));
            assertEquals("11.35", text(statement,
                    "round(MONTHS_BETWEEN(TIMESTAMP '2008-12-19 19:00:00', TIMESTAMP '2008-01-08 19:30:00')::numeric, 2)"));
            // The same day of the month, or the last day of both, is a whole number whatever the time of day.
            assertEquals("1", text(statement,
                    "MONTHS_BETWEEN(TIMESTAMP '2014-02-15 23:00:00', TIMESTAMP '2014-01-15 01:00:00')"));
            assertEquals("1", text(statement, "MONTHS_BETWEEN(DATE '2014-09-30', DATE '2014-08-31')"));
            // There is no year zero, so 1 BC to 1 AD is twelve months.
            assertEquals("12", text(statement, "MONTHS_BETWEEN(TIMESTAMP '0001-01-01', TIMESTAMP '0001-01-01 BC')"));
            assertEquals("double precision", text(statement, "pg_typeof(MONTHS_BETWEEN(DATE '2014-09-30', DATE '2014-08-31'))"));
            assertNull(text(statement, "MONTHS_BETWEEN(NULL::date, DATE '2014-08-31')"));
        }
    }

    @Test
    void nextDayIsTheFirstSuchDayOfTheWeekAfterTheDate() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("2014-08-26", text(statement, "NEXT_DAY('2014-08-20', 'Tuesday')"));
            assertEquals("2008-01-08", text(statement, "NEXT_DAY(TIMESTAMP '2008-01-01 05:54:44', 'Tue')"));
            assertEquals("2008-07-07", text(statement, "NEXT_DAY(DATE '2008-07-06', 'Monday')"));
            // The same day of the week is a week later.
            assertEquals("2008-07-14", text(statement, "NEXT_DAY(DATE '2008-07-07', 'MONDAY')"));

            // 2024-01-01 is a Monday.
            assertNextDay(statement, "2024-01-07", List.of("Su", "Sun", "Sunday"));
            assertNextDay(statement, "2024-01-08", List.of("M", "Mo", "Mon", "Monday"));
            assertNextDay(statement, "2024-01-02", List.of("Tu", "Tue", "Tues", "Tuesday"));
            assertNextDay(statement, "2024-01-03", List.of("W", "We", "Wed", "Wednesday"));
            assertNextDay(statement, "2024-01-04", List.of("Th", "Thu", "Thurs", "Thursday"));
            assertNextDay(statement, "2024-01-05", List.of("F", "Fr", "Fri", "Friday"));
            assertNextDay(statement, "2024-01-06", List.of("Sa", "Sat", "Saturday"));

            SQLException day = assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT NEXT_DAY('2014-08-20', 'Someday')"));
            assertEquals("22023", day.getSQLState());
        }
    }

    private static void assertNextDay(Statement statement, String expected, List<String> days) throws SQLException {
        for (String day : days) {
            assertEquals(expected, text(statement, "NEXT_DAY(DATE '2024-01-01', '" + day + "')"), day);
        }
    }

    @Test
    void datePartYearIsTheYearOfADate() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("2022", text(statement, "DATE_PART_YEAR(DATE '20220502 04:05:06.789')"));
            assertEquals("2008", text(statement, "DATE_PART_YEAR('2008-01-01')"));
            assertEquals("2011", text(statement, "DATE_PART_YEAR(TIMESTAMP '2011-07-21 10:32:38')"));
            assertEquals("integer", text(statement, "pg_typeof(DATE_PART_YEAR(DATE '2008-01-01'))"));
        }
    }

    @Test
    void datePartTakesTheDatepartsOfTheDocumentation() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            String ts = "TIMESTAMP '20230104 04:05:06.789'";
            assertEquals("5", text(statement, "DATE_PART(minute, " + ts + ")"));
            assertEquals("6.789", text(statement, "DATE_PART(sec, " + ts + ")"));
            assertEquals("789", text(statement, "DATE_PART(ms, " + ts + ")"));
            assertEquals("789000", text(statement, "DATE_PART(microsecond, " + ts + ")"));
            assertEquals("3.189717", text(statement, "DATE_PART(sec, TIMESTAMP '2008-01-01 11:10:03.189717')"));
            String may = "TIMESTAMP '20220502 04:05:06.789'";
            assertEquals("18", text(statement, "DATE_PART(week, " + may + ")"));
            assertEquals("2", text(statement, "DATE_PART(day, " + may + ")"));
            assertEquals("1", text(statement, "DATE_PART(dayofweek, " + may + ")"));
            assertEquals("21", text(statement, "DATE_PART(century, " + may + ")"));
            assertEquals("3", text(statement, "DATE_PART(millennium, " + may + ")"));
            assertEquals("2", text(statement, "DATE_PART(qtr, " + may + ")"));
            assertEquals("122", text(statement, "DATE_PART(yearday, " + may + ")"));
            assertEquals("5", text(statement, "DATE_PART(month, DATE '20220502')"));
            assertEquals("25", text(statement, "DATE_PART(w, TIMESTAMP '2008-06-17 09:44:54')"));
            assertEquals("0", text(statement, "DATE_PART(dw, DATE '2022-05-01')"));
            assertEquals("6", text(statement, "PGDATE_PART('weekday', DATE '2022-05-07')"));
            assertEquals("200,201,202", text(statement, "DATE_PART(decade, DATE '1999-12-31') || ',' || "
                    + "DATE_PART(dec, DATE '2000-01-01') || ',' || DATE_PART(decs, DATE '2010-01-01')"));
            assertEquals("1640995200", text(statement, "DATE_PART(epoch, TIMESTAMP '2022-01-01')"));
            assertEquals("double precision", text(statement, "pg_typeof(DATE_PART(year, " + ts + "))"));
        }
    }

    @Test
    void datePartReadsEveryTypeAndRejectsAnUnknownDatepart() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("SET TIME ZONE 'America/New_York'");
            assertEquals("23", text(statement, "DATE_PART(hour, TIMESTAMPTZ '2022-01-02 04:30:00+00')"));
            assertEquals("1", text(statement, "DATE_PART(d, TIMESTAMPTZ '2022-01-02 04:30:00+00')"));
            assertEquals("-5", text(statement, "DATE_PART(timezone_hour, TIMESTAMPTZ '2022-01-02 04:30:00+00')"));
            assertEquals("4", text(statement, "DATE_PART(hour, '2022-01-02 04:30:00')"));
            assertEquals("4", text(statement, "DATE_PART(hour, '2022-01-02 04:30:00'::varchar)"));
            assertEquals("30", text(statement, "DATE_PART(m, TIME '04:30:00')"));
            assertEquals("4", text(statement, "DATE_PART(h, TIMETZ '04:30:00+00')"));
            assertEquals("3", text(statement, "DATE_PART(days, INTERVAL '3 days')"));
            assertNull(text(statement, "DATE_PART(year, NULL::timestamp)"));
            SQLException unknown = assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT DATE_PART('fortnight', DATE '2022-01-02')"));
            assertEquals("0A000", unknown.getSQLState());
            SQLException bareUnknown = assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT DATE_PART(isodow, DATE '2022-01-02')"));
            assertEquals("0A000", bareUnknown.getSQLState());
        }
    }

    @Test
    void anUnaliasedDatePartColumnIsNamedPgdatePart() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE ev AS SELECT 1 AS id, TIMESTAMP '2022-05-02 04:05:06' AS ts "
                    + "UNION ALL SELECT 2, TIMESTAMP '2023-05-02 04:05:06'");
            for (String sql : List.of(
                    "SELECT date_part(year, ts) FROM ev WHERE date_part(year, ts) = 2022",
                    "SELECT DATE_PART('year', ts) FROM ev GROUP BY DATE_PART('year', ts) ORDER BY DATE_PART('year', ts)",
                    "SELECT date_part(year, ts) FROM ev QUALIFY ROW_NUMBER() OVER (ORDER BY id) = 1")) {
                try (ResultSet rows = statement.executeQuery(sql)) {
                    assertEquals("pgdate_part", rows.getMetaData().getColumnName(1), sql);
                    assertTrue(rows.next(), sql);
                    assertEquals(2022.0, rows.getDouble(1), sql);
                }
            }
            statement.execute("CREATE TABLE years AS SELECT id, date_part(year, ts) FROM ev");
            assertEquals("2023", text(statement, "(SELECT pgdate_part FROM years WHERE id = 2)"));
        }
    }

    @Test
    void truncOfATimestampIsItsDateAndLeavesTheNumericTruncAlone() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("2011-07-21", text(statement, "TRUNC(TIMESTAMP '2011-07-21 10:32:38.248109')"));
            assertEquals("date", text(statement, "pg_typeof(TRUNC(TIMESTAMP '2011-07-21 10:32:38.248109'))"));
            assertEquals("2011-07-21 00:00:00",
                    text(statement, "CAST((TRUNC(TIMESTAMP '2011-07-21 10:32:38.248109')) AS TIMESTAMP)"));
            assertEquals("2011-07-21", text(statement, "TRUNC(TIMESTAMPTZ '2011-07-21 10:32:38+00')"));
            assertEquals("1", text(statement, "TRUNC(1.75)"));
            assertEquals("1.75", text(statement, "TRUNC(1.759, 2)"));
        }
    }
}
