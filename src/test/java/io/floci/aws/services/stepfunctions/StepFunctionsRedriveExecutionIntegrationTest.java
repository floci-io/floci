package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.StepFunctionsRequests.sfn;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/** {@code RedriveExecution} and what the other operations report of it. */
@QuarkusTest
class StepFunctionsRedriveExecutionIntegrationTest {

    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/test-role";
    private static final String FAILS = """
            {"StartAt":"No","States":{"No":{"Type":"Fail","Error":"E","Cause":"C"}}}""";

    private final String name = "redrive-" + UUID.randomUUID();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aFailedExecutionIsRedrivenInPlace() {
        String activity = sfn("CreateActivity", Map.of("name", name)).then().statusCode(200)
                .extract().path("activityArn");
        String machine = machine("""
                {"StartAt":"Work","States":{"Work":{"Type":"Task","Resource":"%s","End":true}}}""".formatted(activity),
                "STANDARD");
        String execution = start(machine);
        sfn("SendTaskFailure", Map.of("taskToken", nextTask(activity), "error", "Boom")).then().statusCode(200);
        awaitStatus(execution, "FAILED");
        sfn("DescribeExecution", Map.of("executionArn", execution)).then()
                .body("redriveCount", equalTo(0))
                .body("redriveStatus", equalTo("REDRIVABLE"))
                .body("$", not(hasKey("redriveDate")))
                .body("$", not(hasKey("redriveStatusReason")));

        JsonPath redriven = sfn("RedriveExecution", Map.of("executionArn", execution)).then().statusCode(200)
                .body("redriveDate", notNullValue()).extract().jsonPath();

        String token = nextTask(activity);
        sfn("DescribeExecution", Map.of("executionArn", execution, "includedData", "METADATA_ONLY")).then()
                .body("status", equalTo("RUNNING"))
                .body("redriveCount", equalTo(1))
                .body("redriveDate", equalTo(redriven.get("redriveDate")))
                .body("redriveStatus", equalTo("NOT_REDRIVABLE"))
                .body("redriveStatusReason", equalTo("Execution is RUNNING and cannot be redriven"))
                .body("$", not(hasKey("stopDate")));
        assertNotRedrivable(execution, "Execution is RUNNING and cannot be redriven");
        sfn("SendTaskSuccess", Map.of("taskToken", token, "output", "{}")).then().statusCode(200);
        awaitStatus(execution, "SUCCEEDED");
        assertNotRedrivable(execution, "Execution is SUCCEEDED and cannot be redriven");
        sfn("ListExecutions", Map.of("stateMachineArn", machine)).then().statusCode(200)
                .body("executions[0].redriveCount", equalTo(1))
                .body("executions[0].redriveDate", equalTo(redriven.get("redriveDate")));
        sfn("GetExecutionHistory", Map.of("executionArn", execution)).then().statusCode(200)
                .body("events.type", contains("ExecutionStarted", "TaskStateEntered", "ActivityScheduled",
                        "ActivityStarted", "ActivityFailed", "ExecutionFailed", "ExecutionRedriven",
                        "ActivityScheduled", "ActivityStarted", "ActivitySucceeded", "TaskStateExited",
                        "ExecutionSucceeded"))
                .body("events[6].executionRedrivenEventDetails.redriveCount", equalTo(1))
                .body("events[6].timestamp", equalTo(redriven.get("redriveDate")))
                .body("events[6].previousEventId", equalTo(6));
    }

    @Test
    void theSameClientTokenRedrivesOnce() {
        String execution = start(machine(FAILS, "STANDARD"));
        awaitStatus(execution, "FAILED");
        Map<String, Object> request = Map.of("executionArn", execution, "clientToken", "token-1");
        Object first = sfn("RedriveExecution", request).then().statusCode(200).extract().path("redriveDate");
        awaitStatus(execution, "FAILED");

        sfn("RedriveExecution", request).then().statusCode(200).body("redriveDate", equalTo(first));

        sfn("DescribeExecution", Map.of("executionArn", execution)).then().body("redriveCount", equalTo(1));
    }

    @Test
    void refusesWhatItCannotRedrive() {
        assertRefused(Map.of("executionArn", "not-an-arn"), "InvalidArn",
                "Invalid Arn: 'Invalid ARN prefix: not-an-arn'");
        assertRefused(Map.of("executionArn", "arn:aws:states:us-east-1:000000000000:express:m:run:id"), "InvalidArn",
                "Invalid Arn: 'Resource type not valid in this context: express'");
        String unknown = "arn:aws:states:us-east-1:000000000000:execution:" + name + ":none";
        assertRefused(Map.of("executionArn", unknown), "ExecutionDoesNotExist",
                "Execution Does Not Exist: '" + unknown + "'");
        assertRefused(Map.of("executionArn", unknown, "clientToken", "a b"), "ValidationException",
                "1 validation error detected: Value 'a b' at 'clientToken' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [!-~]+");
    }

    @Test
    void anExecutionOfADeletedStateMachineIsNotRedrivable() {
        String machine = machine(FAILS, "STANDARD");
        String execution = start(machine);
        awaitStatus(execution, "FAILED");
        sfn("DeleteStateMachine", Map.of("stateMachineArn", machine)).then().statusCode(200);

        assertNotRedrivable(execution, "State machine is DELETING");
    }

    @Test
    void startSyncExecutionReportsNoRedrive() {
        String machine = machine("""
                {"StartAt":"P","States":{"P":{"Type":"Pass","End":true}}}""", "EXPRESS");

        sfn("StartSyncExecution", Map.of("stateMachineArn", machine)).then().statusCode(200)
                .body("status", equalTo("SUCCEEDED"))
                .body("redriveStatus", nullValue())
                .body("redriveCount", nullValue());
    }

    private String machine(String definition, String type) {
        return sfn("CreateStateMachine", Map.of("name", name, "roleArn", ROLE_ARN, "type", type,
                "definition", definition)).then().statusCode(200).extract().path("stateMachineArn");
    }

    private static String start(String machine) {
        return sfn("StartExecution", Map.of("stateMachineArn", machine)).then().statusCode(200)
                .extract().path("executionArn");
    }

    private static String nextTask(String activity) {
        return sfn("GetActivityTask", Map.of("activityArn", activity)).then().statusCode(200)
                .body("taskToken", notNullValue()).extract().path("taskToken");
    }

    private static void assertNotRedrivable(String execution, String reason) {
        assertRefused(Map.of("executionArn", execution), "ExecutionNotRedrivable",
                "Execution " + execution + " invalid for redrive as: " + reason);
        sfn("DescribeExecution", Map.of("executionArn", execution)).then()
                .body("redriveStatus", equalTo("NOT_REDRIVABLE"))
                .body("redriveStatusReason", equalTo(reason));
    }

    private static void assertRefused(Map<String, Object> request, String type, String message) {
        sfn("RedriveExecution", request).then().statusCode(400)
                .body("__type", equalTo(type))
                .body("message", equalTo(message));
    }

    private static void awaitStatus(String execution, String status) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                sfn("DescribeExecution", Map.of("executionArn", execution)).then().body("status", equalTo(status)));
    }
}
