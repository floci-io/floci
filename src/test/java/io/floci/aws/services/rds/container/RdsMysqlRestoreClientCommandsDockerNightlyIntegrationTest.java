package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbInstance;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.RdsRequests.assumeDocker;
import static io.floci.aws.testing.RdsRequests.deleteInstance;
import static io.floci.aws.testing.RdsRequests.rds;
import static io.floci.aws.testing.RdsRequests.waitForAvailableInstance;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A MySQL or MariaDB snapshot is replayed with the client's commands off, through the MySQL 8.0.36, MySQL 8.0 and
 * MariaDB 10.11 clients alike. A dump line that would run a command in the instance's container fails the restore
 * and the command never runs, while a dump that defines a routine between DELIMITER lines, and starts with
 * MariaDB's sandbox line, still restores. Skipped without Docker.
 */
@QuarkusTest
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 6, unit = TimeUnit.MINUTES)
class RdsMysqlRestoreClientCommandsDockerNightlyIntegrationTest {

    private static final String MASTER_USER = "admin";
    private static final String MASTER_PASSWORD = "Passw0rd12345";
    private static final String MARKER = "/tmp/floci-client-command-ran";

    @Inject
    RdsContainerManager containerManager;

    @Inject
    RdsService rdsService;

    @Inject
    DockerClient dockerClient;

    @BeforeEach
    void checkDocker() throws InterruptedException {
        assumeDocker();
    }

    @ParameterizedTest
    @CsvSource({"mysql,8.0.36", "mysql,8.0", "mariadb,10.11"})
    void aDumpLineThatWouldRunACommandFailsTheRestoreAndARoutineStillRestores(String engine, String version) {
        String id = engine + "-client-commands-" + Long.toString(System.nanoTime(), 36);
        try {
            createInstance(id, engine, version);
            DbInstance instance = rdsService.getDbInstance(id);
            DatabaseEngine databaseEngine = instance.getEngine();
            String container = instance.getContainerId();

            for (String line : List.of("\\! touch " + MARKER, "system touch " + MARKER)) {
                String dump = "SELECT 1;\n" + line + "\nSELECT 2;\n";
                assertThrows(RuntimeException.class, () -> containerManager.restoreMysqlSnapshot(databaseEngine,
                        container, MASTER_USER, MASTER_PASSWORD, dump), line);
                assertNotEquals(0, exec(container, List.of(), "test", "-e", MARKER).exitCode(),
                        "the dump ran a command in the container: " + line);
            }

            // mariadb-dump writes the sandbox line first; MySQL's client reads it as a comment.
            containerManager.restoreMysqlSnapshot(databaseEngine, container, MASTER_USER, MASTER_PASSWORD, """
                    /*M!999999\\- enable the sandbox mode */
                    CREATE DATABASE kept;
                    DELIMITER ;;
                    CREATE PROCEDURE kept.answer() BEGIN SELECT 42; END ;;
                    DELIMITER ;
                    """);
            ContainerExec.Result answer = exec(container, List.of("MYSQL_PWD=" + MASTER_PASSWORD),
                    RdsContainerManager.MysqlTools.of(databaseEngine).client(), "-h127.0.0.1", "--protocol=TCP",
                    "-u" + MASTER_USER, "-N", "-B", "-e", "CALL kept.answer()");
            assertEquals(0, answer.exitCode(), answer.stderr());
            assertEquals("42", answer.stdout().strip());
        } finally {
            deleteInstance(id);
        }
    }

    private ContainerExec.Result exec(String container, List<String> env, String... cmd) {
        return ContainerExec.run(dockerClient, container, cmd, env, 60);
    }

    private static void createInstance(String instanceId, String engine, String version) {
        rds("CreateDBInstance")
                .formParam("DBInstanceIdentifier", instanceId)
                .formParam("Engine", engine)
                .formParam("EngineVersion", version)
                .formParam("DBInstanceClass", "db.t3.micro")
                .formParam("AllocatedStorage", "20")
                .formParam("MasterUsername", MASTER_USER)
                .formParam("MasterUserPassword", MASTER_PASSWORD)
        .when().post("/").then().statusCode(200);
        waitForAvailableInstance(instanceId);
    }
}
