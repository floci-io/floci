package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.SuperColumnResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftLateralAliasSqlRewriterTest {

    private static final Map<String, List<String>> TABLES = Map.of(
            "ev", List.of("id", "amt", "ts"),
            "raw_data", List.of("clicks", "impressions"),
            "scored", List.of("clicks", "impressions", "probability"),
            "sales.orders", List.of("id", "total"));

    private static final SuperColumnResolver CATALOG = new SuperColumnResolver() {
        @Override
        public Set<String> superColumns(String schema, String table) {
            return Set.of();
        }

        @Override
        public List<String> allColumns(String schema, String table) {
            return TABLES.getOrDefault(schema == null ? table : schema + "." + table, List.of());
        }
    };

    private static String rewrite(String sql) {
        return RedshiftLateralAliasSqlRewriter.rewrite(sql, CATALOG);
    }

    private static void assertUnchanged(String sql) {
        assertSame(sql, rewrite(sql), sql);
    }

    @Test
    void inlinesAnEarlierAliasInALaterExpression() {
        assertEquals("SELECT amt * 2 AS d, (amt * 2) + 1 AS e FROM ev",
                rewrite("SELECT amt * 2 AS d, d + 1 AS e FROM ev"));
        assertEquals("select clicks / impressions as probability, "
                        + "round(100 * (clicks / impressions), 1) as percentage from raw_data",
                rewrite("select clicks / impressions as probability, "
                        + "round(100 * probability, 1) as percentage from raw_data"));
    }

    @Test
    void inlinesAnAliasThatRefersToAnEarlierOne() {
        assertEquals("SELECT amt * 2 AS d, (amt * 2) + 1 AS e, ((amt * 2) + 1) * (amt * 2) AS f FROM ev",
                rewrite("SELECT amt * 2 AS d, d + 1 AS e, e * d AS f FROM ev"));
    }

    @Test
    void givesPriorityToAColumnOfFrom() {
        assertUnchanged("SELECT clicks / impressions AS probability, round(100 * probability, 1) AS p FROM scored");
        assertUnchanged("SELECT 1 AS id, id + 1 AS next FROM ev");
        assertUnchanged("SELECT sum(amt) AS amt, max(amt) AS top FROM ev");
        assertUnchanged("SELECT 1 AS total, total + 1 AS t FROM sales.orders o JOIN ev ON ev.id = o.id");
        assertUnchanged("SELECT 1 AS probability, probability + 1 AS p FROM raw_data JOIN scored USING (clicks)");
    }

    @Test
    void inlinesWindowFunctionsAggregatesAndConstants() {
        assertEquals("SELECT sum(amt) AS s, (sum(amt)) / 2 AS h FROM ev GROUP BY id",
                rewrite("SELECT sum(amt) AS s, s / 2 AS h FROM ev GROUP BY id"));
        assertEquals("SELECT rank() OVER (ORDER BY amt) AS r, (rank() OVER (ORDER BY amt)) = 1 AS top FROM ev",
                rewrite("SELECT rank() OVER (ORDER BY amt) AS r, r = 1 AS top FROM ev"));
        assertEquals("SELECT 1 AS a, (1) + 1 AS b", rewrite("SELECT 1 AS a, a + 1 AS b"));
    }

    @Test
    void keepsTheNameOfAColumnWithoutAnAlias() {
        assertEquals("SELECT amt * 2 AS d, (amt * 2) AS d FROM ev", rewrite("SELECT amt * 2 AS d, d FROM ev"));
        assertEquals("SELECT amt * 2 AS d, abs((amt * 2)) AS abs, (amt * 2) + 1 AS \"?column?\" FROM ev",
                rewrite("SELECT amt * 2 AS d, abs(d), d + 1 FROM ev"));
    }

    @Test
    void matchesImplicitAndQuotedAliasesAsIdentifiers() {
        assertEquals("SELECT amt * 2 D, (amt * 2) + 1 e FROM ev", rewrite("SELECT amt * 2 D, d + 1 e FROM ev"));
        assertEquals("SELECT amt * 2 AS \"Dbl\", (amt * 2) + 1 AS e FROM ev",
                rewrite("SELECT amt * 2 AS \"Dbl\", \"Dbl\" + 1 AS e FROM ev"));
        assertUnchanged("SELECT amt * 2 AS \"Dbl\", dbl + 1 AS e FROM ev");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT d + 1 AS e, amt * 2 AS d FROM ev",
            "SELECT amt * 2 AS d, ev.d + 1 AS e FROM ev",
            "SELECT amt * 2 AS d, 'd' AS e, d(1) AS f, amt::d AS g FROM ev",
            "SELECT amt AS day, dateadd(day, 1, ts) AS e FROM ev",
            "SELECT amt * 2 AS d FROM ev WHERE d > 1",
            "SELECT amt AS d, id AS d, d + 1 AS e FROM ev",
            "SELECT id, amt FROM ev",
            "INSERT INTO ev (id, amt) VALUES (1, 2)"})
    void leavesAStatementWithoutALateralReferenceUnchanged(String sql) {
        assertUnchanged(sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 1 AS d, d + 1 AS e FROM missing",
            "SELECT 1 AS d, d + 1 AS e FROM (SELECT * FROM missing) s",
            "SELECT 1 AS d, d + 1 AS e FROM some_function(1) f",
            "SELECT 1 AS d, d + 1 AS e FROM ev JOIN missing ON true"})
    void leavesAStatementOverUnknownColumnsUnchanged(String sql) {
        assertUnchanged(sql);
    }

    @Test
    void knowsTheColumnsOfSubqueriesAndCommonTableExpressions() {
        assertEquals("SELECT amt * 2 AS d, (amt * 2) + 1 AS e FROM (SELECT * FROM ev) s",
                rewrite("SELECT amt * 2 AS d, d + 1 AS e FROM (SELECT * FROM ev) s"));
        assertUnchanged("SELECT 1 AS d, d + 1 AS e FROM (SELECT amt AS d FROM ev) s");
        assertUnchanged("SELECT 1 AS d, d + 1 AS e FROM ev AS s(d)");
        assertUnchanged("SELECT 1 AS column2, column2 + 1 AS e FROM (VALUES (1, 2)) v");
        assertEquals("WITH a AS (SELECT * FROM ev), b AS (SELECT a.* FROM a) SELECT 1 AS d, (1) + amt AS e FROM b",
                rewrite("WITH a AS (SELECT * FROM ev), b AS (SELECT a.* FROM a) SELECT 1 AS d, d + amt AS e FROM b"));
        assertUnchanged("WITH a AS (SELECT amt AS d FROM ev), b AS (SELECT * FROM a) SELECT 1 AS d, d + 1 AS e FROM b");
        assertUnchanged("WITH ev(x, d) AS (SELECT 1, 2) SELECT 1 AS d, d + 1 AS e FROM (SELECT * FROM ev) s");
    }

    @Test
    void rewritesNestedBlocksAndEveryBranchOfASetOperation() {
        assertEquals("SELECT e FROM (SELECT amt * 2 AS d, (amt * 2) + 1 AS e FROM ev) s",
                rewrite("SELECT e FROM (SELECT amt * 2 AS d, d + 1 AS e FROM ev) s"));
        assertEquals("SELECT 1 AS a, (1) AS a UNION ALL SELECT 2 AS b, (2) + 1 AS \"?column?\" ORDER BY 1",
                rewrite("SELECT 1 AS a, a UNION ALL SELECT 2 AS b, b + 1 ORDER BY 1"));
        assertEquals("SELECT (SELECT 1 + 1 AS x LIMIT 1) AS d, ((SELECT 1 + 1 AS x LIMIT 1)) + 1 AS e FROM ev",
                rewrite("SELECT (SELECT 1 + 1 AS x LIMIT 1) AS d, d + 1 AS e FROM ev"));
        assertEquals("CREATE TABLE t AS SELECT amt AS d, (amt) + 1 AS e FROM ev",
                rewrite("CREATE TABLE t AS SELECT amt AS d, d + 1 AS e FROM ev"));
    }

    @Test
    void leavesAnOuterColumnOfACorrelatedSubqueryAlone() {
        assertUnchanged("SELECT (SELECT r FROM (SELECT 1) q(r) WHERE EXISTS (SELECT 2 AS amt, amt + 1)) FROM ev");
        assertUnchanged("SELECT id FROM ev WHERE EXISTS (SELECT 1 AS amt, amt + 1 FROM raw_data)");
    }

    @Test
    void inlinesInAQueryWithTopAndInEachStatement() {
        assertEquals("SELECT amt * 2 AS d, (amt * 2) + 1 AS e FROM ev LIMIT 5",
                rewrite("SELECT TOP 5 amt * 2 AS d, d + 1 AS e FROM ev").replaceAll("\\s+", " "));
        assertEquals("SELECT 1 AS a, (1) AS b; SELECT 2 AS a, (2) AS b",
                rewrite("SELECT 1 AS a, a AS b; SELECT 2 AS a, a AS b"));
    }

    @Test
    void givesQualifyTheInlinedExpression() {
        String rewritten = RedshiftSqlInterceptor.rewrite(
                rewrite("SELECT id, rank() OVER (ORDER BY amt) AS r, r + 1 AS n FROM ev QUALIFY n = 2"));
        assertTrue(rewritten.contains("((rank() OVER (ORDER BY amt)) + 1) = 2"), rewritten);
    }

    @Test
    void leavesAnExpansionThatGrowsWithoutBoundUnchanged() {
        StringBuilder sql = new StringBuilder("SELECT amt AS a0");
        for (int i = 1; i <= 40; i++) {
            sql.append(", a").append(i - 1).append(" + a").append(i - 1).append(" AS a").append(i);
        }
        assertUnchanged(sql.append(" FROM ev").toString());
    }

    @Test
    void needsTheCatalogOnlyForALateralReference() {
        assertTrue(RedshiftLateralAliasSqlRewriter.hasLateralReference("SELECT amt AS d, d + 1 FROM ev"));
        assertFalse(RedshiftLateralAliasSqlRewriter.hasLateralReference("SELECT amt AS d, id + 1 FROM ev"));
        assertFalse(RedshiftLateralAliasSqlRewriter.hasLateralReference(null));
    }
}
