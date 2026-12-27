package io.floci.aws.services.iam;

import io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.AccessKeyUploads;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.AccessKeyLastUsed;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.sts.StsClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With signatures verified, only a request whose signature verifies is a use of the key it names: the credential
 * report documents the column as the date the key "was most recently used to sign an AWS API request". A browser's
 * CORS preflight to a presigned URL names the key but is signed with nothing, and a browser POST upload names it in
 * its form, which S3 verifies once the request filters have run. A presigned request sent to a CloudFront distribution
 * is verified by S3 when the distribution forwards it, not when the viewer sends it.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AccessKeyLastUsedSignatureIntegrationTest {

    private static final String UPLOAD_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:PutObject\",\"Resource\":\"*\"}]}";
    private static final String READ_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @Test
    void aRequestWhoseSignatureDoesNotVerifyIsNoUse() {
        try (IamClient admin = AwsTestClients.create(IamClient.builder(), "test", "test", Region.US_EAST_1)) {
            String user = "last-used-signed-" + UUID.randomUUID().toString().substring(0, 8);
            admin.createUser(r -> r.userName(user));
            AccessKey key = admin.createAccessKey(r -> r.userName(user)).accessKey();

            try (StsClient forged = AwsTestClients.create(StsClient.builder(), key.accessKeyId(),
                    "not-the-secret-of-this-key-000000000000", Region.EU_WEST_1)) {
                AwsServiceException refused = assertThrows(AwsServiceException.class, forged::getCallerIdentity);
                assertEquals("SignatureDoesNotMatch", refused.awsErrorDetails().errorCode());
            }
            AccessKeyLastUsed unused = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.accessKeyId()))
                    .accessKeyLastUsed();
            assertNull(unused.lastUsedDate());
            assertEquals("N/A", unused.serviceName());
            assertEquals("N/A", unused.region());

            try (StsClient genuine = AwsTestClients.create(StsClient.builder(), key.accessKeyId(),
                    key.secretAccessKey(), Region.EU_WEST_1)) {
                genuine.getCallerIdentity();
            }
            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.accessKeyId()))
                    .accessKeyLastUsed();
            assertNotNull(used.lastUsedDate());
            assertEquals("sts", used.serviceName());
            assertEquals("eu-west-1", used.region());
        }
    }

    @Test
    void aBrowserPreflightToAPresignedUrlIsNoUse() {
        try (IamClient admin = AwsTestClients.create(IamClient.builder(), "test", "test", Region.US_EAST_1)) {
            AccessKey key = uploader(admin);
            String bucket = bucket();
            URI url = AccessKeyUploads.presignedPut(key.accessKeyId(), key.secretAccessKey(), bucket,
                    "preflighted.txt");

            AccessKeyUploads.preflight(url, "PUT");
            assertNeverUsed(admin, key);

            AccessKeyUploads.put(url).then().statusCode(200);
            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.accessKeyId()))
                    .accessKeyLastUsed();
            assertNotNull(used.lastUsedDate());
            assertEquals("s3", used.serviceName());
            assertEquals("us-east-1", used.region());
        }
    }

    @Test
    void aPresignedPostUploadIsAUseOnceItsSignatureVerifies() {
        try (IamClient admin = AwsTestClients.create(IamClient.builder(), "test", "test", Region.US_EAST_1)) {
            AccessKey key = uploader(admin);
            String bucket = bucket();

            AccessKeyUploads.postUpload(bucket, "forged.txt", key.accessKeyId(),
                    "not-the-secret-of-this-key-000000000000")
                    .then().statusCode(403).body("Error.Code", equalTo("SignatureDoesNotMatch"));
            assertNeverUsed(admin, key);

            AccessKeyUploads.postUpload(bucket, "genuine.txt", key.accessKeyId(), key.secretAccessKey())
                    .then().statusCode(204);
            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.accessKeyId()))
                    .accessKeyLastUsed();
            assertNotNull(used.lastUsedDate());
            assertEquals("s3", used.serviceName());
            assertEquals("us-east-1", used.region());
        }
    }

    @Test
    void aPresignedRequestToADistributionIsAUseOnlyOnceS3VerifiesIt() {
        try (IamClient admin = AwsTestClients.create(IamClient.builder(), "test", "test", Region.US_EAST_1)) {
            String user = "last-used-viewer-" + UUID.randomUUID().toString().substring(0, 8);
            admin.createUser(r -> r.userName(user));
            admin.putUserPolicy(r -> r.userName(user).policyName("read").policyDocument(READ_POLICY));
            AccessKey key = admin.createAccessKey(r -> r.userName(user)).accessKey();
            String bucket = CloudFrontPresignedS3Fixtures.bucket("last-used");
            Distribution distribution = CloudFrontPresignedS3Fixtures.uploadDistribution(cloudFrontService, s3Service,
                    bucket);
            s3Service.putObject(bucket, "a.png", "served".getBytes(StandardCharsets.UTF_8),
                    CloudFrontPresignedS3Fixtures.CONTENT_TYPE, Map.of());
            PresignedRequest get;
            try (S3Presigner presigner = S3Presigner.builder()
                    .region(Region.of(CloudFrontPresignedS3Fixtures.REGION))
                    .credentialsProvider(StaticCredentialsProvider.create(
                            AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey())))
                    .build()) {
                get = presigner.presignGetObject(r -> r.signatureDuration(Duration.ofMinutes(10))
                        .getObjectRequest(o -> o.bucket(bucket).key("a.png")));
            }

            CloudFrontPresignedS3Fixtures.toDistribution(distribution, get)
                    .get(CloudFrontPresignedS3Fixtures.withTamperedSignature(get))
                    .then().statusCode(403).body(containsString("<Code>SignatureDoesNotMatch</Code>"));
            assertNeverUsed(admin, key);

            CloudFrontPresignedS3Fixtures.toDistribution(distribution, get)
                    .get(CloudFrontPresignedS3Fixtures.pathAndQuery(get))
                    .then().statusCode(200).body(equalTo("served"));
            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.accessKeyId()))
                    .accessKeyLastUsed();
            assertNotNull(used.lastUsedDate());
            assertEquals("s3", used.serviceName());
            assertEquals(CloudFrontPresignedS3Fixtures.REGION, used.region());
        }
    }

    /** A user allowed to upload, with one access key. */
    private static AccessKey uploader(IamClient admin) {
        String user = "last-used-upload-" + UUID.randomUUID().toString().substring(0, 8);
        admin.createUser(r -> r.userName(user));
        admin.putUserPolicy(r -> r.userName(user).policyName("upload").policyDocument(UPLOAD_POLICY));
        return admin.createAccessKey(r -> r.userName(user)).accessKey();
    }

    private static String bucket() {
        String bucket = "last-used-" + UUID.randomUUID().toString().substring(0, 8);
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", "test",
                Region.US_EAST_1)) {
            s3.createBucket(r -> r.bucket(bucket));
        }
        return bucket;
    }

    private static void assertNeverUsed(IamClient admin, AccessKey key) {
        AccessKeyLastUsed unused = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.accessKeyId()))
                .accessKeyLastUsed();
        assertNull(unused.lastUsedDate());
        assertEquals("N/A", unused.serviceName());
        assertEquals("N/A", unused.region());
    }
}
