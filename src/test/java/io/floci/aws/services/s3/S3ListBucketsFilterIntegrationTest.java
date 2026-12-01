package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Bucket;
import software.amazon.awssdk.services.s3.model.ListBucketsResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code ListBuckets} treats {@code prefix} and {@code bucket-region} as the filters AWS documents them as,
 * instead of reading them only to decide whether to report each bucket's region. The filters are applied
 * before {@code max-buckets} cuts the page, so a caller paging an account full of buckets can ask for one
 * family of them rather than walk every page of the whole list.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3ListBucketsFilterIntegrationTest {

    // Buckets are listed per account, so an account no other test uses holds exactly these buckets.
    private static final String ACCOUNT = "444455558888";
    private static final String PREFIX = "s3-filter-" + UUID.randomUUID().toString().substring(0, 8);
    /** All three start with {@link #PREFIX} and none records a region, so they are listed in this order. */
    private static final String MATCHED_B = PREFIX + "-bz-matched";
    private static final String MATCHED_EU = PREFIX + "-eu-central-1";
    private static final String MATCHED_M = PREFIX + "-matched";
    private static final String UNMATCHED = "s3-unfiltered-" + UUID.randomUUID().toString().substring(0, 8);

    private static S3Client client(Region region) {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, region);
    }

    /** The bucket names a response lists, in the order it lists them. */
    private static List<String> names(ListBucketsResponse response) {
        return response.buckets().stream().map(Bucket::name).toList();
    }

    @Test
    @Order(1)
    void createBuckets() {
        try (S3Client s3 = client(Region.US_EAST_1)) {
            s3.createBucket(r -> r.bucket(UNMATCHED));
            s3.createBucket(r -> r.bucket(MATCHED_M));
            s3.createBucket(r -> r.bucket(MATCHED_B));
            s3.createBucket(r -> r.bucket(MATCHED_EU)
                    .createBucketConfiguration(c -> c.locationConstraint("eu-central-1")));
        }
    }

    @Test
    @Order(2)
    void prefixLimitsTheListToBucketsWhoseNameBeginsWithIt() {
        try (S3Client s3 = client(Region.US_EAST_1)) {
            ListBucketsResponse matched = s3.listBuckets(r -> r.prefix(PREFIX));
            assertEquals(List.of(MATCHED_B, MATCHED_EU, MATCHED_M), names(matched));
            assertEquals(PREFIX, matched.prefix(), "AWS echoes the prefix a request sent");
            assertEquals(List.of(MATCHED_B, MATCHED_EU, MATCHED_M, UNMATCHED),
                    names(s3.listBuckets(r -> r.prefix("s3-"))));
            ListBucketsResponse none = s3.listBuckets(r -> r.prefix("no-such-bucket-prefix"));
            assertEquals(List.of(), names(none));
            assertEquals("no-such-bucket-prefix", none.prefix());
            assertNull(none.continuationToken());
        }
    }

    @Test
    @Order(3)
    void bucketRegionLimitsTheListToBucketsOfThatRegion() {
        try (S3Client s3 = client(Region.US_EAST_1)) {
            // The us-east-1 buckets recorded no region, and ListBuckets reports them in the default one.
            ListBucketsResponse us = s3.listBuckets(r -> r.bucketRegion("us-east-1"));
            assertEquals(List.of(MATCHED_B, MATCHED_M, UNMATCHED), names(us));
            assertNull(us.prefix(), "a request without a prefix has none to echo");
            assertEquals(List.of(MATCHED_EU), names(s3.listBuckets(r -> r.bucketRegion("eu-central-1"))));
            assertEquals(List.of(), names(s3.listBuckets(r -> r.bucketRegion("ap-southeast-2"))));
        }
    }

    @Test
    @Order(4)
    void filtersApplyBeforePagingSoATokenResumesTheFilteredList() {
        try (S3Client s3 = client(Region.US_EAST_1)) {
            List<String> seen = new ArrayList<>();
            List<Boolean> tokens = new ArrayList<>();
            String token = null;
            do {
                String next = token;
                ListBucketsResponse page = s3.listBuckets(
                        r -> r.prefix(PREFIX).maxBuckets(1).continuationToken(next));
                assertEquals(1, page.buckets().size());
                seen.addAll(names(page));
                token = page.continuationToken();
                tokens.add(token != null);
            } while (token != null && seen.size() < 10);

            assertEquals(List.of(MATCHED_B, MATCHED_EU, MATCHED_M), seen);
            assertEquals(List.of(true, true, false), tokens);
        }
    }

    @Test
    @Order(5)
    void deleteBuckets() {
        try (S3Client eu = client(Region.EU_CENTRAL_1)) {
            eu.deleteBucket(r -> r.bucket(MATCHED_EU));
        }
        try (S3Client s3 = client(Region.US_EAST_1)) {
            for (String bucket : List.of(MATCHED_B, MATCHED_M, UNMATCHED)) {
                s3.deleteBucket(r -> r.bucket(bucket));
            }
        }
    }
}
