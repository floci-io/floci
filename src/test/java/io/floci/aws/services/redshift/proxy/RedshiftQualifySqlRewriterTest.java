package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftQualifySqlRewriterTest {

    @Test
    void rewritesInlineWindowDeduplicationWithoutExtraOutputColumns() {
        String sql = "SELECT id, buy_date FROM purchases "
                + "QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY buy_date DESC) = 1";
        String expected = "SELECT __floci_q_1.__floci_qcol_1_1 AS id, "
                + "__floci_q_1.__floci_qcol_1_2 AS buy_date "
                + "FROM (SELECT id AS __floci_qcol_1_1, buy_date AS __floci_qcol_1_2, "
                + "(ROW_NUMBER() OVER (PARTITION BY id ORDER BY buy_date DESC) = 1) AS __floci_qpred_1 "
                + "FROM purchases) AS __floci_q_1 "
                + "WHERE __floci_q_1.__floci_qpred_1";
        assertEquals(expected, RedshiftQualifySqlRewriter.rewrite(sql));
    }

    @Test
    void expandsExplicitImplicitAndQuotedSelectListAliases() {
        String explicit = "SELECT id, ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) AS rn "
                + "FROM events QUALIFY rn = 1";
        String explicitOut = RedshiftQualifySqlRewriter.rewrite(explicit);
        assertTrue(explicitOut.contains("((ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC)) = 1) "
                + "AS __floci_qpred_1"), explicitOut);
        assertTrue(explicitOut.contains("__floci_q_1.__floci_qcol_1_2 AS rn"), explicitOut);

        String implicit = "SELECT id, RANK() OVER (ORDER BY score DESC) rnk FROM scores QUALIFY rnk <= 3";
        String implicitOut = RedshiftQualifySqlRewriter.rewrite(implicit);
        assertTrue(implicitOut.contains("((RANK() OVER (ORDER BY score DESC)) <= 3) AS __floci_qpred_1"),
                implicitOut);
        assertTrue(implicitOut.contains("__floci_q_1.__floci_qcol_1_2 AS rnk"), implicitOut);

        String quoted = "SELECT id, DENSE_RANK() OVER (ORDER BY score DESC) AS \"MyRank\" "
                + "FROM scores QUALIFY \"MyRank\" = 1";
        String quotedOut = RedshiftQualifySqlRewriter.rewrite(quoted);
        assertTrue(quotedOut.contains("((DENSE_RANK() OVER (ORDER BY score DESC)) = 1) AS __floci_qpred_1"),
                quotedOut);
        assertTrue(quotedOut.contains("__floci_q_1.__floci_qcol_1_2 AS \"MyRank\""), quotedOut);
    }

    @Test
    void combinesAliasWithInlineWindowAndUnprojectedColumn() {
        String sql = "SELECT id, SUM(amt) OVER (PARTITION BY grp) AS total "
                + "FROM sales QUALIFY total > 100 AND status = 'paid' "
                + "AND ROW_NUMBER() OVER (PARTITION BY grp ORDER BY ts DESC) = 1";
        String out = RedshiftQualifySqlRewriter.rewrite(sql);
        assertTrue(out.contains("((SUM(amt) OVER (PARTITION BY grp)) > 100 AND status = 'paid' "
                + "AND ROW_NUMBER() OVER (PARTITION BY grp ORDER BY ts DESC) = 1) AS __floci_qpred_1"), out);
    }

    @Test
    void rewritesSelectStarAcrossBaseTablesSubqueriesCtesValuesAndOrdinality() {
        String single = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM events QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1");
        assertTrue(single.startsWith("SELECT (__floci_q_1.__floci_qstar_1_1).* FROM (SELECT events AS __floci_qstar_1_1"),
                single);

        String schema = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM analytics.events QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1");
        assertTrue(schema.contains("events AS __floci_qstar_1_1"), schema);

        String aliased = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM analytics.events AS e QUALIFY ROW_NUMBER() OVER (PARTITION BY e.id) = 1");
        assertTrue(aliased.contains("e AS __floci_qstar_1_1"), aliased);

        String sub = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM (SELECT id, amt FROM t) s QUALIFY ROW_NUMBER() OVER (PARTITION BY s.id) = 1");
        assertEquals("SELECT __floci_q_1.__floci_qcol_1_1 AS id, __floci_q_1.__floci_qcol_1_2 AS amt "
                + "FROM (SELECT s.id AS __floci_qcol_1_1, s.amt AS __floci_qcol_1_2, "
                + "(ROW_NUMBER() OVER (PARTITION BY s.id) = 1) AS __floci_qpred_1 "
                + "FROM (SELECT id, amt FROM t) s) AS __floci_q_1 "
                + "WHERE __floci_q_1.__floci_qpred_1", sub);

        String subStar = RedshiftQualifySqlRewriter.rewrite(
                "SELECT s.* FROM (SELECT id FROM t) s QUALIFY ROW_NUMBER() OVER (PARTITION BY s.id) = 1");
        assertTrue(subStar.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS id FROM (SELECT s.id AS __floci_qcol_1_1"),
                subStar);

        String cte = RedshiftQualifySqlRewriter.rewrite(
                "WITH c AS (SELECT id, amt FROM events) SELECT * FROM c "
                        + "QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1");
        assertTrue(cte.contains("c.id AS __floci_qcol_1_1, c.amt AS __floci_qcol_1_2"), cte);
        assertTrue(cte.contains("SELECT __floci_q_1.__floci_qcol_1_1 AS id, __floci_q_1.__floci_qcol_1_2 AS amt"), cte);

        String values = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM (VALUES (1, 'a'), (2, 'b')) v(id, name) QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(values.contains("v.id AS __floci_qcol_1_1, v.name AS __floci_qcol_1_2"), values);

        String ordinality = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM unnest(ARRAY[1, 2]) WITH ORDINALITY AS t(v, o) QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(ordinality.contains("t.v AS __floci_qcol_1_1, t.o AS __floci_qcol_1_2"), ordinality);

        String join = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM orders o JOIN customers c ON o.cid = c.id "
                        + "QUALIFY ROW_NUMBER() OVER (PARTITION BY o.cid ORDER BY o.ts DESC) = 1");
        assertTrue(join.contains("o AS __floci_qstar_1_1, c AS __floci_qstar_1_2"), join);
        assertTrue(join.startsWith("SELECT (__floci_q_1.__floci_qstar_1_1).*, (__floci_q_1.__floci_qstar_1_2).*"), join);
    }

    @Test
    void rewritesQualifiedStarAlongsideExpression() {
        String sql = "SELECT t.*, a + b AS total FROM t QUALIFY ROW_NUMBER() OVER (ORDER BY total DESC) = 1";
        String out = RedshiftQualifySqlRewriter.rewrite(sql);
        assertTrue(out.startsWith("SELECT (__floci_q_1.__floci_qstar_1_1).*, __floci_q_1.__floci_qcol_1_1 AS total"),
                out);
        assertTrue(out.contains("t AS __floci_qstar_1_1, a + b AS __floci_qcol_1_1"), out);
    }

    @Test
    void preservesWhereGroupByHavingWindowDistinctOrderByLimitOffset() {
        String sql = "SELECT DISTINCT grp, SUM(amt) AS total FROM sales "
                + "WHERE active = true GROUP BY grp HAVING SUM(amt) > 0 "
                + "WINDOW w AS (ORDER BY SUM(amt) DESC) "
                + "QUALIFY ROW_NUMBER() OVER w = 1 ORDER BY total DESC LIMIT 5 OFFSET 2";
        String out = RedshiftQualifySqlRewriter.rewrite(sql);
        assertTrue(out.startsWith("SELECT DISTINCT __floci_q_1.__floci_qcol_1_1 AS grp, "
                + "__floci_q_1.__floci_qcol_1_2 AS total FROM ("), out);
        assertTrue(out.contains("WHERE active = true GROUP BY grp HAVING SUM(amt) > 0 "
                + "WINDOW w AS (ORDER BY SUM(amt) DESC)"), out);
        assertTrue(out.endsWith("WHERE __floci_q_1.__floci_qpred_1 ORDER BY total DESC LIMIT 5 OFFSET 2"), out);
    }

    @Test
    void rewritesDistinctAndDistinctOnOrderByExpressions() {
        String distinctQual = RedshiftQualifySqlRewriter.rewrite(
                "SELECT DISTINCT t.id FROM t QUALIFY ROW_NUMBER() OVER () = 1 ORDER BY t.id");
        assertTrue(distinctQual.endsWith("ORDER BY __floci_q_1.__floci_qcol_1_1"), distinctQual);

        String distinctExpr = RedshiftQualifySqlRewriter.rewrite(
                "SELECT DISTINCT id, a + b FROM t QUALIFY ROW_NUMBER() OVER () = 1 ORDER BY a + b");
        assertTrue(distinctExpr.endsWith("ORDER BY __floci_q_1.__floci_qcol_1_2"), distinctExpr);

        String distinctOn = RedshiftQualifySqlRewriter.rewrite(
                "SELECT DISTINCT ON (t.grp) t.grp, t.id FROM t "
                        + "QUALIFY ROW_NUMBER() OVER () = 1 ORDER BY t.grp, t.ts DESC");
        assertTrue(distinctOn.startsWith("SELECT DISTINCT ON (__floci_q_1.__floci_qcol_1_1) "), distinctOn);
        assertTrue(distinctOn.contains("t.ts AS __floci_qord_1_1"), distinctOn);
        assertTrue(distinctOn.endsWith("ORDER BY __floci_q_1.__floci_qcol_1_1, __floci_q_1.__floci_qord_1_1 DESC"),
                distinctOn);

        String orderHidden = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id FROM t QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1 "
                        + "ORDER BY t.ts DESC NULLS LAST");
        assertTrue(orderHidden.contains("t.ts AS __floci_qord_1_1"), orderHidden);
        assertTrue(orderHidden.endsWith("ORDER BY __floci_q_1.__floci_qord_1_1 DESC NULLS LAST"), orderHidden);
    }

    @Test
    void preservesMultiWordTypesIntervalDistinctFromAndQuotedOperands() {
        assertTrue(RedshiftQualifySqlRewriter.rewrite(
                "SELECT amt::double precision FROM t QUALIFY ROW_NUMBER() OVER () = 1")
                .contains("amt::double precision AS __floci_qcol_1_1"));
        assertTrue(RedshiftQualifySqlRewriter.rewrite(
                "SELECT ts::timestamp without time zone FROM t QUALIFY ROW_NUMBER() OVER () = 1")
                .contains("ts::timestamp without time zone AS __floci_qcol_1_1"));
        assertTrue(RedshiftQualifySqlRewriter.rewrite(
                "SELECT name::character varying FROM t QUALIFY ROW_NUMBER() OVER () = 1")
                .contains("name::character varying AS __floci_qcol_1_1"));
        assertTrue(RedshiftQualifySqlRewriter.rewrite(
                "SELECT a IS DISTINCT FROM b FROM t QUALIFY ROW_NUMBER() OVER () = 1")
                .contains("a IS DISTINCT FROM b AS __floci_qcol_1_1"));
        assertTrue(RedshiftQualifySqlRewriter.rewrite(
                "SELECT INTERVAL '1' DAY FROM t QUALIFY ROW_NUMBER() OVER () = 1")
                .contains("INTERVAL '1' DAY AS __floci_qcol_1_1"));
        assertTrue(RedshiftQualifySqlRewriter.rewrite(
                "SELECT a AND \"b\" FROM t QUALIFY ROW_NUMBER() OVER () = 1")
                .contains("a AND \"b\" AS __floci_qcol_1_1"));
        assertTrue(RedshiftQualifySqlRewriter.rewrite(
                "SELECT NOT \"flag\" FROM t QUALIFY ROW_NUMBER() OVER () = 1")
                .contains("NOT \"flag\" AS __floci_qcol_1_1"));
        assertTrue(RedshiftQualifySqlRewriter.rewrite(
                "SELECT ROW_NUMBER() OVER \"w\" FROM t WINDOW \"w\" AS (ORDER BY id) "
                        + "QUALIFY ROW_NUMBER() OVER \"w\" = 1")
                .contains("ROW_NUMBER() OVER \"w\" AS __floci_qcol_1_1"));
    }

    @Test
    void doesNotExpandAliasesInSubqueriesOverWindowsTypesOrDateparts() {
        String sub = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id, a + b AS total FROM t "
                        + "QUALIFY total > (SELECT MAX(total) FROM summary) AND ROW_NUMBER() OVER () = 1");
        assertTrue(sub.contains("(" + columnOrAlias("t.*", "total", "a + b") + " > (SELECT MAX(total) FROM summary) AND ROW_NUMBER() OVER () = 1) "
                + "AS __floci_qpred_1"), sub);

        String window = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id, a + b AS w FROM t WINDOW w AS (PARTITION BY id) "
                        + "QUALIFY ROW_NUMBER() OVER w = 1");
        assertTrue(window.contains("(ROW_NUMBER() OVER w = 1) AS __floci_qpred_1"), window);

        String cast = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id, a + b AS numeric FROM t QUALIFY id::numeric > 0 AND ROW_NUMBER() OVER () = 1");
        assertTrue(cast.contains("(id::numeric > 0 AND ROW_NUMBER() OVER () = 1) AS __floci_qpred_1"), cast);

        String castAs = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id, a + b AS text FROM t QUALIFY CAST(id AS text) = '1' AND ROW_NUMBER() OVER () = 1");
        assertTrue(castAs.contains("(CAST(id AS text) = '1' AND ROW_NUMBER() OVER () = 1) AS __floci_qpred_1"), castAs);

        String datepart = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id, dt AS day FROM events "
                        + "QUALIFY dateadd(day, 1, dt) > '2025-01-01' AND ROW_NUMBER() OVER () = 1");
        assertTrue(datepart.contains("(dateadd(day, 1, dt) > '2025-01-01' AND ROW_NUMBER() OVER () = 1) "
                + "AS __floci_qpred_1"), datepart);
    }

    @Test
    void infersUnaliasedWindowFunctionNameAndHandlesHugeOrderByLiteral() {
        String win = RedshiftQualifySqlRewriter.rewrite(
                "SELECT ROW_NUMBER() OVER (ORDER BY id) FROM t QUALIFY ROW_NUMBER() OVER (ORDER BY id) = 1");
        assertTrue(win.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS ROW_NUMBER FROM "), win);

        String huge = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id FROM t QUALIFY ROW_NUMBER() OVER () = 1 ORDER BY 999999999999");
        assertTrue(huge.contains("999999999999 AS __floci_qord_1_1"), huge);
    }

    @Test
    void rewritesInCteSubqueryNestedUnionCtasInsertAndView() {
        String cte = "WITH latest AS (SELECT id FROM t QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1) "
                + "SELECT * FROM latest";
        assertTrue(RedshiftQualifySqlRewriter.rewrite(cte).contains("__floci_qpred_1"));

        String nested = "SELECT a FROM (SELECT a, b FROM t QUALIFY ROW_NUMBER() OVER (PARTITION BY a) = 1) s "
                + "QUALIFY ROW_NUMBER() OVER (ORDER BY b) = 1";
        String nestedOut = RedshiftQualifySqlRewriter.rewrite(nested);
        assertTrue(nestedOut.contains("__floci_qpred_1"), nestedOut);
        assertTrue(nestedOut.contains("__floci_qpred_2"), nestedOut);

        String union = "SELECT id FROM a QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1 "
                + "UNION ALL SELECT id FROM b QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1 "
                + "ORDER BY id LIMIT 10";
        String unionOut = RedshiftQualifySqlRewriter.rewrite(union);
        assertTrue(unionOut.contains("UNION ALL"), unionOut);
        assertTrue(unionOut.endsWith("ORDER BY id LIMIT 10"), unionOut);
        assertTrue(unionOut.contains("__floci_qpred_1") && unionOut.contains("__floci_qpred_2"), unionOut);

        String ctas = "CREATE TABLE out_t AS SELECT id FROM t QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1";
        assertTrue(RedshiftQualifySqlRewriter.rewrite(ctas).startsWith("CREATE TABLE out_t AS SELECT "));

        String insert = "INSERT INTO out_t SELECT id FROM t QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1";
        assertTrue(RedshiftQualifySqlRewriter.rewrite(insert).startsWith("INSERT INTO out_t SELECT "));

        String view = "CREATE VIEW v AS SELECT id FROM t QUALIFY ROW_NUMBER() OVER (PARTITION BY id) = 1";
        assertTrue(RedshiftQualifySqlRewriter.rewrite(view).startsWith("CREATE VIEW v AS SELECT "));
    }

    @Test
    void keepsSelectListAliasesForGroupBy() {
        String sql = "SELECT date_trunc('day', ts) AS d, count(*) FROM t "
                + "GROUP BY d QUALIFY ROW_NUMBER() OVER (ORDER BY count(*) DESC) = 1";
        String out = RedshiftQualifySqlRewriter.rewrite(sql);
        assertTrue(out.contains("date_trunc('day', ts) AS \"d\", "), out);
        assertTrue(out.contains("GROUP BY \"d\")"), out);
        assertTrue(out.contains("__floci_q_1.\"d\" AS d"), out);

        String multiAndQuoted = "SELECT date_trunc('day', ts) AS \"Day\", region FROM t "
                + "GROUP BY \"Day\", region QUALIFY ROW_NUMBER() OVER (ORDER BY region) = 1";
        String multiOut = RedshiftQualifySqlRewriter.rewrite(multiAndQuoted);
        assertTrue(multiOut.contains("GROUP BY \"Day\", region)"), multiOut);
        assertTrue(multiOut.contains("__floci_q_1.\"Day\" AS \"Day\""), multiOut);
    }

    @Test
    void aliasNamedLikeTheColumnItsExpressionUsesIsNotExpanded() {
        String groupBy = RedshiftQualifySqlRewriter.rewrite(
                "SELECT date_trunc('day', ts) AS ts, count(*) FROM t GROUP BY date_trunc('day', ts) "
                        + "QUALIFY ROW_NUMBER() OVER (ORDER BY date_trunc('day', ts)) = 1");
        assertTrue(groupBy.contains("(ROW_NUMBER() OVER (ORDER BY date_trunc('day', ts)) = 1) AS __floci_qpred_1"),
                groupBy);
        assertTrue(groupBy.contains("GROUP BY date_trunc('day', ts))"), groupBy);

        String aggregate = RedshiftQualifySqlRewriter.rewrite(
                "SELECT grp, SUM(amt) AS amt FROM t GROUP BY grp QUALIFY RANK() OVER (ORDER BY SUM(amt) DESC) = 1");
        assertTrue(aggregate.contains("(RANK() OVER (ORDER BY SUM(amt) DESC) = 1) AS __floci_qpred_1"), aggregate);

        String qualified = RedshiftQualifySqlRewriter.rewrite(
                "SELECT upper(e.name) AS name FROM t e QUALIFY RANK() OVER (ORDER BY name) = 1");
        assertTrue(qualified.contains("(RANK() OVER (ORDER BY name) = 1) AS __floci_qpred_1"), qualified);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "ts::date                  | date",
            "CAST(ts AS date)          | date",
            "count(*)                  | count",
            "EXTRACT(year FROM ts)            | year",
            "date_part(year, ts)              | year",
            "pgdate_part(year, ts)            | year",
            "pg_catalog.pgdate_part(year, ts) | year",
            "datediff(day, a, b)              | day",
            "a - INTERVAL '1' day      | day",
            "DATE '2025-01-01'         | date",
            "(SELECT max(v) FROM x)    | v"
    })
    void aliasNamedLikeATypeFunctionOrDatepartOfItsExpressionIsStillExpanded(String expression, String alias) {
        String out = RedshiftQualifySqlRewriter.rewrite("SELECT " + expression + " AS " + alias
                + " FROM t GROUP BY " + alias + " QUALIFY RANK() OVER (ORDER BY " + alias + ") = 1");
        assertTrue(out.contains("(RANK() OVER (ORDER BY (" + expression + ")) = 1) AS __floci_qpred_1"), out);
        assertTrue(out.contains(expression + " AS \"" + alias + "\", "), out);
        assertTrue(out.contains("GROUP BY \"" + alias + "\")"), out);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "GROUPING SETS ((g, i), (g)) | GROUPING SETS ((\"g\", \"i\"), (\"g\"))",
            "i, g, i                     | \"i\", \"g\", \"i\""
    })
    void groupByRepeatsAliasesInAnyOrder(String groupBy, String expected) {
        String out = RedshiftQualifySqlRewriter.rewrite("SELECT grp AS g, id AS i, SUM(amt) FROM t GROUP BY " + groupBy
                + " QUALIFY RANK() OVER (ORDER BY SUM(amt)) = 1");
        assertTrue(out.contains("GROUP BY " + expected + ") AS __floci_q_1"), out);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "DATE_PART(year, ts)            | \"pgdate_part\"",
            "pg_catalog.date_part(year, ts) | \"pgdate_part\"",
            "myschema.date_part(1, ts)      | date_part"
    })
    void anUnaliasedDatePartKeepsTheNameAmazonRedshiftGivesIt(String expression, String name) {
        String out = RedshiftSqlInterceptor.rewrite(
                "SELECT " + expression + " FROM t QUALIFY ROW_NUMBER() OVER (ORDER BY ts) = 1");
        assertTrue(out.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS " + name + " FROM ("), out);
    }

    @Test
    void qualifyKeepsColumnPrecedenceForSchemaQualifiedUserPgdatePartFunction() {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT myschema.pgdate_part(year, 1) AS year FROM t QUALIFY year > 0");
        assertTrue(out.contains("(year > 0) AS __floci_qpred_1"), out);
    }

    /** What an alias becomes when only PostgreSQL knows whether {@code FROM} has a column of that name. */
    private static String columnOrAlias(String columnsOfFrom, String alias, String expression) {
        return "(SELECT (SELECT \"" + alias + "\" FROM (SELECT " + columnsOfFrom + ") AS __floci_qfrom) FROM (SELECT "
                + expression + " AS \"" + alias + "\") AS __floci_qalias)";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "t                                            | t.*",
            "s.t                                          | t.*",
            "t AS e LEFT JOIN u ON e.a = u.a              | e.*, u.*",
            "t, (SELECT max(b) AS b FROM u) m             | t.*, m.*"
    })
    void letsAColumnOfATableHideAnAlias(String from, String columns) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT f(ts) AS d FROM " + from + " QUALIFY RANK() OVER (ORDER BY d) = 1");
        assertTrue(out.contains("(RANK() OVER (ORDER BY " + columnOrAlias(columns, "d", "f(ts)")
                + ") = 1) AS __floci_qpred_1"), out);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "f(ts)                  | (SELECT ts, d FROM t) s         | d",
            "f(ts)                  | (SELECT ts, d FROM t) s, u      | d",
            "RANK() OVER ()         | (SELECT ts, d FROM t) s         | d",
            "f(ts)                  | (SELECT ts FROM t) s            | (f(ts))",
            "RANK() OVER ()         | t                               | (RANK() OVER ())",
            "max(ts)                | t                               | (max(ts))",
            "count(*)               | t                               | (count(*))",
            "random()               | t                               | (random())",
            "$1                     | t                               | ($1)",
            "f(ts)                  | t JOIN u USING (id)             | (f(ts))"
    })
    void resolvesAnAliasWithoutASubqueryWhenItCan(String expression, String from, String expected) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT " + expression + " AS d FROM " + from + " QUALIFY d = 1");
        assertTrue(out.contains("(" + expected + " = 1) AS __floci_qpred_1"), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"time", "first", "last", "rows", "range", "current", "row", "zone", "at", "no", "filter",
            "over", "by", "escape", "window", "fetch", "exclude", "symmetric"})
    void expandsAnAliasRedshiftDoesNotReserve(String alias) {
        String out = RedshiftQualifySqlRewriter.rewrite("SELECT f(ts) AS " + alias + " FROM t QUALIFY "
                + "ROW_NUMBER() OVER (PARTITION BY " + alias + " ORDER BY " + alias + " DESC) = 1 AND " + alias
                + " BETWEEN 1 AND 3");
        String value = columnOrAlias("t.*", alias, "f(ts)");
        assertTrue(out.contains("(ROW_NUMBER() OVER (PARTITION BY " + value + " ORDER BY " + value + " DESC) = 1 AND "
                + value + " BETWEEN 1 AND 3) AS __floci_qpred_1"), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"zone", "at", "over", "by", "set", "values", "returning", "escape", "exists"})
    void findsQualifyAfterANameRedshiftDoesNotReserve(String name) {
        String out = RedshiftQualifySqlRewriter.rewrite("SELECT " + name + ", count(*) FROM t GROUP BY " + name
                + " QUALIFY RANK() OVER (ORDER BY count(*)) = 1");
        assertEquals("SELECT __floci_q_1.__floci_qcol_1_1 AS " + name + ", __floci_q_1.__floci_qcol_1_2 AS count "
                + "FROM (SELECT " + name + " AS __floci_qcol_1_1, count(*) AS __floci_qcol_1_2, "
                + "(RANK() OVER (ORDER BY count(*)) = 1) AS __floci_qpred_1 FROM t GROUP BY " + name
                + ") AS __floci_q_1 WHERE __floci_q_1.__floci_qpred_1", out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ts > '2025-01-01'::timestamp with time zone", "ts > CAST('x' AS text)::time(3) with time zone",
            "ts > '2025-01-01'::timestamp without time zone", "ts < now() AT TIME ZONE zone"})
    void findsQualifyAfterATimeZone(String condition) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id FROM t WHERE " + condition + " QUALIFY RANK() OVER (ORDER BY id) = 1");
        assertTrue(out.contains("(RANK() OVER (ORDER BY id) = 1) AS __floci_qpred_1 FROM t WHERE " + condition
                + ") AS __floci_q_1"), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"window", "fetch"})
    void findsQualifyBeforeANameRedshiftDoesNotReserve(String name) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id FROM t WHERE id > 0 QUALIFY " + name + " = MAX(id) OVER ()");
        assertTrue(out.contains("(" + name + " = MAX(id) OVER ()) AS __floci_qpred_1 FROM t WHERE id > 0)"), out);

        String afterFrom = RedshiftQualifySqlRewriter.rewrite("SELECT id FROM t QUALIFY " + name + " = MAX(id) OVER ()");
        assertTrue(afterFrom.contains("(" + name + " = MAX(id) OVER ()) AS __floci_qpred_1 FROM t)"), afterFrom);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT id FROM t WHERE ts AT TIME ZONE qualify > ts",
            "SELECT id, RANK() OVER qualify FROM t WINDOW qualify AS (ORDER BY id)",
            "SELECT id FROM t WHERE name LIKE 'a' ESCAPE qualify AND id > 0",
            "SELECT count(*) FROM t GROUP BY qualify HAVING count(*) > 1",
            "SELECT count(*) FROM t GROUP BY qualify + 1",
            "SELECT id FROM t WHERE id > 0 ORDER BY qualify - 1, id",
            "SELECT id FROM t ORDER BY qualify DESC",
            "SELECT id FROM t qualify WHERE id > 0",
            "SELECT id FROM t qualify WINDOW w AS (ORDER BY id)"
    })
    void leavesAColumnNamedQualifyAfterAKeywordAlone(String sql) {
        assertEquals(sql, RedshiftQualifySqlRewriter.rewrite(sql));
    }

    @Test
    void columnRedshiftDoesNotReserveTakesPriorityOverItsAlias() {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT date_trunc('hour', time) AS time, count(*) FROM t GROUP BY time "
                        + "QUALIFY ROW_NUMBER() OVER (ORDER BY time) = 1");
        assertTrue(out.contains("(ROW_NUMBER() OVER (ORDER BY time) = 1) AS __floci_qpred_1"), out);
        assertTrue(out.contains("GROUP BY \"time\")"), out);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "first     | RANK() OVER (ORDER BY id NULLS FIRST) = 1",
            "last      | RANK() OVER (ORDER BY id DESC NULLS LAST) = 1",
            "at        | RANK() OVER (ORDER BY ts AT TIME ZONE 'UTC') = 1",
            "time      | RANK() OVER (ORDER BY ts AT TIME ZONE 'UTC') = 1",
            "zone      | RANK() OVER (ORDER BY ts AT TIME ZONE tz) = 1",
            "time      | RANK() OVER (ORDER BY ts::timestamp with time zone) = 1",
            "time      | RANK() OVER (ORDER BY id) = 1 AND ts > TIME '10:00'",
            "by        | RANK() OVER (PARTITION BY id ORDER BY ts) = 1",
            "rows      | SUM(v) OVER (ORDER BY id ROWS UNBOUNDED PRECEDING) > 1",
            "rows      | SUM(v) OVER (ORDER BY id DESC NULLS LAST ROWS 1 PRECEDING) > 1",
            "rows      | SUM(v) OVER (ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) > 1",
            "range     | SUM(v) OVER (ORDER BY id RANGE BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING) > 1",
            "unbounded | SUM(v) OVER (ORDER BY id ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) > 1",
            "preceding | SUM(v) OVER (ORDER BY id ROWS BETWEEN 2 PRECEDING AND 1 PRECEDING) > 1",
            "current   | SUM(v) OVER (ORDER BY id ROWS BETWEEN CURRENT ROW AND 1 FOLLOWING) > 1",
            "row       | SUM(v) OVER (ORDER BY id ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) > 1",
            "exclude   | SUM(v) OVER (ORDER BY id ROWS UNBOUNDED PRECEDING EXCLUDE TIES) > 1",
            "ties      | SUM(v) OVER (ORDER BY id ROWS UNBOUNDED PRECEDING EXCLUDE TIES) > 1",
            "over      | RANK() OVER w = 1",
            "w         | RANK() OVER (w ORDER BY id) = 1",
            "filter    | COUNT(*) FILTER (WHERE v > 1) OVER () = 1",
            "symmetric | RANK() OVER (ORDER BY id) BETWEEN SYMMETRIC 3 AND 1",
            "escape    | RANK() OVER (ORDER BY id) = 1 AND name LIKE 'a!%' ESCAPE '!'"
    })
    void doesNotExpandAnUnreservedKeywordUsedAsOne(String alias, String predicate) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id, f(u) AS " + alias + " FROM t QUALIFY " + predicate);
        assertTrue(out.contains("(" + predicate + ") AS __floci_qpred_1"), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"d > 1 AND d < 9", "NOT d", "d IN (1, d)", "name LIKE d", "name SIMILAR TO d",
            "v BETWEEN d AND d", "v BETWEEN SYMMETRIC d AND 1", "CASE d WHEN d THEN d ELSE d END",
            "COUNT(DISTINCT d) > 1", "v = ANY (d)", "v IS DISTINCT FROM d", "EXTRACT(year FROM d) = 1",
            "ts AT TIME ZONE d > ts", "trim(both d from name) = d", "substring(name FROM d FOR d) = 'x'",
            "COUNT(*) FILTER (WHERE d) > 1", "name LIKE 'a' ESCAPE d", "-d + (d) * d"})
    void expandsAnAliasWhereverAnOperandStarts(String condition) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT f(u) AS d FROM t QUALIFY RANK() OVER (ORDER BY id) = 1 AND " + condition);
        assertTrue(out.contains("AND " + condition.replaceAll("\\bd\\b", columnOrAlias("t.*", "d", "f(u)")) + ") AS __floci_qpred_1"), out);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "D, region                         | \"d\", region",
            "(d)                               | (\"d\")",
            "ROLLUP (d, region)                | ROLLUP (\"d\", region)",
            "CUBE(d)                           | CUBE(\"d\")",
            "GROUPING SETS ((d, region), d, ()) | GROUPING SETS ((\"d\", region), \"d\", ())",
            "upper(d)                          | upper(d)",
            "d + 1, d                          | d + 1, \"d\"",
            "(d) + 1                           | (d) + 1"
    })
    void groupByLeavesABareAliasForPostgresToResolve(String groupBy, String expected) {
        String out = RedshiftQualifySqlRewriter.rewrite("SELECT f(ts) AS d, region FROM t GROUP BY " + groupBy
                + " QUALIFY RANK() OVER (ORDER BY region) = 1");
        assertTrue(out.contains("GROUP BY " + expected + ") AS __floci_q_1"), out);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "CASE WHEN a > 0 THEN 1 END                                     | \"case\"",
            "CASE WHEN a > 0 THEN b ELSE 0 END                              | \"case\"",
            "(CASE a WHEN 1 THEN 'x' ELSE 'y' END)                          | \"case\"",
            "CASE WHEN a > 0 THEN 1 ELSE b END                              | b",
            "CASE WHEN a > 0 THEN 1 ELSE CASE WHEN b > 0 THEN 2 ELSE 3 END END | \"case\"",
            "CASE WHEN CASE WHEN a > 0 THEN 1 ELSE b END > 0 THEN 1 END     | \"case\"",
            "CASE WHEN a > 0 THEN 1 END + CASE WHEN b > 0 THEN 1 END        | \"?column?\""
    })
    void namesAnUnaliasedCaseAsPostgresDoes(String expression, String name) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT " + expression + " FROM t QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(out.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS " + name + " FROM "), out);
    }

    /** The names are the ones PostgreSQL 15 reports for the same expression in a plain {@code SELECT}. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "1::text | text",
            "'a'::varchar(5) | varchar",
            "'a'::character varying(5) | varchar",
            "NULL::int | int4",
            "1::integer | int4",
            "1::bigint | int8",
            "1::smallint | int2",
            "1::real | float4",
            "1::float8 | float8",
            "1::double precision | float8",
            "1::float | float8",
            "1::float(10) | float4",
            "1.5::numeric(5,2) | numeric",
            "1.5::decimal | numeric",
            "true::boolean | bool",
            "true::bool | bool",
            "'a'::char(3) | bpchar",
            "'a'::character(3) | bpchar",
            "'a'::bpchar | bpchar",
            "now()::timestamp | now",
            "now()::timestamptz | now",
            "now()::timestamp with time zone | now",
            "now()::timestamp without time zone | now",
            "now()::timestamp(3) without time zone | now",
            "now()::time | now",
            "now()::time with time zone | now",
            "now()::date | now",
            "'1 day'::interval | interval",
            "'1'::bit(1) | bit",
            "'1'::bit varying(3) | varbit",
            "'{1}'::int[] | int4",
            "1::pg_catalog.int4 | int4",
            "'a'::\"varchar\" | varchar",
            "CAST(1 AS text) | text",
            "CAST(id AS text) | id",
            "(id + 1)::text | text",
            "id::text::varchar | id",
            "1::int::text | text",
            "CASE WHEN true THEN 1 END::text | text",
            "CASE WHEN true THEN 1 ELSE id END::text | id",
            "upper(name)::text | upper",
            "DATE '2025-01-01' | date",
            "TIMESTAMP '2025-01-01 00:00' | timestamp",
            "INTERVAL '1 day' | interval",
            "INTERVAL '1' day | interval",
            "TIMESTAMP WITH TIME ZONE '2025-01-01' | timestamptz",
            "TRUE | ?column?",
            "FALSE | ?column?",
            "NULL | ?column?",
            "'x' | ?column?",
            "1 | ?column?",
            "-1 | ?column?",
            "- id | ?column?",
            "ARRAY[1] | array",
            "ARRAY[1]::text[] | array",
            "ARRAY(SELECT 1) | array",
            "ROW(1,2) | row",
            "(1,2) | row",
            "(SELECT 1) | ?column?",
            "(SELECT max(label) FROM dim) | max",
            "(SELECT id FROM dim LIMIT 1) | id",
            "(SELECT id AS zz FROM dim LIMIT 1) | zz",
            "(SELECT max(label) zz FROM dim) | zz",
            "EXISTS(SELECT 1) | exists",
            "EXTRACT(year FROM ts) | extract",
            "trim(name) | btrim",
            "trim(both 'x' from name) | btrim",
            "trim(leading 'x' from name) | ltrim",
            "trim(trailing from name) | rtrim",
            "substring(name from 1 for 1) | substring",
            "substring(name,1,1) | substring",
            "position('a' in name) | position",
            "overlay(name placing 'b' from 1) | overlay",
            "coalesce(amt,0) | coalesce",
            "nullif(id,1) | nullif",
            "greatest(id,2) | greatest",
            "least(id,2) | least",
            "current_date | current_date",
            "current_time | current_time",
            "current_timestamp | current_timestamp",
            "current_timestamp(2) | current_timestamp",
            "localtime | localtime",
            "localtimestamp | localtimestamp",
            "current_user | current_user",
            "session_user | session_user",
            "user | user",
            "current_schema | current_schema",
            "current_catalog | current_catalog",
            "current_role | current_role",
            "ts AT TIME ZONE 'UTC' | timezone",
            "id = 1 | ?column?",
            "id IS NULL | ?column?",
            "NOT flag | ?column?",
            "name LIKE 'a' | ?column?",
            "id BETWEEN 1 AND 2 | ?column?",
            "id IN (1,2) | ?column?",
            "(ARRAY[id])[1] | array",
            "(id) | id",
            "((id)) | id",
            "ev.id | id",
            "public.ev.id | id",
            "(ev).id | id",
            "name COLLATE \"C\" | name",
            "count(*) OVER () | count",
            "sum(id) FILTER (WHERE true) OVER () | sum",
            "pg_catalog.upper(name) | upper",
            "\"upper\"(name) | upper",
            "\"id\" | id",
            "normalize(name) | normalize",
            "CASE WHEN true THEN 1 END | case",
            "CASE WHEN true THEN 1 ELSE id END | id",
            "CASE WHEN true THEN 1 ELSE 2::text::int END | case",
            "CASE WHEN true THEN 1 ELSE (SELECT max(id) FROM dim) END | max",
            "CASE WHEN true THEN '1' ELSE current_user END | current_user",
            "coalesce(id,1) + 1 | ?column?",
            "id::int + 1 | ?column?",
            "(CASE WHEN true THEN 1 END)::int | int4",
            "now()::text | now",
            "xmlelement(name foo) | xmlelement",
            "name IS DISTINCT FROM 'a' | ?column?",
            "1::\"char\" | char",
            "true AND false | ?column?",
            "(SELECT 1)::int | ?column?",
            "CASE WHEN true THEN 1 ELSE (SELECT 1) END | ?column?",
            "(WITH c AS (SELECT 2 AS a) SELECT a AS b FROM c) | b",
            "(SELECT DISTINCT ON (id) name FROM dim) | name",
            "(VALUES (1)) | column1",
            "amt[1] | amt",
            "amt[id + 1]::text | amt",
            "B'101' | ?column?",
            "approximate count(DISTINCT id) | count",
            "CASE WHEN true THEN 1 END::numeric(5, 2)[] | numeric",
            "1::float(53) | float8",
            "name COLLATE \"C\"::text | name",
            "ts + id AT TIME ZONE 'UTC' | ?column?"
    })
    void namesAnUnaliasedExpressionAsPostgresDoes(String expression, String name) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT " + expression + " FROM ev QUALIFY ROW_NUMBER() OVER () = 1");
        String prefix = "SELECT __floci_q_1.__floci_qcol_1_1 AS ";
        assertTrue(out.startsWith(prefix), out);
        String actual = out.substring(prefix.length(), out.indexOf(" FROM (SELECT " + expression + " AS "));
        assertEquals(name, actual.startsWith("\"") ? actual.substring(1, actual.length() - 1) : actual.toLowerCase(), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"now()::timestamp(3) without time zone", "now()::timestamp(3) with time zone",
            "now()::timestamp with time zone", "CAST(ts AS time(3) with time zone)"})
    void separatesAnImplicitAliasFromATimeZoneType(String expression) {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT " + expression + " at_time FROM t QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(out.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS at_time FROM (SELECT " + expression
                + " AS __floci_qcol_1_1, "), out);
    }

    @Test
    void createsATableFromSeveralUnaliasedCasts() {
        String out = RedshiftQualifySqlRewriter.rewrite("CREATE TABLE c AS SELECT id, 1::text, 'a'::varchar FROM t "
                + "QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(out.startsWith("CREATE TABLE c AS SELECT __floci_q_1.__floci_qcol_1_1 AS id, "
                + "__floci_q_1.__floci_qcol_1_2 AS \"text\", __floci_q_1.__floci_qcol_1_3 AS \"varchar\" FROM "), out);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "SELECT id, amt INTO TEMP TABLE x FROM t   | SELECT                | INTO TEMP TABLE x",
            "SELECT DISTINCT id, amt INTO s.x FROM t   | SELECT DISTINCT       | INTO s.x",
            "SELECT id, amt INTO a, b FROM t           | SELECT                | INTO a, b",
            "SELECT INTO a, r.b id, amt FROM t         | SELECT                | INTO a, r.b",
            "SELECT INTO STRICT a DISTINCT id, amt FROM t | SELECT DISTINCT    | INTO STRICT a"
    })
    void keepsAnIntoTargetInTheOuterSelect(String select, String head, String into) {
        String out = RedshiftQualifySqlRewriter.rewrite(select + " QUALIFY ROW_NUMBER() OVER () = 1");
        assertEquals(head + " __floci_q_1.__floci_qcol_1_1 AS id, __floci_q_1.__floci_qcol_1_2 AS amt " + into
                + " FROM (SELECT id AS __floci_qcol_1_1, amt AS __floci_qcol_1_2, "
                + "(ROW_NUMBER() OVER () = 1) AS __floci_qpred_1 FROM t) AS __floci_q_1 "
                + "WHERE __floci_q_1.__floci_qpred_1", out);
    }

    @Test
    void doesNotTakeAColumnNamedIntoForATarget() {
        String out = RedshiftQualifySqlRewriter.rewrite("SELECT t.into, id AS into FROM t QUALIFY RANK() OVER () = 1");
        assertTrue(out.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS into, __floci_q_1.__floci_qcol_1_2 AS into "
                + "FROM (SELECT t.into AS __floci_qcol_1_1, id AS __floci_qcol_1_2, "), out);
    }

    @Test
    void ignoresACteOfAnEarlierStatement() {
        String cte = "WITH c AS (SELECT id FROM t) SELECT id FROM c; ";
        String select = "SELECT * FROM c QUALIFY ROW_NUMBER() OVER () = 1";
        assertEquals(cte + RedshiftQualifySqlRewriter.rewrite(select), RedshiftQualifySqlRewriter.rewrite(cte + select));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "INSERT INTO x                | ;",
            "SELECT 1 INTO v; RETURN QUERY | ;",
            "FOR r IN                     | LOOP NULL; END LOOP;"
    })
    void rewritesQualifyInARoutineBody(String before, String after) {
        String select = "SELECT id FROM t QUALIFY ROW_NUMBER() OVER () = 1";
        String routine = "CREATE OR REPLACE PROCEDURE p() AS $body$ BEGIN " + before + " %s " + after
                + " END; $body$ LANGUAGE plpgsql";
        assertEquals(routine.formatted(RedshiftQualifySqlRewriter.rewrite(select)),
                RedshiftQualifySqlRewriter.rewrite(routine.formatted(select)));
        String block = "DO $$ BEGIN " + before + " %s " + after + " END $$";
        assertEquals(block.formatted(RedshiftQualifySqlRewriter.rewrite(select)),
                RedshiftQualifySqlRewriter.rewrite(block.formatted(select)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT $$SELECT id FROM t QUALIFY ROW_NUMBER() OVER () = 1$$",
            "CREATE FUNCTION f(int) RETURNS int AS $$ # SELECT id FROM t QUALIFY RANK() OVER () = 1\n$$ LANGUAGE plpythonu"
    })
    void leavesQualifyInOtherDollarQuotedText(String sql) {
        assertEquals(sql, RedshiftQualifySqlRewriter.rewrite(sql));
    }

    @Test
    void handlesPartialColumnAliasListsSafely() {
        String sub = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM (SELECT id, amt FROM t) AS s(x) QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(sub.contains("s.x AS __floci_qcol_1_1, s.amt AS __floci_qcol_1_2"), sub);
        assertTrue(sub.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS x, __floci_q_1.__floci_qcol_1_2 AS amt"),
                sub);

        String cte = RedshiftQualifySqlRewriter.rewrite(
                "WITH c(x) AS (SELECT id, amt FROM t) SELECT * FROM c QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(cte.contains("c.x AS __floci_qcol_1_1, c.amt AS __floci_qcol_1_2"), cte);
        assertTrue(cte.contains("SELECT __floci_q_1.__floci_qcol_1_1 AS x, __floci_q_1.__floci_qcol_1_2 AS amt"), cte);
    }

    @Test
    void preservesUnaliasedCastOutputColumnNames() {
        String doubleColon = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id::text FROM t QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(doubleColon.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS id FROM "), doubleColon);

        String castAs = RedshiftQualifySqlRewriter.rewrite(
                "SELECT CAST(id AS text) FROM t QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(castAs.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS id FROM "), castAs);

        String combined = RedshiftQualifySqlRewriter.rewrite(
                "SELECT t.id::integer, CAST(t.name AS character varying(50)), id::text::varchar, (id)::text "
                        + "FROM t QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(combined.startsWith(
                "SELECT __floci_q_1.__floci_qcol_1_1 AS id, "
                        + "__floci_q_1.__floci_qcol_1_2 AS name, "
                        + "__floci_q_1.__floci_qcol_1_3 AS id, "
                        + "__floci_q_1.__floci_qcol_1_4 AS id FROM "), combined);

        String exprCasts = RedshiftQualifySqlRewriter.rewrite(
                "SELECT (a + b)::text, id::text + 'x' FROM t QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(exprCasts.startsWith(
                "SELECT __floci_q_1.__floci_qcol_1_1 AS \"text\", "
                        + "__floci_q_1.__floci_qcol_1_2 AS \"?column?\" FROM "), exprCasts);

        String ctas = RedshiftQualifySqlRewriter.rewrite(
                "CREATE TABLE out_t AS SELECT id::text, CAST(name AS varchar(20)) FROM t "
                        + "QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(ctas.startsWith(
                "CREATE TABLE out_t AS SELECT __floci_q_1.__floci_qcol_1_1 AS id, "
                        + "__floci_q_1.__floci_qcol_1_2 AS name FROM "), ctas);
    }

    @Test
    void doesNotExpandQualifierOrFunctionNameMatchingAlias() {
        String sql = "SELECT id, 1 AS amt FROM t QUALIFY t.amt = 2 AND amt(id) > 0";
        String out = RedshiftQualifySqlRewriter.rewrite(sql);
        assertTrue(out.contains("(t.amt = 2 AND amt(id) > 0) AS __floci_qpred_1"), out);
    }

    @Test
    void handlesWithinGroupInCteDerivedTableAndUnaliasedSubquery() {
        String cte = RedshiftQualifySqlRewriter.rewrite(
                "WITH c AS (SELECT id, LISTAGG(name, ',') WITHIN GROUP (ORDER BY name) AS names FROM t GROUP BY id) "
                        + "SELECT * FROM c QUALIFY ROW_NUMBER() OVER (ORDER BY id) = 1");
        assertTrue(cte.contains("c.id AS __floci_qcol_1_1, c.names AS __floci_qcol_1_2"), cte);
        assertTrue(cte.contains("SELECT __floci_q_1.__floci_qcol_1_1 AS id, __floci_q_1.__floci_qcol_1_2 AS names"), cte);
        assertFalse(cte.contains("c.WITHIN"), cte);

        String derived = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM (SELECT id, LISTAGG(name, ',') WITHIN GROUP (ORDER BY name) AS names FROM t GROUP BY id) s "
                        + "QUALIFY ROW_NUMBER() OVER (ORDER BY id) = 1");
        assertTrue(derived.contains("s.id AS __floci_qcol_1_1, s.names AS __floci_qcol_1_2"), derived);
        assertTrue(derived.contains("SELECT __floci_q_1.__floci_qcol_1_1 AS id, __floci_q_1.__floci_qcol_1_2 AS names"), derived);
        assertFalse(derived.contains("s.WITHIN"), derived);

        String unaliased = RedshiftQualifySqlRewriter.rewrite(
                "SELECT (SELECT LISTAGG(name, ',') WITHIN GROUP (ORDER BY name) FROM t) FROM u "
                        + "QUALIFY ROW_NUMBER() OVER () = 1");
        assertTrue(unaliased.startsWith("SELECT __floci_q_1.__floci_qcol_1_1 AS LISTAGG FROM "), unaliased);
        assertFalse(unaliased.contains("AS WITHIN"), unaliased);
    }

    @Test
    void treatsLeftAndRightCallsAsFunctions() {
        String leftQualify = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id, sku FROM t QUALIFY LEFT(sku, 2) = 'AB' AND ROW_NUMBER() OVER (ORDER BY id) = 1");
        assertTrue(leftQualify.contains("(LEFT(sku, 2) = 'AB' AND ROW_NUMBER() OVER (ORDER BY id) = 1) "
                + "AS __floci_qpred_1"), leftQualify);

        String rightQualify = RedshiftQualifySqlRewriter.rewrite(
                "SELECT id, sku FROM t QUALIFY RIGHT(sku, 2) = 'CD' AND ROW_NUMBER() OVER (ORDER BY id) = 1");
        assertTrue(rightQualify.contains("(RIGHT(sku, 2) = 'CD' AND ROW_NUMBER() OVER (ORDER BY id) = 1) "
                + "AS __floci_qpred_1"), rightQualify);

        String leftJoinOn = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM a JOIN b ON LEFT(a.zip, 5) = b.zip QUALIFY ROW_NUMBER() OVER (ORDER BY a.id) = 1");
        assertTrue(leftJoinOn.contains("a AS __floci_qstar_1_1, b AS __floci_qstar_1_2"), leftJoinOn);
        assertTrue(leftJoinOn.contains("ON LEFT(a.zip, 5) = b.zip"), leftJoinOn);

        String rightJoinOn = RedshiftQualifySqlRewriter.rewrite(
                "SELECT * FROM a JOIN b ON RIGHT(a.zip, 4) = b.zip QUALIFY ROW_NUMBER() OVER (ORDER BY a.id) = 1");
        assertTrue(rightJoinOn.contains("a AS __floci_qstar_1_1, b AS __floci_qstar_1_2"), rightJoinOn);
        assertTrue(rightJoinOn.contains("ON RIGHT(a.zip, 4) = b.zip"), rightJoinOn);

        String tableAliasBeforeLeftJoin = "SELECT id FROM t qualify LEFT JOIN u ON u.id = t.id";
        assertSame(tableAliasBeforeLeftJoin, RedshiftQualifySqlRewriter.rewrite(tableAliasBeforeLeftJoin));
    }

    @Test
    void rewritesQualifiedStarOverJoinUsing() {
        String sql = "SELECT o.* FROM orders o JOIN customers c USING (cid) "
                + "QUALIFY ROW_NUMBER() OVER (ORDER BY o.id) = 1";
        String out = RedshiftQualifySqlRewriter.rewrite(sql);
        assertTrue(out.startsWith("SELECT (__floci_q_1.__floci_qstar_1_1).* FROM "
                + "(SELECT o AS __floci_qstar_1_1, "), out);
        assertTrue(out.contains("FROM orders o JOIN customers c USING (cid)"), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 'QUALIFY ROW_NUMBER() OVER () = 1' FROM t",
            "SELECT id /* QUALIFY x = 1 */ FROM t",
            "SELECT id FROM t -- QUALIFY x = 1",
            "SELECT \"qualify\" FROM t",
            "SELECT qualify FROM t",
            "SELECT 1 AS qualify",
            "SELECT 1 qualify FROM t",
            "SELECT id FROM t WHERE qualify = 1",
            "SELECT id FROM t WHERE a = 1 AND qualify > 0",
            "SELECT id FROM t HAVING qualify > 0",
            "SELECT id FROM a JOIN b ON a.qualify = b.id",
            "SELECT id FROM t AS qualify WHERE id = 1",
            "SELECT id FROM t qualify WHERE id = 1",
            "SELECT * FROM a NATURAL JOIN b QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT * FROM a JOIN b USING (id) QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT * FROM t AS a(x) QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT a.* FROM t AS a(x) QUALIFY ROW_NUMBER() OVER () = 1",
            "CREATE TABLE out_t AS SELECT * FROM t AS a(x) QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT * FROM (SELECT * FROM t) AS s(x) QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT * FROM generate_series(1, 5) g QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT * FROM (SELECT * FROM t) s QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT * FROM unnest(ARRAY[1, 2]) WITH ORDINALITY AS t QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT id FROM t WHERE s = 'unclosed QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT id FROM t WHERE s = 'abc'' QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT id FROM t WHERE s = E'abc\\' QUALIFY ROW_NUMBER() OVER () = 1",
            "SELECT \"abc\"\" FROM t QUALIFY ROW_NUMBER() OVER () = 1"
    })
    void leavesNonQualifyAndUnsafeStatementsUnchanged(String sql) {
        assertSame(sql, RedshiftQualifySqlRewriter.rewrite(sql));
    }
}
