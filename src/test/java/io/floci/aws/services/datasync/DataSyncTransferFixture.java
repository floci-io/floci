package io.floci.aws.services.datasync;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.S3TestClients;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;

/** Buckets, tasks between them and their executions, for tests of what a transfer does. */
final class DataSyncTransferFixture implements AutoCloseable {

    static final String TARGET = "FmrsService";

    private static final String ACCOUNT = "000000000000";

    final S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
    private final List<String> buckets = new ArrayList<>();

    String bucket() {
        String bucket = "datasync-" + UUID.randomUUID();
        s3.createBucket(request -> request.bucket(bucket));
        buckets.add(bucket);
        return bucket;
    }

    void put(String bucket, String key, String body) {
        s3.putObject(request -> request.bucket(bucket).key(key), RequestBody.fromString(body));
    }

    String read(String bucket, String key) {
        return s3.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asUtf8String();
    }

    /** The size of each object by its key. */
    Map<String, Long> sizes(String bucket) {
        Map<String, Long> sizes = new TreeMap<>();
        for (S3Object object : s3.listObjectsV2(request -> request.bucket(bucket)).contents()) {
            sizes.put(object.key(), object.size());
        }
        return sizes;
    }

    String location(String bucket, String subdirectory, String storageClass, String roleArn) {
        return call("CreateLocationS3", """
                {"S3BucketArn": "arn:aws:s3:::%s", "Subdirectory": "%s", "S3StorageClass": "%s",
                 "S3Config": {"BucketAccessRoleArn": "%s"}}
                """.formatted(bucket, subdirectory, storageClass, roleArn)).path("LocationArn").asString();
    }

    String location(String bucket, String subdirectory) {
        return location(bucket, subdirectory, "STANDARD", "arn:aws:iam::000000000000:role/datasync");
    }

    String task(String sourceLocation, String destinationLocation, String members) {
        return call("CreateTask", """
                {"SourceLocationArn": "%s", "DestinationLocationArn": "%s"%s}
                """.formatted(sourceLocation, destinationLocation, members)).path("TaskArn").asString();
    }

    String taskBetween(String source, String destination, String members) {
        return task(location(source, "/"), location(destination, "/"), members);
    }

    /** Starts an execution and returns what it is described as once it has finished. */
    JsonNode run(String taskArn, String members) {
        String executionArn = call("StartTaskExecution", """
                {"TaskArn": "%s"%s}
                """.formatted(taskArn, members)).path("TaskExecutionArn").asString();
        return await().until(() -> call("DescribeTaskExecution",
                "{\"TaskExecutionArn\": \"" + executionArn + "\"}"), execution ->
                List.of("SUCCESS", "ERROR").contains(execution.path("Status").asString()));
    }

    JsonNode run(String taskArn) {
        return run(taskArn, "");
    }

    /** Calls DataSync as the account's root user, which IAM enforcement lets through. */
    private static JsonNode call(String action, String body) {
        return JacksonConfig.jsonMapper().readTree(given()
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, "datasync"))
                .header("X-Amz-Target", TARGET + "." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract().asString());
    }

    @Override
    public void close() {
        try {
            buckets.forEach(bucket -> S3TestClients.deleteBucket(s3, bucket));
        } finally {
            s3.close();
        }
    }
}
