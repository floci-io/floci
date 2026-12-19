package io.floci.aws.services.dms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.redshift.RedshiftConnections;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.jboss.logging.Logger;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full load from an RDS MySQL instance to a Redshift cluster through S3 CSV staging and {@code COPY}, signing in to
 * MySQL over TLS. Needs Docker.
 */
@QuarkusTest
@Tag("docker")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DmsMySqlToRedshiftDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(DmsMySqlToRedshiftDockerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String MY_USER = "myadmin";
    private static final String MY_PASSWORD = "MySecret123!";
    private static final String RS_USER = "admin";
    private static final String RS_PASSWORD = "Secret123";
    private static final Duration TASK_WAIT = Duration.ofSeconds(90);

    @Inject
    RdsService rds;
    @Inject
    RedshiftService redshift;
    @Inject
    S3Service s3;
    @Inject
    IamService iam;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String myId = "dms-my-" + suffix;
    private final String rsId = "dms-rs-" + suffix;
    private final String bucket = "dms-stage-" + suffix;
    private final String roleName = "dms-redshift-role-" + suffix;
    private final String instanceId = "dms-inst-" + suffix;
    private final String sourceId = "dms-src-" + suffix;
    private final String targetId = "dms-tgt-" + suffix;

    private boolean started;
    private DbInstance source;
    private Cluster cluster;
    private String rsUrl;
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

        source = RequestScopes.callAs(ACCOUNT, REGION, () -> {
            rds.createDbInstance(myId, "mysql", "8.0", MY_USER, MY_PASSWORD, "shop", "db.t3.micro", 20, false,
                    null, null, null);
            return rds.ensureInstanceBackend(myId, REGION);
        });
        awaitSourceReady();
        cluster = redshift.createCluster(rsId, "dc2.large", RS_USER, RS_PASSWORD);
        rsUrl = RedshiftConnections.jdbcUrl(cluster);
        s3.createBucket(bucket, REGION);

        String trustPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"dms.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
        String roleArn = iam.createRole(roleName, "/", trustPolicy, null, 3600, Map.of(), null).getArn();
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
                {"EndpointIdentifier":"%s","EndpointType":"source","EngineName":"mysql",
                "ServerName":"%s","Port":%d,"Username":"%s","Password":"%s"}"""
                .formatted(sourceId, source.getEndpoint().address(), source.getEndpoint().port(), MY_USER,
                        MY_PASSWORD)).then().statusCode(200)
                .extract().path("Endpoint.EndpointArn");

        targetArn = dms("CreateEndpoint", """
                {"EndpointIdentifier":"%s","EndpointType":"target","EngineName":"redshift",
                "ServerName":"%s.abc123.%s.redshift.amazonaws.com","Port":5439,"DatabaseName":"dev",
                "Username":"%s","Password":"%s",
                "RedshiftSettings":{"BucketName":"%s","BucketFolder":"nightly","ServiceAccessRoleArn":"%s"}}"""
                .formatted(targetId, rsId, REGION, RS_USER, RS_PASSWORD, bucket, roleArn))
                .then().statusCode(200)
                .extract().path("Endpoint.EndpointArn");
    }

    @AfterAll
    void stop() {
        if (instanceArn != null) {
            cleanUp("replication instance " + instanceArn, () -> dms("DeleteReplicationInstance",
                    "{\"ReplicationInstanceArn\":\"" + instanceArn + "\"}"));
        }
        if (sourceArn != null) {
            cleanUp("endpoint " + sourceArn, () -> dms("DeleteEndpoint", "{\"EndpointArn\":\"" + sourceArn + "\"}"));
        }
        if (targetArn != null) {
            cleanUp("endpoint " + targetArn, () -> dms("DeleteEndpoint", "{\"EndpointArn\":\"" + targetArn + "\"}"));
        }
        cleanUp("RDS instance " + myId,
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> rds.deleteDbInstance(myId, REGION, true)));
        if (cluster != null) {
            cleanUp("Redshift cluster " + rsId, () -> redshift.deleteCluster(rsId));
        }
        cleanUp("staging bucket " + bucket, () -> {
            s3.listObjects(bucket, null, null, 1000)
                    .forEach(object -> s3.deleteObject(bucket, object.getKey()));
            s3.deleteBucket(bucket);
        });
        cleanUp("IAM role " + roleName, () -> {
            iam.deleteRolePolicy(roleName, "dms-stage-access");
            iam.deleteRole(roleName);
        });
    }

    /**
     * Runs one cleanup step, so a failing step neither hides the others nor fails the class. A failure is logged: the
     * resource names are random per run, so a leftover cannot collide with a later run, but it should be visible.
     */
    private static void cleanUp(String resource, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Nightly cleanup could not delete {0}", resource);
        }
    }

    @Test
    void fullLoadCopiesMySqlRowsWithTheirTypesToRedshift() throws Exception {
        executeSource(
                "SET SESSION sql_mode = ''",
                "SET SESSION time_zone = '+07:00'",
                "DROP TABLE IF EXISTS shop.orders",
                "CREATE TABLE shop.orders (id BIGINT UNSIGNED PRIMARY KEY, name VARCHAR(20), token BINARY(2), "
                        + "paid BIT(1), size ENUM('small','medium'), created TIMESTAMP NULL, shipped DATE NOT NULL, "
                        + "price DECIMAL(10,2), qty SMALLINT UNSIGNED, hidden INT INVISIBLE)",
                "INSERT INTO shop.orders (id, name, token, paid, size, created, shipped, price, qty, hidden) VALUES "
                        + "(18446744073709551615, 'big, \"quoted\"', 0x00ff, b'1', 'medium', "
                        + "'2024-01-01 07:00:00', '2024-02-03', 12.50, 65535, 7), "
                        + "(2, '', NULL, b'0', NULL, NULL, '0000-00-00', NULL, 0, 8)");

        String taskArn = createAndStartTask("dms-task-my-" + suffix, """
                {"rules":[{"rule-type":"selection","rule-id":"1","rule-name":"orders",
                "object-locator":{"schema-name":"shop","table-name":"orders"},"rule-action":"include"}]}""");
        try {
            Response described = awaitTaskFinished(taskArn);
            assertEquals("stopped", described.path("ReplicationTasks[0].Status"),
                    () -> String.valueOf(described.path("ReplicationTasks[0].LastFailureMessage")));
            assertEquals("Stop Reason FULL_LOAD_ONLY_FINISHED", described.path("ReplicationTasks[0].StopReason"));
            assertEquals(1, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesLoaded"));

            assertEquals(List.of(
                            "2||-|false|-|-|-|-|0",
                            "18446744073709551615|big, \"quoted\"|00ff|true|medium|2024-01-01 00:00:00|2024-02-03"
                                    + "|12.50|65535"),
                    queryTarget("SELECT id::text || '|' || COALESCE(name, '<null>') || '|' "
                            + "|| COALESCE(token, '-') || '|' || paid || '|' || COALESCE(size, '-') || '|' "
                            + "|| COALESCE(created::text, '-') || '|' "
                            + "|| COALESCE(shipped::text, '-') || '|' || COALESCE(price::text, '-') || '|' || qty "
                            + "FROM shop.orders ORDER BY id"));
            assertEquals(List.of("id", "name", "token", "paid", "size", "created", "shipped", "price", "qty"),
                    queryTarget("SELECT column_name FROM information_schema.columns WHERE table_schema = 'shop' "
                            + "AND table_name = 'orders' ORDER BY ordinal_position"));

            Response stats = dms("DescribeTableStatistics", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}")
                    .then().statusCode(200).extract().response();
            assertEquals("Table completed", stats.path("TableStatistics[0].TableState"));
            assertEquals(2L, ((Number) stats.path("TableStatistics[0].FullLoadRows")).longValue());
            assertTrue(s3.listObjects(bucket, "nightly/", null, 100).isEmpty());
        } finally {
            dms("DeleteReplicationTask", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}");
        }
    }

    private String createAndStartTask(String taskId, String mappings) {
        String settings = "{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"DROP_AND_CREATE\"}}";
        String taskArn = dms("CreateReplicationTask", """
                {"ReplicationTaskIdentifier":"%s","SourceEndpointArn":"%s","TargetEndpointArn":"%s",
                "ReplicationInstanceArn":"%s","MigrationType":"full-load",
                "TableMappings":%s,"ReplicationTaskSettings":%s}"""
                .formatted(taskId, sourceArn, targetArn, instanceArn, quoteJson(mappings), quoteJson(settings)))
                .then().statusCode(200)
                .extract().path("ReplicationTask.ReplicationTaskArn");
        dms("StartReplicationTask", """
                {"ReplicationTaskArn":"%s","StartReplicationTaskType":"start-replication"}""".formatted(taskArn))
                .then().statusCode(200);
        return taskArn;
    }

    private Response awaitTaskFinished(String taskArn) {
        Awaitility.await().atMost(TASK_WAIT).pollInterval(Duration.ofMillis(500)).until(() -> {
            String status = describeTask(taskArn).path("ReplicationTasks[0].Status");
            return "stopped".equals(status) || "failed".equals(status);
        });
        return describeTask(taskArn);
    }

    private static Response describeTask(String taskArn) {
        return dms("DescribeReplicationTasks", """
                {"Filters":[{"Name":"replication-task-arn","Values":["%s"]}]}""".formatted(taskArn))
                .then().statusCode(200).extract().response();
    }

    /**
     * Floci reports an instance before its image has initialized the data directory, so a refused connection is
     * tried again until the server answers.
     */
    private void awaitSourceReady() {
        Awaitility.await().atMost(Duration.ofSeconds(120)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofSeconds(1))
                .ignoreExceptionsInstanceOf(SQLException.class)
                .until(() -> {
                    try (Connection connection = openSource();
                         Statement statement = connection.createStatement()) {
                        return statement.execute("SELECT 1");
                    }
                });
    }

    private Connection openSource() throws SQLException {
        return RdsBackendConnector.open(DatabaseEngine.MYSQL,
                new EndpointInfo(source.getContainerHost(), source.getContainerPort()), "shop", MY_USER, MY_PASSWORD);
    }

    private void executeSource(String... statements) throws SQLException {
        try (Connection conn = openSource();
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
        return RestAssuredJsonUtils.awsAction("AmazonDMSv20160101", action, body);
    }

    private static String quoteJson(String text) {
        return JacksonConfig.jsonMapper().writeValueAsString(text);
    }
}
