package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class S3BucketKeyHeaderIntegrationTest {

    private static final String KMS_KEY = "arn:aws:kms:us-east-1:000000000000:key/bucket-key-header";

    private S3Client s3;

    @BeforeEach
    void createClient() {
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClient() {
        s3.close();
    }

    @Test
    void anObjectWrittenWithABucketKeyReportsItOnEveryRead() {
        String bucket = "bucket-key-header-" + UUID.randomUUID();
        s3.createBucket(b -> b.bucket(bucket));
        try {
            PutObjectResponse put = s3.putObject(r -> r.bucket(bucket).key("keyed")
                    .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(KMS_KEY).bucketKeyEnabled(true),
                    RequestBody.fromString("body"));
            assertEquals(Boolean.TRUE, put.bucketKeyEnabled());
            HeadObjectResponse head = s3.headObject(r -> r.bucket(bucket).key("keyed"));
            assertEquals(Boolean.TRUE, head.bucketKeyEnabled());
            GetObjectResponse got = s3.getObjectAsBytes(r -> r.bucket(bucket).key("keyed")).response();
            assertEquals(Boolean.TRUE, got.bucketKeyEnabled());

            CopyObjectResponse copy = s3.copyObject(r -> r.sourceBucket(bucket).sourceKey("keyed")
                    .destinationBucket(bucket).destinationKey("copy")
                    .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(KMS_KEY));
            assertEquals(Boolean.TRUE, copy.bucketKeyEnabled());
        } finally {
            deleteBucket(bucket, "keyed", "copy");
        }
    }

    @Test
    void anObjectTakesTheBucketKeyOfItsBucketsDefaultEncryption() {
        String bucket = "bucket-key-default-" + UUID.randomUUID();
        s3.createBucket(b -> b.bucket(bucket));
        try {
            s3.putBucketEncryption(r -> r.bucket(bucket).serverSideEncryptionConfiguration(c -> c.rules(rule -> rule
                    .applyServerSideEncryptionByDefault(d -> d.sseAlgorithm(ServerSideEncryption.AWS_KMS)
                            .kmsMasterKeyID(KMS_KEY))
                    .bucketKeyEnabled(true))));
            PutObjectResponse put = s3.putObject(r -> r.bucket(bucket).key("defaulted"),
                    RequestBody.fromString("body"));
            assertEquals(Boolean.TRUE, put.bucketKeyEnabled());
            assertEquals(Boolean.TRUE, s3.headObject(r -> r.bucket(bucket).key("defaulted")).bucketKeyEnabled());
        } finally {
            deleteBucket(bucket, "defaulted");
        }
    }

    @Test
    void anObjectWithoutABucketKeyReportsNone() {
        String bucket = "bucket-key-absent-" + UUID.randomUUID();
        s3.createBucket(b -> b.bucket(bucket));
        try {
            PutObjectResponse put = s3.putObject(r -> r.bucket(bucket).key("plain")
                    .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(KMS_KEY),
                    RequestBody.fromString("body"));
            assertNull(put.bucketKeyEnabled());
            assertNull(s3.headObject(r -> r.bucket(bucket).key("plain")).bucketKeyEnabled());
        } finally {
            deleteBucket(bucket, "plain");
        }
    }

    @Test
    void aMultipartUploadWithABucketKeyReportsItFromCreationToCompletion() {
        String bucket = "bucket-key-multipart-" + UUID.randomUUID();
        s3.createBucket(b -> b.bucket(bucket));
        try {
            CreateMultipartUploadResponse created = s3.createMultipartUpload(r -> r.bucket(bucket).key("big")
                    .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(KMS_KEY).bucketKeyEnabled(true));
            assertEquals(Boolean.TRUE, created.bucketKeyEnabled());
            UploadPartResponse part = s3.uploadPart(r -> r.bucket(bucket).key("big").uploadId(created.uploadId())
                    .partNumber(1), RequestBody.fromString("body"));
            assertEquals(Boolean.TRUE, part.bucketKeyEnabled());
            CompleteMultipartUploadResponse completed = s3.completeMultipartUpload(r -> r.bucket(bucket).key("big")
                    .uploadId(created.uploadId()).multipartUpload(CompletedMultipartUpload.builder()
                            .parts(CompletedPart.builder().partNumber(1).eTag(part.eTag()).build()).build()));
            assertEquals(Boolean.TRUE, completed.bucketKeyEnabled());
            assertTrue(s3.headObject(r -> r.bucket(bucket).key("big")).bucketKeyEnabled());
        } finally {
            deleteBucket(bucket, "big");
        }
    }

    private void deleteBucket(String bucket, String... keys) {
        for (String key : keys) {
            s3.deleteObject(r -> r.bucket(bucket).key(key));
        }
        s3.deleteBucket(r -> r.bucket(bucket));
    }
}
