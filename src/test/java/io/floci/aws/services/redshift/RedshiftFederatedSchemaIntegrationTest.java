package io.floci.aws.services.redshift;

import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.spectrum.FederatedSchemaRegistry;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static io.floci.aws.services.redshift.RedshiftConnections.waitForConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Creates and drops federated external schemas over PostgreSQL and MySQL through a real cluster connection. */
@QuarkusTest
class RedshiftFederatedSchemaIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/FederatedSchemaItRole";
    private static final String SECRET_ARN = "arn:aws:secretsmanager:us-east-1:000000000000:secret:fed-AbCdEf";
    private static final String CREATE_POSTGRES = "CREATE EXTERNAL SCHEMA apg FROM POSTGRES DATABASE 'orders' "
            + "SCHEMA 'sales' URI 'db.example.com' IAM_ROLE '" + ROLE_ARN + "' SECRET_ARN '" + SECRET_ARN + "'";
    private static final String CREATE_MYSQL = "CREATE EXTERNAL SCHEMA ams FROM MYSQL DATABASE 'shop' "
            + "URI 'mysql.example.com' PORT 3307 IAM_ROLE '" + ROLE_ARN + "' SECRET_ARN '" + SECRET_ARN + "'";

    @Inject
    RedshiftService redshiftService;

    @Inject
    FederatedSchemaRegistry federatedSchemas;

    private String clusterId;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available for Redshift integration tests");
    }

    @AfterEach
    void cleanUp() {
        if (clusterId != null) {
            redshiftService.deleteCluster(clusterId);
        }
    }

    private boolean bound(String schema) {
        return federatedSchemas.find(ACCOUNT, ACCOUNT + ":" + clusterId, "dev", schema).isPresent();
    }

    private static boolean exists(Statement statement, String sql) throws SQLException {
        try (ResultSet rows = statement.executeQuery(sql)) {
            return rows.next();
        }
    }

    @Test
    @Timeout(120)
    void createsListsAndDropsFederatedSchemas() throws Exception {
        clusterId = "it-fed-" + UUID.randomUUID().toString().substring(0, 8);
        Cluster cluster = redshiftService.createCluster(clusterId, "dc2.large", "admin", "Secret123");
        try (Connection connection = waitForConnection(cluster, "admin", "Secret123");
             Statement statement = connection.createStatement()) {
            statement.execute(CREATE_POSTGRES);
            statement.execute(CREATE_MYSQL);

            assertTrue(bound("apg"));
            assertTrue(bound("ams"));
            try (ResultSet rows = statement.executeQuery("SELECT schemaname, eskind, databasename, esoptions "
                    + "FROM svv_external_schemas WHERE schemaname IN ('apg', 'ams') ORDER BY schemaname")) {
                assertTrue(rows.next());
                assertEquals("ams", rows.getString("schemaname"));
                assertEquals(8, rows.getInt("eskind"));
                assertEquals("shop", rows.getString("databasename"));
                assertTrue(rows.getString("esoptions").contains("3307"));
                assertTrue(rows.next());
                assertEquals("apg", rows.getString("schemaname"));
                assertEquals(3, rows.getInt("eskind"));
                assertEquals("orders", rows.getString("databasename"));
                String options = rows.getString("esoptions");
                assertTrue(options.contains("sales"));
                assertTrue(options.contains(SECRET_ARN));
                assertFalse(rows.next());
            }

            SQLException duplicate = assertThrows(SQLException.class, () -> statement.execute(CREATE_POSTGRES));
            assertEquals("42P06", duplicate.getSQLState());
            statement.execute(CREATE_POSTGRES.replace("SCHEMA apg", "SCHEMA IF NOT EXISTS apg"));

            statement.execute("CREATE TABLE public.local_orders (id int)");
            SQLException read = assertThrows(SQLException.class, () -> statement.execute(
                    "SELECT * FROM ams.customers c JOIN public.local_orders l ON l.id = c.id"));
            assertEquals("42501", read.getSQLState());
            SQLException mysqlWrite = assertThrows(SQLException.class,
                    () -> statement.execute("INSERT INTO ams.customers VALUES (1)"));
            assertEquals("0A000", mysqlWrite.getSQLState());
            SQLException write = assertThrows(SQLException.class,
                    () -> statement.execute("INSERT INTO apg.orders VALUES (1)"));
            assertEquals("0A000", write.getSQLState());
            SQLException rename = assertThrows(SQLException.class,
                    () -> statement.execute("ALTER SCHEMA apg RENAME TO other"));
            assertEquals("0A000", rename.getSQLState());

            SQLException sequence = assertThrows(SQLException.class,
                    () -> statement.execute("CREATE SEQUENCE apg.ids"));
            assertEquals("0A000", sequence.getSQLState());

            statement.execute("SET search_path TO apg, public");
            SQLException unqualifiedCreate = assertThrows(SQLException.class,
                    () -> statement.execute("CREATE TABLE t (id int)"));
            assertEquals("0A000", unqualifiedCreate.getSQLState());
            SQLException unqualifiedRead = assertThrows(SQLException.class,
                    () -> statement.execute("SELECT * FROM orders"));
            assertEquals("0A000", unqualifiedRead.getSQLState());
            assertTrue(exists(statement, "SELECT 1 FROM local_orders UNION ALL SELECT 1"));
            statement.execute("SET search_path TO public");
            assertFalse(exists(statement, "SELECT 1 FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n "
                    + "ON n.oid = c.relnamespace WHERE n.nspname = 'apg'"));

            statement.execute("DROP SCHEMA apg");
            statement.execute("DROP SCHEMA ams");

            assertFalse(bound("apg"));
            assertFalse(bound("ams"));
            assertFalse(exists(statement, "SELECT 1 FROM pg_namespace WHERE nspname IN ('apg', 'ams')"));
            assertFalse(exists(statement, "SELECT 1 FROM svv_external_schemas WHERE schemaname IN ('apg', 'ams')"));
        }
    }
}
