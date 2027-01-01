package io.floci.aws.services.sqs;

import io.floci.aws.testing.SqsSdkQueues;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** GetQueueAttributes returns the attributes a request names, and none when it names none. */
@QuarkusTest
class SqsGetQueueAttributesNamesIntegrationTest {

    private static final String QUERY_ATTRIBUTES =
            "GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.size()";

    private SqsSdkQueues queues;
    private SqsClient sqs;
    private String queueUrl;

    @BeforeEach
    void createQueue() {
        queues = new SqsSdkQueues();
        sqs = queues.client();
        queueUrl = queues.create("names-" + UUID.randomUUID(), Map.of());
    }

    @AfterEach
    void deleteQueue() {
        queues.close();
    }

    @Test
    void theSdkReadsTheNamedAttributesAndNoneWithoutNames() {
        assertFalse(sqs.getQueueAttributes(r -> r.queueUrl(queueUrl)).hasAttributes());
        // A queue without a policy has no value for the one attribute this names.
        assertFalse(sqs.getQueueAttributes(r -> r.queueUrl(queueUrl).attributeNames(QueueAttributeName.POLICY))
                .hasAttributes());
        assertEquals(Map.of(QueueAttributeName.DELAY_SECONDS, "0"), sqs.getQueueAttributes(r -> r.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.DELAY_SECONDS)).attributes());
    }

    /** The response is an empty object then, as on AWS, and not one with an empty {@code Attributes} member. */
    @ParameterizedTest
    @ValueSource(strings = {"", ",\"AttributeNames\":[]", ",\"AttributeNames\":[\"Policy\"]"})
    void aJsonResponseWithoutAttributesIsAnEmptyObject(String names) {
        given()
            .contentType("application/x-amz-json-1.0")
            .header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
            .body("{\"QueueUrl\":\"" + queueUrl + "\"" + names + "}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("size()", equalTo(0));
    }

    @Test
    void withoutNamesTheQueryProtocolReturnsNoAttribute() {
        given()
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", queueUrl)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(QUERY_ATTRIBUTES, equalTo(0));
    }
}
