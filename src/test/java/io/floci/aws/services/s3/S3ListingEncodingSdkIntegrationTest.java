package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.EncodingType;
import software.amazon.awssdk.services.s3.model.ListObjectsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class S3ListingEncodingSdkIntegrationTest {
    private static final List<String> KEYS = List.of("runs/a b", "a+b.txt", "pct%20x", "amp&hash#.txt");

    private S3Client s3;
    private String bucket;

    @BeforeEach
    void setUp() {
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1);
        bucket = "listing-encoding-" + UUID.randomUUID();
        s3.createBucket(b -> b.bucket(bucket));
        for (String key : KEYS) {
            s3.putObject(b -> b.bucket(bucket).key(key), RequestBody.fromString(key));
        }
    }

    @AfterEach
    void tearDown() {
        try {
            for (String key : KEYS) {
                s3.deleteObject(b -> b.bucket(bucket).key(key));
            }
            s3.deleteBucket(b -> b.bucket(bucket));
        } finally {
            s3.close();
        }
    }

    @Test
    void listObjectsV2KeysDecodedBySdkReadBack() {
        ListObjectsV2Response listing = s3.listObjectsV2(b -> b.bucket(bucket).encodingType(EncodingType.URL));

        assertReadBack(listing.contents());
    }

    @Test
    void listObjectsKeysDecodedBySdkReadBack() {
        ListObjectsResponse listing = s3.listObjects(b -> b.bucket(bucket).encodingType(EncodingType.URL));

        assertReadBack(listing.contents());
    }

    @Test
    void listObjectsV2PrefixAndDelimiterAreDecodedBySdk() {
        ListObjectsV2Response listing = s3.listObjectsV2(b -> b.bucket(bucket).encodingType(EncodingType.URL)
                .prefix("runs/a b").delimiter("/"));

        assertEquals("runs/a b", listing.prefix());
        assertEquals("/", listing.delimiter());
        assertEquals(List.of("runs/a b"), listing.contents().stream().map(S3Object::key).toList());
    }

    private void assertReadBack(List<S3Object> contents) {
        assertEquals(KEYS.stream().sorted().toList(), contents.stream().map(S3Object::key).sorted().toList());
        for (S3Object object : contents) {
            String body = s3.getObjectAsBytes(b -> b.bucket(bucket).key(object.key())).asUtf8String();
            assertEquals(object.key(), body);
        }
    }
}
