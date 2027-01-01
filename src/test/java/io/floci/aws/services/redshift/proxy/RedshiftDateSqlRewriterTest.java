package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class RedshiftDateSqlRewriterTest {

    static Stream<String> supportedDateparts() {
        return RedshiftDateSqlRewriter.SUPPORTED_DATEPART_WORDS.stream().sorted();
    }

    @ParameterizedTest
    @MethodSource("supportedDateparts")
    void rewritesEveryDocumentedDatepartForDateaddAndDatediff(String datepart) {
        String lower = datepart.toLowerCase(Locale.ROOT);
        String upper = datepart.toUpperCase(Locale.ROOT);

        assertEquals(
                "SELECT DATEADD('" + lower + "', 1, '2025-01-01')",
                RedshiftDateSqlRewriter.rewrite("SELECT DATEADD(" + upper + ", 1, '2025-01-01')"));
        assertEquals(
                "SELECT datediff('" + lower + "', '2025-01-01', '2025-01-02')",
                RedshiftDateSqlRewriter.rewrite("SELECT datediff(" + datepart + ", '2025-01-01', '2025-01-02')"));
    }

    @Test
    void rewritesExtractOnlyDatepartsSoDatabaseReportsUnsupportedDatepart() {
        assertEquals(
                "SELECT DATEADD('dow', 1, '2025-01-01')",
                RedshiftDateSqlRewriter.rewrite("SELECT DATEADD(dow, 1, '2025-01-01')"));
        assertEquals(
                "SELECT DATEDIFF('epoch', '2025-01-01', '2025-01-02')",
                RedshiftDateSqlRewriter.rewrite("SELECT DATEDIFF(epoch, '2025-01-01', '2025-01-02')"));
    }

    static Stream<String> datePartDateparts() {
        return Stream.concat(RedshiftDateSqlRewriter.SUPPORTED_DATEPART_WORDS.stream(),
                RedshiftDateSqlRewriter.EXTRACT_ONLY_DATEPART_WORDS.stream()).sorted();
    }

    @ParameterizedTest
    @MethodSource("datePartDateparts")
    void rewritesEveryDocumentedDatepartForDatePart(String datepart) {
        String upper = datepart.toUpperCase(Locale.ROOT);

        assertEquals("SELECT pgdate_part('" + datepart + "', ts) FROM ev",
                RedshiftDateSqlRewriter.rewrite("SELECT DATE_PART(" + upper + ", ts) FROM ev"));
        assertEquals("SELECT PGDATE_PART('" + datepart + "', ts) FROM ev",
                RedshiftDateSqlRewriter.rewrite("SELECT PGDATE_PART(" + datepart + ", ts) FROM ev"));
    }

    @Test
    void rewritesDatePartWithAQuotedDatepartAParameterOrAQualifiedName() {
        assertEquals("SELECT pgdate_part('dayofweek', ts), pgdate_part($1, ts), pg_catalog.pgdate_part('w', ts)",
                RedshiftDateSqlRewriter.rewrite(
                        "SELECT date_part('dayofweek', ts), date_part($1, ts), pg_catalog.date_part(w, ts)"));
        assertEquals("SELECT pgdate_part('year', dateadd('day', 1, pg_catalog.sysdate()))",
                RedshiftDateSqlRewriter.rewrite("SELECT date_part(year, dateadd(day, 1, sysdate))"));
    }

    @Test
    void quotesUnsupportedBareDatepartWordsInDatePartSoDatabaseReports0A000() {
        assertEquals("SELECT pgdate_part('isodow', TIMESTAMP '2022-01-01')",
                RedshiftDateSqlRewriter.rewrite("SELECT DATE_PART(isodow, TIMESTAMP '2022-01-01')"));
        assertEquals("SELECT PGDATE_PART('fortnight', ts)",
                RedshiftDateSqlRewriter.rewrite("SELECT PGDATE_PART(fortnight, ts)"));
        assertEquals("SELECT pgdate_part(NULL, ts), pgdate_part(t.unit, ts), pgdate_part(\"col\", ts), "
                        + "pgdate_part(123, ts), pgdate_part($1, ts)",
                RedshiftDateSqlRewriter.rewrite(
                        "SELECT date_part(NULL, ts), date_part(t.unit, ts), date_part(\"col\", ts), "
                                + "date_part(123, ts), date_part($1, ts)"));
    }

    @Test
    void rewritesDatePartInARoutineBody() {
        assertEquals("CREATE PROCEDURE p() AS $$ BEGIN PERFORM pgdate_part('year', now()); END $$ LANGUAGE plpgsql",
                RedshiftDateSqlRewriter.rewrite(
                        "CREATE PROCEDURE p() AS $$ BEGIN PERFORM date_part(year, now()); END $$ LANGUAGE plpgsql"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT date_part, pgdate_part FROM t",
            "SELECT myschema.date_part(year, ts) FROM ev",
            "SELECT date_part_year(d) FROM ev",
            "SELECT 'date_part(year, ts)' -- date_part(year, ts)",
            "CREATE TABLE date_part (year, ts)",
            "CREATE TABLE IF NOT EXISTS date_part (year INT, ts TIMESTAMP)",
            "INSERT INTO date_part (year, ts) VALUES (1, NULL)",
            "DROP FUNCTION date_part(text, timestamp)"
    })
    void leavesDatePartAloneWhenItIsNotTheFunctionCall(String sql) {
        assertSame(sql, RedshiftDateSqlRewriter.rewrite(sql));
    }

    @Test
    void returnsSameInstanceWhenNothingMatches() {
        String sql = "SELECT id, name FROM orders WHERE amount > 10";
        assertSame(sql, RedshiftDateSqlRewriter.rewrite(sql));
        assertSame("", RedshiftDateSqlRewriter.rewrite(""));
    }

    @Test
    void rewritesNestedCallsAndSysdateAndPlaceholders() {
        assertEquals(
                "SELECT dateadd('day', $1, dateadd('month', $2, pg_catalog.sysdate()))",
                RedshiftDateSqlRewriter.rewrite("SELECT dateadd(day, $1, dateadd(month, $2, sysdate))"));
        assertEquals(
                "SELECT datediff('day', :start_date, pg_catalog.sysdate()) WHERE created_at > :sysdate",
                RedshiftDateSqlRewriter.rewrite(
                        "SELECT datediff(day, :start_date, sysdate) WHERE created_at > :sysdate"));
        assertEquals(
                "SELECT pg_catalog.dateadd('week', 2, pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite("SELECT pg_catalog.dateadd(week, 2, pg_catalog.sysdate)"));
    }

    @Test
    void leavesAlreadyQuotedDatepartsAlone() {
        String sql = "SELECT dateadd('day', 1, '2025-01-01'), datediff('month', a, b) FROM events";
        assertSame(sql, RedshiftDateSqlRewriter.rewrite(sql));
    }

    @Test
    void rewritesSysdateInExpressionsAndAssignments() {
        assertEquals("SELECT pg_catalog.sysdate()", RedshiftDateSqlRewriter.rewrite("SELECT sysdate"));
        assertEquals("SELECT pg_catalog.sysdate() AS now_ts",
                RedshiftDateSqlRewriter.rewrite("SELECT sysdate AS now_ts"));
        assertEquals("SELECT * FROM events WHERE created_at <= pg_catalog.sysdate()",
                RedshiftDateSqlRewriter.rewrite("SELECT * FROM events WHERE created_at <= sysdate"));
        assertEquals("INSERT INTO events (created_at) VALUES (pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite("INSERT INTO events (created_at) VALUES (sysdate)"));
        assertEquals("UPDATE events SET created_at = pg_catalog.sysdate() WHERE id = 1",
                RedshiftDateSqlRewriter.rewrite("UPDATE events SET created_at = sysdate WHERE id = 1"));
        assertEquals("CREATE TABLE events (id int, created_at timestamp DEFAULT pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite("CREATE TABLE events (id int, created_at timestamp DEFAULT sysdate)"));
    }

    @Test
    void leavesLiteralsCommentsAndQuotedIdentifiersAlone() {
        for (String sql : new String[] {
                "SELECT 'dateadd(day, 1, sysdate)'",
                "SELECT E'it\\'s sysdate and dateadd(day, 1, now())'",
                "SELECT $$dateadd(day, 1, sysdate)$$",
                "SELECT $tag$datediff(day, a, sysdate)$tag$",
                "SELECT 1 -- dateadd(day, 1, sysdate)\n",
                "SELECT 1 /* outer /* inner sysdate */ dateadd(day, 1, now()) */",
                "SELECT \"sysdate\", \"day\" FROM events",
                "SELECT t.sysdate, t.day FROM events t",
                "SELECT t.dateadd(day, 1, x) FROM events t",
                "SELECT 1 sysdate",
                "SELECT col sysdate FROM events",
                "SELECT 'x' sysdate",
                "SELECT a::sysdate FROM events",
                "SELECT * FROM sysdate",
                "WITH sysdate AS (SELECT 1) SELECT * FROM sysdate",
                "WITH a AS (SELECT 1), sysdate AS (SELECT 2) SELECT * FROM a",
                "ALTER TABLE events RENAME COLUMN old_col TO sysdate",
                "SELECT 1 AS sysdate"
        }) {
            assertSame(sql, RedshiftDateSqlRewriter.rewrite(sql), sql);
        }
    }

    @Test
    void preservesDayAndSysdateColumnNamesWhileRewritingFunctionSyntax() {
        assertEquals(
                "SELECT day, dateadd('day', day, ts) FROM events",
                RedshiftDateSqlRewriter.rewrite("SELECT day, dateadd(day, day, ts) FROM events"));
        assertEquals(
                "CREATE TABLE t (sysdate timestamp, day int, created_at timestamp DEFAULT pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite(
                        "CREATE TABLE t (sysdate timestamp, day int, created_at timestamp DEFAULT sysdate)"));
        assertEquals(
                "INSERT INTO t (day, sysdate) VALUES (1, pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite("INSERT INTO t (day, sysdate) VALUES (1, sysdate)"));
        assertEquals(
                "UPDATE t SET sysdate = dateadd('day', 1, pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite("UPDATE t SET sysdate = dateadd(day, 1, sysdate)"));
    }

    @Test
    void rewritesSysdateInExtractDistinctFromSymmetricCtasInsertQueryAndComments() {
        assertEquals(
                "SELECT EXTRACT(YEAR FROM pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite("SELECT EXTRACT(YEAR FROM sysdate)"));
        assertEquals(
                "SELECT * FROM t WHERE updated_at IS DISTINCT FROM pg_catalog.sysdate()",
                RedshiftDateSqlRewriter.rewrite("SELECT * FROM t WHERE updated_at IS DISTINCT FROM sysdate"));
        assertEquals(
                "SELECT * FROM t WHERE updated_at IS NOT DISTINCT FROM pg_catalog.sysdate()",
                RedshiftDateSqlRewriter.rewrite("SELECT * FROM t WHERE updated_at IS NOT DISTINCT FROM sysdate"));
        assertEquals(
                "SELECT * FROM t WHERE ts BETWEEN SYMMETRIC pg_catalog.sysdate() AND '2025-01-01'",
                RedshiftDateSqlRewriter.rewrite("SELECT * FROM t WHERE ts BETWEEN SYMMETRIC sysdate AND '2025-01-01'"));
        assertEquals(
                "CREATE TABLE t AS (SELECT a, pg_catalog.sysdate() FROM s)",
                RedshiftDateSqlRewriter.rewrite("CREATE TABLE t AS (SELECT a, sysdate FROM s)"));
        assertEquals(
                "INSERT INTO t (SELECT pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite("INSERT INTO t (SELECT sysdate)"));
        assertEquals(
                "SELECT DATEADD(/* comment */ 'day', 1, ts)",
                RedshiftDateSqlRewriter.rewrite("SELECT DATEADD(/* comment */ day, 1, ts)"));
        assertEquals(
                "CREATE TABLE t (sysdate timestamp); SELECT pg_catalog.sysdate()",
                RedshiftDateSqlRewriter.rewrite("CREATE TABLE t (sysdate timestamp); SELECT sysdate"));
    }

    @Test
    void leavesIfExistsUsingAndConflictAndQuotedTypeColumnNamesAlone() {
        for (String sql : new String[] {
                "ALTER TABLE t ADD COLUMN IF NOT EXISTS sysdate timestamp",
                "CREATE TABLE IF NOT EXISTS sysdate (id int)",
                "DROP TABLE IF EXISTS sysdate",
                "ALTER TABLE t DROP COLUMN IF EXISTS sysdate",
                "SELECT * FROM a JOIN b USING (sysdate)",
                "CREATE TABLE t (sysdate \"timestamp\")"
        }) {
            assertSame(sql, RedshiftDateSqlRewriter.rewrite(sql), sql);
        }
        assertEquals(
                "WITH cte AS (SELECT 1) UPDATE t SET sysdate = pg_catalog.sysdate()",
                RedshiftDateSqlRewriter.rewrite("WITH cte AS (SELECT 1) UPDATE t SET sysdate = sysdate"));
        assertEquals(
                "INSERT INTO t VALUES (1) ON CONFLICT (sysdate) DO UPDATE SET sysdate = pg_catalog.sysdate()",
                RedshiftDateSqlRewriter.rewrite(
                        "INSERT INTO t VALUES (1) ON CONFLICT (sysdate) DO UPDATE SET sysdate = sysdate"));
    }

    @Test
    void preservesTupleUpdateTargetsOnlyTableRefsPgCatalogAliasAndUnicodeIdentifiers() {
        assertEquals(
                "UPDATE t SET (sysdate, other_col) = (pg_catalog.sysdate(), 1)",
                RedshiftDateSqlRewriter.rewrite("UPDATE t SET (sysdate, other_col) = (sysdate, 1)"));
        assertEquals(
                "INSERT INTO ONLY t (sysdate) VALUES (pg_catalog.sysdate())",
                RedshiftDateSqlRewriter.rewrite("INSERT INTO ONLY t (sysdate) VALUES (sysdate)"));
        for (String sql : new String[] {
                "SELECT * FROM ONLY sysdate",
                "INSERT INTO ONLY sysdate VALUES (1)",
                "SELECT pg_catalog.sysdate FROM events AS pg_catalog",
                "SELECT pg_catalog.sysdate FROM events pg_catalog",
                "SELECT édateadd(day, 1, ts)",
                "SELECT édatediff(day, a, b)",
                "SELECT ésysdate FROM t"
        }) {
            assertSame(sql, RedshiftDateSqlRewriter.rewrite(sql), sql);
        }
    }

    @Test
    void rewritesDateSyntaxInsideProcedureFunctionAndDoDollarQuotedBodies() {
        assertEquals(
                "CREATE OR REPLACE PROCEDURE p() AS $$ DECLARE v_now timestamp := pg_catalog.sysdate(); "
                        + "BEGIN v_now := dateadd('day', 1, v_now); "
                        + "IF pg_catalog.sysdate() > v_now THEN PERFORM datediff('day', v_now, pg_catalog.sysdate()); END IF; "
                        + "ELSIF pg_catalog.sysdate() < v_now THEN NULL; "
                        + "WHILE pg_catalog.sysdate() = v_now LOOP NULL; END LOOP; "
                        + "INSERT INTO t VALUES (pg_catalog.sysdate()); "
                        + "UPDATE t SET c = pg_catalog.sysdate(); "
                        + "SELECT pg_catalog.sysdate() INTO v_now; "
                        + "SELECT INTO v_now pg_catalog.sysdate(); "
                        + "RAISE NOTICE '%', pg_catalog.sysdate(); "
                        + "RETURN; END; $$ LANGUAGE plpgsql",
                RedshiftDateSqlRewriter.rewrite(
                        "CREATE OR REPLACE PROCEDURE p() AS $$ DECLARE v_now timestamp := sysdate; "
                                + "BEGIN v_now := dateadd(day, 1, v_now); "
                                + "IF sysdate > v_now THEN PERFORM datediff(day, v_now, sysdate); END IF; "
                                + "ELSIF sysdate < v_now THEN NULL; "
                                + "WHILE sysdate = v_now LOOP NULL; END LOOP; "
                                + "INSERT INTO t VALUES (sysdate); "
                                + "UPDATE t SET c = sysdate; "
                                + "SELECT sysdate INTO v_now; "
                                + "SELECT INTO v_now sysdate; "
                                + "RAISE NOTICE '%', sysdate; "
                                + "RETURN; END; $$ LANGUAGE plpgsql"));

        assertEquals(
                "CREATE PROCEDURE p() LANGUAGE plpgsql AS $body$ BEGIN PERFORM dateadd('month', 2, pg_catalog.sysdate()); END; $body$",
                RedshiftDateSqlRewriter.rewrite(
                        "CREATE PROCEDURE p() LANGUAGE plpgsql AS $body$ BEGIN PERFORM dateadd(month, 2, sysdate); END; $body$"));

        assertEquals(
                "CREATE OR REPLACE FUNCTION f() RETURNS timestamp LANGUAGE sql AS $$ SELECT dateadd('day', 1, pg_catalog.sysdate()); $$",
                RedshiftDateSqlRewriter.rewrite(
                        "CREATE OR REPLACE FUNCTION f() RETURNS timestamp LANGUAGE sql AS $$ SELECT dateadd(day, 1, sysdate); $$"));

        assertEquals(
                "DO $$ BEGIN PERFORM datediff('day', '2025-01-01', pg_catalog.sysdate()); END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO $$ BEGIN PERFORM datediff(day, '2025-01-01', sysdate); END; $$"));

        assertEquals(
                "DO LANGUAGE plpgsql $$ BEGIN PERFORM dateadd('hour', 1, pg_catalog.sysdate()); END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO LANGUAGE plpgsql $$ BEGIN PERFORM dateadd(hour, 1, sysdate); END; $$"));
    }

    @Test
    void preservesSysdateVariableAndColumnNamesInsidePlpgsqlBody() {
        assertEquals(
                "CREATE PROCEDURE p() AS $$ DECLARE sysdate TIMESTAMP := pg_catalog.sysdate(); "
                        + "BEGIN sysdate := pg_catalog.sysdate(); "
                        + "RETURN NEXT sysdate; END; $$ LANGUAGE plpgsql",
                RedshiftDateSqlRewriter.rewrite(
                        "CREATE PROCEDURE p() AS $$ DECLARE sysdate TIMESTAMP := sysdate; "
                                + "BEGIN sysdate := pg_catalog.sysdate; "
                                + "RETURN NEXT sysdate; END; $$ LANGUAGE plpgsql"));
        assertSame(
                "DO $$ DECLARE sysdate timestamp[]; BEGIN PERFORM sysdate[1]; RETURN NEXT sysdate; END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO $$ DECLARE sysdate timestamp[]; BEGIN PERFORM sysdate[1]; RETURN NEXT sysdate; END; $$"));
        assertEquals(
                "DO $$ BEGIN UPDATE t SET sysdate = pg_catalog.sysdate(); END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO $$ BEGIN UPDATE t SET sysdate = sysdate; END; $$"));
        assertEquals(
                "DO $$ BEGIN ASSERT pg_catalog.sysdate() IS NOT NULL; END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO $$ BEGIN ASSERT sysdate IS NOT NULL; END; $$"));
        assertEquals(
                "DO $$ BEGIN SELECT INTO STRICT v_now pg_catalog.sysdate(); END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO $$ BEGIN SELECT INTO STRICT v_now sysdate; END; $$"));
        assertEquals(
                "DO $$ BEGIN SELECT INTO v_a, v_b pg_catalog.sysdate(), 1; END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO $$ BEGIN SELECT INTO v_a, v_b sysdate, 1; END; $$"));
        assertSame(
                "DO $$ BEGIN SELECT INTO v_now col sysdate; END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO $$ BEGIN SELECT INTO v_now col sysdate; END; $$"));
        assertSame(
                "DO $$ DECLARE sysdate timestamp; BEGIN SELECT INTO STRICT sysdate; END; $$",
                RedshiftDateSqlRewriter.rewrite(
                        "DO $$ DECLARE sysdate timestamp; BEGIN SELECT INTO STRICT sysdate; END; $$"));
    }

    @Test
    void stopsRewritingDeeplyNestedRoutineBodiesAtDepthLimit() {
        StringBuilder nested = new StringBuilder("DO $d20$ BEGIN PERFORM sysdate; END; $d20$");
        for (int i = 19; i >= 0; i--) {
            nested = new StringBuilder("DO $d" + i + "$ " + nested + " $d" + i + "$");
        }
        String input = nested.toString();
        assertSame(input, RedshiftDateSqlRewriter.rewrite(input));
    }

    @Test
    void leavesNonSqlOrNonPlpgsqlRoutineBodiesAndPlainDollarLiteralsAlone() {
        for (String sql : new String[] {
                "CREATE FUNCTION f() RETURNS int AS $$ dateadd(day, 1, sysdate) $$ LANGUAGE plpythonu",
                "CREATE FUNCTION f() RETURNS int AS $$ dateadd(day, 1, sysdate) $$ LANGUAGE c",
                "SELECT $$dateadd(day, 1, sysdate)$$",
                "INSERT INTO t VALUES ($$dateadd(day, 1, sysdate)$$)"
        }) {
            assertSame(sql, RedshiftDateSqlRewriter.rewrite(sql), sql);
        }
    }
}
