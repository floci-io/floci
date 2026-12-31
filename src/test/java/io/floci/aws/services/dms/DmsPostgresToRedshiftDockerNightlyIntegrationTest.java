package io.floci.aws.services.dms;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RdsRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.dms.DmsRedshiftTargetFixture.dms;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full load from an RDS PostgreSQL instance to a Redshift cluster through S3 CSV staging and {@code COPY}.
 * Needs Docker.
 */
@QuarkusTest
@Tag("docker")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DmsPostgresToRedshiftDockerNightlyIntegrationTest {

    private static final String PG_USER = "master";
    private static final String PG_PASSWORD = "Master123!";

    @Inject
    RedshiftService redshift;
    @Inject
    S3Service s3;
    @Inject
    IamService iam;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String pgId = "dms-pg-" + suffix;

    private boolean started;
    private int pgPort;
    private DmsRedshiftTargetFixture fixture;

    @BeforeEach
    void start() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for RDS and Redshift");
        RestAssuredJsonUtils.configureAwsContentTypes();
        if (started) {
            return;
        }
        started = true;

        pgPort = RdsRequests.createPostgresInstance(pgId, PG_USER, PG_PASSWORD, false, null);
        String pgAddress = RdsRequests.waitForAvailableInstance(pgId).endpoint().address();
        fixture = new DmsRedshiftTargetFixture(redshift, s3, iam, suffix);
        fixture.start(Map.of("EmptyAsNull", true, "TruncateColumns", true));
        fixture.createSourceEndpoint(Map.of("EngineName", "postgres", "ServerName", pgAddress, "Port", pgPort,
                "DatabaseName", "appdb", "Username", PG_USER, "Password", PG_PASSWORD));
    }

    @AfterAll
    void stop() {
        if (fixture != null) {
            fixture.stop();
        }
        DmsRedshiftTargetFixture.cleanUp("RDS instance " + pgId, () -> RdsRequests.deleteInstance(pgId));
    }

    @Test
    void fullLoadCopiesRowsToRedshiftAndRecordsPerTableStatistics() throws Exception {
        executeSource(
                "CREATE SCHEMA IF NOT EXISTS sales",
                "DROP TABLE IF EXISTS sales.orders",
                "CREATE TABLE sales.orders (id int4 PRIMARY KEY, note text, amount numeric(10,2))",
                "INSERT INTO sales.orders VALUES (1, 'first', 12.50), (2, NULL, 99.00)");

        String taskArn = fixture.createAndStartTask("dms-task-ok-" + suffix, """
                {"rules":[{"rule-type":"selection","rule-id":"1","rule-name":"orders",
                "object-locator":{"schema-name":"sales","table-name":"orders"},"rule-action":"include"}]}""",
                "DROP_AND_CREATE");
        try {
            Response described = fixture.awaitTaskFinished(taskArn);
            assertEquals("stopped", described.path("ReplicationTasks[0].Status"));
            assertEquals("Stop Reason FULL_LOAD_ONLY_FINISHED",
                    described.path("ReplicationTasks[0].StopReason"));
            assertEquals(1, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesLoaded"));
            assertEquals(0, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesErrored"));

            List<String> rows = fixture.queryTarget(
                    "SELECT id || ':' || COALESCE(note, '-') || ':' || amount FROM sales.orders ORDER BY id");
            assertEquals(List.of("1:first:12.50", "2:-:99.00"), rows);

            Response stats = dms("DescribeTableStatistics", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}")
                    .then().statusCode(200).extract().response();
            assertEquals("Table completed", stats.path("TableStatistics[0].TableState"));
            assertEquals(2L, ((Number) stats.path("TableStatistics[0].FullLoadRows")).longValue());
            assertTrue(s3.listObjects(fixture.bucket(), DmsRedshiftTargetFixture.STAGING_FOLDER + "/", null, 100)
                    .isEmpty());
        } finally {
            fixture.deleteTask(taskArn);
        }
    }

    @Test
    void failingTableReportsTableErrorWhileHealthyTableStillCompletes() throws Exception {
        executeSource(
                "DROP TABLE IF EXISTS public.good_items",
                "DROP TABLE IF EXISTS public.bad_items",
                "CREATE TABLE public.good_items (id int4 PRIMARY KEY, label text)",
                "INSERT INTO public.good_items VALUES (1, 'ok')",
                "CREATE TABLE public.bad_items (id int4 PRIMARY KEY, amount text)",
                "INSERT INTO public.bad_items VALUES (1, 'not-an-int')");

        // Pre-create an incompatible target table so DO_NOTHING fails COPY on bad_items.
        fixture.executeTarget(
                "DROP TABLE IF EXISTS public.good_items",
                "DROP TABLE IF EXISTS public.bad_items",
                "CREATE TABLE public.bad_items (id int4 PRIMARY KEY, amount int4)");

        String taskArn = fixture.createAndStartTask("dms-task-err-" + suffix, """
                {"rules":[{"rule-type":"selection","rule-id":"1","rule-name":"public",
                "object-locator":{"schema-name":"public","table-name":"%"},"rule-action":"include"}]}""",
                "DO_NOTHING");
        try {
            Response described = fixture.awaitTaskFinished(taskArn);
            assertEquals("stopped", described.path("ReplicationTasks[0].Status"));
            assertEquals(1, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesLoaded"));
            assertEquals(1, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesErrored"));
            assertTrue(fixture.queryTarget("SELECT label FROM public.good_items").contains("ok"));

            Response errorStats = dms("DescribeTableStatistics", """
                    {"ReplicationTaskArn":"%s","Filters":[{"Name":"table-state","Values":["Table error"]}]}"""
                    .formatted(taskArn)).then().statusCode(200).extract().response();
            assertEquals("bad_items", errorStats.path("TableStatistics[0].TableName"));
        } finally {
            fixture.deleteTask(taskArn);
        }
    }

    private void executeSource(String... statements) throws SQLException {
        DmsRedshiftTargetFixture.execute(this::openSource, statements);
    }

    private Connection openSource() throws SQLException {
        return JdbcConnections.open("jdbc:postgresql://127.0.0.1:" + pgPort + "/appdb", PG_USER, PG_PASSWORD);
    }
}
