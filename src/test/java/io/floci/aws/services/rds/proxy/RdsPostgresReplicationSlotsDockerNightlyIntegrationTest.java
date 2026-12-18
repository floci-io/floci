package io.floci.aws.services.rds.proxy;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.Driver;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.RdsRequests.assumeDocker;
import static io.floci.aws.testing.RdsRequests.deleteInstance;
import static io.floci.aws.testing.RdsRequests.rds;
import static io.floci.aws.testing.RdsRequests.waitForAvailableInstance;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A member of {@code rds_replication} manages logical replication slots over an ordinary SQL connection, as on RDS
 * (RDS User Guide, "Performing logical replication for Amazon RDS for PostgreSQL"), and nothing more.
 */
@QuarkusTest
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RdsPostgresReplicationSlotsDockerNightlyIntegrationTest {
    private static final String MASTER = "master";
    private static final String PASSWORD = "Master123!";
    private static final String APP_PASSWORD = "App123!";

    private static final String UNWRAPPED = "SELECT EXISTS (SELECT FROM pg_proc WHERE "
            + "proname = 'pg_create_logical_replication_slot' AND prolang = 12)";

    private static final String EXTENSION_PRIVILEGE_TRIGGERS = "SELECT count(*) FROM pg_event_trigger"
            + " WHERE evtname IN ('floci_extension_privilege_grant', 'floci_extension_privilege_revoke',"
            + " 'floci_extension_guard')";

    private static final String UNWRAP = """
            DO $$
            DECLARE
                item record;
            BEGIN
                FOR item IN SELECT e.evtname, EXISTS (SELECT FROM pg_depend d
                            WHERE d.classid = 'pg_event_trigger'::regclass AND d.objid = e.oid AND d.deptype = 'e')
                            AS member
                        FROM pg_event_trigger e WHERE e.evtname LIKE 'floci\\_%' LOOP
                    IF item.member THEN
                        EXECUTE format('ALTER EXTENSION plpgsql DROP EVENT TRIGGER %I', item.evtname);
                    END IF;
                    EXECUTE format('DROP EVENT TRIGGER %I', item.evtname);
                END LOOP;
                FOR item IN SELECT p.oid::regprocedure AS signature, EXISTS (SELECT FROM pg_depend d
                            WHERE d.classid = 'pg_proc'::regclass AND d.objid = p.oid AND d.deptype = 'e') AS member
                        FROM pg_proc p
                        WHERE p.pronamespace = 'pg_catalog'::regnamespace AND p.prolang <> 12
                          AND (p.proname LIKE 'floci\\_%'
                              OR EXISTS (SELECT FROM pg_proc b WHERE b.proname = 'floci_' || p.proname)) LOOP
                    IF item.member THEN
                        EXECUTE 'ALTER EXTENSION plpgsql DROP FUNCTION ' || item.signature;
                    END IF;
                    EXECUTE 'DROP FUNCTION ' || item.signature;
                END LOOP;
                FOR item IN SELECT p.oid::regprocedure AS signature, substr(p.proname, 7) AS original
                        FROM pg_proc p WHERE p.pronamespace = 'pg_catalog'::regnamespace AND p.prolang = 12
                          AND p.proname LIKE 'floci\\_%' LOOP
                    EXECUTE format('ALTER FUNCTION %s RENAME TO %I', item.signature, item.original);
                END LOOP;
            END
            $$""";

    @Inject
    RdsService rdsService;

    @Inject
    DockerClient dockerClient;

    @BeforeEach
    void checkDocker() throws InterruptedException {
        assumeDocker();
    }

    @ParameterizedTest
    @ValueSource(strings = {"13", "14", "15", "16", "17", "18"})
    void aMemberUsesLogicalSlotsWithAPasswordOrATokenUntilItsMembershipIsRevoked(String major) throws Exception {
        String id = uniqueId();
        try {
            int port = createInstance(id, major);
            asMaster(port, "appdb", "CREATE ROLE password_user LOGIN PASSWORD '" + APP_PASSWORD + "'",
                    "CREATE ROLE token_user LOGIN", "GRANT rds_iam TO token_user",
                    "GRANT rds_replication TO password_user, token_user", "CREATE TABLE events (id int)");
            asSuperuser(id, "appdb", "SELECT pg_create_physical_replication_slot('physical')");

            usesLogicalSlotsUntilRevoked(port, login("password_user", APP_PASSWORD), major);
            usesLogicalSlotsUntilRevoked(port, token(port, "token_user"), major);
        } finally {
            deleteInstance(id);
            rds("DeleteDBParameterGroup").formParam("DBParameterGroupName", id).when().post("/");
        }
    }

    @Test
    void membershipThroughAnotherRoleCountsWhileItMayExecuteTheFunctionAndOtherRolesKeepPostgresqlsOwnCheck() throws Exception {
        String id = uniqueId();
        try {
            int port = createInstance(id, "16");
            asMaster(port, "appdb", "CREATE ROLE replicators", "GRANT rds_replication TO replicators",
                    "CREATE ROLE indirect LOGIN PASSWORD '" + APP_PASSWORD + "'", "GRANT replicators TO indirect",
                    "CREATE ROLE outsider LOGIN PASSWORD '" + APP_PASSWORD + "'",
                    "CREATE ROLE replicator LOGIN PASSWORD '" + APP_PASSWORD + "'",
                    "CREATE ROLE physical_replicator", "CREATE ROLE switcher LOGIN PASSWORD '" + APP_PASSWORD + "'",
                    "GRANT physical_replicator TO switcher");
            asSuperuser(id, "appdb", "ALTER ROLE replicator REPLICATION");
            asSuperuser(id, "appdb", "ALTER ROLE physical_replicator REPLICATION");

            Properties indirect = login("indirect", APP_PASSWORD);
            indirect.setProperty("options", "-c search_path=public");
            try (Connection connection = connect(port, "appdb", indirect);
                 Statement sql = connection.createStatement()) {
                assertEquals("public", row(sql, "SHOW search_path"));
                assertEquals("named", row(sql, "SELECT slot_name FROM pg_create_logical_replication_slot("
                        + "slot_name => 'named', plugin => 'test_decoding', temporary => true)"));
                assertEquals("qualified", row(sql, "SELECT slot_name FROM "
                        + "pg_catalog.pg_create_logical_replication_slot('qualified', 'pgoutput')"));
                sql.execute("SELECT pg_catalog.pg_drop_replication_slot('qualified')");
                refusedToUseSlots(sql, "SELECT pg_create_physical_replication_slot('indirect_physical')", "16");
            }
            try (Connection connection = connect(port, "appdb", login("outsider", APP_PASSWORD));
                 Statement sql = connection.createStatement()) {
                refusedToUseSlots(sql, "SELECT pg_create_logical_replication_slot('outsider', 'pgoutput')", "16");
            }
            try (Connection connection = connect(port, "appdb", login("replicator", APP_PASSWORD));
                 Statement sql = connection.createStatement()) {
                assertEquals("replicator_physical", row(sql,
                        "SELECT slot_name FROM pg_create_physical_replication_slot('replicator_physical')"));
                sql.execute("SELECT pg_drop_replication_slot('replicator_physical')");
            }
            try (Connection connection = connect(port, "appdb", login("switcher", APP_PASSWORD));
                 Statement sql = connection.createStatement()) {
                refusedToUseSlots(sql, "SELECT pg_create_physical_replication_slot('switcher_physical')", "16");
                sql.execute("SET ROLE physical_replicator");
                assertEquals("switcher_physical", row(sql, "SELECT slot_name FROM "
                        + "pg_create_physical_replication_slot('switcher_physical', false, true)"));
            }

            asSuperuser(id, "appdb", "REVOKE EXECUTE ON FUNCTION "
                    + "pg_create_logical_replication_slot(name, name, boolean, boolean) FROM PUBLIC");
            try (Connection connection = connect(port, "appdb", login("indirect", APP_PASSWORD));
                 Statement sql = connection.createStatement()) {
                SQLException refusal = assertThrows(SQLException.class, () -> sql.execute(
                        "SELECT pg_create_logical_replication_slot('revoked', 'pgoutput')"));
                assertEquals("42501", refusal.getSQLState(), refusal.getMessage());
                assertTrue(refusal.getMessage().startsWith(
                        "ERROR: permission denied for function pg_create_logical_replication_slot"),
                        refusal.getMessage());
                refusedToUseSlots(sql,
                        "SELECT floci_member_pg_create_logical_replication_slot('revoked', 'pgoutput')", "16");
            }
        } finally {
            deleteInstance(id);
            rds("DeleteDBParameterGroup").formParam("DBParameterGroupName", id).when().post("/");
        }
    }

    @Test
    void aDatabaseGetsTheFunctionsFromItsFirstSessionsAndKeepsThemAndTheirGrantsThroughASnapshot() throws Exception {
        String id = uniqueId();
        String snapshot = id + "-snap";
        String restored = id + "-restored";
        ExecutorService sessions = Executors.newFixedThreadPool(4);
        try {
            int port = createInstance(id, "16");
            asMaster(port, "appdb", "CREATE ROLE app_user LOGIN PASSWORD '" + APP_PASSWORD + "'",
                    "GRANT rds_replication TO app_user", "CREATE DATABASE fresh TEMPLATE template0");
            assertEquals("t", asSuperuser(id, "fresh", UNWRAPPED));
            asSuperuser(id, "fresh", "CREATE VIEW changes AS SELECT * FROM pg_logical_slot_peek_changes('none', NULL, NULL)");

            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> slots = new ArrayList<>();
            for (int session = 0; session < 4; session++) {
                String slot = "first_" + session;
                slots.add(sessions.submit(() -> {
                    start.await();
                    try (Connection connection = connect(port, "fresh", login("app_user", APP_PASSWORD));
                         Statement sql = connection.createStatement()) {
                        return row(sql, "SELECT slot_name FROM pg_create_logical_replication_slot('" + slot
                                + "', 'test_decoding', true)");
                    }
                }));
            }
            start.countDown();
            for (int session = 0; session < 4; session++) {
                assertEquals("first_" + session, slots.get(session).get(60, TimeUnit.SECONDS));
            }
            assertEquals("f", asSuperuser(id, "fresh", UNWRAPPED));

            asSuperuser(id, "appdb", UNWRAP);
            assertEquals("t", asSuperuser(id, "appdb", UNWRAPPED));
            assertEquals("0", asSuperuser(id, "appdb", EXTENSION_PRIVILEGE_TRIGGERS));
            try (Connection connection = connect(port, "appdb", login("app_user", APP_PASSWORD));
                 Statement sql = connection.createStatement()) {
                assertEquals("again", row(sql, "SELECT slot_name FROM pg_create_logical_replication_slot("
                        + "'again', 'test_decoding', true)"));
            }

            asSuperuser(id, "appdb", "REVOKE EXECUTE ON FUNCTION pg_drop_replication_slot(name) FROM PUBLIC");
            rds("CreateDBSnapshot").formParam("DBInstanceIdentifier", id)
                    .formParam("DBSnapshotIdentifier", snapshot).when().post("/").then().statusCode(200);
            rds("RestoreDBInstanceFromDBSnapshot").formParam("DBInstanceIdentifier", restored)
                    .formParam("DBSnapshotIdentifier", snapshot).when().post("/").then().statusCode(200);
            waitForAvailableInstance(restored);
            assertEquals("f", asSuperuser(restored, "fresh", UNWRAPPED));
            assertEquals("1", asSuperuser(restored, "fresh", "SELECT count(*) FROM pg_views WHERE viewname = 'changes'"));
            assertEquals("f", asSuperuser(restored, "appdb", UNWRAPPED));
            assertEquals("3", asSuperuser(restored, "appdb", EXTENSION_PRIVILEGE_TRIGGERS));
            assertEquals("f", asSuperuser(restored, "appdb",
                    "SELECT has_function_privilege('app_user', 'pg_drop_replication_slot(name)', 'EXECUTE')"));
        } finally {
            sessions.shutdownNow();
            deleteInstance(restored);
            rds("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshot).when().post("/");
            deleteInstance(id);
            rds("DeleteDBParameterGroup").formParam("DBParameterGroupName", id).when().post("/");
        }
    }

    private void usesLogicalSlotsUntilRevoked(int port, Properties member, String major) throws Exception {
        String user = member.getProperty("user");
        try (Connection connection = connect(port, "appdb", member);
             Statement sql = connection.createStatement()) {
            assertEquals(user + "_pgoutput", row(sql, "SELECT slot_name FROM pg_create_logical_replication_slot('"
                    + user + "_pgoutput', 'pgoutput')"));
            sql.execute("SELECT pg_drop_replication_slot('" + user + "_pgoutput')");

            String slot = user + "_decoding";
            assertEquals(slot, row(sql, "SELECT slot_name FROM pg_create_logical_replication_slot('" + slot
                    + "', 'test_decoding')"));
            asMaster(port, "appdb", "INSERT INTO events VALUES (42)");
            assertEquals("table public.events: INSERT: id[integer]:42", row(sql,
                    "SELECT data FROM pg_logical_slot_get_changes('" + slot + "', NULL, NULL) WHERE data LIKE 'table%'"));
            asMaster(port, "appdb", "INSERT INTO events VALUES (43)");
            assertEquals(slot, row(sql, "SELECT slot_name FROM pg_replication_slot_advance('" + slot
                    + "', pg_current_wal_lsn())"));
            assertEquals("0", row(sql, "SELECT count(*) FROM pg_logical_slot_peek_changes('" + slot
                    + "', NULL, NULL) WHERE data LIKE 'table%'"));
            sql.execute("SELECT pg_drop_replication_slot('" + slot + "')");

            refusedToUseSlots(sql, "SELECT pg_create_physical_replication_slot('" + user + "_physical')", major);
            refusedToUseSlots(sql, "SELECT pg_copy_physical_replication_slot('physical', '" + user + "_copy')", major);
            refusedToUseSlots(sql, "SELECT pg_replication_slot_advance('physical', pg_current_wal_lsn())", major);
            refusedToUseSlots(sql, "SELECT pg_drop_replication_slot('physical')", major);

            asMaster(port, "appdb", "REVOKE rds_replication FROM " + user);
            refusedToUseSlots(sql, "SELECT pg_create_logical_replication_slot('" + user + "_revoked', 'pgoutput')",
                    major);
            assertEquals("false", row(sql, "SELECT rolreplication::text FROM pg_roles WHERE rolname = current_user"));
        }
    }

    private static void refusedToUseSlots(Statement sql, String query, String major) {
        SQLException refusal = assertThrows(SQLException.class, () -> sql.execute(query));
        assertEquals("42501", refusal.getSQLState(), refusal.getMessage());
        String message = Integer.parseInt(major) >= 16
                ? "ERROR: permission denied to use replication slots\n"
                        + "  Detail: Only roles with the REPLICATION attribute may use replication slots."
                : "ERROR: must be superuser or replication role to use replication slots";
        assertTrue(refusal.getMessage().startsWith(message), refusal.getMessage());
    }

    private static int createInstance(String id, String major) {
        rds("CreateDBParameterGroup").formParam("DBParameterGroupName", id)
                .formParam("DBParameterGroupFamily", "postgres" + major).formParam("Description", "logical")
                .when().post("/").then().statusCode(200);
        rds("ModifyDBParameterGroup").formParam("DBParameterGroupName", id)
                .formParam("Parameters.member.1.ParameterName", "rds.logical_replication")
                .formParam("Parameters.member.1.ParameterValue", "1")
                .formParam("Parameters.member.1.ApplyMethod", "pending-reboot")
                .when().post("/").then().statusCode(200);
        rds("CreateDBInstance").formParam("DBInstanceIdentifier", id).formParam("Engine", "postgres")
                .formParam("EngineVersion", major).formParam("MasterUsername", MASTER)
                .formParam("MasterUserPassword", PASSWORD).formParam("DBName", "appdb")
                .formParam("AllocatedStorage", "20").formParam("DBInstanceClass", "db.t3.micro")
                .formParam("EnableIAMDatabaseAuthentication", true).formParam("DBParameterGroupName", id)
                .when().post("/").then().statusCode(200);
        return waitForAvailableInstance(id).endpoint().port();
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

    private static void asMaster(int port, String database, String... statements) throws SQLException {
        try (Connection connection = connect(port, database, login(MASTER, PASSWORD));
             Statement sql = connection.createStatement()) {
            for (String statement : statements) {
                sql.execute(statement);
            }
        }
    }

    private static String row(Statement sql, String query) throws SQLException {
        try (ResultSet rows = sql.executeQuery(query)) {
            assertTrue(rows.next(), query);
            return rows.getString(1);
        }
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

    private static String uniqueId() {
        return "slots-" + Long.toString(System.nanoTime(), 36);
    }
}
