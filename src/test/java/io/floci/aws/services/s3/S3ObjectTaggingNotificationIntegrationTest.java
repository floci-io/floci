package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * PutObjectTagging and DeleteObjectTagging emit s3:ObjectTagging:Put and s3:ObjectTagging:Delete,
 * as on AWS. GuardDuty Malware Protection for S3 reports a verdict by tagging the object, and
 * consumers subscribe to that tagging event.
 */
@QuarkusTest
class S3ObjectTaggingNotificationIntegrationTest {

    private static final String BUCKET = "object-tagging-notification-bucket";
    private static final String KEY = "uploads/scanned.txt";

    @Test
    void taggingEmitsObjectTaggingNotifications() {
        String putQueueName = "object-tagging-put-queue";
        String wildcardQueueName = "object-tagging-wildcard-queue";
        String createdQueueName = "object-tagging-created-queue";
        String putQueueUrl = createQueue(putQueueName);
        String wildcardQueueUrl = createQueue(wildcardQueueName);
        String createdQueueUrl = createQueue(createdQueueName);

        given().put("/" + BUCKET).then().statusCode(200);
        given().body("scanned").put("/" + BUCKET + "/" + KEY).then().statusCode(200);

        try {
            given()
                .contentType("application/xml")
                .queryParam("notification", "")
                .body("""
                    <NotificationConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                        <QueueConfiguration>
                            <Id>tagging-put</Id>
                            <Queue>arn:aws:sqs:us-east-1:000000000000:%s</Queue>
                            <Event>s3:ObjectTagging:Put</Event>
                        </QueueConfiguration>
                        <QueueConfiguration>
                            <Id>tagging-wildcard</Id>
                            <Queue>arn:aws:sqs:us-east-1:000000000000:%s</Queue>
                            <Event>s3:ObjectTagging:*</Event>
                        </QueueConfiguration>
                        <QueueConfiguration>
                            <Id>created</Id>
                            <Queue>arn:aws:sqs:us-east-1:000000000000:%s</Queue>
                            <Event>s3:ObjectCreated:*</Event>
                        </QueueConfiguration>
                    </NotificationConfiguration>
                    """.formatted(putQueueName, wildcardQueueName, createdQueueName))
            .when()
                .put("/" + BUCKET)
            .then()
                .statusCode(200);

            consumeMessage(putQueueUrl, "\"Event\":\"s3:TestEvent\"");
            consumeMessage(wildcardQueueUrl, "\"Event\":\"s3:TestEvent\"");
            consumeMessage(createdQueueUrl, "\"Event\":\"s3:TestEvent\"");

            given()
                .contentType("application/xml")
                .queryParam("tagging", "")
                .body("""
                    <Tagging><TagSet><Tag>
                        <Key>GuardDutyMalwareScanStatus</Key><Value>NO_THREATS_FOUND</Value>
                    </Tag></TagSet></Tagging>
                    """)
            .when()
                .put("/" + BUCKET + "/" + KEY)
            .then()
                .statusCode(200);

            String putEvent = consumeMessage(putQueueUrl, "\"eventName\":\"ObjectTagging:Put\"");
            assertThat(putEvent, containsString("\"key\":\"" + KEY + "\""));
            assertThat(putEvent, containsString("\"name\":\"" + BUCKET + "\""));
            consumeMessage(wildcardQueueUrl, "\"eventName\":\"ObjectTagging:Put\"");
            assertQueueEmpty(createdQueueUrl);

            given()
                .queryParam("tagging", "")
            .when()
                .delete("/" + BUCKET + "/" + KEY)
            .then()
                .statusCode(204);

            consumeMessage(wildcardQueueUrl, "\"eventName\":\"ObjectTagging:Delete\"");
            assertQueueEmpty(putQueueUrl);
            assertQueueEmpty(createdQueueUrl);
        } finally {
            given()
                .contentType("application/xml")
                .queryParam("notification", "")
                .body("<NotificationConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"/>")
                .put("/" + BUCKET);

            deleteQueue(putQueueUrl);
            deleteQueue(wildcardQueueUrl);
            deleteQueue(createdQueueUrl);
        }
    }

    private String createQueue(String queueName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    /** Receives one message, asserts its body, deletes it and returns the body. */
    private String consumeMessage(String queueUrl, String expectedBodyPart) {
        XmlPath message = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
            .formParam("WaitTimeSeconds", "5")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ReceiveMessageResponse.ReceiveMessageResult.Message.Body", containsString(expectedBodyPart))
            .extract().xmlPath();

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("ReceiptHandle",
                message.getString("ReceiveMessageResponse.ReceiveMessageResult.Message.ReceiptHandle"))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        return message.getString("ReceiveMessageResponse.ReceiveMessageResult.Message.Body");
    }

    private void assertQueueEmpty(String queueUrl) {
        String response = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().body().asString();
        assertThat(response, not(containsString("<Message>")));
    }

    private void deleteQueue(String queueUrl) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", queueUrl)
        .when()
            .post("/");
    }
}
