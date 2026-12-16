package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Integration tests for {@code DescribeMapRun}, reached both directly through the API and through
 * the {@code arn:aws:states:::aws-sdk:sfn:describeMapRun} Task integration.
 *
 * <p>Every asserted value was measured against us-east-1 with a distributed Map run of the same
 * shape. Every run is describable through the {@code mapRunArn} of its {@code MapRunStarted}
 * event. A run with a {@code ResultWriter} also returns that ARN in the Map result.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StepFunctionsDescribeMapRunIntegrationTest {

    private static final String SFN_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/test-role";
    private static final String ISO_INSTANT = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z";
    /** AWS reports an unbounded Map run as Integer.MAX_VALUE, not as the ASL default of 0. */
    private static final int UNBOUNDED_CONCURRENCY = 2147483647;
    private static final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private static String threeItemMapRunArn;
    private static String threeItemExecutionArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(0)
    void setup_runsADistributedMapOverThreeItems() throws Exception {
        createBucket("describe-map-run");
        String smArn = createStateMachine("describe-map-run-three", distributedMap(
                "[{\"n\": 1}, {\"n\": 2}, {\"n\": 3}]", "describe-map-run", null));

        threeItemExecutionArn = startExecution(smArn, "{}");
        Response describe = waitForTerminalState(threeItemExecutionArn);
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"),
                "cause: " + describe.jsonPath().getString("cause"));
        threeItemMapRunArn = mapper.readTree(describe.jsonPath().getString("output"))
                .path("MapRunArn").asString();
        assertTrue(threeItemMapRunArn.contains(":mapRun:describe-map-run-three/"),
                "unexpected MapRunArn: " + threeItemMapRunArn);
    }

    // ──────────────────────────── The API action ────────────────────────────

    @Test
    @Order(1)
    void describeMapRunReportsTheRunItsParentExecutionAndItsWindow() {
        Response response = describeMapRun(threeItemMapRunArn);
        response.then().statusCode(200);

        assertEquals(threeItemMapRunArn, response.jsonPath().getString("mapRunArn"));
        assertEquals(threeItemExecutionArn, response.jsonPath().getString("executionArn"));
        assertEquals("SUCCEEDED", response.jsonPath().getString("status"));

        // The wire response carries epoch seconds, as DescribeExecution does. The same instant in
        // epoch milliseconds is three orders of magnitude larger, which the upper bound rules out.
        double startDate = response.jsonPath().getDouble("startDate");
        double stopDate = response.jsonPath().getDouble("stopDate");
        assertTrue(startDate > 1.0e9 && startDate < 1.0e11,
                "startDate is not an epoch second: " + startDate);
        assertTrue(stopDate >= startDate && stopDate < 1.0e11,
                "stopDate is not an epoch second at or after startDate: " + stopDate);
    }

    @Test
    @Order(2)
    void describeMapRunReportsAnUnboundedMapAsIntegerMaxValue() {
        Response response = describeMapRun(threeItemMapRunArn);
        assertEquals(UNBOUNDED_CONCURRENCY, response.jsonPath().getInt("maxConcurrency"));
    }

    @Test
    @Order(3)
    void describeMapRunReportsZeroToleratedFailuresAndNoRedrive() {
        Response response = describeMapRun(threeItemMapRunArn);
        assertEquals(0.0, response.jsonPath().getDouble("toleratedFailurePercentage"));
        assertEquals(0, response.jsonPath().getInt("toleratedFailureCount"));
        assertEquals(0, response.jsonPath().getInt("redriveCount"));
        assertFalse(response.jsonPath().getMap("$").containsKey("redriveDate"),
                "redriveDate is absent until a run is redriven");
    }

    @Test
    @Order(4)
    void describeMapRunCountsEveryItemAsSucceededAndWritten() {
        Response response = describeMapRun(threeItemMapRunArn);
        assertCounters(response, "itemCounts", 3);
    }

    @Test
    @Order(5)
    void describeMapRunReportsOneChildExecutionPerItem() {
        Response response = describeMapRun(threeItemMapRunArn);
        assertCounters(response, "executionCounts", 3);
    }

    @Test
    @Order(6)
    void describeMapRunCountsTheItemsOfThatRunRatherThanAFixedNumber() throws Exception {
        createBucket("describe-map-run-five");
        String smArn = createStateMachine("describe-map-run-five", distributedMap(
                "[{\"n\": 1}, {\"n\": 2}, {\"n\": 3}, {\"n\": 4}, {\"n\": 5}]",
                "describe-map-run-five", 2));

        Response describe = waitForTerminalState(startExecution(smArn, "{}"));
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"),
                "cause: " + describe.jsonPath().getString("cause"));
        String mapRunArn = mapper.readTree(describe.jsonPath().getString("output"))
                .path("MapRunArn").asString();

        Response response = describeMapRun(mapRunArn);
        response.then().statusCode(200);
        assertCounters(response, "itemCounts", 5);
        assertCounters(response, "executionCounts", 5);
        assertEquals(2, response.jsonPath().getInt("maxConcurrency"),
                "an explicit MaxConcurrency is reported as declared");
    }

    @Test
    @Order(7)
    void describeMapRunOnAnUnknownArnReturnsResourceNotFound() {
        String unknown = "arn:aws:states:us-east-1:000000000000:mapRun:describe-map-run-three/"
                + "00000000-0000-0000-0000-000000000000:11111111-1111-1111-1111-111111111111";
        Response response = describeMapRun(unknown);

        response.then().statusCode(400);
        assertEquals("ResourceNotFound", response.jsonPath().getString("__type"));
        assertEquals("Resource not found: '" + unknown + "'",
                response.jsonPath().getString("message"));
    }

    // ──────────────────────────── The Task integration ────────────────────────────

    @Test
    @Order(8)
    void describeMapRunTaskReturnsThePascalCaseResponseWithIsoDates() throws Exception {
        String smArn = createStateMachine("describe-map-run-task", """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Describe",
                  "States": {
                    "Describe": {
                      "Type": "Task",
                      "Resource": "arn:aws:states:::aws-sdk:sfn:describeMapRun",
                      "Arguments": {"MapRunArn": "MAP_RUN_ARN"},
                      "End": true
                    }
                  }
                }
                """.replace("MAP_RUN_ARN", threeItemMapRunArn));

        Response describe = waitForTerminalState(startExecution(smArn, "{}"));
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"),
                "cause: " + describe.jsonPath().getString("cause"));
        JsonNode result = mapper.readTree(describe.jsonPath().getString("output"));

        assertEquals(threeItemMapRunArn, result.path("MapRunArn").asString());
        assertEquals(threeItemExecutionArn, result.path("ExecutionArn").asString());
        assertEquals("SUCCEEDED", result.path("Status").asString());
        assertEquals(UNBOUNDED_CONCURRENCY, result.path("MaxConcurrency").asInt());
        assertEquals(0, result.path("ToleratedFailureCount").asInt());
        assertEquals(0.0, result.path("ToleratedFailurePercentage").asDouble());
        assertEquals(0, result.path("RedriveCount").asInt());
        assertFalse(result.has("RedriveDate"), "RedriveDate is absent until a run is redriven");

        // The aws-sdk: family renders a timestamp as the SDK's ISO-8601, not as epoch seconds.
        assertTrue(result.path("StartDate").asString().matches(ISO_INSTANT),
                "StartDate is not the SDK's ISO-8601 rendering: " + result.path("StartDate"));
        assertTrue(result.path("StopDate").asString().matches(ISO_INSTANT),
                "StopDate is not the SDK's ISO-8601 rendering: " + result.path("StopDate"));

        assertTaskCounters(result.path("ItemCounts"), 3);
        assertTaskCounters(result.path("ExecutionCounts"), 3);
    }

    @Test
    @Order(9)
    void describeMapRunTaskOnAnUnknownArnFailsWithTheSdkExceptionName() {
        String unknown = "arn:aws:states:us-east-1:000000000000:mapRun:describe-map-run-three/"
                + "00000000-0000-0000-0000-000000000000:22222222-2222-2222-2222-222222222222";
        String smArn = createStateMachine("describe-map-run-task-unknown", """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Describe",
                  "States": {
                    "Describe": {
                      "Type": "Task",
                      "Resource": "arn:aws:states:::aws-sdk:sfn:describeMapRun",
                      "Arguments": {"MapRunArn": "MAP_RUN_ARN"},
                      "End": true
                    }
                  }
                }
                """.replace("MAP_RUN_ARN", unknown));

        Response describe = waitForTerminalState(startExecution(smArn, "{}"));
        assertEquals("FAILED", describe.jsonPath().getString("status"));
        assertEquals("Sfn.ResourceNotFoundException", describe.jsonPath().getString("error"));
        assertEquals("Resource not found: '" + unknown + "'",
                describe.jsonPath().getString("cause"));
    }

    // ──────────────────────────── Helpers ────────────────────────────

    /**
     * The ten counters of a Map run all of whose items succeeded, as measured on us-east-1: every
     * item is counted once under {@code succeeded}, {@code total} and {@code resultsWritten}.
     */
    private static void assertCounters(Response response, String set, int items) {
        assertEquals(0, response.jsonPath().getInt(set + ".pending"));
        assertEquals(0, response.jsonPath().getInt(set + ".running"));
        assertEquals(items, response.jsonPath().getInt(set + ".succeeded"));
        assertEquals(0, response.jsonPath().getInt(set + ".failed"));
        assertEquals(0, response.jsonPath().getInt(set + ".timedOut"));
        assertEquals(0, response.jsonPath().getInt(set + ".aborted"));
        assertEquals(items, response.jsonPath().getInt(set + ".total"));
        assertEquals(items, response.jsonPath().getInt(set + ".resultsWritten"));
        assertEquals(0, response.jsonPath().getInt(set + ".failuresNotRedrivable"));
        assertEquals(0, response.jsonPath().getInt(set + ".pendingRedrive"));
    }

    @Test
    @Order(10)
    void describeMapRunResolvesTheArnOfAMapWithoutResultWriter() throws Exception {
        String smArn = createStateMachine("describe-map-run-no-writer", distributedMapWithoutWriter(
                "[1, 2]", "Keep", "{\"Keep\": {\"Type\": \"Pass\", \"End\": true}}"));
        String execArn = startExecution(smArn, "{}");
        Response describe = waitForTerminalState(execArn);
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"),
                "cause: " + describe.jsonPath().getString("cause"));

        String mapRunArn = mapRunArnFromHistory(execArn);
        Response response = describeMapRun(mapRunArn);
        response.then().statusCode(200);
        assertEquals(mapRunArn, response.jsonPath().getString("mapRunArn"));
        assertEquals(execArn, response.jsonPath().getString("executionArn"));
        assertEquals("SUCCEEDED", response.jsonPath().getString("status"));
        assertCounters(response, "itemCounts", 2);
        assertCounters(response, "executionCounts", 2);
    }

    @Test
    @Order(11)
    void describeMapRunReportsARunWhoseItemFailed() throws Exception {
        String smArn = createStateMachine("describe-map-run-failed", distributedMapWithoutWriter(
                "[1]", "Boom", "{\"Boom\": {\"Type\": \"Fail\", \"Error\": \"Boom\", \"Cause\": \"item failed\"}}"));
        String execArn = startExecution(smArn, "{}");
        assertEquals("FAILED", waitForTerminalState(execArn).jsonPath().getString("status"));

        Response response = describeMapRun(mapRunArnFromHistory(execArn));
        response.then().statusCode(200);
        assertEquals("FAILED", response.jsonPath().getString("status"));
        assertEquals(0, response.jsonPath().getInt("itemCounts.succeeded"));
        assertEquals(1, response.jsonPath().getInt("itemCounts.failed"));
        assertEquals(0, response.jsonPath().getInt("itemCounts.aborted"));
        assertEquals(1, response.jsonPath().getInt("itemCounts.total"));
        assertEquals(1, response.jsonPath().getInt("itemCounts.resultsWritten"));
    }

    private static void assertTaskCounters(JsonNode counts, int items) {
        assertEquals(0, counts.path("Pending").asInt());
        assertEquals(0, counts.path("Running").asInt());
        assertEquals(items, counts.path("Succeeded").asInt());
        assertEquals(0, counts.path("Failed").asInt());
        assertEquals(0, counts.path("TimedOut").asInt());
        assertEquals(0, counts.path("Aborted").asInt());
        assertEquals(items, counts.path("Total").asInt());
        assertEquals(items, counts.path("ResultsWritten").asInt());
        assertEquals(0, counts.path("FailuresNotRedrivable").asInt());
        assertEquals(0, counts.path("PendingRedrive").asInt());
        assertEquals(10, counts.size(), "a counter set carries exactly ten fields");
    }

    /**
     * itemCounts counts items and executionCounts counts child executions, which an ItemBatcher run
     * is the only shape to tell apart. The split follows the documented ItemBatcher semantics rather
     * than a measured run.
     */
    @Test
    @Order(12)
    void describeMapRunCountsBatchedItemsAndExecutionsSeparately() throws Exception {
        String definition = """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Fan",
                  "States": {
                    "Fan": {
                      "Type": "Map",
                      "End": true,
                      "Items": [{"n": 1}, {"n": 2}, {"n": 3}, {"n": 4}, {"n": 5}],
                      "ItemBatcher": {"MaxItemsPerBatch": 2},
                      "ItemProcessor": {
                        "ProcessorConfig": {"Mode": "DISTRIBUTED", "ExecutionType": "STANDARD"},
                        "StartAt": "Keep",
                        "States": {"Keep": {"Type": "Pass", "End": true}}
                      }
                    }
                  }
                }
                """;

        String smArn = createStateMachine("describe-map-run-batched", definition);
        String execArn = startExecution(smArn, "{}");
        Response describe = waitForTerminalState(execArn);
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"),
                "cause: " + describe.jsonPath().getString("cause"));

        Response response = describeMapRun(mapRunArnFromHistory(execArn));
        response.then().statusCode(200);
        assertEquals(5, response.jsonPath().getInt("itemCounts.total"));
        assertEquals(5, response.jsonPath().getInt("itemCounts.succeeded"));
        assertEquals(3, response.jsonPath().getInt("executionCounts.total"));
        assertEquals(3, response.jsonPath().getInt("executionCounts.succeeded"));
    }

    /** The reported tolerances are the ones the Map state declared, not a measured run. */
    @Test
    @Order(13)
    void describeMapRunReportsTheDeclaredTolerances() throws Exception {
        String definition = """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Fan",
                  "States": {
                    "Fan": {
                      "Type": "Map",
                      "End": true,
                      "Items": [{"n": 1}, {"n": 2}],
                      "ToleratedFailureCount": 2,
                      "ToleratedFailurePercentage": 50,
                      "ItemProcessor": {
                        "ProcessorConfig": {"Mode": "DISTRIBUTED", "ExecutionType": "STANDARD"},
                        "StartAt": "Keep",
                        "States": {"Keep": {"Type": "Pass", "End": true}}
                      }
                    }
                  }
                }
                """;

        String smArn = createStateMachine("describe-map-run-tolerances", definition);
        String execArn = startExecution(smArn, "{}");
        Response describe = waitForTerminalState(execArn);
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"),
                "cause: " + describe.jsonPath().getString("cause"));

        Response response = describeMapRun(mapRunArnFromHistory(execArn));
        response.then().statusCode(200);
        assertEquals(2, response.jsonPath().getInt("toleratedFailureCount"));
        assertEquals(50.0, response.jsonPath().getDouble("toleratedFailurePercentage"));
    }

    /** A decimal percentage is reported as declared, not truncated to an integer. */
    @Test
    @Order(14)
    void describeMapRunReportsADecimalToleratedFailurePercentage() throws Exception {
        String definition = """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Fan",
                  "States": {
                    "Fan": {
                      "Type": "Map",
                      "End": true,
                      "Items": [{"n": 1}, {"n": 2}],
                      "ToleratedFailurePercentage": 12.5,
                      "ItemProcessor": {
                        "ProcessorConfig": {"Mode": "DISTRIBUTED", "ExecutionType": "STANDARD"},
                        "StartAt": "Keep",
                        "States": {"Keep": {"Type": "Pass", "End": true}}
                      }
                    }
                  }
                }
                """;

        String smArn = createStateMachine("describe-map-run-decimal-percentage", definition);
        String execArn = startExecution(smArn, "{}");
        Response describe = waitForTerminalState(execArn);
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"),
                "cause: " + describe.jsonPath().getString("cause"));

        Response response = describeMapRun(mapRunArnFromHistory(execArn));
        response.then().statusCode(200);
        assertEquals(12.5, response.jsonPath().getDouble("toleratedFailurePercentage"));
    }

    private static String distributedMap(String items, String bucket, Integer maxConcurrency) {
        return """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Fan",
                  "States": {
                    "Fan": {
                      "Type": "Map",
                      "End": true,
                      "Items": ITEMS,
                      CONCURRENCY
                      "ItemProcessor": {
                        "ProcessorConfig": {"Mode": "DISTRIBUTED", "ExecutionType": "STANDARD"},
                        "StartAt": "Keep",
                        "States": {"Keep": {"Type": "Pass", "End": true}}
                      },
                      "ResultWriter": {
                        "Resource": "arn:aws:states:::s3:putObject",
                        "Arguments": {"Bucket": "BUCKET", "Prefix": "out"}
                      }
                    }
                  }
                }
                """
                .replace("ITEMS", items)
                .replace("CONCURRENCY",
                        maxConcurrency == null ? "" : "\"MaxConcurrency\": " + maxConcurrency + ",")
                .replace("BUCKET", bucket);
    }

    private static String distributedMapWithoutWriter(String items, String startAt, String states) {
        return """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Fan",
                  "States": {
                    "Fan": {
                      "Type": "Map",
                      "End": true,
                      "Items": ITEMS,
                      "ItemProcessor": {
                        "ProcessorConfig": {"Mode": "DISTRIBUTED", "ExecutionType": "STANDARD"},
                        "StartAt": "START_AT",
                        "States": STATES
                      }
                    }
                  }
                }
                """.replace("ITEMS", items).replace("START_AT", startAt).replace("STATES", states);
    }

    private static String mapRunArnFromHistory(String execArn) throws Exception {
        Response history = given()
                .header("X-Amz-Target", "AWSStepFunctions.GetExecutionHistory")
                .contentType(SFN_CONTENT_TYPE)
                .body("""
                        {"executionArn": "%s"}
                        """.formatted(execArn))
                .when().post("/");
        history.then().statusCode(200);
        for (JsonNode event : mapper.readTree(history.asString()).path("events")) {
            if ("MapRunStarted".equals(event.path("type").asString())) {
                return event.path("mapRunStartedEventDetails").path("mapRunArn").asString();
            }
        }
        return fail("no MapRunStarted event in the history of " + execArn);
    }

    private static Response describeMapRun(String mapRunArn) {
        return given()
                .header("X-Amz-Target", "AWSStepFunctions.DescribeMapRun")
                .contentType(SFN_CONTENT_TYPE)
                .body("""
                        {"mapRunArn": "%s"}
                        """.formatted(mapRunArn))
                .when().post("/");
    }

    private static void createBucket(String bucket) {
        given().when().put("/" + bucket).then().statusCode(200);
    }

    private static String createStateMachine(String name, String definition) {
        Response resp = given()
                .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine")
                .contentType(SFN_CONTENT_TYPE)
                .body("""
                        {"name": "%s", "roleArn": "%s", "definition": %s}
                        """.formatted(name, ROLE_ARN, quote(definition)))
                .when().post("/");
        resp.then().statusCode(200);
        return resp.jsonPath().getString("stateMachineArn");
    }

    private static String startExecution(String smArn, String input) {
        Response resp = given()
                .header("X-Amz-Target", "AWSStepFunctions.StartExecution")
                .contentType(SFN_CONTENT_TYPE)
                .body("""
                        {"stateMachineArn": "%s", "input": %s}
                        """.formatted(smArn, quote(input)))
                .when().post("/");
        resp.then().statusCode(200);
        return resp.jsonPath().getString("executionArn");
    }

    private static Response describeExecution(String execArn) {
        return given()
                .header("X-Amz-Target", "AWSStepFunctions.DescribeExecution")
                .contentType(SFN_CONTENT_TYPE)
                .body("""
                        {"executionArn": "%s"}
                        """.formatted(execArn))
                .when().post("/");
    }

    private static Response waitForTerminalState(String execArn) {
        for (int i = 0; i < 150; i++) {
            Response resp = describeExecution(execArn);
            if (!"RUNNING".equals(resp.jsonPath().getString("status"))) {
                return resp;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Interrupted while waiting for execution " + execArn);
            }
        }
        fail("Execution did not complete within timeout: " + execArn);
        return null;
    }

    private static String quote(String raw) {
        return "\"" + raw
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t")
                + "\"";
    }
}
