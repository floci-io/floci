package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.StepFunctionsRequests.sfn;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

/** {@code TestState} on the wire, and a Task it runs against another service. */
@QuarkusTest
class StepFunctionsTestStateIntegrationTest {

    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/test-role";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStateAnswersWithItsOutputAndWhatItMadeOfItsInput() {
        String pass = """
                {"Type":"Pass","Result":{"tier":"gold"},"ResultPath":"$.graded","Next":"Ship"}""";
        sfn("TestState", Map.of("definition", pass, "input", "{\"order\": 41}")).then().statusCode(200)
                .body("output", equalTo("{\"order\":41,\"graded\":{\"tier\":\"gold\"}}"))
                .body("nextState", equalTo("Ship"))
                .body("status", equalTo("SUCCEEDED"))
                .body("$", not(hasKey("inspectionData")))
                .body("$", not(hasKey("error")));
        sfn("TestState", Map.of("definition", pass, "input", "{\"order\": 41}", "inspectionLevel", "DEBUG")).then()
                .statusCode(200)
                .body("inspectionData.input", equalTo("{\"order\": 41}"))
                .body("inspectionData.afterResultSelector", equalTo("{\"tier\":\"gold\"}"));
    }

    @Test
    void aTaskWithoutAMockCallsItsService() {
        String queue = "test-state-" + UUID.randomUUID();
        String queueUrl = given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "AmazonSQS.CreateQueue")
                .body(Map.of("QueueName", queue)).when().post("/").then().statusCode(200).extract().path("QueueUrl");
        String send = """
                {"Type":"Task","Resource":"arn:aws:states:::sqs:sendMessage",
                 "Parameters":{"QueueUrl":"%s","MessageBody.$":"$.text"},"End":true}""".formatted(queueUrl);

        sfn("TestState", Map.of("definition", send, "input", "{\"text\":\"hello\"}", "roleArn", ROLE_ARN)).then()
                .statusCode(200)
                .body("status", equalTo("SUCCEEDED"))
                .body("output", startsWith("{"));

        given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "AmazonSQS.ReceiveMessage")
                .body(Map.of("QueueUrl", queueUrl)).when().post("/").then().statusCode(200)
                .body("Messages[0].Body", equalTo("hello"));
        sfn("TestState", Map.of("definition", send, "input", "{\"text\":\"hello\"}")).then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("RoleArn must be specified when testing a Task state"));
    }

    @Test
    void aMockedErrorIsRetriable() {
        String task = """
                {"Type":"Task","Resource":"arn:aws:states:::sqs:sendMessage","Parameters":{},
                 "Retry":[{"ErrorEquals":["Busy"],"IntervalSeconds":2}],"End":true}""";
        sfn("TestState", Map.of("definition", task, "inspectionLevel", "DEBUG",
                "stateConfiguration", Map.of("retrierRetryCount", 1),
                "mock", Map.of("errorOutput", Map.of("error", "Busy")))).then().statusCode(200)
                .body("status", equalTo("RETRIABLE"))
                .body("error", equalTo("Busy"))
                .body("inspectionData.errorDetails.retryIndex", equalTo(0))
                .body("inspectionData.errorDetails.retryBackoffIntervalSeconds", equalTo(4));
    }
}
