package io.floci.aws.services.dms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.RedshiftConnections;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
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

    private static final String REGION = "us-east-1";
    private static final String PG_USER = "master";
    private static final String PG_PASSWORD = "Master123!";
    private static final String RS_USER = "admin";
    private static final String RS_PASSWORD = "Secret123";
    private static final Duration TASK_WAIT = Duration.ofSeconds(90);

    @Inject
    RedshiftService redshift;
    @Inject
    S3Service s3;
    @Inject
    IamService iam;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String pgId = "dms-pg-" + suffix;
    private final String rsId = "dms-rs-" + suffix;
    private final String bucket = "dms-stage-" + suffix;
    private final String roleName = "dms-redshift-role-" + suffix;
    private final String instanceId = "dms-inst-" + suffix;
    private final String sourceId = "dms-src-" + suffix;
    private final String targetId = "dms-tgt-" + suffix;

    private boolean started;
    private int pgPort;
    private Cluster cluster;
    private String rsUrl;
    private String roleArn;
    private String instanceArn;
    private String sourceArn;
    private String targetArn;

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
        cluster = redshift.createCluster(rsId, "dc2.large", RS_USER, RS_PASSWORD);
        rsUrl = RedshiftConnections.jdbcUrl(cluster);
        s3.createBucket(bucket, REGION);

        String trustPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"dms.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
        roleArn = iam.createRole(roleName, "/", trustPolicy, null, 3600, Map.of(), null).getArn();
        String s3Policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"s3:ListBucket","Resource":"arn:aws:s3:::%s"},
                {"Effect":"Allow","Action":["s3:PutObject","s3:GetObject","s3:DeleteObject"],
                "Resource":"arn:aws:s3:::%s/*"}]}"""
                .formatted(bucket, bucket);
        iam.putRolePolicy(roleName, "dms-stage-access", s3Policy);

        instanceArn = dms("CreateReplicationInstance", """
                {"ReplicationInstanceIdentifier":"%s","ReplicationInstanceClass":"dms.t3.micro"}"""
                .formatted(instanceId)).then().statusCode(200)
                .extract().path("ReplicationInstance.ReplicationInstanceArn");

        sourceArn = dms("CreateEndpoint", """
                {"EndpointIdentifier":"%s","EndpointType":"source","EngineName":"postgres",
                "ServerName":"%s","Port":%d,"DatabaseName":"appdb",
                "Username":"%s","Password":"%s"}"""
                .formatted(sourceId, pgAddress, pgPort, PG_USER, PG_PASSWORD)).then().statusCode(200)
                .extract().path("Endpoint.EndpointArn");

        targetArn = dms("CreateEndpoint", """
                {"EndpointIdentifier":"%s","EndpointType":"target","EngineName":"redshift",
                "ServerName":"%s.abc123.%s.redshift.amazonaws.com","Port":5439,"DatabaseName":"dev",
                "Username":"%s","Password":"%s",
                "RedshiftSettings":{"BucketName":"%s","BucketFolder":"nightly",
                "ServiceAccessRoleArn":"%s","EmptyAsNull":true,"TruncateColumns":true}}"""
                .formatted(targetId, rsId, REGION, RS_USER, RS_PASSWORD, bucket, roleArn))
                .then().statusCode(200)
                .extract().path("Endpoint.EndpointArn");
    }

    @AfterAll
    void stop() {
        try {
            if (instanceArn != null) {
                dms("DeleteReplicationInstance", "{\"ReplicationInstanceArn\":\"" + instanceArn + "\"}");
            }
            if (sourceArn != null) {
                dms("DeleteEndpoint", "{\"EndpointArn\":\"" + sourceArn + "\"}");
            }
            if (targetArn != null) {
                dms("DeleteEndpoint", "{\"EndpointArn\":\"" + targetArn + "\"}");
            }
        } catch (RuntimeException ignored) {
            // Best-effort cleanup of DMS control-plane resources.
        }
        try {
            RdsRequests.deleteInstance(pgId);
        } catch (RuntimeException ignored) {
            // Best-effort cleanup of RDS container.
        }
        if (cluster != null) {
            try {
                redshift.deleteCluster(rsId);
            } catch (RuntimeException ignored) {
                // Best-effort cleanup of Redshift container.
            }
        }
        try {
            s3.listObjects(bucket, null, null, 1000)
                    .forEach(object -> s3.deleteObject(bucket, object.getKey()));
            s3.deleteBucket(bucket);
        } catch (RuntimeException ignored) {
            // Best-effort cleanup of staging bucket.
        }
        try {
            iam.deleteRolePolicy(roleName, "dms-stage-access");
            iam.deleteRole(roleName);
        } catch (RuntimeException ignored) {
            // Best-effort cleanup of IAM role.
        }
    }

    @Test
    void fullLoadCopiesRowsToRedshiftAndRecordsPerTableStatistics() throws Exception {
        executeSource(
                "CREATE SCHEMA IF NOT EXISTS sales",
                "DROP TABLE IF EXISTS sales.orders",
                "CREATE TABLE sales.orders (id int4 PRIMARY KEY, note text, amount numeric(10,2))",
                "INSERT INTO sales.orders VALUES (1, 'first', 12.50), (2, NULL, 99.00)");

        String taskId = "dms-task-ok-" + suffix;
        String taskArn = createAndStartTask(taskId, """
                {"rules":[{"rule-type":"selection","rule-id":"1","rule-name":"orders",
                "object-locator":{"schema-name":"sales","table-name":"orders"},"rule-action":"include"}]}""",
                "DROP_AND_CREATE");
        try {
            Response described = awaitTaskFinished(taskArn);
            assertEquals("stopped", described.path("ReplicationTasks[0].Status"));
            assertEquals("Stop Reason FULL_LOAD_ONLY_FINISHED",
                    described.path("ReplicationTasks[0].StopReason"));
            assertEquals(1, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesLoaded"));
            assertEquals(0, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesErrored"));

            List<String> rows = queryTarget(
                    "SELECT id || ':' || COALESCE(note, '-') || ':' || amount FROM sales.orders ORDER BY id");
            assertEquals(List.of("1:first:12.50", "2:-:99.00"), rows);

            Response stats = dms("DescribeTableStatistics", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}")
                    .then().statusCode(200).extract().response();
            assertEquals("Table completed", stats.path("TableStatistics[0].TableState"));
            assertEquals(2L, ((Number) stats.path("TableStatistics[0].FullLoadRows")).longValue());
            assertTrue(s3.listObjects(bucket, "nightly/", null, 100).isEmpty());
        } finally {
            dms("DeleteReplicationTask", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}");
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
        executeTarget(
                "DROP TABLE IF EXISTS public.good_items",
                "DROP TABLE IF EXISTS public.bad_items",
                "CREATE TABLE public.bad_items (id int4 PRIMARY KEY, amount int4)");

        String taskId = "dms-task-err-" + suffix;
        String taskArn = createAndStartTask(taskId, """
                {"rules":[{"rule-type":"selection","rule-id":"1","rule-name":"public",
                "object-locator":{"schema-name":"public","table-name":"%"},"rule-action":"include"}]}""",
                "DO_NOTHING");
        try {
            Response described = awaitTaskFinished(taskArn);
            assertEquals("stopped", described.path("ReplicationTasks[0].Status"));
            assertEquals(1, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesLoaded"));
            assertEquals(1, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesErrored"));
            assertTrue(queryTarget("SELECT label FROM public.good_items").contains("ok"));

            Response errorStats = dms("DescribeTableStatistics", """
                    {"ReplicationTaskArn":"%s","Filters":[{"Name":"table-state","Values":["Table error"]}]}"""
                    .formatted(taskArn)).then().statusCode(200).extract().response();
            assertEquals("bad_items", errorStats.path("TableStatistics[0].TableName"));
        } finally {
            dms("DeleteReplicationTask", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}");
        }
    }

    private String createAndStartTask(String taskId, String mappings, String prepMode) {
        String settings = "{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"" + prepMode + "\"}}";
        String taskArn = dms("CreateReplicationTask", """
                {"ReplicationTaskIdentifier":"%s","SourceEndpointArn":"%s","TargetEndpointArn":"%s",
                "ReplicationInstanceArn":"%s","MigrationType":"full-load",
                "TableMappings":%s,"ReplicationTaskSettings":%s}"""
                .formatted(taskId, sourceArn, targetArn, instanceArn,
                        quoteJson(mappings), quoteJson(settings)))
                .then().statusCode(200)
                .extract().path("ReplicationTask.ReplicationTaskArn");
        dms("StartReplicationTask", """
                {"ReplicationTaskArn":"%s","StartReplicationTaskType":"start-replication"}""".formatted(taskArn))
                .then().statusCode(200);
        return taskArn;
    }

    private Response awaitTaskFinished(String taskArn) {
        Awaitility.await().atMost(TASK_WAIT).pollInterval(Duration.ofMillis(500)).until(() -> {
            String status = dms("DescribeReplicationTasks", """
                    {"Filters":[{"Name":"replication-task-arn","Values":["%s"]}]}""".formatted(taskArn))
                    .then().statusCode(200).extract().path("ReplicationTasks[0].Status");
            return "stopped".equals(status) || "failed".equals(status);
        });
        return dms("DescribeReplicationTasks", """
                {"Filters":[{"Name":"replication-task-arn","Values":["%s"]}]}""".formatted(taskArn))
                .then().statusCode(200).extract().response();
    }

    private void executeSource(String... statements) throws SQLException {
        String url = "jdbc:postgresql://127.0.0.1:" + pgPort + "/appdb";
        try (Connection conn = JdbcConnections.open(url, PG_USER, PG_PASSWORD);
             Statement stmt = conn.createStatement()) {
            for (String sql : statements) {
                stmt.execute(sql);
            }
        }
    }

    private void executeTarget(String... statements) throws SQLException {
        try (Connection conn = RedshiftConnections.waitForConnection(rsUrl, RS_USER, RS_PASSWORD);
             Statement stmt = conn.createStatement()) {
            for (String sql : statements) {
                stmt.execute(sql);
            }
        }
    }

    private List<String> queryTarget(String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection conn = RedshiftConnections.waitForConnection(rsUrl, RS_USER, RS_PASSWORD);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return rows;
    }

    private static Response dms(String action, String body) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AmazonDMSv20160101." + action)
                .body(body)
                .when()
                .post("/");
    }

    private static String quoteJson(String text) {
        return JacksonConfig.jsonMapper().writeValueAsString(text);
    }
}
