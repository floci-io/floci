package io.floci.aws.services.redshiftserverless;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshiftserverless.model.ScheduledAction;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TcpListenerProbe;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs a real workgroup: the PostgreSQL container, the auth proxy on the advertised endpoint, the
 * Redshift Data API addressed by {@code WorkgroupName}, and {@code GetCredentials}. Needs Docker.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftServerlessRuntimeDockerNightlyIntegrationTest {

    private static final String NAMESPACE = "rt-it-ns";
    private static final String WORKGROUP = "rt-it-wg";
    private static final String ADMIN_PASSWORD = "Secret123";

    private static final String REGION = "us-east-1";

    @Inject
    RedshiftServerlessService service;

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private int endpointPort;
    private String workgroupArn;
    private boolean created;

    /**
     * Runs before each test but creates the workgroup once: Quarkus points RestAssured at the test
     * server in its own per-test callback, so a {@code @BeforeAll} would still see the default port.
     */
    @BeforeEach
    void ensureWorkgroup() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for Redshift Serverless runtime tests");
        RestAssuredJsonUtils.configureAwsContentTypes();
        if (created) {
            return;
        }
        RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateNamespace", """
                {"namespaceName":"%s","adminUsername":"admin","adminUserPassword":"%s","dbName":"dev"}
                """.formatted(NAMESPACE, ADMIN_PASSWORD)).then().statusCode(200);
        created = true;
        ExtractableResponse<Response> workgroup = RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateWorkgroup", """
                {"workgroupName":"%s","namespaceName":"%s"}
                """.formatted(WORKGROUP, NAMESPACE)).then().statusCode(200).extract();
        endpointPort = workgroup.path("workgroup.endpoint.port");
        workgroupArn = workgroup.path("workgroup.workgroupArn");
    }

    /** Through the service: Quarkus has already pointed RestAssured away from the test server by now. */
    @AfterAll
    void deleteWorkgroup() {
        if (created) {
            service.deleteWorkgroup(WORKGROUP, REGION);
            service.deleteNamespace(NAMESPACE, REGION);
        }
    }

    private String jdbcUrl() {
        // 127.0.0.1 rather than the advertised address: CI sets floci.emulator.hostname to a name
        // that does not resolve from the test JVM.
        return "jdbc:postgresql://127.0.0.1:" + endpointPort + "/dev";
    }

    private Connection connect(String user, String password) throws SQLException {
        return Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(500))
                .ignoreExceptions()
                .until(() -> JdbcConnections.open(jdbcUrl(), user, password), Objects::nonNull);
    }

    private String executeAndWait(String sql) {
        return executeAndWait(sql, WORKGROUP);
    }

    private String executeAndWait(String sql, String workgroup) {
        String id = RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                {"Sql": "%s", "WorkgroupName": "%s", "Database": "dev"}
                """.formatted(sql, workgroup)).then().statusCode(200)
                .extract().path("Id");
        awaitStatementFinished(id);
        return id;
    }

    @Test
    void theAdvertisedEndpointAcceptsTheNamespaceAdminAndRefusesAWrongPassword() throws SQLException {
        try (Connection connection = connect("admin", ADMIN_PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("select 1")) {
            assertTrue(result.next());
            assertEquals(1, result.getInt(1));
        }

        assertThrows(SQLException.class, () -> JdbcConnections.open(jdbcUrl(), "admin", "wrong-password"));
    }

    @Test
    void theDataApiRunsStatementsAgainstTheWorkgroupByNameAndByArn() throws SQLException {
        String createId = executeAndWait("CREATE TABLE sl_people (id int, name varchar(20))");
        executeAndWait("INSERT INTO sl_people VALUES (1, 'a'), (2, 'b')");
        String selectId = executeAndWait("SELECT id, name FROM sl_people ORDER BY id");

        ExtractableResponse<Response> described = RestAssuredJsonUtils.awsAction("RedshiftData", "DescribeStatement",
                "{\"Id\":\"" + selectId + "\"}").then().statusCode(200).extract();
        assertEquals(WORKGROUP, described.path("WorkgroupName"));
        assertNull(described.path("ClusterIdentifier"));
        assertNotNull(createId);

        ExtractableResponse<Response> result = RestAssuredJsonUtils.awsAction("RedshiftData", "GetStatementResult",
                "{\"Id\":\"" + selectId + "\"}").then().statusCode(200).extract();
        assertEquals(2, ((Number) result.path("TotalNumRows")).intValue());
        assertEquals("a", result.path("Records[0][1].stringValue"));

        // The same table is visible through the endpoint, and the workgroup ARN addresses the workgroup too.
        try (Connection connection = connect("admin", ADMIN_PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("select count(*) from sl_people")) {
            assertTrue(rows.next());
            assertEquals(2, rows.getInt(1));
        }
        RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                {"Sql": "select 1", "WorkgroupName": "%s", "Database": "dev"}
                """.formatted(workgroupArn)).then().statusCode(200);
    }

    @Test
    void copyAndUnloadUseTheRolesOfTheNamespace() throws SQLException {
        String name = "rt-it-roles";
        String bucket = "rt-it-roles-bucket";
        iam.createRole("rt-it-load", "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                 "Principal":{"Service":"redshift-serverless.amazonaws.com"}}]}
                """, null, 0, null);
        cleanup.register(() -> iam.deleteRole("rt-it-load"));
        String role = "arn:aws:iam::000000000000:role/rt-it-load";
        s3.createBucket(bucket, REGION);
        cleanup.register(() -> {
            s3.listObjects(bucket, null, null, 100).forEach(object -> s3.deleteObject(bucket, object.getKey()));
            s3.deleteBucket(bucket);
        });
        s3.putObject(bucket, "in/rows.csv", "1,a\n2,b\n".getBytes(StandardCharsets.UTF_8), "text/csv", Map.of());
        String copyAsDefault = "COPY loaded FROM 's3://" + bucket + "/in/' IAM_ROLE default FORMAT CSV";
        RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateNamespace", """
                {"namespaceName":"%1$s","adminUsername":"admin","adminUserPassword":"%2$s","iamRoles":["%3$s"],
                 "defaultIamRoleArn":"%3$s"}
                """.formatted(name, ADMIN_PASSWORD, role)).then().statusCode(200);
        cleanup.register(() -> service.deleteNamespace(name, REGION));
        int port = RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateWorkgroup", """
                {"workgroupName":"%1$s","namespaceName":"%1$s"}
                """.formatted(name)).then().statusCode(200).extract().path("workgroup.endpoint.port");
        cleanup.register(() -> service.deleteWorkgroup(name, REGION));
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/dev";
        executeAndWait("CREATE TABLE loaded (id int, name varchar(10))", name);
        executeAndWait("COPY loaded FROM 's3://" + bucket + "/in/' IAM_ROLE '" + role + "' FORMAT CSV", name);
        try (Connection connection = JdbcConnections.open(url, "admin", ADMIN_PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute(copyAsDefault);
            try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM loaded")) {
                assertTrue(rows.next());
                assertEquals(4, rows.getInt(1));
            }
            statement.execute("UNLOAD ('SELECT * FROM loaded') TO 's3://" + bucket
                    + "/out/' IAM_ROLE default FORMAT CSV");
            assertFalse(s3.listObjects(bucket, "out/", null, 100).isEmpty());
        }

        RestAssuredJsonUtils.awsAction("RedshiftServerless", "UpdateNamespace", """
                {"namespaceName":"%s","iamRoles":[],"defaultIamRoleArn":""}
                """.formatted(name)).then().statusCode(200);
        try (Connection connection = JdbcConnections.open(url, "admin", ADMIN_PASSWORD);
             Statement statement = connection.createStatement()) {
            SQLException refused = assertThrows(SQLException.class, () -> statement.execute(copyAsDefault));
            assertEquals("42501", refused.getSQLState());
            assertTrue(refused.getMessage().contains("No default IAM role"), refused.getMessage());
        }
    }

    @Inject
    RedshiftServerlessScheduledActionService scheduledActions;

    @Test
    void aScheduledSnapshotCapturesRowsAndRestoresThem() {
        executeAndWait("CREATE TABLE sl_scheduled (id int)");
        executeAndWait("INSERT INTO sl_scheduled VALUES (1), (2), (3)");
        ScheduledAction request = new ScheduledAction();
        request.setScheduledActionName("rt-it-sched");
        request.setNamespaceName(NAMESPACE);
        request.setRoleArn("arn:aws:iam::000000000000:role/r");
        request.setScheduleCron("0 * * * ? *");
        request.setTargetNamespaceName(NAMESPACE);
        request.setSnapshotNamePrefix("rt-sched");
        scheduledActions.createScheduledAction(request, REGION);
        Instant tick = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(3)).plus(Duration.ofMinutes(15));
        String snapshot = RedshiftServerlessScheduledActionService.snapshotName("rt-sched",
                tick.truncatedTo(ChronoUnit.HOURS));
        try {
            scheduledActions.runScheduledActions(tick);
            executeAndWait("DROP TABLE sl_scheduled");

            RestAssuredJsonUtils.awsAction("RedshiftServerless", "RestoreFromSnapshot", """
                    {"namespaceName":"%s","workgroupName":"%s","snapshotName":"%s"}
                    """.formatted(NAMESPACE, WORKGROUP, snapshot)).then().statusCode(200);
            String id = executeAndWait("SELECT count(*) FROM sl_scheduled", WORKGROUP);
            ExtractableResponse<Response> result = RestAssuredJsonUtils.awsAction("RedshiftData", "GetStatementResult",
                    "{\"Id\":\"" + id + "\"}").then().statusCode(200).extract();
            assertEquals(3, ((Number) result.path("Records[0][0].longValue")).intValue());
        } finally {
            scheduledActions.deleteScheduledAction("rt-it-sched", REGION);
            service.deleteSnapshot(snapshot, REGION);
            executeAndWait("DROP TABLE IF EXISTS sl_scheduled");
        }
    }

    @Test
    void theDataApiReportsMissingDatabasesAsFailedStatementsAndRejectsBothIdentifiers() {
        String id = RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                {"Sql": "select 1", "WorkgroupName": "%s", "Database": "sl_missing"}
                """.formatted(WORKGROUP)).then().statusCode(200).extract().path("Id");
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250)).until(() -> {
            ExtractableResponse<Response> described = RestAssuredJsonUtils.awsAction("RedshiftData", "DescribeStatement",
                    "{\"Id\":\"" + id + "\"}").then().statusCode(200).extract();
            if ("FAILED".equals(described.path("Status"))) {
                String error = described.path("Error");
                assertNotNull(error);
                assertTrue(error.contains("sl_missing") && error.contains("does not exist"), error);
                return true;
            }
            assertFalse("FINISHED".equals(described.path("Status")));
            return false;
        });
        RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                {"Sql": "select 1", "WorkgroupName": "%s", "ClusterIdentifier": "wh", "Database": "dev"}
                """.formatted(WORKGROUP)).then().statusCode(400);
    }

    @Test
    void theDataApiReachesUserCreatedDatabasesInDirectAndRetainedSessions() throws SQLException {
        for (String database : List.of("sl_secondary", " ")) {
            try (Connection admin = connect("admin", ADMIN_PASSWORD);
                 Statement statement = admin.createStatement()) {
                statement.execute("CREATE DATABASE \"" + database + "\"");
                try {
                    String id = RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                            {"Sql":"SELECT current_database()", "WorkgroupName":"%s","Database":"%s","WaitTimeSeconds":30}
                            """.formatted(WORKGROUP, database)).then().statusCode(200).extract().path("Id");
                    assertStatementDatabase(id, database);

                    ExtractableResponse<Response> retained = RestAssuredJsonUtils.awsAction("RedshiftData",
                            "ExecuteStatement", """
                            {"Sql":"SELECT current_database()", "WorkgroupName":"%s","Database":"%s",
                             "WaitTimeSeconds":30,"SessionKeepAliveSeconds":60}
                            """.formatted(WORKGROUP, database)).then().statusCode(200).extract();
                    String session = retained.path("SessionId");
                    assertNotNull(session);
                    assertStatementDatabase(retained.path("Id"), database);
                    String reused = RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                            {"Sql":"SELECT current_database()", "SessionId":"%s","WaitTimeSeconds":30}
                            """.formatted(session)).then().statusCode(200).extract().path("Id");
                    assertStatementDatabase(reused, database);
                } finally {
                    statement.execute("DROP DATABASE \"" + database + "\" WITH (FORCE)");
                }
            }
        }
    }

    private void awaitStatementFinished(String id) {
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(250)).until(() -> {
                    ExtractableResponse<Response> described = RestAssuredJsonUtils.awsAction("RedshiftData",
                            "DescribeStatement", "{\"Id\":\"" + id + "\"}").then().statusCode(200).extract();
                    String status = described.path("Status");
                    assertFalse("FAILED".equals(status) || "ABORTED".equals(status),
                            () -> "statement " + id + " ended " + status + ": " + described.path("Error"));
                    return "FINISHED".equals(status);
                });
    }

    private void assertStatementDatabase(String id, String database) {
        awaitStatementFinished(id);
        String actual = RestAssuredJsonUtils.awsAction("RedshiftData", "GetStatementResult",
                "{\"Id\":\"" + id + "\"}").then().statusCode(200).extract().path("Records[0][0].stringValue");
        assertEquals(database, actual);
    }

    @Test
    void getCredentialsMintsAPasswordTheEndpointAccepts() throws SQLException {
        ExtractableResponse<Response> credentials = RestAssuredJsonUtils.awsAction("RedshiftServerless", "GetCredentials",
                "{\"workgroupName\":\"" + WORKGROUP + "\",\"dbName\":\"dev\"}").then().statusCode(200).extract();
        String dbUser = credentials.path("dbUser");
        String dbPassword = credentials.path("dbPassword");
        assertNotNull(dbUser);
        assertNotNull(dbPassword);

        try (Connection connection = connect(dbUser, dbPassword);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT current_user")) {
            assertTrue(connection.isValid(5));
            assertTrue(rs.next());
            assertEquals(dbUser, rs.getString(1));
        }
        assertThrows(SQLException.class, () -> JdbcConnections.open(jdbcUrl(), dbUser, "stale-password"));
    }

    @Test
    void dataApiWithoutSecretArnRunsAsIamIdentityAcrossRetainedSession() {
        ExtractableResponse<Response> first = RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                {"Sql": "SELECT current_user", "WorkgroupName": "%s", "Database": "dev", "SessionKeepAliveSeconds": 60}
                """.formatted(WORKGROUP)).then().statusCode(200).extract();
        String firstId = first.path("Id");
        String sessionId = first.path("SessionId");
        assertNotNull(sessionId);

        Awaitility.await().atMost(Duration.ofSeconds(30)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(250)).until(() -> "FINISHED".equals(
                        RestAssuredJsonUtils.awsAction("RedshiftData", "DescribeStatement",
                                "{\"Id\":\"" + firstId + "\"}").then().statusCode(200).extract().path("Status")));

        String user1 = RestAssuredJsonUtils.awsAction("RedshiftData", "GetStatementResult",
                "{\"Id\":\"" + firstId + "\"}").then().statusCode(200).extract().path("Records[0][0].stringValue");
        assertEquals("IAMR:floci", user1);

        String secondId = RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                {"Sql": "SELECT current_user", "SessionId": "%s"}
                """.formatted(sessionId)).then().statusCode(200).extract().path("Id");
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(250)).until(() -> "FINISHED".equals(
                        RestAssuredJsonUtils.awsAction("RedshiftData", "DescribeStatement",
                                "{\"Id\":\"" + secondId + "\"}").then().statusCode(200).extract().path("Status")));

        String user2 = RestAssuredJsonUtils.awsAction("RedshiftData", "GetStatementResult",
                "{\"Id\":\"" + secondId + "\"}").then().statusCode(200).extract().path("Records[0][0].stringValue");
        assertEquals("IAMR:floci", user2);
    }

    @Test
    void anAdminPasswordChangeAppliesToNewConnections() throws SQLException {
        RestAssuredJsonUtils.awsAction("RedshiftServerless", "UpdateNamespace",
                "{\"namespaceName\":\"" + NAMESPACE + "\",\"adminUserPassword\":\"Rotated123\"}")
                .then().statusCode(200);
        try {
            assertThrows(SQLException.class, () -> JdbcConnections.open(jdbcUrl(), "admin", ADMIN_PASSWORD));
            try (Connection connection = connect("admin", "Rotated123")) {
                assertTrue(connection.isValid(5));
            }
        } finally {
            RestAssuredJsonUtils.awsAction("RedshiftServerless", "UpdateNamespace",
                    "{\"namespaceName\":\"" + NAMESPACE + "\",\"adminUserPassword\":\"" + ADMIN_PASSWORD + "\"}");
        }
    }

    @Test
    void deletingTheWorkgroupClosesItsEndpoint() {
        String namespace = "rt-it-del-ns";
        String workgroup = "rt-it-del-wg";
        RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateNamespace", """
                {"namespaceName":"%s","adminUsername":"admin","adminUserPassword":"%s"}
                """.formatted(namespace, ADMIN_PASSWORD)).then().statusCode(200);
        int port = RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateWorkgroup", """
                {"workgroupName":"%s","namespaceName":"%s"}
                """.formatted(workgroup, namespace)).then().statusCode(200).extract().path("workgroup.endpoint.port");
        InetSocketAddress endpoint;
        try {
            endpoint = new InetSocketAddress("127.0.0.1", port);
            assertTrue(TcpListenerProbe.accepts(endpoint), "the endpoint must be live once the workgroup is created");
        } finally {
            RestAssuredJsonUtils.awsAction("RedshiftServerless", "DeleteWorkgroup",
                    "{\"workgroupName\":\"" + workgroup + "\"}").then().statusCode(200);
            RestAssuredJsonUtils.awsAction("RedshiftServerless", "DeleteNamespace",
                    "{\"namespaceName\":\"" + namespace + "\"}").then().statusCode(200);
        }
        assertFalse(TcpListenerProbe.accepts(endpoint), "the endpoint must be closed once the workgroup is deleted");
    }

    @Test
    void secretLoginSurvivesAdminUsernameRenameAndLateManagementEnablement() {
        String namespace = "rt-it-secret-ns";
        String workgroup = "rt-it-secret-wg";
        RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateNamespace", """
                {"namespaceName":"%s","adminUsername":"initial_admin","adminUserPassword":"%s","dbName":"dev"}
                """.formatted(namespace, ADMIN_PASSWORD)).then().statusCode(200);
        RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateWorkgroup", """
                {"workgroupName":"%s","namespaceName":"%s"}
                """.formatted(workgroup, namespace)).then().statusCode(200);

        try {
            // Case 1: Rename username while unmanaged, then enable management.
            RestAssuredJsonUtils.awsAction("RedshiftServerless", "UpdateNamespace", """
                    {"namespaceName":"%s","adminUsername":"pre_managed_admin"}
                    """.formatted(namespace)).then().statusCode(200);
            String secretArn = RestAssuredJsonUtils.awsAction("RedshiftServerless", "UpdateNamespace", """
                    {"namespaceName":"%s","manageAdminPassword":true}
                    """.formatted(namespace)).then().statusCode(200)
                    .extract().path("namespace.adminPasswordSecretArn");
            assertNotNull(secretArn);

            String id1 = executeWithSecretAndWait("SELECT 1 AS answer", workgroup, secretArn);
            ExtractableResponse<Response> result1 = RestAssuredJsonUtils.awsAction("RedshiftData", "GetStatementResult",
                    "{\"Id\":\"" + id1 + "\"}").then().statusCode(200).extract();
            assertEquals(1, ((Number) result1.path("Records[0][0].longValue")).intValue());

            // Case 2: Rename admin username on already-managed namespace.
            RestAssuredJsonUtils.awsAction("RedshiftServerless", "UpdateNamespace", """
                    {"namespaceName":"%s","adminUsername":"post_managed_admin"}
                    """.formatted(namespace)).then().statusCode(200);

            String id2 = executeWithSecretAndWait("SELECT 2 AS answer", workgroup, secretArn);
            ExtractableResponse<Response> result2 = RestAssuredJsonUtils.awsAction("RedshiftData", "GetStatementResult",
                    "{\"Id\":\"" + id2 + "\"}").then().statusCode(200).extract();
            assertEquals(2, ((Number) result2.path("Records[0][0].longValue")).intValue());
        } finally {
            RestAssuredJsonUtils.awsAction("RedshiftServerless", "DeleteWorkgroup",
                    "{\"workgroupName\":\"" + workgroup + "\"}").then().statusCode(200);
            RestAssuredJsonUtils.awsAction("RedshiftServerless", "DeleteNamespace",
                    "{\"namespaceName\":\"" + namespace + "\"}").then().statusCode(200);
        }
    }

    private String executeWithSecretAndWait(String sql, String workgroup, String secretArn) {
        String id = RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                {"Sql": "%s", "WorkgroupName": "%s", "Database": "dev", "SecretArn": "%s"}
                """.formatted(sql, workgroup, secretArn)).then().statusCode(200)
                .extract().path("Id");
        awaitStatementFinished(id);
        return id;
    }
}
