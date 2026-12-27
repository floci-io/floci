package io.floci.aws.services.dms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.RedshiftConnections;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.restassured.response.Response;
import org.awaitility.Awaitility;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a nightly DMS test loading into Redshift needs besides its source database: a Redshift cluster, an S3 staging
 * bucket with an IAM role DMS may use on it, a replication instance, the source and target endpoints, tasks started
 * on them, and cleanup of all of it. Resource names carry the test's random {@code suffix}.
 */
final class DmsRedshiftTargetFixture {

    private static final Logger LOG = Logger.getLogger(DmsRedshiftTargetFixture.class);
    static final String REGION = "us-east-1";
    static final String STAGING_FOLDER = "nightly";
    private static final String RS_USER = "admin";
    private static final String RS_PASSWORD = "Secret123";
    private static final String STAGE_POLICY = "dms-stage-access";
    private static final Duration TASK_WAIT = Duration.ofSeconds(90);

    /** Opens a JDBC connection, to a source database or the Redshift target. */
    @FunctionalInterface
    interface ConnectionSource {
        Connection open() throws SQLException;
    }

    private final RedshiftService redshift;
    private final S3Service s3;
    private final IamService iam;
    private final String rsId;
    private final String bucket;
    private final String roleName;
    private final String instanceId;
    private final String sourceId;
    private final String targetId;

    private Cluster cluster;
    private String rsUrl;
    private String roleArn;
    private String instanceArn;
    private String sourceArn;
    private String targetArn;

    DmsRedshiftTargetFixture(RedshiftService redshift, S3Service s3, IamService iam, String suffix) {
        this.redshift = redshift;
        this.s3 = s3;
        this.iam = iam;
        this.rsId = "dms-rs-" + suffix;
        this.bucket = "dms-stage-" + suffix;
        this.roleName = "dms-redshift-role-" + suffix;
        this.instanceId = "dms-inst-" + suffix;
        this.sourceId = "dms-src-" + suffix;
        this.targetId = "dms-tgt-" + suffix;
    }

    String bucket() {
        return bucket;
    }

    /**
     * Creates the cluster, the staging bucket and role, the replication instance and the Redshift target endpoint.
     * {@code redshiftSettings} are added to the endpoint's {@code RedshiftSettings} beside the staging ones.
     */
    void start(Map<String, Object> redshiftSettings) {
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
        iam.putRolePolicy(roleName, STAGE_POLICY, s3Policy);

        instanceArn = dms("CreateReplicationInstance", """
                {"ReplicationInstanceIdentifier":"%s","ReplicationInstanceClass":"dms.t3.micro"}"""
                .formatted(instanceId)).then().statusCode(200)
                .extract().path("ReplicationInstance.ReplicationInstanceArn");

        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("BucketName", bucket);
        settings.put("BucketFolder", STAGING_FOLDER);
        settings.put("ServiceAccessRoleArn", roleArn);
        settings.putAll(redshiftSettings);
        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("EndpointIdentifier", targetId);
        endpoint.put("EndpointType", "target");
        endpoint.put("EngineName", "redshift");
        endpoint.put("ServerName", rsId + ".abc123." + REGION + ".redshift.amazonaws.com");
        endpoint.put("Port", 5439);
        endpoint.put("DatabaseName", "dev");
        endpoint.put("Username", RS_USER);
        endpoint.put("Password", RS_PASSWORD);
        endpoint.put("RedshiftSettings", settings);
        targetArn = dms("CreateEndpoint", toJson(endpoint)).then().statusCode(200)
                .extract().path("Endpoint.EndpointArn");
    }

    /**
     * Creates the source endpoint. {@code endpoint} holds the engine's own members, such as {@code EngineName},
     * {@code ServerName} and {@code Port}; the identifier and type are added here.
     */
    void createSourceEndpoint(Map<String, Object> endpoint) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("EndpointIdentifier", sourceId);
        request.put("EndpointType", "source");
        request.putAll(endpoint);
        sourceArn = dms("CreateEndpoint", toJson(request)).then().statusCode(200)
                .extract().path("Endpoint.EndpointArn");
    }

    /** Deletes what {@link #start} and {@link #createSourceEndpoint} created, each step on its own. */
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
        if (cluster != null) {
            cleanUp("Redshift cluster " + rsId, () -> redshift.deleteCluster(rsId));
        }
        cleanUp("staging bucket " + bucket, () -> {
            s3.listObjects(bucket, null, null, 1000)
                    .forEach(object -> s3.deleteObject(bucket, object.getKey()));
            s3.deleteBucket(bucket);
        });
        if (roleArn != null) {
            cleanUp("IAM role " + roleName, () -> {
                iam.deleteRolePolicy(roleName, STAGE_POLICY);
                iam.deleteRole(roleName);
            });
        }
    }

    /**
     * Runs one cleanup step, so a failing step neither hides the others nor fails the class. A failure is logged: the
     * resource names are random per run, so a leftover cannot collide with a later run, but it should be visible.
     */
    static void cleanUp(String resource, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Nightly cleanup could not delete {0}", resource);
        }
    }

    /** Creates a full-load task from the source to Redshift and starts it, returning its ARN. */
    String createAndStartTask(String taskId, String mappings, String prepMode) {
        return createAndStartTask(taskId, "full-load", mappings, prepMode);
    }

    /** Creates a task of {@code migrationType} from the source to Redshift and starts it, returning its ARN. */
    String createAndStartTask(String taskId, String migrationType, String mappings, String prepMode) {
        String settings = "{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"" + prepMode + "\"}}";
        String taskArn = dms("CreateReplicationTask", """
                {"ReplicationTaskIdentifier":"%s","SourceEndpointArn":"%s","TargetEndpointArn":"%s",
                "ReplicationInstanceArn":"%s","MigrationType":"%s",
                "TableMappings":%s,"ReplicationTaskSettings":%s}"""
                .formatted(taskId, sourceArn, targetArn, instanceArn, migrationType, quoteJson(mappings),
                        quoteJson(settings)))
                .then().statusCode(200)
                .extract().path("ReplicationTask.ReplicationTaskArn");
        dms("StartReplicationTask", """
                {"ReplicationTaskArn":"%s","StartReplicationTaskType":"start-replication"}""".formatted(taskArn))
                .then().statusCode(200);
        return taskArn;
    }

    /** Waits for the task to stop or fail, and describes it. */
    Response awaitTaskFinished(String taskArn) {
        Awaitility.await().atMost(TASK_WAIT).pollInterval(Duration.ofMillis(500)).until(() -> {
            String status = describeTask(taskArn).path("ReplicationTasks[0].Status");
            return "stopped".equals(status) || "failed".equals(status);
        });
        return describeTask(taskArn);
    }

    /** Waits until the task reports {@code status}, and returns its description. */
    Response awaitTaskStatus(String taskArn, String status) {
        Awaitility.await().atMost(TASK_WAIT).pollInterval(Duration.ofMillis(500))
                .until(() -> status.equals(describeTask(taskArn).path("ReplicationTasks[0].Status")));
        return describeTask(taskArn);
    }

    void stopTask(String taskArn) {
        dms("StopReplicationTask", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}").then().statusCode(200);
    }

    void deleteTask(String taskArn) {
        dms("DeleteReplicationTask", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}");
    }

    void executeTarget(String... statements) throws SQLException {
        execute(this::openTarget, statements);
    }

    List<String> queryTarget(String sql) throws SQLException {
        return query(this::openTarget, sql);
    }

    /** Runs {@code statements} in order on one connection from {@code source}. */
    static void execute(ConnectionSource source, String... statements) throws SQLException {
        try (Connection connection = source.open();
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    /** The first column of each row {@code sql} returns, as text. */
    static List<String> query(ConnectionSource source, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection connection = source.open();
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            while (result.next()) {
                rows.add(result.getString(1));
            }
        }
        return rows;
    }

    static Response dms(String action, String body) {
        return RestAssuredJsonUtils.awsAction("AmazonDMSv20160101", action, body);
    }

    private Connection openTarget() throws SQLException {
        return RedshiftConnections.waitForConnection(rsUrl, RS_USER, RS_PASSWORD);
    }

    private static Response describeTask(String taskArn) {
        return dms("DescribeReplicationTasks", """
                {"Filters":[{"Name":"replication-task-arn","Values":["%s"]}]}""".formatted(taskArn))
                .then().statusCode(200).extract().response();
    }

    private static String quoteJson(String text) {
        return JacksonConfig.jsonMapper().writeValueAsString(text);
    }

    private static String toJson(Map<String, Object> value) {
        return JacksonConfig.jsonMapper().writeValueAsString(value);
    }
}
