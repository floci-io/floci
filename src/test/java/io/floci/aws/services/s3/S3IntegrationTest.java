package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.config.DecoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static io.floci.aws.services.s3.S3XmlTimestamps.assertS3Timestamps;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3IntegrationTest {
    private static final String SSE_CUSTOMER_KEY = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final String SSE_CUSTOMER_KEY_MD5 = customerKeyMd5(SSE_CUSTOMER_KEY);
    private static final String WRONG_SSE_CUSTOMER_KEY = Base64.getEncoder().encodeToString("abcdef0123456789abcdef0123456789".getBytes(StandardCharsets.UTF_8));
    private static final String WRONG_SSE_CUSTOMER_KEY_MD5 = customerKeyMd5(WRONG_SSE_CUSTOMER_KEY);
    private static final String SHORT_SSE_CUSTOMER_KEY = Base64.getEncoder().encodeToString("short-key".getBytes(StandardCharsets.UTF_8));
    private static final String SHORT_SSE_CUSTOMER_KEY_MD5 = customerKeyMd5(SHORT_SSE_CUSTOMER_KEY);

    @Test
    @Order(1)
    void createBucket() {
        given()
        .when()
            .put("/test-bucket")
        .then()
            .statusCode(200)
            .header("Location", equalTo("/test-bucket"));
    }

    @Test
    @Order(2)
    void createDuplicateBucketInUsEast1IsIdempotent() {
        given()
        .when()
            .put("/test-bucket")
        .then()
            .statusCode(200)
            .header("Location", equalTo("/test-bucket"));
    }

    @Test
    @Order(3)
    void listBuckets() {
        String xml = given()
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .body(containsString("test-bucket"))
            .extract().asString();
        assertS3Timestamps(xml, "ListAllMyBucketsResult.Buckets.Bucket.CreationDate");
    }

    @Test
    @Order(4)
    void putObject() {
        given()
            .contentType("text/plain")
            .header("x-amz-meta-owner", "team-a")
            .header("x-amz-storage-class", "STANDARD_IA")
            .body("Hello World from S3!")
        .when()
            .put("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue());
    }

    @Test
    @Order(5)
    void getObject() {
        given()
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue())
            .header("Content-Length", notNullValue())
            .header("x-amz-meta-owner", equalTo("team-a"))
            .header("x-amz-storage-class", equalTo("STANDARD_IA"))
            .header("x-amz-checksum-crc64nvme", nullValue())
            .body(equalTo("Hello World from S3!"));
    }

    @Test
    @Order(6)
    void getObjectAttributes() {
        given()
            .header("x-amz-object-attributes", "ETag,ObjectSize,StorageClass,Checksum")
        .when()
            .get("/test-bucket/greeting.txt?attributes")
        .then()
            .statusCode(200)
            .body(containsString("<GetObjectAttributesResponse"))
            // S3 returns this ETag without the quotes HeadObject carries
            .body(matchesPattern("(?s).*<ETag>[0-9a-f]{32}</ETag>.*"))
            .body(containsString("<StorageClass>STANDARD_IA</StorageClass>"))
            .body(containsString("<ObjectSize>20</ObjectSize>"))
            .body(containsString("<ChecksumCRC64NVME>"));
    }

    @Test
    @Order(7)
    void headObject() {
        given()
        .when()
            .head("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue())
            .header("Content-Length", notNullValue())
            .header("x-amz-meta-owner", equalTo("team-a"))
            .header("x-amz-storage-class", equalTo("STANDARD_IA"))
            .header("x-amz-checksum-crc64nvme", nullValue());
    }

    @Test
    @Order(8)
    void getObjectNotFound() {
        given()
        .when()
            .get("/test-bucket/nonexistent.txt")
        .then()
            .statusCode(404)
            .body(containsString("NoSuchKey"));
    }

    @Test
    @Order(9)
    void putAnotherObject() {
        given()
            .contentType("application/json")
            .body("{\"key\": \"value\"}")
        .when()
            .put("/test-bucket/data/config.json")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(10)
    void listObjects() {
        String xml = given()
        .when()
            .get("/test-bucket")
        .then()
            .statusCode(200)
            .body(containsString("greeting.txt"))
            .body(containsString("data/config.json"))
            .extract().asString();
        assertS3Timestamps(xml, "ListBucketResult.Contents.LastModified");
    }

    @Test
    @Order(11)
    void listObjectsWithPrefix() {
        given()
            .queryParam("prefix", "data/")
        .when()
            .get("/test-bucket")
        .then()
            .statusCode(200)
            .body(containsString("data/config.json"))
            .body(not(containsString("greeting.txt")));
    }

    @Test
    @Order(12)
    void listObjectsWithDelimiterReturnsCommonPrefixes() {
        String xml = given()
            .queryParam("delimiter", "/")
            .queryParam("list-type", "2")
        .when()
            .get("/test-bucket")
        .then()
            .statusCode(200)
            .body(containsString("<CommonPrefixes>"))
            .body(containsString("<Prefix>data/</Prefix>"))
            .body(containsString("<Key>greeting.txt</Key>"))
            .body(containsString("<KeyCount>2</KeyCount>"))
            .body(containsString("<IsTruncated>false</IsTruncated>"))
            .extract().asString();
        assertS3Timestamps(xml, "ListBucketResult.Contents.LastModified");
    }

    @Test
    @Order(13)
    void copyObject() {
        String copied = given()
            .header("x-amz-copy-source", "/test-bucket/greeting.txt")
            .header("x-amz-metadata-directive", "REPLACE")
            .header("x-amz-meta-owner", "team-b")
            .header("x-amz-storage-class", "GLACIER")
            .header("x-amz-checksum-algorithm", "SHA256")
            .contentType("application/json")
        .when()
            .put("/test-bucket/greeting-copy.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"))
            .extract().asString();
        assertS3Timestamps(copied, "CopyObjectResult.LastModified");

        given().when().get("/test-bucket/greeting-copy.txt").then().statusCode(403)
                .body("Error.Code", equalTo("InvalidObjectState"));
        given().body("<RestoreRequest><Days>1</Days></RestoreRequest>")
                .when().post("/test-bucket/greeting-copy.txt?restore").then().statusCode(202);

        // Verify the restored copy
        given()
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .get("/test-bucket/greeting-copy.txt")
        .then()
            .statusCode(200)
            .header("x-amz-meta-owner", equalTo("team-b"))
            .header("x-amz-storage-class", equalTo("GLACIER"))
            .header("x-amz-checksum-sha256", notNullValue())
            .header("x-amz-checksum-type", equalTo("FULL_OBJECT"))
            .body(equalTo("Hello World from S3!"));

        // Verify GetObjectAttributes returns the overridden checksum algorithm
        given()
            .header("x-amz-object-attributes", "Checksum")
        .when()
            .get("/test-bucket/greeting-copy.txt?attributes")
        .then()
            .statusCode(200)
            .body(containsString("<GetObjectAttributesResponse"))
            .body(containsString("<ChecksumSHA256>"));
    }

    @Test
    @Order(14)
    void copyObjectWithoutChecksumOverride() {
        given()
            .header("x-amz-copy-source", "/test-bucket/greeting.txt")
            .header("x-amz-metadata-directive", "REPLACE")
            .header("x-amz-meta-owner", "team-b")
            .header("x-amz-storage-class", "GLACIER")
            .contentType("application/json")
        .when()
            .put("/test-bucket/greeting-copy-no-override.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given().when().get("/test-bucket/greeting-copy-no-override.txt").then().statusCode(403)
                .body("Error.Code", equalTo("InvalidObjectState"));
        given().body("<RestoreRequest><Days>1</Days></RestoreRequest>")
                .when().post("/test-bucket/greeting-copy-no-override.txt?restore").then().statusCode(202);

        // Verify the restored copy inherits the source checksum (CRC64NVME)
        given()
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .get("/test-bucket/greeting-copy-no-override.txt")
        .then()
            .statusCode(200)
            .header("x-amz-meta-owner", equalTo("team-b"))
            .header("x-amz-storage-class", equalTo("GLACIER"))
            .header("x-amz-checksum-crc64nvme", notNullValue())
            .header("x-amz-checksum-sha256", nullValue())
            .body(equalTo("Hello World from S3!"));

        // Clean up
        given()
        .when()
            .delete("/test-bucket/greeting-copy-no-override.txt")
        .then()
            .statusCode(204);
    }
    @Test
    @Order(15)
    void copyObjectPreservesNonDefaultChecksum() {
        // Put an object with a non-default checksum algorithm (SHA256 instead of CRC64NVME)
        given()
            .contentType("text/plain")
            .header("x-amz-sdk-checksum-algorithm", "SHA256")
            .body("Non-default checksum data")
        .when()
            .put("/test-bucket/sha256-source.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue());

        // Verify the source object has a SHA256 checksum
        given()
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .get("/test-bucket/sha256-source.txt")
        .then()
            .statusCode(200)
            .header("x-amz-checksum-sha256", notNullValue())
            .header("x-amz-checksum-crc64nvme", nullValue())
            .body(equalTo("Non-default checksum data"));

        // Copy WITHOUT specifying x-amz-checksum-algorithm — should preserve SHA256
        given()
            .header("x-amz-copy-source", "/test-bucket/sha256-source.txt")
        .when()
            .put("/test-bucket/sha256-copy.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        // Verify the copy preserves the source's SHA256 checksum
        given()
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .get("/test-bucket/sha256-copy.txt")
        .then()
            .statusCode(200)
            .header("x-amz-checksum-sha256", notNullValue())
            .header("x-amz-checksum-crc64nvme", nullValue())
            .body(equalTo("Non-default checksum data"));

        // Clean up
        given().when().delete("/test-bucket/sha256-source.txt").then().statusCode(204);
        given().when().delete("/test-bucket/sha256-copy.txt").then().statusCode(204);
    }

    @Test
    @Order(16)
    void deleteObject() {
        given()
        .when()
            .delete("/test-bucket/greeting-copy.txt")
        .then()
            .statusCode(204);

        // Verify it's gone
        given()
        .when()
            .get("/test-bucket/greeting-copy.txt")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(17)
    void deleteNonEmptyBucketFails() {
        given()
        .when()
            .delete("/test-bucket")
        .then()
            .statusCode(409)
            .body(containsString("BucketNotEmpty"));
    }

    @Test
    @Order(18)
    void getObjectAttributesRejectsUnknownSelector() {
        given()
            .header("x-amz-object-attributes", "ETag,UnknownThing")
        .when()
            .get("/test-bucket/greeting.txt?attributes")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"));
    }

    @Test
    @Order(19)
    void getNonExistentBucket() {
        given()
        .when()
            .get("/nonexistent-bucket")
        .then()
            .statusCode(404)
            .body(containsString("NoSuchBucket"));
    }

    @Test
    @Order(21)
    void createBucketAppliesTagsFromCreateBucketConfiguration() {
        String bucket = "tagged-at-create-bucket";
        String createBucketConfiguration = """
                <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <Tags>
                        <Tag>
                            <Key>owner</Key>
                            <Value>data-team</Value>
                        </Tag>
                    </Tags>
                </CreateBucketConfiguration>
                """;

        given()
            .contentType("application/xml")
            .body(createBucketConfiguration)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + bucket + "?tagging")
        .then()
            .statusCode(200)
            .body(containsString("owner"))
            .body(containsString("data-team"));

        given()
        .when()
            .delete("/" + bucket)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(20)
    void headBucketReturnsStoredRegionForLocationConstraintBucket() {
        String bucket = "eu-head-bucket";
        String createBucketConfiguration = """
                <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <LocationConstraint>eu-central-1</LocationConstraint>
                </CreateBucketConfiguration>
                """;

        given()
            .contentType("application/xml")
            .body(createBucketConfiguration)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200)
            .header("Location", equalTo("/" + bucket));

        given()
        .when()
            .head("/" + bucket)
        .then()
            .statusCode(200)
            .header("x-amz-bucket-region", equalTo("eu-central-1"));

        given()
        .when()
            .delete("/" + bucket)
        .then()
            .statusCode(204);
    }

    /**
     * A regional endpoint requires a LocationConstraint naming its region (moto's
     * {@code aws_verified} matrix); only the us-east-1 endpoint accepts an empty body. The
     * signing region alone never places a bucket.
     */
    @Test
    @Order(21)
    void createBucketWithoutConstraintOnARegionalEndpointIsRejected() {
        String bucket = "signed-region-bucket";
        String regionalAuth =
                "AWS4-HMAC-SHA256 Credential=test/20260325/eu-west-1/s3/aws4_request, SignedHeaders=host;x-amz-date, Signature=test";

        given()
            .header("Authorization", regionalAuth)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(400)
            .body(containsString("<Code>IllegalLocationConstraintException</Code>"));

        given()
            .header("Authorization", regionalAuth)
            .contentType("application/xml")
            .body("<CreateBucketConfiguration><LocationConstraint>eu-west-1</LocationConstraint></CreateBucketConfiguration>")
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200)
            .header("Location", equalTo("/" + bucket));

        given()
        .when()
            .get("/" + bucket + "?location")
        .then()
            .statusCode(200)
            .body(containsString(">eu-west-1</LocationConstraint>"));

        given()
        .when()
            .delete("/" + bucket)
        .then()
            .statusCode(204);
    }

    /**
     * {@code EU} is the older name of {@code eu-west-1}, which S3 still accepts as a constraint for
     * that region and which the AWS SDK for .NET always sends there.
     */
    @Test
    @Order(33)
    void createBucketWithTheEuConstraintOnTheEuWest1Endpoint() {
        assertLegacyEuBucketLifecycle("legacy-eu-constraint-bucket",
                "AWS4-HMAC-SHA256 Credential=test/20260325/eu-west-1/s3/aws4_request, SignedHeaders=host;x-amz-date, Signature=test");
    }

    @Test
    @Order(34)
    void createBucketWithTheEuConstraintOnGlobalEndpointReportsLegacyEu() {
        assertLegacyEuBucketLifecycle("legacy-eu-global-bucket", null);
    }

    /**
     * Creates a bucket with the legacy {@code EU} constraint using the given Authorization header
     * (none for the global endpoint), checks that it is placed in eu-west-1 while GetBucketLocation
     * still reports {@code EU}, then deletes it.
     */
    private void assertLegacyEuBucketLifecycle(String bucket, String authorization) {
        RequestSpecification create = given();
        if (authorization != null) {
            create = create.header("Authorization", authorization);
        }
        create
            .contentType("application/xml")
            .body("<CreateBucketConfiguration><LocationConstraint>EU</LocationConstraint></CreateBucketConfiguration>")
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200)
            .header("Location", equalTo("/" + bucket));

        given()
        .when()
            .head("/" + bucket)
        .then()
            .statusCode(200)
            .header("x-amz-bucket-region", equalTo("eu-west-1"));

        given()
        .when()
            .get("/" + bucket + "?location")
        .then()
            .statusCode(200)
            .body(containsString(">EU</LocationConstraint>"));

        given()
        .when()
            .delete("/" + bucket)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(22)
    void createBucketRejectsUsEast1LocationConstraint() {
        String createBucketConfiguration = """
                <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <LocationConstraint>us-east-1</LocationConstraint>
                </CreateBucketConfiguration>
                """;

        given()
            .contentType("application/xml")
            .body(createBucketConfiguration)
        .when()
            .put("/invalid-location-bucket")
        .then()
            .statusCode(400)
            .body(containsString("InvalidLocationConstraint"));
    }

    @Test
    void createBucketRejectsUnknownLocationConstraintWithoutCreatingBucket() {
        for (String invalidRegion : List.of("polygondwanaland-west-1", "us-fake-9")) {
            String bucket = "unknown-region-" + invalidRegion;
            String createBucketConfiguration = """
                    <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                        <LocationConstraint>%s</LocationConstraint>
                    </CreateBucketConfiguration>
                    """.formatted(invalidRegion);

            given()
                .contentType("application/xml")
                .body(createBucketConfiguration)
            .when()
                .put("/" + bucket)
            .then()
                .statusCode(400)
                .body(containsString("InvalidLocationConstraint"));

            given()
            .when()
                .head("/" + bucket)
            .then()
                .statusCode(404);
        }
    }

    @Test
    void createBucketAcceptsKnownRegionOutsideAdvertisedRegionList() {
        String bucket = "ap-south-two-bucket";
        String createBucketConfiguration = """
                <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <LocationConstraint>ap-south-2</LocationConstraint>
                </CreateBucketConfiguration>
                """;

        given()
            .contentType("application/xml")
            .body(createBucketConfiguration)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200);

        given()
        .when()
            .head("/" + bucket)
        .then()
            .statusCode(200)
            .header("x-amz-bucket-region", equalTo("ap-south-2"));

        given()
        .when()
            .delete("/" + bucket)
        .then()
            .statusCode(204);
    }

    @Test
    void createBucketRejectsOverlyLongBucketName() {
        String longBucketName = "30388849b0eaef3dfba3aa83849d28987be6fb7920bdbf3233bdc8e966f73870.json";
        given()
        .when()
            .put("/" + longBucketName)
        .then()
            .statusCode(400)
            .body(containsString("InvalidBucketName"));
    }

    @Test
    void createBucketRejectsNonXmlPayload() {
        given()
            .contentType("application/json")
            .body("{\"key\":\"value\"}")
        .when()
            .put("/malformed-xml-bucket")
        .then()
            .statusCode(400)
            .body(containsString("MalformedXML"));
    }

    @Test
    void putObjectTaggingRefusesAMisshapenOrOversizedTagSetAndKeepsTheTags() {
        String bucket = "put-object-tagging-refused-bucket";
        given().put("/" + bucket).then().statusCode(200);
        given().body("x").put("/" + bucket + "/obj.txt").then().statusCode(200);
        StringBuilder eleven = new StringBuilder("<Tagging><TagSet>");
        for (int i = 0; i < 11; i++) {
            eleven.append("<Tag><Key>k").append(i).append("</Key><Value>v</Value></Tag>");
        }
        eleven.append("</TagSet></Tagging>");
        String malformed = "The XML you provided was not well-formed or did not validate against our published schema";

        String[] bodies = {
            "<Other><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Other>",
            "<Tagging><Tag><Key>a</Key><Value>b</Value></Tag></Tagging>",
            "<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag><Tag>",
            eleven.toString()
        };
        String[] codes = {"MalformedXML", "MalformedXML", "MalformedXML", "BadRequest"};
        String[] messages = {malformed, malformed, malformed, "Object tags cannot be greater than 10"};
        for (int i = 0; i < bodies.length; i++) {
            given().contentType("application/xml").body(bodies[i])
            .when()
                .put("/" + bucket + "/obj.txt?tagging")
            .then()
                .statusCode(400)
                .body(containsString("<Code>" + codes[i] + "</Code>"))
                .body(containsString("<Message>" + messages[i] + "</Message>"));
        }
        given().get("/" + bucket + "/obj.txt?tagging").then().statusCode(200)
            .body(not(containsString("<Key>")));
    }

    @Test
    @Order(208)
    void createBucketRejectsMalformedCreateBucketConfigurationAndCreatesNoBucket() {
        String bucket = "malformed-config-bucket";
        given()
            .contentType("application/xml")
            .body("<CreateBucketConfiguration><LocationConstraint>eu-central-1</LocationConstraint>")
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(400)
            .body(containsString("MalformedXML"));

        assertBucketDoesNotExist(bucket);
    }

    @Test
    @Order(209)
    void createBucketRejectsUnknownCreateBucketConfigurationFieldAndCreatesNoBucket() {
        String bucket = "unknown-config-field-bucket";
        given()
            .contentType("application/xml")
            .body("""
                <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <Foo>bar</Foo>
                </CreateBucketConfiguration>
                """)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(400)
            .body(containsString("MalformedXML"));

        assertBucketDoesNotExist(bucket);
    }

    @Test
    @Order(210)
    void createBucketRejectsWrongCreateBucketConfigurationRootAndCreatesNoBucket() {
        String bucket = "wrong-config-root-bucket";
        given()
            .contentType("application/xml")
            .body("""
                <CreateBucketConfigurationFoo xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <LocationConstraint>eu-central-1</LocationConstraint>
                </CreateBucketConfigurationFoo>
                """)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(400)
            .body(containsString("MalformedXML"));

        assertBucketDoesNotExist(bucket);
    }

    @Test
    @Order(211)
    void createBucketRejectsInvalidLocationConstraintAndCreatesNoBucket() {
        String bucket = "invalid-constraint-bucket";
        given()
            .contentType("application/xml")
            .body("""
                <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <LocationConstraint>not-a-region</LocationConstraint>
                </CreateBucketConfiguration>
                """)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(400)
            .body(containsString("InvalidLocationConstraint"));

        assertBucketDoesNotExist(bucket);
    }

    @Test
    @Order(212)
    void createBucketAcceptsDirectoryBucketConfiguration() {
        String bucket = "directory-config-bucket";
        given()
            .contentType("application/xml")
            .body("""
                <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <Location>us-west-2</Location>
                    <Bucket>
                        <Type>Directory</Type>
                    </Bucket>
                </CreateBucketConfiguration>
                """)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + bucket)
        .then()
            .statusCode(200);
    }

    private static void assertBucketDoesNotExist(String bucket) {
        given()
        .when()
            .get("/" + bucket)
        .then()
            .statusCode(404)
            .body(containsString("NoSuchBucket"));
    }

    @Test
    void createBucketReroutesMisplacedVirtualHostedPutObject() {
        String targetBucket = "reroute-target-bucket";
        String objectKey = "misplaced-file.json";
        String content = "{\"message\":\"hello from misplaced put\"}";

        given().put("/" + targetBucket).then().statusCode(200);

        // PutObject request arriving on single path segment with custom Host
        given()
            .header("Host", targetBucket + ".floci.apps.custom.com")
            .header("x-amz-content-sha256", "UNSIGNED-PAYLOAD")
            .contentType("application/json")
            .body(content)
        .when()
            .put("/" + objectKey)
        .then()
            .statusCode(200);

        // Verify stored in targetBucket
        given()
        .when()
            .get("/" + targetBucket + "/" + objectKey)
        .then()
            .statusCode(200)
            .body(equalTo(content));

        // Verify objectKey was not created as bucket
        given()
        .when()
            .head("/" + objectKey)
        .then()
            .statusCode(404);

        // Clean up
        given().delete("/" + targetBucket + "/" + objectKey).then().statusCode(204);
        given().delete("/" + targetBucket).then().statusCode(204);
    }

    @Test
    @Order(23)
    void copyObjectWithNonAsciiKeySucceeds() {
        String bucket = "copy-nonascii-bucket";
        String srcKey = "src/テスト画像.png";
        String dstKey = "dst/テスト画像.png";
        String encodedSrcKey = "src/%E3%83%86%E3%82%B9%E3%83%88%E7%94%BB%E5%83%8F.png";

        given().put("/" + bucket).then().statusCode(200);

        given()
            .contentType("application/octet-stream")
            .body("hello".getBytes())
        .when()
            .put("/" + bucket + "/" + srcKey)
        .then()
            .statusCode(200);

        given()
            .header("x-amz-copy-source", "/" + bucket + "/" + encodedSrcKey)
        .when()
            .put("/" + bucket + "/" + dstKey)
        .then()
            .statusCode(200)
            .body(containsString("ETag"));

        given()
        .when()
            .get("/" + bucket + "/" + dstKey)
        .then()
            .statusCode(200)
            .body(equalTo("hello"));

        given().delete("/" + bucket + "/" + srcKey);
        given().delete("/" + bucket + "/" + dstKey);
        given().delete("/" + bucket);
    }

    @Test
    @Order(119)
    void copyObjectWithPercentEncodedBucketSeparatorSucceeds() {
        // The AWS SDK for .NET percent-encodes the whole copy source, so a v4 client sends
        // "bucket%2Ffolder%2Fkey.txt" with no literal slash anywhere in the header.
        String bucket = "copy-encoded-separator-bucket";
        String srcKey = "folder/file.txt";

        given().put("/" + bucket).then().statusCode(200);
        given()
            .contentType("text/plain")
            .body("encoded separator")
        .when()
            .put("/" + bucket + "/" + srcKey)
        .then()
            .statusCode(200);

        // Fully encoded, no leading separator: the .NET wire format.
        given()
            .header("x-amz-copy-source", bucket + "%2Ffolder%2Ffile.txt")
        .when()
            .put("/" + bucket + "/copied/dotnet.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        // Lowercase %2f, and a leading encoded separator, name the same object.
        given()
            .header("x-amz-copy-source", "%2F" + bucket + "%2ffolder%2ffile.txt")
        .when()
            .put("/" + bucket + "/copied/lowercase.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        // Mixed: encoded bucket separator, literal slash inside the key.
        given()
            .header("x-amz-copy-source", bucket + "%2Ffolder/file.txt")
        .when()
            .put("/" + bucket + "/copied/mixed.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        for (String copied : new String[] {"dotnet", "lowercase", "mixed"}) {
            given()
            .when()
                .get("/" + bucket + "/copied/" + copied + ".txt")
            .then()
                .statusCode(200)
                .body(equalTo("encoded separator"));
            given().delete("/" + bucket + "/copied/" + copied + ".txt");
        }

        given().delete("/" + bucket + "/" + srcKey);
        given().delete("/" + bucket);
    }

    @Test
    @Order(120)
    void copyObjectWithQuestionMarkInSourceKeySucceeds() {
        String sourceBucket = "copy-question-source-bucket";
        String destBucket = "copy-question-dest-bucket";
        // The source key contains a literal '?'. Storing it requires a percent-encoded PUT path
        // (with urlEncodingEnabled(false)) so the '?' is not treated as the query-string delimiter.
        String rawSrcKey = "folder/file with question ?.txt";
        String encodedSrcKey = "folder/file%20with%20question%20%3F.txt";

        given().put("/" + sourceBucket).then().statusCode(200);
        given().put("/" + destBucket).then().statusCode(200);

        given()
            .urlEncodingEnabled(false)
            .contentType("text/plain")
            .body("copy test")
        .when()
            .put("/" + sourceBucket + "/" + encodedSrcKey)
        .then()
            .statusCode(200);

        // AWS-style copy source: the key is URL-encoded, so the literal '?' arrives as %3F.
        given()
            .header("x-amz-copy-source", "/" + sourceBucket + "/" + encodedSrcKey)
        .when()
            .put("/" + destBucket + "/copied/encoded.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        // Lenient case: a raw literal '?' in the copy source (no versionId query) is kept in the key.
        given()
            .header("x-amz-copy-source", "/" + sourceBucket + "/" + rawSrcKey)
        .when()
            .put("/" + destBucket + "/copied/raw.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .get("/" + destBucket + "/copied/encoded.txt")
        .then()
            .statusCode(200)
            .body(equalTo("copy test"));

        given()
        .when()
            .get("/" + destBucket + "/copied/raw.txt")
        .then()
            .statusCode(200)
            .body(equalTo("copy test"));

        given().urlEncodingEnabled(false).delete("/" + sourceBucket + "/" + encodedSrcKey);
        given().delete("/" + destBucket + "/copied/encoded.txt");
        given().delete("/" + destBucket + "/copied/raw.txt");
        given().delete("/" + sourceBucket);
        given().delete("/" + destBucket);
    }

    @Test
    @Order(24)
    void copyObjectWithMalformedEncodedSourceReturns400() {
        given()
            .header("x-amz-copy-source", "/test-bucket/%ZZinvalid")
        .when()
            .put("/test-bucket/dest-key")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"));

        // Decoding still rejects a malformed key reached through an encoded separator.
        given()
            .header("x-amz-copy-source", "test-bucket%2F%ZZinvalid")
        .when()
            .put("/test-bucket/dest-key")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"));
    }

    @Test
    @Order(25)
    void copyObjectWithEmptyBucketReturns400() {
        given()
            .header("x-amz-copy-source", "/key-only-no-bucket")
        .when()
            .put("/test-bucket/dest-key")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"));

        // A source with no separator at all names no bucket, encoded form included.
        given()
            .header("x-amz-copy-source", "key-only-no-bucket")
        .when()
            .put("/test-bucket/dest-key")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"));

        given()
            .header("x-amz-copy-source", "%2Fkey-only-no-bucket")
        .when()
            .put("/test-bucket/dest-key")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"));
    }

    @Test
    @Order(26)
    void putLargeObject() {
        // 22 MB – exceeds the old Jackson 20 MB maxStringLength default
        byte[] largeBody = new byte[22 * 1024 * 1024];
        Arrays.fill(largeBody, (byte) 'A');

        given()
        .when()
            .put("/large-object-bucket")
        .then()
            .statusCode(200);

        given()
            .contentType("application/octet-stream")
            .body(largeBody)
        .when()
            .put("/large-object-bucket/large-file.bin")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue());

        given()
        .when()
            .get("/large-object-bucket/large-file.bin")
        .then()
            .statusCode(200)
            .header("Content-Length", String.valueOf(largeBody.length));

        given().delete("/large-object-bucket/large-file.bin");
        given().delete("/large-object-bucket");
    }

    @Test
    @Order(118)
    void getObjectWithChecksumModeReturnsChecksum() {
        given()
            .when()
            .put("/checksum-mode-bucket")
        .then()
            .statusCode(200);

        given()
            .body("Hello World from S3!")
        .when()
            .put("/checksum-mode-bucket/greeting.txt")
        .then()
            .statusCode(200);

        given()
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .get("/checksum-mode-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .header("x-amz-checksum-crc64nvme", notNullValue());

        given().delete("/checksum-mode-bucket/greeting.txt");
        given().delete("/checksum-mode-bucket");
    }

    @Test
    @Order(119)
    void headObjectWithChecksumModeReturnsChecksum() {
        given()
            .when()
            .put("/checksum-mode-head-bucket")
        .then()
            .statusCode(200);

        given()
            .body("Hello World from S3!")
        .when()
            .put("/checksum-mode-head-bucket/greeting.txt")
        .then()
            .statusCode(200);

        given()
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .head("/checksum-mode-head-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .header("x-amz-checksum-crc64nvme", notNullValue());

        given().delete("/checksum-mode-head-bucket/greeting.txt");
        given().delete("/checksum-mode-head-bucket");
    }

    @Test
    @Order(123)
    void getObjectWithARangeUnitInAnyCase() {
        putGreeting("range-unit-bucket");
        try {
            // Range unit names are case-insensitive (RFC 9110, section 14.1).
            given()
                .header("Range", "Bytes=0-4")
            .when()
                .get("/range-unit-bucket/greeting.txt")
            .then()
                .statusCode(206)
                .header("Content-Range", equalTo("bytes 0-4/20"))
                .body(equalTo("Hello"));
        } finally {
            deleteGreeting("range-unit-bucket");
        }
    }

    @Test
    @Order(124)
    void getObjectWithIfRangeServesTheRangeOnlyWhileItsValidatorMatches() {
        putGreeting("if-range-bucket");
        try {
            String etag = given().when().head("/if-range-bucket/greeting.txt").then().extract().header("ETag");
            String lastModified = given().when().head("/if-range-bucket/greeting.txt").then().extract()
                    .header("Last-Modified");

            for (String current : List.of(etag, lastModified)) {
                given()
                    .header("Range", "bytes=0-4")
                    .header("If-Range", current)
                .when()
                    .get("/if-range-bucket/greeting.txt")
                .then()
                    .statusCode(206)
                    .header("Content-Range", equalTo("bytes 0-4/20"))
                    .body(equalTo("Hello"));
            }
            given()
                .header("Range", "bytes=0-4")
                .header("If-Range", "\"stale\"")
            .when()
                .get("/if-range-bucket/greeting.txt")
            .then()
                .statusCode(200)
                .header("Content-Range", nullValue())
                .header("Content-Length", equalTo("20"));
        } finally {
            deleteGreeting("if-range-bucket");
        }
    }

    @Test
    @Order(125)
    void headObjectWithRangeReportsTheRangeLengthOr416() {
        putGreeting("head-range-bucket");
        try {
            // "If the Range is satisfiable, only the ContentLength is affected in the response. If the
            // Range is not satisfiable, S3 returns a 416".
            given()
                .header("Range", "bytes=0-4")
                .header("x-amz-checksum-mode", "ENABLED")
            .when()
                .head("/head-range-bucket/greeting.txt")
            .then()
                .statusCode(200)
                .header("Content-Length", equalTo("5"))
                .header("Content-Range", nullValue())
                .header("x-amz-checksum-crc64nvme", nullValue())
                .header("x-amz-checksum-type", nullValue());
            given()
                .header("Range", "bytes=0-4")
                .header("If-Range", "\"stale\"")
                .header("x-amz-checksum-mode", "ENABLED")
            .when()
                .head("/head-range-bucket/greeting.txt")
            .then()
                .statusCode(200)
                .header("Content-Length", equalTo("20"))
                .header("x-amz-checksum-crc64nvme", notNullValue());
            given()
                .header("Range", "bytes=0-")
                .header("x-amz-checksum-mode", "ENABLED")
            .when()
                .head("/head-range-bucket/greeting.txt")
            .then()
                .statusCode(200)
                .header("Content-Length", equalTo("20"))
                .header("x-amz-checksum-crc64nvme", notNullValue())
                .header("x-amz-checksum-type", equalTo("FULL_OBJECT"));
            given()
                .header("Range", "bytes=50-")
            .when()
                .head("/head-range-bucket/greeting.txt")
            .then()
                .statusCode(416);
            // A Range that is not one valid range is not one that cannot be satisfied, so it is ignored.
            for (String invalid : List.of("bytes=0-1,4-5", "bytes=5-2", "bytes=abc")) {
                given()
                    .header("Range", invalid)
                .when()
                    .head("/head-range-bucket/greeting.txt")
                .then()
                    .statusCode(200)
                    .header("Content-Length", equalTo("20"));
            }
        } finally {
            deleteGreeting("head-range-bucket");
        }
    }

    @Test
    @Order(27)
    void getObjectWithFullRange() {
        given()
            .header("Range", "bytes=0-4")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(206)
            .header("Content-Range", equalTo("bytes 0-4/20"))
            .header("Content-Length", equalTo("5"))
            .header("Accept-Ranges", equalTo("bytes"))
            .body(equalTo("Hello"));
    }

    @Test
    @Order(28)
    void getObjectWithOpenEndedRange() {
        given()
            .header("Range", "bytes=15-")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(206)
            .header("Content-Range", equalTo("bytes 15-19/20"))
            .body(equalTo("m S3!"));
    }

    @Test
    @Order(29)
    void getObjectWithSuffixRange() {
        given()
            .header("Range", "bytes=-4")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(206)
            .header("Content-Range", equalTo("bytes 16-19/20"))
            .body(equalTo(" S3!"));
    }

    @Test
    @Order(30)
    void getObjectWithInvalidRange() {
        given()
            .header("Range", "bytes=50-100")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(416)
            .header("Content-Range", equalTo("bytes */20"))
            .body(hasXPath("/Error/Code", equalTo("InvalidRange")))
            .body(hasXPath("/Error/Message", equalTo("The requested range is not satisfiable")))
            .body(hasXPath("/Error/RangeRequested", equalTo("bytes=50-100")))
            .body(hasXPath("/Error/ActualObjectSize", equalTo("20")));

        // A suffix of no bytes cannot be satisfied either.
        given()
            .header("Range", "bytes=-0")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(416)
            .header("Content-Range", equalTo("bytes */20"))
            .body(hasXPath("/Error/Code", equalTo("InvalidRange")))
            .body(hasXPath("/Error/RangeRequested", equalTo("bytes=-0")));
    }

    @Test
    @Order(31)
    void getObjectIgnoresARangeThatIsNotOneValidRange() {
        // S3 answers each of these as a GetObject without a Range, with the whole object and 200.
        for (String invalid : List.of("bytes=0", "bytes=-", "bytes=abc-def", "bytes=-1-4", "bytes=1-0",
                "bytes=-1-", "bytes=0--1", "bytes=0-1,3-4,7-9", "0-1")) {
            given()
                .header("Range", invalid)
            .when()
                .get("/test-bucket/greeting.txt")
            .then()
                .statusCode(200)
                .header("Content-Length", equalTo("20"))
                .header("Content-Range", nullValue())
                .header("Accept-Ranges", equalTo("bytes"))
                .body(equalTo("Hello World from S3!"));
        }
    }

    @Test
    @Order(32)
    void getObjectRangeCoveringTheWholeObjectCarriesItsChecksum() {
        String wholeChecksum = given()
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .extract().header("x-amz-checksum-crc64nvme");
        assertNotNull(wholeChecksum);

        // The whole of an object stored in one request is its one part, so a range covering it gets
        // the object's checksum, as a range aligned with a single part gets that part's.
        for (String whole : List.of("bytes=0-19", "bytes=0-100", "bytes=-50", "bytes=0-")) {
            given()
                .header("Range", whole)
                .header("x-amz-checksum-mode", "ENABLED")
            .when()
                .get("/test-bucket/greeting.txt")
            .then()
                .statusCode(206)
                .header("Content-Range", equalTo("bytes 0-19/20"))
                .header("x-amz-checksum-crc64nvme", equalTo(wholeChecksum))
                .header("x-amz-checksum-type", equalTo("FULL_OBJECT"))
                .body(equalTo("Hello World from S3!"));
        }
        given()
            .header("Range", "bytes=0-19")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(206)
            .header("x-amz-checksum-crc64nvme", nullValue());
        given()
            .header("Range", "bytes=0-18")
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(206)
            .header("x-amz-checksum-crc64nvme", nullValue())
            .header("x-amz-checksum-type", nullValue());
    }

    @Test
    @Order(35)
    void getObjectWithoutRangeReturnsAcceptRanges() {
        given()
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .header("Accept-Ranges", equalTo("bytes"));
    }

    @Test
    @Order(36)
    void headObjectReturnsAcceptRanges() {
        given()
        .when()
            .head("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .header("Accept-Ranges", equalTo("bytes"));
    }

    @Test
    @Order(37)
    void getObjectRangeOmitsWholeObjectChecksum() {
        // greeting.txt has a stored whole-object CRC64NVME checksum (see getObject).
        // A 206 partial response must NOT carry that checksum: it is computed over the
        // full object, so SDKs that validate it against the received range bytes fail.
        // Real S3 omits whole-object checksum headers on ranged responses.
        given()
            .header("Range", "bytes=4-7")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(206)
            .header("Content-Range", equalTo("bytes 4-7/20"))
            .body(equalTo("o Wo"))
            .header("x-amz-checksum-crc64nvme", nullValue());
    }

    @Test
    @Order(38)
    void getObjectWithSuffixRangeForEmptyObject() {
        given()
            .header("x-amz-meta-kind", "empty")
            .body(new byte[0])
        .when()
            .put("/test-bucket/empty.txt")
        .then()
            .statusCode(200);

        given()
            .header("Range", "bytes=-13")
        .when()
            .get("/test-bucket/empty.txt")
        .then()
            .statusCode(200)
            .header("Content-Length", equalTo("0"))
            .header("Accept-Ranges", equalTo("bytes"))
            .header("x-amz-meta-kind", equalTo("empty"))
            .header("x-amz-checksum-crc64nvme", nullValue())
            .body(equalTo(""));

        given()
        .when()
            .delete("/test-bucket/empty.txt")
        .then()
            .statusCode(204);
    }

    @Test
    @Order(207)
    void getObjectWithSuffixRangeForEmptyObjectAndChecksumModeIncludesChecksum() {
        // The empty-object suffix-range path returns via fullObjectResponse (a full 200, not
        // a 206), so it must honor x-amz-checksum-mode like any other full-object response.
        given()
            .header("x-amz-meta-kind", "empty")
            .body(new byte[0])
        .when()
            .put("/test-bucket/empty-checksum.txt")
        .then()
            .statusCode(200);

        given()
            .header("Range", "bytes=-13")
            .header("x-amz-checksum-mode", "ENABLED")
        .when()
            .get("/test-bucket/empty-checksum.txt")
        .then()
            .statusCode(200)
            .header("Content-Length", equalTo("0"))
            .header("x-amz-checksum-crc64nvme", notNullValue());

        given()
        .when()
            .delete("/test-bucket/empty-checksum.txt")
        .then()
            .statusCode(204);
    }

    @Test
    @Order(39)
    void getObjectRangeStreamsExactBytesFromLargeObject() {
        String bucket = "stream-range-bucket";
        String key = "large-range.txt";
        byte[] body = alphabetBytes(1024 * 1024);
        int start = 512 * 1024 + 13;
        int end = start + 31;

        given()
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200);

        given()
            .contentType("application/octet-stream")
            .header("x-amz-meta-kind", "stream-range")
            .body(body)
        .when()
            .put("/" + bucket + "/" + key)
        .then()
            .statusCode(200);

        given()
            .header("Range", "bytes=" + start + "-" + end)
        .when()
            .get("/" + bucket + "/" + key)
        .then()
            .statusCode(206)
            .header("Content-Range", equalTo("bytes " + start + "-" + end + "/" + body.length))
            .header("Content-Length", equalTo("32"))
            .header("Accept-Ranges", equalTo("bytes"))
            .header("x-amz-meta-kind", equalTo("stream-range"))
            .header("x-amz-checksum-crc64nvme", nullValue())
            .body(equalTo(asciiSlice(body, start, 32)));

        given().delete("/" + bucket + "/" + key).then().statusCode(204);
        given().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    @Order(40)
    void getObjectIfNoneMatchReturns304() {
        String eTag = given()
            .when().head("/test-bucket/greeting.txt")
            .then().statusCode(200)
            .extract().header("ETag");

        given()
            .header("If-None-Match", eTag)
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(304)
            .header("ETag", equalTo(eTag));
    }

    @Test
    @Order(41)
    void getObjectIfNoneMatchNonMatchingReturns200() {
        given()
            .header("If-None-Match", "\"wrong-etag\"")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .body(equalTo("Hello World from S3!"));
    }

    @Test
    @Order(42)
    void getObjectIfMatchReturns200() {
        String eTag = given()
            .when().head("/test-bucket/greeting.txt")
            .then().statusCode(200)
            .extract().header("ETag");

        given()
            .header("If-Match", eTag)
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .body(equalTo("Hello World from S3!"));
    }

    @Test
    @Order(43)
    void getObjectIfMatchWrongEtagReturns412() {
        given()
            .header("If-Match", "\"wrong-etag\"")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(412)
            .body(containsString("PreconditionFailed"));
    }

    @Test
    @Order(44)
    void headObjectIfNoneMatchReturns304() {
        String eTag = given()
            .when().head("/test-bucket/greeting.txt")
            .then().statusCode(200)
            .extract().header("ETag");

        given()
            .header("If-None-Match", eTag)
        .when()
            .head("/test-bucket/greeting.txt")
        .then()
            .statusCode(304);
    }

    @Test
    @Order(45)
    void headObjectIfMatchReturns200() {
        String eTag = given()
            .when().head("/test-bucket/greeting.txt")
            .then().statusCode(200)
            .extract().header("ETag");

        given()
            .header("If-Match", eTag)
        .when()
            .head("/test-bucket/greeting.txt")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(46)
    void headObjectIfMatchWrongEtagReturns412() {
        given()
            .header("If-Match", "\"wrong-etag\"")
        .when()
            .head("/test-bucket/greeting.txt")
        .then()
            .statusCode(412);
    }

    @Test
    @Order(47)
    void headObjectIfModifiedSinceReturns304() {
        given()
            .header("If-Modified-Since", "Sun, 24 Mar 2030 00:00:00 GMT")
        .when()
            .head("/test-bucket/greeting.txt")
        .then()
            .statusCode(304);
    }

    @Test
    @Order(48)
    void headObjectIfUnmodifiedSinceReturns412() {
        given()
            .header("If-Unmodified-Since", "Tue, 24 Mar 2020 00:00:00 GMT")
        .when()
            .head("/test-bucket/greeting.txt")
        .then()
            .statusCode(412);
    }

    @Test
    @Order(49)
    void getObjectIfModifiedSinceReturns304() {
        given()
            .header("If-Modified-Since", "Sun, 24 Mar 2030 00:00:00 GMT")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(304);
    }

    @Test
    @Order(50)
    void getObjectIfUnmodifiedSinceReturns412() {
        given()
            .header("If-Unmodified-Since", "Tue, 24 Mar 2020 00:00:00 GMT")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(412)
            .body(containsString("PreconditionFailed"));
    }

    @Test
    @Order(51)
    void getObjectIfMatchWildcardReturns200() {
        given()
            .header("If-Match", "*")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(200)
            .body(equalTo("Hello World from S3!"));
    }

    @Test
    @Order(52)
    void getObjectIfNoneMatchCommaListReturns304() {
        String eTag = given()
            .when().head("/test-bucket/greeting.txt")
            .then().statusCode(200)
            .extract().header("ETag");

        given()
            .header("If-None-Match", "\"wrong-etag\", " + eTag + ", \"other\"")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(304);
    }

    @Test
    @Order(53)
    void ifNoneMatchTakesPrecedenceOverIfModifiedSince() {
        String eTag = given()
            .when().head("/test-bucket/greeting.txt")
            .then().statusCode(200)
            .extract().header("ETag");

        given()
            .header("If-None-Match", eTag)
            .header("If-Modified-Since", "Tue, 24 Mar 2020 00:00:00 GMT")
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(304);
    }

    @Test
    @Order(54)
    void notModifiedResponseIncludesLastModified() {
        String eTag = given()
            .when().head("/test-bucket/greeting.txt")
            .then().statusCode(200)
            .extract().header("ETag");

        given()
            .header("If-None-Match", eTag)
        .when()
            .get("/test-bucket/greeting.txt")
        .then()
            .statusCode(304)
            .header("ETag", equalTo(eTag))
            .header("Last-Modified", notNullValue());
    }

    @Test
    @Order(55)
    void cleanupAndDeleteBucket() {
        // Delete all objects
        given().delete("/test-bucket/greeting.txt");
        given().delete("/test-bucket/data/config.json");

        // Now delete bucket
        given()
        .when()
            .delete("/test-bucket")
        .then()
            .statusCode(204);
    }

    @Test
    @Order(56)
    void createEncodingTestBucket() {
        given()
        .when()
            .put("/encoding-test-bucket")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(57)
    void putObjectWithContentEncoding() {
        given()
            .contentType("text/plain")
            .header("Content-Encoding", "gzip")
            .body("compressed-content")
        .when()
            .put("/encoding-test-bucket/encoded.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue())
            .header("Content-Encoding", nullValue())
            .header("Content-Disposition", nullValue())
            .header("Cache-Control", nullValue());
    }

    @Test
    @Order(58)
    void getObjectReturnsContentEncoding() {
        RestAssuredConfig noDecompress = RestAssuredConfig.config()
                .decoderConfig(DecoderConfig.decoderConfig().noContentDecoders());
        given()
            .config(noDecompress)
        .when()
            .get("/encoding-test-bucket/encoded.txt")
        .then()
            .statusCode(200)
            .header("Content-Encoding", equalTo("gzip"));
    }

    @Test
    @Order(59)
    void headObjectReturnsContentEncoding() {
        given()
        .when()
            .head("/encoding-test-bucket/encoded.txt")
        .then()
            .statusCode(200)
            .header("Content-Encoding", equalTo("gzip"));
    }

    @Test
    @Order(60)
    void copyObjectPreservesContentEncoding() {
        given()
            .header("x-amz-copy-source", "/encoding-test-bucket/encoded.txt")
        .when()
            .put("/encoding-test-bucket/encoded-copy.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .head("/encoding-test-bucket/encoded-copy.txt")
        .then()
            .statusCode(200)
            .header("Content-Encoding", equalTo("gzip"));
    }

    @Test
    @Order(61)
    void copyObjectReplaceContentEncoding() {
        given()
            .header("x-amz-copy-source", "/encoding-test-bucket/encoded.txt")
            .header("x-amz-metadata-directive", "REPLACE")
            .header("Content-Encoding", "identity")
        .when()
            .put("/encoding-test-bucket/encoded-replace.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .head("/encoding-test-bucket/encoded-replace.txt")
        .then()
            .statusCode(200)
            .header("Content-Encoding", equalTo("identity"));
    }

    @Test
    @Order(62)
    void putObjectWithCompositeEncoding_stripsAwsChunkedToken() {
        RestAssuredConfig noDecompress = RestAssuredConfig.config()
                .decoderConfig(DecoderConfig.decoderConfig().noContentDecoders());
        given()
            .contentType("text/plain")
            .header("Content-Encoding", "gzip,aws-chunked")
            .body("compressed-chunked-content")
        .when()
            .put("/encoding-test-bucket/composite-encoded.txt")
        .then()
            .statusCode(200);

        given()
            .config(noDecompress)
        .when()
            .head("/encoding-test-bucket/composite-encoded.txt")
        .then()
            .statusCode(200)
            .header("Content-Encoding", equalTo("gzip"));
    }

    @Test
    @Order(63)
    void cleanupContentEncodingBucket() {
        given().delete("/encoding-test-bucket/encoded.txt");
        given().delete("/encoding-test-bucket/encoded-copy.txt");
        given().delete("/encoding-test-bucket/encoded-replace.txt");
        given().delete("/encoding-test-bucket/composite-encoded.txt");
        given().delete("/encoding-test-bucket");
    }

    // --- Cache-Control header preservation ---

    @Test
    @Order(64)
    void createCacheControlBucketAndPutObject() {
        given()
            .put("/cache-control-bucket")
        .then()
            .statusCode(200);

        given()
            .contentType("text/plain")
            .header("Cache-Control", "public, max-age=31536000")
            .body("cached-content")
        .when()
            .put("/cache-control-bucket/cached.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue());
    }

    @Test
    @Order(65)
    void getObjectReturnsCacheControl() {
        given()
        .when()
            .get("/cache-control-bucket/cached.txt")
        .then()
            .statusCode(200)
            .header("Cache-Control", equalTo("public, max-age=31536000"));
    }

    @Test
    @Order(66)
    void headObjectReturnsCacheControl() {
        given()
        .when()
            .head("/cache-control-bucket/cached.txt")
        .then()
            .statusCode(200)
            .header("Cache-Control", equalTo("public, max-age=31536000"));
    }

    @Test
    @Order(67)
    void copyObjectPreservesCacheControl() {
        given()
            .header("x-amz-copy-source", "/cache-control-bucket/cached.txt")
        .when()
            .put("/cache-control-bucket/cached-copy.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .head("/cache-control-bucket/cached-copy.txt")
        .then()
            .statusCode(200)
            .header("Cache-Control", equalTo("public, max-age=31536000"));
    }

    @Test
    @Order(68)
    void copyObjectReplaceCacheControl() {
        given()
            .header("x-amz-copy-source", "/cache-control-bucket/cached.txt")
            .header("x-amz-metadata-directive", "REPLACE")
            .header("Cache-Control", "no-cache")
        .when()
            .put("/cache-control-bucket/cached-nocache.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .head("/cache-control-bucket/cached-nocache.txt")
        .then()
            .statusCode(200)
            .header("Cache-Control", equalTo("no-cache"));
    }

    @Test
    @Order(69)
    void cleanupCacheControlBucket() {
        given().delete("/cache-control-bucket/cached.txt");
        given().delete("/cache-control-bucket/cached-copy.txt");
        given().delete("/cache-control-bucket/cached-nocache.txt");
        given().delete("/cache-control-bucket");
    }

    // --- System headers under the copy metadata directive ---

    @Test
    void copyObjectReplaceDropsOmittedSystemHeaders() {
        putObjectWithSystemHeaders("replace-headers-bucket");

        given()
            .header("x-amz-copy-source", "/replace-headers-bucket/source.html")
            .header("x-amz-metadata-directive", "REPLACE")
            .header("x-amz-meta-owner", "team-b")
        .when()
            .put("/replace-headers-bucket/replaced.html")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .head("/replace-headers-bucket/replaced.html")
        .then()
            .statusCode(200)
            .header("x-amz-meta-owner", equalTo("team-b"))
            .header("Content-Type", equalTo("binary/octet-stream"))
            .header("Content-Encoding", nullValue())
            .header("Content-Disposition", nullValue())
            .header("Cache-Control", nullValue());

        deleteBucketWithKeys("replace-headers-bucket", "source.html", "replaced.html");
    }

    @Test
    void copyObjectCopyDirectiveKeepsSystemHeaders() {
        putObjectWithSystemHeaders("copy-headers-bucket");

        given()
            .header("x-amz-copy-source", "/copy-headers-bucket/source.html")
            .header("x-amz-metadata-directive", "COPY")
        .when()
            .put("/copy-headers-bucket/copied.html")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .head("/copy-headers-bucket/copied.html")
        .then()
            .statusCode(200)
            .header("Content-Type", startsWith("text/html"))
            .header("Content-Encoding", equalTo("gzip"))
            .header("Content-Disposition", equalTo("attachment; filename=\"page.html\""))
            .header("Cache-Control", equalTo("max-age=60"));

        deleteBucketWithKeys("copy-headers-bucket", "source.html", "copied.html");
    }

    private void putObjectWithSystemHeaders(String bucket) {
        given().put("/" + bucket).then().statusCode(200);
        given()
            .contentType("text/html")
            .header("Content-Encoding", "gzip")
            .header("Content-Disposition", "attachment; filename=\"page.html\"")
            .header("Cache-Control", "max-age=60")
            .body("<p>page</p>")
        .when()
            .put("/" + bucket + "/source.html")
        .then()
            .statusCode(200);
    }

    private void deleteBucketWithKeys(String bucket, String... keys) {
        for (String key : keys) {
            given().delete("/" + bucket + "/" + key);
        }
        given().delete("/" + bucket);
    }

    // --- Content-Disposition header preservation ---

    @Test
    @Order(70)
    void createContentDispositionBucketAndPutObject() {
        String disposition = "attachment; filename=\"download.txt\"";

        given()
            .put("/content-disposition-bucket")
        .then()
            .statusCode(200);

        given()
            .contentType("text/plain")
            .header("Content-Disposition", disposition)
            .body("disposition-content")
        .when()
            .put("/content-disposition-bucket/disposition.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue());
    }

    @Test
    @Order(71)
    void getObjectReturnsContentDisposition() {
        given()
        .when()
            .get("/content-disposition-bucket/disposition.txt")
        .then()
            .statusCode(200)
            .header("Content-Disposition", equalTo("attachment; filename=\"download.txt\""));
    }

    @Test
    @Order(72)
    void headObjectReturnsContentDisposition() {
        given()
        .when()
            .head("/content-disposition-bucket/disposition.txt")
        .then()
            .statusCode(200)
            .header("Content-Disposition", equalTo("attachment; filename=\"download.txt\""));
    }

    @Test
    @Order(73)
    void copyObjectPreservesContentDisposition() {
        given()
            .header("x-amz-copy-source", "/content-disposition-bucket/disposition.txt")
        .when()
            .put("/content-disposition-bucket/disposition-copy.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .head("/content-disposition-bucket/disposition-copy.txt")
        .then()
            .statusCode(200)
            .header("Content-Disposition", equalTo("attachment; filename=\"download.txt\""));
    }

    @Test
    @Order(74)
    void copyObjectReplaceContentDisposition() {
        given()
            .header("x-amz-copy-source", "/content-disposition-bucket/disposition.txt")
            .header("x-amz-metadata-directive", "REPLACE")
            .header("Content-Disposition", "inline; filename=\"inline.txt\"")
        .when()
            .put("/content-disposition-bucket/disposition-inline.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"));

        given()
        .when()
            .head("/content-disposition-bucket/disposition-inline.txt")
        .then()
            .statusCode(200)
            .header("Content-Disposition", equalTo("inline; filename=\"inline.txt\""));
    }

    @Test
    @Order(75)
    void cleanupContentDispositionBucket() {
        given().delete("/content-disposition-bucket/disposition.txt");
        given().delete("/content-disposition-bucket/disposition-copy.txt");
        given().delete("/content-disposition-bucket/disposition-inline.txt");
        given().delete("/content-disposition-bucket");
    }

    // --- Server-Side Encryption header preservation ---

    @Test
    @Order(76)
    void anEncryptionRuleWithoutBlockedTypesKeepsSseCustomerBlocking() {
        given()
            .put("/sse-policy-bucket")
        .then()
            .statusCode(200);

        given()
            .body("<ServerSideEncryptionConfiguration><Rule>"
                    + "<ApplyServerSideEncryptionByDefault><SSEAlgorithm>AES256</SSEAlgorithm>"
                    + "</ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>")
        .when()
            .put("/sse-policy-bucket?encryption")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/sse-policy-bucket?encryption")
        .then()
            .statusCode(200)
            .body(containsString("<BlockedEncryptionTypes><EncryptionType>SSE-C</EncryptionType>"));

        given()
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
            .body("blocked")
        .when()
            .put("/sse-policy-bucket/blocked.txt")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .body("<ServerSideEncryptionConfiguration><Rule>"
                    + "<ApplyServerSideEncryptionByDefault><SSEAlgorithm>AES256</SSEAlgorithm>"
                    + "</ApplyServerSideEncryptionByDefault><BlockedEncryptionTypes>"
                    + "<EncryptionType>NONE</EncryptionType></BlockedEncryptionTypes></Rule>"
                    + "</ServerSideEncryptionConfiguration>")
        .when()
            .put("/sse-policy-bucket?encryption")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/sse-policy-bucket?encryption")
        .then()
            .statusCode(200)
            .body(containsString("<EncryptionType>NONE</EncryptionType>"));

        given()
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
            .body("allowed")
        .when()
            .put("/sse-policy-bucket/allowed.txt")
        .then()
            .statusCode(200);

        given().delete("/sse-policy-bucket/allowed.txt");
        given().delete("/sse-policy-bucket");
    }

    @Test
    @Order(76)
    void createSseBucketAndPutObject() {
        given()
            .put("/sse-bucket")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/sse-bucket?encryption")
        .then()
            .statusCode(200)
            .body(containsString("<BlockedEncryptionTypes><EncryptionType>SSE-C</EncryptionType>"));

        given()
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
            .body("blocked")
        .when()
            .put("/sse-bucket/default-blocked.txt")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .body("<ServerSideEncryptionConfiguration><Rule><BlockedEncryptionTypes>"
                    + "<EncryptionType>NONE</EncryptionType></BlockedEncryptionTypes></Rule>"
                    + "</ServerSideEncryptionConfiguration>")
        .when()
            .put("/sse-bucket?encryption")
        .then()
            .statusCode(200);

        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption", "AES256")
            .body("encrypted-content")
        .when()
            .put("/sse-bucket/encrypted.txt")
        .then()
            .statusCode(200)
            .header("ETag", notNullValue())
            .header("x-amz-server-side-encryption", equalTo("AES256"));

        String kmsKeyId = "arn:aws:kms:us-east-1:000000000000:key/test-key";
        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption", "aws:kms")
            .header("x-amz-server-side-encryption-aws-kms-key-id", kmsKeyId)
            .body("kms-encrypted-content")
        .when()
            .put("/sse-bucket/kms-encrypted.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("aws:kms"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeyId));

        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption", "aws:kms:dsse")
            .header("x-amz-server-side-encryption-aws-kms-key-id", kmsKeyId)
            .body("dsse-encrypted-content")
        .when()
            .put("/sse-bucket/dsse-encrypted.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("aws:kms:dsse"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeyId));

        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption-aws-kms-key-id", kmsKeyId)
            .body("kms-id-without-algorithm")
        .when()
            .put("/sse-bucket/kms-id-without-algorithm.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"))
            .body(containsString("Server Side Encryption with AWS KMS managed key requires HTTP header x-amz-server-side-encryption : aws:kms"));

        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption", "AES256")
            .header("x-amz-server-side-encryption-aws-kms-key-id", kmsKeyId)
            .body("aes-with-kms-id")
        .when()
            .put("/sse-bucket/aes-with-kms-id.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"))
            .body(containsString("Server Side Encryption with AWS KMS managed key requires HTTP header x-amz-server-side-encryption : aws:kms"));

        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption-aws-kms-key-id", "")
            .body("empty-kms-id")
        .when()
            .put("/sse-bucket/empty-kms-id.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"))
            .body(containsString("Server Side Encryption with AWS KMS managed key requires HTTP header x-amz-server-side-encryption : aws:kms"));
    }

    @Test
    @Order(77)
    void getObjectReturnsServerSideEncryption() {
        given()
        .when()
            .get("/sse-bucket/encrypted.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("AES256"));

        String kmsKeyId = "arn:aws:kms:us-east-1:000000000000:key/test-key";
        given()
        .when()
            .get("/sse-bucket/kms-encrypted.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("aws:kms"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeyId));

        given()
        .when()
            .get("/sse-bucket/dsse-encrypted.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("aws:kms:dsse"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeyId));
    }

    @Test
    @Order(78)
    void headObjectReturnsServerSideEncryption() {
        given()
        .when()
            .head("/sse-bucket/encrypted.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("AES256"));

        String kmsKeyId = "arn:aws:kms:us-east-1:000000000000:key/test-key";
        given()
        .when()
            .head("/sse-bucket/kms-encrypted.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("aws:kms"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeyId));
    }

    @Test
    @Order(79)
    void copyObjectTakesTheDestinationBucketDefaultEncryptionUnlessTheRequestNamesOne() {
        given()
            .header("x-amz-copy-source", "/sse-bucket/encrypted.txt")
        .when()
            .put("/sse-bucket/encrypted-copy.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"))
            // Asserted directly on the CopyObjectResult response itself, not
            // just via a follow-up HEAD — handleCopyObject previously never
            // emitted x-amz-server-side-encryption at all.
            .header("x-amz-server-side-encryption", equalTo("AES256"));

        given()
        .when()
            .head("/sse-bucket/encrypted-copy.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("AES256"));

        // The source is aws:kms, but sse-bucket has no default encryption configuration: the copy is SSE-S3.
        given()
            .header("x-amz-copy-source", "/sse-bucket/kms-encrypted.txt")
        .when()
            .put("/sse-bucket/kms-encrypted-copy.txt")
        .then()
            .statusCode(200)
            .body(containsString("CopyObjectResult"))
            .header("x-amz-server-side-encryption", equalTo("AES256"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", nullValue());

        given()
        .when()
            .head("/sse-bucket/kms-encrypted-copy.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("AES256"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", nullValue());

        String kmsKeyId = "arn:aws:kms:us-east-1:000000000000:key/test-key";
        given()
            .header("x-amz-copy-source", "/sse-bucket/encrypted.txt")
            .header("x-amz-server-side-encryption", "aws:kms")
            .header("x-amz-server-side-encryption-aws-kms-key-id", kmsKeyId)
        .when()
            .put("/sse-bucket/kms-requested-copy.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("aws:kms"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeyId));

        given()
        .when()
            .head("/sse-bucket/kms-requested-copy.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("aws:kms"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeyId));
    }

    @Test
    @Order(80)
    void putObjectRejectsUnsupportedServerSideEncryption() {
        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption", "totally-unsupported")
            .body("bad encryption")
        .when()
            .put("/sse-bucket/invalid-encryption.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"))
            .body(containsString("Unsupported x-amz-server-side-encryption value"));
    }

    @Test
    @Order(81)
    void putObjectWithSseCustomerKey() {
        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
            .body("sse-c-content")
        .when()
            .put("/sse-bucket/sse-c.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption-customer-algorithm", equalTo("AES256"))
            .header("x-amz-server-side-encryption-customer-key-MD5", equalTo(SSE_CUSTOMER_KEY_MD5));
    }

    @Test
    @Order(82)
    void getObjectWithSseCustomerKeyRequiresMatchingKey() {
        given()
        .when()
            .get("/sse-bucket/sse-c.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidRequest"));

        given()
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", WRONG_SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", WRONG_SSE_CUSTOMER_KEY_MD5)
        .when()
            .get("/sse-bucket/sse-c.txt")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
        .when()
            .get("/sse-bucket/sse-c.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption-customer-algorithm", equalTo("AES256"))
            .header("x-amz-server-side-encryption-customer-key-MD5", equalTo(SSE_CUSTOMER_KEY_MD5))
            .body(equalTo("sse-c-content"));
    }

    @Test
    @Order(83)
    void headObjectWithSseCustomerKeyRequiresMatchingKey() {
        given()
        .when()
            .head("/sse-bucket/sse-c.txt")
        .then()
            .statusCode(400);

        given()
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
        .when()
            .head("/sse-bucket/sse-c.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption-customer-algorithm", equalTo("AES256"))
            .header("x-amz-server-side-encryption-customer-key-MD5", equalTo(SSE_CUSTOMER_KEY_MD5));
    }

    @Test
    @Order(84)
    void copyObjectWithSseCustomerKeyRequiresSourceKeyAndSupportsDestinationKey() {
        given()
            .header("x-amz-copy-source", "/sse-bucket/sse-c.txt")
        .when()
            .put("/sse-bucket/sse-c-copy.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidRequest"));

        given()
            .header("x-amz-copy-source", "/sse-bucket/sse-c.txt")
            .header("x-amz-copy-source-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-copy-source-server-side-encryption-customer-key", WRONG_SSE_CUSTOMER_KEY)
            .header("x-amz-copy-source-server-side-encryption-customer-key-MD5", WRONG_SSE_CUSTOMER_KEY_MD5)
        .when()
            .put("/sse-bucket/sse-c-copy.txt")
        .then()
            .statusCode(403)
            .body(containsString("AccessDenied"));

        given()
            .header("x-amz-copy-source", "/sse-bucket/sse-c.txt")
            .header("x-amz-copy-source-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-copy-source-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-copy-source-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
        .when()
            .put("/sse-bucket/sse-c-copy.txt")
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption-customer-algorithm", equalTo("AES256"))
            .header("x-amz-server-side-encryption-customer-key-MD5", equalTo(SSE_CUSTOMER_KEY_MD5));

        given()
        .when()
            .get("/sse-bucket/sse-c-copy.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidRequest"));

        given()
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
        .when()
            .get("/sse-bucket/sse-c-copy.txt")
        .then()
            .statusCode(200)
            .body(equalTo("sse-c-content"));
    }

    @Test
    @Order(85)
    void putObjectRejectsInvalidSseCustomerKeyMd5() {
        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", WRONG_SSE_CUSTOMER_KEY_MD5)
            .body("bad sse-c")
        .when()
            .put("/sse-bucket/sse-c-invalid.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidDigest"));
    }

    @Test
    @Order(86)
    void putObjectRejectsUnsupportedSseCustomerAlgorithm() {
        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption-customer-algorithm", "aws:kms")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
            .body("bad sse-c")
        .when()
            .put("/sse-bucket/sse-c-invalid-algorithm.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"))
            .body(containsString("Unsupported x-amz-server-side-encryption-customer-algorithm value"));
    }

    @Test
    @Order(87)
    void putObjectRejectsInvalidSseCustomerKeyBase64() {
        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", "not-base64")
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
            .body("bad sse-c")
        .when()
            .put("/sse-bucket/sse-c-invalid-key.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"))
            .body(containsString("not valid base64"));
    }

    @Test
    @Order(88)
    void putObjectRejectsInvalidSseCustomerKeyLength() {
        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SHORT_SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SHORT_SSE_CUSTOMER_KEY_MD5)
            .body("bad sse-c")
        .when()
            .put("/sse-bucket/sse-c-invalid-length.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"))
            .body(containsString("256-bit key"));
    }

    @Test
    @Order(89)
    void putObjectRejectsConflictingServerSideEncryption() {
        given()
            .contentType("text/plain")
            .header("x-amz-server-side-encryption", "AES256")
            .header("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .header("x-amz-server-side-encryption-customer-key", SSE_CUSTOMER_KEY)
            .header("x-amz-server-side-encryption-customer-key-MD5", SSE_CUSTOMER_KEY_MD5)
            .body("bad sse-c")
        .when()
            .put("/sse-bucket/sse-c-conflicting-encryption.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidRequest"))
            .body(containsString("SSE-C cannot be combined"));
    }

    @Test
    @Order(90)
    void cleanupSseBucket() {
        given().delete("/sse-bucket/encrypted.txt");
        given().delete("/sse-bucket/encrypted-copy.txt");
        given().delete("/sse-bucket/aes-with-kms-id.txt");
        given().delete("/sse-bucket/kms-encrypted.txt");
        given().delete("/sse-bucket/kms-encrypted-copy.txt");
        given().delete("/sse-bucket/kms-requested-copy.txt");
        given().delete("/sse-bucket/sse-c.txt");
        given().delete("/sse-bucket/sse-c-copy.txt");
        given().delete("/sse-bucket");
    }

    // --- S3 Notification Configuration with Filter ---

    @Test
    @Order(91)
    void createNotificationBucket() {
        given()
        .when()
            .put("/notif-test-bucket")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(92)
    void putNotificationConfigWithFilterIsNotDropped() {
        String xml = """
                <NotificationConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <QueueConfiguration>
                    <Id>my-notif</Id>
                    <Queue>arn:aws:sqs:us-east-1:000000000000:test-queue</Queue>
                    <Event>s3:ObjectCreated:*</Event>
                    <Filter>
                      <S3Key>
                        <FilterRule>
                          <Name>prefix</Name>
                          <Value>incoming/</Value>
                        </FilterRule>
                      </S3Key>
                    </Filter>
                  </QueueConfiguration>
                </NotificationConfiguration>
                """;

        given()
            .header("x-amz-skip-destination-validation", "true")
            .contentType("application/xml")
            .queryParam("notification", "")
            .body(xml)
        .when()
            .put("/notif-test-bucket")
        .then()
            .statusCode(200);

        given()
            .queryParam("notification", "")
        .when()
            .get("/notif-test-bucket")
        .then()
            .statusCode(200)
            .body(containsString("QueueConfiguration"))
            .body(containsString("arn:aws:sqs:us-east-1:000000000000:test-queue"))
            .body(containsString("s3:ObjectCreated:*"))
            // Verify filter rules are preserved in round-trip
            .body(containsString("Filter"))
            .body(containsString("FilterRule"))
            .body(containsString("<Name>prefix</Name>"))
            .body(containsString("<Value>incoming/</Value>"));
    }

    @Test
    @Order(93)
    void putNotificationConfigWithFilterBeforeQueueIsNotDropped() {
        // Filter appears BEFORE Queue — ensures element order doesn't matter
        String xml = """
                <NotificationConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <QueueConfiguration>
                    <Id>filter-first</Id>
                    <Filter>
                      <S3Key>
                        <FilterRule>
                          <Name>suffix</Name>
                          <Value>.csv</Value>
                        </FilterRule>
                      </S3Key>
                    </Filter>
                    <Queue>arn:aws:sqs:us-east-1:000000000000:csv-queue</Queue>
                    <Event>s3:ObjectCreated:Put</Event>
                  </QueueConfiguration>
                </NotificationConfiguration>
                """;

        given()
            .header("x-amz-skip-destination-validation", "true")
            .contentType("application/xml")
            .queryParam("notification", "")
            .body(xml)
        .when()
            .put("/notif-test-bucket")
        .then()
            .statusCode(200);

        given()
            .queryParam("notification", "")
        .when()
            .get("/notif-test-bucket")
        .then()
            .statusCode(200)
            .body(containsString("QueueConfiguration"))
            .body(containsString("arn:aws:sqs:us-east-1:000000000000:csv-queue"))
            .body(containsString("s3:ObjectCreated:Put"))
            .body(containsString("<Name>suffix</Name>"))
            .body(containsString("<Value>.csv</Value>"));
    }

    @Test
    @Order(94)
    void putLambdaNotificationConfigWithFilterIsPersisted() {
        String xml = """
                <NotificationConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <CloudFunctionConfiguration>
                    <Id>lambda-notif</Id>
                    <CloudFunction>arn:aws:lambda:us-east-1:000000000000:function:s3-notif-test</CloudFunction>
                    <Event>s3:ObjectCreated:Put</Event>
                    <Filter>
                      <S3Key>
                        <FilterRule>
                          <Name>prefix</Name>
                          <Value>uploads/</Value>
                        </FilterRule>
                        <FilterRule>
                          <Name>suffix</Name>
                          <Value>.json</Value>
                        </FilterRule>
                      </S3Key>
                    </Filter>
                  </CloudFunctionConfiguration>
                </NotificationConfiguration>
                """;

        given()
            .header("x-amz-skip-destination-validation", "true")
            .contentType("application/xml")
            .queryParam("notification", "")
            .body(xml)
        .when()
            .put("/notif-test-bucket")
        .then()
            .statusCode(200);

        given()
            .queryParam("notification", "")
        .when()
            .get("/notif-test-bucket")
        .then()
            .statusCode(200)
            .body(containsString("CloudFunctionConfiguration"))
            .body(containsString("arn:aws:lambda:us-east-1:000000000000:function:s3-notif-test"))
            .body(containsString("s3:ObjectCreated:Put"))
            .body(containsString("<Name>prefix</Name>"))
            .body(containsString("<Value>uploads/</Value>"))
            .body(containsString("<Name>suffix</Name>"))
            .body(containsString("<Value>.json</Value>"));
    }

    @Test
    @Order(95)
    void notificationDeliveredToQueueInDifferentRegion() {
        String sqsAuth = "AWS4-HMAC-SHA256 Credential=AKID/20260507/ap-southeast-2/s3/aws4_request";

        String queueUrl = given()
            .header("Authorization", sqsAuth)
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "notif-test-queue")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/xml")
                .queryParam("notification", "")
                .body("""
                    <NotificationConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                        <QueueConfiguration>
                            <Id>sqs-notif</Id>
                            <Queue>arn:aws:sqs:ap-southeast-2:000000000000:notif-test-queue</Queue>
                            <Event>s3:ObjectCreated:*</Event>
                        </QueueConfiguration>
                    </NotificationConfiguration>
                """)
            .when()
                .put("/notif-test-bucket")
            .then()
                .statusCode(200);

            given()
                .header("Authorization", sqsAuth)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", queueUrl)
                .formParam("MaxNumberOfMessages", "1")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("ReceiveMessageResponse.ReceiveMessageResult.Message.Body",
                    containsString("s3:TestEvent"));

            given()
                .contentType("text/plain")
                .body("hello")
            .when()
                .put("/notif-test-bucket/file.txt")
            .then()
                .statusCode(200);

            given()
                .header("Authorization", sqsAuth)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", queueUrl)
                .formParam("MaxNumberOfMessages", "1")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(
                    "ReceiveMessageResponse.ReceiveMessageResult.Message.Body",
                    allOf(containsString("notif-test-bucket"), containsString("file.txt"))
                );
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", sqsAuth)
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", queueUrl)
                .post("/");
        }
    }

    @Test
    @Order(96)
    void cleanupNotificationBucket() {
        given().delete("/notif-test-bucket");
    }

    // --- PublicAccessBlock ---

    @Test
    @Order(97)
    void putPublicAccessBlockReturns200() {
        given().when().put("/test-bucket").then().statusCode(anyOf(equalTo(200), equalTo(409)));

        String xml = "<PublicAccessBlockConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<BlockPublicAcls>true</BlockPublicAcls>"
                + "<IgnorePublicAcls>true</IgnorePublicAcls>"
                + "<BlockPublicPolicy>true</BlockPublicPolicy>"
                + "<RestrictPublicBuckets>true</RestrictPublicBuckets>"
                + "</PublicAccessBlockConfiguration>";
        given()
            .body(xml)
        .when()
            .put("/test-bucket?publicAccessBlock")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(98)
    void getPublicAccessBlockReturnsStoredConfig() {
        given()
        .when()
            .get("/test-bucket?publicAccessBlock")
        .then()
            .statusCode(200)
            .body(containsString("BlockPublicAcls"))
            .body(containsString("true"));
    }

    @Test
    @Order(99)
    void deletePublicAccessBlockReturns204() {
        given()
        .when()
            .delete("/test-bucket?publicAccessBlock")
        .then()
            .statusCode(204);
    }

    @Test
    @Order(100)
    void getPublicAccessBlockAfterDeleteReturns404() {
        given()
        .when()
            .get("/test-bucket?publicAccessBlock")
        .then()
            .statusCode(404)
            .body(containsString("NoSuchPublicAccessBlockConfiguration"));
    }

    @Test
    @Order(104)
    void malformedAuthorizationHeaderIsIgnoredWhenAuthEnforcementDisabled() {
        String bucket = "auth-disabled-bucket";
        String key = "greeting.txt";
        given().when().put("/" + bucket).then().statusCode(200);
        given().body("Hello World from S3!").when().put("/" + bucket + "/" + key).then().statusCode(200);
        try {
            given()
                .header("Authorization", "not-a-valid-signature")
            .when()
                .get("/" + bucket + "/" + key)
            .then()
                .statusCode(200)
                .body(equalTo("Hello World from S3!"));

            given()
                .header("Authorization", "not-a-valid-signature")
            .when()
                .get("/" + bucket + "?list-type=2")
            .then()
                .statusCode(200)
                .body(containsString("<Key>" + key + "</Key>"));
        } finally {
            given().when().delete("/" + bucket + "/" + key);
            given().when().delete("/" + bucket);
        }
    }

    // --- ListObjectsV2 pagination ---

    @Test
    @Order(100)
    void listObjectsValidatesMaxKeys() {
        String bucket = "max-keys-test-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        given().body("a").when().put("/" + bucket + "/a.txt").then().statusCode(200);
        try {
            // max-keys=0 is a valid request for an empty page: no keys, and IsTruncated stays false
            // even though the bucket has objects.
            for (String query : List.of("?max-keys=0", "?list-type=2&max-keys=0")) {
                given()
                .when()
                    .get("/" + bucket + query)
                .then()
                    .statusCode(200)
                    .body(containsString("<MaxKeys>0</MaxKeys>"))
                    .body(containsString("<IsTruncated>false</IsTruncated>"))
                    .body(not(containsString("<Key>")))
                    .body(not(containsString("<NextContinuationToken>")));
            }
            given()
            .when()
                .get("/" + bucket + "?versions&max-keys=0")
            .then()
                .statusCode(200)
                .body(containsString("<MaxKeys>0</MaxKeys>"))
                .body(containsString("<IsTruncated>false</IsTruncated>"))
                .body(not(containsString("<Version>")));

            for (String invalid : List.of("-1", "abc", "2147483648")) {
                given()
                .when()
                    .get("/" + bucket + "?list-type=2&max-keys=" + invalid)
                .then()
                    .statusCode(400)
                    .body(containsString("<Code>InvalidArgument</Code>"))
                    .body(containsString("<ArgumentName>maxKeys</ArgumentName>"))
                    .body(containsString("<ArgumentValue>" + invalid + "</ArgumentValue>"));
            }
        } finally {
            given().when().delete("/" + bucket + "/a.txt");
            given().when().delete("/" + bucket);
        }
    }

    @Test
    @Order(101)
    void listObjectsV2StartAfterFiltersResults() {
        // bucket and objects from earlier test orders exist; add fresh ones in a dedicated bucket
        given().when().put("/pag-test-bucket").then().statusCode(200);
        given().body("a").when().put("/pag-test-bucket/a.txt").then().statusCode(200);
        given().body("b").when().put("/pag-test-bucket/b.txt").then().statusCode(200);
        given().body("c").when().put("/pag-test-bucket/c.txt").then().statusCode(200);

        given()
        .when()
            .get("/pag-test-bucket?list-type=2&start-after=a.txt")
        .then()
            .statusCode(200)
            .body(containsString("<StartAfter>a.txt</StartAfter>"))
            .body(not(containsString("<Key>a.txt</Key>")))
            .body(containsString("<Key>b.txt</Key>"))
            .body(containsString("<Key>c.txt</Key>"));
    }

    @Test
    @Order(102)
    void listObjectsV2ContinuationTokenPaginates() {
        // First page: max-keys=2
        String page1Body =
            given()
            .when()
                .get("/pag-test-bucket?list-type=2&max-keys=2")
            .then()
                .statusCode(200)
                .body(containsString("<IsTruncated>true</IsTruncated>"))
                .body(containsString("<NextContinuationToken>"))
                .extract().body().asString();

        // Extract NextContinuationToken
        int start = page1Body.indexOf("<NextContinuationToken>") + "<NextContinuationToken>".length();
        int end = page1Body.indexOf("</NextContinuationToken>");
        String token = page1Body.substring(start, end);

        // Second page using the token
        given()
        .when()
            .get("/pag-test-bucket?list-type=2&max-keys=2&continuation-token=" + token)
        .then()
            .statusCode(200)
            .body(containsString("<IsTruncated>false</IsTruncated>"))
            .body(containsString("<ContinuationToken>" + token + "</ContinuationToken>"))
            .body(containsString("<Key>c.txt</Key>"));
    }

    @Test
    @Order(103)
    void listObjectsV2EncodingTypeIsEchoed() {
        given()
        .when()
            .get("/pag-test-bucket?list-type=2&encoding-type=url")
        .then()
            .statusCode(200)
            .body(containsString("<EncodingType>url</EncodingType>"));
    }

    @Test
    @Order(118)
    void listObjectsV2PreservesPlusCharacter() {
        String bucket = "plus-test-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        try {
            // Put object with '+' in key (urlencoded to %2B in PUT request)
            given()
                .urlEncodingEnabled(false)
                .body("data")
            .when()
                .put("/" + bucket + "/run_id=2026-06-26T00:00:00%2B00:00/f.log")
            .then()
                .statusCode(200);

            // 1. GET/HEAD object using %2B should succeed
            given()
                .urlEncodingEnabled(false)
            .when()
                .get("/" + bucket + "/run_id=2026-06-26T00:00:00%2B00:00/f.log")
            .then()
                .statusCode(200)
                .body(equalTo("data"));

            // 2. list-objects-v2 without encoding-type should return key with literal '+'
            given()
            .when()
                .get("/" + bucket + "?list-type=2")
            .then()
                .statusCode(200)
                .body(containsString("<Key>run_id=2026-06-26T00:00:00+00:00/f.log</Key>"));

            // 3. list-objects-v2 with encoding-type=url should return key with '%2B'
            given()
            .when()
                .get("/" + bucket + "?list-type=2&encoding-type=url")
            .then()
                .statusCode(200)
                .body(containsString("<Key>run_id%3D2026-06-26T00%3A00%3A00%2B00%3A00/f.log</Key>"));

            // 4. list-objects-v2 with encoding-type=url and prefix/delimiter with '+' should return encoded fields
            given()
                .urlEncodingEnabled(false)
            .when()
                .get("/" + bucket + "?list-type=2&encoding-type=url&prefix=run_id=2026-06-26T00:00:00%2B00:00/&delimiter=%2B")
            .then()
                .statusCode(200)
                .body(containsString("<Prefix>run_id%3D2026-06-26T00%3A00%3A00%2B00%3A00/</Prefix>"))
                .body(containsString("<Delimiter>%2B</Delimiter>"))
                .body(containsString("<Key>run_id%3D2026-06-26T00%3A00%3A00%2B00%3A00/f.log</Key>"));
        } finally {
            given().urlEncodingEnabled(false).when().delete("/" + bucket + "/run_id=2026-06-26T00:00:00%2B00:00/f.log");
            given().when().delete("/" + bucket);
        }
    }

    @Test
    @Order(119)
    void listObjectsV2DoesNotDoubleDecodePercentEscapes() {
        String bucket = "double-decode-test-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        try {
            // Put object with literal '%20' in key (urlencoded to %2520 in PUT request)
            given()
                .urlEncodingEnabled(false)
                .body("data")
            .when()
                .put("/" + bucket + "/percent%2520test/f.log")
            .then()
                .statusCode(200);

            // 1. GET/HEAD object using %2520 should succeed
            given()
                .urlEncodingEnabled(false)
            .when()
                .get("/" + bucket + "/percent%2520test/f.log")
            .then()
                .statusCode(200)
                .body(equalTo("data"));

            // 2. list-objects-v2 without encoding-type should return key with literal '%20'
            given()
            .when()
                .get("/" + bucket + "?list-type=2")
            .then()
                .statusCode(200)
                .body(containsString("<Key>percent%20test/f.log</Key>"));

            // 3. list-objects-v2 with encoding-type=url should return key with '%2520'
            given()
            .when()
                .get("/" + bucket + "?list-type=2&encoding-type=url")
            .then()
                .statusCode(200)
                .body(containsString("<Key>percent%2520test/f.log</Key>"));

            // 4. list-objects-v2 with prefix with '%20' should return correct fields without double-decoding
            given()
                .urlEncodingEnabled(false)
            .when()
                .get("/" + bucket + "?list-type=2&encoding-type=url&prefix=percent%2520test/")
            .then()
                .statusCode(200)
                .body(containsString("<Prefix>percent%2520test/</Prefix>"))
                .body(containsString("<Key>percent%2520test/f.log</Key>"));
        } finally {
            given().urlEncodingEnabled(false).when().delete("/" + bucket + "/percent%2520test/f.log");
            given().when().delete("/" + bucket);
        }
    }

    @Test
    @Order(126)
    void listingsWithEncodingTypeUrlFormEncodeSpacesAndKeepSlashes() {
        String bucket = "form-encoding-test-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        try {
            given()
                .urlEncodingEnabled(false)
                .body("data")
            .when()
                .put("/" + bucket + "/runs/a%20b")
            .then()
                .statusCode(200);

            given()
            .when()
                .get("/" + bucket + "?list-type=2&encoding-type=url")
            .then()
                .statusCode(200)
                .body(containsString("<Key>runs/a+b</Key>"));

            given()
                .urlEncodingEnabled(false)
            .when()
                .get("/" + bucket + "?encoding-type=url&prefix=runs/a%20b&marker=runs/a%20a")
            .then()
                .statusCode(200)
                .body(containsString("<Prefix>runs/a+b</Prefix>"))
                .body(containsString("<Marker>runs/a+a</Marker>"))
                .body(containsString("<Key>runs/a+b</Key>"));

            given()
                .urlEncodingEnabled(false)
            .when()
                .get("/" + bucket + "?versions&encoding-type=url&prefix=runs/a%20b")
            .then()
                .statusCode(200)
                .body(containsString("<Key>runs/a+b</Key>"));

            given()
                .urlEncodingEnabled(false)
            .when()
                .get("/" + bucket + "?list-type=2&encoding-type=url&start-after=runs/a%20a")
            .then()
                .statusCode(200)
                .body(containsString("<StartAfter>runs/a+a</StartAfter>"));
        } finally {
            given().urlEncodingEnabled(false).when().delete("/" + bucket + "/runs/a%20b");
            given().when().delete("/" + bucket);
        }
    }

    @Test
    @Order(120)
    void listObjectVersionsSupportsDelimiterAndUrlEncoding() {
        String bucket = "versions-delimiter-test-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        try {
            given()
                .urlEncodingEnabled(false)
                .body("data1")
            .when()
                .put("/" + bucket + "/dir/one.txt")
            .then()
                .statusCode(200);

            given()
                .urlEncodingEnabled(false)
                .body("data2")
            .when()
                .put("/" + bucket + "/root.txt")
            .then()
                .statusCode(200);

            given()
            .when()
                .get("/" + bucket + "?versions&delimiter=/&encoding-type=url")
            .then()
                .statusCode(200)
                .body(containsString("<Delimiter>/</Delimiter>"))
                .body(containsString("<Prefix>dir/</Prefix>"))
                .body(containsString("<Key>root.txt</Key>"))
                .body(not(containsString("<Key>dir/one.txt</Key>")));
        } finally {
            given().urlEncodingEnabled(false).when().delete("/" + bucket + "/dir/one.txt");
            given().urlEncodingEnabled(false).when().delete("/" + bucket + "/root.txt");
            given().when().delete("/" + bucket);
        }
    }

    @Test
    @Order(121)
    void listObjectVersionsPagesCombinedVersionsAndPrefixes() {
        String bucket = "versions-pagination-test-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        try {
            given().urlEncodingEnabled(false).body("data1").when().put("/" + bucket + "/a/one.txt").then().statusCode(200);
            given().urlEncodingEnabled(false).body("data2").when().put("/" + bucket + "/b/two.txt").then().statusCode(200);

            // With max-keys=1, only 'a/' should be returned, IsTruncated should be true, and NextKeyMarker should be 'a/'
            given()
            .when()
                .get("/" + bucket + "?versions&delimiter=/&max-keys=1")
            .then()
                .statusCode(200)
                .body(containsString("<IsTruncated>true</IsTruncated>"))
                .body(containsString("<NextKeyMarker>a/</NextKeyMarker>"))
                .body(containsString("<Prefix>a/</Prefix>"))
                .body(not(containsString("<Prefix>b/</Prefix>")));
        } finally {
            given().urlEncodingEnabled(false).when().delete("/" + bucket + "/a/one.txt");
            given().urlEncodingEnabled(false).when().delete("/" + bucket + "/b/two.txt");
            given().when().delete("/" + bucket);
        }
    }

    @Test
    @Order(122)
    void listObjectVersionsPagesEachVersionEntry() {
        String bucket = "versions-entry-pagination-test-bucket";
        String firstVersionId = null;
        String secondVersionId = null;
        given().when().put("/" + bucket).then().statusCode(200);
        try {
            given()
                .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
            .when()
                .put("/" + bucket + "?versioning")
            .then()
                .statusCode(200);

            firstVersionId = given()
                .body("v1")
            .when()
                .put("/" + bucket + "/log.txt")
            .then()
                .statusCode(200)
                .header("x-amz-version-id", notNullValue())
                .extract().header("x-amz-version-id");
            secondVersionId = given()
                .body("v2")
            .when()
                .put("/" + bucket + "/log.txt")
            .then()
                .statusCode(200)
                .header("x-amz-version-id", notNullValue())
                .extract().header("x-amz-version-id");
            assertNotEquals(firstVersionId, secondVersionId);

            // max-keys bounds Version entries, not distinct keys, so the second version of the same
            // key spills onto the next page instead of riding along on the first one.
            String firstPage = given()
            .when()
                .get("/" + bucket + "?versions&max-keys=1")
            .then()
                .statusCode(200)
                .body(containsString("<IsTruncated>true</IsTruncated>"))
                .body(containsString("<NextKeyMarker>log.txt</NextKeyMarker>"))
                .extract().body().asString();
            assertEquals(1, countOccurrences(firstPage, "<Version>"));

            // Resuming inside a key needs the version id alongside the key marker.
            String nextVersionIdMarker = xmlElementValue(firstPage, "NextVersionIdMarker");
            assertNotNull(nextVersionIdMarker);
            String remainingVersionId =
                    nextVersionIdMarker.equals(firstVersionId) ? secondVersionId : firstVersionId;
            assertTrue(firstPage.contains("<VersionId>" + nextVersionIdMarker + "</VersionId>"));
            assertFalse(firstPage.contains("<VersionId>" + remainingVersionId + "</VersionId>"));

            String secondPage = given()
            .when()
                .get("/" + bucket + "?versions&max-keys=1&key-marker=log.txt&version-id-marker="
                        + nextVersionIdMarker)
            .then()
                .statusCode(200)
                .body(containsString("<IsTruncated>false</IsTruncated>"))
                .body(containsString("<VersionIdMarker>" + nextVersionIdMarker + "</VersionIdMarker>"))
                .body(containsString("<VersionId>" + remainingVersionId + "</VersionId>"))
                .extract().body().asString();
            assertEquals(1, countOccurrences(secondPage, "<Version>"));
            assertFalse(secondPage.contains("<VersionId>" + nextVersionIdMarker + "</VersionId>"));

            // A version-id marker on its own has no key to resume within, and AWS rejects it.
            given()
            .when()
                .get("/" + bucket + "?versions&version-id-marker=" + nextVersionIdMarker)
            .then()
                .statusCode(400)
                .body(containsString("<Code>InvalidArgument</Code>"));
        } finally {
            if (firstVersionId != null) {
                given().when().delete("/" + bucket + "/log.txt?versionId=" + firstVersionId);
            }
            if (secondVersionId != null) {
                given().when().delete("/" + bucket + "/log.txt?versionId=" + secondVersionId);
            }
            given().when().delete("/" + bucket);
        }
    }

    @Test
    @Order(104)
    void cleanupPaginationBucket() {
        given().when().delete("/pag-test-bucket/a.txt");
        given().when().delete("/pag-test-bucket/b.txt");
        given().when().delete("/pag-test-bucket/c.txt");
        given().when().delete("/pag-test-bucket");
    }

    @Test
    @Order(105)
    void getBucketLocation_usEast1ReturnsEmptyLocationConstraint() {
        String bucket = "location-us-east-1-bucket";

        given()
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + bucket + "?location")
        .then()
            .statusCode(200)
            .body(not(containsString("<?xml")))
            .body(containsString("<LocationConstraint"))
            .body(not(containsString("us-east-1")));

        given().when().delete("/" + bucket);
    }

    @Test
    @Order(106)
    void getBucketLocation_nonUsEast1ReturnsRegionInBody() {
        String bucket = "location-eu-central-bucket";
        String createBucketConfiguration = """
                <CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <LocationConstraint>eu-central-1</LocationConstraint>
                </CreateBucketConfiguration>
                """;

        given()
            .contentType("application/xml")
            .body(createBucketConfiguration)
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/" + bucket + "?location")
        .then()
            .statusCode(200)
            .body(not(containsString("<?xml")))
            .body(containsString("eu-central-1"));

        given().when().delete("/" + bucket);
    }
    @Test
    void pathTraversalAttemptsReturn400() {
        // 1. URL-encoded dots survival through Vertx but decoded by our extractObjectKey
        given()
                .urlEncodingEnabled(false)
                .pathParam("bucket", "test-bucket")
        .when()
                .get("/{bucket}/%2e%2e/%2e%2e/secret.txt")
        .then()
                .statusCode(400)
                .body(equalTo(""));

        // 2. Null byte (survives URL-decoding but fails java.nio.file.Path validation)
        given()
                .urlEncodingEnabled(false)
                .pathParam("bucket", "test-bucket")
        .when()
                .get("/{bucket}/%00.txt")
        .then()
                .statusCode(400)
                .body(containsString("InvalidKey"));

        // 3. Mixed-case percent-encoded traversal (%2E instead of %2e)
        //    Absolute paths like //etc/passwd are normalized by the HTTP server
        //    before reaching the controller, so they can't be tested via HTTP.
        //    They are caught at the service layer by the startsWith(bucketDir) guard.
        given()
                .urlEncodingEnabled(false)
                .pathParam("bucket", "test-bucket")
        .when()
                .get("/{bucket}/%2E%2E/%2E%2E/secret.txt")
        .then()
                .statusCode(400)
                .body(equalTo(""));
    }

    @Test
    @Order(107)
    void putObjectRejectsMismatchedCRC32() {
        given()
            .body("hello")
            .header("x-amz-checksum-crc32", "INVALID==")
        .when()
            .put("/test-bucket/checksum-crc32-test.txt")
        .then()
            .statusCode(400)
            .body(containsString("BadDigest"));
    }

    @Test
    @Order(108)
    void putObjectRejectsMismatchedCRC32C() {
        given()
            .body("hello")
            .header("x-amz-checksum-crc32c", "INVALID==")
        .when()
            .put("/test-bucket/checksum-crc32c-test.txt")
        .then()
            .statusCode(400)
            .body(containsString("BadDigest"));
    }

    @Test
    @Order(109)
    void putObjectRejectsMismatchedCRC64NVME() {
        given()
            .body("hello")
            .header("x-amz-checksum-crc64nvme", "INVALID==")
        .when()
            .put("/test-bucket/checksum-crc64nvme-test.txt")
        .then()
            .statusCode(400)
            .body(containsString("BadDigest"));
    }

    @Test
    @Order(110)
    void putObjectWithRawTraversalAboveBucketReturnsBadRequest() {
        given()
            .contentType("text/plain")
            .body("safe-data")
        .when()
            .put("/test-bucket/../../secret.txt")
        .then()
            .statusCode(400)
            .body(equalTo(""));
    }

    @Test
    @Order(111)
    void putObjectWithEncodedTraversalAboveBucketReturnsBadRequest() {
        given()
            .urlEncodingEnabled(false)
            .contentType("text/plain")
            .body("safe-data")
        .when()
            .put("/test-bucket/%2E%2E/%2E%2E/secret.txt")
        .then()
            .statusCode(400)
            .body(equalTo(""));
    }

    @Test
    @Order(112)
    void putObjectWithEncodedSlashTraversalAboveBucketReturnsBadRequest() {
        given()
            .urlEncodingEnabled(false)
            .contentType("text/plain")
            .body("safe-data")
        .when()
            .put("/test-bucket/%2E%2E%2Fsecret.txt")
        .then()
            .statusCode(400)
            .body(equalTo(""));
    }

    @Test
    @Order(113)
    void putObjectWithInternalTraversalSucceeds() {
        given()
            .urlEncodingEnabled(false)
            .contentType("text/plain")
            .body("safe-data")
        .when()
            .put("/test-bucket/docs/%2E%2E/file.txt")
        .then()
            .statusCode(200);

        given()
            .urlEncodingEnabled(false)
        .when()
            .get("/test-bucket/docs/%2E%2E/file.txt")
        .then()
            .statusCode(200)
            .body(equalTo("safe-data"));
    }

    @Test
    @Order(114)
    void listObjectsAllowsTraversalInQueryString() {
        given()
            .urlEncodingEnabled(false)
        .when()
            .get("/test-bucket?prefix=../x")
        .then()
            .statusCode(200)
            .body(containsString("ListBucketResult"));
    }

    @Test
    @Order(118)
    void putBucketEncryptionRefusesAKeyIdentifierWithALineBreakAndTheBucketKeepsWorking() {
        String body = "<ServerSideEncryptionConfiguration><Rule>"
                + "<ApplyServerSideEncryptionByDefault><SSEAlgorithm>aws:kms</SSEAlgorithm>"
                + "<KMSMasterKeyID>key\nid</KMSMasterKeyID></ApplyServerSideEncryptionByDefault>"
                + "</Rule></ServerSideEncryptionConfiguration>";
        given()
            .contentType("application/xml")
            .body(body)
        .when()
            .put("/test-bucket?encryption")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"));
        given()
            .contentType("text/plain")
            .body("safe-data")
        .when()
            .put("/test-bucket/plain.txt")
        .then()
            .statusCode(200);
        given()
        .when()
            .get("/test-bucket/plain.txt")
        .then()
            .statusCode(200)
            .body(containsString("safe-data"));
    }

    @Test
    @Order(115)
    void putObjectWithTraversalAfterBucketPrefixReturnsBadRequest() {
        given()
            .contentType("text/plain")
            .body("safe-data")
        .when()
            .put("/test-bucket/../secret.txt")
        .then()
            .statusCode(400)
            .body(equalTo(""));
    }

    @Test
    @Order(116)
    void bucketLogging_roundTripAndDisable() {
        String bucket = "bucket-logging-test";
        String targetBucket = "bucket-logging-target";

        given()
                .when().put("/" + bucket)
                .then().statusCode(200);

        given()
                .when().put("/" + targetBucket)
                .then().statusCode(200);

        given()
                .queryParam("logging", "")
                .when().get("/" + bucket)
                .then()
                .statusCode(200)
                .body(containsString("BucketLoggingStatus"))
                .body(not(containsString("LoggingEnabled")));

        String loggingXml = """
                <BucketLoggingStatus xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <LoggingEnabled xmlns:test="http://example.com/test" test:attr="value">
                    <TargetBucket>%s</TargetBucket>
                    <TargetPrefix>logs/</TargetPrefix>
                  </LoggingEnabled>
                </BucketLoggingStatus>
                """.formatted(targetBucket);

        given()
                .queryParam("logging", "")
                .body(loggingXml)
                .when().put("/" + bucket)
                .then()
                .statusCode(200);

        given()
                .queryParam("logging", "")
                .when().get("/" + bucket)
                .then()
                .statusCode(200)
                .body(containsString("LoggingEnabled"))
                .body(containsString(targetBucket))
                .body(containsString("logs/"));

        String disabledXml = """
                <BucketLoggingStatus xmlns="http://s3.amazonaws.com/doc/2006-03-01/"/>
                """;

        given()
                .queryParam("logging", "")
                .body(disabledXml)
                .when().put("/" + bucket)
                .then()
                .statusCode(200);

        given()
                .queryParam("logging", "")
                .when().get("/" + bucket)
                .then()
                .statusCode(200)
                .body(containsString("BucketLoggingStatus"))
                .body(not(containsString("LoggingEnabled")));
    }

    @Test
    @Order(117)
    void putObjectRejectsUnsupportedOrInvalidChecksumAlgorithms() {
        // 1. Valid but unsupported AWS checksum algorithm (SHA512) -> should return 400 InvalidRequest
        given()
            .body("hello")
            .header("x-amz-checksum-algorithm", "SHA512")
        .when()
            .put("/test-bucket/checksum-sha512-test.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidRequest"))
            .body(containsString("The checksum algorithm you specified is a valid AWS checksum algorithm, but is not currently supported by Floci"));

        // 2. Completely invalid checksum algorithm (FOO) -> should return 400 InvalidArgument
        given()
            .body("hello")
            .header("x-amz-checksum-algorithm", "FOO")
        .when()
            .put("/test-bucket/checksum-foo-test.txt")
        .then()
            .statusCode(400)
            .body(containsString("InvalidArgument"))
            .body(containsString("The checksum algorithm you specified is not supported."));
    }

    private static String customerKeyMd5(String customerKey) {
        try {
            byte[] md5 = MessageDigest.getInstance("MD5").digest(Base64.getDecoder().decode(customerKey));
            return Base64.getEncoder().encodeToString(md5);
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is not available", e);
        }
    }

    /** Creates {@code bucket} holding {@code greeting.txt}, the 20 bytes "Hello World from S3!". */
    private static void putGreeting(String bucket) {
        given().when().put("/" + bucket).then().statusCode(200);
        given().body("Hello World from S3!").when().put("/" + bucket + "/greeting.txt").then().statusCode(200);
    }

    private static void deleteGreeting(String bucket) {
        given().delete("/" + bucket + "/greeting.txt");
        given().delete("/" + bucket);
    }

    private static byte[] alphabetBytes(int size) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            bytes[i] = (byte) ('a' + (i % 26));
        }
        return bytes;
    }

    private static String asciiSlice(byte[] bytes, int start, int length) {
        return new String(bytes, start, length, StandardCharsets.US_ASCII);
    }

    private static int countOccurrences(String body, String token) {
        int count = 0;
        for (int idx = body.indexOf(token); idx >= 0; idx = body.indexOf(token, idx + token.length())) {
            count++;
        }
        return count;
    }

    /** Text of the first {@code <name>...</name>} element, or {@code null} when the element is absent. */
    private static String xmlElementValue(String body, String name) {
        String open = "<" + name + ">";
        int start = body.indexOf(open);
        if (start < 0) {
            return null;
        }
        int end = body.indexOf("</" + name + ">", start + open.length());
        return end < 0 ? null : body.substring(start + open.length(), end);
    }
}
