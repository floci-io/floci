package io.floci.aws.services.lambda.durable;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.durable.DurableFunctionInvoker.DurableInvocationResult;
import io.floci.aws.services.lambda.durable.ScriptedDurableFunctionInvoker.Invocation;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plays the Durable Execution SDK over the REST API while a scripted stand-in holds the function
 * invocation open, so the checkpoint protocol is exercised end to end without a container.
 * {@link S3EnforceAuthProfile} swaps that stand-in in.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class LambdaDurableProtocolIntegrationTest {

    private static final String LAMBDA = "/2015-03-31";
    private static final String DURABLE = "/2025-12-01";
    private static final String FUNCTION = "protocol-durable-fn";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Inject
    ScriptedDurableFunctionInvoker invoker;

    @Inject
    DurableExecutionService executions;

    @BeforeEach
    void createFunctionAndDrainInvocations() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "FunctionName": "%s",
                    "Runtime": "nodejs20.x",
                    "Role": "arn:aws:iam::000000000000:role/lambda-role",
                    "Handler": "index.handler",
                    "DurableConfig": {"ExecutionTimeout": 300, "RetentionPeriodInDays": 1}
                }
                """.formatted(FUNCTION))
        .when()
            .post(LAMBDA + "/functions")
        .then()
            .statusCode(anyOf(is(201), is(409)));
        invoker.drain();
    }

    @Test
    void anInvokeTraceHeaderReachesTheInvocationAndTheExecution() throws Exception {
        String traceHeader = "Root=1-6af70000-0000000000000000000000aa;Parent=00000000000000a1;Sampled=1";
        CompletableFuture<Response> invoke = CompletableFuture.supplyAsync(() -> given()
                .header("X-Amz-Durable-Execution-Name", "traced-1")
                .header("X-Amzn-Trace-Id", traceHeader)
                .body("{}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations"));

        Invocation invocation = invoker.awaitInvocation(Duration.ofSeconds(30));
        String arn = MAPPER.readTree(invocation.payload()).get("DurableExecutionArn").asString();
        assertEquals(traceHeader, invocation.traceId());

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn)
        .then()
            .statusCode(200)
            .body("TraceHeader.XAmznTraceId", equalTo(traceHeader));

        invocation.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\", \"Result\": \"{}\"}"));
        assertEquals(200, invoke.get(30, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void aTailRequestWaitsForHandlerLogsAfterACheckpointClosesTheExecution() throws Exception {
        CompletableFuture<Response> invoke = CompletableFuture.supplyAsync(() -> given()
                .header("X-Amz-Durable-Execution-Name", "checkpoint-log-tail")
                .header("X-Amz-Log-Type", "Tail")
                .body("{}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations"));
        Invocation invocation = invoker.awaitInvocation(Duration.ofSeconds(30));
        assertTrue(invocation.logTail());
        JsonNode event = MAPPER.readTree(invocation.payload());
        String arn = event.get("DurableExecutionArn").asString();
        checkpoint(arn, event.get("CheckpointToken").asString(), """
                {"Id": "x", "Type": "EXECUTION", "Action": "SUCCEED", "Payload": "\\"done\\""}
                """);
        assertTrue(executions.awaitCompletion(arn).isDone());
        assertFalse(executions.invocationLogs(arn).isDone(), "the handler still owns its final log tail");

        invocation.response().complete(new DurableInvocationResult("tail-request",
                "{\"Status\":\"SUCCEEDED\"}".getBytes(StandardCharsets.UTF_8), null, "aGFuZGxlciBsb2dzCg=="));

        Response response = invoke.get(30, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals("\"done\"", response.asString());
        assertEquals("aGFuZGxlciBsb2dzCg==", response.getHeader("X-Amz-Log-Result"));
        assertEquals("", executions.invocationLogs(arn).join(), "request log capture is released after the response");
    }

    @Test
    void aChainedInvokeTraceHeaderReachesTheChildInvocationAndExecution() throws Exception {
        String traceHeader = "Root=1-6af70000-0000000000000000000000e1;Parent=00000000000000e1;Sampled=1";
        Response accepted = given()
                .header("X-Amz-Invocation-Type", "Event")
                .header("X-Amz-Durable-Execution-Name", "chained-trace-1")
                .body("{}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations");
        String arn = accepted.getHeader("X-Amz-Durable-Execution-Arn");

        Invocation parent = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode event = MAPPER.readTree(parent.payload());
        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {
                    "CheckpointToken": "%s",
                    "Updates": [{"Id": "i1", "Name": "child", "Type": "CHAINED_INVOKE", "SubType": "ChainedInvoke",
                                 "Action": "START", "ChainedInvokeOptions": {"FunctionName": "%s:$LATEST",
                                 "XAmznTraceId": "%s"}}]
                }
                """.formatted(event.get("CheckpointToken").asString(), FUNCTION, traceHeader))
        .when()
            .post(DURABLE + "/durable-executions/" + arn + "/checkpoint")
        .then()
            .statusCode(200);
        parent.response().complete(handlerResponse("{\"Status\": \"PENDING\"}"));

        Invocation child = invoker.awaitInvocation(Duration.ofSeconds(30));
        String childArn = MAPPER.readTree(child.payload()).get("DurableExecutionArn").asString();
        assertNotEquals(arn, childArn);
        assertEquals(traceHeader, child.traceId());
        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + childArn)
        .then()
            .statusCode(200)
            .body("TraceHeader.XAmznTraceId", equalTo(traceHeader));
        child.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\", \"Result\": \"{}\"}"));

        Invocation resumed = invoker.awaitInvocation(Duration.ofSeconds(30));
        assertEquals(arn, MAPPER.readTree(resumed.payload()).get("DurableExecutionArn").asString());
        resumed.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\", \"Result\": \"{}\"}"));
    }

    @Test
    void aSynchronousInvokeReturnsTheResultOfACheckpointedExecution() throws Exception {
        CompletableFuture<Response> invoke = CompletableFuture.supplyAsync(() -> given()
                .header("X-Amz-Durable-Execution-Name", "sync-1")
                .body("{\"order\": 1}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations"));

        Invocation invocation = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode event = MAPPER.readTree(invocation.payload());
        String arn = event.get("DurableExecutionArn").asString();
        String token = event.get("CheckpointToken").asString();
        assertEquals("{\"order\": 1}", event.at("/InitialExecutionState/Operations/0/ExecutionDetails/InputPayload")
                .asString());

        Response checkpoint = given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {
                    "CheckpointToken": "%s",
                    "Updates": [
                        {"Id": "s1", "Name": "validate", "Type": "STEP", "SubType": "Step", "Action": "START"},
                        {"Id": "s1", "Name": "validate", "Type": "STEP", "SubType": "Step", "Action": "SUCCEED",
                         "Payload": "{\\"ok\\":true}"}
                    ]
                }
                """.formatted(token))
            .post(DURABLE + "/durable-executions/" + arn + "/checkpoint");
        checkpoint.then()
            .statusCode(200)
            .body("CheckpointToken", notNullValue())
            .body("NewExecutionState.Operations", hasSize(1))
            .body("NewExecutionState.Operations[0].Id", equalTo("s1"))
            .body("NewExecutionState.Operations[0].Status", equalTo("SUCCEEDED"))
            .body("NewExecutionState.Operations[0].StepDetails.Result", equalTo("{\"ok\":true}"))
            .body("NewExecutionState.Operations[0].StepDetails.Attempt", equalTo(1));
        String nextToken = checkpoint.jsonPath().getString("CheckpointToken");

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/state?CheckpointToken=" + nextToken)
        .then()
            .statusCode(200)
            .body("Operations", hasSize(2))
            .body("Operations[0].Type", equalTo("EXECUTION"))
            .body("Operations[1].Id", equalTo("s1"))
            .body("$", not(hasKey("NextMarker")));

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/state?MaxItems=1&CheckpointToken=" + nextToken)
        .then()
            .statusCode(200)
            .body("Operations", hasSize(1))
            .body("NextMarker", notNullValue());

        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("{\"CheckpointToken\": \"" + token + "\", \"Updates\": []}")
        .when()
            .post(DURABLE + "/durable-executions/" + arn + "/checkpoint")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterValueException"))
            .body("message", equalTo("Invalid checkpoint token"));

        invocation.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\", \"Result\": \"{\\\"total\\\":3}\"}"));

        Response response = invoke.get(30, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals(arn, response.getHeader("X-Amz-Durable-Execution-Arn"));
        assertEquals("$LATEST", response.getHeader("X-Amz-Executed-Version"));
        assertEquals("{\"total\":3}", response.asString());

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn)
        .then()
            .statusCode(200)
            .body("Status", equalTo("SUCCEEDED"))
            .body("DurableExecutionName", equalTo("sync-1"))
            .body("Version", equalTo("$LATEST"))
            .body("InputPayload", equalTo("{\"order\": 1}"))
            .body("Result", equalTo("{\"total\":3}"))
            .body("ExecutionDataIncluded", equalTo(true))
            .body("DurableConfig.ExecutionTimeout", equalTo(300))
            .body("EndTimestamp", notNullValue());

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "?IncludeExecutionData=false")
        .then()
            .statusCode(200)
            .body("ExecutionDataIncluded", equalTo(false))
            .body("$", not(hasKey("InputPayload")))
            .body("$", not(hasKey("Result")));

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/history")
        .then()
            .statusCode(200)
            .body("Events.EventType", equalTo(List.of("ExecutionStarted", "StepStarted", "StepSucceeded",
                    "InvocationCompleted", "ExecutionSucceeded")))
            .body("Events[0].Id", notNullValue())
            .body("Events[0].Name", equalTo("sync-1"))
            .body("Events[0].ExecutionStartedDetails.Input.Truncated", equalTo(true))
            .body("Events[0].ExecutionStartedDetails.Input", not(hasKey("Payload")))
            .body("Events[2].Id", equalTo("s1"))
            .body("Events[2].Name", equalTo("validate"))
            .body("Events[2].SubType", equalTo("Step"))
            .body("Events[3].InvocationCompletedDetails.RequestId", notNullValue());

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/history?IncludeExecutionData=true&ReverseOrder=true&MaxItems=2")
        .then()
            .statusCode(200)
            .body("Events.EventType", equalTo(List.of("ExecutionSucceeded", "InvocationCompleted")))
            .body("Events[0].ExecutionSucceededDetails.Result.Payload", equalTo("{\"total\":3}"))
            .body("Events[0].ExecutionSucceededDetails.Result.Truncated", equalTo(false))
            .body("NextMarker", notNullValue());

        String encoded = arn.replace(":", "%3A").replace("/", "%2F").replace("$", "%24");
        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + encoded)
        .then()
            .statusCode(200)
            .body("DurableExecutionArn", equalTo(arn));
    }

    @Test
    void aCloseWithoutPayloadOrErrorKeepsTheEmptyWrapperInTheHistory() throws Exception {
        CompletableFuture<Response> invoke = CompletableFuture.supplyAsync(() -> given()
                .header("X-Amz-Durable-Execution-Name", "empty-close-1")
                .body("{}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations"));

        Invocation invocation = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode event = MAPPER.readTree(invocation.payload());
        String arn = event.get("DurableExecutionArn").asString();
        String token = checkpoint(arn, event.get("CheckpointToken").asString(), """
                {"Id": "s1", "Type": "STEP", "SubType": "Step", "Action": "START"},
                {"Id": "c1", "Type": "CONTEXT", "SubType": "RunInChildContext", "Action": "START"}
                """);
        token = checkpoint(arn, token, """
                {"Id": "s1", "Type": "STEP", "SubType": "Step", "Action": "FAIL"},
                {"Id": "c1", "Type": "CONTEXT", "SubType": "RunInChildContext", "Action": "SUCCEED"}
                """);
        checkpoint(arn, token, """
                {"Id": "x", "Type": "EXECUTION", "Action": "SUCCEED", "Payload": "\\"done\\""}
                """);
        invocation.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\"}"));
        assertEquals(200, invoke.get(30, TimeUnit.SECONDS).statusCode());

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/history?IncludeExecutionData=true")
        .then()
            .statusCode(200)
            .body("Events[3].EventType", equalTo("StepFailed"))
            .body("Events[3].StepFailedDetails.Error", equalTo(Map.of("Truncated", false)))
            .body("Events[4].EventType", equalTo("ContextSucceeded"))
            .body("Events[4].ContextSucceededDetails.Result", equalTo(Map.of("Truncated", false)));

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/history")
        .then()
            .statusCode(200)
            .body("Events[3].StepFailedDetails.Error", equalTo(Map.of("Truncated", true)))
            .body("Events[4].ContextSucceededDetails.Result", equalTo(Map.of("Truncated", true)));
    }

    @Test
    void aContextClosedWithoutReplayChildrenLeavesItsChildrenOutOfTheState() throws Exception {
        CompletableFuture<Response> invoke = CompletableFuture.supplyAsync(() -> given()
                .header("X-Amz-Durable-Execution-Name", "replay-children-1")
                .body("{}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations"));

        Invocation invocation = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode event = MAPPER.readTree(invocation.payload());
        String arn = event.get("DurableExecutionArn").asString();
        String token = checkpoint(arn, event.get("CheckpointToken").asString(), """
                {"Id": "c1", "Type": "CONTEXT", "SubType": "RunInChildContext", "Action": "START"},
                {"Id": "s1", "ParentId": "c1", "Type": "STEP", "SubType": "Step", "Action": "START"}
                """);
        token = checkpoint(arn, token, """
                {"Id": "c1", "Type": "CONTEXT", "SubType": "RunInChildContext", "Action": "SUCCEED"}
                """);

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/state?CheckpointToken=" + token)
        .then()
            .statusCode(200)
            .body("Operations.Id", equalTo(List.of(event.get("InitialExecutionState").get("Operations").get(0)
                    .get("Id").asString(), "c1")))
            .body("Operations[1].ContextDetails.ReplayChildren", equalTo(false));

        checkpoint(arn, token, """
                {"Id": "x", "Type": "EXECUTION", "Action": "SUCCEED", "Payload": "\\"done\\""}
                """);
        invocation.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\"}"));
        assertEquals(200, invoke.get(30, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void anAsynchronousInvokeIsIdempotentByNameAndCanBeStopped() throws Exception {
        Response accepted = given()
                .header("X-Amz-Invocation-Type", "Event")
                .header("X-Amz-Durable-Execution-Name", "async-1")
                .body("{\"job\": 1}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations");
        assertEquals(202, accepted.statusCode());
        String arn = accepted.getHeader("X-Amz-Durable-Execution-Arn");
        assertTrue(arn.contains("/durable-execution/async-1/"), arn);

        Invocation invocation = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode event = MAPPER.readTree(invocation.payload());
        assertEquals(arn, event.get("DurableExecutionArn").asString());
        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {
                    "CheckpointToken": "%s",
                    "Updates": [{"Id": "w1", "Type": "WAIT", "SubType": "Wait", "Action": "START",
                                 "WaitOptions": {"WaitSeconds": 600}}]
                }
                """.formatted(event.get("CheckpointToken").asString()))
        .when()
            .post(DURABLE + "/durable-executions/" + arn + "/checkpoint")
        .then()
            .statusCode(200)
            .body("NewExecutionState.Operations[0].Status", equalTo("STARTED"))
            .body("NewExecutionState.Operations[0].WaitDetails.ScheduledEndTimestamp", notNullValue());
        invocation.response().complete(handlerResponse("{\"Status\": \"PENDING\"}"));

        given()
            .header("X-Amz-Invocation-Type", "Event")
            .header("X-Amz-Durable-Execution-Name", "async-1")
            .body("{\"job\": 1}")
        .when()
            .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations")
        .then()
            .statusCode(202)
            .header("X-Amz-Durable-Execution-Arn", equalTo(arn));

        given()
            .header("X-Amz-Invocation-Type", "Event")
            .header("X-Amz-Durable-Execution-Name", "async-1")
            .body("{\"job\": 2}")
        .when()
            .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations")
        .then()
            .statusCode(409)
            .body("__type", equalTo("DurableExecutionAlreadyStartedException"))
            .body("message", equalTo("Execution already started: " + arn));

        given()
        .when()
            .get(DURABLE + "/functions/" + FUNCTION + "/durable-executions?Statuses=RUNNING&DurableExecutionName=async-1")
        .then()
            .statusCode(200)
            .body("DurableExecutions", hasSize(1))
            .body("DurableExecutions[0].DurableExecutionArn", equalTo(arn))
            .body("DurableExecutions[0].Status", equalTo("RUNNING"))
            .body("DurableExecutions[0]", not(hasKey("EndTimestamp")));

        given()
            .urlEncodingEnabled(false)
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-west-2/lambda/"
                    + "aws4_request, SignedHeaders=host, Signature=abc")
            .contentType("application/json")
            .body("{}")
        .when()
            .post(DURABLE + "/durable-executions/" + arn + "/stop")
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo("Function not found"));

        given()
            .urlEncodingEnabled(false)
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=111111111111/20260101/us-east-1/lambda/"
                    + "aws4_request, SignedHeaders=host, Signature=abc")
            .contentType("application/json")
            .body("{}")
        .when()
            .post(DURABLE + "/durable-executions/" + arn + "/stop")
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));

        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("{\"ErrorType\": \"Cancelled\", \"ErrorMessage\": \"by test\"}")
        .when()
            .post(DURABLE + "/durable-executions/" + arn + "/stop")
        .then()
            .statusCode(200)
            .body("StopTimestamp", notNullValue());

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn)
        .then()
            .statusCode(200)
            .body("Status", equalTo("STOPPED"))
            .body("Error.ErrorType", equalTo("Cancelled"))
            .body("Error.ErrorMessage", equalTo("by test"));

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/history?ReverseOrder=true&MaxItems=1")
        .then()
            .statusCode(200)
            .body("Events[0].EventType", equalTo("ExecutionStopped"));
    }

    @Test
    void aNewlyStartedStepAnswersAttemptZero() throws Exception {
        CompletableFuture<Response> invoke = CompletableFuture.supplyAsync(() -> given()
                .header("X-Amz-Durable-Execution-Name", "step-attempt-1")
                .body("{}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations"));

        Invocation invocation = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode event = MAPPER.readTree(invocation.payload());
        String arn = event.get("DurableExecutionArn").asString();
        String token = given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {
                    "CheckpointToken": "%s",
                    "Updates": [{"Id": "s1", "Type": "STEP", "SubType": "Step", "Action": "START"}]
                }
                """.formatted(event.get("CheckpointToken").asString()))
            .post(DURABLE + "/durable-executions/" + arn + "/checkpoint")
        .then()
            .statusCode(200)
            .body("NewExecutionState.Operations[0].Status", equalTo("STARTED"))
            .body("NewExecutionState.Operations[0].StepDetails.Attempt", equalTo(0))
            .extract().jsonPath().getString("CheckpointToken");
        checkpoint(arn, token, """
                {"Id": "x", "Type": "EXECUTION", "Action": "SUCCEED", "Payload": "\\"done\\""}
                """);
        invocation.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\"}"));
        assertEquals(200, invoke.get(30, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void aCallbackCompletedOverTheApiResumesTheExecution() throws Exception {
        Response accepted = given()
                .header("X-Amz-Invocation-Type", "Event")
                .header("X-Amz-Durable-Execution-Name", "callback-1")
                .body("{}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations");
        String arn = accepted.getHeader("X-Amz-Durable-Execution-Arn");

        Invocation first = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode event = MAPPER.readTree(first.payload());
        Response started = given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {
                    "CheckpointToken": "%s",
                    "Updates": [{"Id": "c1", "Name": "approval", "Type": "CALLBACK", "SubType": "Callback",
                                 "Action": "START",
                                 "CallbackOptions": {"TimeoutSeconds": 300, "HeartbeatTimeoutSeconds": 120}}]
                }
                """.formatted(event.get("CheckpointToken").asString()))
            .post(DURABLE + "/durable-executions/" + arn + "/checkpoint");
        started.then()
            .statusCode(200)
            .body("NewExecutionState.Operations[0].Status", equalTo("STARTED"))
            .body("NewExecutionState.Operations[0].CallbackDetails.CallbackId", notNullValue());
        String callbackId = started.jsonPath().getString("NewExecutionState.Operations[0].CallbackDetails.CallbackId");
        first.response().complete(handlerResponse("{\"Status\": \"PENDING\"}"));

        // The SDKs percent-encode the base64 id. The CLI and curl send it raw.
        String encodedId = callbackId.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D");
        given()
            .urlEncodingEnabled(false)
        .when()
            .post(DURABLE + "/durable-execution-callbacks/" + callbackId + "/heartbeat")
        .then()
            .statusCode(200)
            .body(equalTo("{}"));

        given()
            .urlEncodingEnabled(false)
            .contentType("application/octet-stream")
            .body(new byte[1024 * 1024 + 1])
        .when()
            .post(DURABLE + "/durable-execution-callbacks/" + encodedId + "/succeed")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'result' failed to satisfy constraint: "
                    + "Member must have length less than or equal to 1048576"));

        for (String notAnObject : List.of("   ", "null", "{")) {
            given()
                .urlEncodingEnabled(false)
                .contentType("application/json")
                .body(notAnObject)
            .when()
                .post(DURABLE + "/durable-execution-callbacks/" + encodedId + "/fail")
            .then()
                .statusCode(400)
                .body("__type", equalTo("SerializationException"));
        }

        String oversizedError = "{\"ErrorType\":\"Big\",\"ErrorMessage\":\"" + "m".repeat(1024 * 1024) + "\"}";
        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body(oversizedError)
        .when()
            .post(DURABLE + "/durable-execution-callbacks/" + encodedId + "/fail")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterValueException"))
            .body("message", equalTo("Error object size must be less than or equal to 1048576 bytes."));

        given()
            .urlEncodingEnabled(false)
            .contentType("application/octet-stream")
            .body("{\"approved\":true}".getBytes(StandardCharsets.UTF_8))
        .when()
            .post(DURABLE + "/durable-execution-callbacks/" + encodedId + "/succeed")
        .then()
            .statusCode(200)
            .body(equalTo("{}"));

        Invocation second = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode resumed = MAPPER.readTree(second.payload());
        JsonNode callback = resumed.at("/InitialExecutionState/Operations/1");
        assertEquals("SUCCEEDED", callback.get("Status").asString());
        assertEquals(callbackId, callback.at("/CallbackDetails/CallbackId").asString());
        assertEquals("{\"approved\":true}", callback.at("/CallbackDetails/Result").asString());
        second.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\", \"Result\": \"\\\"ok\\\"\"}"));

        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("{\"ErrorMessage\": \"too late\"}")
        .when()
            .post(DURABLE + "/durable-execution-callbacks/" + encodedId + "/fail")
        .then()
            .statusCode(400)
            .body("__type", equalTo("CallbackTimeoutException"))
            .body("message", equalTo("The callback is either timed out or already completed"));

        given()
            .urlEncodingEnabled(false)
        .when()
            .post(DURABLE + "/durable-execution-callbacks/not-valid!/heartbeat")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterValueException"))
            .body("message", equalTo("Invalid callback id"));

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/history?IncludeExecutionData=true")
        .then()
            .statusCode(200)
            .body("Events.EventType", equalTo(List.of("ExecutionStarted", "CallbackStarted", "InvocationCompleted",
                    "CallbackSucceeded", "InvocationCompleted", "ExecutionSucceeded")))
            .body("Events[1].Name", equalTo("approval"))
            .body("Events[1].CallbackStartedDetails.CallbackId", equalTo(callbackId))
            .body("Events[1].CallbackStartedDetails.Timeout", equalTo(300))
            .body("Events[1].CallbackStartedDetails.HeartbeatTimeout", equalTo(120))
            .body("Events[3].CallbackSucceededDetails.Result.Payload", equalTo("{\"approved\":true}"));
    }

    @Test
    void aChainedInvokeOfAnUnqualifiedDurableFunctionFailsInTheCheckpointResponse() throws Exception {
        Response accepted = given()
                .header("X-Amz-Invocation-Type", "Event")
                .header("X-Amz-Durable-Execution-Name", "chained-1")
                .body("{}")
                .post(LAMBDA + "/functions/" + FUNCTION + ":$LATEST/invocations");
        String arn = accepted.getHeader("X-Amz-Durable-Execution-Arn");

        Invocation first = invoker.awaitInvocation(Duration.ofSeconds(30));
        JsonNode event = MAPPER.readTree(first.payload());
        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {
                    "CheckpointToken": "%s",
                    "Updates": [{"Id": "i1", "Name": "greet", "Type": "CHAINED_INVOKE", "SubType": "ChainedInvoke",
                                 "Action": "START", "ChainedInvokeOptions": {"FunctionName": "%s"}}]
                }
                """.formatted(event.get("CheckpointToken").asString(), FUNCTION))
        .when()
            .post(DURABLE + "/durable-executions/" + arn + "/checkpoint")
        .then()
            .statusCode(200)
            .body("NewExecutionState.Operations[0].Type", equalTo("CHAINED_INVOKE"))
            .body("NewExecutionState.Operations[0].Status", equalTo("FAILED"))
            .body("NewExecutionState.Operations[0].ChainedInvokeDetails.Error.ErrorType",
                    equalTo("InvalidParameterValueException"))
            .body("NewExecutionState.Operations[0].ChainedInvokeDetails.Error.ErrorMessage",
                    equalTo("You cannot invoke a durable function using an unqualified ARN."));
        first.response().complete(handlerResponse("{\"Status\": \"PENDING\"}"));

        Invocation second = invoker.awaitInvocation(Duration.ofSeconds(30));
        given()
            .urlEncodingEnabled(false)
        .when()
            .get(DURABLE + "/durable-executions/" + arn + "/history")
        .then()
            .statusCode(200)
            .body("Events.EventType", equalTo(List.of("ExecutionStarted", "ChainedInvokeStarted",
                    "ChainedInvokeFailed", "InvocationCompleted")))
            .body("Events[1].ChainedInvokeStartedDetails.FunctionName", equalTo(FUNCTION))
            .body("Events[2].ChainedInvokeFailedDetails.Error.Truncated", equalTo(true));
        second.response().complete(handlerResponse("{\"Status\": \"SUCCEEDED\", \"Result\": \"\\\"ok\\\"\"}"));
    }

    private static String checkpoint(String arn, String token, String updates) {
        return given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("{\"CheckpointToken\": \"" + token + "\", \"Updates\": [" + updates + "]}")
        .when()
            .post(DURABLE + "/durable-executions/" + arn + "/checkpoint")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("CheckpointToken");
    }

    private static DurableInvocationResult handlerResponse(String json) {
        return new DurableInvocationResult("req-" + System.nanoTime(), json.getBytes(StandardCharsets.UTF_8), null);
    }
}
