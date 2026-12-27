package io.floci.aws.services.athena;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link TrinoSqlCompatibility#translate} does, in a statement that names a zone, to a comparison with a
 * subquery's rows and to the default of a {@code lag} or a {@code lead}: floci-duck has no cast to a zone's type
 * from DuckDB's zoned type or from another zone's, which DuckDB would otherwise plan for both.
 */
class TrinoSqlZonedComparisonTest {

    /** A column that makes a statement name a zone, as written and as translated. */
    private static final String ZONE = "with_timezone(ts, 'Asia/Tokyo') AS z";
    private static final String ZONED = "CAST(with_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo) AS z";

    @Test
    void theValueComparedWithASubquerysRowsIsGivenAsItsInstant() {
        assertEquals("SELECT floci_instant(z) IN (SELECT b FROM u), floci_instant(z) NOT IN (SELECT b FROM u), "
                        + "floci_instant(z) = ANY (SELECT b FROM u), floci_instant(z) >= ALL (SELECT b FROM u), "
                        + "floci_instant(z) <> SOME (SELECT b FROM u), floci_instant(z) != any(SELECT b FROM u), "
                        + "floci_instant(z) < ALL (SELECT b FROM u) FROM (SELECT " + ZONED + " FROM t)",
                translate("SELECT z IN (SELECT b FROM u), z NOT IN (SELECT b FROM u), z = ANY (SELECT b FROM u), "
                        + "z >= ALL (SELECT b FROM u), z <> SOME (SELECT b FROM u), z != any(SELECT b FROM u), "
                        + "z < ALL (SELECT b FROM u) FROM (SELECT " + ZONE + " FROM t)"));
    }

    @Test
    void aSubqueryIsAQueryInAnyNumberOfParenthesesAValuesListOrATable() {
        assertEquals("SELECT floci_instant(z) IN (SELECT b FROM u UNION SELECT c FROM v), "
                        + "floci_instant(z) IN ((SELECT b FROM u) UNION ALL (SELECT c FROM v)), "
                        + "floci_instant(z) in\n( /* rows */ WITH w AS (SELECT b FROM u) SELECT b FROM w), "
                        + "floci_instant(z) IN (VALUES (b)), floci_instant(z) IN (TABLE u) FROM (SELECT " + ZONED + " FROM t)",
                translate("SELECT z IN (SELECT b FROM u UNION SELECT c FROM v), "
                        + "z IN ((SELECT b FROM u) UNION ALL (SELECT c FROM v)), "
                        + "z in\n( /* rows */ WITH w AS (SELECT b FROM u) SELECT b FROM w), "
                        + "z IN (VALUES (b)), z IN (TABLE u) FROM (SELECT " + ZONE + " FROM t)"));
    }

    @Test
    void theValueIsTheOneOperandBeforeTheComparison() {
        assertEquals("SELECT floci_instant(t.z) IN (SELECT b FROM u), floci_instant(max(z) OVER (PARTITION BY k)) "
                        + "IN (SELECT b FROM u), floci_instant(CASE WHEN k = 1 THEN z END) = ANY (SELECT b FROM u), "
                        + "(floci_instant(z)) IN (SELECT b FROM u), floci_instant(zs[1]) IN (SELECT b FROM u), "
                        + "floci_instant((SELECT max(z) FROM t)) IN (SELECT b FROM u), "
                        + "floci_instant(coalesce(z, y)) IN (SELECT b FROM u) FROM (SELECT " + ZONED + " FROM t) AS t "
                        + "WHERE k = 1 AND floci_instant(z) IN (SELECT b FROM u) OR NOT floci_instant(z) IN (SELECT b FROM u) "
                        + "GROUP BY k HAVING floci_instant(max(z)) IN (SELECT b FROM u)",
                translate("SELECT t.z IN (SELECT b FROM u), max(z) OVER (PARTITION BY k) IN (SELECT b FROM u), "
                        + "CASE WHEN k = 1 THEN z END = ANY (SELECT b FROM u), (z) IN (SELECT b FROM u), "
                        + "zs[1] IN (SELECT b FROM u), (SELECT max(z) FROM t) IN (SELECT b FROM u), "
                        + "coalesce(z, y) IN (SELECT b FROM u) FROM (SELECT " + ZONE + " FROM t) AS t "
                        + "WHERE k = 1 AND z IN (SELECT b FROM u) OR NOT z IN (SELECT b FROM u) "
                        + "GROUP BY k HAVING max(z) IN (SELECT b FROM u)"));
    }

    @Test
    void aValueMovedToAZoneIsGivenAsItsInstantToo() {
        assertEquals("SELECT floci_instant(CAST(floci_at_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo)) "
                        + "IN (SELECT b FROM u), floci_instant(CAST(with_timezone(ts, 'Asia/Tokyo') AS tstz_Asia_sTokyo)) "
                        + "NOT IN (SELECT b FROM u) FROM t",
                translate("SELECT ts AT TIME ZONE 'Asia/Tokyo' IN (SELECT b FROM u), "
                        + "with_timezone(ts, 'Asia/Tokyo') NOT IN (SELECT b FROM u) FROM t"));
    }

    @Test
    void aSumThatKeepsTheZoneIsGivenAsItsInstant() {
        assertEquals("SELECT floci_instant(floci_plus(z, -INTERVAL '1' DAY)) IN (SELECT b FROM u), "
                        + "floci_instant(floci_plus_months(z, INTERVAL '1' MONTH)) > ALL (SELECT b FROM u) "
                        + "FROM (SELECT " + ZONED + " FROM t)",
                translate("SELECT z - INTERVAL '1' DAY IN (SELECT b FROM u), "
                        + "z + INTERVAL '1' MONTH > ALL (SELECT b FROM u) FROM (SELECT " + ZONE + " FROM t)"));
    }

    /** A value of a computed zone is carried with its zone, and a comparison takes its instant. */
    @Test
    void aValueThatCarriesItsZoneIsGivenAsItsInstant() {
        String rest = " FROM (SELECT " + ZONE + " FROM t)";

        assertEquals("SELECT floci_instant(floci_zoned_instant(floci_zoned_at(ts, zone))) IN (SELECT b FROM u)"
                        + rest.replace(ZONE, ZONED),
                translate("SELECT ts AT TIME ZONE zone IN (SELECT b FROM u)" + rest));
    }

    @Test
    void aRowIsGivenFieldByField() {
        assertEquals("SELECT (floci_instant(z), floci_instant(n)) IN (SELECT b, n FROM u), "
                        + "ROW(floci_instant(z), floci_instant(f(n, 1))) NOT IN (SELECT b, n FROM u), "
                        + "row (floci_instant(z), NULL, (floci_instant(a), floci_instant(b))) = ANY (SELECT b, n, r FROM u) "
                        + "FROM (SELECT " + ZONED + " FROM t)",
                translate("SELECT (z, n) IN (SELECT b, n FROM u), ROW(z, f(n, 1)) NOT IN (SELECT b, n FROM u), "
                        + "row (z, NULL, (a, b)) = ANY (SELECT b, n, r FROM u) FROM (SELECT " + ZONE + " FROM t)"));
    }

    /** Each of these runs as written: a value list, a NULL, a literal, and a sum that keeps no zone. */
    @Test
    void whatNeedsNoInstantStaysAsWritten() {
        for (String comparison : List.of("z IN (a, b)", "z IN ('a')", "NULL IN (SELECT b FROM u)",
                "(NULL) NOT IN (SELECT b FROM u)", "5 IN (SELECT b FROM u)", "'a' = ANY (SELECT b FROM u)",
                "z - n IN (SELECT b FROM u)", "n + 1 > ALL (SELECT b FROM u)",
                "a || b IN (SELECT b FROM u)", "z = any_value(b)", "EXISTS (SELECT b FROM u)",
                "'z IN (SELECT b FROM u)'", "\"in\" (SELECT 1)", "1 /* z IN (SELECT b FROM u) */")) {
            String rest = " FROM (SELECT " + ZONE + " FROM t)";

            assertEquals("SELECT " + comparison + rest.replace(ZONE, ZONED), translate("SELECT " + comparison + rest),
                    comparison);
        }
    }

    @Test
    void allAfterASetOperationOrASelectComparesNothing() {
        String sql = "SELECT " + ZONE + " FROM t UNION ALL (SELECT b FROM u) EXCEPT ALL (SELECT ALL (SELECT c) FROM v)";

        assertEquals(sql.replace(ZONE, ZONED), translate(sql));
    }

    /** A zone AT TIME ZONE names is not kept past 32 of them, but one a value is written with still is. */
    @Test
    void aStatementWithMoreZonesThanHaveCastsStillGivesTheInstant() {
        String moved = ZoneId.getAvailableZoneIds().stream().filter(zone -> zone.startsWith("Europe/")).sorted()
                .limit(33).map(zone -> "ts AT TIME ZONE '" + zone + "' IN (SELECT b FROM u)")
                .collect(Collectors.joining(", "));

        String translated = translate("SELECT z IN (SELECT b FROM u), " + moved + " FROM (SELECT " + ZONE + " FROM t)");

        assertTrue(translated.startsWith("SELECT floci_instant(z) IN (SELECT b FROM u), ts AT TIME ZONE "), translated);
        assertEquals(1, translated.split("floci_instant", -1).length - 1, translated);
    }

    @Test
    void theDefaultOfALagOrALeadIsGivenTheTypeOfItsValue() {
        assertEquals("SELECT lag(z, 1, floci_default(z, d)) OVER (ORDER BY k), "
                        + "LEAD (max(z),2, floci_default(max(z), (SELECT b FROM u))) OVER w, "
                        + "lag(n, 1, floci_default(n, NULL)) OVER w, "
                        + "lag(floci_date_trunc('day', z), 1, floci_default(floci_date_trunc('day', z), floci_date(d))) OVER w "
                        + "FROM (SELECT " + ZONED + " FROM t)",
                translate("SELECT lag(z, 1, d) OVER (ORDER BY k), LEAD (max(z),2, (SELECT b FROM u)) OVER w, "
                        + "lag(n, 1, NULL) OVER w, lag(date_trunc('day', z), 1, date(d)) OVER w "
                        + "FROM (SELECT " + ZONE + " FROM t)"));
    }

    /** A line comment runs to the end of its line, so no parenthesis that closes a call is written after one. */
    @Test
    void aCommentThatEndsAnArgumentStaysBehindTheCallThatTakesIt() {
        assertEquals("SELECT lag(i -- value\n, 1, floci_default(i, 0) -- fallback\n) OVER w, "
                        + "(floci_instant(z) -- instant\n, floci_instant(n) /* number */) IN (SELECT b, n FROM u), "
                        + "ROW(floci_instant(z), floci_instant(n) -- number\n) IN (SELECT b, n FROM u) "
                        + "FROM (SELECT " + ZONED + " FROM t)",
                translate("SELECT lag(i -- value\n, 1, 0 -- fallback\n) OVER w, "
                        + "(z -- instant\n, n /* number */) IN (SELECT b, n FROM u), "
                        + "ROW(z, n -- number\n) IN (SELECT b, n FROM u) FROM (SELECT " + ZONE + " FROM t)"));
    }

    @Test
    void aCommentBeforeTheFieldsOfARowHidesNoParenthesis() {
        for (String comment : List.of(" /* ( */ ", " /* (,) */ ", " -- (\n ")) {
            assertEquals("SELECT ROW" + comment + "(floci_instant(z), floci_instant(n)) IN (SELECT b, n FROM u) "
                            + "FROM (SELECT " + ZONED + " FROM t)",
                    translate("SELECT ROW" + comment + "(z, n) IN (SELECT b, n FROM u) FROM (SELECT " + ZONE + " FROM t)"));
        }
    }

    @Test
    void aRowInMoreParenthesesIsGivenFieldByFieldToo() {
        String rest = " FROM (SELECT " + ZONE + " FROM t)";

        assertEquals("SELECT ((floci_instant(z), floci_instant(n))) IN (SELECT b, n FROM u), "
                        + "( /* a, b */ (ROW(floci_instant(z), NULL)) -- (\n ) NOT IN (SELECT b, n FROM u), "
                        + "(NULL) IN (SELECT b FROM u)" + rest.replace(ZONE, ZONED),
                translate("SELECT ((z, n)) IN (SELECT b, n FROM u), "
                        + "( /* a, b */ (ROW(z, NULL)) -- (\n ) NOT IN (SELECT b, n FROM u), "
                        + "(NULL) IN (SELECT b FROM u)" + rest));
    }

    @Test
    void aLagOrALeadWithoutADefaultStaysAsWritten() {
        for (String call : List.of("lag(z) OVER w", "lead(z, 2) OVER w", "my_lag(z, 1, d)", "s.lag(z, 1, d)",
                "lag_time(z, 1, d)", "'lag(z, 1, d)'")) {
            String rest = " FROM (SELECT " + ZONE + " FROM t)";

            assertEquals("SELECT " + call + rest.replace(ZONE, ZONED), translate("SELECT " + call + rest), call);
        }
        String relation = "SELECT " + ZONE + " FROM t AS lag (a, b, c) JOIN u lead (d, e, f) ON a = d";
        assertEquals(relation.replace(ZONE, ZONED), translate(relation));
    }

    @Test
    void aStatementThatNamesNoZoneIsLeftAlone() {
        for (String sql : List.of("SELECT ts IN (SELECT b FROM u), (ts, n) NOT IN (SELECT b, n FROM u) FROM t",
                "SELECT ts = ANY (SELECT b FROM u), ts > ALL (SELECT b FROM u) FROM t",
                "SELECT lag(ts, 1, d) OVER (ORDER BY k), lead(n, 1, 0) OVER (ORDER BY k) FROM t",
                "SELECT with_timezone(ts, 'UTC') IN (SELECT b FROM u), with_timezone(ts, zone) IN (SELECT b FROM u) FROM t")) {
            assertEquals(sql, translate(sql));
            assertFalse(translate(sql).contains("floci_"), sql);
        }
    }

    private static String translate(String sql) {
        return TrinoSqlCompatibility.translate(sql);
    }
}
