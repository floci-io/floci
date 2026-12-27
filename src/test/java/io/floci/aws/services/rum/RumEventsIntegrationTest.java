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
import java.util.List;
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

    @Test
    void aMonitorSendsItsCustomMetricsToCloudWatch() {
        String name = "rum-metrics-" + UUID.randomUUID();
        String metric = "Visits-" + UUID.randomUUID();
        String metrics = "/rummetrics/" + name + "/metrics";
        String destinations = "/rummetrics/" + name + "/metricsdestination";
        String id = signed().body("{\"Name\":\"" + name + "\",\"Domain\":\"example.com\"}").post("/appmonitor")
                .then().statusCode(200).extract().path("Id");
        try {
            signed().body("{\"Destination\":\"CloudWatch\"}").post(destinations).then().statusCode(200);
            signed().get(destinations).then().statusCode(200).body("Destinations", hasSize(1))
                    .body("Destinations[0].Destination", equalTo("CloudWatch"));
            String definition = signed().body("""
                    {"Destination": "CloudWatch", "MetricDefinitions": [
                      {"Name": "%s", "Namespace": "Shop", "ValueKey": "event_details.visits", "UnitLabel": "Count"},
                      {"Name": "NotExtended"}
                    ]}
                    """.formatted(metric)).post(metrics).then().statusCode(200)
                    .body("MetricDefinitions", hasSize(1)).body("MetricDefinitions[0].Name", equalTo(metric))
                    .body("Errors", hasSize(1)).body("Errors[0].MetricDefinition.Name", equalTo("NotExtended"))
                    .body("Errors[0].ErrorCode", equalTo("ValidationException"))
                    .extract().path("MetricDefinitions[0].MetricDefinitionId");

            signed().body("""
                    {
                      "BatchId": "%1$s", "AppMonitorDetails": {}, "UserDetails": {},
                      "RumEvents": [{"id": "%1$s", "timestamp": %2$d, "type": "visit", "details": "{\\"visits\\":7}"}]
                    }
                    """.formatted(UUID.randomUUID(), clock.millis() / 1000)).post("/appmonitors/" + id + "/").then()
                    .statusCode(200);
            given().header("Authorization", PartitionMatrix.sigV4Auth("us-east-1", "monitoring"))
                    .contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "ListMetrics").formParam("Namespace", "RUM/CustomMetrics/Shop")
                    .formParam("MetricName", metric).post("/").then().statusCode(200).body(containsString(metric));

            signed().body("""
                    {"Destination": "CloudWatch", "MetricDefinitionId": "%s",
                     "MetricDefinition": {"Name": "Renamed", "Namespace": "Shop"}}
                    """.formatted(definition)).patch(metrics).then().statusCode(200);
            signed().queryParam("destination", "CloudWatch").get(metrics).then().statusCode(200)
                    .body("MetricDefinitions", hasSize(1)).body("MetricDefinitions[0].Name", equalTo("Renamed"));
            signed().queryParam("destination", "CloudWatch").queryParam("metricDefinitionIds", definition, "none")
                    .delete(metrics).then().statusCode(200).body("MetricDefinitionIds", equalTo(List.of(definition)))
                    .body("Errors[0].MetricDefinitionId", equalTo("none"));
            signed().queryParam("destination", "CloudWatch").delete(destinations).then().statusCode(200);
            signed().queryParam("destination", "CloudWatch").get(metrics).then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"));
        } finally {
            signed().delete("/appmonitor/" + name).then().statusCode(200);
        }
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
