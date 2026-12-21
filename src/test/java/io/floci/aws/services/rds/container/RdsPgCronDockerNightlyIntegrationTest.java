package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.command.BuildImageResultCallback;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.testing.TestDockerClients;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RdsPgCronDockerNightlyIntegrationTest {

    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void restrictedMasterInstallsPreloadedPgCronAndDelegatesSchemaUsage() throws Exception {
        try (DockerClient docker = TestDockerClients.local();
             BuildImageResultCallback build = new BuildImageResultCallback()) {
            String image = docker.buildImageCmd(Path.of("src/test/resources/rds/pg-cron").toFile())
                    .withTags(Set.of("floci-test-pg-cron:16")).withRemove(true).exec(build)
                    .awaitImageId(600, TimeUnit.SECONDS);
            String id = docker.createContainerCmd(image)
                    .withEnv("POSTGRES_USER=rdsadmin", "POSTGRES_PASSWORD=test-password", "POSTGRES_DB=appdb")
                    .withCmd("postgres", "-c", "shared_preload_libraries=pg_cron", "-c", "cron.database_name=appdb")
                    .exec().getId();
            try {
                byte[] init = RdsContainerManager.postgresMasterInitSql("master", "secret", "appdb")
                        .getBytes(StandardCharsets.UTF_8);
                RetryingTarCopier.copyBytes(docker, id, "/docker-entrypoint-initdb.d", "floci-rds-master.sql",
                        init, 0644, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, RetryingTarCopier.DEFAULT_BACKOFF_MS);
                docker.startContainerCmd(id).exec();
                await().atMost(Duration.ofMinutes(1)).until(() -> ContainerExec.run(docker, id,
                        new String[]{"pg_isready", "-h", "127.0.0.1", "-U", "rdsadmin", "-d", "appdb"}, 5)
                        .exitCode() == 0);
                query(docker, id, "rdsadmin", RdsContainerManager.postgresExtensionPrivilegeSql());
                ContainerExec.Result controls = ContainerExec.run(docker, id, new String[]{"sh", "-c",
                        RdsContainerManager.postgresUntrustedExtensionControlsScript(), "sh", "rdsadmin"},
                        List.of("PGPASSWORD=test-password"), 60);
                assertEquals(0, controls.exitCode(), controls.stderr());
                query(docker, id, "rdsadmin", "CREATE ROLE job_owner LOGIN; GRANT CREATE ON DATABASE appdb TO job_owner");
                ContainerExec.Result denied = psql(docker, id, "job_owner", "CREATE EXTENSION pg_cron");
                assertEquals(1, denied.exitCode());
                assertTrue(denied.stderr().contains("permission denied to create extension"), denied.stderr());

                query(docker, id, "master", "CREATE EXTENSION pg_cron");
                String privileges = "SELECT current_setting('is_superuser'),"
                        + " has_schema_privilege('job_owner','cron','USAGE')";
                assertEquals("off|f", query(docker, id, "master", privileges));
                query(docker, id, "master", "GRANT USAGE ON SCHEMA cron TO job_owner");
                assertEquals("off|t", query(docker, id, "master", privileges));
            } finally {
                docker.removeContainerCmd(id).withForce(true).withRemoveVolumes(true).exec();
            }
        }
    }

    private static String query(DockerClient docker, String id, String user, String sql) {
        ContainerExec.Result result = psql(docker, id, user, sql);
        assertEquals(0, result.exitCode(), result.stderr());
        return result.stdout().trim();
    }

    private static ContainerExec.Result psql(DockerClient docker, String id, String user, String sql) {
        return ContainerExec.run(docker, id,
                new String[]{"psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", "appdb", "-c", sql}, 30);
    }
}
