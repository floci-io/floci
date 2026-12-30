package io.floci.aws.services.sqs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.sqs.SqsFifoQueueRefusals.THROUGHPUT_PAIR;
import static io.floci.aws.services.sqs.SqsFifoQueueRefusals.TYPE_CHANGE;
import static io.floci.aws.services.sqs.SqsFifoQueueRefusals.UNKNOWN_ATTRIBUTE;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.SqsQueueAssertions.assertQueueAbsent;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A standard queue has no FifoQueue attribute, not even {@code false}, and a FIFO queue cannot become a standard one. */
@QuarkusTest
class SqsFifoQueueAttributeIntegrationTest {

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
        assertAwsError("InvalidAttributeName", 400, UNKNOWN_ATTRIBUTE,
                () -> createQueue(unique, Map.of(QueueAttributeName.FIFO_QUEUE, "false")));
        assertQueueAbsent(unique);
    }

    @Test
    void setQueueAttributesRefusesFifoQueueOnAStandardQueue() {
        String queueUrl = createQueue(unique, Map.of());

        assertAwsError("InvalidAttributeName", 400, UNKNOWN_ATTRIBUTE, () -> setFifoQueue(queueUrl, "true"));
        assertAwsError("InvalidAttributeName", 400, UNKNOWN_ATTRIBUTE, () -> setFifoQueue(queueUrl, "false"));

        assertEquals(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "30"), typeAndVisibilityTimeout(queueUrl));
    }

    @Test
    void setQueueAttributesRefusesToMakeAFifoQueueStandard() {
        String queueUrl = createFifoQueue();

        assertAwsError("InvalidAttributeValue", 400, TYPE_CHANGE, () -> setFifoQueue(queueUrl, "false"));
        assertEquals(Map.of(QueueAttributeName.FIFO_QUEUE, "true", QueueAttributeName.VISIBILITY_TIMEOUT, "30"),
                typeAndVisibilityTimeout(queueUrl));

        setFifoQueue(queueUrl, "true");
        assertEquals(Map.of(QueueAttributeName.FIFO_QUEUE, "true", QueueAttributeName.VISIBILITY_TIMEOUT, "7"),
                typeAndVisibilityTimeout(queueUrl));
    }

    @Test
    void createQueueRefusesADifferentDeduplicationScopeOnADefaultFifoQueue() {
        String url = createFifoQueue();
        assertAwsError("QueueAlreadyExists", 400,
                "A queue already exists with the same name and a different value for attribute DeduplicationScope",
                () -> sqs.createQueue(r -> r.queueName(unique + ".fifo").attributes(Map.of(
                        QueueAttributeName.FIFO_QUEUE, "true", QueueAttributeName.DEDUPLICATION_SCOPE, "messageGroup"))));
        assertEquals(url, sqs.createQueue(r -> r.queueName(unique + ".fifo")
                .attributes(Map.of(QueueAttributeName.FIFO_QUEUE, "true"))).queueUrl());
    }

    @Test
    void createQueueRefusesPerGroupThroughputWithQueueScope() {
        String name = unique + ".fifo";
        assertAwsError("InvalidAttributeValue", 400, THROUGHPUT_PAIR, () -> createQueue(name, Map.of(
                QueueAttributeName.FIFO_QUEUE, "true",
                QueueAttributeName.DEDUPLICATION_SCOPE, "queue",
                QueueAttributeName.FIFO_THROUGHPUT_LIMIT, "perMessageGroupId")));
        assertQueueAbsent(name);
    }

    @Test
    void setQueueAttributesChecksTheResultingFifoThroughputSettings() {
        String url = createFifoQueue();
        QueueAttributeName scope = QueueAttributeName.DEDUPLICATION_SCOPE;
        QueueAttributeName limit = QueueAttributeName.FIFO_THROUGHPUT_LIMIT;
        sqs.setQueueAttributes(r -> r.queueUrl(url).attributes(Map.of(scope, "messageGroup")));
        sqs.setQueueAttributes(r -> r.queueUrl(url).attributes(Map.of(limit, "perMessageGroupId")));

        assertAwsError("InvalidAttributeValue", 400, THROUGHPUT_PAIR, () -> sqs.setQueueAttributes(r ->
                r.queueUrl(url).attributes(Map.of(scope, "queue", QueueAttributeName.VISIBILITY_TIMEOUT, "7"))));
        assertEquals(Map.of(scope, "messageGroup", limit, "perMessageGroupId", QueueAttributeName.VISIBILITY_TIMEOUT, "30"),
                sqs.getQueueAttributes(r -> r.queueUrl(url).attributeNames(scope, limit, QueueAttributeName.VISIBILITY_TIMEOUT))
                        .attributes());

        Map<QueueAttributeName, String> normal = Map.of(scope, "queue", limit, "perQueue");
        sqs.setQueueAttributes(r -> r.queueUrl(url).attributes(normal));
        assertEquals(normal, sqs.getQueueAttributes(r -> r.queueUrl(url).attributeNames(scope, limit)).attributes());
    }

    @Test
    void theJsonProtocolReportsTheSqsErrorTypeForInvalidThroughput() {
        String body = """
                {"QueueUrl":"%s","Attributes":{"FifoThroughputLimit":"perMessageGroupId"}}
                """.formatted(createFifoQueue());
        Response response = given()
                .contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "AmazonSQS.SetQueueAttributes")
                .body(body.getBytes(StandardCharsets.UTF_8))
                .post("/");
        assertEquals(400, response.statusCode());
        assertEquals("InvalidAttributeValue;Sender", response.header("x-amzn-query-error"));
        assertEquals("com.amazonaws.sqs#InvalidAttributeValue", response.jsonPath().getString("__type"));
        assertEquals(THROUGHPUT_PAIR, response.jsonPath().getString("message"));
    }

    @Test
    void theQueryProtocolRefusesToMakeAFifoQueueStandard() {
        assertQueryRefusal("FifoQueue", "false", TYPE_CHANGE);
    }

    @Test
    void theQueryProtocolRefusesPerGroupThroughputWithDefaultScope() {
        assertQueryRefusal("FifoThroughputLimit", "perMessageGroupId", THROUGHPUT_PAIR);
    }

    private void assertQueryRefusal(String name, String value, String message) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "SetQueueAttributes")
            .formParam("QueueUrl", createFifoQueue())
            .formParam("Attribute.1.Name", name)
            .formParam("Attribute.1.Value", value)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidAttributeValue"))
            .body("ErrorResponse.Error.Message", equalTo(message));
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
