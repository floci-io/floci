package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftAggregateSqlRewriterTest {

    private static final String ITEM = ")::floci_internal.listagg_item)";

    @Test
    void rewritesPlainListaggIntoStringAgg() {
        assertEquals("SELECT floci_internal.listagg(string_agg(NULLIF((a)::text, ''), NULL::text)) FROM t",
                rewrite("SELECT LISTAGG(a) FROM t"));
        assertEquals("SELECT floci_internal.listagg(string_agg(NULLIF((a)::text, ''), (', ')::text)) FROM t",
                rewrite("SELECT pg_catalog.listagg(ALL a, ', ') FROM t"));
        assertEquals("SELECT floci_internal.listagg(string_agg(NULLIF((a)::text, ''), (',')::text "
                        + "ORDER BY b DESC NULLS LAST, f(c, 1))) FROM t",
                rewrite("SELECT LISTAGG(a, ',') WITHIN GROUP (ORDER BY b DESC NULLS LAST, f(c, 1)) FROM t"));
    }

    @Test
    void rewritesDistinctListaggIntoTheHelperAggregate() {
        assertEquals("SELECT floci_internal.listagg(ROW((a), (', '), true, '{}', '{}'" + ITEM + " FROM t",
                rewrite("SELECT LISTAGG(DISTINCT a, ', ') FROM t"));
    }

    @Test
    void onlyAStringOrParameterDelimiterGoesToStringAgg() {
        for (String delimiter : new String[] {"', '", "$1", " $12 "}) {
            assertTrue(rewrite("SELECT LISTAGG(a," + delimiter + ") FROM t").contains("string_agg("), delimiter);
        }
        assertEquals("SELECT floci_internal.listagg(ROW((a), (d), false, '{}', '{}'" + ITEM + " FROM t",
                rewrite("SELECT LISTAGG(a, d) FROM t"));
        assertEquals("SELECT floci_internal.listagg(ROW((a), (CHR(10)), false, '{}', '{}'" + ITEM + " FROM t",
                rewrite("SELECT LISTAGG(a, CHR(10)) FROM t"));
    }

    @Test
    void rewritesWithinGroupAndKeepsTheOverClause() {
        assertEquals("SELECT floci_internal.listagg(ROW((a), (','), false, "
                        + "ARRAY[floci_internal.listagg_key(b), floci_internal.listagg_key(f(c, 1))], ARRAY[true, false]"
                        + ITEM + " OVER (PARTITION BY d) FROM t",
                rewrite("SELECT LISTAGG(a, ',') WITHIN GROUP (ORDER BY b DESC, f(c, 1) ASC) OVER (PARTITION BY d) FROM t"));
    }

    @Test
    void onlyANullPlacementThatIsNotTheDefaultGetsAKeyOfItsOwn() {
        String plain = "SELECT floci_internal.listagg(ROW((a), NULL, true, ARRAY[floci_internal.listagg_key(b)], ARRAY[";
        assertEquals(plain + "false]" + ITEM,
                rewrite("SELECT LISTAGG(DISTINCT a) WITHIN GROUP (ORDER BY b NULLS LAST)"));
        assertEquals(plain + "true]" + ITEM,
                rewrite("SELECT LISTAGG(DISTINCT a) WITHIN GROUP (ORDER BY b DESC NULLS FIRST)"));

        String placed = "SELECT floci_internal.listagg(ROW((a), NULL, true, "
                + "ARRAY[floci_internal.listagg_key((b) IS NULL), floci_internal.listagg_key(b)], ARRAY[";
        assertEquals(placed + "true, false]" + ITEM,
                rewrite("SELECT LISTAGG(DISTINCT a) WITHIN GROUP (ORDER BY b NULLS FIRST)"));
        assertEquals(placed + "false, true]" + ITEM,
                rewrite("SELECT LISTAGG(DISTINCT a) WITHIN GROUP (ORDER BY b DESC NULLS LAST)"));
    }

    @Test
    void rewritesRatioToReportWithItsWindow() {
        assertEquals("SELECT floci_internal.ratio_to_report((q)::float8, SUM((q)::float8) OVER (PARTITION BY s)) FROM t",
                rewrite("SELECT RATIO_TO_REPORT(q) OVER (PARTITION BY s) FROM t"));
        assertEquals("SELECT floci_internal.ratio_to_report((SUM(q))::float8, SUM((SUM(q))::float8) over()) FROM t",
                rewrite("SELECT ratio_to_report(SUM(q)) over() FROM t"));
        assertEquals("SELECT floci_internal.ratio_to_report((q)::float8, SUM((q)::float8) OVER w) FROM t WINDOW w AS ()",
                rewrite("SELECT RATIO_TO_REPORT(q) OVER w FROM t WINDOW w AS ()"));
    }

    @Test
    void anArgumentThatOnlyMentionsRatioToReportIsRewritten() {
        for (String argument : new String[] {"ratio_to_report_amount", "t.ratio_to_report", "\"ratio_to_report\"",
                "CASE a WHEN 'ratio_to_report(' THEN 1 END", "a /* ratio_to_report(a) */"}) {
            assertEquals("SELECT floci_internal.ratio_to_report((" + argument + ")::float8, SUM((" + argument
                    + ")::float8) OVER ()) FROM t", rewrite("SELECT RATIO_TO_REPORT(" + argument + ") OVER () FROM t"));
        }
    }

    @Test
    void aRandomRatioIsWrittenOnce() {
        assertEquals("SELECT (floci_internal.ratio_to_report((q * RANDOM())::float8) OVER (PARTITION BY s))"
                        + "[row_number() OVER (PARTITION BY s)] FROM t",
                rewrite("SELECT RATIO_TO_REPORT(q * RANDOM()) OVER (PARTITION BY s) FROM t"));
        assertEquals("SELECT floci_internal.ratio_to_report((random)::float8, SUM((random)::float8) OVER ()) FROM t",
                rewrite("SELECT RATIO_TO_REPORT(random) OVER () FROM t"));
    }

    @Test
    void countsAnApproximateCountExactly() {
        assertEquals("SELECT COUNT(DISTINCT a), count (distinct b) FROM t",
                rewrite("SELECT APPROXIMATE COUNT(DISTINCT a), approximate  count (distinct b) FROM t"));
    }

    @Test
    void rewritesNestedCallsAndRoutineBodies() {
        assertEquals("SELECT COALESCE(floci_internal.listagg(string_agg(NULLIF((COALESCE(a, b))::text, ''), "
                        + "NULL::text)), '-')",
                RedshiftSqlInterceptor.rewrite("SELECT NVL(LISTAGG(NVL(a, b)), '-')"));
        assertEquals("SELECT floci_internal.listagg(string_agg(NULLIF(((SELECT floci_internal.listagg(string_agg("
                        + "NULLIF((b)::text, ''), NULL::text)) FROM u))::text, ''), NULL::text))",
                rewrite("SELECT LISTAGG((SELECT LISTAGG(b) FROM u))"));
        assertEquals("CREATE PROCEDURE p() AS $$ BEGIN PERFORM COUNT(DISTINCT a) FROM t; END; $$ LANGUAGE plpgsql",
                rewrite("CREATE PROCEDURE p() AS $$ BEGIN PERFORM APPROXIMATE COUNT(DISTINCT a) FROM t; END; $$ "
                        + "LANGUAGE plpgsql"));
    }

    @Test
    void aRewrittenStatementIsNotRewrittenAgain() {
        String once = rewrite("SELECT LISTAGG(a, ',') WITHIN GROUP (ORDER BY b), "
                + "RATIO_TO_REPORT(q) OVER (), LISTAGG(DISTINCT a) FROM t");
        assertEquals(once, rewrite(once));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 'LISTAGG(a)', \"listagg\"(a), s.listagg(a) -- RATIO_TO_REPORT(a) OVER ()",
            "CREATE FUNCTION listagg(a int) RETURNS int AS 'SELECT 1' LANGUAGE sql",
            "WITH a AS (SELECT 1), listagg (z) AS (SELECT 2) SELECT z FROM listagg",
            "SELECT LISTAGG(), LISTAGG(a, b, c), LISTAGG(DISTINCT)",
            "SELECT LISTAGG(a) WITHIN GROUP (b)",
            "SELECT LISTAGG(a) WITHIN GROUP (ORDER BY DESC)",
            "SELECT RATIO_TO_REPORT(a) FROM t",
            "SELECT RATIO_TO_REPORT(a) OVER (PARTITION BY b",
            "SELECT RATIO_TO_REPORT(RATIO_TO_REPORT(a)) OVER ()",
            "SELECT APPROXIMATE COUNT(a), approximate FROM t",
            "SELECT listagg, approximate FROM t"})
    void leavesOtherSqlAsWritten(String sql) {
        assertEquals(sql, rewrite(sql));
    }

    @Test
    void deeplyNestedCallsAreHandledWithoutOverflow() {
        String sql = "SELECT " + "LISTAGG(".repeat(2000) + "a" + ")".repeat(2000);
        assertTrue(rewrite(sql).contains("floci_internal.listagg("));
    }

    private static String rewrite(String sql) {
        return RedshiftAggregateSqlRewriter.rewrite(sql);
    }
}
