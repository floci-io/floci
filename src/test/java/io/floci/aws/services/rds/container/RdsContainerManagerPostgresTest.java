package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.testing.TestDockerClients;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Round-trip test for PostgreSQL snapshot dump and restore using real Docker containers.
 * Verifies that a dump taken from one container can be restored into a fresh container
 * with the same master user, which previously failed due to "current user cannot be dropped".
 */
@Tag("docker")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RdsContainerManagerPostgresTest {

    private static final String IMAGE = "postgres:16-alpine";
    private static final String MASTER_USER = "admin";
    private static final String MASTER_PASSWORD = "secret";
    private static final String DB_NAME = "appdb";
    private static final int PG_PORT = 5432;
    private static final String WRAPPED = "SELECT prolang <> 12 FROM pg_proc "
            + "WHERE proname = 'pg_create_logical_replication_slot' AND pronamespace = 'pg_catalog'::regnamespace";
    private static final String UNGUARD = """
            DO $$
            DECLARE
                definition text;
            BEGIN
                FOR definition IN SELECT replace(pg_get_functiondef(oid), 'floci_guarded_', 'floci_') FROM pg_proc
                        WHERE proname IN ('pg_create_logical_replication_slot',
                            'floci_member_pg_create_logical_replication_slot') LOOP
                    EXECUTE definition;
                END LOOP;
                DROP FUNCTION floci_guarded_pg_create_logical_replication_slot(name, name, boolean, boolean);
                ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
            END
            $$""";
    private static final String SLOT_REFUSAL = "ERROR:  permission denied to use replication slots";

    private DockerClient dockerClient;
    private String sourceContainerId;
    private String targetContainerId;
    private String slotContainerId;
    private String extensionContainerId;
    private String untrustedContainerId;
    private String definerContainerId;
    private String rotationContainerId;

    @BeforeAll
    void setUp() {
        try {
            dockerClient = TestDockerClients.local();
            dockerClient.pingCmd().exec();
        } catch (Exception e) {
            assumeTrue(false, "Docker is not available: " + e.getMessage());
        }

        try {
            dockerClient.pullImageCmd(IMAGE).start().awaitCompletion(120, TimeUnit.SECONDS);
        } catch (Exception e) {
            assumeTrue(false, "Could not pull " + IMAGE + ": " + e.getMessage());
        }
    }

    @AfterAll
    void tearDown() {
        removeContainer(sourceContainerId);
        removeContainer(targetContainerId);
        removeContainer(slotContainerId);
        removeContainer(extensionContainerId);
        removeContainer(untrustedContainerId);
        removeContainer(definerContainerId);
        removeContainer(rotationContainerId);
        if (dockerClient != null) {
            try {
                dockerClient.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    @Test
    void snapshotRoundTripPreservesDataWithNonDefaultUser() throws Exception {
        // 1. Start source container with non-default master user
        sourceContainerId = startPostgresContainer("floci-test-pg-source");
        waitForPostgresReady(sourceContainerId, MASTER_USER, DB_NAME, 60);

        // 2. Create a probe table with data in the application database
        execPsql(sourceContainerId, MASTER_USER, DB_NAME,
                "CREATE TABLE probe (id serial PRIMARY KEY, value text);"
                        + "INSERT INTO probe (value) VALUES ('round-trip-test');");

        // 3. Dump using the production code path
        RdsContainerManager manager = createManager();
        String dump = manager.createPostgresSnapshot(sourceContainerId, MASTER_USER);

        assertTrue(dump.contains("CREATE ROLE " + MASTER_USER),
                "Dump should contain CREATE ROLE for the master user");
        assertTrue(dump.contains(DB_NAME),
                "Dump should reference the application database");

        // 4. Start a fresh target container with the same master user
        targetContainerId = startPostgresContainer("floci-test-pg-target");
        waitForPostgresReady(targetContainerId, MASTER_USER, DB_NAME, 60);

        // 5. Restore using the production code path
        manager.restorePostgresSnapshot(targetContainerId, MASTER_USER, dump);

        // 6. Verify the probe row exists in the target
        String result = queryPsql(targetContainerId, MASTER_USER, DB_NAME,
                "SELECT value FROM probe WHERE id = 1");
        assertEquals("round-trip-test", result.trim(),
                "Restored database should contain the probe row");
        assertEquals("rds_iam\nrds_replication", queryPsql(targetContainerId, MASTER_USER, DB_NAME,
                "SELECT rolname FROM pg_roles WHERE rolname IN ('rds_iam', 'rds_replication') ORDER BY 1").trim(),
                "A dump without the predefined roles should restore with them");
    }

    @Test
    void slotFunctionsInEveryDatabaseLetAMemberUseLogicalSlotsWhileItMayExecuteThem() throws Exception {
        slotContainerId = startPostgresContainer("floci-test-pg-slots");
        waitForPostgresReady(slotContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(slotContainerId, MASTER_USER, DB_NAME, RdsContainerManager.postgresIamRoleInitSql());
        String oddName = "odd\nname ";
        execPsql(slotContainerId, MASTER_USER, "postgres", "CREATE DATABASE \"" + oddName + "\"");
        execPsql(slotContainerId, MASTER_USER, DB_NAME,
                "REVOKE EXECUTE ON FUNCTION pg_drop_replication_slot(name) FROM PUBLIC");

        String[] install = {"sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER};
        for (int run = 0; run < 2; run++) {
            ContainerExec.Result result = exec(slotContainerId, install, 60);
            assertEquals(0, result.exitCode(), result.stderr());
            if (run == 0) {
                // As an earlier Floci left a database, one whose new functions PUBLIC may not execute.
                execPsql(slotContainerId, MASTER_USER, DB_NAME, UNGUARD);
            }
        }
        for (String database : List.of("postgres", "template1", DB_NAME, oddName)) {
            assertEquals("t", queryPsql(slotContainerId, MASTER_USER, database, WRAPPED).trim(), database);
        }

        execPsql(slotContainerId, MASTER_USER, DB_NAME, "CREATE ROLE member LOGIN;"
                + "GRANT rds_replication TO member; CREATE ROLE outsider LOGIN;");
        assertEquals("member_slot", queryPsql(slotContainerId, "member", DB_NAME,
                "SELECT slot_name FROM pg_create_logical_replication_slot('member_slot', 'test_decoding', true)")
                .trim());
        createsSlotsWhileOtherSessionsChangeTheCatalog();
        assertRefused("member", "SELECT pg_drop_replication_slot('member_slot')",
                "ERROR:  permission denied for function pg_drop_replication_slot");
        assertRefused("member", "SELECT pg_create_physical_replication_slot('member_physical')", SLOT_REFUSAL);
        assertRefused("outsider", "SELECT pg_create_logical_replication_slot('outsider_slot', 'test_decoding')",
                SLOT_REFUSAL);

        execPsql(slotContainerId, MASTER_USER, DB_NAME, "REVOKE EXECUTE ON FUNCTION "
                + "pg_create_logical_replication_slot(name, name, boolean, boolean) FROM PUBLIC");
        assertRefused("member", "SELECT pg_create_logical_replication_slot('revoked', 'test_decoding')",
                "ERROR:  permission denied for function pg_create_logical_replication_slot");
        assertRefused("member",
                "SELECT floci_member_pg_create_logical_replication_slot('revoked', 'test_decoding')", SLOT_REFUSAL);
    }

    /** A slot call of a member and of a superuser succeeds however other sessions' DDL falls around it. */
    private void createsSlotsWhileOtherSessionsChangeTheCatalog() throws Exception {
        ContainerExec.Result slots = exec(slotContainerId, new String[]{"sh", "-c", """
                touch /tmp/ddl
                for session in 1 2 3; do
                  while [ -e /tmp/ddl ]; do
                    echo "BEGIN; CREATE FUNCTION ddl_$session() RETURNS int LANGUAGE sql AS 'SELECT 1';"
                    echo "SELECT pg_sleep(0.01); COMMIT; DROP FUNCTION ddl_$session();"
                    sleep 0.01
                  done | psql -X -q -U admin -d appdb > /dev/null &
                done
                failed=0
                for slot in $(seq 20); do
                  for role in member admin; do
                    psql -X -q -v ON_ERROR_STOP=1 -U $role -d appdb -c "SELECT pg_create_logical_replication_slot(
                      'ddl_${role}_$slot', 'test_decoding', true)" > /dev/null || failed=1
                  done
                done
                rm /tmp/ddl
                wait
                exit $failed
                """}, 60);
        assertEquals(0, slots.exitCode(), slots.stderr());
    }

    /**
     * A member of rds_superuser creates and updates a trusted extension in a database another role owns, holding
     * CREATE on it for that command only, through an update script that runs ALTER EXTENSION itself, and a dump
     * of the database leaves the triggers out.
     */
    @Test
    void extensionPrivilegeLetsAnRdsSuperuserMemberCreateATrustedExtensionInADatabaseItDoesNotOwn()
            throws Exception {
        extensionContainerId = startPostgresContainer("floci-test-pg-extensions");
        waitForPostgresReady(extensionContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(extensionContainerId, MASTER_USER, "postgres", "CREATE ROLE rds_superuser; CREATE ROLE member LOGIN;"
                + "GRANT rds_superuser TO member; CREATE ROLE outsider LOGIN; CREATE ROLE owner_role;"
                + "CREATE ROLE switched; GRANT rds_superuser TO switched; GRANT switched TO member");
        execPsql(extensionContainerId, MASTER_USER, "postgres", "CREATE DATABASE owned OWNER owner_role");

        String[] install = {"sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER};
        for (int run = 0; run < 2; run++) {
            ContainerExec.Result result = exec(extensionContainerId, install, 60);
            assertEquals(0, result.exitCode(), result.stderr());
        }

        String privilege = "SELECT has_database_privilege(current_database(), 'CREATE')";
        assertEquals("f", queryPsql(extensionContainerId, "member", "owned", privilege).trim());
        execPsql(extensionContainerId, "member", "owned", "CREATE EXTENSION pg_trgm");
        execPsql(extensionContainerId, "member", "owned", "CREATE EXTENSION cube VERSION '1.2'");
        execPsql(extensionContainerId, "member", "owned", "ALTER EXTENSION cube UPDATE");
        assertEquals("cube:member:true|pg_trgm:member:true", queryPsql(extensionContainerId, "member", "owned",
                "SELECT string_agg(e.extname || ':' || e.extowner::regrole || ':'"
                        + " || (e.extversion = a.default_version), '|' ORDER BY e.extname)"
                        + " FROM pg_extension e JOIN pg_available_extensions a"
                        + " ON a.name = e.extname WHERE e.extname IN ('cube', 'pg_trgm')").trim());
        assertEquals("f", queryPsql(extensionContainerId, "member", "owned", privilege).trim());

        assertRefused(extensionContainerId, "member", "owned", "CREATE EXTENSION file_fdw",
                "ERROR:  permission denied to create extension \"file_fdw\"");
        assertRefused(extensionContainerId, "member", "owned", "CREATE SCHEMA reporting",
                "ERROR:  permission denied for database owned");
        assertRefused(extensionContainerId, "outsider", "owned", "CREATE EXTENSION btree_gin",
                "ERROR:  permission denied to create extension \"btree_gin\"");
        assertEquals("f", queryPsql(extensionContainerId, "member", "owned", privilege).trim());

        // After SET ROLE the role it names runs the command: PostgreSQL checks its privilege and makes it the owner.
        execPsql(extensionContainerId, "member", "owned", "SET ROLE switched; CREATE EXTENSION citext");
        assertEquals("switched|false|false", queryPsql(extensionContainerId, "member", "owned",
                "SELECT extowner::regrole || '|' || has_database_privilege('switched', current_database(), 'CREATE')"
                        + " || '|' || has_database_privilege('member', current_database(), 'CREATE')"
                        + " FROM pg_extension WHERE extname = 'citext'").trim());
        // A session that holds the grant's lock fails the command after a while instead of stalling it.
        assertTrue(queryPsql(extensionContainerId, MASTER_USER, "owned", "SELECT array_to_string(proconfig, ',')"
                + " FROM pg_proc WHERE proname = 'floci_extension_privilege_grant'").contains("lock_timeout=30s"));

        ContainerExec.Result dump = exec(extensionContainerId,
                new String[]{"pg_dump", "-U", MASTER_USER, "-d", "owned"}, 60);
        assertEquals(0, dump.exitCode(), dump.stderr());
        assertTrue(dump.stdout().contains("CREATE EXTENSION IF NOT EXISTS pg_trgm"), dump.stdout());
        assertFalse(dump.stdout().contains("floci_extension_privilege"), dump.stdout());

        // A second member's CREATE EXTENSION starts while the first one's transaction holds its grant, and goes
        // ahead once that commits.
        ContainerExec.Result concurrent = exec(extensionContainerId, new String[]{"sh", "-c", """
                set -e
                count() { psql -X -tAq -U admin -d owned -c "SELECT count(*) FROM $1"; }
                mkfifo /tmp/first
                psql -X -q -v ON_ERROR_STOP=1 -U member -d owned < /tmp/first > /tmp/first.out 2>&1 &
                first=$!
                exec 3> /tmp/first
                echo "BEGIN; CREATE EXTENSION hstore;" >&3
                until [ "$(count "pg_stat_activity WHERE usename = 'member' AND state = 'idle in transaction'")" = 1 ]
                do :; done
                psql -X -q -v ON_ERROR_STOP=1 -U member -d owned -c "CREATE EXTENSION fuzzystrmatch" \
                  > /tmp/second.out 2>&1 &
                second=$!
                until [ "$(count "pg_stat_activity WHERE wait_event_type = 'Lock'
                  AND query = 'CREATE EXTENSION fuzzystrmatch'")" = 1 ]; do :; done
                echo "COMMIT;" >&3
                exec 3>&-
                wait "$first" || { cat /tmp/first.out; exit 1; }
                wait "$second" || { cat /tmp/second.out; exit 1; }
                """}, 60);
        assertEquals(0, concurrent.exitCode(), concurrent.stdout() + concurrent.stderr());
        assertEquals("fuzzystrmatch:member|hstore:member", queryPsql(extensionContainerId, "member", "owned",
                "SELECT string_agg(extname || ':' || extowner::regrole, '|' ORDER BY extname) FROM pg_extension"
                        + " WHERE extname IN ('fuzzystrmatch', 'hstore')").trim());
        assertEquals("f", queryPsql(extensionContainerId, "member", "owned", privilege).trim());
    }

    /**
     * A member of rds_superuser owning its database installs the extensions RDS supports that PostgreSQL does not
     * mark trusted, as an ordinary role, while any other role is refused and left without the extension, and the
     * control preparation is safe to run again.
     */
    @Test
    void untrustedExtensionsRequireInheritedRdsSuperuserWithoutElevatingTheRole() throws Exception {
        untrustedContainerId = startPostgresContainer("floci-test-pg-untrusted");
        waitForPostgresReady(untrustedContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(untrustedContainerId, MASTER_USER, "postgres", "CREATE ROLE rds_superuser NOLOGIN;"
                + "CREATE ROLE master LOGIN; GRANT rds_superuser TO master;"
                + "CREATE ROLE grouped NOLOGIN; GRANT rds_superuser TO grouped; CREATE ROLE inherited LOGIN;"
                + "GRANT grouped TO inherited; CREATE ROLE switched LOGIN; GRANT rds_superuser TO switched;"
                + "GRANT switched TO master; CREATE ROLE outsider LOGIN; CREATE ROLE other NOLOGIN");
        for (String database : List.of("masterdb OWNER master", "openedb OWNER outsider", "pooldb OWNER other",
                "seconddb OWNER master")) {
            execPsql(untrustedContainerId, MASTER_USER, "postgres", "CREATE DATABASE " + database);
        }
        execPsql(untrustedContainerId, MASTER_USER, "postgres", "GRANT CREATE ON DATABASE pooldb TO outsider;"
                + "GRANT CREATE ON DATABASE seconddb TO outsider; GRANT outsider TO master");

        for (int run = 0; run < 2; run++) {
            ContainerExec.Result functions = exec(untrustedContainerId,
                    new String[]{"sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER},
                    60);
            assertEquals(0, functions.exitCode(), functions.stderr());
            ContainerExec.Result controls = exec(untrustedContainerId, new String[]{"sh", "-c",
                    RdsContainerManager.postgresUntrustedExtensionControlsScript(), "sh", MASTER_USER}, 60);
            assertEquals(0, controls.exitCode(), controls.stderr());
        }
        String controls = exec(untrustedContainerId, new String[]{"sh", "-c",
                "cat $(pg_config --sharedir)/extension/dblink.control"}, 30).stdout();
        assertEquals(1, controls.lines().filter(line -> line.equals("trusted = true")).count(), controls);

        execPsql(untrustedContainerId, "master", "masterdb", "CREATE EXTENSION dblink;"
                + "CREATE EXTENSION pg_stat_statements");
        assertEquals("dblink:master:false:off|pg_stat_statements:master:false:off", queryPsql(untrustedContainerId, "master",
                "masterdb", "SELECT string_agg(e.extname || ':' || e.extowner::regrole || ':' || r.rolsuper || ':'"
                        + " || current_setting('is_superuser'), '|' ORDER BY e.extname) FROM pg_extension e"
                        + " JOIN pg_roles r ON r.oid = e.extowner WHERE e.extname IN ('dblink', 'pg_stat_statements')")
                .trim());
        execPsql(untrustedContainerId, MASTER_USER, "postgres", "CREATE DATABASE inheriteddb OWNER inherited");
        execPsql(untrustedContainerId, "inherited", "inheriteddb", "CREATE EXTENSION dblink");
        execPsql(untrustedContainerId, "master", "masterdb", "BEGIN; SET ROLE switched; CREATE EXTENSION IF NOT EXISTS"
                + " dblink; COMMIT");

        String refusal = "ERROR:  permission denied to create extension";
        assertRefused(untrustedContainerId, "outsider", "openedb", "CREATE EXTENSION dblink", refusal);
        assertRefused(untrustedContainerId, "outsider", "openedb", "CREATE EXTENSION pg_stat_statements", refusal);
        ContainerExec.Result named = exec(untrustedContainerId, new String[]{"psql", "-v", "ON_ERROR_STOP=1",
                "-v", "VERBOSITY=verbose", "-U", "outsider", "-d", "openedb", "-c", "CREATE EXTENSION dblink"}, 30);
        assertTrue(named.stderr().contains("ERROR:  42501: permission denied to create extension \"dblink\"\n"),
                named.stderr());
        assertTrue(named.stderr().contains("HINT:  Must be superuser to create this extension.\n"),
                named.stderr());
        assertRefused(untrustedContainerId, "outsider", "pooldb", "CREATE EXTENSION dblink", refusal);
        assertRefused(untrustedContainerId, "master", "seconddb", "SET ROLE outsider; CREATE EXTENSION dblink",
                refusal);
        assertEquals("0", queryPsql(untrustedContainerId, MASTER_USER, "seconddb",
                "SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'").trim());
        assertEquals("0", queryPsql(untrustedContainerId, MASTER_USER, "openedb",
                "SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'").trim());
        assertEquals("0", queryPsql(untrustedContainerId, MASTER_USER, "pooldb",
                "SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'").trim());

        // Trusted extensions keep their own rule, and a role that is not a member gains nothing by it.
        execPsql(untrustedContainerId, "outsider", "openedb", "CREATE EXTENSION pg_trgm");
        execPsql(untrustedContainerId, "master", "seconddb", "SET ROLE outsider; CREATE EXTENSION pg_trgm");
        assertRefused(untrustedContainerId, "master", "masterdb", "CREATE EXTENSION file_fdw",
                "ERROR:  permission denied to create extension \"file_fdw\"");
        assertRefused(untrustedContainerId, "master", "masterdb", "CREATE ROLE escalated SUPERUSER",
                "ERROR:  permission denied");
        assertEquals("f", queryPsql(untrustedContainerId, MASTER_USER, "postgres",
                "SELECT rolsuper FROM pg_roles WHERE rolname = 'master'").trim());

        // A member dropped from rds_superuser is refused on its next command.
        execPsql(untrustedContainerId, MASTER_USER, "postgres", "REVOKE rds_superuser FROM master;"
                + "REVOKE switched FROM master");
        execPsql(untrustedContainerId, MASTER_USER, "masterdb", "DROP EXTENSION dblink");
        assertRefused(untrustedContainerId, "master", "masterdb", "CREATE EXTENSION dblink", refusal);
        // The guard cannot be switched off or changed by the role it restricts.
        assertRefused(untrustedContainerId, "outsider", "openedb", "ALTER EVENT TRIGGER floci_extension_guard DISABLE",
                "ERROR:  must be owner of event trigger floci_extension_guard");
    }

    /**
     * The guard judges the role the command runs as, so a SECURITY DEFINER function installs an untrusted
     * extension for its owner's standing, not its caller's.
     */
    @Test
    void guardJudgesTheCurrentRoleInsideASecurityDefinerFunction() throws Exception {
        definerContainerId = startPostgresContainer("floci-test-pg-definer");
        waitForPostgresReady(definerContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(definerContainerId, MASTER_USER, "postgres", "CREATE ROLE rds_superuser NOLOGIN;"
                + "CREATE ROLE definer_member LOGIN; GRANT rds_superuser TO definer_member;"
                + "CREATE ROLE caller_outsider LOGIN; CREATE ROLE definer_outsider LOGIN;"
                + "CREATE ROLE caller_member LOGIN; GRANT rds_superuser TO caller_member");
        execPsql(definerContainerId, MASTER_USER, "postgres", "CREATE DATABASE memberdb OWNER definer_member");
        execPsql(definerContainerId, MASTER_USER, "postgres", "CREATE DATABASE outsiderdb OWNER definer_outsider");
        ContainerExec.Result functions = exec(definerContainerId,
                new String[]{"sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER}, 60);
        assertEquals(0, functions.exitCode(), functions.stderr());
        ContainerExec.Result controls = exec(definerContainerId, new String[]{"sh", "-c",
                RdsContainerManager.postgresUntrustedExtensionControlsScript(), "sh", MASTER_USER}, 60);
        assertEquals(0, controls.exitCode(), controls.stderr());

        String createFunction = "CREATE FUNCTION install_dblink() RETURNS void LANGUAGE plpgsql SECURITY DEFINER"
                + " AS $$ BEGIN CREATE EXTENSION dblink; END $$; GRANT EXECUTE ON FUNCTION install_dblink() TO ";
        execPsql(definerContainerId, "definer_member", "memberdb", createFunction + "caller_outsider");
        execPsql(definerContainerId, "caller_outsider", "memberdb", "SELECT install_dblink()");
        assertEquals("definer_member", queryPsql(definerContainerId, MASTER_USER, "memberdb",
                "SELECT extowner::regrole FROM pg_extension WHERE extname = 'dblink'").trim());

        execPsql(definerContainerId, "definer_outsider", "outsiderdb", createFunction + "caller_member");
        assertRefused(definerContainerId, "caller_member", "outsiderdb", "SELECT install_dblink()",
                "ERROR:  permission denied to create extension \"dblink\"");
        assertEquals("0", queryPsql(definerContainerId, MASTER_USER, "outsiderdb",
                "SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'").trim());
    }

    /**
     * A rotation's statement goes through psql, which runs a backslash command it finds outside a literal. The master
     * may turn standard_conforming_strings off for its own role, and then a backslash escapes the quote after it.
     */
    @Test
    void aRotationSetsAPasswordWithABackslashExactlyWhenTheRoleTurnsStandardConformingStringsOff() throws Exception {
        rotationContainerId = startPostgresContainer("floci-test-pg-rotation");
        waitForPostgresReady(rotationContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(rotationContainerId, MASTER_USER, "postgres",
                "ALTER ROLE " + MASTER_USER + " SET standard_conforming_strings = off");
        String password = "a\\';\\! touch /tmp/escaped #";

        createManager().rotateMasterPassword("floci-test-pg-rotation", rotationContainerId, DatabaseEngine.POSTGRES,
                MASTER_USER, MASTER_PASSWORD, password);

        assertEquals(1, exec(rotationContainerId, new String[]{"test", "-e", "/tmp/escaped"}, 10).exitCode(),
                "psql ran the shell command after the password's quote");
        // Loopback is trusted in the image, so log in over the container's own address, which asks for the password.
        String addresses = exec(rotationContainerId, new String[]{"hostname", "-i"}, 10).stdout().trim();
        String[] login = {"psql", "-h", addresses.split("\\s+")[0], "-U", MASTER_USER, "-d", "postgres", "-tAc", "SELECT 1"};
        ContainerExec.Result rotated = ContainerExec.run(dockerClient, rotationContainerId, login,
                List.of("PGPASSWORD=" + password), 30);
        assertEquals(0, rotated.exitCode(), rotated.stderr());
        assertNotEquals(0, ContainerExec.run(dockerClient, rotationContainerId, login,
                List.of("PGPASSWORD=" + MASTER_PASSWORD), 30).exitCode(), "The old password still logs in");
    }

    private void assertRefused(String user, String sql, String error) {
        assertRefused(slotContainerId, user, DB_NAME, sql, error);
    }

    private void assertRefused(String containerId, String user, String database, String sql, String error) {
        ContainerExec.Result result = exec(containerId,
                new String[]{"psql", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", database, "-c", sql}, 30);
        assertEquals(1, result.exitCode(), result.stdout());
        assertTrue(result.stderr().startsWith(error), result.stderr());
    }

    private String startPostgresContainer(String name) {
        removeContainerByName(name);

        ExposedPort pgPort = ExposedPort.tcp(PG_PORT);
        CreateContainerResponse container = dockerClient.createContainerCmd(IMAGE)
                .withName(name)
                .withExposedPorts(pgPort)
                .withHostConfig(HostConfig.newHostConfig()
                        .withPortBindings(new Ports(pgPort, Ports.Binding.empty())))
                .withEnv(
                        "POSTGRES_USER=" + MASTER_USER,
                        "POSTGRES_PASSWORD=" + MASTER_PASSWORD,
                        "POSTGRES_DB=" + DB_NAME,
                        "POSTGRES_HOST_AUTH_METHOD=md5"
                )
                .withCmd("postgres", "-c", "wal_level=logical")
                .exec();

        dockerClient.startContainerCmd(container.getId()).exec();
        return container.getId();
    }

    private void waitForPostgresReady(String containerId, String user, String dbName, int maxSeconds) {
        String[] cmd = {"psql", "-h", "127.0.0.1", "-U", user, "-d", dbName, "-c", "SELECT 1"};
        for (int i = 0; i < maxSeconds; i++) {
            try {
                ContainerExec.Result result = exec(containerId, cmd, 5);
                if (result.exitCode() == 0) {
                    return;
                }
            } catch (Exception ignored) {
                // not ready yet
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted waiting for PostgreSQL", e);
            }
        }
        throw new RuntimeException("PostgreSQL did not become ready within " + maxSeconds + "s");
    }

    private void execPsql(String containerId, String user, String db, String sql) throws Exception {
        String[] cmd = {"psql", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", db, "-c", sql};
        ContainerExec.Result result = exec(containerId, cmd, 30);
        if (result.exitCode() != 0) {
            throw new RuntimeException("psql exec failed (exit " + result.exitCode() + "): "
                    + result.stderr() + " | " + result.stdout());
        }
    }

    private String queryPsql(String containerId, String user, String db, String sql) throws Exception {
        String[] cmd = {"psql", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", db, "-tAc", sql};
        ContainerExec.Result result = exec(containerId, cmd, 30);
        if (result.exitCode() != 0) {
            throw new RuntimeException("psql query failed (exit " + result.exitCode() + "): "
                    + result.stderr() + " | " + result.stdout());
        }
        return result.stdout();
    }

    private ContainerExec.Result exec(String containerId, String[] cmd, int timeoutSeconds) {
        return ContainerExec.run(dockerClient, containerId, cmd, timeoutSeconds);
    }

    private RdsContainerManager createManager() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

        return new RdsContainerManager(
                mock(ContainerBuilder.class),
                lifecycleManager,
                mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class),
                mock(EmulatorConfig.class),
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
    }

    private void removeContainer(String containerId) {
        if (containerId == null || dockerClient == null) {
            return;
        }
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(5).exec();
        } catch (DockerException ignored) {
            // already stopped or gone
        }
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).withRemoveVolumes(true).exec();
        } catch (DockerException ignored) {
            // already removed
        }
    }

    private void removeContainerByName(String name) {
        try {
            List<Container> containers = dockerClient
                    .listContainersCmd()
                    .withShowAll(true)
                    .withNameFilter(List.of(name))
                    .exec();
            for (Container c : containers) {
                removeContainer(c.getId());
            }
        } catch (DockerException ignored) {
            // best effort
        }
    }
}
