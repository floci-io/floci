package io.floci.aws.services.redshift;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end checks for NVL, NVL2, and DECODE rewritten through the Redshift proxy on PostgreSQL 15. */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftConditionalExpressionsDockerNightlyIntegrationTest extends RedshiftSqlFunctionsTestSupport {

    private Connection connect() throws SQLException {
        return connect("condexpr");
    }

    @Test
    void nvlNvl2AndDecodeMatchRedshiftSemanticsAndKeepPostgresDecode() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("1", text(statement, "NVL(1, 1/0)"));
            assertEquals("fallback", text(statement, "NVL(NULL, NULL, 'fallback')"));
            assertNull(text(statement, "NVL(NULL::text, NULL::text)"));
            assertEquals("ok", text(statement, "pg_catalog.nvl(NULL, 'ok')"));

            assertEquals("yes", text(statement, "NVL2(1, 'yes', 'no')"));
            assertEquals("no", text(statement, "NVL2(NULL::int, 'yes', 'no')"));
            assertEquals("ok", text(statement, "NVL2(1, 'ok', (1/0)::text)"));

            assertEquals("matched", text(statement, "DECODE(NULL, NULL, 'matched', 'no')"));
            assertNull(text(statement, "DECODE(1, 2, 'two')"));
            assertEquals("two", text(statement, "DECODE(2, 1, 'one', 2, 'two', 'other')"));
            assertEquals("other", text(statement, "DECODE(3, 1, 'one', 2, 'two', 'other')"));
            assertEquals("one", text(statement, "DECODE(COUNT(*), 1, 'one', 'many')"));
            assertEquals("x", text(statement, "NVL(NVL2(1, DECODE(1, 1, 'x', 'y'), 'z'), 'w')"));

            assertEquals("1234", text(statement, "NVL2(NULL::integer, 'abc', 1234)"));
            assertEquals("abc", text(statement, "NVL2(1, 'abc', 1234)"));
            assertEquals("character varying", text(statement, "pg_typeof(NVL2(NULL::integer, '2345', 1234))"));
            assertEquals("numeric", text(statement, "pg_typeof(NVL2(1, 1, 2.5))"));
            assertEquals("ok", text(statement, "\"pg_catalog\".nvl(NULL, 'ok')"));

            assertEquals("none", text(statement, "DECODE(NULL::int, 1, 'one', NULL, 'none', 'other')"));
            assertEquals("first", text(statement, "DECODE(1, 1, 'first', 1, 'second')"));
            assertEquals("one", text(statement, "DECODE(1, '1', 'one', '2', (1/0)::text)"));
            assertEquals("ok", text(statement, "DECODE(1, 1, 'ok', 1/0, 'never', 'default')"));
            assertEquals("ok,never,default", text(statement, "(SELECT string_agg(DECODE(n, 0, 'ok', 1/n, 'never', 'default'), "
                    + "',' ORDER BY n) FROM (VALUES (0), (1), (2)) t(n))"));
            for (String value : List.of("CAST((n) AS int)", "n::numeric(10,2)",
                    "CAST(n AS pg_catalog.numeric(10,2))::int")) {
                assertEquals("ok,never,default", text(statement, "(SELECT string_agg(DECODE(" + value
                        + ", 0, 'ok', 1/n, 'never', 'default'), ',' ORDER BY n) FROM (VALUES (0), (1), (2)) t(n))"), value);
            }
            assertEquals("ok", text(statement, "(SELECT DECODE(-1, n - 1, 'ok', 1/n, 'never') "
                    + "FROM (VALUES (0), (1)) t(n) WHERE n = 0)"));
            assertEquals("ok", text(statement, "DECODE(1, 1, 'ok', '1.5', 'text', 1.5, 'numeric')"));
            assertEquals("June", text(statement, "DECODE('2008-06-01'::date, '2008-05-01', 'May', '2008-06-01', 'June')"));
            assertEquals("one", text(statement, "DECODE(COUNT(*), 1, 'one', 2, 'two', 'many')"));
            for (String parameter : List.of("$1", "($1)")) {
                statement.execute("PREPARE untyped AS SELECT DECODE(" + parameter + ", NULL, 'missing', n, 'matched', "
                        + "'other') FROM (VALUES (1)) t(n)");
                for (String[] expected : new String[][] {{"NULL", "missing"}, {"1", "matched"}, {"2", "other"}}) {
                    try (ResultSet rows = statement.executeQuery("EXECUTE untyped(" + expected[0] + ")")) {
                        assertTrue(rows.next());
                        assertEquals(expected[1], rows.getString(1), parameter);
                    }
                }
                statement.execute("DEALLOCATE untyped");
            }
            statement.execute("CREATE TEMP SEQUENCE decode_seq");
            assertEquals("other", text(statement, "DECODE(nextval('decode_seq'), 7, 'a', 8, 'b', 9, 'c', 'other')"));
            assertEquals("1", text(statement, "currval('decode_seq')"));

            assertEquals("\\x6162", text(statement, "decode('6162', 'hex')"));
            assertEquals("\\x616263", text(statement, "pg_catalog.decode('YWJj', 'base64')"));

            statement.execute("DO $$ BEGIN PERFORM NVL2(1, 'a', 'b'); END; $$;");
            statement.execute("CREATE TEMP TABLE cond_out (val text)");
            statement.execute("CREATE PROCEDURE test_cond(v int) AS $$ "
                    + "BEGIN INSERT INTO cond_out VALUES (DECODE(v, 1, 'one', NVL(NULL, 'fallback'))); END; "
                    + "$$ LANGUAGE plpgsql");
            statement.execute("CALL test_cond(1)");
            statement.execute("CALL test_cond(2)");
            try (ResultSet rows = statement.executeQuery("SELECT val FROM cond_out ORDER BY val")) {
                assertTrue(rows.next());
                assertEquals("fallback", rows.getString(1));
                assertTrue(rows.next());
                assertEquals("one", rows.getString(1));
            }
        }
    }
}
