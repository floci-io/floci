package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Tag;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code aws:ResourceTag} condition reads a general purpose bucket's tags once ABAC is enabled on it, and an object
 * has its bucket's: a caller allowed {@code s3:GetObject} and {@code s3:ListBucket} only on resources tagged
 * {@code team=blue} reads and lists the blue bucket, and is refused the red one, and the blue one whose ABAC is off,
 * whose tags S3 does not evaluate yet, for the bucket's own tagging actions as well. A bucket policy reads them the
 * same way, for a caller from another account.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class S3BucketTagIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "222233334444";
    private static final String ALLOW_S3 = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}
            """;
    private static final String BLUE_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket",
             "s3:GetBucketTagging","s3:PutBucketTagging","s3:DeleteBucket"],
             "Resource":"*","Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}
            """;
    private static final String BLUE_OBJECTS_FOR_ANOTHER_ACCOUNT = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
             "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
             "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}
            """;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aBucketsTagsAreReadOnceAbacIsEnabledAndItsObjectsHaveThem() {
        UserCredentials ownerKeys = user(ALLOW_S3);
        UserCredentials callerKeys = user(BLUE_ONLY);
        try (S3Client owner = client(ownerKeys); S3Client caller = client(callerKeys)) {
            String blue = bucket(owner, ownerKeys, "blue", true);
            String red = bucket(owner, ownerKeys, "red", true);
            String off = bucket(owner, ownerKeys, "blue", false);

            assertEquals("hello",
                    caller.getObjectAsBytes(request -> request.bucket(blue).key("key.txt")).asUtf8String());
            assertEquals(1, caller.listObjectsV2(request -> request.bucket(blue)).keyCount());
            assertAwsError("AccessDenied", 403, () -> caller.getObjectAsBytes(request -> request.bucket(red)
                    .key("key.txt")));
            assertAwsError("AccessDenied", 403, () -> caller.listObjectsV2(request -> request.bucket(red)));
            assertAwsError("AccessDenied", 403, () -> caller.getObjectAsBytes(request -> request.bucket(off)
                    .key("key.txt")));
            assertAwsError("AccessDenied", 403, () -> caller.listObjectsV2(request -> request.bucket(off)));
        }
    }

    /**
     * The bucket's tagging actions read its tags as every other action does: {@code GetBucketTagging} is allowed on the
     * blue bucket with ABAC enabled, and {@code GetBucketTagging}, {@code DeleteBucketTagging} (checked as
     * {@code s3:PutBucketTagging}) and {@code DeleteBucket} are refused on the blue one whose ABAC is off.
     */
    @Test
    void aBucketsTaggingActionsReadItsTagsOnlyOnceAbacIsEnabled() {
        UserCredentials ownerKeys = user(ALLOW_S3);
        UserCredentials callerKeys = user(BLUE_ONLY);
        try (S3Client owner = client(ownerKeys); S3Client caller = client(callerKeys)) {
            String blue = bucket(owner, ownerKeys, "blue", true);
            String off = bucket(owner, ownerKeys, "blue", false);

            assertEquals("blue", caller.getBucketTagging(request -> request.bucket(blue)).tagSet().get(0).value());
            assertAwsError("AccessDenied", 403, () -> caller.getBucketTagging(request -> request.bucket(off)));
            assertAwsError("AccessDenied", 403, () -> caller.deleteBucketTagging(request -> request.bucket(off)));
            assertAwsError("AccessDenied", 403, () -> caller.deleteBucket(request -> request.bucket(off)));
        }
    }

    /**
     * A bucket policy granting another account {@code s3:GetObject} on the bucket's objects while the bucket is tagged
     * {@code team=blue} lets that account's caller read the blue bucket with ABAC enabled, and not the red one.
     */
    @Test
    void aBucketPolicyReadsTheBucketsTagsForACallerFromAnotherAccount() {
        UserCredentials ownerKeys = user(ALLOW_S3);
        UserCredentials readerKeys = user(OTHER_ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys); S3Client reader = client(readerKeys)) {
            String blue = bucket(owner, ownerKeys, "blue", true);
            String red = bucket(owner, ownerKeys, "red", true);
            for (String bucket : new String[] {blue, red}) {
                owner.putBucketPolicy(request -> request.bucket(bucket)
                        .policy(BLUE_OBJECTS_FOR_ANOTHER_ACCOUNT.formatted(OTHER_ACCOUNT, bucket)));
            }

            assertEquals("hello",
                    reader.getObjectAsBytes(request -> request.bucket(blue).key("key.txt")).asUtf8String());
            assertAwsError("AccessDenied", 403, () -> reader.getObjectAsBytes(request -> request.bucket(red)
                    .key("key.txt")));
        }
    }

    private String bucket(S3Client owner, UserCredentials ownerKeys, String team, boolean abac) {
        String bucket = "tags-" + team + "-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(),
                S3RequestSigner.signedAs(ownerKeys.accessKeyId(), ownerKeys.secretAccessKey()), bucket));
        owner.createBucket(request -> request.bucket(bucket));
        owner.putBucketTagging(request -> request.bucket(bucket)
                .tagging(tagging -> tagging.tagSet(Tag.builder().key("team").value(team).build())));
        owner.putObject(request -> request.bucket(bucket).key("key.txt"), RequestBody.fromString("hello"));
        if (abac) {
            owner.putBucketAbac(request -> request.bucket(bucket).abacStatus(status -> status.status("Enabled")));
        }
        return bucket;
    }

    private UserCredentials user(String policy) {
        return user(ACCOUNT, policy);
    }

    private UserCredentials user(String account, String policy) {
        String name = "bucket-tags-" + UUID.randomUUID();
        UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, endpoint.getPort(), auth(account, "iam"), name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(account, "iam"), name, "s3", policy);
        return credentials;
    }

    private S3Client client(UserCredentials credentials) {
        return S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey())))
                .build();
    }
}
