package io.floci.aws.services.cloudfront;

import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RawHttpResponse;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.cloudfront.CloudFrontCustomOriginFixtures.ALL_METHODS;
import static io.floci.aws.services.cloudfront.CloudFrontCustomOriginFixtures.READ_METHODS;
import static io.floci.aws.services.cloudfront.CloudFrontCustomOriginFixtures.customOrigin;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * Distributions whose custom origin is the website endpoint of a bucket in this Floci. The endpoint's
 * name resolves to AWS or to nothing, so a request that leaves Floci cannot find the bucket.
 */
@QuarkusTest
class CloudFrontS3WebsiteOriginServingTest {

    private static final String REGION = "us-east-1";
    private static final String EXCEPT_HOST =
            CloudFrontService.MANAGED_ALL_VIEWER_EXCEPT_HOST_HEADER_ORIGIN_REQUEST_POLICY_ID;

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String bucket;
    private String otherBucket;

    @BeforeEach
    void createSites() {
        bucket = createSite("site");
        otherBucket = createSite("other");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ".s3-website-us-east-1.amazonaws.com",
            ".s3-website.us-east-1.amazonaws.com",
            ".S3-Website-us-east-1.amazonaws.com",
            ".s3-website-us-east-1.localhost"})
    void aWebsiteEndpointOriginServesTheBucketsSite(String endpoint) {
        String domain = createDistribution(bucket + endpoint, "", "http-only", EXCEPT_HOST);

        given().header("Host", domain)
                .when().get("/")
                .then().statusCode(200)
                .body(equalTo("site index"));
        given().header("Host", domain)
                .when().get("/docs/")
                .then().statusCode(200)
                .body(equalTo("site docs"));
        given().header("Host", domain)
                .when().get("/missing")
                .then().statusCode(404)
                .body(equalTo("site error"));
    }

    @Test
    void aFolderWithoutItsSlashIsRedirectedByTheWebsiteEndpoint() {
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST);

        given().header("Host", domain).redirects().follow(false)
                .when().get("/docs")
                .then().statusCode(302)
                .header("Location", equalTo("/docs/"));
    }

    @Test
    void dotSegmentsDoNotLeaveTheOriginPath() {
        String domain = createDistribution(websiteHost(bucket), "/docs", "http-only", EXCEPT_HOST);

        given().header("Host", domain).urlEncodingEnabled(false)
                .when().get("/x/../index.html")
                .then().statusCode(200)
                .body(equalTo("site docs"));
        given().header("Host", domain).urlEncodingEnabled(false)
                .when().get("/../index.html")
                .then().statusCode(200)
                .body(equalTo("site docs"));
    }

    @Test
    void aForwardedHostOfTheViewerDoesNotPickTheBucket() {
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST);

        given().header("Host", domain).header("x-forwarded-host", websiteHost(otherBucket))
                .when().get("/index.html")
                .then().statusCode(200)
                .body(equalTo("site index"));
    }

    @Test
    void aWebsiteEndpointIsNotReachedOverHttps() {
        String domain = createDistribution(websiteHost(bucket), "", "https-only", EXCEPT_HOST);

        given().header("Host", domain)
                .when().get("/")
                .then().statusCode(502);
    }

    @Test
    void forwardingTheViewerHostToAWebsiteEndpointIsABadGateway() {
        String domain = createDistribution(websiteHost(bucket), "", "http-only",
                CloudFrontService.MANAGED_ALL_VIEWER_ORIGIN_REQUEST_POLICY_ID);

        given().header("Host", domain)
                .when().get("/")
                .then().statusCode(502);
    }

    @Test
    void repeatedSlashesArePartOfTheKey() throws IOException {
        s3Service.putObject(bucket, "a//b.html", "two slashes".getBytes(StandardCharsets.UTF_8), "text/html", Map.of());
        cleanup.register(() -> s3Service.deleteObject(bucket, "a//b.html"));
        s3Service.putObject(bucket, "a/b.html", "one slash".getBytes(StandardCharsets.UTF_8), "text/html", Map.of());
        cleanup.register(() -> s3Service.deleteObject(bucket, "a/b.html"));
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST);

        // Sent as it is, because REST Assured's client collapses the slashes.
        assertThat(RawHttpResponse.exchange(RestAssured.port,
                "GET /a//b.html HTTP/1.0\r\nHost: " + domain + "\r\n\r\n").body(), equalTo("two slashes"));
        given().header("Host", domain)
                .when().get("/a/b.html")
                .then().statusCode(200)
                .body(equalTo("one slash"));
    }

    @Test
    void onlyGetAndHeadReachAWebsiteEndpoint() {
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST, ALL_METHODS);

        given().header("Host", domain)
                .when().delete("/index.html")
                .then().statusCode(405);
        given().header("Host", domain).body("replaced")
                .when().put("/index.html")
                .then().statusCode(405);
        given().header("Host", domain)
                .when().head("/index.html")
                .then().statusCode(200);
        given().header("Host", domain)
                .when().get("/index.html")
                .then().statusCode(200)
                .body(equalTo("site index"));
    }

    @Test
    void aWebSocketHandshakeIsAnsweredWithThePage() {
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST);

        given().header("Host", domain)
                .header("Connection", "Upgrade").header("Upgrade", "websocket")
                .header("Sec-WebSocket-Version", "13").header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
                .when().get("/index.html")
                .then().statusCode(200)
                .body(equalTo("site index"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tagging", "acl", "attributes", "uploads", "list-type=2"})
    void aQueryDoesNotTurnAPageIntoAnS3ApiRequest(String query) {
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST);

        given().header("Host", domain).urlEncodingEnabled(false)
                .when().get("/index.html?" + query)
                .then().statusCode(200)
                .body(equalTo("site index"));
        given().header("Host", domain).urlEncodingEnabled(false)
                .when().get("/?" + query)
                .then().statusCode(200)
                .body(equalTo("site index"));
    }

    @Test
    void headersOfTheViewerDoNotPickAnotherService() {
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST);

        given().header("Host", domain)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20270101/us-east-1/lambda/aws4_request, "
                        + "SignedHeaders=host, Signature=0")
                .when().get("/index.html")
                .then().statusCode(200)
                .body(equalTo("site index"));
        given().header("Host", domain).header("Content-Type", "application/x-amz-json-1.1")
                .when().get("/index.html")
                .then().statusCode(200)
                .body(equalTo("site index"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/health", "/_localstack/health", "/v20180820/tags/any"})
    void aPathOfAnotherServiceIsAMissingPage(String path) {
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST);

        given().header("Host", domain)
                .when().get(path)
                .then().statusCode(404)
                .body(equalTo("The specified key does not exist."));
    }

    @Test
    void aBucketWithoutAWebsiteIsNotListed() {
        s3Service.deleteBucketWebsite(bucket);
        String domain = createDistribution(websiteHost(bucket), "", "http-only", EXCEPT_HOST);

        given().header("Host", domain)
                .when().get("/")
                .then().statusCode(404)
                .body(equalTo("The specified bucket does not have a website configuration."));
        given().header("Host", domain)
                .when().get("/index.html")
                .then().statusCode(404);
    }

    @Test
    void anEndpointInARegionThatDoesNotExistIsNotServedInProcess() {
        String domain = createDistribution(bucket + ".s3-website-us-nowhere-9.localhost", "", "http-only", EXCEPT_HOST);

        given().header("Host", domain)
                .when().get("/")
                .then().statusCode(502);
    }

    @Test
    void anEndpointThatIsAnotherDistributionsAliasIsNotServedInProcess() {
        String endpoint = bucket + ".s3-website-us-east-1.localhost";
        String domain = createDistribution(endpoint, "", "http-only", EXCEPT_HOST);
        createDistribution(websiteHost(otherBucket), "", "http-only", EXCEPT_HOST, READ_METHODS, endpoint);

        given().header("Host", domain)
                .when().get("/index.html")
                .then().statusCode(502);
    }

    @Test
    void theWebsiteEndpointOfABucketThatDoesNotExistIsNotServedInProcess() {
        String domain = createDistribution("no-such-" + UUID.randomUUID() + ".s3-website-us-east-1.localhost",
                "", "http-only", EXCEPT_HOST);

        given().header("Host", domain)
                .when().get("/")
                .then().statusCode(502);
    }

    private static String websiteHost(String bucket) {
        return bucket + ".s3-website-us-east-1.amazonaws.com";
    }

    private String createSite(String name) {
        String site = name + "-" + UUID.randomUUID().toString().substring(0, 8);
        s3Service.createBucket(site, REGION);
        cleanup.register(() -> s3Service.deleteBucket(site));
        for (Map.Entry<String, String> page : Map.of(
                "index.html", name + " index",
                "docs/index.html", name + " docs",
                "error.html", name + " error").entrySet()) {
            s3Service.putObject(site, page.getKey(), page.getValue().getBytes(StandardCharsets.UTF_8),
                    "text/html", Map.of());
            cleanup.register(() -> s3Service.deleteObject(site, page.getKey()));
        }
        s3Service.putBucketWebsite(site, new WebsiteConfiguration("index.html", "error.html"));
        s3Service.deletePublicAccessBlock(site);
        s3Service.putBucketPolicy("s3:PutBucketPolicy", site, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                 "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}]}""".formatted(site));
        return site;
    }

    /** Creates the distribution and returns its domain name. */
    private String createDistribution(String originDomain, String originPath, String protocolPolicy,
                                      String originRequestPolicyId) {
        return createDistribution(originDomain, originPath, protocolPolicy, originRequestPolicyId, READ_METHODS);
    }

    private String createDistribution(String originDomain, String originPath, String protocolPolicy,
                                      String originRequestPolicyId, List<String> allowedMethods, String... aliases) {
        return CloudFrontCustomOriginFixtures.createDistribution(cloudFrontService, cleanup,
                customOrigin(originDomain, originPath, 80, 443, protocolPolicy),
                originRequestPolicyId, allowedMethods, aliases).getDomainName();
    }
}
