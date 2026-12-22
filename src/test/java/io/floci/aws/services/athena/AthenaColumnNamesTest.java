package io.floci.aws.services.athena;

import io.floci.aws.services.athena.TrinoSqlCompatibility.CastPath;
import io.floci.aws.services.athena.TrinoSqlCompatibility.Translation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AthenaColumnNamesTest {

    @Test
    void anUnnamedColumnIsNamedAfterItsPositionAmongAllColumns() {
        assertNamed("SELECT count(*) AS \"_col0\" FROM t", "SELECT count(*) FROM t");
        assertNamed("SELECT region, sum(n) AS \"_col1\", max(n) AS top, 1 AS \"_col3\" FROM t GROUP BY region",
                "SELECT region, sum(n), max(n) AS top, 1 FROM t GROUP BY region");
        assertNamed("SELECT DISTINCT a + b AS \"_col0\" -- total\n FROM t", "SELECT DISTINCT a + b -- total\n FROM t");
        assertNamed("SELECT 1 AS \"_col0\"", "SELECT 1");
        assertNamed("SELECT 'x' AS \"_col0\" LIMIT 1", "SELECT 'x' LIMIT 1");
        assertNamed("SELECT row_number() OVER w AS \"_col0\" WINDOW w AS ()",
                "SELECT row_number() OVER w WINDOW w AS ()");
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
    void theColumnsOfAQueryWithAStarAreNamedFromOutsideOnceDescribed() {
        AthenaColumnNames.Named named = AthenaColumnNames.name("SELECT t.*, upper(a) FROM t -- all");

        assertEquals("SELECT t.*, upper(a) AS \"floci_unnamed_0\" FROM t -- all", named.sql());
        assertEquals("SELECT #1 AS \"a\", #2 AS \"b\"\"c\", #3 AS \"_col2\" "
                        + "FROM (SELECT t.*, upper(a) FROM t -- all\n)",
                AthenaColumnNames.renamed("SELECT t.*, upper(a) FROM t -- all",
                        List.of("a", "b\"c", "floci_unnamed_0"), named.placeholder()));
        assertNamed("SELECT *, upper(a) AS u FROM t", "SELECT *, upper(a) AS u FROM t");
    }

    @Test
    void aTableColumnWhoseNameStartsLikeAPlaceholderKeepsIt() {
        assertEquals("SELECT #1 AS \"floci_unnamed_status\", #2 AS \"_col1\", #3 AS \"_col2\" FROM (q\n)",
                AthenaColumnNames.renamed("q", List.of("floci_unnamed_status", "floci_unnamed_0", "floci_unnamed_0_1"),
                        "floci_unnamed_"));
    }

    @Test
    void anUnnamedColumnOfASubqueryIsMarkedForTheStarThatPassesItOn() {
        assertEquals("SELECT * FROM a CROSS JOIN (SELECT count(*) AS \"floci_unnamed_0\" FROM b)",
                AthenaColumnNames.name("SELECT * FROM a CROSS JOIN (SELECT count(*) FROM b)").sql());
    }

    /** An alias {@code _col0} would be what {@code ORDER BY _col0} sorts by, not the table's column. */
    @Test
    void aQueryUsingTheNameItselfGetsNoAliasOfThatName() {
        assertEquals("SELECT -_col0 AS \"floci_unnamed_0\" FROM t ORDER BY _col0",
                AthenaColumnNames.name("SELECT -_col0 FROM t ORDER BY _col0").sql());
    }

    @Test
    void aPlaceholderIsNoNameTheQueryHolds() {
        AthenaColumnNames.Named named = AthenaColumnNames.name("SELECT *, 1 FROM (SELECT 2 AS Floci_Unnamed_0)");

        assertEquals("floci_unnamed__", named.placeholder());
        assertEquals("SELECT *, 1 AS \"floci_unnamed__0\" FROM (SELECT 2 AS Floci_Unnamed_0)", named.sql());
    }

    @Test
    void theCastsOfANamedOrMarkedQueryAreTranslatedFromItsTree() {
        assertTree("SELECT CAST(a AS BIGINT[]) AS \"_col0\" FROM t",
                AthenaColumnNames.name("SELECT CAST(a AS ARRAY<BIGINT>) FROM t"));
        assertTree("SELECT *, CAST(a AS BIGINT[]) AS \"floci_unnamed_0\" FROM t",
                AthenaColumnNames.name("SELECT *, CAST(a AS ARRAY<BIGINT>) FROM t"));
        assertTree("SELECT * FROM (SELECT CAST(a AS BIGINT[]) AS \"floci_unnamed_0\" FROM t)",
                AthenaColumnNames.name("SELECT * FROM (SELECT CAST(a AS ARRAY<BIGINT>) FROM t)"));
        assertTree("SELECT b FROM t WHERE a IN (SELECT CAST(c AS BIGINT[]) AS \"floci_unnamed_0\" FROM u)",
                AthenaColumnNames.marked("SELECT b FROM t WHERE a IN (SELECT CAST(c AS ARRAY<BIGINT>) FROM u)"));
    }

    private static void assertTree(String expected, AthenaColumnNames.Named named) {
        assertEquals(new Translation(expected, CastPath.TREE), TrinoSqlCompatibility.translation(named.sql()));
    }

    private static void assertNamed(String expected, String sql) {
        assertEquals(new AthenaColumnNames.Named(expected, null), AthenaColumnNames.name(sql));
    }
}
