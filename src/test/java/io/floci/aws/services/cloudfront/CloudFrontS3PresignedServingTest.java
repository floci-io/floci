package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.s3.S3PresignRelay;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.S3SigV4aRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4FamilyHttpSigner.AuthLocation;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CACHING_DISABLED;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CACHING_OPTIMIZED;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CONTENT_TYPE;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.bucket;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.distribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.flociEndpoint;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.pathAndQuery;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.presign;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.presignPut;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.toDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.toHost;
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
        // A bare bucket name: Floci accepts it for reads, but it is no host S3 can verify a presign against.
        Distribution distribution = distribution(cloudFrontService, s3Service, bucket, bucket, CACHING_DISABLED,
                ALL_VIEWER_EXCEPT_HOST_HEADER, null);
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
        PresignedRequest presigned = presignPut(
                URI.create("http://s3." + CloudFrontPresignedS3Fixtures.REGION + ".amazonaws.com"),
                bucket, "uploads/web.png", body.length);
        assertEquals(bucket + ".s3." + CloudFrontPresignedS3Fixtures.REGION + ".amazonaws.com",
                presigned.url().getHost());

        putTo(distribution, presigned, body).then().statusCode(200);
        assertObject(bucket, "uploads/web.png", "uploaded");
    }

    @Test
    void presignedRequestsSignedForFlocisOwnHostAreServedThroughTheDistribution() {
        // What a client of Floci signs, a Lambda included: Floci's own host for the bucket, not AWS's.
        String bucket = bucket("floci-host");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest put = presignPut(flociEndpoint(), bucket, "uploads/floci.png", body.length);
        assertEquals(bucket + ".localhost.floci.io", put.url().getHost());

        putTo(distribution, put, body).then().statusCode(200);
        assertObject(bucket, "uploads/floci.png", "uploaded");

        PresignedRequest get = presign(flociEndpoint(), presigner -> presigner.presignGetObject(request -> request
                .signatureDuration(Duration.ofMinutes(15))
                .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key("uploads/floci.png").build())));
        toDistribution(distribution, get)
        .when()
            .get(pathAndQuery(get))
        .then()
            .statusCode(200)
            .body(equalTo("uploaded"));
        toDistribution(distribution, get)
        .when()
            .get(withTamperedSignature(get))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void presignedPutSignedForFlocisHostOnAMappedPortIsServedThroughTheDistribution() {
        // A container's port mapped to another one on the host, as Testcontainers does: the client signs for the
        // host's port, the one it also reaches the distribution on, while Floci listens on its own.
        String bucket = bucket("floci-host-mapped");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        int mappedPort = RestAssured.port + 1;
        PresignedRequest presigned = presignPut(URI.create("http://localhost.floci.io:" + mappedPort),
                bucket, "uploads/mapped.png", body.length);

        // A viewer that names no port cannot add one through the relay's port header, which the behavior forwards.
        toDistribution(distribution, presigned).header(S3PresignRelay.VIEWER_PORT_HEADER, Integer.toString(mappedPort))
                .contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertNoObject(bucket, "uploads/mapped.png");

        toHost(distribution.getDomainName() + ":" + mappedPort, presigned).contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(200);
        assertObject(bucket, "uploads/mapped.png", "uploaded");
    }

    @Test
    void sigV4aPresignSignedForFlocisRegionalHostIsServedThroughTheDistribution() throws Exception {
        // A SigV4A scope has no region; the region set's one region is the one in the host.
        String bucket = bucket("floci-host-sigv4a");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        s3Service.putObject(bucket, "uploads/a.png", "readable".getBytes(StandardCharsets.UTF_8), CONTENT_TYPE,
                Map.of());
        URI url = URI.create("http://" + bucket + ".s3." + CloudFrontPresignedS3Fixtures.REGION
                + ".localhost.floci.io:" + RestAssured.port + "/uploads/a.png");
        String query = S3SigV4aRequestSigner.signedAs("test", "test")
                .forRegions(CloudFrontPresignedS3Fixtures.REGION).presignedQuery("GET", url, 900);

        given()
            .urlEncodingEnabled(false)
            .header("Host", distribution.getDomainName())
        .when()
            .get("/uploads/a.png?" + query)
        .then()
            .statusCode(200)
            .body(equalTo("readable"));
    }

    @Test
    void presignedPutSignedForFlocisHostOfAnotherBucketIsRefused() {
        // Passes on main too: it pins that only the origin's own bucket is tried.
        String bucket = bucket("floci-host-origin");
        String other = bucket("floci-host-other");
        s3Service.createBucket(other, CloudFrontPresignedS3Fixtures.REGION);
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(flociEndpoint(), other, "uploads/other.png", body.length);

        putTo(distribution, presigned, body)
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertNoObject(bucket, "uploads/other.png");
        assertNoObject(other, "uploads/other.png");
    }

    @Test
    void presignSignedForFlocisHostIsRefusedUnderTheBucketsAwsHostOutsideADistribution() {
        // Passes on main too: it pins that the other hosts are tried only for a distribution's relay.
        String bucket = bucket("floci-host-direct");
        s3Service.createBucket(bucket, CloudFrontPresignedS3Fixtures.REGION);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = presignPut(flociEndpoint(), bucket, "uploads/direct.png", body.length);

        String awsHost = bucket + ".s3." + CloudFrontPresignedS3Fixtures.REGION + ".amazonaws.com";
        toHost(awsHost, presigned).contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        // Nor does a viewer get them by sending the relay's header itself.
        toHost(awsHost, presigned).header(S3PresignRelay.HEADER, "forged").contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(presigned))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
        assertNoObject(bucket, "uploads/direct.png");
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
    void viewerAuthorizationHeaderNamesTheServiceOfTheOrigin() throws Exception {
        String bucket = bucket("viewersigned");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        s3Service.putObject(bucket, "page.html", "page".getBytes(StandardCharsets.UTF_8), "text/html", Map.of());
        URI viewed = URI.create("http://" + distribution.getDomainName() + "/page.html");

        given()
            .header("Host", distribution.getDomainName())
            .headers(AwsRequestSigner.signedAs("test", "test", "s3").headersFor("GET", viewed, Map.of(), new byte[0]))
        .when()
            .get("/page.html")
        .then()
            .statusCode(200)
            .body(equalTo("page"));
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
