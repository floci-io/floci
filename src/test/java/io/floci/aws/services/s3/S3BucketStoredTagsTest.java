package io.floci.aws.services.s3;

import io.floci.aws.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The tags IAM reads of a general purpose bucket by its ARN: its own, and only while ABAC is enabled on it, S3
 * evaluating {@code aws:ResourceTag} "only after you enable ABAC on your bucket"; none for an ARN naming no bucket.
 * Bucket names are one namespace, a request signed for any partition reaching the same bucket, so an ARN of another
 * partition reads the bucket's tags too.
 */
class S3BucketStoredTagsTest {

    private static final String BUCKET = "arn:aws:s3:::tagged";

    @TempDir
    Path tempDir;

    private S3Service s3;

    @BeforeEach
    void setUp() {
        s3 = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir, true);
        s3.createBucket("tagged", "us-east-1");
        s3.putBucketTagging("tagged", Map.of("team", "blue"));
    }

    @Test
    void aBucketsTagsAreReadOnlyWhileAbacIsEnabled() {
        assertEquals(Map.of(), s3.storedTags(BUCKET));
        s3.putBucketAbac("tagged", "Enabled");
        Map<String, String> tags = s3.storedTags(BUCKET);
        assertEquals(Map.of("team", "blue"), tags);
        tags.put("team", "red");
        assertEquals(Map.of("team", "blue"), s3.storedTags(BUCKET));
        s3.putBucketAbac("tagged", "Disabled");
        assertEquals(Map.of(), s3.storedTags(BUCKET));
    }

    @Test
    void anArnOfAnObjectOrNoBucketHasNone() {
        s3.putBucketAbac("tagged", "Enabled");
        assertEquals(Map.of(), s3.storedTags(BUCKET + "/key.txt"));
        assertEquals(Map.of(), s3.storedTags("arn:aws:s3:::missing"));
        assertEquals(Map.of(), s3.storedTags("arn:aws:s3:us-east-1:000000000000:accesspoint/tagged"));
        assertEquals(Map.of(), s3.storedTags("tagged"));
    }

    @Test
    void anArnOfAnotherPartitionReadsTheBucketTheRequestReaches() {
        s3.putBucketAbac("tagged", "Enabled");
        assertEquals(Map.of("team", "blue"), s3.storedTags("arn:aws-cn:s3:::tagged"));
    }
}
