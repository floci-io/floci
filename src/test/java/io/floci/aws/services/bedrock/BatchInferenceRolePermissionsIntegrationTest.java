package io.floci.aws.services.bedrock;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.GetModelInvocationJobResponse;
import software.amazon.awssdk.services.bedrock.model.ModelInvocationJobStatus;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.time.Duration;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a batch inference job reads its input and writes its output as its service role, which the
 * Amazon Bedrock User Guide's page on that role sets out: a trust that lets Bedrock assume the role for the account's
 * jobs, the S3 policy it gives ("To allow a service role to access the Amazon S3 bucket containing your input data and
 * the bucket to which to write your output data, attach the following policy to the service role"), and, for an output
 * encrypted under a customer managed key, permissions on that key. Each job below runs with the guide's trust and
 * policy, or with one part of them taken away.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BatchInferenceRolePermissionsIntegrationTest {

    private static final String ACCOUNT = "545454545454";
    private static final Region REGION = Region.US_EAST_1;
    private static final String MODEL = "anthropic.claude-3-haiku-20240307-v1:0";
    private static final String RECORD = "{\"recordId\":\"R1\",\"modelInput\":{\"anthropic_version\":"
            + "\"bedrock-2023-05-31\",\"max_tokens\":10,\"messages\":[]}}";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("batch-role");
    private BedrockClient bedrock;
    private S3Client s3;

    @BeforeEach
    void createBucket() {
        bedrock = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, REGION, endpoint);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, REGION, endpoint);
        s3.createBucket(r -> r.bucket(name));
        s3.putObject(r -> r.bucket(name).key("in/records.jsonl"), RequestBody.fromString(RECORD));
    }

    @AfterEach
    void removeBucket() {
        S3TestClients.deleteBucket(s3, name);
        bedrock.close();
        s3.close();
    }

    @Test
    void aRoleWithTheGuidesTrustAndPolicyCompletesTheJob() {
        GetModelInvocationJobResponse job = runAs(bedrockTrust(ACCOUNT), s3Access("s3:GetObject", "s3:PutObject",
                "s3:ListBucket"), null);

        assertEquals(ModelInvocationJobStatus.COMPLETED, job.status(), job.message());
        assertEquals(2, s3.listObjectsV2(r -> r.bucket(name).prefix("out/")).keyCount());
    }

    @Test
    void aRoleThatDoesNotTrustBedrockFailsTheJob() {
        assertNotAssumed(runAs(trustOf("lambda.amazonaws.com", ACCOUNT), s3Access("s3:GetObject", "s3:PutObject",
                "s3:ListBucket"), null));
    }

    @Test
    void aRoleTrustingTheJobsOfAnotherAccountFailsTheJob() {
        assertNotAssumed(runAs(bedrockTrust("111122223333"), s3Access("s3:GetObject", "s3:PutObject",
                "s3:ListBucket"), null));
    }

    @Test
    void aRoleWithoutListBucketFailsTheJob() {
        assertFailed(runAs(bedrockTrust(ACCOUNT), s3Access("s3:GetObject", "s3:PutObject"), null), "Could not list ");
    }

    @Test
    void aRoleWithoutGetObjectFailsTheJob() {
        assertFailed(runAs(bedrockTrust(ACCOUNT), s3Access("s3:PutObject", "s3:ListBucket"), null), "Could not read ");
    }

    @Test
    void aRoleWithoutPutObjectFailsTheJobAndWritesNothing() {
        assertFailed(runAs(bedrockTrust(ACCOUNT), s3Access("s3:GetObject", "s3:ListBucket"), null), "Could not write ");
        assertEquals(0, s3.listObjectsV2(r -> r.bucket(name).prefix("out/")).keyCount());
    }

    @Test
    void aRoleAllowedTheOutputKeyCompletesTheJob() {
        String key = EnforcementFixtures.createKmsKeyNamed(endpoint.getPort(), auth(ACCOUNT, "kms"), "alias/" + name);

        GetModelInvocationJobResponse job = runAs(bedrockTrust(ACCOUNT), s3Access("s3:GetObject", "s3:PutObject",
                "s3:ListBucket") + "," + """
                {"Effect":"Allow","Action":["kms:GenerateDataKey","kms:Decrypt"],"Resource":"%s"}"""
                .formatted(key), key);

        assertEquals(ModelInvocationJobStatus.COMPLETED, job.status(), job.message());
    }

    @Test
    void aRoleNotAllowedTheOutputKeyFailsTheJob() {
        String key = EnforcementFixtures.createKmsKeyNamed(endpoint.getPort(), auth(ACCOUNT, "kms"), "alias/" + name);

        assertFailed(runAs(bedrockTrust(ACCOUNT), s3Access("s3:GetObject", "s3:PutObject", "s3:ListBucket"), key),
                "Could not write ");
        assertEquals(0, s3.listObjectsV2(r -> r.bucket(name).prefix("out/")).keyCount());
    }

    /** The guide's S3 statement, allowing {@code actions} on the bucket and its objects in the account. */
    private String s3Access(String... actions) {
        return """
                {"Effect":"Allow","Action":%s,"Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"],
                  "Condition":{"StringEquals":{"aws:ResourceAccount":["%s"]}}}"""
                .formatted(jsonArray(actions), name, name, ACCOUNT);
    }

    /** The guide's trust, for the batch inference jobs of {@code account}. */
    private static String bedrockTrust(String account) {
        return trustOf("bedrock.amazonaws.com", account);
    }

    private static String trustOf(String service, String account) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                  "Action":"sts:AssumeRole","Condition":{"StringEquals":{"aws:SourceAccount":"%s"},
                  "ArnEquals":{"aws:SourceArn":"arn:aws:bedrock:us-east-1:%s:model-invocation-job/*"}}}]}"""
                .formatted(service, account, account);
    }

    /** Runs a job as a new role with {@code trust} and {@code statements}, its output under {@code outputKey}. */
    private GetModelInvocationJobResponse runAs(String trust, String statements, String outputKey) {
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", name, trust,
                policyOf(statements));
        String arn = bedrock.createModelInvocationJob(r -> r.jobName(name).roleArn(role).modelId(MODEL)
                .inputDataConfig(i -> i.s3InputDataConfig(s -> s.s3Uri("s3://" + name + "/in/")))
                .outputDataConfig(o -> o.s3OutputDataConfig(s -> s.s3Uri("s3://" + name + "/out")
                        .s3EncryptionKeyId(outputKey)))).jobArn();
        return await("Batch inference job " + arn)
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(20))
                .atMost(Duration.ofSeconds(30))
                .until(() -> bedrock.getModelInvocationJob(r -> r.jobIdentifier(arn)), job -> job.endTime() != null);
    }

    /** The job failed, saying why, at the step {@code step} starts the message of: listing, reading or writing. */
    private static void assertFailed(GetModelInvocationJobResponse job, String step) {
        assertEquals(ModelInvocationJobStatus.FAILED, job.status(), job.message());
        assertTrue(job.message() != null && job.message().startsWith(step), job.message());
    }

    /** The job failed before it listed, read or wrote anything: Bedrock may not assume its role. */
    private static void assertNotAssumed(GetModelInvocationJobResponse job) {
        assertEquals(ModelInvocationJobStatus.FAILED, job.status(), job.message());
        assertTrue(job.message() != null && !job.message().isBlank(), "a failed job says why");
        assertFalse(job.message().startsWith("Could not "), job.message());
    }

    private static String jsonArray(String... values) {
        return "[\"" + String.join("\",\"", values) + "\"]";
    }
}
