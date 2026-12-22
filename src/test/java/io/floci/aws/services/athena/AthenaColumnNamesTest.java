package io.floci.aws.services.athena;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AthenaColumnNamesTest {

    @Test
    void anUnnamedColumnIsNamedAfterItsPositionAmongAllColumns() {
        assertNamed("SELECT count(*) AS \"_col0\" FROM t", "SELECT count(*) FROM t");
        assertNamed("SELECT region, sum(n) AS \"_col1\", max(n) AS top, 1 AS \"_col3\" FROM t GROUP BY region",
                "SELECT region, sum(n), max(n) AS top, 1 FROM t GROUP BY region");
        assertNamed("SELECT DISTINCT a + b AS \"_col0\" -- total\n FROM t", "SELECT DISTINCT a + b -- total\n FROM t");
        assertNamed("SELECT 1 AS \"_col0\"", "SELECT 1");
        assertNamed("SELECT 'x' AS \"_col0\" LIMIT 1", "SELECT 'x' LIMIT 1");
    }

    @Test
    void everyExpressionWithoutAnAliasIsUnnamed() {
        for (String expression : List.of("a AND b", "NOT b", "a IS NULL", "a IS DISTINCT FROM b", "a LIKE b",
                "x BETWEEN 1 AND y", "CASE WHEN a THEN b END", "current_date", "true", "null", "DATE '2026-01-01'",
                "ts AT TIME ZONE z", "INTERVAL '1' DAY", "INTERVAL -'1' DAY", "INTERVAL '1' YEAR TO MONTH",
                "row_number() OVER w", "count(*) FILTER (WHERE a)", "m['k']", "f(x).y", "CAST(a AS date)",
                "extract(year FROM ts)", "a * b", "(SELECT max(x) FROM u)", "(a)", "transform(a, x -> x + 1)")) {
            assertNamed("SELECT " + expression + " AS \"_col0\" FROM t", "SELECT " + expression + " FROM t");
        }
    }

    @Test
    void aColumnOrAnAliasKeepsItsName() {
        for (String item : List.of("a", "t.a", "\"db\".t.\"a b\"", "count(*) AS n", "count(*) n", "count(*) \"n\"",
                "a b", "1 one", "'x' label", "m['k'] v", "a AS day", "'1' day", "offset", "a limit",
                "CASE WHEN a THEN b END c", "t.limit")) {
            assertNamed("SELECT " + item + " FROM t", "SELECT " + item + " FROM t");
        }
    }

    @Test
    void theFirstSelectOfTheOutermostQueryNamesTheColumns() {
        assertNamed("SELECT 1 AS \"_col0\" UNION ALL SELECT 2", "SELECT 1 UNION ALL SELECT 2");
        assertNamed("(SELECT 1 AS \"_col0\") UNION ALL (SELECT 2)", "(SELECT 1) UNION ALL (SELECT 2)");
        assertNamed("WITH c AS (SELECT count(*) AS n FROM t) SELECT n + 1 AS \"_col0\" FROM c",
                "WITH c AS (SELECT count(*) AS n FROM t) SELECT n + 1 FROM c");
        assertNamed("SELECT x FROM (SELECT count(*), 1 AS x FROM t)", "SELECT x FROM (SELECT count(*), 1 AS x FROM t)");
    }

    @Test
    void aStatementWithoutASelectListOfItsOwnIsLeftAlone() {
        for (String sql : List.of("VALUES (1, 2)", "SHOW TABLES", "INSERT INTO t SELECT count(*) FROM u", "", "SELECT",
                "EXPLAIN SELECT 1")) {
            assertNamed(sql, sql);
        }
    }

    @Test
    void columnsAroundAStarAreNamedOnceTheEngineHasDescribedThem() {
        AthenaColumnNames.Named named = AthenaColumnNames.name("SELECT t.*, upper(a) FROM t");

        assertTrue(named.placeholders());
        assertEquals("SELECT t.*, upper(a) AS \"_col2\" FROM t",
                AthenaColumnNames.resolve(named.sql(), List.of("a", "b", "floci_unnamed_0")));
        assertFalse(AthenaColumnNames.name("SELECT *, upper(a) AS u FROM t").placeholders());
    }

    @Test
    void anUnnamedColumnOfASubqueryIsNamedByItsPlaceInTheStar() {
        AthenaColumnNames.Named named = AthenaColumnNames.name("SELECT * FROM a CROSS JOIN (SELECT count(*) FROM b)");

        assertTrue(named.placeholders());
        assertEquals("SELECT * FROM a CROSS JOIN (SELECT count(*) AS \"_col1\" FROM b)",
                AthenaColumnNames.resolve(named.sql(), List.of("id", "floci_unnamed_0")));
    }

    /** An alias {@code _col0} would be what {@code ORDER BY _col0} sorts by, not the table's column. */
    @Test
    void aNameTheQueryUsesItselfIsNotGivenToAnotherColumn() {
        assertNamed("SELECT -_col0 FROM t ORDER BY _col0", "SELECT -_col0 FROM t ORDER BY _col0");
        AthenaColumnNames.Named named = AthenaColumnNames.name("SELECT *, -_col1 FROM t ORDER BY _col1");
        assertEquals("SELECT *, -_col1 FROM t ORDER BY _col1",
                AthenaColumnNames.resolve(named.sql(), List.of("a", "floci_unnamed_0")));
    }

    private static void assertNamed(String expected, String sql) {
        assertEquals(new AthenaColumnNames.Named(expected, false), AthenaColumnNames.name(sql));
    }
}
