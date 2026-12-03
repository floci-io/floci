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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    private Map<String, Object> row(String trinoSql) {
        return duck.query(TrinoSqlCompatibility.translate(trinoSql), TrinoSqlCompatibility.FUNCTION_MACROS).getFirst();
    }

    @Test
    void fromIso8601TimestampReadsADateTimeWithAnOffsetAsThatInstant() {
        Map<String, Object> row = row("SELECT "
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
        Map<String, Object> row = row("SELECT "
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
        Map<String, Object> row = row("SELECT "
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
        Map<String, Object> row = row("SELECT "
                + "from_iso8601_timestamp('2026-12-02T08:22:50.946123Z') = from_iso8601_timestamp('2026-12-02T08:22:50.946Z') AS micros, "
                + "from_iso8601_timestamp('2026-12-02T08:22:50.9469Z') = from_iso8601_timestamp('2026-12-02T08:22:50.946Z') AS not_rounded, "
                + "from_iso8601_timestamp('1969-12-31T23:59:59.9995Z') = from_iso8601_timestamp('1969-12-31T23:59:59.999Z') AS before_epoch, "
                + "CAST(from_iso8601_timestamp('2026-12-02T17:22:50.946123+09:00') AS VARCHAR) AS text");

        assertEquals(true, row.get("micros"));
        assertEquals(true, row.get("not_rounded"));
        assertEquals(true, row.get("before_epoch"));
        assertEquals("2026-12-02 08:22:50.946+00", row.get("text"));
    }

    @Test
    void fromIso8601TimestampIsNullForANullArgument() {
        assertNull(row("SELECT from_iso8601_timestamp(NULL) AS t").get("t"));
    }

    @Test
    void fromIso8601TimestampRejectsATextThatIsNotATimestamp() {
        assertThrows(RuntimeException.class, () -> row("SELECT from_iso8601_timestamp('not a timestamp') AS t"));
    }

    @Test
    void fromIso8601TimestampComparesAVarcharColumnWithABoundOfAnotherOffset() {
        List<Map<String, Object>> rows = duck.query(TrinoSqlCompatibility.translate(
                "SELECT id FROM (VALUES (1, '2026-12-01T14:59:59.999Z'), (2, '2026-12-01T15:00:00Z'), "
                        + "(3, '2026-12-02T08:22:50.946Z'), (4, '2026-12-02T15:00:00Z')) AS t(id, created_at) "
                        + "WHERE from_iso8601_timestamp(created_at) >= from_iso8601_timestamp('2026-12-02T00:00:00+09:00') "
                        + "AND from_iso8601_timestamp(created_at) < from_iso8601_timestamp('2026-12-03T00:00:00+09:00') "
                        + "ORDER BY id"),
                TrinoSqlCompatibility.FUNCTION_MACROS);

        assertEquals(List.of(2, 3), rows.stream().map(r -> ((Number) r.get("id")).intValue()).toList());
    }

    @Test
    void fromIso8601TimestampIsTypedTimestampWithTimeZone() {
        List<String> types = duck.query("DESCRIBE " + TrinoSqlCompatibility.translate(
                        "SELECT from_iso8601_timestamp('2026-12-02T08:22:50Z') AS t"), TrinoSqlCompatibility.FUNCTION_MACROS)
                .stream()
                .map(column -> AthenaService.athenaType(String.valueOf(column.get("column_type"))))
                .toList();

        assertEquals(List.of("timestamp with time zone"), types);
    }
}
