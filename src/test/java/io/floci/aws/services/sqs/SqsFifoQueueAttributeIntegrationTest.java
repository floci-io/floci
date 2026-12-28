package io.floci.aws.services.sqs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.SqsQueueAssertions.assertQueueAbsent;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A standard queue has no FifoQueue attribute, not even {@code false}, and a FIFO queue cannot become a standard one. */
@QuarkusTest
class SqsFifoQueueAttributeIntegrationTest {

    private static final String UNKNOWN_ATTRIBUTE = "Unknown Attribute FifoQueue.";
    private static final String TYPE_CHANGE =
            "Invalid value for the parameter FifoQueue. Reason: Modifying queue type is not supported.";

    private final String unique = UUID.randomUUID().toString();
    private final List<String> queueUrls = new ArrayList<>();
    private SqsClient sqs;

    @BeforeEach
    void openClient() {
        sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteQueues() {
        try {
            queueUrls.forEach(url -> sqs.deleteQueue(r -> r.queueUrl(url)));
        } finally {
            sqs.close();
        }
    }

    @Test
    void aStandardQueueWithFifoQueueFalseIsRefusedAsAnUnknownAttribute() {
        assertRefused("InvalidAttributeName", UNKNOWN_ATTRIBUTE,
                () -> createQueue(unique, Map.of(QueueAttributeName.FIFO_QUEUE, "false")));
        assertQueueAbsent(unique);
    }

    @Test
    void setQueueAttributesRefusesFifoQueueOnAStandardQueue() {
        String queueUrl = createQueue(unique, Map.of());

        assertRefused("InvalidAttributeName", UNKNOWN_ATTRIBUTE, () -> setFifoQueue(queueUrl, "true"));
        assertRefused("InvalidAttributeName", UNKNOWN_ATTRIBUTE, () -> setFifoQueue(queueUrl, "false"));

        assertEquals(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "30"), typeAndVisibilityTimeout(queueUrl));
    }

    @Test
    void setQueueAttributesRefusesToMakeAFifoQueueStandard() {
        String queueUrl = createFifoQueue();

        assertRefused("InvalidAttributeValue", TYPE_CHANGE, () -> setFifoQueue(queueUrl, "false"));
        assertEquals(Map.of(QueueAttributeName.FIFO_QUEUE, "true", QueueAttributeName.VISIBILITY_TIMEOUT, "30"),
                typeAndVisibilityTimeout(queueUrl));

        setFifoQueue(queueUrl, "true");
        assertEquals(Map.of(QueueAttributeName.FIFO_QUEUE, "true", QueueAttributeName.VISIBILITY_TIMEOUT, "7"),
                typeAndVisibilityTimeout(queueUrl));
    }

    @Test
    void theQueryProtocolRefusesToMakeAFifoQueueStandard() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "SetQueueAttributes")
            .formParam("QueueUrl", createFifoQueue())
            .formParam("Attribute.1.Name", "FifoQueue")
            .formParam("Attribute.1.Value", "false")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidAttributeValue"))
            .body("ErrorResponse.Error.Message", equalTo(TYPE_CHANGE));
    }

    private static void assertRefused(String code, String message, Executable call) {
        assertEquals(message, assertAwsError(code, 400, call).awsErrorDetails().errorMessage());
    }

    private String createFifoQueue() {
        return createQueue(unique + ".fifo", Map.of(QueueAttributeName.FIFO_QUEUE, "true"));
    }

    private String createQueue(String name, Map<QueueAttributeName, String> attributes) {
        String url = sqs.createQueue(r -> r.queueName(name).attributes(attributes)).queueUrl();
        queueUrls.add(url);
        return url;
    }

    /** Sends a VisibilityTimeout beside it, which a refusal must not store. */
    private void setFifoQueue(String queueUrl, String value) {
        sqs.setQueueAttributes(r -> r.queueUrl(queueUrl).attributes(
                Map.of(QueueAttributeName.FIFO_QUEUE, value, QueueAttributeName.VISIBILITY_TIMEOUT, "7")));
    }

    private Map<QueueAttributeName, String> typeAndVisibilityTimeout(String queueUrl) {
        return sqs.getQueueAttributes(r -> r.queueUrl(queueUrl).attributeNames(
                QueueAttributeName.FIFO_QUEUE, QueueAttributeName.VISIBILITY_TIMEOUT)).attributes();
    }
}
