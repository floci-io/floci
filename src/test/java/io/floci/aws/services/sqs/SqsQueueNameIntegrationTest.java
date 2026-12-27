package io.floci.aws.services.sqs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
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

    private static final String STANDARD_REFUSAL =
            "Can only include alphanumeric characters, hyphens, or underscores. 1 to 80 in length";
    private static final String FIFO_REFUSAL =
            "The name of a FIFO queue can only include alphanumeric characters, hyphens, or underscores, "
                    + "must end with .fifo suffix and be 1 to 80 in length.";

    @Test
    void anIllegalCharacterOrAnOverlongNameIsRefusedAndMakesNoQueue() {
        String unique = UUID.randomUUID().toString();
        assertRefused(unique + "!bad", Map.of(), STANDARD_REFUSAL);
        assertRefused(unique + "s".repeat(81 - unique.length()), Map.of(), STANDARD_REFUSAL);
        assertRefused(unique, Map.of(QueueAttributeName.FIFO_QUEUE, "true"), FIFO_REFUSAL);
    }

    @Test
    void aMissingAndAnEmptyNameAreRefused() {
        assertCreateRefused(null, Map.of(),
                "Value for parameter QueueName is invalid. Reason: Must specify a queue name.");
        assertCreateRefused("", Map.of(), "Queue name cannot be empty");
    }

    @Test
    void theQueryProtocolRefusesAnIllegalCharacter() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", UUID.randomUUID() + "!bad")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
            .body("ErrorResponse.Error.Message", equalTo(STANDARD_REFUSAL));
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
