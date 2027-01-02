package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * A PutEvents whose entry gives its {@code Source} or {@code DetailType} as a structure or a list is
 * refused before any entry is published, where the handler published it with an empty source that no
 * IAM condition key had carried.
 */
@QuarkusTest
class EventBridgePutEventsShapeIntegrationTest {

    @BeforeEach
    void sendJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anEntryWhoseSourceIsAStructureIsRefused() {
        putEvents("{\"Entries\":[{\"Source\":{\"a\":1},\"DetailType\":\"d\",\"Detail\":\"{}\"}]}")
                .statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo("Start of structure or map found where not expected"));
    }

    @Test
    void anEntryWhoseDetailTypeIsAListIsRefused() {
        putEvents("{\"Entries\":[{\"Source\":\"s\",\"DetailType\":[\"d\"],\"Detail\":\"{}\"}]}")
                .statusCode(400)
                .body("__type", equalTo("SerializationException"));
    }

    @Test
    void aWellTypedEntryIsPublished() {
        putEvents("{\"Entries\":[{\"Source\":\"s\",\"DetailType\":\"d\",\"Detail\":\"{}\"}]}")
                .statusCode(200)
                .body("FailedEntryCount", equalTo(0));
    }

    private static ValidatableResponse putEvents(String body) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSEvents.PutEvents")
                .body(body)
                .when().post("/")
                .then();
    }
}
