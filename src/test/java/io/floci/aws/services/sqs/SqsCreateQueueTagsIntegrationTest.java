package io.floci.aws.services.sqs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.sqs.SqsFifoSendRefusals.INVALID_PARAMETER_TYPE;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class SqsCreateQueueTagsIntegrationTest {

    private static final String SYSTEM_TAG = "Caller is an end user and not allowed to mutate system tags";

    @Test
    void reservedKeyMakesNoQueue() {
        assertRefused(UUID.randomUUID().toString(), Map.of("team", "dev", "aws:owner", "ops"), SYSTEM_TAG);
    }

    @Test
    void oneTagOverTheLimitMakesNoQueue() {
        String name = UUID.randomUUID().toString();
        assertRefused(name, tags(51), "Too many tags added for queue " + name + ".");
    }

    @Test
    void fiftyTagsSurviveAnIdempotentCreate() {
        String name = UUID.randomUUID().toString();
        Map<String, String> tags = tags(50);
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            String url = sqs.createQueue(r -> r.queueName(name).tags(tags)).queueUrl();
            try {
                assertEquals(url, sqs.createQueue(r -> r.queueName(name).tags(tags)).queueUrl());
                assertEquals(tags, sqs.listQueueTags(r -> r.queueUrl(url)).tags());
            } finally {
                sqs.deleteQueue(r -> r.queueUrl(url));
            }
        }
    }

    @Test
    void queryRefusesAReservedTagKey() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", UUID.randomUUID().toString())
            .formParam("Tag.1.Key", "aws:owner")
            .formParam("Tag.1.Value", "ops")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
            .body("ErrorResponse.Error.Message", equalTo(SYSTEM_TAG));
    }

    private static void assertRefused(String name, Map<String, String> tags, String message) {
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            AwsServiceException error = assertAwsError("InvalidParameterValue", 400, message,
                    () -> sqs.createQueue(r -> r.queueName(name).tags(tags)));
            assertEquals("InvalidParameterValue;Sender",
                    error.awsErrorDetails().sdkHttpResponse().firstMatchingHeader("x-amzn-query-error").orElseThrow());
            assertEquals(INVALID_PARAMETER_TYPE, JacksonConfig.jsonMapper()
                    .readTree(error.awsErrorDetails().rawResponse().asByteArray()).path("__type").asString());
            assertThrows(QueueDoesNotExistException.class, () -> sqs.getQueueUrl(r -> r.queueName(name)));
        }
    }

    private static Map<String, String> tags(int count) {
        Map<String, String> tags = new HashMap<>();
        for (int i = 0; i < count; i++) {
            tags.put("key" + i, "value" + i);
        }
        return tags;
    }
}
