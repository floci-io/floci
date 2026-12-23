package io.floci.aws.services.sqs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class SqsBatchEntryIdIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static String createQueue(String name) {
        return given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.CreateQueue")
                .body("{\"QueueName\":\"" + name + "\"}")
                .when().post("/").then().statusCode(200).extract().jsonPath().getString("QueueUrl");
    }

    private static void assertVisibleMessages(String queueUrl, String expected) {
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"AttributeNames\":[\"ApproximateNumberOfMessages\"]}")
                .when().post("/").then().statusCode(200)
                .body("Attributes.ApproximateNumberOfMessages", equalTo(expected));
    }

    private static String entries(String queueUrl, String firstId, String secondId) {
        return "{\"QueueUrl\":\"" + queueUrl + "\",\"Entries\":["
                + "{\"Id\":\"" + firstId + "\",\"MessageBody\":\"one\",\"ReceiptHandle\":\"rh\",\"VisibilityTimeout\":0},"
                + "{\"Id\":\"" + secondId + "\",\"MessageBody\":\"two\",\"ReceiptHandle\":\"rh\",\"VisibilityTimeout\":0}]}";
    }

    @ParameterizedTest
    @ValueSource(strings = {"SendMessageBatch", "DeleteMessageBatch", "ChangeMessageVisibilityBatch"})
    void jsonBatchWithRepeatedEntryIdIsRejectedWhole(String action) {
        String queueUrl = createQueue("batch-id-dup-" + action.toLowerCase());
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS." + action)
                .body(entries(queueUrl, "same", "same"))
                .when().post("/").then()
                .statusCode(400)
                .body("__type", equalTo("BatchEntryIdsNotDistinct"));
        assertVisibleMessages(queueUrl, "0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"has space", "dot.ted", "",
            "a12345678901234567890123456789012345678901234567890123456789012345678901234567890"})
    void jsonSendMessageBatchWithMalformedEntryIdIsRejectedWhole(String id) {
        String queueUrl = createQueue("batch-id-bad-" + Math.abs(id.hashCode()));
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.SendMessageBatch")
                .body(entries(queueUrl, "ok", id))
                .when().post("/").then()
                .statusCode(400)
                .body("__type", equalTo("InvalidBatchEntryId"));
        assertVisibleMessages(queueUrl, "0");
    }

    @Test
    void queryBatchWithRepeatedEntryIdIsRejectedWhole() {
        String queueUrl = createQueue("batch-id-dup-query");
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", queueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "same")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", "one")
                .formParam("SendMessageBatchRequestEntry.2.Id", "same")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", "two")
                .when().post("/").then()
                .statusCode(400)
                .body(containsString("AWS.SimpleQueueService.BatchEntryIdsNotDistinct"));
        assertVisibleMessages(queueUrl, "0");
    }
}
