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
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static io.floci.aws.services.redshift.RedshiftConnections.waitForConnection;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end nightly check for Redshift federated queries against a real RDS MySQL instance: resolves URI/PORT
 * and SECRET_ARN, reads in {@code READ ONLY READ COMMITTED}, maps MySQL types (unsigned widening,
 * {@code TINYINT(1)}, {@code YEAR}, {@code ENUM}, {@code BLOB}, zero dates), populates
 * {@code SVV_EXTERNAL_COLUMNS}, joins with local tables, reloads updated source rows, and enforces read-only
 * SQLSTATE {@code 0A000}.
 */
@QuarkusTest
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedshiftFederatedMysqlDockerNightlyIntegrationTest {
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
                "Docker daemon must be available for Redshift federated MySQL nightly tests");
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
    void queriesAndJoinsRdsMysqlTableAndMapsTypes() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        roleName = "FedMyNightlyRole-" + suffix;
        IamRole role = iamService.createRole(roleName, "/", TRUST_POLICY, null, 0, null);

        dbInstanceId = "fed-my-" + suffix;
        DbInstance rds = RequestScopes.callAs("000000000000", REGION, () -> {
            rdsService.createDbInstance(dbInstanceId, "mysql", "8.0", "myadmin", "MySecret123!",
                    "shop", "db.t3.micro", 20, false, null, null, null);
            return rdsService.ensureInstanceBackend(dbInstanceId, REGION);
        });

        awaitServerReady(rds, "shop", "myadmin", "MySecret123!");

        secretId = "fed-my-secret-" + suffix;
        Secret secret = secretsManagerService.createSecret(secretId,
                "{\"username\":\"myadmin\",\"password\":\"MySecret123!\"}",
                null, null, null, List.of(), REGION);

        try (Connection rdsConn = openRdsConnection(rds, "shop", "myadmin", "MySecret123!");
             Statement rdsStmt = rdsConn.createStatement()) {
            rdsStmt.execute("""
                    CREATE TABLE remote_customers (
                        id INT UNSIGNED PRIMARY KEY,
                        big BIGINT UNSIGNED,
                        active TINYINT(1),
                        balance DECIMAL(10,2),
                        name VARCHAR(40),
                        signup DATE,
                        since YEAR,
                        tier ENUM('gold','std'),
                        avatar BLOB,
                        flags BIT(8)
                    )
                    """);
            rdsStmt.execute("SET SESSION sql_mode = ''");
            rdsStmt.execute("""
                    INSERT INTO remote_customers VALUES
                    (1, 18446744073709551615, 1, 19.95, 'alice', '2024-02-29', 2020, 'gold', X'CAFE', b'00000101'),
                    (2, 0, 0, 42.50, 'bob', '0000-00-00', 1999, 'std', NULL, NULL)
                    """);
        }

        clusterId = "fed-rs-my-" + suffix;
        Cluster cluster = redshiftService.createCluster(clusterId, "dc2.large", "rsadmin", "RsSecret123!");
        redshiftService.modifyClusterIamRoles(clusterId, List.of(role.getArn()), List.of());
        try (Connection rsConn = waitForConnection(cluster, "rsadmin", "RsSecret123!");
             Statement rsStmt = rsConn.createStatement()) {
            rsStmt.execute("CREATE TABLE public.local_regions (id INTEGER, region VARCHAR(16))");
            rsStmt.execute("INSERT INTO public.local_regions VALUES (1, 'EMEA'), (2, 'AMER')");

            rsStmt.execute("CREATE EXTERNAL SCHEMA ams FROM MYSQL DATABASE 'shop' "
                    + "URI '" + rds.getEndpoint().address() + "' PORT " + rds.getEndpoint().port() + " "
                    + "IAM_ROLE '" + role.getArn() + "' SECRET_ARN '" + secret.getArn() + "'");

            try (ResultSet rows = rsStmt.executeQuery(
                    "SELECT r.id, r.big, r.active, r.balance, r.name, r.signup, r.since, r.tier, r.avatar, r.flags, "
                            + "l.region "
                            + "FROM ams.remote_customers r JOIN public.local_regions l ON l.id = r.id "
                            + "ORDER BY r.id")) {
                assertTrue(rows.next());
                assertEquals(1L, rows.getLong("id"));
                assertEquals(0, new BigDecimal("18446744073709551615").compareTo(rows.getBigDecimal("big")));
                assertTrue(rows.getBoolean("active"));
                assertEquals(0, new BigDecimal("19.95").compareTo(rows.getBigDecimal("balance")));
                assertEquals("alice", rows.getString("name"));
                assertEquals("2024-02-29", rows.getString("signup"));
                assertEquals("2020", rows.getString("since"));
                assertEquals("gold", rows.getString("tier"));
                assertEquals("CAFE", rows.getString("avatar"));
                assertEquals("00000101", rows.getString("flags"));
                assertEquals("EMEA", rows.getString("region"));

                assertTrue(rows.next());
                assertEquals(2L, rows.getLong("id"));
                assertFalse(rows.getBoolean("active"));
                assertNull(rows.getString("signup"));
                assertNull(rows.getString("avatar"));
                assertEquals("AMER", rows.getString("region"));
                assertFalse(rows.next());
            }

            Map<String, String> externalTypes = new LinkedHashMap<>();
            try (ResultSet svvColumns = rsStmt.executeQuery(
                    "SELECT columnname, external_type FROM svv_external_columns "
                            + "WHERE schemaname = 'ams' AND tablename = 'remote_customers' ORDER BY columnnum")) {
                while (svvColumns.next()) {
                    externalTypes.put(svvColumns.getString("columnname"), svvColumns.getString("external_type"));
                }
            }
            assertEquals("BIGINT", externalTypes.get("id"));
            assertEquals("DECIMAL(20,0)", externalTypes.get("big"));
            assertEquals("BOOLEAN", externalTypes.get("active"));
            assertEquals("DECIMAL(10,2)", externalTypes.get("balance"));
            // utf8mb4 holds up to 4 bytes a character, and Redshift counts bytes.
            assertEquals("VARCHAR(160)", externalTypes.get("name"));
            assertEquals("DATE", externalTypes.get("signup"));
            assertEquals("VARCHAR(4)", externalTypes.get("since"));
            assertEquals("VARCHAR(65535)", externalTypes.get("tier"));
            assertEquals("VARCHAR(65535)", externalTypes.get("avatar"));

            try (Connection rdsConn = openRdsConnection(rds, "shop", "myadmin", "MySecret123!");
                 Statement rdsStmt = rdsConn.createStatement()) {
                rdsStmt.execute("UPDATE remote_customers SET name = 'alice-updated' WHERE id = 1");
                rdsStmt.execute("INSERT INTO remote_customers (id, name) VALUES (3, 'carol')");
            }
            try (ResultSet updatedRows = rsStmt.executeQuery(
                    "SELECT name FROM ams.remote_customers WHERE id = 1")) {
                assertTrue(updatedRows.next());
                assertEquals("alice-updated", updatedRows.getString("name"));
                assertFalse(updatedRows.next());
            }
            try (ResultSet countRows = rsStmt.executeQuery("SELECT COUNT(*) FROM ams.remote_customers")) {
                assertTrue(countRows.next());
                assertEquals(3, countRows.getInt(1));
            }

            SQLException write = assertThrows(SQLException.class,
                    () -> rsStmt.execute("INSERT INTO ams.remote_customers (id) VALUES (99)"));
            assertEquals("0A000", write.getSQLState());
            SQLException missing = assertThrows(SQLException.class,
                    () -> rsStmt.execute("SELECT * FROM ams.no_such_table"));
            assertEquals("42P01", missing.getSQLState());
        }

        // The copy stays in the cluster after a read; once the role is gone, no query form may serve it.
        // A connection takes the cluster's roles when it opens, so the check runs on one opened after removal.
        redshiftService.modifyClusterIamRoles(clusterId, List.of(), List.of(role.getArn()));
        try (Connection rsConn = waitForConnection(cluster, "rsadmin", "RsSecret123!");
             Statement rsStmt = rsConn.createStatement()) {
            for (String read : List.of("SELECT * FROM ams.remote_customers", "TABLE ams.remote_customers",
                    "SELECT * FROM (TABLE ams.remote_customers) r",
                    "SELECT id FROM public.local_regions UNION ALL TABLE ams.remote_customers")) {
                SQLException revoked = assertThrows(SQLException.class, () -> rsStmt.execute(read), read);
                assertEquals("42501", revoked.getSQLState(), read);
            }

            rsStmt.execute("DROP SCHEMA ams");
        }
    }

    /**
     * Floci reports an instance before its image has initialized the data directory, on a server that does not
     * listen on TCP yet, so a refused or dropped connection is tried again until the server it then starts answers.
     */
    private static void awaitServerReady(DbInstance rds, String database, String username, String password) {
        await().atMost(Duration.ofSeconds(120)).pollDelay(Duration.ZERO).pollInterval(Duration.ofSeconds(1))
                .ignoreExceptionsInstanceOf(SQLException.class)
                .until(() -> {
                    try (Connection connection = openRdsConnection(rds, database, username, password);
                         Statement statement = connection.createStatement()) {
                        return statement.execute("SELECT 1");
                    }
                });
    }

    private static Connection openRdsConnection(DbInstance rds, String database,
                                                String username, String password) throws SQLException {
        String url = "jdbc:mysql://" + rds.getContainerHost() + ":" + rds.getContainerPort()
                + "/" + database + "?useSSL=false&allowPublicKeyRetrieval=true";
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "5000");
        return JdbcConnections.open(url, properties);
    }
}
