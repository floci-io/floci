package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.StepFunctionsRequests.sfn;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

/**
 * {@code ListMapRuns} and {@code UpdateMapRun}. The items of each run are activity tasks, so a run stays in progress
 * until the test ends them.
 */
@QuarkusTest
class StepFunctionsMapRunsIntegrationTest {

    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/test-role";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final String name = "map-runs-" + UUID.randomUUID();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aRunInProgressIsListedAndFollowsItsNewSettings() {
        String activity = createActivity();
        String execution = start(activity, 3, Map.of("MaxConcurrency", 1, "Label", "Items"));
        String first = nextTask(activity);

        String mapRun = onlyMapRun(execution);
        sfn("ListMapRuns", Map.of("executionArn", execution)).then().statusCode(200)
                .body("mapRuns[0].executionArn", equalTo(execution))
                .body("mapRuns[0].mapRunArn", containsString(":mapRun:" + name + "/Items:"))
                .body("mapRuns[0].stateMachineArn",
                        equalTo("arn:aws:states:us-east-1:000000000000:stateMachine:" + name + "/Items"))
                .body("mapRuns[0].startDate", notNullValue())
                .body("mapRuns[0]", not(hasKey("stopDate")))
                .body("$", not(hasKey("nextToken")));
        describe(mapRun)
                .body("status", equalTo("RUNNING"))
                .body("$", not(hasKey("stopDate")))
                .body("maxConcurrency", equalTo(1))
                .body("itemCounts.running", equalTo(1))
                .body("itemCounts.pending", equalTo(2))
                .body("itemCounts.aborted", equalTo(0));

        update(mapRun, Map.of("maxConcurrency", 3)).statusCode(200).body("$", equalTo(Map.of()));
        String second = nextTask(activity);
        String third = nextTask(activity);
        describe(mapRun)
                .body("maxConcurrency", equalTo(3))
                .body("executionCounts.running", equalTo(3))
                .body("executionCounts.pending", equalTo(0));

        update(mapRun, Map.of("toleratedFailureCount", 1, "toleratedFailurePercentage", 50.5)).statusCode(200);
        fail(first);
        succeed(second);
        succeed(third);
        awaitStatus(execution, "SUCCEEDED");
        describe(mapRun)
                .body("status", equalTo("SUCCEEDED"))
                .body("stopDate", notNullValue())
                .body("toleratedFailureCount", equalTo(1))
                .body("toleratedFailurePercentage", equalTo(50.5f))
                .body("itemCounts.failed", equalTo(1))
                .body("itemCounts.succeeded", equalTo(2))
                .body("itemCounts.running", equalTo(0));
        sfn("ListMapRuns", Map.of("executionArn", execution)).then().body("mapRuns[0].stopDate", notNullValue());

        update(mapRun, Map.of("maxConcurrency", 2)).statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Cannot update completed MapRun " + mapRun))
                .body("reason", equalTo("CANNOT_UPDATE_COMPLETED_MAP_RUN"));
    }

    @Test
    void aToleranceTheFailedItemsAlreadyExceedFailsTheRun() {
        String activity = createActivity();
        String execution = start(activity, 2, Map.of("ToleratedFailureCount", 1));
        fail(nextTask(activity));
        nextTask(activity);
        String mapRun = onlyMapRun(execution);
        await().atMost(Duration.ofSeconds(10)).until(
                () -> describe(mapRun).extract().jsonPath().getInt("itemCounts.failed") == 1);

        update(mapRun, Map.of("toleratedFailureCount", 0)).statusCode(200);

        awaitStatus(execution, "FAILED");
        sfn("DescribeExecution", Map.of("executionArn", execution)).then()
                .body("error", equalTo("States.ExceedToleratedFailureThreshold"));
        describe(mapRun).body("status", equalTo("FAILED")).body("itemCounts.aborted", equalTo(1));
    }

    @Test
    void stoppingTheExecutionAbortsItsRun() {
        String activity = createActivity();
        String execution = start(activity, 2, Map.of());
        nextTask(activity);
        String mapRun = onlyMapRun(execution);

        sfn("StopExecution", Map.of("executionArn", execution)).then().statusCode(200);

        describe(mapRun)
                .body("status", equalTo("ABORTED"))
                .body("stopDate", notNullValue())
                .body("itemCounts.aborted", equalTo(2))
                .body("itemCounts.running", equalTo(0));
    }

    @Test
    void listMapRunsPagesTheRunsInTheOrderTheyStarted() {
        String execution = startMachine(Map.of("StartAt", "First", "States", Map.of(
                "First", map(Map.of("Type", "Pass", "End", true), Map.of("Label", "First", "Next", "Second")),
                "Second", map(Map.of("Type", "Pass", "End", true), Map.of("Label", "Second", "End", true)))), 1);
        awaitStatus(execution, "SUCCEEDED");

        JsonPath firstPage = sfn("ListMapRuns", Map.of("executionArn", execution, "maxResults", 1)).then()
                .statusCode(200)
                .body("mapRuns", hasSize(1))
                .body("mapRuns[0].mapRunArn", containsString("/First:"))
                .extract().jsonPath();
        sfn("ListMapRuns", Map.of("executionArn", execution, "nextToken", firstPage.getString("nextToken"))).then()
                .statusCode(200)
                .body("mapRuns", hasSize(1))
                .body("mapRuns[0].mapRunArn", containsString("/Second:"))
                .body("$", not(hasKey("nextToken")));
        sfn("ListMapRuns", Map.of("executionArn", execution, "nextToken", "other")).then().statusCode(400)
                .body("__type", equalTo("InvalidToken"));
    }

    @Test
    void anExecutionWithoutADistributedMapHasNoRuns() {
        String execution = startMachine(Map.of("StartAt", "Only", "States",
                Map.of("Only", Map.of("Type", "Pass", "End", true))), 1);
        sfn("ListMapRuns", Map.of("executionArn", execution)).then().statusCode(200).body("mapRuns", empty());
    }

    @Test
    void refusesWhatItCannotServe() {
        String unknown = "arn:aws:states:us-east-1:000000000000:execution:" + name + ":none";
        sfn("ListMapRuns", Map.of("executionArn", unknown)).then().statusCode(400)
                .body("__type", equalTo("ExecutionDoesNotExist"))
                .body("message", equalTo("Execution Does Not Exist: '" + unknown + "'"));
        sfn("ListMapRuns", Map.of("executionArn", "none")).then().statusCode(400)
                .body("__type", equalTo("InvalidArn"));
        sfn("ListMapRuns", Map.of()).then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("'executionArn' failed to satisfy constraint: Member must not be null"));

        String mapRun = "arn:aws:states:us-east-1:000000000000:mapRun:" + name + "/M:none";
        update(mapRun, Map.of("maxConcurrency", 1)).statusCode(400).body("__type", equalTo("ResourceNotFound"));
        update(unknown, Map.of("maxConcurrency", 1)).statusCode(400).body("__type", equalTo("InvalidArn"));
        update(mapRun, Map.of()).statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("reason", equalTo("MISSING_REQUIRED_PARAMETER"));
        update(mapRun, Map.of("maxConcurrency", -1)).statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("'maxConcurrency' failed to satisfy constraint"));
    }

    private String createActivity() {
        return sfn("CreateActivity", Map.of("name", name)).then().statusCode(200).extract().path("activityArn");
    }

    /** Starts an execution whose Distributed Map gives each of {@code items} items to {@code activity}. */
    private String start(String activity, int items, Map<String, Object> settings) {
        Map<String, Object> work = Map.of("Type", "Task", "Resource", activity, "End", true);
        Map<String, Object> state = map(work, settings);
        state.put("End", true);
        return startMachine(Map.of("StartAt", "Fan", "States", Map.of("Fan", state)), items);
    }

    private static Map<String, Object> map(Map<String, Object> work, Map<String, Object> settings) {
        Map<String, Object> state = new HashMap<>(settings);
        state.put("Type", "Map");
        state.put("ItemsPath", "$.items");
        state.put("ResultPath", null);
        state.put("ItemProcessor", Map.of(
                "ProcessorConfig", Map.of("Mode", "DISTRIBUTED", "ExecutionType", "STANDARD"),
                "StartAt", "Work", "States", Map.of("Work", work)));
        return state;
    }

    private String startMachine(Map<String, Object> definition, int items) {
        String machine = sfn("CreateStateMachine", Map.of("name", name, "roleArn", ROLE_ARN,
                "definition", MAPPER.writeValueAsString(definition))).then().statusCode(200)
                .extract().path("stateMachineArn");
        return sfn("StartExecution", Map.of("stateMachineArn", machine,
                "input", MAPPER.writeValueAsString(Map.of("items", Collections.nCopies(items, 1))))).then()
                .statusCode(200).extract().path("executionArn");
    }

    private static String nextTask(String activity) {
        return sfn("GetActivityTask", Map.of("activityArn", activity)).then().statusCode(200)
                .body("taskToken", notNullValue()).extract().path("taskToken");
    }

    private static void succeed(String token) {
        sfn("SendTaskSuccess", Map.of("taskToken", token, "output", "{}")).then().statusCode(200);
    }

    private static void fail(String token) {
        sfn("SendTaskFailure", Map.of("taskToken", token, "error", "Boom")).then().statusCode(200);
    }

    private static String onlyMapRun(String execution) {
        return sfn("ListMapRuns", Map.of("executionArn", execution)).then().statusCode(200)
                .body("mapRuns", hasSize(1)).extract().path("mapRuns[0].mapRunArn");
    }

    private static ValidatableResponse describe(String mapRun) {
        return sfn("DescribeMapRun", Map.of("mapRunArn", mapRun)).then().statusCode(200);
    }

    private static ValidatableResponse update(String mapRun, Map<String, Object> settings) {
        Map<String, Object> request = new HashMap<>(settings);
        request.put("mapRunArn", mapRun);
        return sfn("UpdateMapRun", request).then();
    }

    private static void awaitStatus(String execution, String status) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                sfn("DescribeExecution", Map.of("executionArn", execution)).then().body("status", equalTo(status)));
    }
}
