package io.floci.aws.services.rds.proxy;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Properties;

import static io.floci.aws.testing.RdsRequests.createPostgresInstance;
import static io.floci.aws.testing.RdsRequests.deleteInstance;
import static io.floci.aws.testing.RdsRequests.rds;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A PostgreSQL instance is initialized as RDS initializes one: {@code rdsadmin} is the bootstrap superuser and the
 * master user is an ordinary role in {@code rds_superuser} (RDS User Guide, "Understanding the rds_superuser
 * role"), so the master's objects can be reassigned, and IAM sessions are still handed over to their roles.
 */
@QuarkusTest
@Tag("docker")
class RdsPostgresMasterRoleIntegrationTest {
    private static final String MASTER = "master";
    private static final String PASSWORD = "Master123!";

    @Inject
    RdsService rdsService;

    @Inject
    DockerClient dockerClient;

    @Test
    void theMasterIsAnOrdinaryRoleInRdsSuperuserAndKeepsItThroughASnapshot() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String id = "master-role-" + suffix;
        String snapshot = id + "-snap";
        String restored = id + "-restored";
        try {
            int port = createPostgresInstance(id, MASTER, PASSWORD, true);
            try (Connection connection = connect(port, "appdb", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                assertEquals("false|true|true|false|false|infinity", row(sql, "SELECT rolsuper || '|' || "
                        + "rolcreaterole || '|' || rolcreatedb || '|' || rolreplication || '|' || rolbypassrls "
                        + "|| '|' || rolvaliduntil FROM pg_roles WHERE rolname = current_user"));
                assertEquals("true|true", row(sql, "SELECT pg_has_role(current_user, 'rds_superuser', 'member') || '|' "
                        + "|| pg_has_role('rds_superuser', 'rds_replication', 'member')"));
                assertEquals("rdsadmin", row(sql, "SELECT rolname FROM pg_roles WHERE oid = 10"));
                assertEquals("appdb=master,postgres=master,rdsadmin=rdsadmin,template1=master", row(sql,
                        "SELECT string_agg(datname || '=' || pg_get_userbyid(datdba), ',' ORDER BY datname) "
                                + "FROM pg_database WHERE datname <> 'template0'"));

                sql.execute("CREATE TABLE owned (id int)");
                sql.execute("CREATE ROLE app_rw");
                sql.execute("GRANT app_rw TO master");
                sql.execute("REASSIGN OWNED BY master TO app_rw");
                assertEquals("app_rw", row(sql, "SELECT tableowner FROM pg_tables WHERE tablename = 'owned'"));

                sql.execute("CREATE ROLE cdc LOGIN");
                sql.execute("GRANT rds_replication TO cdc");
                sql.execute("CREATE ROLE dba LOGIN");
                sql.execute("GRANT rds_superuser TO dba");
                assertEquals("true", row(sql, "SELECT pg_has_role('dba', 'rds_superuser', 'member')::text"));
                sql.execute("CREATE ROLE app_user LOGIN");
                sql.execute("GRANT rds_iam TO app_user");
                sql.execute("CREATE EXTENSION dblink");
            }
            assertSessionUser(port, login(MASTER, PASSWORD), MASTER);
            assertSessionUser(port, token(port, "app_user"), "app_user");
            assertRefused(port, "appdb", login("rdsadmin", PASSWORD), "28P01");
            assertRefused(port, "appdb", token(port, "rdsadmin"), "28P01");
            assertRefused(port, "rdsadmin", login(MASTER, PASSWORD), "42501");

            rds("CreateDBSnapshot").formParam("DBInstanceIdentifier", id)
                    .formParam("DBSnapshotIdentifier", snapshot).when().post("/").then().statusCode(200);
            rds("RestoreDBInstanceFromDBSnapshot").formParam("DBInstanceIdentifier", restored)
                    .formParam("DBSnapshotIdentifier", snapshot).formParam("EnableIAMDatabaseAuthentication", true)
                    .when().post("/").then().statusCode(200);
            int restoredPort = availablePort(restored);
            try (Connection connection = connect(restoredPort, "appdb", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                assertEquals("false|rdsadmin|app_rw", row(sql, "SELECT (SELECT rolsuper::text FROM pg_roles "
                        + "WHERE rolname = current_user) || '|' || (SELECT rolname FROM pg_roles WHERE oid = 10) "
                        + "|| '|' || (SELECT tableowner FROM pg_tables WHERE tablename = 'owned')"));
                assertEquals("dblink", row(sql, "SELECT string_agg(extname, ',') FROM pg_extension "
                        + "WHERE extname <> 'plpgsql'"));
                sql.execute("CREATE EXTENSION pg_stat_statements");
                assertEquals("false", row(sql, "SELECT rolsuper::text FROM pg_roles WHERE rolname = current_user"));
            }
            assertSessionUser(restoredPort, token(restoredPort, "app_user"), "app_user");
        } finally {
            deleteInstance(restored);
            rds("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshot).when().post("/");
            deleteInstance(id);
        }
    }

    /**
     * As on RDS, where rds_superuser installs the extensions an instance supports, the master creates a trusted
     * extension in a database another role owns. Terraform's PostgreSQL provider creates such a database from
     * template0, as a member of the owner only while it does, so the database gets Floci's functions when the
     * master first connects to it.
     */
    @Test
    void theMasterCreatesATrustedExtensionInADatabaseAnotherRoleOwns() throws Exception {
        String id = "master-extension-" + Long.toString(System.nanoTime(), 36);
        try {
            int port = createPostgresInstance(id, MASTER, PASSWORD, false);
            try (Connection connection = connect(port, "appdb", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                sql.execute("CREATE ROLE migrator");
                sql.execute("GRANT migrator TO master");
                sql.execute("CREATE DATABASE core OWNER migrator TEMPLATE template0");
                sql.execute("REVOKE migrator FROM master");
            }
            try (Connection connection = connect(port, "core", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                String privilege = "SELECT has_database_privilege(current_database(), 'CREATE')::text";
                assertEquals("false", row(sql, privilege));
                sql.execute("CREATE EXTENSION pg_trgm");
                sql.execute("CREATE EXTENSION IF NOT EXISTS fuzzystrmatch");
                assertEquals("fuzzystrmatch:master,pg_trgm:master", row(sql, "SELECT string_agg(extname || ':' "
                        + "|| extowner::regrole, ',' ORDER BY extname) FROM pg_extension WHERE extname <> 'plpgsql'"));
                assertEquals("false", row(sql, privilege));
                SQLException untrusted = assertThrows(SQLException.class,
                        () -> sql.execute("CREATE EXTENSION file_fdw"));
                assertEquals("42501", untrusted.getSQLState(), untrusted.getMessage());
            }
        } finally {
            deleteInstance(id);
        }
    }

    /**
     * The master installs the extensions RDS supports that PostgreSQL does not mark trusted, in its own database and
     * in a template0 database another role owns, without becoming a superuser, while a role outside rds_superuser
     * that may create objects in the database is refused. An IAM member is handed over to its role and may too.
     */
    @Test
    void theMasterCreatesSupportedUntrustedExtensionsWithoutBecomingASuperuser() throws Exception {
        String id = "master-untrusted-" + Long.toString(System.nanoTime(), 36);
        try {
            int port = createPostgresInstance(id, MASTER, PASSWORD, true);
            try (Connection connection = connect(port, "appdb", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                sql.execute("CREATE EXTENSION dblink");
                sql.execute("CREATE EXTENSION pg_stat_statements");
                assertEquals("dblink:master:false,pg_stat_statements:master:false", row(sql,
                        "SELECT string_agg(e.extname || ':' || e.extowner::regrole || ':' || r.rolsuper, ',' "
                                + "ORDER BY e.extname) FROM pg_extension e JOIN pg_roles r ON r.oid = e.extowner "
                                + "WHERE e.extname <> 'plpgsql'"));
                assertEquals("off", row(sql, "SELECT current_setting('is_superuser')"));
                for (String refused : new String[]{"CREATE ROLE escalated SUPERUSER",
                        "ALTER SYSTEM SET work_mem = '8MB'", "COPY (SELECT 1) TO PROGRAM 'true'"}) {
                    SQLException refusal = assertThrows(SQLException.class, () -> sql.execute(refused));
                    assertEquals("42501", refusal.getSQLState(), refusal.getMessage());
                }
                sql.execute("CREATE ROLE migrator");
                sql.execute("GRANT migrator TO master");
                sql.execute("CREATE DATABASE core OWNER migrator TEMPLATE template0");
                sql.execute("REVOKE migrator FROM master");
                sql.execute("CREATE ROLE writer LOGIN PASSWORD 'Writer123!'");
                sql.execute("GRANT writer TO master");
                sql.execute("CREATE DATABASE shared OWNER writer TEMPLATE template0");
                sql.execute("REVOKE writer FROM master");
                sql.execute("CREATE ROLE app_user LOGIN");
                sql.execute("GRANT rds_iam TO app_user");
                sql.execute("GRANT rds_superuser TO app_user");
            }
            try (Connection connection = connect(port, "core", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                String privilege = "SELECT has_database_privilege(current_database(), 'CREATE')::text";
                assertEquals("false", row(sql, privilege));
                sql.execute("CREATE EXTENSION dblink");
                sql.execute("CREATE EXTENSION pg_stat_statements");
                assertEquals("false", row(sql, privilege));
            }
            try (Connection connection = connect(port, "shared", login("writer", "Writer123!"));
                 Statement sql = connection.createStatement()) {
                sql.execute("CREATE EXTENSION pg_trgm");
                SQLException refusal = assertThrows(SQLException.class, () -> sql.execute("CREATE EXTENSION dblink"));
                assertEquals("42501", refusal.getSQLState(), refusal.getMessage());
                assertEquals("pg_trgm", row(sql, "SELECT string_agg(extname, ',') FROM pg_extension "
                        + "WHERE extname <> 'plpgsql'"));
            }
            try (Connection connection = connect(port, "shared", token(port, "app_user"));
                 Statement sql = connection.createStatement()) {
                sql.execute("CREATE EXTENSION dblink");
                assertEquals("app_user|off", row(sql, "SELECT session_user || '|' || current_setting('is_superuser')"));
            }
        } finally {
            deleteInstance(id);
        }
    }

    /**
     * A database that holds the two older Floci triggers but not the extension guard, as one initialized before
     * the guard existed does, gets the guard when a role first logs in, so an ordinary role is refused dblink
     * where the controls are trusted; a database that has all three is left as it is.
     */
    @Test
    void aDatabaseWithOnlyOldTriggersGetsItsExtensionGuardBeforeLogin() throws Exception {
        String id = "master-guard-" + Long.toString(System.nanoTime(), 36);
        try {
            int port = createPostgresInstance(id, MASTER, PASSWORD, false);
            try (Connection connection = connect(port, "appdb", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                sql.execute("CREATE ROLE writer LOGIN PASSWORD 'Writer123!'");
                sql.execute("GRANT writer TO master");
                sql.execute("CREATE DATABASE shared OWNER writer TEMPLATE template0");
                sql.execute("REVOKE writer FROM master");
            }
            try (Connection connection = connect(port, "shared", login("writer", "Writer123!"))) {
                assertEquals("3", guardTriggers(id));
            }
            String oid = asSuperuser(id, "shared", "SELECT oid FROM pg_event_trigger "
                    + "WHERE evtname = 'floci_extension_guard'");
            try (Connection connection = connect(port, "shared", login("writer", "Writer123!"))) {
                assertEquals("3", guardTriggers(id));
            }
            assertEquals(oid, asSuperuser(id, "shared", "SELECT oid FROM pg_event_trigger "
                    + "WHERE evtname = 'floci_extension_guard'"));

            asSuperuser(id, "shared", "ALTER EXTENSION plpgsql DROP EVENT TRIGGER floci_extension_guard; "
                    + "DROP EVENT TRIGGER floci_extension_guard");
            assertEquals("2", guardTriggers(id));

            try (Connection connection = connect(port, "shared", login("writer", "Writer123!"));
                 Statement sql = connection.createStatement()) {
                assertEquals("3", guardTriggers(id));
                SQLException refusal = assertThrows(SQLException.class, () -> sql.execute("CREATE EXTENSION dblink"));
                assertEquals("42501", refusal.getSQLState(), refusal.getMessage());
                assertEquals("0", asSuperuser(id, "shared", "SELECT count(*) FROM pg_extension "
                        + "WHERE extname = 'dblink'"));
            }
        } finally {
            deleteInstance(id);
        }
    }

    /**
     * An instance that is stopped and started again keeps its data, so the master keeps what it installed and
     * creates the same extensions in a database made afterwards.
     */
    @Test
    void theMasterStillCreatesUntrustedExtensionsAfterTheInstanceRestarts() throws Exception {
        String id = "master-restart-" + Long.toString(System.nanoTime(), 36);
        try {
            int port = createPostgresInstance(id, MASTER, PASSWORD, false);
            try (Connection connection = connect(port, "appdb", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                sql.execute("CREATE EXTENSION dblink");
            }
            rds("StopDBInstance").formParam("DBInstanceIdentifier", id).when().post("/").then().statusCode(200);
            rds("StartDBInstance").formParam("DBInstanceIdentifier", id).when().post("/").then().statusCode(200);
            int restartedPort = availablePort(id);
            try (Connection connection = connect(restartedPort, "appdb", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                assertEquals("dblink", row(sql, "SELECT string_agg(extname, ',') FROM pg_extension "
                        + "WHERE extname <> 'plpgsql'"));
                sql.execute("CREATE DATABASE fresh TEMPLATE template0");
            }
            try (Connection connection = connect(restartedPort, "fresh", login(MASTER, PASSWORD));
                 Statement sql = connection.createStatement()) {
                sql.execute("CREATE EXTENSION dblink");
                sql.execute("CREATE EXTENSION pg_stat_statements");
                assertEquals("false", row(sql, "SELECT rolsuper::text FROM pg_roles WHERE rolname = current_user"));
            }
        } finally {
            deleteInstance(id);
        }
    }

    /** The number of Floci extension triggers in {@code shared}, counted as the bootstrap superuser. */
    private String guardTriggers(String id) {
        return asSuperuser(id, "shared", "SELECT count(*) FROM pg_event_trigger "
                + "WHERE evtname LIKE 'floci_extension_%'");
    }

    /** Runs {@code sql} in {@code database} as rdsadmin, past the proxy, and returns its unaligned output. */
    private String asSuperuser(String id, String database, String sql) {
        String[] psql = {"psql", "-X", "-A", "-t", "-v", "ON_ERROR_STOP=1", "-U", "rdsadmin", "-d", database,
                "-c", sql};
        ContainerExec.Result result = ContainerExec.run(dockerClient,
                rdsService.getDbInstance(id).getContainerId(), psql, 30);
        assertEquals(0L, result.exitCode(), result.stderr());
        return result.stdout().trim();
    }

    private static String row(Statement sql, String query) throws SQLException {
        try (ResultSet rows = sql.executeQuery(query)) {
            rows.next();
            return rows.getString(1);
        }
    }

    private static void assertSessionUser(int port, Properties properties, String user) throws SQLException {
        try (Connection connection = connect(port, "appdb", properties);
             Statement sql = connection.createStatement()) {
            assertEquals(user + "|off", row(sql, "SELECT session_user || '|' || current_setting('is_superuser')"));
        }
    }

    /** Polls the instance until it is available and returns its endpoint port. */
    private static int availablePort(String id) throws InterruptedException {
        String path = "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.";
        for (int attempt = 0; attempt < 120; attempt++) {
            XmlPath instance = rds("DescribeDBInstances").formParam("DBInstanceIdentifier", id)
                    .when().post("/").then().statusCode(200).extract().xmlPath();
            if ("available".equals(instance.getString(path + "DBInstanceStatus"))) {
                return instance.getInt(path + "Endpoint.Port");
            }
            Thread.sleep(500);
        }
        throw new AssertionError("DB instance " + id + " did not become available");
    }

    private static void assertRefused(int port, String database, Properties properties, String sqlState) {
        SQLException refusal = assertThrows(SQLException.class, () -> connect(port, database, properties).close());
        assertEquals(sqlState, refusal.getSQLState(), refusal.getMessage());
    }

    private static Properties login(String user, String password) {
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("sslmode", "disable");
        properties.setProperty("connectTimeout", "5");
        return properties;
    }

    private static Properties token(int port, String user) throws Exception {
        return login(user, SigV4TokenTestHelper.createRdsToken("localhost", port, user,
                "test", "test", Instant.now(), 900));
    }

    private static Connection connect(int port, String database, Properties properties) throws SQLException {
        return new Driver().connect("jdbc:postgresql://localhost:" + port + "/" + database, properties);
    }
}
