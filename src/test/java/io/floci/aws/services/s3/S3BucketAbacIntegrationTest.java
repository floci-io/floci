package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbacStatus;
import software.amazon.awssdk.services.s3.model.BucketAbacStatus;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.Tag;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A general purpose bucket's attribute-based access control status, which PutBucketAbac sets and GetBucketAbac reads,
 * as AWS answers them: {@code Disabled} until set, a status spelled otherwise refused, and, while it is
 * {@code Enabled}, the bucket's tags changed only by TagResource and UntagResource, PutBucketTagging and
 * DeleteBucketTagging refused with the tags left as they were.
 */
@QuarkusTest
class S3BucketAbacIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String MALFORMED =
            "The XML you provided was not well-formed or did not validate against our published schema";
    private static final String REFUSED_UNDER_ABAC = "This S3 general purpose bucket has attribute-based access "
            + "control (ABAC) enabled. To add tags to this bucket, initiate a TagResource request. To delete tags "
            + "from this bucket, initiate an UntagResource request.";

    private final String bucket = "abac-" + UUID.randomUUID().toString().substring(0, 8);
    private S3Client s3;

    @BeforeEach
    void client() {
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void deleteBucket() {
        s3.deleteBucket(request -> request.bucket(bucket));
        s3.close();
    }

    @Test
    void aBucketsAbacStatusIsDisabledUntilSetAndRoundTrips() {
        s3.createBucket(request -> request.bucket(bucket));

        assertEquals(BucketAbacStatus.DISABLED, status());
        abac("Enabled");
        assertEquals(BucketAbacStatus.ENABLED, status());
        abac("Disabled");
        assertEquals(BucketAbacStatus.DISABLED, status());
    }

    @Test
    void aStatusSpelledOtherwiseIsRefusedAndTheStatusKept() {
        s3.createBucket(request -> request.bucket(bucket));
        abac("Enabled");

        for (String status : new String[] {"enabled", "NotARealValue"}) {
            S3Exception refused = assertThrows(S3Exception.class, () -> abac(status));
            assertEquals("MalformedXML", refused.awsErrorDetails().errorCode());
            assertEquals(MALFORMED, refused.awsErrorDetails().errorMessage());
            assertEquals(400, refused.statusCode());
        }
        assertEquals(BucketAbacStatus.ENABLED, status());
    }

    /**
     * A body that is not a whole {@code AbacStatus} document holding one {@code Status} is refused, whatever
     * {@code Status} it carries, and the status kept.
     */
    @Test
    void aBodyThatIsNoWholeAbacStatusDocumentIsRefusedAndTheStatusKept() {
        s3.createBucket(request -> request.bucket(bucket));
        for (String body : new String[] {
            "<AbacStatus><Status>Enabled</Status>", "<Other><Status>Enabled</Status></Other>", "",
            "<AbacStatus><Status>Enabled</Status><Status>Disabled</Status></AbacStatus>",
            "<AbacStatus><Inner><Status>Enabled</Status></Inner></AbacStatus>",
            "<AbacStatus><Status><Value>Enabled</Value></Status></AbacStatus>",
        }) {
            given().queryParam("abac", "").contentType("application/xml").body(body)
                    .when().put("/" + bucket)
                    .then().statusCode(400)
                    .body("Error.Code", equalTo("MalformedXML"), "Error.Message", equalTo(MALFORMED));
        }
        assertEquals(BucketAbacStatus.DISABLED, status());
    }

    /** A repeated CreateBucket of a bucket the caller owns leaves the tags of a bucket under ABAC as they were. */
    @Test
    void aRepeatedCreateLeavesTheTagsOfABucketUnderAbac() {
        s3.createBucket(request -> request.bucket(bucket));
        s3.putBucketTagging(request -> request.bucket(bucket).tagging(tagging -> tagging.tagSet(tag("stage", "one"))));
        abac("Enabled");

        given().contentType("application/xml")
                .body("<CreateBucketConfiguration><Tags><Tag><Key>stage</Key><Value>two</Value></Tag></Tags>"
                        + "</CreateBucketConfiguration>")
                .when().put("/" + bucket)
                .then().statusCode(200);
        assertEquals(Map.of("stage", "one"), tags());
    }

    @Test
    void whileAbacIsEnabledOnlyTagResourceAndUntagResourceChangeTheTags() {
        s3.createBucket(request -> request.bucket(bucket));
        s3.putBucketTagging(request -> request.bucket(bucket).tagging(tagging -> tagging.tagSet(tag("stage", "one"))));
        abac("Enabled");

        S3Exception put = assertThrows(S3Exception.class, () -> s3.putBucketTagging(request -> request.bucket(bucket)
                .tagging(tagging -> tagging.tagSet(tag("stage", "two")))));
        assertEquals("BadRequest", put.awsErrorDetails().errorCode());
        assertEquals(REFUSED_UNDER_ABAC, put.awsErrorDetails().errorMessage());
        assertEquals(400, put.statusCode());
        S3Exception delete = assertThrows(S3Exception.class,
                () -> s3.deleteBucketTagging(request -> request.bucket(bucket)));
        assertEquals("BadRequest", delete.awsErrorDetails().errorCode());
        assertEquals(REFUSED_UNDER_ABAC, delete.awsErrorDetails().errorMessage());
        assertEquals(Map.of("stage", "one"), tags());

        given().header("x-amz-account-id", ACCOUNT).contentType("application/xml")
                .body("<TagResourceRequest><Tags><Tag><Key>stage</Key><Value>three</Value></Tag></Tags>"
                        + "</TagResourceRequest>")
                .when().post("/v20180820/tags/arn:aws:s3:::" + bucket)
                .then().statusCode(204);
        assertEquals(Map.of("stage", "three"), tags());

        abac("Disabled");
        s3.putBucketTagging(request -> request.bucket(bucket).tagging(tagging -> tagging.tagSet(tag("stage", "four"))));
        assertEquals(Map.of("stage", "four"), tags());
    }

    @Test
    void theAbacStatusOfNoBucketIsRefused() {
        S3Exception missing = assertThrows(S3Exception.class,
                () -> s3.getBucketAbac(request -> request.bucket(bucket)));
        assertEquals("NoSuchBucket", missing.awsErrorDetails().errorCode());
        s3.createBucket(request -> request.bucket(bucket));
    }

    private void abac(String status) {
        s3.putBucketAbac(request -> request.bucket(bucket).abacStatus(AbacStatus.builder().status(status).build()));
    }

    private BucketAbacStatus status() {
        return s3.getBucketAbac(request -> request.bucket(bucket)).abacStatus().status();
    }

    private Map<String, String> tags() {
        return s3.getBucketTagging(request -> request.bucket(bucket)).tagSet().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }
}
