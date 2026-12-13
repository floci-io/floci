package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.AccessKeyLastUsed;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;

import java.net.URI;
import java.util.UUID;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With signatures verified, only a request whose signature verifies is a use of the key it names: the credential
 * report documents the column as the date the key "was most recently used to sign an AWS API request". A browser's
 * CORS preflight to a presigned URL names the key but is signed with nothing, and a browser POST upload names it in
 * its form, which S3 verifies once the request filters have run.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AccessKeyLastUsedSignatureIntegrationTest {

    private static final String UPLOAD_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:PutObject\",\"Resource\":\"*\"}]}";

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
