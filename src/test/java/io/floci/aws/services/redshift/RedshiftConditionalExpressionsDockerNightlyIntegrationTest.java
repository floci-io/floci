package io.floci.aws.services.redshift;

import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RedshiftTestCluster;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end checks for NVL, NVL2, and DECODE rewritten through the Redshift proxy on PostgreSQL 15. */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftConditionalExpressionsDockerNightlyIntegrationTest {

    @Inject
    RedshiftService service;

    private RedshiftTestCluster cluster;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker daemon must be available for Redshift integration tests");
    }

    @AfterEach
    void cleanUp() {
        if (cluster != null) {
            cluster.close();
        }
    }

    private Connection connect() throws SQLException {
        cluster = RedshiftTestCluster.create(service, "condexpr");
        return cluster.connect(RedshiftTestCluster.MASTER_USER);
    }

    private static String text(Statement statement, String expression) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT (" + expression + ")::varchar")) {
            assertTrue(rows.next(), expression);
            return rows.getString(1);
        }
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
