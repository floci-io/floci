package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        assertTrue(sub.contains("((a + b) > (SELECT MAX(total) FROM summary) AND ROW_NUMBER() OVER () = 1) "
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
    void expandsSelectListAliasesInGroupBy() {
        String sql = "SELECT date_trunc('day', ts) AS d, count(*) FROM t "
                + "GROUP BY d QUALIFY ROW_NUMBER() OVER (ORDER BY count(*) DESC) = 1";
        String out = RedshiftQualifySqlRewriter.rewrite(sql);
        assertTrue(out.contains("GROUP BY (date_trunc('day', ts))"), out);
        assertTrue(out.contains("__floci_q_1.__floci_qcol_1_1 AS d"), out);

        String multiAndQuoted = "SELECT date_trunc('day', ts) AS \"Day\", region FROM t "
                + "GROUP BY \"Day\", region QUALIFY ROW_NUMBER() OVER (ORDER BY region) = 1";
        String multiOut = RedshiftQualifySqlRewriter.rewrite(multiAndQuoted);
        assertTrue(multiOut.contains("GROUP BY (date_trunc('day', ts)), region"), multiOut);
        assertTrue(multiOut.contains("__floci_q_1.__floci_qcol_1_1 AS \"Day\""), multiOut);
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
            "EXTRACT(year FROM ts)     | year",
            "date_part(year, ts)       | year",
            "datediff(day, a, b)       | day",
            "a - INTERVAL '1' day      | day",
            "DATE '2025-01-01'         | date",
            "(SELECT max(v) FROM x)    | v"
    })
    void aliasNamedLikeATypeFunctionOrDatepartOfItsExpressionIsStillExpanded(String expression, String alias) {
        String out = RedshiftQualifySqlRewriter.rewrite("SELECT " + expression + " AS " + alias
                + " FROM t GROUP BY " + alias + " QUALIFY RANK() OVER (ORDER BY " + alias + ") = 1");
        assertTrue(out.contains("(RANK() OVER (ORDER BY (" + expression + ")) = 1) AS __floci_qpred_1"), out);
        assertTrue(out.contains("GROUP BY (" + expression + "))"), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"time", "first", "last", "rows", "range", "current", "row", "zone", "at", "no", "filter",
            "over", "by", "escape", "window", "fetch", "exclude", "symmetric"})
    void expandsAnAliasRedshiftDoesNotReserve(String alias) {
        String out = RedshiftQualifySqlRewriter.rewrite("SELECT f(ts) AS " + alias + " FROM t QUALIFY "
                + "ROW_NUMBER() OVER (PARTITION BY " + alias + " ORDER BY " + alias + " DESC) = 1 AND " + alias
                + " BETWEEN 1 AND 3");
        assertTrue(out.contains("(ROW_NUMBER() OVER (PARTITION BY (f(ts)) ORDER BY (f(ts)) DESC) = 1 AND (f(ts)) "
                + "BETWEEN 1 AND 3) AS __floci_qpred_1"), out);
    }

    @Test
    void columnRedshiftDoesNotReserveTakesPriorityOverItsAlias() {
        String out = RedshiftQualifySqlRewriter.rewrite(
                "SELECT date_trunc('hour', time) AS time, count(*) FROM t GROUP BY time "
                        + "QUALIFY ROW_NUMBER() OVER (ORDER BY time) = 1");
        assertTrue(out.contains("(ROW_NUMBER() OVER (ORDER BY time) = 1) AS __floci_qpred_1"), out);
        assertTrue(out.contains("GROUP BY time)"), out);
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
        assertTrue(out.contains("AND " + condition.replaceAll("\\bd\\b", "(f(u))") + ") AS __floci_qpred_1"), out);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "d, region                         | (f(ts)), region",
            "(d)                               | ((f(ts)))",
            "ROLLUP (d, region)                | ROLLUP ((f(ts)), region)",
            "CUBE(d)                           | CUBE((f(ts)))",
            "GROUPING SETS ((d, region), d, ()) | GROUPING SETS (((f(ts)), region), (f(ts)), ())",
            "upper(d)                          | upper(d)",
            "d + 1, d                          | d + 1, (f(ts))",
            "(d) + 1                           | (d) + 1"
    })
    void groupByExpandsOnlyABareAlias(String groupBy, String expected) {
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
                "SELECT __floci_q_1.__floci_qcol_1_1 AS \"?column?\", "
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
