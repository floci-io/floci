package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, a discarded stream batch reaches its S3 OnFailure destination only when the function's
 * execution role may write it there: {@code s3:PutObject} on the object, {@code s3:ListBucket} on the bucket, and
 * {@code kms:GenerateDataKey} on the customer managed key the bucket encrypts with. The function, mapping, bucket and stream are made with the AWS SDK;
 * the discarded batch is handed to the delivery directly, so no function has to run.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StreamOnFailureBucketPermissionsIntegrationTest {

    private static final String ACCOUNT = "595959595959";
    private static final Region REGION = Region.US_EAST_1;
    private static final String LAMBDA_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    StreamBatchFailures failures;

    @Inject
    EsmStore esmStore;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("onfailure");
    private LambdaClient lambda;
    private S3Client s3;
    private KinesisClient kinesis;

    @BeforeEach
    void createBucket() {
        lambda = lambdaClient();
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, REGION, endpoint);
        kinesis = kinesisClient();
        s3.createBucket(r -> r.bucket(name));
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), auth(ACCOUNT, "s3"), name));
    }

    @AfterEach
    void closeClients() {
        lambda.close();
        s3.close();
        kinesis.close();
    }

    @Test
    void aRoleWithTheDeveloperGuidesPolicyWritesTheRecord() {
        assertEquals(1, recordsWrittenWith(putObjectInAccount(ACCOUNT)));
    }

    @Test
    void aRoleWithoutPutObjectWritesNothing() {
        assertEquals(0, recordsWrittenWith(statement("Allow", "s3:ListBucket", "arn:aws:s3:::" + name)));
    }

    @Test
    void aRoleWithoutListBucketWritesNothing() {
        assertEquals(0, recordsWrittenWith(statement("Allow", "s3:PutObject", "arn:aws:s3:::" + name + "/*")));
    }

    @Test
    void aRoleAllowedPutObjectOnTheObjectAndListBucketOnTheBucketWritesTheRecord() {
        assertEquals(1, recordsWrittenWith(statement("Allow", "s3:PutObject", "arn:aws:s3:::" + name + "/*") + ","
                + statement("Allow", "s3:ListBucket", "arn:aws:s3:::" + name)));
    }

    @Test
    void aRoleLimitedToAnotherAccountsBucketsWritesNothing() {
        assertEquals(0, recordsWrittenWith(putObjectInAccount("111122223333")));
    }

    @Test
    void aRoleAllowedToUseTheBucketsKeyWritesTheRecord() {
        String key = encryptBucket();

        assertEquals(1, recordsWrittenWith(putObjectInAccount(ACCOUNT) + "," + """
                {"Effect":"Allow","Action":"kms:GenerateDataKey","Resource":"%s","Condition":{
                  "StringEquals":{"kms:ViaService":"s3.us-east-1.amazonaws.com"},
                  "StringLike":{"kms:EncryptionContext:aws:s3:arn":"arn:aws:s3:::%s/aws/lambda/*"}}}"""
                .formatted(key, name)));
    }

    @Test
    void aRoleNotAllowedToUseTheBucketsKeyWritesNothing() {
        encryptBucket();

        assertEquals(0, recordsWrittenWith(putObjectInAccount(ACCOUNT)));
    }

    @Test
    void aRoleIamDoesNotHoldWritesNothing() {
        assertEquals(0, recordsWrittenAs("arn:aws:iam::" + ACCOUNT + ":role/" + name));
    }

    /** The statement the Lambda developer guide gives for an S3 destination, for buckets {@code account} owns. */
    private static String putObjectInAccount(String account) {
        return """
                {"Effect":"Allow","Action":["s3:PutObject","s3:ListBucket"],
                  "Resource":["arn:aws:s3:::*/*","arn:aws:s3:::*"],
                  "Condition":{"StringEquals":{"s3:ResourceAccount":"%s"}}}""".formatted(account);
    }

    /** Has the bucket encrypt with a new customer managed key by default; the key's ARN. */
    private String encryptBucket() {
        String key = EnforcementFixtures.createKmsKeyNamed(endpoint.getPort(), auth(ACCOUNT, "kms"), "alias/" + name);
        s3.putBucketEncryption(r -> r.bucket(name).serverSideEncryptionConfiguration(c -> c.rules(rule -> rule
                .applyServerSideEncryptionByDefault(d -> d.sseAlgorithm(ServerSideEncryption.AWS_KMS)
                        .kmsMasterKeyID(key)))));
        return key;
    }

    private int recordsWrittenWith(String statements) {
        return recordsWrittenAs(EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", name,
                LAMBDA_TRUST, policyOf(statements)));
    }

    /** How many records the bucket holds after a batch of a function with {@code role} is discarded. */
    private int recordsWrittenAs(String role) {
        lambda.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler").role(role)
                .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                        "exports.handler = async () => { throw new Error('failed'); };")))));
        cleanup.register(() -> {
            try (LambdaClient client = lambdaClient()) {
                client.deleteFunction(r -> r.functionName(name));
            }
        });
        EventSourceMapping mapping = mapping();

        failures.sendToOnFailureDestination(mapping, role, new StreamBatchFailures.DiscardedBatch("KinesisBatchInfo",
                "shardId-000000000000", "s1", "s1", "2026-10-20T12:07:26.012Z", "2026-10-20T12:07:26.012Z", 1,
                mapping.getEventSourceArn(), () -> "{\"Records\":[]}"), new InvokeResult(), 1,
                StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        return s3.listObjectsV2(r -> r.bucket(name).prefix("aws/lambda/" + mapping.getUuid() + "/")).keyCount();
    }

    /** A disabled Kinesis mapping of the function whose OnFailure destination is the bucket, as Lambda stores it. */
    private EventSourceMapping mapping() {
        kinesis.createStream(r -> r.streamName(name).shardCount(1));
        cleanup.register(() -> {
            try (KinesisClient client = kinesisClient()) {
                client.deleteStream(r -> r.streamName(name));
            }
        });
        String streamArn = kinesis.describeStream(r -> r.streamName(name)).streamDescription().streamARN();
        String uuid = lambda.createEventSourceMapping(r -> r.functionName(name).eventSourceArn(streamArn)
                .startingPosition("TRIM_HORIZON").enabled(false)
                .destinationConfig(d -> d.onFailure(f -> f.destination("arn:aws:s3:::" + name)))).uuid();
        cleanup.register(() -> {
            try (LambdaClient client = lambdaClient()) {
                client.deleteEventSourceMapping(r -> r.uuid(uuid));
            }
        });
        return esmStore.getForAccount(ACCOUNT, uuid).orElseThrow();
    }

    private LambdaClient lambdaClient() {
        return AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint);
    }

    private KinesisClient kinesisClient() {
        return AwsTestClients.create(KinesisClient.builder(), ACCOUNT, REGION, endpoint);
    }
}
