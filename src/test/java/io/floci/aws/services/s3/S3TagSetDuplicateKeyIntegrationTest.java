package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

@QuarkusTest
class S3TagSetDuplicateKeyIntegrationTest {

    private static final String DUPLICATE_KEYS = "<Tagging><TagSet>"
            + "<Tag><Key>a</Key><Value>1</Value></Tag>"
            + "<Tag><Key>a</Key><Value>2</Value></Tag>"
            + "</TagSet></Tagging>";

    @Test
    void putObjectTaggingRefusesAKeyGivenTwiceAndKeepsTheStoredTags() {
        String bucket = "tagset-dup-object";
        given().when().put("/" + bucket).then().statusCode(200);
        given().body("data").when().put("/" + bucket + "/obj").then().statusCode(200);
        given()
            .contentType("application/xml")
            .body("<Tagging><TagSet><Tag><Key>team</Key><Value>backend</Value></Tag></TagSet></Tagging>")
        .when()
            .put("/" + bucket + "/obj?tagging")
        .then()
            .statusCode(200);

        given()
            .contentType("application/xml")
            .body(DUPLICATE_KEYS)
        .when()
            .put("/" + bucket + "/obj?tagging")
        .then()
            .statusCode(400)
            .body(containsString("<Code>InvalidTag</Code>"))
            .body(containsString("Cannot provide multiple Tags with the same key"));

        given()
        .when()
            .get("/" + bucket + "/obj?tagging")
        .then()
            .statusCode(200)
            .body(containsString("<Key>team</Key>"));
    }

    @Test
    void putBucketTaggingRefusesAKeyGivenTwiceAndKeepsTheStoredTags() {
        String bucket = "tagset-dup-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        putBucketTags(bucket, "<Tagging><TagSet><Tag><Key>team</Key><Value>backend</Value></Tag></TagSet></Tagging>")
            .then().statusCode(204);

        putBucketTags(bucket, DUPLICATE_KEYS)
            .then()
            .statusCode(400)
            .body(containsString("<Code>InvalidTag</Code>"))
            .body(containsString("Cannot provide multiple Tags with the same key"));

        given().when().get("/" + bucket + "?tagging").then().statusCode(200)
            .body(containsString("<Key>team</Key>"))
            .body(containsString("<Value>backend</Value>"));
    }

    @Test
    void putBucketTaggingRefusesEmptyKeysAndKeepsTheStoredTags() {
        String bucket = "tagset-empty-key-bucket";
        given().when().put("/" + bucket).then().statusCode(200);
        putBucketTags(bucket, "<Tagging><TagSet><Tag><Key>team</Key><Value>backend</Value></Tag></TagSet></Tagging>")
            .then().statusCode(204);

        putBucketTags(bucket, "<Tagging><TagSet><Tag><Key></Key><Value>1</Value></Tag>"
                + "<Tag><Key></Key><Value>2</Value></Tag></TagSet></Tagging>")
            .then().statusCode(400);

        given().when().get("/" + bucket + "?tagging").then().statusCode(200)
            .body(containsString("<Key>team</Key>"));
    }

    private static Response putBucketTags(String bucket, String body) {
        return given().contentType("application/xml").body(body).when().put("/" + bucket + "?tagging");
    }
}
