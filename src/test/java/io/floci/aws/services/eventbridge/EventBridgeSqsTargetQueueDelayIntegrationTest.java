package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.*;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EventBridgeSqsTargetQueueDelayIntegrationTest {

    private static final String EB_CT  = "application/x-amz-json-1.1";
    private static final String SQS_CT = "application/x-amz-json-1.0";

    private static String delayedQueueUrl;
    private static String delayedQueueArn;
    private static String fifoDelayedQueueUrl;
    private static String fifoDelayedQueueArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createStandardQueueWithDelaySeconds() {
        delayedQueueUrl = given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.CreateQueue")
                .body("{\"QueueName\":\"eb-queue-delay-test\",\"Attributes\":{\"DelaySeconds\":\"300\"}}")
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("QueueUrl");

        delayedQueueArn = queueArn("eb-queue-delay-test", delayedQueueUrl);
    }

    @Test
    @Order(2)
    void createFifoQueueWithDelaySeconds() {
        fifoDelayedQueueUrl = given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.CreateQueue")
                .body("""
                        {
                          "QueueName": "eb-queue-delay-test.fifo",
                          "Attributes": {
                            "FifoQueue": "true",
                            "ContentBasedDeduplication": "true",
                            "DelaySeconds": "300"
                          }
                        }
                        """)
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("QueueUrl");

        fifoDelayedQueueArn = queueArn("eb-queue-delay-test.fifo", fifoDelayedQueueUrl);
    }

    @Test
    @Order(3)
    void putRulesAndTargets() {
        putRule("queue-delay-rule", "test.queue.delay");
        putSqsTarget("queue-delay-rule", "DelayedTarget", delayedQueueArn, null);

        putRule("queue-delay-fifo-rule", "test.queue.delay.fifo");
        putSqsTarget("queue-delay-fifo-rule", "DelayedFifoTarget", fifoDelayedQueueArn, "test-group-1");
    }

    @Test
    @Order(4)
    void eventToStandardQueueIsHeldForTheQueueDelaySeconds() {
        putEvent("test.queue.delay", "StandardDelay");

        given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
                .body("{\"QueueUrl\":\"" + delayedQueueUrl + "\",\"AttributeNames\":[\"All\"]}")
                .when().post("/0000000000/eb-queue-delay-test")
                .then().statusCode(200)
                .body("Attributes.ApproximateNumberOfMessagesDelayed", equalTo("1"))
                .body("Attributes.ApproximateNumberOfMessages", equalTo("0"));

        receiveNothing("/0000000000/eb-queue-delay-test", delayedQueueUrl);
    }

    @Test
    @Order(5)
    void eventToFifoQueueIsHeldForTheQueueDelaySeconds() {
        putEvent("test.queue.delay.fifo", "FifoDelay");

        given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
                .body("{\"QueueUrl\":\"" + fifoDelayedQueueUrl + "\",\"AttributeNames\":[\"All\"]}")
                .when().post("/0000000000/eb-queue-delay-test.fifo")
                .then().statusCode(200)
                .body("Attributes.ApproximateNumberOfMessagesDelayed", equalTo("1"))
                .body("Attributes.ApproximateNumberOfMessages", equalTo("0"));

        receiveNothing("/0000000000/eb-queue-delay-test.fifo", fifoDelayedQueueUrl);
    }

    private static String queueArn(String queueName, String queueUrl) {
        return given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"AttributeNames\":[\"QueueArn\"]}")
                .when().post("/0000000000/" + queueName)
                .then().statusCode(200)
                .extract().jsonPath().getString("Attributes.QueueArn");
    }

    private static void putRule(String ruleName, String source) {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutRule")
                .body("""
                        {
                          "Name": "%s",
                          "EventBusName": "default",
                          "EventPattern": "{\\"source\\":[\\"%s\\"]}"
                        }
                        """.formatted(ruleName, source))
                .when().post("/")
                .then().statusCode(200);
    }

    private static void putSqsTarget(String ruleName, String targetId, String queueArn, String messageGroupId) {
        String sqsParameters = messageGroupId == null
                ? ""
                : ", \"SqsParameters\": {\"MessageGroupId\": \"" + messageGroupId + "\"}";
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutTargets")
                .body("""
                        {
                          "Rule": "%s",
                          "EventBusName": "default",
                          "Targets": [{"Id": "%s", "Arn": "%s"%s}]
                        }
                        """.formatted(ruleName, targetId, queueArn, sqsParameters))
                .when().post("/")
                .then().statusCode(200)
                .body("FailedEntryCount", equalTo(0));
    }

    private static void putEvent(String source, String detailType) {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutEvents")
                .body("""
                        {
                          "Entries": [{
                            "EventBusName": "default",
                            "Source": "%s",
                            "DetailType": "%s",
                            "Detail": "{\\"msg\\":\\"hello\\"}"
                          }]
                        }
                        """.formatted(source, detailType))
                .when().post("/")
                .then().statusCode(200)
                .body("FailedEntryCount", equalTo(0));
    }

    private static void receiveNothing(String path, String queueUrl) {
        List<?> messages = given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.ReceiveMessage")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"MaxNumberOfMessages\":1}")
                .when().post(path)
                .then().statusCode(200)
                .extract().jsonPath().getList("Messages");
        Assertions.assertTrue(messages == null || messages.isEmpty(),
                "the event was receivable before the queue DelaySeconds elapsed");
    }
}
