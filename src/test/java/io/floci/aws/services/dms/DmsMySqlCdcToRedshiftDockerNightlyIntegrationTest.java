package io.floci.aws.services.dms;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RdsRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.dms.DmsRedshiftTargetFixture.REGION;
import static io.floci.aws.services.dms.DmsRedshiftTargetFixture.dms;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Changes of an RDS MySQL instance replicate to a Redshift cluster after the full load: a task of type
 * {@code full-load-and-cdc} applies inserts, updates and deletes from the row-based binary log, and resumes from its
 * checkpoint after a stop. Needs Docker.
 */
@QuarkusTest
@Tag("docker")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DmsMySqlCdcToRedshiftDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String MY_USER = "myadmin";
    private static final String MY_PASSWORD = "MySecret123!";
    private static final String ORDERS_SQL = "SELECT id::text || ':' || COALESCE(note, '-') || ':' || COALESCE(size, '-')"
            + " FROM shop.orders ORDER BY id";

    @Inject
    RdsService rds;
    @Inject
    RedshiftService redshift;
    @Inject
    S3Service s3;
    @Inject
    IamService iam;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String myId = "dms-cdc-my-" + suffix;

    private boolean started;
    private DbInstance source;
    private DmsRedshiftTargetFixture fixture;

    @BeforeEach
    void start() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for RDS and Redshift");
        RestAssuredJsonUtils.configureAwsContentTypes();
        if (started) {
            return;
        }
        started = true;

        source = RequestScopes.callAs(ACCOUNT, REGION, () -> {
            rds.createDbInstance(myId, "mysql", "8.0", MY_USER, MY_PASSWORD, "shop", "db.t3.micro", 20, false,
                    null, null, null);
            return rds.ensureInstanceBackend(myId, REGION);
        });
        RdsRequests.awaitServerReady(source, DatabaseEngine.MYSQL, "shop", MY_USER, MY_PASSWORD);

        fixture = new DmsRedshiftTargetFixture(redshift, s3, iam, suffix);
        fixture.start(Map.of("EmptyAsNull", true, "TruncateColumns", true));
        fixture.createSourceEndpoint(Map.of("EngineName", "mysql", "ServerName", source.getEndpoint().address(),
                "Port", source.getEndpoint().port(), "Username", MY_USER, "Password", MY_PASSWORD));
    }

    @AfterAll
    void stop() {
        if (fixture != null) {
            fixture.stop();
        }
        DmsRedshiftTargetFixture.cleanUp("RDS instance " + myId,
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> rds.deleteDbInstance(myId, REGION, true)));
    }

    @Test
    void changesReplicateAfterTheFullLoadAndResumeAfterAStop() throws Exception {
        executeSource(
                "DROP TABLE IF EXISTS shop.orders",
                "CREATE TABLE shop.orders (id BIGINT UNSIGNED PRIMARY KEY, note VARCHAR(50), "
                        + "size ENUM('small','medium'), hidden INT INVISIBLE)",
                "INSERT INTO shop.orders (id, note, size, hidden) VALUES "
                        + "(1, 'first', 'small', 7), (2, 'second', 'medium', 8)");

        String taskArn = fixture.createAndStartTask("dms-my-cdc-task-" + suffix, "full-load-and-cdc", """
                {"rules":[{"rule-type":"selection","rule-id":"1","rule-name":"orders",
                "object-locator":{"schema-name":"shop","table-name":"orders"},"rule-action":"include"}]}""",
                "DROP_AND_CREATE");
        try {
            awaitTargetRows(List.of("1:first:small", "2:second:medium"));
            Response running = fixture.awaitTaskStatus(taskArn, "running");
            assertEquals(1, (int) running.path("ReplicationTasks[0].ReplicationTaskStats.TablesLoaded"));

            executeSource(
                    "INSERT INTO shop.orders (id, note, size, hidden) VALUES (3, 'third', 'small', 9)",
                    "UPDATE shop.orders SET note = 'changed', size = 'medium' WHERE id = 1",
                    "DELETE FROM shop.orders WHERE id = 2");
            awaitTargetRows(List.of("1:changed:medium", "3:third:small"));

            Awaitility.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(200))
                    .untilAsserted(() -> {
                        Response stats = dms("DescribeTableStatistics", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}")
                                .then().statusCode(200).extract().response();
                        assertEquals("Table completed", stats.path("TableStatistics[0].TableState"));
                        assertEquals(1L, ((Number) stats.path("TableStatistics[0].AppliedInserts")).longValue());
                        assertEquals(1L, ((Number) stats.path("TableStatistics[0].AppliedUpdates")).longValue());
                        assertEquals(1L, ((Number) stats.path("TableStatistics[0].AppliedDeletes")).longValue());
                        assertEquals(2L, ((Number) stats.path("TableStatistics[0].FullLoadRows")).longValue());
                    });

            fixture.stopTask(taskArn);
            Response stopped = fixture.awaitTaskStatus(taskArn, "stopped");
            assertEquals("Stop Reason NORMAL", stopped.path("ReplicationTasks[0].StopReason"));
            assertTrue(((String) stopped.path("ReplicationTasks[0].RecoveryCheckpoint")).contains(":"));

            executeSource("INSERT INTO shop.orders (id, note, size, hidden) VALUES (4, 'while-stopped', 'medium', 1)");
            dms("StartReplicationTask", """
                    {"ReplicationTaskArn":"%s","StartReplicationTaskType":"resume-processing"}"""
                    .formatted(taskArn)).then().statusCode(200);
            awaitTargetRows(List.of("1:changed:medium", "3:third:small", "4:while-stopped:medium"));

            fixture.stopTask(taskArn);
            fixture.awaitTaskStatus(taskArn, "stopped");
        } finally {
            fixture.deleteTask(taskArn);
        }
    }

    private void awaitTargetRows(List<String> expected) {
        Awaitility.await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500))
                .ignoreExceptions().untilAsserted(() -> assertEquals(expected, fixture.queryTarget(ORDERS_SQL)));
    }

    private void executeSource(String... statements) throws SQLException {
        DmsRedshiftTargetFixture.execute(this::openSource, statements);
    }

    private Connection openSource() throws SQLException {
        return RdsBackendConnector.open(DatabaseEngine.MYSQL,
                new EndpointInfo(source.getContainerHost(), source.getContainerPort()), "shop", MY_USER, MY_PASSWORD);
    }
}
