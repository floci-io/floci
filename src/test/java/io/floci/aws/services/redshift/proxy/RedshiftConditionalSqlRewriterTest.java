package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftConditionalSqlRewriterTest {

    @Test
    void rewritesNvlWithTwoOrMoreArgumentsAndLeavesOneArgUntouched() {
        assertEquals("SELECT COALESCE(a, b)", RedshiftConditionalSqlRewriter.rewrite("SELECT NVL(a, b)"));
        assertEquals("SELECT COALESCE(a, b, c)", RedshiftConditionalSqlRewriter.rewrite("SELECT nvl(a, b, c)"));
        assertEquals("SELECT NVL(a)", RedshiftConditionalSqlRewriter.rewrite("SELECT NVL(a)"));
    }

    @Test
    void rewritesNvl2WithThreeArgumentsAndLeavesOtherAritiesUntouched() {
        assertEquals("SELECT (CASE WHEN (e) IS NOT NULL THEN (a) ELSE (b) END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT NVL2(e, a, b)"));
        assertEquals("SELECT NVL2(e, a)", RedshiftConditionalSqlRewriter.rewrite("SELECT NVL2(e, a)"));
        assertEquals("SELECT NVL2(e, a, b, c)", RedshiftConditionalSqlRewriter.rewrite("SELECT NVL2(e, a, b, c)"));
    }

    @Test
    void rewritesDecodeWithThreeOrMoreArgsAndPreservesTwoArgPostgresDecode() {
        assertEquals("SELECT (CASE WHEN (e) IS NOT DISTINCT FROM (1) THEN ('one') ELSE (NULL) END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(e, 1, 'one')"));
        assertEquals("SELECT (CASE WHEN (e) IS NOT DISTINCT FROM (1) THEN ('one') ELSE ('other') END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(e, 1, 'one', 'other')"));
        assertEquals(
                "SELECT (CASE floci_internal.decode_index(ARRAY[(e), (1), (2)])"
                        + " WHEN 2 THEN ('one') WHEN 3 THEN ('two') ELSE ('other') END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(e, 1, 'one', 2, 'two', 'other')"));
        assertEquals("SELECT decode('6162', 'hex')",
                RedshiftConditionalSqlRewriter.rewrite("SELECT decode('6162', 'hex')"));
        assertEquals("SELECT pg_catalog.decode('YWJj', 'base64')",
                RedshiftConditionalSqlRewriter.rewrite("SELECT pg_catalog.decode('YWJj', 'base64')"));
    }

    @Test
    void handlesNestedCallsAndSchemaQualification() {
        String sql = "SELECT NVL(NVL2(a, DECODE(b, 1, 'x', 'y'), 'z'), 'w')";
        String expected = "SELECT COALESCE((CASE WHEN (a) IS NOT NULL THEN"
                + " ((CASE WHEN (b) IS NOT DISTINCT FROM (1) THEN ('x') ELSE ('y') END)) ELSE ('z') END), 'w')";
        assertEquals(expected, RedshiftConditionalSqlRewriter.rewrite(sql));

        assertEquals("SELECT COALESCE(a, b)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT pg_catalog.nvl(a, b)"));
        assertEquals("SELECT myschema.nvl(a, b)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT myschema.nvl(a, b)"));
        assertEquals("SELECT public.decode(a, 1, 'x')",
                RedshiftConditionalSqlRewriter.rewrite("SELECT public.decode(a, 1, 'x')"));
    }

    @Test
    void ignoresQuotedIdentifiersStringsCommentsDdlAndMalformedCalls() {
        assertEquals("SELECT \"NVL\"(a, b)", RedshiftConditionalSqlRewriter.rewrite("SELECT \"NVL\"(a, b)"));
        assertEquals("SELECT 'NVL(a, b)' -- DECODE(a, 1, 2)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT 'NVL(a, b)' -- DECODE(a, 1, 2)"));
        assertEquals("SELECT /* NVL(a, b) */ 1",
                RedshiftConditionalSqlRewriter.rewrite("SELECT /* NVL(a, b) */ 1"));
        assertEquals("CREATE FUNCTION nvl(a int, b int) RETURNS int AS $$ SELECT a $$ LANGUAGE sql",
                RedshiftConditionalSqlRewriter.rewrite(
                        "CREATE FUNCTION nvl(a int, b int) RETURNS int AS $$ SELECT a $$ LANGUAGE sql"));
        assertEquals("SELECT NVL(a, b", RedshiftConditionalSqlRewriter.rewrite("SELECT NVL(a, b"));
        assertEquals("SELECT NVL(a, )", RedshiftConditionalSqlRewriter.rewrite("SELECT NVL(a, )"));
    }

    @Test
    void rewritesInsideSqlAndPlpgsqlBodiesAndSkipsOtherLanguages() {
        String proc = "CREATE PROCEDURE p(x int) AS $$ BEGIN PERFORM NVL(x, 1); END; $$ LANGUAGE plpgsql";
        assertEquals("CREATE PROCEDURE p(x int) AS $$ BEGIN PERFORM COALESCE(x, 1); END; $$ LANGUAGE plpgsql",
                RedshiftConditionalSqlRewriter.rewrite(proc));

        String doBlock = "DO $tag$ BEGIN PERFORM NVL2(1, 'a', 'b'); END; $tag$;";
        assertEquals("DO $tag$ BEGIN PERFORM (CASE WHEN (1) IS NOT NULL THEN ('a') ELSE ('b') END); END; $tag$;",
                RedshiftConditionalSqlRewriter.rewrite(doBlock));

        String py = "CREATE FUNCTION f(x int) RETURNS int AS $$ return NVL(x, 1) $$ LANGUAGE plpythonu";
        assertEquals(py, RedshiftConditionalSqlRewriter.rewrite(py));
    }

    @Test
    void chainsWithDateSqlRewriterThroughInterceptor() {
        String sql = "SELECT NVL(DATEADD(day, 1, SYSDATE), SYSDATE)";
        assertEquals("SELECT COALESCE(DATEADD('day', 1, pg_catalog.sysdate()), pg_catalog.sysdate())",
                RedshiftSqlInterceptor.rewrite(sql));

        String ddl = "CREATE TABLE t (x int DEFAULT NVL(1, 2) ENCODE az64) DISTKEY(x)";
        assertEquals("CREATE TABLE t (x int DEFAULT COALESCE(1, 2) )",
                RedshiftSqlInterceptor.rewrite(ddl).replaceAll("\\s+\\)", " )"));
    }

    @Test
    void preservesTrailingLineCommentsInsideArguments() {
        String nvl = "SELECT NVL(\n    a, -- primary\n    b -- fallback\n)";
        assertEquals("SELECT COALESCE(a, -- primary\n    b -- fallback\n)",
                RedshiftConditionalSqlRewriter.rewrite(nvl));

        String nvl2 = "SELECT NVL2(\n    a -- check\n    , 'yes', 'no'\n)";
        assertEquals("SELECT (CASE WHEN (a -- check\n) IS NOT NULL THEN ('yes') ELSE ('no') END)",
                RedshiftConditionalSqlRewriter.rewrite(nvl2));
    }

    @Test
    void handlesArrayLiteralsAndAdditionalDecodeAndNestedCases() {
        assertEquals("SELECT (CASE WHEN (x) IS NOT NULL THEN (ARRAY[1, 2]) ELSE (ARRAY[3, 4]) END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT NVL2(x, ARRAY[1, 2], ARRAY[3, 4])"));
        assertEquals(
                "SELECT (CASE WHEN (x) IS NOT DISTINCT FROM (ARRAY[1, 2]) THEN ('yes') ELSE ('no') END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(x, ARRAY[1, 2], 'yes', 'no')"));
        assertEquals(
                "SELECT (CASE floci_internal.decode_index(ARRAY[(e), (1), (2)])"
                        + " WHEN 2 THEN ('one') WHEN 3 THEN ('two') ELSE (NULL) END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(e, 1, 'one', 2, 'two')"));
        assertEquals("SELECT decode(COALESCE(a, '6162'), 'hex')",
                RedshiftConditionalSqlRewriter.rewrite("SELECT decode(NVL(a, '6162'), 'hex')"));
    }

    @Test
    void ignoresDdlDmlObjectNamesIfExistsPgCatalogAndDollarQuotedStrings() {
        for (String sql : new String[]{
                "CREATE FUNCTION pg_catalog.nvl(a int, b int) RETURNS int AS $$ SELECT a $$ LANGUAGE sql",
                "DROP FUNCTION IF EXISTS nvl(int, int)",
                "DROP FUNCTION IF EXISTS pg_catalog.nvl(int, int)",
                "CREATE TABLE nvl (a int, b int)",
                "INSERT INTO nvl (a, b) VALUES (1, 2)",
                "WITH nvl (a, b) AS (SELECT 1, 2) SELECT * FROM nvl",
                "SELECT * FROM t AS nvl(a, b)",
                "SELECT $$NVL(a, b)$$"
        }) {
            assertEquals(sql, RedshiftConditionalSqlRewriter.rewrite(sql), sql);
        }

        assertEquals("SELECT * FROM t1 JOIN t2 ON COALESCE(t1.a, 0) = t2.a",
                RedshiftConditionalSqlRewriter.rewrite("SELECT * FROM t1 JOIN t2 ON NVL(t1.a, 0) = t2.a"));
    }

    @Test
    void nvl2CastsTheNullArmWhenTheOtherArmIsCharacterData() {
        for (String arm : new String[] {
                "'abc'", "'abc'::varchar(10)", "t.c::character varying", "\"C\"::text", "CAST(a + 1 AS char(5))"}) {
            assertEquals("SELECT (CASE WHEN (e) IS NOT NULL THEN (" + arm + ") ELSE ((1234)::varchar) END)",
                    RedshiftConditionalSqlRewriter.rewrite("SELECT NVL2(e, " + arm + ", 1234)"), arm);
        }
        for (String arm : new String[] {
                "a", "1", "NULL", "a = b::varchar", "'5'::int", "CAST(a AS int)", "CAST(a AS text) = CAST(b AS text)"}) {
            assertEquals("SELECT (CASE WHEN (e) IS NOT NULL THEN (" + arm + ") ELSE (1234) END)",
                    RedshiftConditionalSqlRewriter.rewrite("SELECT NVL2(e, " + arm + ", 1234)"), arm);
        }
        assertEquals("SELECT (CASE WHEN (e) IS NOT NULL THEN ('abc') ELSE (NULL) END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT NVL2(e, 'abc', NULL)"));
    }

    @Test
    void decodeComparesAPlainValueInOrderWhenASearchIsMoreThanALiteral() {
        assertEquals("SELECT (CASE WHEN (t.n::int) IS NOT DISTINCT FROM (0) THEN ('zero')"
                        + " WHEN (t.n::int) IS NOT DISTINCT FROM (1/n) THEN ('one') ELSE ('other') END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(t.n::int, 0, 'zero', 1/n, 'one', 'other')"));
        assertTrue(RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE($1::int, a, 'a', b, 'b')")
                .contains("WHEN ($1::int) IS NOT DISTINCT FROM (b)"));
        for (String plain : List.of("-1", "- 1.5", "+.5", "-1e-5", "-1::int", "n::numeric(10, 2)", "n::numeric(10,2)::int",
                "CAST(n AS int)", "cast(-1 as decimal(10,2))", "CAST(CAST(t.n AS bigint) AS character varying(20))",
                "CAST($1 AS timestamp(3) with time zone)", "CAST((-1) AS int)", "((t.n))::int",
                "CAST(($1) AS int)", "('1.5')::numeric(10,2)",
                "CAST(n AS pg_catalog.numeric(10,2))", "n::\"pg_catalog\".\"numeric\"(10,2)")) {
            assertEquals("SELECT (CASE WHEN (" + plain + ") IS NOT DISTINCT FROM (0) THEN ('zero')"
                            + " WHEN (" + plain + ") IS NOT DISTINCT FROM (1/n) THEN ('one') ELSE (NULL) END)",
                    RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(" + plain + ", 0, 'zero', 1/n, 'one')"));
        }
        for (String costlyOrUntyped : List.of("random()", "a || b", "(SELECT 1)", "$1", "'1.5'", "-random()", "1 - 1",
                "random()::numeric(10,2)", "CAST(random() AS int)", "CAST((SELECT 1) AS int)", "((SELECT n FROM t))",
                "b::bool AND f(1)", "(f)(1)", "n IN (1)", "($1)", "('1.5')", "(( $1 ))", "(')')")) {
            assertEquals("SELECT (CASE floci_internal.decode_index(ARRAY[(" + costlyOrUntyped + "), (0), (1/n)])"
                            + " WHEN 2 THEN ('zero') WHEN 3 THEN ('one') ELSE (NULL) END)",
                    RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(" + costlyOrUntyped + ", 0, 'zero', 1/n, 'one')"));
        }
        assertEquals("SELECT (CASE floci_internal.decode_index(ARRAY[(n), (-1.5), ('2'), (NULL)])"
                        + " WHEN 2 THEN (a) WHEN 3 THEN (b) WHEN 4 THEN (c) ELSE (NULL) END)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT DECODE(n, -1.5, a, '2', b, NULL, c)"));
    }

    @Test
    void nestedDecodeGrowsLinearlyAndKeepsOneCopyOfItsFirstArgument() {
        String expression = "nextval('s')";
        for (int i = 0; i < 40; i++) {
            expression = "DECODE(" + expression + ", 1, 2, 3, 4)";
        }
        String rewritten = RedshiftConditionalSqlRewriter.rewrite("SELECT " + expression);
        assertEquals(rewritten.indexOf("nextval"), rewritten.lastIndexOf("nextval"));
        assertTrue(rewritten.length() < 40 * 150, "length " + rewritten.length());
        assertFalse(rewritten.contains("DECODE("));
    }

    @Test
    void stopsRewritingBelowTheExpressionNestingLimit() {
        assertFalse(RedshiftConditionalSqlRewriter.rewrite("SELECT " + nestedNvl(100)).contains("NVL("));

        String rewritten = RedshiftConditionalSqlRewriter.rewrite("SELECT " + nestedNvl(5000));
        assertTrue(rewritten.startsWith("SELECT COALESCE(COALESCE("));
        assertTrue(rewritten.contains("COALESCE(NVL(NVL("));
    }

    private static String nestedNvl(int depth) {
        return "NVL(".repeat(depth) + "a" + ", 1)".repeat(depth);
    }

    @Test
    void rewritesCallsQualifiedWithQuotedPgCatalogOnly() {
        assertEquals("SELECT COALESCE(1, 2)",
                RedshiftConditionalSqlRewriter.rewrite("SELECT \"pg_catalog\".nvl(1, 2)"));
        for (String sql : new String[] {
                "SELECT \"PG_CATALOG\".nvl(1, 2)", "SELECT \"other\".nvl(1, 2)", "SELECT db.\"pg_catalog\".nvl(1, 2)"}) {
            assertEquals(sql, RedshiftConditionalSqlRewriter.rewrite(sql));
        }
    }

    @Test
    void failsOpenOnStatementBoundaryInsideUnclosedCall() {
        String sql = "SELECT NVL(a, b; SELECT NVL(c, d)";
        assertEquals("SELECT NVL(a, b; SELECT COALESCE(c, d)",
                RedshiftConditionalSqlRewriter.rewrite(sql));
    }
}
