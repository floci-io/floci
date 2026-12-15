package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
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
    void putBucketTaggingRefusesAKeyGivenTwice() {
        String bucket = "tagset-dup-bucket";
        given().when().put("/" + bucket).then().statusCode(200);

        given()
            .contentType("application/xml")
            .body(DUPLICATE_KEYS)
        .when()
            .put("/" + bucket + "?tagging")
        .then()
            .statusCode(400)
            .body(containsString("<Code>InvalidTag</Code>"))
            .body(containsString("Cannot provide multiple Tags with the same key"));

        given().when().get("/" + bucket + "?tagging").then().statusCode(404);
    }
}
