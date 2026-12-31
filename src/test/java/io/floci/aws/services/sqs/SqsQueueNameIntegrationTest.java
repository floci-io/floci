package io.floci.aws.services.sqs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** CreateQueue refuses a name SQS does not allow, on both protocols, and makes no queue. */
@QuarkusTest
class SqsQueueNameIntegrationTest {

    @Test
    void anIllegalCharacterOrAnOverlongNameIsRefusedAndMakesNoQueue() {
        String unique = UUID.randomUUID().toString();
        assertRefused(unique + "!bad", Map.of(), SqsQueueNameRefusals.STANDARD);
        assertRefused(unique + "s".repeat(81 - unique.length()), Map.of(), SqsQueueNameRefusals.STANDARD);
        assertRefused(unique, Map.of(QueueAttributeName.FIFO_QUEUE, "true"), SqsQueueNameRefusals.FIFO);
    }

    @Test
    void aFifoNameWithoutFifoQueueTrueIsRefusedAndMakesNoQueue() {
        String fifoName = UUID.randomUUID() + ".fifo";
        assertRefused(fifoName, Map.of(), SqsQueueNameRefusals.STANDARD);
        assertRefused(fifoName, Map.of(QueueAttributeName.FIFO_QUEUE, "false"), SqsQueueNameRefusals.STANDARD);
    }

    @Test
    void anExistingFifoQueueIsReturnedOnlyWithFifoQueueTrue() {
        String fifoName = UUID.randomUUID() + ".fifo";
        Map<QueueAttributeName, String> fifoQueue = Map.of(QueueAttributeName.FIFO_QUEUE, "true");
        try (SqsClient sqs = sqsClient()) {
            String queueUrl = sqs.createQueue(r -> r.queueName(fifoName).attributes(fifoQueue)).queueUrl();
            try {
                assertCreateRefused(fifoName, Map.of(), SqsQueueNameRefusals.STANDARD);
                assertEquals(queueUrl,
                        sqs.createQueue(r -> r.queueName(fifoName).attributes(fifoQueue)).queueUrl());
            } finally {
                sqs.deleteQueue(r -> r.queueUrl(queueUrl));
            }
        }
    }

    @Test
    void aMissingAndAnEmptyNameAreRefused() {
        assertCreateRefused(null, Map.of(), SqsQueueNameRefusals.MISSING);
        assertCreateRefused("", Map.of(), SqsQueueNameRefusals.EMPTY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"!bad", ".fifo"})
    void theQueryProtocolRefusesAnIllegalCharacterAndAFifoNameWithoutFifoQueue(String ending) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", UUID.randomUUID() + ending)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
            .body("ErrorResponse.Error.Message", equalTo(SqsQueueNameRefusals.STANDARD));
    }

    private static void assertRefused(String queueName, Map<QueueAttributeName, String> attributes, String message) {
        assertCreateRefused(queueName, attributes, message);
        try (SqsClient sqs = sqsClient()) {
            assertThrows(QueueDoesNotExistException.class, () -> sqs.getQueueUrl(r -> r.queueName(queueName)));
        }
    }

    private static void assertCreateRefused(String queueName, Map<QueueAttributeName, String> attributes,
                                            String message) {
        try (SqsClient sqs = sqsClient()) {
            SqsException refused = assertThrows(SqsException.class,
                    () -> sqs.createQueue(r -> r.queueName(queueName).attributes(attributes)));

            assertEquals("InvalidParameterValue", refused.awsErrorDetails().errorCode());
            assertEquals(message, refused.awsErrorDetails().errorMessage());
        }
    }

    private static SqsClient sqsClient() {
        return AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1);
    }
}
