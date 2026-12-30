package io.floci.aws.services.sqs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.QueueNameExistsException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** What CreateQueue, SetQueueAttributes, TagQueue and UntagQueue refuse, in the words recorded from AWS. */
@QuarkusTest
class SqsQueueRefusalsIntegrationTest {

    private static final String EXISTS = "A queue already exists with the same name and a different value for ";
    private static final String KEY_LENGTH = "Tag keys must be between 1 and 128 characters in length.";

    private final String name = "refusals-" + UUID.randomUUID();
    private SqsClient sqs;
    private String url;

    @BeforeEach
    void connect() {
        sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void removeQueue() {
        try (SqsClient client = sqs) {
            if (url != null) {
                client.deleteQueue(r -> r.queueUrl(url));
            }
        }
    }

    static Stream<Arguments> refusedTags() {
        return Stream.of(
                Arguments.of("aws:team", "x", "Caller is an end user and not allowed to mutate system tags"),
                Arguments.of("Aws:team", "x",
                        "Invalid System Tag: Aws:team must be prefixed with \"aws:\" in lowercase."),
                Arguments.of("", "x", KEY_LENGTH),
                Arguments.of("k".repeat(129), "x", KEY_LENGTH),
                Arguments.of("long", "v".repeat(257), "Tag values must be between 0 and 256 characters in length."));
    }

    @ParameterizedTest
    @MethodSource("refusedTags")
    void aRefusedTagChangesNothing(String key, String value, String message) {
        Map<String, String> before = Map.of("team", "a", "k".repeat(128), "v".repeat(256));
        url = sqs.createQueue(r -> r.queueName(name).tags(before)).queueUrl();

        assertAwsError("InvalidParameterValue", 400, message,
                () -> sqs.tagQueue(r -> r.queueUrl(url).tags(Map.of("team", "b", key, value))));
        assertAwsError("InvalidParameterValue", 400, message,
                () -> sqs.createQueue(r -> r.queueName(name + "-2").tags(Map.of(key, value))));

        assertEquals(before, tags());
        assertEquals(List.of(url), sqs.listQueues(r -> r.queueNamePrefix(name)).queueUrls());
    }

    @Test
    void tagQueueNeedsTags() {
        url = sqs.createQueue(r -> r.queueName(name)).queueUrl();

        assertAwsError("MissingParameter", 400, "The request must contain the parameter Tags.",
                () -> sqs.tagQueue(r -> r.queueUrl(url).tags(Map.of())));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "TagQueue")
            .formParam("QueueUrl", url)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("MissingParameter"));
    }

    @Test
    void aRefusedTagKeyWithAControlCharacterLeavesTheXmlReadable() {
        url = sqs.createQueue(r -> r.queueName(name)).queueUrl();

        query("TagQueue", "QueueUrl", url, "Tag.1.Key", "Aws:te\u0001am", "Tag.1.Value", "x")
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
            .body("ErrorResponse.Error.Message",
                    equalTo("Invalid System Tag: Aws:te\uFFFDam must be prefixed with \"aws:\" in lowercase."));

        assertEquals(Map.of(), tags());
    }

    @Test
    void aDifferingAttributeNameWithAControlCharacterLeavesTheXmlReadable() {
        url = query("CreateQueue", "QueueName", name, "Attribute.1.Name", "te\u0001am", "Attribute.1.Value", "a")
            .statusCode(200)
            .extract().path("CreateQueueResponse.CreateQueueResult.QueueUrl");

        query("CreateQueue", "QueueName", name, "Attribute.1.Name", "te\u0001am", "Attribute.1.Value", "b")
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("QueueAlreadyExists"))
            .body("ErrorResponse.Error.Message", equalTo(EXISTS + "attribute te\uFFFDam"));
    }

    @Test
    void anUntagWithAKeyNoTagCanHaveRemovesNothing() {
        Map<String, String> tags = Map.of("team", "a");
        url = sqs.createQueue(r -> r.queueName(name).tags(tags)).queueUrl();

        for (String key : List.of("", "k".repeat(129))) {
            assertAwsError("InvalidParameterValue", 400, KEY_LENGTH,
                    () -> sqs.untagQueue(r -> r.queueUrl(url).tagKeys("team", key)));
        }
        sqs.untagQueue(r -> r.queueUrl(url).tagKeys("never-set"));

        assertEquals(tags, tags());
    }

    @Test
    void anExistingNameIsTakenAgainOnlyWithTheSameTagsAndAttributes() {
        Map<QueueAttributeName, String> attributes = Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "45");
        Map<String, String> tags = Map.of("team", "a");
        url = sqs.createQueue(r -> r.queueName(name).attributes(attributes).tags(tags)).queueUrl();

        assertEquals(url, sqs.createQueue(r -> r.queueName(name).attributes(attributes).tags(tags)).queueUrl());
        assertEquals(url, sqs.createQueue(r -> r.queueName(name)).queueUrl());
        for (Map<String, String> other : List.of(Map.of("team", "b"), Map.of("team", "a", "extra", "x"))) {
            assertInstanceOf(QueueNameExistsException.class, assertAwsError("QueueAlreadyExists", 400,
                    EXISTS + "tags ", () -> sqs.createQueue(r -> r.queueName(name).tags(other))));
        }
        assertAwsError("QueueAlreadyExists", 400, EXISTS + "attribute VisibilityTimeout", () -> sqs.createQueue(
                r -> r.queueName(name).attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "46"))));

        assertEquals(tags, tags());
        assertEquals(attributes, attributes(QueueAttributeName.VISIBILITY_TIMEOUT));
    }

    @Test
    void aStandardQueueHasNoContentBasedDeduplication() {
        String unknown = "Unknown Attribute ContentBasedDeduplication.";
        Map<QueueAttributeName, String> attributes = Map.of(QueueAttributeName.CONTENT_BASED_DEDUPLICATION, "true");
        assertAwsError("InvalidAttributeName", 400, unknown,
                () -> sqs.createQueue(r -> r.queueName(name).attributes(attributes)));
        url = sqs.createQueue(r -> r.queueName(name)).queueUrl();

        assertAwsError("InvalidAttributeName", 400, unknown,
                () -> sqs.setQueueAttributes(r -> r.queueUrl(url).attributes(attributes)));

        assertEquals(Map.of(), attributes(QueueAttributeName.CONTENT_BASED_DEDUPLICATION));
    }

    @Test
    void aFifoQueueReportsItsThroughputDefaults() {
        Map<QueueAttributeName, String> defaults = Map.of(QueueAttributeName.DEDUPLICATION_SCOPE, "queue",
                QueueAttributeName.FIFO_THROUGHPUT_LIMIT, "perQueue");
        Map<QueueAttributeName, String> high = Map.of(QueueAttributeName.DEDUPLICATION_SCOPE, "messageGroup",
                QueueAttributeName.FIFO_THROUGHPUT_LIMIT, "perMessageGroupId");
        String fifo = name + ".fifo";
        url = sqs.createQueue(r -> r.queueName(fifo).attributes(Map.of(QueueAttributeName.FIFO_QUEUE, "true")))
                .queueUrl();

        assertEquals(defaults, attributes(QueueAttributeName.DEDUPLICATION_SCOPE,
                QueueAttributeName.FIFO_THROUGHPUT_LIMIT));
        sqs.setQueueAttributes(r -> r.queueUrl(url).attributes(high));
        assertEquals(high, attributes(QueueAttributeName.DEDUPLICATION_SCOPE,
                QueueAttributeName.FIFO_THROUGHPUT_LIMIT));
    }

    private static ValidatableResponse query(String action, String... params) {
        return QueryRequests.request("000000000000", "sqs", action, params).when().post("/").then();
    }

    private Map<String, String> tags() {
        return sqs.listQueueTags(r -> r.queueUrl(url)).tags();
    }

    private Map<QueueAttributeName, String> attributes(QueueAttributeName... names) {
        return sqs.getQueueAttributes(r -> r.queueUrl(url).attributeNames(names)).attributes();
    }
}
