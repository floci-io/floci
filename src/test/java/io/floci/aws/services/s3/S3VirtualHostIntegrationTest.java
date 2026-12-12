package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.floci.aws.testing.LocaleTestSupport.withTurkishLocale;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Integration tests for virtual-hosted-style S3 requests.
 * Bucket name is sent via the Host header instead of the path.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3VirtualHostIntegrationTest {

    private static final String BUCKET = "vhost-bucket";
    private static final String HOST = BUCKET + ".localhost";

    private static final String REGION_BUCKET = "vhost-region-bucket";
    private static final String REGION_HOST = REGION_BUCKET + ".s3.us-east-1.localhost";

    @Test
    @Order(1)
    void createBucketViaVirtualHost() {
        given()
            .header("Host", HOST)
        .when()
            .put("/")
        .then()
            .statusCode(200)
            .header("Location", equalTo("/" + BUCKET));
    }

    @ParameterizedTest
    @ValueSource(strings = {"S3-FIPS.us-east-1.LOCALHOST.FLOCI.IO", "S3-FIPS.dualstack.us-east-1.example.test"})
    @ResourceLock(Resources.LOCALE)
    void createBucketViaFipsHostUnderTurkishLocale(String endpoint) {
        String bucket = "vhost-fips-" + UUID.randomUUID();
        try {
            withTurkishLocale(() -> given().header("Host", bucket + "." + endpoint)
                    .when().put("/")
                    .then().statusCode(200).header("Location", equalTo("/" + bucket)));
        } finally {
            given().delete("/" + bucket);
        }
    }

    @Test
    @Order(2)
    void headBucketViaVirtualHost() {
        given()
            .header("Host", HOST)
        .when()
            .head("/")
        .then()
            .statusCode(200)
            .header("x-amz-bucket-region", notNullValue());
    }

    @Test
    @Order(3)
    void putObjectViaVirtualHost() {
        given()
            .header("Host", HOST)
            .contentType("text/plain")
            .header("x-amz-meta-source", "virtual-host-test")
            .body("virtual hosted content")
        .when()
            .put("/hello.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue());
    }

    @Test
    @Order(4)
    void getObjectViaVirtualHost() {
        given()
            .header("Host", HOST)
        .when()
            .get("/hello.txt")
        .then()
            .statusCode(200)
            .header("x-amz-meta-source", equalTo("virtual-host-test"))
            .body(equalTo("virtual hosted content"));
    }

    @Test
    @Order(5)
    void headObjectViaVirtualHost() {
        given()
            .header("Host", HOST)
        .when()
            .head("/hello.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue())
            .header("Content-Length", notNullValue());
    }

    @Test
    @Order(6)
    void putObjectWithNestedKeyViaVirtualHost() {
        given()
            .header("Host", HOST)
            .contentType("application/json")
            .body("{\"nested\": true}")
        .when()
            .put("/path/to/nested.json")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(7)
    void listObjectsViaVirtualHost() {
        given()
            .header("Host", HOST)
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body(containsString("hello.txt"))
            .body(containsString("path/to/nested.json"));
    }

    @Test
    @Order(8)
    void listObjectsWithPrefixViaVirtualHost() {
        given()
            .header("Host", HOST)
            .queryParam("prefix", "path/")
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body(containsString("path/to/nested.json"))
            .body(not(containsString("hello.txt")));
    }

    @Test
    @Order(9)
    void copyObjectViaVirtualHost() {
        given()
            .header("Host", HOST)
            .header("x-amz-copy-source", "/" + BUCKET + "/hello.txt")
        .when()
            .put("/hello-copy.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
            .header("Host", HOST)
        .when()
            .get("/hello-copy.txt")
        .then()
            .statusCode(200)
            .body(equalTo("virtual hosted content"));
    }

    @Test
    @Order(10)
    void deleteObjectViaVirtualHost() {
        given()
            .header("Host", HOST)
        .when()
            .delete("/hello-copy.txt")
        .then()
            .statusCode(204);

        given()
            .header("Host", HOST)
        .when()
            .get("/hello-copy.txt")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(11)
    void getObjectNotFoundViaVirtualHost() {
        given()
            .header("Host", HOST)
        .when()
            .get("/nonexistent.txt")
        .then()
            .statusCode(404)
            .body(containsString("NoSuchKey"));
    }

    @Test
    @Order(12)
    void pathStyleAndVirtualHostSeeTheSameData() {
        // Object created via virtual-host should be visible via path-style
        given()
        .when()
            .get("/" + BUCKET + "/hello.txt")
        .then()
            .statusCode(200)
            .body(equalTo("virtual hosted content"));
    }

    @Test
    @Order(13)
    void headBucketReturns404ForMissingRegionQualifiedHost() {
        given()
            .header("Host", REGION_HOST)
        .when()
            .head("/")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(14)
    void createBucketViaRegionQualifiedVirtualHost() {
        given()
            .header("Host", REGION_HOST)
        .when()
            .put("/")
        .then()
            .statusCode(200)
            .header("Location", equalTo("/" + REGION_BUCKET));
    }

    @Test
    @Order(15)
    void headBucketViaRegionQualifiedVirtualHost() {
        given()
            .header("Host", REGION_HOST)
        .when()
            .head("/")
        .then()
            .statusCode(200)
            .header("x-amz-bucket-region", notNullValue());
    }

    @Test
    @Order(16)
    void putAndGetObjectViaRegionQualifiedVirtualHost() {
        given()
            .header("Host", REGION_HOST)
            .contentType("text/plain")
            .body("region-qualified content")
        .when()
            .put("/region.txt")
        .then()
            .statusCode(200);

        given()
            .header("Host", REGION_HOST)
        .when()
            .get("/region.txt")
        .then()
            .statusCode(200)
            .body(equalTo("region-qualified content"));
    }

    @Test
    @Order(17)
    void listBucketsViaLocalStackS3ServiceHost() {
        given()
            .header("Host", "s3.localhost.localstack.cloud")
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body(containsString("ListAllMyBucketsResult"))
            .body(containsString(BUCKET));
    }

    @Test
    @Order(18)
    void listBucketsViaFlociS3ServiceHost() {
        given()
            .header("Host", "s3.localhost.floci.io")
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body(containsString("ListAllMyBucketsResult"))
            .body(containsString(BUCKET));
    }

    @Test
    @Order(19)
    void objectKeyStartingWithCloudFrontPrefixRemainsReachable() {
        given()
            .header("Host", HOST)
            .contentType("text/plain")
            .body("ordinary s3 object")
        .when()
            .put("/_cloudfront/file.txt")
        .then()
            .statusCode(200);

        given()
            .header("Host", HOST)
        .when()
            .get("/_cloudfront/file.txt")
        .then()
            .statusCode(200)
            .body(equalTo("ordinary s3 object"));

        given().header("Host", HOST).delete("/_cloudfront/file.txt")
                .then().statusCode(204);
    }

    @Test
    @Order(20)
    void createMultipartUploadViaVirtualHost() {
        String key = "virtual-multipart.zip";
        Response response = given()
            .header("Host", HOST)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260912/us-east-1/s3/aws4_request, Signature=fake")
            .contentType("application/x-www-form-urlencoded")
            .queryParam("uploads", "")
        .when()
            .post("/" + key)
        .then()
            .statusCode(200)
            .body(containsString("<Bucket>" + BUCKET + "</Bucket>"))
            .body(containsString("<Key>" + key + "</Key>"))
            .extract().response();

        String uploadId = response.xmlPath().getString("InitiateMultipartUploadResult.UploadId");
        given()
            .header("Host", HOST)
            .queryParam("uploadId", uploadId)
        .when()
            .delete("/" + key)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(21)
    void putObjectViaVirtualHostWithXForwardedHost() {
        String hashKey = "30388849b0eaef3dfba3aa83849d28987be6fb7920bdbf3233bdc8e966f73870.json";
        String content = "{\"asset\":\"cdk-template-data\"}";

        // Simulate request through Traefik/reverse proxy rewriting Host to floci:4566
        // and forwarding the client's virtual-hosted Host in X-Forwarded-Host
        given()
            .header("Host", "floci:4566")
            .header("X-Forwarded-Host", HOST)
            .contentType("application/json")
            .body(content)
        .when()
            .put("/" + hashKey)
        .then()
            .statusCode(200);

        // Verify object was stored in vhost-bucket
        given()
            .header("Host", HOST)
        .when()
            .get("/" + hashKey)
        .then()
            .statusCode(200)
            .body(equalTo(content));

        // Verify hashKey was NOT created as a bucket
        given()
            .header("Host", "localhost:4566")
        .when()
            .head("/" + hashKey)
        .then()
            .statusCode(404);

        // Clean up object
        given().header("Host", HOST).delete("/" + hashKey)
                .then().statusCode(204);
    }

    @Test
    @Order(22)
    void createMultipartUploadViaVirtualHostWithXForwardedHost() {
        String key = "multipart-xfh.zip";
        Response response = given()
            .header("Host", "floci:4566")
            .header("X-Forwarded-Host", HOST)
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260914/us-east-1/s3/aws4_request, Signature=fake")
            .contentType("application/x-www-form-urlencoded")
            .queryParam("uploads", "")
        .when()
            .post("/" + key)
        .then()
            .statusCode(200)
            .body(containsString("<Bucket>" + BUCKET + "</Bucket>"))
            .body(containsString("<Key>" + key + "</Key>"))
            .extract().response();

        String uploadId = response.xmlPath().getString("InitiateMultipartUploadResult.UploadId");
        given()
            .header("Host", HOST)
            .queryParam("uploadId", uploadId)
        .when()
            .delete("/" + key)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(25)
    void cleanupAndDeleteBucket() {
        given().header("Host", HOST).delete("/hello.txt");
        given().header("Host", HOST).delete("/path/to/nested.json");

        given()
            .header("Host", HOST)
        .when()
            .delete("/")
        .then()
            .statusCode(204);

        given().header("Host", REGION_HOST).delete("/region.txt");
        given()
            .header("Host", REGION_HOST)
        .when()
            .delete("/")
        .then()
            .statusCode(204);
    }

    // A key may contain the bucket's own name as a path segment, for example
    // "archive/<bucket>/...". The raw request path of a virtual-hosted request is the key
    // alone, so the "/<bucket>/" inside it is part of the key and not the path-style bucket
    // prefix.
    @Test
    @Order(90)
    void keyContainingTheBucketNameAsASegmentIsStoredWhole() {
        // Its own bucket: the shared one is deleted by an earlier ordered test, and a 404 on
        // the PUT below would fail this test without saying anything about keys.
        String segmentBucket = "vhost-key-segment";
        String segmentHost = segmentBucket + ".localhost";
        given().header("Host", segmentHost).when().put("/").then().statusCode(200);

        String key = "archive/" + segmentBucket + "/.sentinel";
        given()
            .header("Host", segmentHost)
            .contentType("text/plain")
            .body("sentinel")
        .when()
            .put("/" + key)
        .then()
            .statusCode(200);

        given()
            .header("Host", segmentHost)
            .queryParam("list-type", "2")
            .queryParam("prefix", "archive/" + segmentBucket + "/")
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body(containsString("<Key>" + key + "</Key>"));

        given()
            .header("Host", segmentHost)
        .when()
            .get("/" + key)
        .then()
            .statusCode(200)
            .body(equalTo("sentinel"));

        // And nothing was stored under the truncated key: what would remain if the "/<bucket>/"
        // inside the key were mistaken for the path-style bucket prefix and stripped. Derived from
        // the key rather than written out, so renaming the key cannot leave this asking for a
        // third key that neither behaviour ever stores.
        String truncated = key.substring(key.indexOf("/" + segmentBucket + "/")
                + segmentBucket.length() + 2);
        assertEquals(".sentinel", truncated, "the guard below must name the truncation, not a third key");
        given()
            .header("Host", segmentHost)
        .when()
            .get("/" + truncated)
        .then()
            .statusCode(404);
    }

    @Test
    @Order(91)
    void keyWithPercentSignIsStoredLiterally() {
        String percentBucket = "vhost-percent-key";
        String percentHost = percentBucket + ".localhost";
        given().header("Host", percentHost).when().put("/").then().statusCode(200);

        for (String wirePath : new String[] {"/a%25/b", "/archive/" + percentBucket + "/a%25b"}) {
            given()
                .urlEncodingEnabled(false)
                .header("Host", percentHost)
                .contentType("text/plain")
                .body("x")
            .when()
                .put(wirePath)
            .then()
                .statusCode(200);
        }

        given()
            .header("Host", percentHost)
            .queryParam("list-type", "2")
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body("ListBucketResult.Contents.Key", containsInAnyOrder("a%/b", "archive/" + percentBucket + "/a%b"));
    }
}
