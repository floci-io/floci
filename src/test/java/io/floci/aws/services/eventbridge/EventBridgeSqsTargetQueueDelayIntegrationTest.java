package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.EventRuleQueue;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EventBridgeSqsTargetQueueDelayIntegrationTest {

    private static final String EB_CT = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void eventToStandardQueueIsHeldForTheQueueDelaySeconds() throws Exception {
        try (EventRuleQueue queue = EventRuleQueue.route("us-east-1", "eb-queue-delay-test",
                "{\"source\":[\"test.queue.delay\"]}", Map.of("DelaySeconds", "300"), null)) {
            putEvent("test.queue.delay", "StandardDelay");

            assertHeldForTheQueueDelay(queue);
        }
    }

    @Test
    void eventToFifoQueueIsHeldForTheQueueDelaySeconds() throws Exception {
        try (EventRuleQueue queue = EventRuleQueue.route("us-east-1", "eb-queue-delay-test.fifo",
                "{\"source\":[\"test.queue.delay.fifo\"]}",
                Map.of("FifoQueue", "true", "ContentBasedDeduplication", "true", "DelaySeconds", "300"),
                "test-group-1")) {
            putEvent("test.queue.delay.fifo", "FifoDelay");

            assertHeldForTheQueueDelay(queue);
        }
    }

    private static void assertHeldForTheQueueDelay(EventRuleQueue queue) throws Exception {
        assertEquals("1", queue.queueAttribute("ApproximateNumberOfMessagesDelayed"));
        assertEquals("0", queue.queueAttribute("ApproximateNumberOfMessages"));
        assertTrue(queue.drain().isEmpty(), "the event was receivable before the queue DelaySeconds elapsed");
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
}
