package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static io.floci.aws.services.redshift.RedshiftConnections.waitForConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end nightly check for Redshift federated queries against a real RDS PostgreSQL instance:
 * resolves URI/PORT and SECRET_ARN, reads in {@code READ ONLY REPEATABLE READ}, maps types,
 * populates {@code SVV_EXTERNAL_TABLES}/{@code SVV_EXTERNAL_COLUMNS}, joins with local tables,
 * reloads updated source rows, and enforces read-only SQLSTATE {@code 0A000}.
 */
@QuarkusTest
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedshiftFederatedPostgresDockerNightlyIntegrationTest {
    private static final String REGION = "us-east-1";
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
            "Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    @Inject
    RedshiftService redshiftService;

    @Inject
    RdsService rdsService;

    @Inject
    SecretsManagerService secretsManagerService;

    @Inject
    IamService iamService;

    private String clusterId;
    private String dbInstanceId;
    private String secretId;
    private String roleName;

    @BeforeAll
    void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker daemon must be available for Redshift federated PostgreSQL nightly tests");
    }

    @AfterAll
    void cleanUp() {
        if (clusterId != null) {
            try {
                redshiftService.deleteCluster(clusterId);
            } catch (Exception ignored) {
                // Best-effort cleanup in AfterAll.
            }
        }
        if (dbInstanceId != null) {
            try {
                RequestScopes.runAs("000000000000", REGION,
                        () -> rdsService.deleteDbInstance(dbInstanceId, REGION, true));
            } catch (Exception ignored) {
                // Best-effort cleanup in AfterAll.
            }
        }
        if (secretId != null) {
            try {
                secretsManagerService.deleteSecret(secretId, null, true, REGION);
            } catch (Exception ignored) {
                // Best-effort cleanup in AfterAll.
            }
        }
        if (roleName != null) {
            try {
                iamService.deleteRole(roleName);
            } catch (Exception ignored) {
                // Best-effort cleanup in AfterAll.
            }
        }
    }

    @Test
    @Timeout(300)
    void queriesAndJoinsRdsPostgresTableAndPopulatesSvvViews() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        roleName = "FedPgNightlyRole-" + suffix;
        IamRole role = iamService.createRole(roleName, "/", TRUST_POLICY, null, 0, null);

        dbInstanceId = "fed-pg-" + suffix;
        DbInstance rds = RequestScopes.callAs("000000000000", REGION, () -> {
            rdsService.createDbInstance(dbInstanceId, "postgres", "16.3", "pgadmin", "PgSecret123!",
                    "orders", "db.t3.micro", 20, false, null, null, null);
            return rdsService.ensureInstanceBackend(dbInstanceId, REGION);
        });

        secretId = "fed-pg-secret-" + suffix;
        Secret secret = secretsManagerService.createSecret(secretId, null, null,
                "{\"username\":\"pgadmin\",\"password\":\"PgSecret123!\"}",
                null, List.of(), "test", REGION);

        try (Connection rdsConn = openRdsConnection(rds, "orders", "pgadmin", "PgSecret123!");
             Statement rdsStmt = rdsConn.createStatement()) {
            rdsStmt.execute("""
                    CREATE TABLE public.remote_orders (
                        id INTEGER PRIMARY KEY,
                        small_qty SMALLINT,
                        amount NUMERIC(10,2),
                        active BOOLEAN,
                        customer VARCHAR(40),
                        meta JSONB,
                        tags TEXT[]
                    )
                    """);
            rdsStmt.execute("""
                    INSERT INTO public.remote_orders VALUES
                    (1, 2, 19.95, true, 'alice', '{"tier":"gold"}'::jsonb, ARRAY['vip','eu']),
                    (2, 5, 42.50, false, 'bob', '{"tier":"std"}'::jsonb, ARRAY['us'])
                    """);
        }

        clusterId = "fed-rs-" + suffix;
        Cluster cluster = redshiftService.createCluster(clusterId, "dc2.large", "rsadmin", "RsSecret123!");
        redshiftService.modifyClusterIamRoles(clusterId, List.of(role.getArn()), List.of());
        try (Connection rsConn = waitForConnection(cluster, "rsadmin", "RsSecret123!");
             Statement rsStmt = rsConn.createStatement()) {
            rsStmt.execute("CREATE TABLE public.local_customers (id INTEGER, region VARCHAR(16))");
            rsStmt.execute("INSERT INTO public.local_customers VALUES (1, 'EMEA'), (2, 'AMER')");

            String createSchema = "CREATE EXTERNAL SCHEMA apg FROM POSTGRES DATABASE 'orders' SCHEMA 'public' "
                    + "URI '" + rds.getEndpoint().address() + "' PORT " + rds.getEndpoint().port() + " "
                    + "IAM_ROLE '" + role.getArn() + "' SECRET_ARN '" + secret.getArn() + "'";
            rsStmt.execute(createSchema);

            try (ResultSet rows = rsStmt.executeQuery(
                    "SELECT r.id, r.small_qty, r.amount, r.active, r.customer, r.meta, r.tags, l.region "
                            + "FROM apg.remote_orders r JOIN public.local_customers l ON l.id = r.id "
                            + "ORDER BY r.id")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt("id"));
                assertEquals(2, rows.getShort("small_qty"));
                assertEquals(0, new BigDecimal("19.95").compareTo(rows.getBigDecimal("amount")));
                assertTrue(rows.getBoolean("active"));
                assertEquals("alice", rows.getString("customer"));
                assertTrue(rows.getString("meta").contains("gold"));
                assertTrue(rows.getString("tags").contains("vip"));
                assertEquals("EMEA", rows.getString("region"));

                assertTrue(rows.next());
                assertEquals(2, rows.getInt("id"));
                assertFalse(rows.getBoolean("active"));
                assertEquals("AMER", rows.getString("region"));
                assertFalse(rows.next());
            }

            try (ResultSet svvTables = rsStmt.executeQuery(
                    "SELECT tablename, tabletype FROM svv_external_tables "
                            + "WHERE schemaname = 'apg' AND tablename = 'remote_orders'")) {
                assertTrue(svvTables.next());
                assertEquals("TABLE", svvTables.getString("tabletype"));
            }
            try (ResultSet svvColumns = rsStmt.executeQuery(
                    "SELECT columnname, external_type FROM svv_external_columns "
                            + "WHERE schemaname = 'apg' AND tablename = 'remote_orders' ORDER BY columnnum")) {
                assertTrue(svvColumns.next());
                assertEquals("id", svvColumns.getString("columnname"));
                assertEquals("INTEGER", svvColumns.getString("external_type"));
            }

            // Insert a third row and update an existing row in RDS, then verify the next Redshift query picks both up
            try (Connection rdsConn = openRdsConnection(rds, "orders", "pgadmin", "PgSecret123!");
                 Statement rdsStmt = rdsConn.createStatement()) {
                rdsStmt.execute("UPDATE public.remote_orders SET amount = 25.00, customer = 'alice-updated' WHERE id = 1");
                rdsStmt.execute("INSERT INTO public.remote_orders VALUES (3, 1, 9.99, true, 'carol', '{}'::jsonb, ARRAY['apac'])");
            }
            try (ResultSet updatedRows = rsStmt.executeQuery(
                    "SELECT amount, customer FROM apg.remote_orders WHERE id = 1")) {
                assertTrue(updatedRows.next());
                assertEquals(0, new BigDecimal("25.00").compareTo(updatedRows.getBigDecimal("amount")));
                assertEquals("alice-updated", updatedRows.getString("customer"));
                assertFalse(updatedRows.next());
            }
            try (ResultSet countRows = rsStmt.executeQuery("SELECT COUNT(*) FROM apg.remote_orders")) {
                assertTrue(countRows.next());
                assertEquals(3, countRows.getInt(1));
            }

            SQLException write = assertThrows(SQLException.class,
                    () -> rsStmt.execute("INSERT INTO apg.remote_orders (id) VALUES (99)"));
            assertEquals("0A000", write.getSQLState());
            SQLException alter = assertThrows(SQLException.class,
                    () -> rsStmt.execute("ALTER SCHEMA apg RENAME TO other"));
            assertEquals("0A000", alter.getSQLState());

            rsStmt.execute("DROP SCHEMA apg");
        }
    }

    private static Connection openRdsConnection(DbInstance rds, String database,
                                                String username, String password) throws SQLException {
        String url = "jdbc:postgresql://" + rds.getContainerHost() + ":" + rds.getContainerPort()
                + "/" + database + "?sslmode=disable";
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "5");
        return JdbcConnections.open(url, properties);
    }
}
