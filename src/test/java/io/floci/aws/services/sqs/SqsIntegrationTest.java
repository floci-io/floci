package io.floci.aws.services.sqs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SqsIntegrationTest {

    private static String queueUrl;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createQueue() {
        queueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "integration-test-queue")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<QueueUrl>"))
            .body(containsString("integration-test-queue"))
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    @Test
    @Order(2)
    void getQueueUrl() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", "integration-test-queue")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("integration-test-queue"));
    }

    @Test
    @Order(3)
    void listQueues() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListQueues")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("integration-test-queue"));
    }

    @Test
    @Order(4)
    void sendMessage() {
        // MD5 of "Hello from integration test!" = 72077a684c89bfbf51991620feedff61
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "SendMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MessageBody", "Hello from integration test!")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<MessageId>"))
            .body(containsString("<MD5OfMessageBody>72077a684c89bfbf51991620feedff61</MD5OfMessageBody>"));
    }

    @Test
    @Order(5)
    void receiveMessage() {
        String receiptHandle = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("Hello from integration test!"))
            .body(containsString("<ReceiptHandle>"))
            .extract().xmlPath().getString(
                "ReceiveMessageResponse.ReceiveMessageResult.Message.ReceiptHandle");

        // Store for delete test — use static field
        SqsIntegrationTest.receiptHandle = receiptHandle;
    }

    @Test
    void receiveMessage_messageAttributeNamesFiltersOutput() {
        String filterQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-message-attribute-filter-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", filterQueueUrl)
                .formParam("MessageBody", "filter-test")
                .formParam("MessageAttribute.1.Name", "color.primary")
                .formParam("MessageAttribute.1.Value.DataType", "String")
                .formParam("MessageAttribute.1.Value.StringValue", "red")
                .formParam("MessageAttribute.2.Name", "secret")
                .formParam("MessageAttribute.2.Value.DataType", "String")
                .formParam("MessageAttribute.2.Value.StringValue", "private")
                .formParam("MessageAttribute.3.Name", "color")
                .formParam("MessageAttribute.3.Value.DataType", "String")
                .formParam("MessageAttribute.3.Value.StringValue", "blue")
                .formParam("MessageAttribute.4.Name", "colorful")
                .formParam("MessageAttribute.4.Value.DataType", "String")
                .formParam("MessageAttribute.4.Value.StringValue", "bright")
            .when().post("/").then().statusCode(200);

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", filterQueueUrl)
                .formParam("VisibilityTimeout", "0")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Body>filter-test</Body>"))
                .body(not(containsString("<MessageAttribute>")))
                .body(not(containsString("<MD5OfMessageAttributes>")));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", filterQueueUrl)
                .formParam("VisibilityTimeout", "0")
                .formParam("MessageAttributeName.1", "color.primary")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Name>color.primary</Name>"))
                .body(not(containsString("<Name>color</Name>")))
                .body(not(containsString("<Name>colorful</Name>")))
                .body(not(containsString("<Name>secret</Name>")))
                .body(containsString("<MD5OfMessageAttributes>d1cf84dfbac1cbe5c78ed09a1768b0d9</MD5OfMessageAttributes>"));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", filterQueueUrl)
                .formParam("VisibilityTimeout", "0")
                .formParam("MessageAttributeName.1", "color.*")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Name>color.primary</Name>"))
                .body(containsString("<Name>color</Name>"))
                .body(containsString("<Name>colorful</Name>"))
                .body(not(containsString("<Name>secret</Name>")))
                .body(containsString("<MD5OfMessageAttributes>46db9885b8f221ea04082f03e3a63d14</MD5OfMessageAttributes>"));

            for (String allSelector : new String[]{"All", ".*"}) {
                given()
                    .contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "ReceiveMessage")
                    .formParam("QueueUrl", filterQueueUrl)
                    .formParam("VisibilityTimeout", "0")
                    .formParam("MessageAttributeName.1", allSelector)
                .when().post("/").then().statusCode(200)
                    .body(containsString("<Name>color.primary</Name>"))
                    .body(containsString("<Name>secret</Name>"));
            }
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", filterQueueUrl)
            .when().post("/");
        }
    }

    private static String receiptHandle;

    @Test
    @Order(6)
    void deleteMessage() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("ReceiptHandle", receiptHandle)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<DeleteMessageResponse>"));
    }

    @Test
    @Order(7)
    void receiveMessageAfterDeleteReturnsEmpty() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
            .formParam("VisibilityTimeout", "0")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<Message>")));
    }

    @Test
    @Order(8)
    void sendAndPurgeQueue() {
        // Send some messages
        for (int i = 0; i < 3; i++) {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", queueUrl)
                .formParam("MessageBody", "purge-msg-" + i)
            .when()
                .post("/");
        }

        // Purge
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "PurgeQueue")
            .formParam("QueueUrl", queueUrl)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify empty
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "10")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<Message>")));
    }

    @Test
    @Order(9)
    void sendMessageWithStringAttribute() {
        // MD5 of body "attr-test" = 6eee3c38f0022ec400be5d6eb6f22709
        // MD5 of attributes {color=red (String)} = 20ca9041878c8c65d5a4bf6eaf446c21
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "SendMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MessageBody", "attr-test")
            .formParam("MessageAttribute.1.Name", "color")
            .formParam("MessageAttribute.1.Value.DataType", "String")
            .formParam("MessageAttribute.1.Value.StringValue", "red")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<MD5OfMessageBody>6eee3c38f0022ec400be5d6eb6f22709</MD5OfMessageBody>"))
            .body(containsString("<MD5OfMessageAttributes>20ca9041878c8c65d5a4bf6eaf446c21</MD5OfMessageAttributes>"));
    }

    @Test
    @Order(10)
    void sendMessageWithBinaryAttribute() {
        // body "binary-attr-test" MD5 = c090a04ce0c88aea830b4bf78051e834
        // attribute data=bytes[1,2,3] (Binary), base64=AQID
        // MD5 of attributes {data=[1,2,3] (Binary)} = 922637243eb93fabf39f19417c7e2b43
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "SendMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MessageBody", "binary-attr-test")
            .formParam("MessageAttribute.1.Name", "data")
            .formParam("MessageAttribute.1.Value.DataType", "Binary")
            .formParam("MessageAttribute.1.Value.BinaryValue", "AQID")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<MD5OfMessageAttributes>922637243eb93fabf39f19417c7e2b43</MD5OfMessageAttributes>"));
    }

    @Test
    @Order(11)
    void getQueueAttributes() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", queueUrl)
            .formParam("AttributeName.1", "All")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<Attribute>"))
            .body(containsString("QueueArn"))
            .body(containsString("ApproximateNumberOfMessages"))
            .body(containsString("ApproximateNumberOfMessagesNotVisible"))
            .body(containsString("ApproximateNumberOfMessagesDelayed"));
    }

    @Test
    @Order(12)
    void deleteQueue() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", queueUrl)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify it's gone
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", "integration-test-queue")
        .when()
            .post("/")
        .then()
            .statusCode(400);
    }

    @Test
    void createQueue_withTags_tagsReturnedByListQueueTags() {
        // Regression test for https://github.com/floci-io/floci/issues/699
        // Tags supplied at CreateQueue time must be visible via ListQueueTags.
        String taggedQueueName = "tagged-queue-integration-test";

        // Extract the queue URL from the CreateQueue response — don't hard-code the port
        String taggedQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", taggedQueueName)
            .formParam("Tag.1.Key", "k1")
            .formParam("Tag.1.Value", "v1")
            .formParam("Tag.2.Key", "k2")
            .formParam("Tag.2.Value", "v2")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(taggedQueueName))
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ListQueueTags")
                .formParam("QueueUrl", taggedQueueUrl)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(containsString("k1"))
                .body(containsString("v1"))
                .body(containsString("k2"))
                .body(containsString("v2"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", taggedQueueUrl)
            .when()
                .post("/");
        }
    }

    @Test
    void createQueue_jsonProtocol_withLowercaseTags_tagsReturnedByListQueueTags() {
        // SQS JSON 1.0 schema uses lowercase "tags" for CreateQueue (cf. uppercase "Tags" for TagQueue).
        String taggedQueueName = "tagged-queue-json-integration-test";

        String taggedQueueUrl = given()
            .contentType("application/x-amz-json-1.0")
            .header("X-Amz-Target", "AmazonSQS.CreateQueue")
            .body("{\"QueueName\": \"" + taggedQueueName + "\", \"tags\": {\"k1\": \"v1\", \"k2\": \"v2\"}}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ListQueueTags")
                .formParam("QueueUrl", taggedQueueUrl)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(containsString("k1"))
                .body(containsString("v1"))
                .body(containsString("k2"))
                .body(containsString("v2"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", taggedQueueUrl)
            .when()
                .post("/");
        }
    }

    @Test
    void createQueue_jsonProtocol_withUppercaseTags_tagsAreIgnored() {
        // SQS JSON 1.0 only defines lowercase "tags" for CreateQueue; uppercase "Tags" belongs to
        // TagQueue and must be treated as an unknown field here, matching real AWS.
        String taggedQueueName = "ignored-uppercase-tags-queue";

        String taggedQueueUrl = given()
            .contentType("application/x-amz-json-1.0")
            .header("X-Amz-Target", "AmazonSQS.CreateQueue")
            .body("{\"QueueName\": \"" + taggedQueueName + "\", \"Tags\": {\"k1\": \"v1\"}}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ListQueueTags")
                .formParam("QueueUrl", taggedQueueUrl)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(not(containsString("<Tag>")))
                .body(not(containsString("k1")))
                .body(not(containsString("v1")));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", taggedQueueUrl)
            .when()
                .post("/");
        }
    }

    @Test
    void unsupportedAction() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UnsupportedAction")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("UnsupportedOperation"));
    }

    @Test
    void sendMessageBatch_queryProtocol_smallMaximumMessageSizeQueueUsesFixedBatchLimit() {
        String queueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "batch-small-max-query-queue")
            .formParam("Attribute.1.Name", "MaximumMessageSize")
            .formParam("Attribute.1.Value", "1024")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            String body1000 = "x".repeat(1000);
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", queueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "a")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", body1000)
                .formParam("SendMessageBatchRequestEntry.2.Id", "b")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", body1000)
                .formParam("SendMessageBatchRequestEntry.3.Id", "c")
                .formParam("SendMessageBatchRequestEntry.3.MessageBody", body1000)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("SendMessageBatchResponse.SendMessageBatchResult.SendMessageBatchResultEntry.size()",
                        equalTo(3))
                .body(not(containsString("BatchResultErrorEntry")));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", queueUrl)
            .when().post("/");
        }
    }

    @Test
    void sendMessageBatch_queryProtocol_fifoEntryWithDelaySecondsRejectsWholeBatch() {
        String queueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "batch-delay-query.fifo")
            .formParam("Attribute.1.Name", "FifoQueue")
            .formParam("Attribute.1.Value", "true")
            .formParam("Attribute.2.Name", "ContentBasedDeduplication")
            .formParam("Attribute.2.Value", "true")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", queueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "plain")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", "a")
                .formParam("SendMessageBatchRequestEntry.1.MessageGroupId", "g")
                .formParam("SendMessageBatchRequestEntry.2.Id", "delayed")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", "b")
                .formParam("SendMessageBatchRequestEntry.2.MessageGroupId", "g")
                .formParam("SendMessageBatchRequestEntry.2.DelaySeconds", "5")
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo("Value 5 for parameter DelaySeconds is invalid. "
                        + "Reason: The request include parameter that is not valid for this queue type."));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", queueUrl)
                .formParam("MaxNumberOfMessages", "10")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(not(containsString("<Message>")));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", queueUrl)
            .when().post("/");
        }
    }

    @Test
    void sendMessageBatch_queryProtocol_oversizedBatchReturnsBatchRequestTooLong() {
        String queueName = "batch-oversize-query-queue";
        String queueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            String bigBody = "x".repeat(400_000);
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", queueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "a")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", bigBody)
                .formParam("SendMessageBatchRequestEntry.2.Id", "b")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", bigBody)
                .formParam("SendMessageBatchRequestEntry.3.Id", "c")
                .formParam("SendMessageBatchRequestEntry.3.MessageBody", bigBody)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body(containsString("BatchRequestTooLong"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", queueUrl)
            .when().post("/");
        }
    }

    @Test
    void createQueue_idempotent_sameAttributes() {
        String queueName = "idempotent-test-queue";

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
            .formParam("Attribute.1.Name", "VisibilityTimeout")
            .formParam("Attribute.1.Value", "60")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(queueName));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
            .formParam("Attribute.1.Name", "VisibilityTimeout")
            .formParam("Attribute.1.Value", "60")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(queueName));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", "http://localhost:4566/000000000000/" + queueName)
        .when()
            .post("/");
    }

    @Test
    void createQueue_conflictingAttributes_returns400() {
        String queueName = "conflict-test-queue";

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
            .formParam("Attribute.1.Name", "VisibilityTimeout")
            .formParam("Attribute.1.Value", "30")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
            .formParam("Attribute.1.Name", "VisibilityTimeout")
            .formParam("Attribute.1.Value", "60")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            // Query protocol renders the XML ErrorResponse with the legacy Query code;
            // QueueNameExists is its JSON-protocol __type equivalent (see AwsException).
            .contentType(containsString("xml"))
            .body("ErrorResponse.Error.Code", equalTo("QueueAlreadyExists"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", "http://localhost:4566/000000000000/" + queueName)
        .when()
            .post("/");
    }

    @Test
    void createQueue_conflictOnDerivedSqsManagedSseEnabled_returns400() {
        String queueName = "conflict-sse-queue";

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // The queue reports SqsManagedSseEnabled=true without storing it.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
            .formParam("Attribute.1.Name", "SqsManagedSseEnabled")
            .formParam("Attribute.1.Value", "false")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("QueueAlreadyExists"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
            .formParam("Attribute.1.Name", "SqsManagedSseEnabled")
            .formParam("Attribute.1.Value", "true")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", "http://localhost:4566/000000000000/" + queueName)
        .when()
            .post("/");
    }

    @Test
    void createQueue_recreateWithSameEmptyMaximumMessageSize_returnsExistingQueue() {
        String queueName = "empty-max-size-queue";
        for (int i = 0; i < 2; i++) {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateQueue")
                .formParam("QueueName", queueName)
                .formParam("Attribute.1.Name", "MaximumMessageSize")
                .formParam("Attribute.1.Value", "")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("CreateQueueResponse.CreateQueueResult.QueueUrl", endsWith("/" + queueName));
        }

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", "http://localhost:4566/000000000000/" + queueName)
        .when()
            .post("/");
    }

    @Test
    void jsonProtocol_nonExistentQueue_returnsQueueDoesNotExist() {
        given()
            .contentType("application/x-amz-json-1.0")
            .header("X-Amz-Target", "AmazonSQS.GetQueueUrl")
            .body("{\"QueueName\": \"no-such-queue-xyz\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .header("x-amzn-query-error", "AWS.SimpleQueueService.NonExistentQueue;Sender")
            .body(containsString("QueueDoesNotExist"))
            .body(not(containsString("AWS.SimpleQueueService.NonExistentQueue")));
    }

    @Test
    void receiveMessage_queryProtocol_attributeNameFiltersSystemAttributes() {
        String filterQueueName = "query-attr-filter-queue";
        String filterQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", filterQueueName)
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", filterQueueUrl)
                .formParam("MessageBody", "hi")
            .when().post("/").then().statusCode(200);

            // No AttributeName.N requested: response must contain no <Attribute> entries
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", filterQueueUrl)
                .formParam("MaxNumberOfMessages", "1")
                .formParam("VisibilityTimeout", "0")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Message>"))
                .body(not(containsString("<Attribute>")));

            // AttributeName.1=SenderId: only SenderId present, no SentTimestamp / ApproximateReceiveCount
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", filterQueueUrl)
                .formParam("MaxNumberOfMessages", "1")
                .formParam("VisibilityTimeout", "0")
                .formParam("AttributeName.1", "SenderId")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Name>SenderId</Name>"))
                .body(not(containsString("<Name>SentTimestamp</Name>")))
                .body(not(containsString("<Name>ApproximateReceiveCount</Name>")));

            // MessageSystemAttributeName.1=All: full system-attribute set returned
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", filterQueueUrl)
                .formParam("MaxNumberOfMessages", "1")
                .formParam("VisibilityTimeout", "0")
                .formParam("MessageSystemAttributeName.1", "All")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Name>SenderId</Name>"))
                .body(containsString("<Name>SentTimestamp</Name>"))
                .body(containsString("<Name>ApproximateReceiveCount</Name>"))
                .body(containsString("<Name>ApproximateFirstReceiveTimestamp</Name>"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", filterQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void sendMessage_queryProtocol_persistsAwsTraceHeader() {
        String traceQueueName = "query-trace-queue";
        String traceQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", traceQueueName)
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", traceQueueUrl)
                .formParam("MessageBody", "hi")
                .formParam("MessageSystemAttribute.1.Name", "AWSTraceHeader")
                .formParam("MessageSystemAttribute.1.Value.DataType", "String")
                .formParam("MessageSystemAttribute.1.Value.StringValue", "Root=1-5759e988-bd862e3fe1be46a994272793")
            .when().post("/").then().statusCode(200);

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", traceQueueUrl)
                .formParam("MaxNumberOfMessages", "1")
                .formParam("VisibilityTimeout", "0")
                .formParam("MessageSystemAttributeName.1", "AWSTraceHeader")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Name>AWSTraceHeader</Name>"))
                .body(containsString("<Value>Root=1-5759e988-bd862e3fe1be46a994272793</Value>"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", traceQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void queryProtocolErrorsAreXmlNotJson() {
        // Regression: AwsExceptions escaping SqsQueryHandler used to reach the global
        // JAX-RS mapper and render a JSON body on this XML protocol.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", "does-not-exist-queue")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .contentType(containsString("xml"))
            .body("ErrorResponse.Error.Type", equalTo("Sender"))
            .body("ErrorResponse.Error.Code", equalTo("AWS.SimpleQueueService.NonExistentQueue"))
            .body("ErrorResponse.Error.Message",
                    equalTo("The specified queue does not exist for this wsdl version."));
    }

    @Test
    void sendMessageBatch_queryProtocol_persistsAwsTraceHeaderPerEntry() {
        String traceQueueName = "query-batch-trace-queue";
        String traceQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", traceQueueName)
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", traceQueueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "a")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", "first")
                .formParam("SendMessageBatchRequestEntry.1.MessageSystemAttribute.1.Name", "AWSTraceHeader")
                .formParam("SendMessageBatchRequestEntry.1.MessageSystemAttribute.1.Value.DataType", "String")
                .formParam("SendMessageBatchRequestEntry.1.MessageSystemAttribute.1.Value.StringValue", "Root=1-5759e988-bd862e3fe1be46a994272793")
                .formParam("SendMessageBatchRequestEntry.2.Id", "b")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", "second")
                .formParam("SendMessageBatchRequestEntry.2.MessageSystemAttribute.1.Name", "AWSTraceHeader")
                .formParam("SendMessageBatchRequestEntry.2.MessageSystemAttribute.1.Value.DataType", "String")
                .formParam("SendMessageBatchRequestEntry.2.MessageSystemAttribute.1.Value.StringValue", "Root=1-5759e988-bd862e3fe1be46a994272794;Sampled=1")
            .when().post("/").then().statusCode(200);

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", traceQueueUrl)
                .formParam("MaxNumberOfMessages", "10")
                .formParam("VisibilityTimeout", "0")
                .formParam("MessageSystemAttributeName.1", "AWSTraceHeader")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Value>Root=1-5759e988-bd862e3fe1be46a994272793</Value>"))
                .body(containsString("<Value>Root=1-5759e988-bd862e3fe1be46a994272794;Sampled=1</Value>"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", traceQueueUrl)
            .when().post("/");
        }
    }


    @Test
    void receiveMessageWithoutWaitTimeSecondsHonoursQueueReceiveMessageWaitTimeSeconds() {
        String longPollQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-long-poll-attr-queue")
            .formParam("Attribute.1.Name", "ReceiveMessageWaitTimeSeconds")
            .formParam("Attribute.1.Value", "1")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            long start = System.nanoTime();
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", longPollQueueUrl)
            .when().post("/").then().statusCode(200)
                .body(not(containsString("<Message>")));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs >= 900,
                    "Omitting WaitTimeSeconds must long poll for the queue's ReceiveMessageWaitTimeSeconds, but returned after " + elapsedMs + "ms");

            start = System.nanoTime();
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", longPollQueueUrl)
                .formParam("WaitTimeSeconds", "0")
            .when().post("/").then().statusCode(200)
                .body(not(containsString("<Message>")));
            elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs < 1000,
                    "WaitTimeSeconds=0 must override the queue attribute, but returned after " + elapsedMs + "ms");
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", longPollQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void receiveMessageRejectsInvalidWaitTimeSeconds() {
        String rangeQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-wait-time-range-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            for (String invalid : new String[]{"-1", "21", "1.5", "abc"}) {
                given()
                    .contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "ReceiveMessage")
                    .formParam("QueueUrl", rangeQueueUrl)
                    .formParam("WaitTimeSeconds", invalid)
                .when().post("/").then()
                    .statusCode(400)
                    .body(containsString("<Code>InvalidParameterValue</Code>"))
                    .body(containsString("WaitTimeSeconds"));
            }
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", rangeQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void getQueueAttributesAllReturnsTheAwsAttributeSetForAStandardQueue() {
        String attrQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-attribute-defaults-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            Map<String, String> attributes = allQueueAttributes(attrQueueUrl);

            assertEquals("1048576", attributes.get("MaximumMessageSize"),
                    "MaximumMessageSize must default to the AWS value of 1048576 bytes");
            assertEquals("true", attributes.get("SqsManagedSseEnabled"),
                    "A queue without a KMS key reports SSE-SQS enabled");
            assertEquals("30", attributes.get("VisibilityTimeout"));
            assertEquals("345600", attributes.get("MessageRetentionPeriod"));
            assertEquals("0", attributes.get("DelaySeconds"));
            assertEquals("0", attributes.get("ReceiveMessageWaitTimeSeconds"));
            assertTrue(attributes.containsKey("QueueArn"));
            assertTrue(attributes.containsKey("CreatedTimestamp"));
            assertTrue(attributes.containsKey("LastModifiedTimestamp"));
            assertTrue(attributes.containsKey("ApproximateNumberOfMessages"));
            assertTrue(attributes.containsKey("ApproximateNumberOfMessagesNotVisible"));
            assertTrue(attributes.containsKey("ApproximateNumberOfMessagesDelayed"));
            assertFalse(attributes.containsKey("Policy"),
                    "Policy is only returned once set");
            assertFalse(attributes.containsKey("RedrivePolicy"),
                    "RedrivePolicy is only returned once set");
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", attrQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void setQueueAttributesRejectsMaximumMessageSizeAboveTheAwsLimit() {
        String limitQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-max-message-size-range-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SetQueueAttributes")
                .formParam("QueueUrl", limitQueueUrl)
                .formParam("Attribute.1.Name", "MaximumMessageSize")
                .formParam("Attribute.1.Value", "1048577")
            .when().post("/").then()
                .statusCode(400)
                .body(containsString("<Code>InvalidAttributeValue</Code>"));

            assertEquals("1048576", allQueueAttributes(limitQueueUrl).get("MaximumMessageSize"),
                    "A rejected SetQueueAttributes must leave the stored value untouched");
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", limitQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void setQueueAttributesRejectsMessageRetentionPeriodOutsideTheAwsRange() {
        String retentionQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-retention-range-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SetQueueAttributes")
                .formParam("QueueUrl", retentionQueueUrl)
                .formParam("Attribute.1.Name", "MessageRetentionPeriod")
                .formParam("Attribute.1.Value", "0")
            .when().post("/").then()
                .statusCode(400)
                .body(containsString("<Code>InvalidAttributeValue</Code>"))
                .body(containsString("<Message>Invalid value for the parameter MessageRetentionPeriod.</Message>"));

            assertEquals("345600", allQueueAttributes(retentionQueueUrl).get("MessageRetentionPeriod"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", retentionQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void delaySecondsAboveTheAwsMaximumIsRejected() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-delay-range-queue")
            .formParam("Attribute.1.Name", "DelaySeconds")
            .formParam("Attribute.1.Value", "901")
        .when().post("/").then()
            .statusCode(400)
            .body(containsString("<Code>InvalidAttributeValue</Code>"))
            .body(containsString("<Message>Invalid value for the parameter DelaySeconds.</Message>"));

        String delayQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-delay-range-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", delayQueueUrl)
                .formParam("MessageBody", "x")
                .formParam("DelaySeconds", "901")
            .when().post("/").then()
                .statusCode(400)
                .body(containsString("<Code>InvalidParameterValue</Code>"))
                .body(containsString("Value 901 for parameter DelaySeconds is invalid. Reason: Must be &gt;= 0 and &lt;= 900."));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", delayQueueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "ok")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", "x")
                .formParam("SendMessageBatchRequestEntry.1.DelaySeconds", "900")
                .formParam("SendMessageBatchRequestEntry.2.Id", "late")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", "x")
                .formParam("SendMessageBatchRequestEntry.2.DelaySeconds", "901")
            .when().post("/").then()
                .statusCode(200)
                .body("SendMessageBatchResponse.SendMessageBatchResult.SendMessageBatchResultEntry.Id", equalTo("ok"))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.Id", equalTo("late"))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.Code",
                        equalTo("InvalidParameterValue"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", delayQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void malformedMessageAttributeValuesAreRejected() {
        String attributeQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-attribute-value-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("MessageBody", "x")
                .formParam("MessageAttribute.1.Name", "empty")
                .formParam("MessageAttribute.1.Value.DataType", "String")
                .formParam("MessageAttribute.1.Value.StringValue", "")
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Type", equalTo("Sender"))
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo(
                        "Message (user) attribute 'empty' must contain a non-empty value of type 'String'."));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("MessageBody", "x")
                .formParam("MessageAttribute.1.Name", "bin")
                .formParam("MessageAttribute.1.Value.DataType", "Binary")
                .formParam("MessageAttribute.1.Value.BinaryValue", "not base64!")
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("MessageBody", "x")
                .formParam("MessageAttribute.1.Name", "bin")
                .formParam("MessageAttribute.1.Value.DataType", "Binary")
                .formParam("MessageAttribute.1.Value.BinaryValue", "")
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("MessageBody", "x")
                .formParam("MessageAttribute.1.Name", "novalue")
                .formParam("MessageAttribute.1.Value.DataType", "String")
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo(
                        "Message (user) attribute 'novalue' must contain a non-empty value of type 'String'."));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("MessageBody", "x")
                .formParam("MessageAttribute.1.Name", "notype")
                .formParam("MessageAttribute.1.Value.StringValue", "v")
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo("Missing required parameter DataType"));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("MessageBody", "x")
                .formParam("MessageAttribute.1.Name", "odd")
                .formParam("MessageAttribute.1.Value.DataType", ".")
                .formParam("MessageAttribute.1.Value.StringValue", "v")
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo("Type for parameter "
                        + "MessageAttributes.Attribute_name.DataType must be prefixed with "
                        + "\"String\", \"Binary\", or \"Number\", but was: ."));

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "ok")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", "x")
                .formParam("SendMessageBatchRequestEntry.1.MessageAttribute.1.Name", "bin")
                .formParam("SendMessageBatchRequestEntry.1.MessageAttribute.1.Value.DataType", "Binary")
                .formParam("SendMessageBatchRequestEntry.1.MessageAttribute.1.Value.BinaryValue", "AQID")
                .formParam("SendMessageBatchRequestEntry.2.Id", "empty")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", "x")
                .formParam("SendMessageBatchRequestEntry.2.MessageAttribute.1.Name", "a")
                .formParam("SendMessageBatchRequestEntry.2.MessageAttribute.1.Value.DataType", "Number")
                .formParam("SendMessageBatchRequestEntry.2.MessageAttribute.1.Value.StringValue", "")
                .formParam("SendMessageBatchRequestEntry.3.Id", "bad-binary")
                .formParam("SendMessageBatchRequestEntry.3.MessageBody", "x")
                .formParam("SendMessageBatchRequestEntry.3.MessageAttribute.1.Name", "b")
                .formParam("SendMessageBatchRequestEntry.3.MessageAttribute.1.Value.DataType", "Binary")
                .formParam("SendMessageBatchRequestEntry.3.MessageAttribute.1.Value.BinaryValue", "not base64!")
            .when().post("/").then()
                .statusCode(200)
                .body("SendMessageBatchResponse.SendMessageBatchResult.SendMessageBatchResultEntry.Id", equalTo("ok"))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.Id",
                        contains("empty", "bad-binary"))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.Code",
                        everyItem(equalTo("InvalidParameterValue")))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.SenderFault",
                        everyItem(equalTo("true")));

            String bigBody = "x".repeat(400_000);
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "a")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", bigBody)
                .formParam("SendMessageBatchRequestEntry.2.Id", "b")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", bigBody)
                .formParam("SendMessageBatchRequestEntry.3.Id", "c")
                .formParam("SendMessageBatchRequestEntry.3.MessageBody", bigBody)
                .formParam("SendMessageBatchRequestEntry.3.MessageAttribute.1.Name", "a")
                .formParam("SendMessageBatchRequestEntry.3.MessageAttribute.1.Value.DataType", "String")
                .formParam("SendMessageBatchRequestEntry.3.MessageAttribute.1.Value.StringValue", "")
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("AWS.SimpleQueueService.BatchRequestTooLong"));

            String fittingBody = "x".repeat(300_000);
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", attributeQueueUrl)
                .formParam("SendMessageBatchRequestEntry.1.Id", "a")
                .formParam("SendMessageBatchRequestEntry.1.MessageBody", fittingBody)
                .formParam("SendMessageBatchRequestEntry.2.Id", "b")
                .formParam("SendMessageBatchRequestEntry.2.MessageBody", fittingBody)
                .formParam("SendMessageBatchRequestEntry.3.Id", "c")
                .formParam("SendMessageBatchRequestEntry.3.MessageBody", fittingBody)
                .formParam("SendMessageBatchRequestEntry.3.MessageAttribute.1.Name", "big")
                .formParam("SendMessageBatchRequestEntry.3.MessageAttribute.1.Value.StringValue",
                        "y".repeat(200_000))
            .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("AWS.SimpleQueueService.BatchRequestTooLong"));

            assertEquals("1", allQueueAttributes(attributeQueueUrl).get("ApproximateNumberOfMessages"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", attributeQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void receiveMessageReturnsPerMessageSenderId() {
        String testQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "per-message-sender-id-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            String auth1 = "AWS4-HMAC-SHA256 Credential=111122223333/20260215/us-east-1/sqs/aws4_request, "
                    + "SignedHeaders=host, Signature=abc";
            String auth2 = "AWS4-HMAC-SHA256 Credential=444455556666/20260215/us-east-1/sqs/aws4_request, "
                    + "SignedHeaders=host, Signature=abc";

            given()
                .header("Authorization", auth1)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", testQueueUrl)
                .formParam("MessageBody", "msg-sender-1")
            .when().post("/").then().statusCode(200);

            given()
                .header("Authorization", auth2)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", testQueueUrl)
                .formParam("MessageBody", "msg-sender-2")
            .when().post("/").then().statusCode(200);

            XmlPath xml = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", testQueueUrl)
                .formParam("MaxNumberOfMessages", "10")
                .formParam("VisibilityTimeout", "0")
                .formParam("MessageSystemAttributeName.1", "SenderId")
            .when().post("/").then().statusCode(200)
                .body(containsString("<Value>111122223333</Value>"))
                .body(containsString("<Value>444455556666</Value>"))
                .extract().xmlPath();

            List<String> bodies = xml.getList(
                    "ReceiveMessageResponse.ReceiveMessageResult.Message.Body", String.class);
            assertEquals(2, bodies.size());
            int idx1 = bodies.indexOf("msg-sender-1");
            int idx2 = bodies.indexOf("msg-sender-2");
            assertTrue(idx1 >= 0 && idx2 >= 0);

            List<String> senderIds = xml.getList(
                    "ReceiveMessageResponse.ReceiveMessageResult.Message.Attribute.Value", String.class);
            assertEquals("111122223333", senderIds.get(idx1));
            assertEquals("444455556666", senderIds.get(idx2));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", testQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void changeMessageVisibility_callerInAnotherAccount_changesTheQueueOwnersMessage() {
        String owner = "AWS4-HMAC-SHA256 Credential=111122223333/20260215/us-east-1/sqs/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String consumer = "AWS4-HMAC-SHA256 Credential=444455556666/20260215/us-east-1/sqs/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String queueUrl = given()
            .header("Authorization", owner)
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "cross-account-visibility-queue")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            given()
                .header("Authorization", owner)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", queueUrl)
                .formParam("MessageBody", "cross-account")
            .when().post("/").then().statusCode(200);

            String receiptHandle = given()
                .header("Authorization", consumer)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", queueUrl)
                .formParam("VisibilityTimeout", "60")
            .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString("ReceiveMessageResponse.ReceiveMessageResult.Message.ReceiptHandle");

            given()
                .header("Authorization", consumer)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ChangeMessageVisibility")
                .formParam("QueueUrl", queueUrl)
                .formParam("ReceiptHandle", receiptHandle)
                .formParam("VisibilityTimeout", "0")
            .when().post("/").then().statusCode(200);

            given()
                .header("Authorization", owner)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", queueUrl)
            .when().post("/").then().statusCode(200)
                .body("ReceiveMessageResponse.ReceiveMessageResult.Message.Body", equalTo("cross-account"));
        } finally {
            given()
                .header("Authorization", owner)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", queueUrl)
            .when().post("/");
        }
    }

    @Test
    void getQueueAttributes_callerInAnotherAccount_returnsTheQueueOwnersAttributes() {
        String owner = "AWS4-HMAC-SHA256 Credential=111122223333/20260215/us-east-1/sqs/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String caller = "AWS4-HMAC-SHA256 Credential=444455556666/20260215/us-east-1/sqs/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String queueUrl = given()
            .header("Authorization", owner)
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "cross-account-attributes-queue")
            .formParam("Attribute.1.Name", "VisibilityTimeout")
            .formParam("Attribute.1.Value", "45")
        .when().post("/").then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        try {
            XmlPath xml = given()
                .header("Authorization", caller)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "GetQueueAttributes")
                .formParam("QueueUrl", queueUrl)
                .formParam("AttributeName.1", "VisibilityTimeout")
                .formParam("AttributeName.2", "QueueArn")
            .when().post("/").then().statusCode(200)
                .extract().xmlPath();

            List<String> names = xml.getList(
                    "GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.Name", String.class);
            List<String> values = xml.getList(
                    "GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.Value", String.class);
            assertEquals("45", values.get(names.indexOf("VisibilityTimeout")));
            assertEquals("arn:aws:sqs:us-east-1:111122223333:cross-account-attributes-queue",
                    values.get(names.indexOf("QueueArn")));
        } finally {
            given()
                .header("Authorization", owner)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", queueUrl)
            .when().post("/");
        }
    }

    private static Map<String, String> allQueueAttributes(String url) {
        XmlPath xml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", url)
            .formParam("AttributeName.1", "All")
        .when().post("/").then()
            .statusCode(200)
            .extract().xmlPath();

        List<String> names = xml.getList(
                "GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.Name", String.class);
        List<String> values = xml.getList(
                "GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.Value", String.class);
        Map<String, String> attributes = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            attributes.put(names.get(i), values.get(i));
        }
        return attributes;
    }

    @Test
    void batchRequestsWithMoreThanTenEntriesAreRejectedWithoutProcessingAnyEntry() {
        String batchQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-batch-limit-queue")
        .when().post("/")
        .then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        try {
            // 1. SendMessageBatch with 11 entries rejects and stores nothing
            RequestSpecification sendRequest = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", batchQueueUrl);
            for (int i = 1; i <= 11; i++) {
                sendRequest = sendRequest
                    .formParam("SendMessageBatchRequestEntry." + i + ".Id", "e" + i)
                    .formParam("SendMessageBatchRequestEntry." + i + ".MessageBody", "m" + i);
            }
            sendRequest.when().post("/")
                .then().statusCode(400)
                .body(containsString("AWS.SimpleQueueService.TooManyEntriesInBatchRequest"));

            assertEquals("0", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessages"));
            assertEquals("0", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessagesNotVisible"));

            // 2. Seed 2 messages and receive them to get valid receipt handles
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", batchQueueUrl)
                .formParam("MessageBody", "seed-1")
            .when().post("/")
            .then().statusCode(200);

            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage")
                .formParam("QueueUrl", batchQueueUrl)
                .formParam("MessageBody", "seed-2")
            .when().post("/")
            .then().statusCode(200);

            XmlPath receiveXml = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", batchQueueUrl)
                .formParam("MaxNumberOfMessages", "10")
                .formParam("VisibilityTimeout", "300")
            .when().post("/")
            .then().statusCode(200)
                .extract().xmlPath();
            List<String> receiptHandles = receiveXml.getList(
                    "ReceiveMessageResponse.ReceiveMessageResult.Message.ReceiptHandle", String.class);
            assertEquals(2, receiptHandles.size());

            assertEquals("0", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessages"));
            assertEquals("2", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessagesNotVisible"));

            // 3. ChangeMessageVisibilityBatch with 11 entries rejects and does not change visibility
            addReceiptHandleEntries(
                    given()
                        .contentType("application/x-www-form-urlencoded")
                        .formParam("Action", "ChangeMessageVisibilityBatch")
                        .formParam("QueueUrl", batchQueueUrl),
                    "ChangeMessageVisibilityBatchRequestEntry", "v", receiptHandles,
                    Map.of("VisibilityTimeout", "0"))
            .when().post("/")
            .then().statusCode(400)
                .body(containsString("AWS.SimpleQueueService.TooManyEntriesInBatchRequest"));

            assertEquals("0", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessages"));
            assertEquals("2", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessagesNotVisible"));

            // 4. DeleteMessageBatch with 11 entries rejects and preserves seeded messages
            addReceiptHandleEntries(
                    given()
                        .contentType("application/x-www-form-urlencoded")
                        .formParam("Action", "DeleteMessageBatch")
                        .formParam("QueueUrl", batchQueueUrl),
                    "DeleteMessageBatchRequestEntry", "d", receiptHandles, Map.of())
            .when().post("/")
            .then().statusCode(400)
                .body(containsString("AWS.SimpleQueueService.TooManyEntriesInBatchRequest"));

            assertEquals("0", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessages"));
            assertEquals("2", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessagesNotVisible"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", batchQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void batchRequestsWithNumberingGapAreRejectedWhenTotalEntriesExceedTen() {
        String batchQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-batch-gap-queue")
        .when().post("/")
        .then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        try {
            // Indices 1..4 and 6..12: gap at 5, total 11 entries
            RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", batchQueueUrl);
            int[] indices = {1, 2, 3, 4, 6, 7, 8, 9, 10, 11, 12};
            for (int idx : indices) {
                request = request
                    .formParam("SendMessageBatchRequestEntry." + idx + ".Id", "e" + idx)
                    .formParam("SendMessageBatchRequestEntry." + idx + ".MessageBody", "m" + idx);
            }
            request.when().post("/")
                .then()
                .statusCode(400)
                .body(containsString("AWS.SimpleQueueService.TooManyEntriesInBatchRequest"));

            assertEquals("0", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessages"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", batchQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void batchRequestsWithEleventhEntryMissingIdAreRejectedWhenTotalEntriesExceedTen() {
        String batchQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-batch-no-id-queue")
        .when().post("/")
        .then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        try {
            // Entries 1..10 have Id and MessageBody; entry 11 has MessageBody but no Id
            RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessageBatch")
                .formParam("QueueUrl", batchQueueUrl);
            for (int i = 1; i <= 10; i++) {
                request = request
                    .formParam("SendMessageBatchRequestEntry." + i + ".Id", "e" + i)
                    .formParam("SendMessageBatchRequestEntry." + i + ".MessageBody", "m" + i);
            }
            request = request
                .formParam("SendMessageBatchRequestEntry.11.MessageBody", "m11");

            request.when().post("/")
                .then()
                .statusCode(400)
                .body(containsString("AWS.SimpleQueueService.TooManyEntriesInBatchRequest"));

            assertEquals("0", allQueueAttributes(batchQueueUrl).get("ApproximateNumberOfMessages"));
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", batchQueueUrl)
            .when().post("/");
        }
    }

    @Test
    void batchRequestsWithNoEntriesAreRejected() {
        String batchQueueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "query-batch-empty-queue")
        .when().post("/")
        .then().statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        try {
            Map<String, String> expectedMessages = Map.of(
                    "SendMessageBatch", "There should be at least one SendMessageBatchRequestEntry in the request.",
                    "DeleteMessageBatch", "There should be at least one DeleteMessageBatchRequestEntry in the request.",
                    "ChangeMessageVisibilityBatch", "There should be at least one ChangeMessageVisibilityBatchRequestEntry in the request."
            );
            for (Map.Entry<String, String> testCase : expectedMessages.entrySet()) {
                given()
                    .contentType("application/x-www-form-urlencoded")
                    .formParam("Action", testCase.getKey())
                    .formParam("QueueUrl", batchQueueUrl)
                .when().post("/")
                .then().statusCode(400)
                    .body(containsString("AWS.SimpleQueueService.EmptyBatchRequest"))
                    .body(containsString(testCase.getValue()));
            }
        } finally {
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", batchQueueUrl)
            .when().post("/");
        }
    }

    // Eleven entries: the real handles first, "dummy-rh" for the rest. extraParams are appended to each entry.
    private static RequestSpecification addReceiptHandleEntries(
            RequestSpecification request, String entryPrefix, String idPrefix,
            List<String> receiptHandles, Map<String, String> extraParams) {
        for (int i = 1; i <= 11; i++) {
            String rh = i <= receiptHandles.size() ? receiptHandles.get(i - 1) : "dummy-rh";
            request = request
                .formParam(entryPrefix + "." + i + ".Id", idPrefix + i)
                .formParam(entryPrefix + "." + i + ".ReceiptHandle", rh);
            for (Map.Entry<String, String> extra : extraParams.entrySet()) {
                request = request.formParam(entryPrefix + "." + i + "." + extra.getKey(), extra.getValue());
            }
        }
        return request;
    }

    @Test
    void queueUrlsUseTheFlociFormByDefault() {
        SqsQueueUrlRoundTrip.query("floci-url-queue",
                "http://localhost:4566/000000000000/floci-url-queue",
                "https://sqs.us-east-1.amazonaws.com/000000000000/floci-url-queue");
    }
}
