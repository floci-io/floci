package io.floci.aws.services.rum;

import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

@QuarkusTest
class RumEventsIntegrationTest {

    private static final String NAME = "rum-events-" + UUID.randomUUID();
    private static final String UUID_1 = "11111111-1111-1111-1111-111111111111";

    /** The clock the service reads, which the tests move on their own. */
    @Inject
    Clock clock;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void eventsPolicyAndTagsOfAMonitor() {
        String id = signed().body("{\"Name\":\"" + NAME + "\",\"Domain\":\"example.com\"}").post("/appmonitor")
                .then().statusCode(200).extract().path("Id");

        try {
            long now = clock.millis();
            signed().body("""
                    {
                      "BatchId": "%1$s",
                      "AppMonitorDetails": {"id": "%2$s", "version": "1.0.0"},
                      "UserDetails": {"userId": "%1$s", "sessionId": "%1$s"},
                      "RumEvents": [{
                        "id": "%1$s", "timestamp": %3$d, "type": "com.amazon.rum.page_view_event",
                        "metadata": "{\\"browserName\\":\\"Chrome\\"}", "details": "{\\"pageId\\":\\"/\\"}"
                      }]
                    }
                    """.formatted(UUID_1, id, now / 1000)).post("/appmonitors/" + id + "/").then().statusCode(200)
                    .body(equalTo(""));
            signed().body("""
                    {"TimeRange": {"After": %d}, "Filters": [{"Name": "Browser", "Values": ["Chrome"]}]}
                    """.formatted(now - 60_000)).post("/appmonitor/" + NAME + "/data").then().statusCode(200)
                    .body("Events", hasSize(1)).body("Events[0]", containsString("com.amazon.rum.page_view_event"));
            signed().body("{}").post("/appmonitor/" + NAME + "/data").then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));

            String policy = "{\\\"Version\\\":\\\"2012-10-17\\\",\\\"Statement\\\":[]}";
            signed().body("{\"PolicyDocument\":\"" + policy + "\",\"PolicyRevisionId\":\"one\"}")
                    .put("/appmonitor/" + NAME + "/policy").then().statusCode(200)
                    .body("PolicyRevisionId", equalTo("one"));
            signed().get("/appmonitor/" + NAME + "/policy").then().statusCode(200)
                    .body("PolicyDocument", containsString("2012-10-17"));
            signed().queryParam("policyRevisionId", "two").delete("/appmonitor/" + NAME + "/policy").then()
                    .statusCode(400).body("__type", equalTo("InvalidPolicyRevisionIdException"));
            signed().queryParam("policyRevisionId", "one").delete("/appmonitor/" + NAME + "/policy").then()
                    .statusCode(200).body("PolicyRevisionId", equalTo("one"));

            String arn = "arn:aws:rum:us-east-1:000000000000:appmonitor/" + NAME;
            String tags = "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
            encoded().body("{\"Tags\":{\"team\":\"web\",\"stage\":\"dev\"}}").post(tags).then().statusCode(200);
            encoded().body("{}").post(tags).then().statusCode(400).body("__type", equalTo("ValidationException"));
            encoded().delete(tags).then().statusCode(400).body("__type", equalTo("ValidationException"));
            encoded().queryParam("tagKeys", "stage").delete(tags).then().statusCode(200);
            encoded().get(tags).then().statusCode(200).body("ResourceArn", equalTo(arn))
                    .body("Tags.team", equalTo("web")).body("Tags", not(hasKey("stage")));
        } finally {
            signed().delete("/appmonitor/" + NAME).then().statusCode(200);
        }
        signed().body("{\"TimeRange\":{\"After\":0}}").post("/appmonitor/" + NAME + "/data").then().statusCode(404);
    }

    /** A request whose path the test has encoded itself. */
    private static RequestSpecification encoded() {
        return signed().urlEncodingEnabled(false);
    }

    private static RequestSpecification signed() {
        return given().header("Authorization", PartitionMatrix.sigV4Auth("us-east-1", "rum"))
                .contentType("application/json");
    }
}
