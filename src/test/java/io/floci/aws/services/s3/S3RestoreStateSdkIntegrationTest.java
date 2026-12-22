package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ServicesOffSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GlacierJobParameters;
import software.amazon.awssdk.services.s3.model.RestoreRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.StorageClass;
import software.amazon.awssdk.services.s3.model.Tier;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(ServicesOffSettingsProfile.class)
class S3RestoreStateSdkIntegrationTest {
    private static final String BUCKET_PREFIX = "restore-sdk-";

    @Inject
    MutableClock clock;

    private S3Client s3;
    private String bucket;

    @BeforeEach
    void setUp() {
        clock.reset();
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1);
        bucket = BUCKET_PREFIX + UUID.randomUUID();
        s3.createBucket(b -> b.bucket(bucket));
    }

    @AfterEach
    void tearDown() {
        clock.reset();
        try {
            s3.listObjectsV2(b -> b.bucket(bucket)).contents()
                    .forEach(o -> s3.deleteObject(b -> b.bucket(bucket).key(o.key())));
            s3.deleteBucket(b -> b.bucket(bucket));
        } finally {
            s3.close();
        }
    }

    private void put(String key, StorageClass storageClass) {
        s3.putObject(b -> b.bucket(bucket).key(key).storageClass(storageClass), RequestBody.fromString("data"));
    }

    private S3Exception restore(String key, RestoreRequest request) {
        return assertThrows(S3Exception.class,
                () -> s3.restoreObject(b -> b.bucket(bucket).key(key).restoreRequest(request)));
    }

    @Test
    void copyOfUnrestoredArchivedSourceIsRefusedAndCreatesNothing() {
        put("archived", StorageClass.GLACIER);

        S3Exception e = assertThrows(S3Exception.class,
                () -> s3.copyObject(b -> b.sourceBucket(bucket).sourceKey("archived")
                        .destinationBucket(bucket).destinationKey("copy")));

        assertEquals(403, e.statusCode());
        assertEquals("InvalidObjectState", e.awsErrorDetails().errorCode());
        assertEquals("Operation is not valid for the source object's storage class",
                e.awsErrorDetails().errorMessage());
        assertEquals(404, assertThrows(S3Exception.class,
                () -> s3.headObject(b -> b.bucket(bucket).key("copy"))).statusCode());
    }

    @Test
    void copyOfRestoredArchivedSourceIsStoredStandard() {
        put("archived", StorageClass.GLACIER);
        s3.restoreObject(b -> b.bucket(bucket).key("archived")
                .restoreRequest(RestoreRequest.builder().days(1).build()));
        clock.advance(Duration.ofSeconds(61));

        s3.copyObject(b -> b.sourceBucket(bucket).sourceKey("archived")
                .destinationBucket(bucket).destinationKey("copy"));

        assertEquals(StorageClass.STANDARD, s3.headObject(b -> b.bucket(bucket).key("copy")).storageClass());
    }

    @Test
    void restoreOfStandardObjectIsRefused() {
        put("standard", StorageClass.STANDARD);

        S3Exception e = restore("standard", RestoreRequest.builder().days(1).build());

        assertEquals(403, e.statusCode());
        assertEquals("InvalidObjectState", e.awsErrorDetails().errorCode());
        assertEquals("Restore is not allowed for the object's current storage class",
                e.awsErrorDetails().errorMessage());
    }

    @Test
    void restoreWithZeroDaysIsInvalidArgument() {
        put("archived", StorageClass.GLACIER);

        S3Exception e = restore("archived", RestoreRequest.builder().days(0).build());

        assertEquals(400, e.statusCode());
        assertEquals("InvalidArgument", e.awsErrorDetails().errorCode());
    }

    @Test
    void expeditedRestoreOfDeepArchiveIsInvalidTier() {
        put("deep", StorageClass.DEEP_ARCHIVE);

        S3Exception e = restore("deep", RestoreRequest.builder().days(1)
                .glacierJobParameters(GlacierJobParameters.builder().tier(Tier.EXPEDITED).build()).build());

        assertEquals(400, e.statusCode());
        assertEquals("InvalidTier", e.awsErrorDetails().errorCode());
    }
}
