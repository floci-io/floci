package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A notification delivered to an SQS queue is held back for the queue's DelaySeconds, as any message
 * sent to that queue is. The s3:TestEvent sent when the configuration is saved and the event of an
 * upload both go through the queue's delay.
 */
@QuarkusTest
class S3NotificationQueueDelayIntegrationTest {

    private static final String SQS_CONTENT_TYPE = "application/x-www-form-urlencoded";
    private static final String BUCKET = "notification-queue-delay-bucket";

    @Test
    void queueDelaySecondsHoldsBackTheTestEventAndTheObjectEvent() {
        String queueName = "notification-queue-delay-queue";
        String queueUrl = createDelayedQueue(queueName);

        given().put("/" + BUCKET).then().statusCode(200);

        try {
            given()
                .contentType("application/xml")
                .queryParam("notification", "")
                .body("""
                    <NotificationConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                        <QueueConfiguration>
                            <Id>created</Id>
                            <Queue>arn:aws:sqs:us-east-1:000000000000:%s</Queue>
                            <Event>s3:ObjectCreated:*</Event>
                        </QueueConfiguration>
                    </NotificationConfiguration>
                    """.formatted(queueName))
            .when()
                .put("/" + BUCKET)
            .then()
                .statusCode(200);

            given().body("held-back").put("/" + BUCKET + "/delayed.txt").then().statusCode(200);

            await("both notifications held back by the queue delay")
                    .atMost(Duration.ofSeconds(10))
                    .pollInterval(Duration.ofMillis(250))
                    .until(() -> queueAttribute(queueUrl, "ApproximateNumberOfMessagesDelayed"),
                            count -> "2".equals(count));
            assertEquals("0", queueAttribute(queueUrl, "ApproximateNumberOfMessages"));
        } finally {
            given()
                .contentType("application/xml")
                .queryParam("notification", "")
                .body("<NotificationConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"/>")
                .put("/" + BUCKET);
            given().delete("/" + BUCKET + "/delayed.txt");
            given().delete("/" + BUCKET);
            deleteQueue(queueUrl);
        }
    }

    private String createDelayedQueue(String queueName) {
        return given()
            .contentType(SQS_CONTENT_TYPE)
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
            .formParam("Attribute.1.Name", "DelaySeconds")
            .formParam("Attribute.1.Value", "60")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    private String queueAttribute(String queueUrl, String name) {
        return given()
            .contentType(SQS_CONTENT_TYPE)
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", queueUrl)
            .formParam("AttributeName.1", name)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath()
            .getString("GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.find { it.Name == '"
                    + name + "' }.Value");
    }

    private void deleteQueue(String queueUrl) {
        given()
            .contentType(SQS_CONTENT_TYPE)
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", queueUrl)
        .when()
            .post("/");
    }
}
