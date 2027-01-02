package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class S3ResourceArnsTest {

    @Test
    void aBucketAndAnObjectAreNamedWithNoRegionOrAccount() {
        assertEquals("arn:aws:s3:::public-bucket", S3ResourceArns.bucket("aws", "public-bucket"));
        assertEquals("arn:aws:s3:::public-bucket/folder/object.txt",
                S3ResourceArns.object("aws", "public-bucket", "folder/object.txt"));
    }

    /** The ARNs carry the partition given, or a China bucket policy never matches. */
    @Test
    void theArnsCarryTheGivenPartition() {
        assertEquals("arn:aws-cn:s3:::public-bucket", S3ResourceArns.bucket("aws-cn", "public-bucket"));
        assertEquals("arn:aws-us-gov:s3:::public-bucket/k", S3ResourceArns.object("aws-us-gov", "public-bucket", "k"));
    }

    /** A key is the stored key: a leading slash and a trailing one are key data, kept as they are. */
    @Test
    void aKeyIsKeptAsStored() {
        assertEquals("arn:aws:s3:::b//email.txt", S3ResourceArns.object("aws", "b", "/email.txt"));
        assertEquals("arn:aws:s3:::b/folder/", S3ResourceArns.object("aws", "b", "folder/"));
    }

    @Test
    void theBucketAnArnNamesIsReadBackWhateverItsKey() {
        assertEquals("b", S3ResourceArns.bucketOf(S3ResourceArns.bucket("aws", "b")));
        assertEquals("b", S3ResourceArns.bucketOf(S3ResourceArns.object("aws-cn", "b", "folder/key.txt")));
        assertEquals("b", S3ResourceArns.bucketOf(S3ResourceArns.object("aws", "b", "/email.txt")));
    }

    /** The key an object's ARN names is read back as stored, slashes included; a bucket's ARN names none. */
    @Test
    void theKeyAnArnNamesIsReadBackAsStored() {
        assertEquals("folder/key.txt", S3ResourceArns.keyOf(S3ResourceArns.object("aws-cn", "b", "folder/key.txt")));
        assertEquals("/email.txt", S3ResourceArns.keyOf(S3ResourceArns.object("aws", "b", "/email.txt")));
        assertEquals("folder/", S3ResourceArns.keyOf(S3ResourceArns.object("aws", "b", "folder/")));
        assertNull(S3ResourceArns.keyOf(S3ResourceArns.bucket("aws", "b")));
    }

    @Test
    void aListingOffersItsPrefixAndTheEmptyStringForNone() {
        assertEquals(Map.of("s3:prefix", List.of("logs/")), S3ConditionKeys.listing("b", "logs/"));
        assertEquals(Map.of("s3:prefix", List.of("")), S3ConditionKeys.listing("b", null));
    }
}
