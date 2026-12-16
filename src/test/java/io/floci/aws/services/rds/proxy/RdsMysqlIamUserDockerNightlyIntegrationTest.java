package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.RdsRequests.assumeDocker;
import static io.floci.aws.testing.RdsRequests.deleteInstance;
import static io.floci.aws.testing.RdsRequests.rds;
import static io.floci.aws.testing.RdsRequests.waitForAvailableInstance;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An IAM login to RDS for MySQL or MariaDB is a login of the token's user, as on RDS: the session has that user's
 * grants, and a token for a user that is not an IAM user, the master included, is refused.
 */
@QuarkusTest
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RdsMysqlIamUserDockerNightlyIntegrationTest {

    private static final String MASTER = "admin";
    private static final String PASSWORD = "Passw0rd12345";

    @BeforeEach
    void checkDocker() throws InterruptedException {
        assumeDocker();
    }

    @ParameterizedTest
    @CsvSource({"mysql,", "mysql,8.4", "mariadb,"})
    void anIamSessionIsALoginOfTheTokensUser(String engine, String version) throws Exception {
        String id = engine + "-iam-user-" + Long.toString(System.nanoTime(), 36);
        try {
            int port = createInstance(id, engine, version);
            asMaster(port,
                    "CREATE TABLE appdb.notes (id INT PRIMARY KEY)",
                    "INSERT INTO appdb.notes VALUES (1)",
                    "CREATE USER 'app_user'@'%' IDENTIFIED WITH AWSAuthenticationPlugin AS 'RDS'",
                    "GRANT SELECT ON appdb.* TO 'app_user'@'%'",
                    "CREATE USER 'pw_user'@'%' IDENTIFIED BY 'PwUser123!'",
                    "GRANT SELECT ON appdb.* TO 'pw_user'@'%'",
                    "CREATE USER 'old_user'@'%' IDENTIFIED WITH mysql_native_password AS '"
                            + RdsMysqlIamLogins.NO_MATCHING_PASSWORD_HASH + "'",
                    "GRANT SELECT ON appdb.* TO 'old_user'@'%'");

            for (boolean upFront : new boolean[] {false, true}) {
                assertSessionOf(port, iamLogin(port, "app_user", upFront), "app_user");
            }
            assertNotEquals(RdsMysqlIamLogins.NO_MATCHING_PASSWORD_HASH, authenticationString(port, "app_user"),
                    "the user's first IAM login gives it the IAM password");
            // An IAM user created before IAM users had a password logs in the same way.
            assertSessionOf(port, iamLogin(port, "old_user", false), "old_user");
            // As on RDS, a renamed IAM user is still one, under its new name only.
            asMaster(port, "RENAME USER 'old_user'@'%' TO 'renamed_user'@'%'");
            assertSessionOf(port, iamLogin(port, "renamed_user", false), "renamed_user");
            assertEquals(1045, assertThrows(SQLException.class,
                    () -> connect(port, iamLogin(port, "old_user", false)).close()).getErrorCode());
            if ("mariadb".equals(engine)) {
                // Only the mysql_native_password method of an IAM user gets the password: its other methods stay.
                asMaster(port, "CREATE USER 'two_way_user'@'%' IDENTIFIED VIA unix_socket OR mysql_native_password AS '"
                                + RdsMysqlIamLogins.NO_MATCHING_PASSWORD_HASH + "'",
                        "GRANT SELECT ON appdb.* TO 'two_way_user'@'%'");
                assertSessionOf(port, iamLogin(port, "two_way_user", false), "two_way_user");
                String created = query(port, password(MASTER, PASSWORD), "SHOW CREATE USER 'two_way_user'@'%'");
                assertTrue(created.contains("unix_socket"), created);
            }

            for (String user : new String[] {MASTER, "pw_user", "no_such_user"}) {
                for (boolean upFront : new boolean[] {false, true}) {
                    SQLException refused = assertThrows(SQLException.class,
                            () -> connect(port, iamLogin(port, user, upFront)).close(), user);
                    assertEquals(1045, refused.getErrorCode(), user + ": " + refused.getMessage());
                }
            }
            assertEquals("1", query(port, password("pw_user", "PwUser123!"), "SELECT COUNT(*) FROM appdb.notes"),
                    "a password user keeps its password");
        } finally {
            deleteInstance(id);
        }
    }

    @Test
    void anIamUserLogsInToARestoredSnapshotAsItself() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String sourceId = "mysql-iam-src-" + suffix;
        String restoredId = "mysql-iam-dst-" + suffix;
        String snapshotId = "mysql-iam-snap-" + suffix;
        try {
            int source = createInstance(sourceId, "mysql", null);
            asMaster(source,
                    "CREATE TABLE appdb.notes (id INT PRIMARY KEY)",
                    "CREATE USER 'app_user'@'%' IDENTIFIED WITH AWSAuthenticationPlugin AS 'RDS'",
                    "GRANT SELECT ON appdb.* TO 'app_user'@'%'");
            assertSessionOf(source, iamLogin(source, "app_user", false), "app_user");
            rds("CreateDBSnapshot")
                    .formParam("DBInstanceIdentifier", sourceId)
                    .formParam("DBSnapshotIdentifier", snapshotId)
            .when().post("/").then().statusCode(200);
            rds("RestoreDBInstanceFromDBSnapshot")
                    .formParam("DBInstanceIdentifier", restoredId)
                    .formParam("DBSnapshotIdentifier", snapshotId)
                    .formParam("EnableIAMDatabaseAuthentication", "true")
            .when().post("/").then().statusCode(200);
            int restored = waitForAvailableInstance(restoredId).endpoint().port();

            assertEquals(authenticationString(source, "app_user"), authenticationString(restored, "app_user"));
            assertSessionOf(restored, iamLogin(restored, "app_user", false), "app_user");
        } finally {
            deleteInstance(restoredId);
            deleteInstance(sourceId);
            rds("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshotId).when().post("/");
        }
    }

    /** The session is {@code user}'s own: its name, and its grants, which reach no further than {@code appdb}. */
    private static void assertSessionOf(int port, Properties login, String user) throws SQLException {
        try (Connection connection = connect(port, login);
             Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("SELECT CURRENT_USER(), USER()")) {
                assertTrue(rows.next());
                assertEquals(user + "@%", rows.getString(1));
                assertTrue(rows.getString(2).startsWith(user + "@"), rows.getString(2));
            }
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM appdb.notes")) {
                assertTrue(rows.next());
            }
            SQLException denied = assertThrows(SQLException.class,
                    () -> statement.execute("CREATE DATABASE iam_user_cannot"));
            assertEquals(1044, denied.getErrorCode(), denied.getMessage());
        }
    }

    private static int createInstance(String id, String engine, String version) {
        RequestSpecification request = rds("CreateDBInstance")
                .formParam("DBInstanceIdentifier", id)
                .formParam("Engine", engine)
                .formParam("DBInstanceClass", "db.t3.micro")
                .formParam("AllocatedStorage", "20")
                .formParam("MasterUsername", MASTER)
                .formParam("MasterUserPassword", PASSWORD)
                .formParam("DBName", "appdb")
                .formParam("EnableIAMDatabaseAuthentication", "true");
        if (version != null && !version.isBlank()) {
            request.formParam("EngineVersion", version);
        }
        request.when().post("/").then().statusCode(200);
        return waitForAvailableInstance(id).endpoint().port();
    }

    private static String authenticationString(int port, String user) {
        return query(port, password(MASTER, PASSWORD),
                "SELECT authentication_string FROM mysql.user WHERE User = '" + user + "'");
    }

    /** Runs the statements as the master, once the server accepts the connection (see {@link #whenConnected}). */
    private static void asMaster(int port, String... statements) {
        whenConnected(port, password(MASTER, PASSWORD), connection -> {
            try (Statement statement = connection.createStatement()) {
                for (String sql : statements) {
                    statement.execute(sql);
                }
            }
            return null;
        });
    }

    private static String query(int port, Properties login, String sql) {
        return whenConnected(port, login, connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(sql)) {
                assertTrue(rows.next(), sql);
                return rows.getString(1);
            }
        });
    }

    private interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * Runs {@code work} in a new connection. Floci reports an instance before its image has initialized the data
     * directory, on a server that does not listen on TCP, so a refused connection is tried again until the server
     * it then starts answers.
     */
    private static <T> T whenConnected(int port, Properties login, SqlWork<T> work) {
        AtomicReference<T> result = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(90)).pollDelay(Duration.ZERO).pollInterval(Duration.ofSeconds(1))
                .ignoreExceptionsInstanceOf(SQLException.class)
                .until(() -> {
                    try (Connection connection = connect(port, login)) {
                        result.set(work.run(connection));
                        return true;
                    }
                });
        return result.get();
    }

    private static Properties password(String user, String password) {
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("useSSL", "false");
        properties.setProperty("allowPublicKeyRetrieval", "true");
        return properties;
    }

    /**
     * A login with an IAM token for {@code user}, which needs TLS: sent {@code upFront} with mysql_clear_password,
     * or, as clients do by default, only once the server asks for that plugin.
     */
    private static Properties iamLogin(int port, String user, boolean upFront) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", SigV4TokenTestHelper.createRdsToken("localhost", port, user,
                "test", "test", Instant.now(), 900));
        properties.setProperty("sslMode", "REQUIRED");
        if (upFront) {
            properties.setProperty("defaultAuthenticationPlugin", "mysql_clear_password");
        }
        return properties;
    }

    private static Connection connect(int port, Properties login) throws SQLException {
        Properties properties = new Properties();
        properties.putAll(login);
        properties.setProperty("connectTimeout", "10000");
        properties.setProperty("socketTimeout", "10000");
        return JdbcConnections.open("jdbc:mysql://127.0.0.1:" + port + "/", properties);
    }
}
