package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Bucket;
import software.amazon.awssdk.services.s3.model.ListBucketsResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code ListBuckets} treats {@code prefix} and {@code bucket-region} as the filters AWS documents them as,
 * instead of reading them only to decide whether to report each bucket's region. The filters are applied
 * before {@code max-buckets} cuts the page, so a caller paging an account full of buckets can ask for one
 * family of them rather than walk every page of the whole list, and AWS's two refusals of a
 * {@code bucket-region} come before the filtering too.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3ListBucketsFilterIntegrationTest {

    @Inject
    S3Service service;

    // Buckets are listed per account, so an account no other test uses holds exactly these buckets.
    private static final String ACCOUNT = "444455558888";
    /** The account a request with no credential is read against, which is where {@code S3Service} writes. */
    private static final String DEFAULT_ACCOUNT = "000000000000";
    /** Signatures are not validated in the default test profile; the account it names selects the list. */
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261116/us-east-1/s3/aws4_request";
    /** {@code X-Amz-Date} and the date segment of {@code X-Amz-Credential} are cut from the same stamp. */
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final String PREFIX = "s3-filter-" + UUID.randomUUID().toString().substring(0, 8);
    /** All three start with {@link #PREFIX} and none records a region, so they are listed in this order. */
    private static final String MATCHED_B = PREFIX + "-bz-matched";
    private static final String MATCHED_EU = PREFIX + "-eu-central-1";
    private static final String MATCHED_M = PREFIX + "-matched";
    private static final String UNMATCHED = "s3-unfiltered-" + UUID.randomUUID().toString().substring(0, 8);

    private static S3Client client(Region region) {
        return client(ACCOUNT, region);
    }

    private static S3Client client(String account, Region region) {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, region);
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
        // The us-east-1 buckets recorded no region, and ListBuckets reports them in the default one.
        try (S3Client s3 = client(Region.US_EAST_1)) {
            ListBucketsResponse us = s3.listBuckets(r -> r.bucketRegion("us-east-1"));
            assertEquals(List.of(MATCHED_B, MATCHED_M, UNMATCHED), names(us));
            assertNull(us.prefix(), "a request without a prefix has none to echo");
        }
        try (S3Client eu = client(Region.EU_CENTRAL_1)) {
            assertEquals(List.of(MATCHED_EU), names(eu.listBuckets(r -> r.bucketRegion("eu-central-1"))));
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

    /**
     * A prefix sent empty is still a prefix the caller sent: AWS echoes it back, and every name begins with
     * an empty prefix, so the list is the whole one.
     */
    @Test
    @Order(5)
    void anEmptyPrefixListsEveryBucketAndIsStillEchoed() {
        List<String> listed = given().header("Authorization", AUTH).queryParam("prefix", "")
                .when().get("/").then().statusCode(200)
                .body(containsString("<Prefix></Prefix>"))
                .extract().xmlPath().getList("ListAllMyBucketsResult.Buckets.Bucket.Name", String.class);
        assertEquals(List.of(MATCHED_B, MATCHED_EU, MATCHED_M, UNMATCHED), listed);
    }

    /**
     * A bucket stored before buckets recorded their Region has no Region of its own, and {@code bucket-region}
     * puts it in the Region ListBuckets reports for it. Without that fallback the filter would drop it from
     * every Region's list while the same request still named the default Region beside it.
     */
    @Test
    @Order(6)
    void bucketRegionFilterCountsABucketWithoutAStoredRegionAsTheDefaultRegion() {
        String legacyPrefix = "s3-filter-legacy-" + UUID.randomUUID().toString().substring(0, 8);
        String absentRegion = legacyPrefix + "-null";
        String blankRegion = legacyPrefix + "-blank";
        service.createBucket(absentRegion, null);
        service.createBucket(blankRegion, " ");
        try (S3Client us = client(DEFAULT_ACCOUNT, Region.US_EAST_1);
             S3Client eu = client(DEFAULT_ACCOUNT, Region.EU_CENTRAL_1)) {
            assertEquals(List.of(blankRegion, absentRegion),
                    names(us.listBuckets(r -> r.prefix(legacyPrefix).bucketRegion("us-east-1"))));
            assertEquals(List.of(), names(eu.listBuckets(r -> r.prefix(legacyPrefix).bucketRegion("eu-central-1"))));
        } finally {
            service.deleteBucket(absentRegion);
            service.deleteBucket(blankRegion);
        }
    }

    /**
     * AWS answers both a region it does not publish and one that is not the region the request was signed for
     * with {@code InvalidArgument}, rather than with the list that filter would have narrowed the account to.
     */
    @Test
    @Order(7)
    void bucketRegionIsRefusedWhenItIsNoRegionOrNotTheEndpoints() {
        try (S3Client s3 = client(Region.US_EAST_1)) {
            assertRefused(s3, "not-a-region", "Argument value not-a-region is not a valid AWS Region");
            assertRefused(s3, "ap-southeast-2",
                    "Requests with bucket-region specified must be made to the corresponding regional endpoint");
            given().header("Authorization", AUTH).queryParam("bucket-region", "not-a-region")
                    .when().get("/").then().statusCode(400)
                    .body(containsString("<Code>InvalidArgument</Code>"))
                    .body(containsString("Argument value not-a-region is not a valid AWS Region"))
                    .body(not(containsString("<Name>" + MATCHED_B + "</Name>")));
        }
        try (S3Client eu = client(Region.EU_CENTRAL_1)) {
            assertRefused(eu, "us-east-1",
                    "Requests with bucket-region specified must be made to the corresponding regional endpoint");
        }
    }

    private static void assertRefused(S3Client s3, String bucketRegion, String message) {
        S3Exception refused = assertThrows(S3Exception.class,
                () -> s3.listBuckets(r -> r.bucketRegion(bucketRegion)));
        assertEquals(400, refused.statusCode());
        assertEquals("InvalidArgument", refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
    }

    /**
     * A presigned request names its Region in {@code X-Amz-Credential} and sends no {@code Authorization}
     * header, so that credential, not the header, says which endpoint it was signed for. A
     * {@code bucket-region} agreeing with it lists, and one naming another Region is refused the way the
     * header form is.
     */
    @Test
    @Order(8)
    void presignedBucketRegionIsCheckedAgainstTheRegionItsCredentialNames() {
        List<String> listed = given().urlEncodingEnabled(false)
                .when().get(presignedRootQuery("eu-central-1") + "&bucket-region=eu-central-1")
                .then().statusCode(200)
                .extract().xmlPath().getList("ListAllMyBucketsResult.Buckets.Bucket.Name", String.class);
        assertEquals(List.of(MATCHED_EU), listed);

        given().urlEncodingEnabled(false)
                .when().get(presignedRootQuery("eu-central-1") + "&bucket-region=us-east-1")
                .then().statusCode(400)
                .body(containsString("<Code>InvalidArgument</Code>"))
                .body(containsString("Requests with bucket-region specified must be made to"
                        + " the corresponding regional endpoint"))
                .body(not(containsString("<Name>" + MATCHED_B + "</Name>")));
    }

    /** A presigned {@code ListBuckets} signed for {@code region}, with no bucket filter attached yet. */
    private static String presignedRootQuery(String region) {
        String amzDate = AMZ_DATE_FMT.format(Instant.now());
        String credential = ACCOUNT + "/" + amzDate.substring(0, 8) + "/" + region + "/s3/aws4_request";
        return "/?X-Amz-Algorithm=AWS4-HMAC-SHA256"
                + "&X-Amz-Credential=" + URLEncoder.encode(credential, StandardCharsets.UTF_8)
                + "&X-Amz-Date=" + amzDate
                + "&X-Amz-Expires=3600"
                + "&X-Amz-SignedHeaders=host"
                + "&X-Amz-Signature=fakesig";
    }

    @Test
    @Order(9)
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
