package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.s3.S3Service;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;

import java.nio.charset.StandardCharsets;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CONTENT_TYPE;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.pathAndQuery;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.presignPut;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.toDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.uploadDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontS3PresignedServingTest.assertNoObject;
import static io.floci.aws.services.cloudfront.CloudFrontS3PresignedServingTest.assertObject;
import static io.restassured.RestAssured.given;

/**
 * The common local setup, with neither signature validation nor S3 authentication on: a presigned
 * upload through the distribution lands in the bucket, as it does when sent to the bucket directly.
 */
@QuarkusTest
class CloudFrontS3PresignedDefaultServingTest {

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @Test
    void presignedPutThroughTheDistributionLandsInTheBucket() {
        String bucket = "cf-presigned-default-" + Long.toString(System.nanoTime(), 36);
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/a.png", body.length);

        toDistribution(distribution, presigned).contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(200);
        assertObject(bucket, "uploads/a.png", "uploaded");
    }

    @Test
    void writeWithAnIncompletePresignIsRefusedAsUnsigned() {
        // Pins behavior main already has, so this change cannot regress it.
        // S3 reads a lone X-Amz-Date as no presign at all, so this is an unsigned write.
        String bucket = "cf-presigned-partial-" + Long.toString(System.nanoTime(), 36);
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);

        given()
            .urlEncodingEnabled(false)
            .header("Host", distribution.getDomainName())
            .contentType(CONTENT_TYPE)
            .body("unsigned".getBytes(StandardCharsets.UTF_8))
        .when()
            .put("/uploads/partial.png?X-Amz-Date=20261207T000000Z")
        .then()
            .statusCode(403);
        assertNoObject(bucket, "uploads/partial.png");
    }
}
