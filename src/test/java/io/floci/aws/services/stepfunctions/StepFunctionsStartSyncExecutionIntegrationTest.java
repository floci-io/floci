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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Integration tests for the {@code arn:aws:states:::aws-sdk:sfn:startSyncExecution} task
 * integration, the way a Standard workflow calls an EXPRESS child workflow.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StepFunctionsStartSyncExecutionIntegrationTest {

    private static final String SFN_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/test-role";
    private static final String RESOURCE = "arn:aws:states:::aws-sdk:sfn:startSyncExecution";
    private static final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private static String succeedingChildArn;
    private static String failingChildArn;
    private static String standardChildArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(0)
    void setup_createChildStateMachines() {
        succeedingChildArn = createStateMachine("sync-exec-child-ok", "EXPRESS", """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Approve",
                  "States": {
                    "Approve": {
                      "Type": "Pass",
                      "Output": {"approved": true, "echoedAmount": "{% $states.input.amount %}"},
                      "End": true
                    }
                  }
                }
                """);

        failingChildArn = createStateMachine("sync-exec-child-fail", "EXPRESS", """
                {
                  "StartAt": "Reject",
                  "States": {
                    "Reject": {
                      "Type": "Fail",
                      "Error": "PoolClosed",
                      "Cause": "the pool is already closed"
                    }
                  }
                }
                """);

        standardChildArn = createStateMachine("sync-exec-child-standard", null, """
                {
                  "StartAt": "Approve",
                  "States": {
                    "Approve": {"Type": "Pass", "End": true}
                  }
                }
                """);
    }

    @Test
    @Order(1)
    void succeedingChildReturnsPascalCaseEnvelopeWithOutputAsJsonString() throws Exception {
        String parentArn = createStateMachine("sync-exec-parent-ok", null, callChild("""
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "CallChild",
                  "States": {
                    "CallChild": {
                      "Type": "Task",
                      "Resource": "RESOURCE_ARN",
                      "Arguments": {
                        "StateMachineArn": "CHILD_ARN",
                        "Input": {"amount": 1200}
                      },
                      "Output": {
                        "status": "{% $states.result.Status %}",
                        "childOutput": "{% $states.result.Output %}",
                        "childArn": "{% $states.result.StateMachineArn %}",
                        "startDate": "{% $states.result.StartDate %}"
                      },
                      "End": true
                    }
                  }
                }
                """, succeedingChildArn));

        Response describe = waitForTerminalState(startExecution(parentArn, "{}"));
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"));

        JsonNode output = mapper.readTree(describe.jsonPath().getString("output"));
        assertEquals("SUCCEEDED", output.path("status").asString());
        assertEquals(succeedingChildArn, output.path("childArn").asString());

        // The SDK renders a timestamp as ISO-8601, where the wire response carries epoch seconds.
        assertTrue(output.path("startDate").asString()
                        .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"),
                "StartDate is not the SDK's ISO-8601 rendering: " + output.path("startDate"));

        // Output arrives as a JSON string, the way the AWS SDK integration returns it.
        JsonNode childOutput = mapper.readTree(output.path("childOutput").asString());
        assertTrue(childOutput.path("approved").asBoolean());
        assertEquals(1200, childOutput.path("echoedAmount").asInt());
    }

    @Test
    @Order(2)
    void failingChildIsReportedThroughStatusWithoutFailingTheTask() throws Exception {
        String parentArn = createStateMachine("sync-exec-parent-fail", null, callChild("""
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "CallChild",
                  "States": {
                    "CallChild": {
                      "Type": "Task",
                      "Resource": "RESOURCE_ARN",
                      "Arguments": {
                        "StateMachineArn": "CHILD_ARN",
                        "Input": {}
                      },
                      "Output": {
                        "status": "{% $states.result.Status %}",
                        "error": "{% $states.result.Error %}",
                        "cause": "{% $states.result.Cause %}"
                      },
                      "End": true
                    }
                  }
                }
                """, failingChildArn));

        Response describe = waitForTerminalState(startExecution(parentArn, "{}"));
        assertEquals("SUCCEEDED", describe.jsonPath().getString("status"));

        JsonNode output = mapper.readTree(describe.jsonPath().getString("output"));
        assertEquals("FAILED", output.path("status").asString());
        assertEquals("PoolClosed", output.path("error").asString());
        assertEquals("the pool is already closed", output.path("cause").asString());
    }

    @Test
    @Order(3)
    void standardChildFailsTheTaskWithTheServicePrefixedError() {
        String parentArn = createStateMachine("sync-exec-parent-standard-child", null, """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "CallChild",
                  "States": {
                    "CallChild": {
                      "Type": "Task",
                      "Resource": "%s",
                      "Arguments": {
                        "StateMachineArn": "%s",
                        "Input": {}
                      },
                      "End": true
                    }
                  }
                }
                """.formatted(RESOURCE, standardChildArn));

        Response describe = waitForTerminalState(startExecution(parentArn, "{}"));
        assertEquals("FAILED", describe.jsonPath().getString("status"));
        assertEquals("Sfn.StateMachineTypeNotSupportedException", describe.jsonPath().getString("error"));
        assertTrue(describe.jsonPath().getString("cause").contains("only supported for EXPRESS"));
    }

    @Test
    @Order(4)
    void missingStateMachineArnFailsTheTask() {
        String parentArn = createStateMachine("sync-exec-parent-no-arn", null, """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "CallChild",
                  "States": {
                    "CallChild": {
                      "Type": "Task",
                      "Resource": "%s",
                      "Arguments": {"Input": {}},
                      "End": true
                    }
                  }
                }
                """.formatted(RESOURCE));

        Response describe = waitForTerminalState(startExecution(parentArn, "{}"));
        assertEquals("FAILED", describe.jsonPath().getString("status"));
        assertEquals("Sfn.InvalidArnException", describe.jsonPath().getString("error"));
    }

    /**
     * Substitutes the two ARNs by token instead of {@code String.formatted}, because a JSONata
     * definition contains {@code {% ... %}} delimiters that a format string reads as conversions.
     */
    private static String callChild(String definition, String childArn) {
        return definition
                .replace("RESOURCE_ARN", RESOURCE)
                .replace("CHILD_ARN", childArn);
    }

    private static String createStateMachine(String name, String type, String definition) {
        String typeField = type != null ? "\"type\": \"%s\",".formatted(type) : "";
        Response resp = given()
                .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine")
                .contentType(SFN_CONTENT_TYPE)
                .body("""
                        {
                            "name": "%s",
                            %s
                            "roleArn": "%s",
                            "definition": %s
                        }
                        """.formatted(name, typeField, ROLE_ARN, quote(definition)))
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

    private static Response waitForTerminalState(String execArn) {
        for (int i = 0; i < 100; i++) {
            Response resp = given()
                    .header("X-Amz-Target", "AWSStepFunctions.DescribeExecution")
                    .contentType(SFN_CONTENT_TYPE)
                    .body("""
                            {"executionArn": "%s"}
                            """.formatted(execArn))
                    .when().post("/");
            String status = resp.jsonPath().getString("status");
            if (!"RUNNING".equals(status)) {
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
