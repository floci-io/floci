package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4FamilyHttpSigner.AuthLocation;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CACHING_DISABLED;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CACHING_OPTIMIZED;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CONTENT_TYPE;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.distribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.pathAndQuery;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.presign;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.presignPut;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.toDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.uploadDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.withTamperedSignature;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A presigned S3 request sent to a distribution whose behavior forwards the query string reaches the S3
 * origin, which verifies the signature against its own host, as on AWS: the client signs for
 * {@code <bucket>.s3.<region>.amazonaws.com} and sends the request to the distribution. Signature
 * validation is on, so the viewer request also has to get past the SigV4 filter, and S3 checks every
 * presigned signature. The refusals mirror what AWS answered for the same requests on 2026-12-06.
 */
@QuarkusTest
@TestProfile(ValidateSignaturesProfile.class)
class CloudFrontS3PresignedServingTest {

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @Test
    void presignedPutThroughTheDistributionLandsInTheBucketOnce() {
        String bucket = bucket("put");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/a.png", body.length);

        putTo(distribution, presigned, body).then().statusCode(200);
        assertObject(bucket, "uploads/a.png", "uploaded");

        putTo(distribution, presigned, body).then().statusCode(412);
    }

    @Test
    void browserPresignedPutGetsTheBucketCorsHeadersOnTheResponse() {
        String bucket = bucket("browser");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/browser.png", body.length);

        // A browser only hands the response to the page when the PUT itself, not just the preflight,
        // carries the bucket's CORS headers.
        toDistribution(distribution, presigned).header("Origin", "https://app.example")
                .contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(200)
            .header("Access-Control-Allow-Origin", "*");
        assertObject(bucket, "uploads/browser.png", "uploaded");
    }

    @Test
    void presignedPutWithAContentTypeItWasNotSignedForIsRefused() {
        String bucket = bucket("type");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/b.png", body.length);

        toDistribution(distribution, presigned).contentType("image/jpeg").body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertNoObject(bucket, "uploads/b.png");
    }

    @Test
    void presignedPutWithABodyLongerThanTheSignedLengthIsRefused() {
        String bucket = bucket("long");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        PresignedRequest presigned = presignPut(bucket, "uploads/c.png", 4);

        putTo(distribution, presigned, "longer than four".getBytes(StandardCharsets.UTF_8))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertNoObject(bucket, "uploads/c.png");
    }

    @Test
    void presignedPutWithoutTheSignedIfNoneMatchIsRefused() {
        String bucket = bucket("inm");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/d.png", body.length);

        toDistribution(distribution, presigned, "If-None-Match")
                .contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertNoObject(bucket, "uploads/d.png");
    }

    @Test
    void presignedPutToAnotherKeyIsRefused() {
        String bucket = bucket("key");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/e.png", body.length);

        toDistribution(distribution, presigned).contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned).replace("/uploads/e.png?", "/uploads/other.png?"))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertNoObject(bucket, "uploads/other.png");
    }

    @Test
    void expiredPresignedPutIsRefused() {
        String bucket = bucket("expired");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        // Signed an hour ago for one minute, so the URL is already expired when it is sent.
        SdkHttpRequest signed = AwsV4HttpSigner.create().sign(request -> request
                .identity(AwsCredentialsIdentity.create("test", "test"))
                .request(SdkHttpFullRequest.builder()
                        .method(SdkHttpMethod.PUT)
                        .uri(URI.create("http://" + bucket + ".s3." + CloudFrontPresignedS3Fixtures.REGION
                                + ".amazonaws.com/uploads/f.png"))
                        .build())
                .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, "s3")
                .putProperty(AwsV4HttpSigner.REGION_NAME, CloudFrontPresignedS3Fixtures.REGION)
                .putProperty(AwsV4HttpSigner.PAYLOAD_SIGNING_ENABLED, false)
                .putProperty(AwsV4HttpSigner.NORMALIZE_PATH, false)
                .putProperty(AwsV4HttpSigner.DOUBLE_URL_ENCODE, false)
                .putProperty(AwsV4HttpSigner.AUTH_LOCATION, AuthLocation.QUERY_STRING)
                .putProperty(AwsV4HttpSigner.EXPIRATION_DURATION, Duration.ofMinutes(1))
                .putProperty(HttpSigner.SIGNING_CLOCK,
                        Clock.fixed(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC))).request();

        given()
            .urlEncodingEnabled(false)
            .header("Host", distribution.getDomainName())
            .contentType(CONTENT_TYPE)
            .body("uploaded".getBytes(StandardCharsets.UTF_8))
        .when()
            .put(signed.encodedPath() + "?" + signed.encodedQueryParameters().orElseThrow())
        .then()
            .statusCode(403)
            .body(containsString("<Code>AccessDenied</Code>"));
        assertNoObject(bucket, "uploads/f.png");
    }

    @Test
    void unsignedPutThroughTheDistributionIsStillRefused() {
        // Pins behavior that predates this change: an unsigned write to an S3 origin was refused before.
        String bucket = bucket("unsigned");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);

        given()
            .header("Host", distribution.getDomainName())
            .contentType(CONTENT_TYPE)
            .body("unsigned".getBytes(StandardCharsets.UTF_8))
        .when()
            .put("/uploads/g.png")
        .then()
            .statusCode(403);
        assertNoObject(bucket, "uploads/g.png");
    }

    @Test
    void forwardedHostHintCannotMoveAPresignedPutToAnotherBucket() {
        String bucket = bucket("xfh");
        String decoy = bucket("decoy");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        s3Service.createBucket(decoy, CloudFrontPresignedS3Fixtures.REGION);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/xfh.png", body.length);

        // AllViewerExceptHostHeader forwards X-Forwarded-Host. S3 on AWS routes on Host alone.
        toDistribution(distribution, presigned)
                .header("X-Forwarded-Host", decoy + ".s3." + CloudFrontPresignedS3Fixtures.REGION + ".amazonaws.com")
                .contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(200);
        assertObject(bucket, "uploads/xfh.png", "uploaded");
        assertNoObject(decoy, "uploads/xfh.png");
    }

    @Test
    void writeWithAnIncompletePresignIsRefusedAsUnsigned() {
        // Pins behavior main already has, so this change cannot regress it.
        String bucket = bucket("partial");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        PresignedRequest presigned = presignPut(bucket, "uploads/partial.png", 8);
        String blankSignature = pathAndQuery(presigned).replaceAll("X-Amz-Signature=[0-9a-f]+", "X-Amz-Signature=");

        for (String target : List.of("/uploads/partial.png?X-Amz-Date=20261207T000000Z", blankSignature)) {
            given()
                .urlEncodingEnabled(false)
                .header("Host", distribution.getDomainName())
                .contentType(CONTENT_TYPE)
                .body("unsigned".getBytes(StandardCharsets.UTF_8))
            .when()
                .put(target)
            .then()
                .statusCode(403);
        }
        assertNoObject(bucket, "uploads/partial.png");
    }

    @Test
    void presignedPutToAnS3OriginWithoutARestEndpointIsRefused() {
        String bucket = bucket("bare");
        s3Service.createBucket(bucket, CloudFrontPresignedS3Fixtures.REGION);
        Origin origin = new Origin();
        origin.setId("bare");
        // A bare bucket name: Floci accepts it for reads, but it is no host S3 can verify a presign against.
        origin.setDomainName(bucket);
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("bare");
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setAllowedMethods(CloudFrontPresignedS3Fixtures.ALL_METHODS);
        behavior.setCachedMethods(List.of("GET", "HEAD"));
        behavior.setCachePolicyId(CACHING_DISABLED);
        behavior.setOriginRequestPolicyId(CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER);
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setOrigins(List.of(origin));
        config.setDefaultCacheBehavior(behavior);
        Distribution created = new Distribution();
        created.setConfig(config);
        Distribution distribution = cloudFrontService.createDistribution(created, Map.of());
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/bare.png", body.length);

        putTo(distribution, presigned, body).then().statusCode(502);
        assertNoObject(bucket, "uploads/bare.png");
    }

    @Test
    void presignedPutToABucketWhoseNameLooksLikeAWebsiteEndpointLands() {
        // A bucket name with dots is a valid origin; the SDK signs it virtual-hosted only over HTTP.
        String bucket = "assets.s3-website-" + Long.toString(System.nanoTime(), 36);
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned;
        try (S3Presigner presigner = S3Presigner.builder()
                .region(Region.of(CloudFrontPresignedS3Fixtures.REGION))
                .endpointOverride(URI.create("http://s3." + CloudFrontPresignedS3Fixtures.REGION + ".amazonaws.com"))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build()) {
            presigned = presigner.presignPutObject(request -> request
                    .signatureDuration(Duration.ofMinutes(15))
                    .putObjectRequest(PutObjectRequest.builder().bucket(bucket).key("uploads/web.png")
                            .contentType(CONTENT_TYPE).contentLength((long) body.length).ifNoneMatch("*").build()));
        }
        assertEquals(bucket + ".s3." + CloudFrontPresignedS3Fixtures.REGION + ".amazonaws.com",
                presigned.url().getHost());

        putTo(distribution, presigned, body).then().statusCode(200);
        assertObject(bucket, "uploads/web.png", "uploaded");
    }

    @Test
    void viewerAuthorizationHeaderIsStillVerified() {
        // Pins behavior main already has, so this change cannot regress it.
        String bucket = bucket("viewerauth");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        s3Service.putObject(bucket, "page.html", "page".getBytes(StandardCharsets.UTF_8), "text/html", Map.of());

        given()
            .header("Host", distribution.getDomainName())
        .when()
            .get("/page.html")
        .then()
            .statusCode(200);
        // The in-process origin's OAC no-override reads take their principal from this header, so a
        // signature that does not verify is refused before any origin sees it.
        given()
            .header("Host", distribution.getDomainName())
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260730/us-east-1/s3/aws4_request, "
                    + "SignedHeaders=host;x-amz-date, Signature=abc123")
            .header("X-Amz-Date", "20260730T000000Z")
        .when()
            .get("/page.html")
        .then()
            .statusCode(403);
    }

    @Test
    void presignedPutIsRefusedWhenTheBehaviorDoesNotForwardTheQueryString() {
        // Pins behavior main already has, so this change cannot regress it.
        String bucket = bucket("noquery");
        Distribution distribution = distribution(cloudFrontService, s3Service, bucket, CACHING_OPTIMIZED, null, null);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/h.png", body.length);

        putTo(distribution, presigned, body).then().statusCode(403);
        assertNoObject(bucket, "uploads/h.png");
    }

    @Test
    void presignedPutIsRefusedWhenTheBehaviorForwardsTheViewerHost() {
        String bucket = bucket("host");
        Distribution distribution = distribution(cloudFrontService, s3Service, bucket, CACHING_DISABLED, ALL_VIEWER, null);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(bucket, "uploads/i.png", body.length);

        putTo(distribution, presigned, body).then().statusCode(502);
        assertNoObject(bucket, "uploads/i.png");
    }

    @Test
    void presignedPutUnderAnOriginPathLandsUnderThatPrefix() {
        String bucket = bucket("prefix");
        Distribution distribution = distribution(cloudFrontService, s3Service, bucket, CACHING_DISABLED,
                CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER, "/tenant");
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        // The client signs for the key the origin receives: the origin path, then the viewer's path.
        PresignedRequest presigned = presignPut(bucket, "tenant/uploads/j.png", body.length);

        toDistribution(distribution, presigned).contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned).substring("/tenant".length()))
        .then()
            .statusCode(200);
        assertObject(bucket, "tenant/uploads/j.png", "uploaded");
        assertNoObject(bucket, "uploads/j.png");
    }

    @Test
    void presignedDeleteThroughTheDistributionRemovesTheObject() {
        String bucket = bucket("delete");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        s3Service.putObject(bucket, "uploads/k.png", "doomed".getBytes(StandardCharsets.UTF_8), CONTENT_TYPE, Map.of());
        PresignedRequest presigned = presign(presigner -> presigner.presignDeleteObject(request -> request
                .signatureDuration(Duration.ofMinutes(15))
                .deleteObjectRequest(DeleteObjectRequest.builder().bucket(bucket).key("uploads/k.png").build())));

        toDistribution(distribution, presigned)
        .when()
            .delete(pathAndQuery(presigned))
        .then()
            .statusCode(204);
        assertNoObject(bucket, "uploads/k.png");
    }

    @Test
    void presignedMultipartUploadStartThroughTheDistributionIsAnswered() {
        String bucket = bucket("post");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        PresignedRequest presigned = presign(presigner -> presigner.presignCreateMultipartUpload(request -> request
                .signatureDuration(Duration.ofMinutes(15))
                .createMultipartUploadRequest(CreateMultipartUploadRequest.builder()
                        .bucket(bucket).key("uploads/l.png").build())));

        toDistribution(distribution, presigned)
        .when()
            .post(pathAndQuery(presigned))
        .then()
            .statusCode(200)
            .body(containsString("<UploadId>"));
    }

    @Test
    void presignedGetThroughTheDistributionIsVerifiedByS3() {
        String bucket = bucket("get");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        s3Service.putObject(bucket, "uploads/m.png", "readable".getBytes(StandardCharsets.UTF_8), CONTENT_TYPE, Map.of());
        PresignedRequest presigned = presignGet(bucket, "uploads/m.png");

        toDistribution(distribution, presigned)
        .when()
            .get(pathAndQuery(presigned))
        .then()
            .statusCode(200)
            .body(equalTo("readable"));

        toDistribution(distribution, presigned)
            .header("Range", "bytes=0-3")
        .when()
            .get(pathAndQuery(presigned))
        .then()
            .statusCode(206)
            .body(equalTo("read"));

        toDistribution(distribution, presigned)
        .when()
            .get(withTamperedSignature(presigned))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void preflightForAPresignedUrlIsAnsweredFromTheBucketCors() {
        String bucket = bucket("cors");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        PresignedRequest presigned = presignPut(bucket, "uploads/n.png", 4);

        given()
            .urlEncodingEnabled(false)
            .header("Host", distribution.getDomainName())
            .header("Origin", "https://app.example")
            .header("Access-Control-Request-Method", "PUT")
            .header("Access-Control-Request-Headers", "content-type,if-none-match")
        .when()
            .options(pathAndQuery(presigned))
        .then()
            .statusCode(200)
            .header("Access-Control-Allow-Origin", equalTo("*"));
    }

    private static String bucket(String purpose) {
        return "cf-presigned-" + purpose + "-" + Long.toString(System.nanoTime(), 36);
    }

    private static Response putTo(Distribution distribution, PresignedRequest presigned,
                                 byte[] body) {
        return toDistribution(distribution, presigned).contentType(CONTENT_TYPE).body(body)
                .when().put(pathAndQuery(presigned));
    }

    static PresignedRequest presignGet(String bucket, String key) {
        return presign(presigner -> presigner.presignGetObject(request -> request
                .signatureDuration(Duration.ofMinutes(15))
                .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key(key).build())));
    }

    static void assertObject(String bucket, String key, String content) {
        given().when().get("/" + bucket + "/" + key).then().statusCode(200).body(equalTo(content));
    }

    static void assertNoObject(String bucket, String key) {
        given().when().head("/" + bucket + "/" + key).then().statusCode(404);
    }
}
