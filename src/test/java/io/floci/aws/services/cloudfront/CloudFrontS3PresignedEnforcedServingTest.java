package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CONTENT_TYPE;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.bucket;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.pathAndQuery;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.presignPut;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.toDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.uploadDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.withTamperedSignature;
import static io.floci.aws.services.cloudfront.CloudFrontS3PresignedServingTest.presignGet;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With S3 authentication enforced, S3 verifies the presigned request the distribution forwards and
 * authorizes it as the signer, so a presigned upload to a private bucket lands and a presigned read of
 * it is served, while a tampered read is refused.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class CloudFrontS3PresignedEnforcedServingTest {

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @Test
    void presignedRequestsThroughTheDistributionAreAuthorizedAsTheSigner() {
        String bucket = bucket("enforced");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest put = presignPut(bucket, "uploads/a.png", body.length);

        toDistribution(distribution, put).contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(put))
        .then()
            .statusCode(200);
        assertEquals("uploaded", new String(s3Service.getObject(bucket, "uploads/a.png").getData(),
                StandardCharsets.UTF_8));

        s3Service.putObject(bucket, "uploads/b.png", "private".getBytes(StandardCharsets.UTF_8), CONTENT_TYPE,
                Map.of());
        PresignedRequest get = presignGet(bucket, "uploads/b.png");
        toDistribution(distribution, get)
        .when()
            .get(pathAndQuery(get))
        .then()
            .statusCode(200)
            .body(equalTo("private"));
        toDistribution(distribution, get)
        .when()
            .get(withTamperedSignature(get))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }
}
