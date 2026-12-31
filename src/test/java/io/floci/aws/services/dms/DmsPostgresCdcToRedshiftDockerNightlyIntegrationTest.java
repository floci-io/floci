package io.floci.aws.services.dms;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.ClassFixturePort;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RdsRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.dms.DmsRedshiftTargetFixture.dms;
import static io.floci.aws.testing.RdsRequests.rds;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Changes of an RDS PostgreSQL instance replicate to a Redshift cluster after the full load: a task of type
 * {@code full-load-and-cdc} applies the inserts, updates and deletes the source makes, resumes from its slot after a
 * stop, and releases the slot when it is deleted. Needs Docker.
 */
@QuarkusTest
@Tag("docker")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DmsPostgresCdcToRedshiftDockerNightlyIntegrationTest {

    private static final String PG_USER = "master";
    private static final String PG_PASSWORD = "Master123!";
    private static final String ORDERS_SQL = "SELECT id || ':' || COALESCE(note, '-') FROM sales.orders ORDER BY id";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    RedshiftService redshift;
    @Inject
    S3Service s3;
    @Inject
    IamService iam;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String pgId = "dms-cdc-pg-" + suffix;
    private final String parameterGroup = "dms-cdc-group-" + suffix;

    /** RestAssured's port before {@link ClassFixturePort#pin}, put back once the class is done. */
    private int previousPort;
    private int pgPort;
    private DmsRedshiftTargetFixture fixture;

    @BeforeAll
    void start() throws Exception {
        previousPort = ClassFixturePort.pin(baseUri);
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for RDS and Redshift");
        RestAssuredJsonUtils.configureAwsContentTypes();

        rds("CreateDBParameterGroup")
                .formParam("DBParameterGroupName", parameterGroup)
                .formParam("DBParameterGroupFamily", "postgres16")
                .formParam("Description", "logical replication")
                .when().post("/").then().statusCode(200);
        rds("ModifyDBParameterGroup")
                .formParam("DBParameterGroupName", parameterGroup)
                .formParam("Parameters.member.1.ParameterName", "rds.logical_replication")
                .formParam("Parameters.member.1.ParameterValue", "1")
                .formParam("Parameters.member.1.ApplyMethod", "pending-reboot")
                .when().post("/").then().statusCode(200);
        pgPort = RdsRequests.createPostgresInstance(pgId, PG_USER, PG_PASSWORD, false, parameterGroup);
        String pgAddress = RdsRequests.waitForAvailableInstance(pgId).endpoint().address();

        fixture = new DmsRedshiftTargetFixture(redshift, s3, iam, suffix);
        fixture.start(Map.of("EmptyAsNull", true, "TruncateColumns", true));
        fixture.createSourceEndpoint(Map.of("EngineName", "postgres", "ServerName", pgAddress, "Port", pgPort,
                "DatabaseName", "appdb", "Username", PG_USER, "Password", PG_PASSWORD));
    }

    @AfterAll
    void stop() {
        try {
            if (fixture != null) {
                fixture.stop();
            }
            DmsRedshiftTargetFixture.cleanUp("RDS instance " + pgId, () -> RdsRequests.deleteInstance(pgId));
            DmsRedshiftTargetFixture.cleanUp("DB parameter group " + parameterGroup, () -> rds("DeleteDBParameterGroup")
                    .formParam("DBParameterGroupName", parameterGroup).when().post("/").then().statusCode(200));
        } finally {
            ClassFixturePort.restore(previousPort);
        }
    }

    @Test
    void changesReplicateAfterTheFullLoadResumeAfterAStopAndAreReleasedWithTheTask() throws Exception {
        executeSource(
                "CREATE SCHEMA IF NOT EXISTS sales",
                "DROP TABLE IF EXISTS sales.orders",
                "CREATE TABLE sales.orders (id int4 PRIMARY KEY, note text)",
                "INSERT INTO sales.orders VALUES (1, 'first'), (2, 'second')");

        String taskArn = fixture.createAndStartTask("dms-cdc-task-" + suffix, "full-load-and-cdc", """
                {"rules":[{"rule-type":"selection","rule-id":"1","rule-name":"orders",
                "object-locator":{"schema-name":"sales","table-name":"orders"},"rule-action":"include"}]}""",
                "DROP_AND_CREATE");
        try {
            awaitTargetRows(List.of("1:first", "2:second"));
            Response running = fixture.awaitTaskStatus(taskArn, "running");
            assertEquals(1, (int) running.path("ReplicationTasks[0].ReplicationTaskStats.TablesLoaded"));

            executeSource(
                    "INSERT INTO sales.orders VALUES (3, 'third')",
                    "UPDATE sales.orders SET note = 'changed' WHERE id = 1",
                    "DELETE FROM sales.orders WHERE id = 2");
            awaitTargetRows(List.of("1:changed", "3:third"));

            // The task counts a change after the target has committed it.
            Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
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
            assertTrue(((String) stopped.path("ReplicationTasks[0].RecoveryCheckpoint")).contains("/"));

            executeSource("INSERT INTO sales.orders VALUES (4, 'while-stopped')");
            dms("StartReplicationTask", """
                    {"ReplicationTaskArn":"%s","StartReplicationTaskType":"resume-processing"}"""
                    .formatted(taskArn)).then().statusCode(200);
            awaitTargetRows(List.of("1:changed", "3:third", "4:while-stopped"));
            assertEquals(List.of("slot"),
                    querySource("SELECT 'slot' FROM pg_replication_slots WHERE plugin = 'pgoutput'"));

            fixture.stopTask(taskArn);
            fixture.awaitTaskStatus(taskArn, "stopped");
        } finally {
            fixture.deleteTask(taskArn);
        }
        Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertFalse(
                querySource("SELECT 'slot' FROM pg_replication_slots WHERE plugin = 'pgoutput'")
                        .contains("slot")));
    }

    private void awaitTargetRows(List<String> expected) {
        Awaitility.await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500))
                .ignoreExceptions().untilAsserted(() -> assertEquals(expected, fixture.queryTarget(ORDERS_SQL)));
    }

    private void executeSource(String... statements) throws SQLException {
        DmsRedshiftTargetFixture.execute(this::openSource, statements);
    }

    private List<String> querySource(String sql) throws SQLException {
        return DmsRedshiftTargetFixture.query(this::openSource, sql);
    }

    private Connection openSource() throws SQLException {
        return JdbcConnections.open("jdbc:postgresql://127.0.0.1:" + pgPort + "/appdb", PG_USER, PG_PASSWORD);
    }
}
