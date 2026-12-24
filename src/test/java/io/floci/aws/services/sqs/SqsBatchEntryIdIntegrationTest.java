package io.floci.aws.services.sqs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    private static void assertMessageCounts(String queueUrl, String visible, String notVisible) {
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"AttributeNames\":[\"ApproximateNumberOfMessages\","
                        + "\"ApproximateNumberOfMessagesNotVisible\"]}")
                .when().post("/").then().statusCode(200)
                .body("Attributes.ApproximateNumberOfMessages", equalTo(visible))
                .body("Attributes.ApproximateNumberOfMessagesNotVisible", equalTo(notVisible));
    }

    private static String receiveOne(String queueUrl) {
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.SendMessage")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"seed\"}")
                .when().post("/").then().statusCode(200);
        return given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.ReceiveMessage")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"VisibilityTimeout\":300}")
                .when().post("/").then().statusCode(200).extract().jsonPath().getString("Messages[0].ReceiptHandle");
    }

    private static String entries(String queueUrl, String firstId, String secondId, String receiptHandle) {
        return "{\"QueueUrl\":\"" + queueUrl + "\",\"Entries\":["
                + "{\"Id\":\"" + firstId + "\",\"MessageBody\":\"one\",\"ReceiptHandle\":\"" + receiptHandle
                + "\",\"VisibilityTimeout\":0},"
                + "{\"Id\":\"" + secondId + "\",\"MessageBody\":\"two\",\"ReceiptHandle\":\"" + receiptHandle
                + "\",\"VisibilityTimeout\":0}]}";
    }

    @Test
    void jsonSendMessageBatchWithRepeatedEntryIdIsRejectedWhole() {
        String queueUrl = createQueue("batch-id-dup-send");
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.SendMessageBatch")
                .body(entries(queueUrl, "same", "same", "unused"))
                .when().post("/").then()
                .statusCode(400)
                .body("__type", equalTo("BatchEntryIdsNotDistinct"));
        assertMessageCounts(queueUrl, "0", "0");
    }

    // A deleted message would leave nothing in flight; a visibility timeout of 0 would make it visible again.
    @ParameterizedTest
    @ValueSource(strings = {"DeleteMessageBatch", "ChangeMessageVisibilityBatch"})
    void jsonBatchOnAReceivedMessageWithRepeatedEntryIdChangesNothing(String action) {
        String queueUrl = createQueue("batch-id-dup-" + action.toLowerCase());
        String receiptHandle = receiveOne(queueUrl);
        assertMessageCounts(queueUrl, "0", "1");
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS." + action)
                .body(entries(queueUrl, "same", "same", receiptHandle))
                .when().post("/").then()
                .statusCode(400)
                .body("__type", equalTo("BatchEntryIdsNotDistinct"));
        assertMessageCounts(queueUrl, "0", "1");
    }

    @Test
    void jsonSendMessageBatchWithAnEntryWithoutIdIsRejectedWhole() {
        String queueUrl = createQueue("batch-id-missing");
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.SendMessageBatch")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"Entries\":["
                        + "{\"Id\":\"ok\",\"MessageBody\":\"one\"},{\"MessageBody\":\"two\"}]}")
                .when().post("/").then()
                .statusCode(400)
                .body("__type", equalTo("MissingParameter"));
        assertMessageCounts(queueUrl, "0", "0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"has space", "dot.ted", "",
            "a12345678901234567890123456789012345678901234567890123456789012345678901234567890"})
    void jsonSendMessageBatchWithMalformedEntryIdIsRejectedWhole(String id) {
        String queueUrl = createQueue("batch-id-bad-" + Math.abs(id.hashCode()));
        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AmazonSQS.SendMessageBatch")
                .body(entries(queueUrl, "ok", id, "unused"))
                .when().post("/").then()
                .statusCode(400)
                .body("__type", equalTo("InvalidBatchEntryId"));
        assertMessageCounts(queueUrl, "0", "0");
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
        assertMessageCounts(queueUrl, "0", "0");
    }
}
