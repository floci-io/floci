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
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.testing.TestDockerClients;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    private static final String SLOT_REFUSAL = "ERROR:  permission denied to use replication slots";
    private static final String EXECUTE_REFUSAL =
            "ERROR:  permission denied for function pg_create_logical_replication_slot";

    private DockerClient dockerClient;
    private String sourceContainerId;
    private String targetContainerId;
    private String slotSourceContainerId;
    private String slotTargetContainerId;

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
        removeContainer(slotSourceContainerId);
        removeContainer(slotTargetContainerId);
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
    void slotFunctionsInEveryDatabaseLetAMemberUseLogicalSlotsWhileItMayExecuteThemAndOutliveASnapshot()
            throws Exception {
        slotSourceContainerId = startPostgresContainer("floci-test-pg-slots-source");
        waitForPostgresReady(slotSourceContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(slotSourceContainerId, MASTER_USER, DB_NAME, RdsContainerManager.postgresIamRoleInitSql());
        String oddName = "odd\nname ";
        execPsql(slotSourceContainerId, MASTER_USER, "postgres", "CREATE DATABASE \"" + oddName + "\"");

        String[] install = {"sh", "-c", RdsContainerManager.postgresSlotFunctionsScript(), "sh", MASTER_USER};
        for (int run = 0; run < 2; run++) {
            ContainerExec.Result result = exec(slotSourceContainerId, install, 60);
            assertEquals(0, result.exitCode(), result.stderr());
        }
        for (String database : List.of("postgres", "template1", DB_NAME, oddName)) {
            assertEquals("t", queryPsql(slotSourceContainerId, MASTER_USER, database, WRAPPED).trim(), database);
        }

        execPsql(slotSourceContainerId, MASTER_USER, DB_NAME, "CREATE ROLE member LOGIN;"
                + "GRANT rds_replication TO member; CREATE ROLE outsider LOGIN;");
        assertEquals("member_slot", queryPsql(slotSourceContainerId, "member", DB_NAME,
                "SELECT slot_name FROM pg_create_logical_replication_slot('member_slot', 'test_decoding')").trim());
        execPsql(slotSourceContainerId, "member", DB_NAME, "SELECT pg_drop_replication_slot('member_slot')");
        assertRefused(slotSourceContainerId, "member",
                "SELECT pg_create_physical_replication_slot('member_physical')", SLOT_REFUSAL);
        assertRefused(slotSourceContainerId, "outsider",
                "SELECT pg_create_logical_replication_slot('outsider_slot', 'test_decoding')", SLOT_REFUSAL);

        execPsql(slotSourceContainerId, MASTER_USER, DB_NAME, "REVOKE EXECUTE ON FUNCTION "
                + "pg_create_logical_replication_slot(name, name, boolean, boolean) FROM PUBLIC");
        assertRefused(slotSourceContainerId, "member",
                "SELECT pg_create_logical_replication_slot('revoked', 'test_decoding')", EXECUTE_REFUSAL);
        assertRefused(slotSourceContainerId, "member",
                "SELECT floci_member_pg_create_logical_replication_slot('revoked', 'test_decoding')", SLOT_REFUSAL);

        execPsql(slotSourceContainerId, MASTER_USER, DB_NAME,
                "CREATE VIEW changes AS SELECT * FROM pg_logical_slot_peek_changes('none', NULL, NULL)");
        execPsql(slotSourceContainerId, MASTER_USER, "postgres", "DROP DATABASE \"" + oddName + "\"");
        RdsContainerManager manager = createManager();
        String dump = manager.createPostgresSnapshot(slotSourceContainerId, MASTER_USER);

        slotTargetContainerId = startPostgresContainer("floci-test-pg-slots-target");
        waitForPostgresReady(slotTargetContainerId, MASTER_USER, DB_NAME, 60);
        manager.restorePostgresSnapshot(slotTargetContainerId, MASTER_USER, dump);

        for (String database : List.of("postgres", "template1", DB_NAME)) {
            assertEquals("t", queryPsql(slotTargetContainerId, MASTER_USER, database, WRAPPED).trim(), database);
        }
        assertEquals("1", queryPsql(slotTargetContainerId, MASTER_USER, DB_NAME,
                "SELECT count(*) FROM pg_views WHERE viewname = 'changes'").trim());
        assertRefused(slotTargetContainerId, "member",
                "SELECT pg_create_logical_replication_slot('revoked', 'test_decoding')", EXECUTE_REFUSAL);
    }

    private void assertRefused(String containerId, String user, String sql, String error) {
        ContainerExec.Result result = exec(containerId,
                new String[]{"psql", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", DB_NAME, "-c", sql}, 30);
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
