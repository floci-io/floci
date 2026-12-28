package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.mapper.ObjectMapperType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CreateTopic refuses a name that does not match FifoTopic, and SetTopicAttributes a change of the topic's type,
 * on both protocols; the SDK client speaks Query.
 */
@QuarkusTest
class SnsTopicTypeIntegrationTest {

    private final String unique = "topic-type-" + UUID.randomUUID();
    private final List<String> topicArns = new ArrayList<>();
    private SnsClient sns;

    @BeforeEach
    void openClient() {
        sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteTopics() {
        try {
            topicArns.forEach(arn -> sns.deleteTopic(r -> r.topicArn(arn)));
        } finally {
            sns.close();
        }
    }

    @Test
    void aFifoTopicCannotBecomeStandard() {
        String topicArn = createFifoTopic();

        assertRefused(SnsTopicTypeRefusals.TYPE_CHANGE, () -> setFifoTopic(topicArn, "false"));

        assertEquals("true", attributes(topicArn).get("FifoTopic"));
        assertRefused(SnsTopicTypeRefusals.GROUP_REQUIRED,
                () -> sns.publish(r -> r.topicArn(topicArn).message("no group")));
    }

    @Test
    void aStandardTopicCannotBecomeFifo() {
        String topicArn = createTopic(unique, Map.of());

        assertRefused(SnsTopicTypeRefusals.UNKNOWN_ATTRIBUTE, () -> setFifoTopic(topicArn, "true"));

        assertFalse(attributes(topicArn).containsKey("FifoTopic"));
        sns.publish(r -> r.topicArn(topicArn).message("no group"));
    }

    @ParameterizedTest
    @MethodSource("refusedCreates")
    void aRefusedCreateMakesNoTopic(String suffix, Map<String, String> attributes, String message) {
        String name = unique + suffix;

        assertRefused(message, () -> createTopic(name, attributes));
        assertJsonRefused("CreateTopic", Map.of("Name", name, "Attributes", attributes), message);

        assertTrue(sns.listTopicsPaginator().topics().stream().noneMatch(t -> t.topicArn().endsWith(":" + name)));
    }

    static Stream<Arguments> refusedCreates() {
        return Stream.of(
                Arguments.of("", Map.of("FifoTopic", "true"), SnsTopicTypeRefusals.TOPIC_NAME),
                Arguments.of(".fifo", Map.of(), SnsTopicTypeRefusals.TOPIC_NAME),
                Arguments.of(".fifo", Map.of("FifoTopic", "false"), SnsTopicTypeRefusals.TOPIC_NAME),
                Arguments.of(".fifo", Map.of("FifoTopic", "yes"),
                        SnsTopicTypeRefusals.NOT_A_BOOLEAN.formatted("yes")));
    }

    @Test
    void theJsonProtocolRefusesToMakeAFifoTopicStandard() {
        assertJsonRefused("SetTopicAttributes",
                Map.of("TopicArn", createFifoTopic(), "AttributeName", "FifoTopic", "AttributeValue", "false"),
                SnsTopicTypeRefusals.TYPE_CHANGE);
    }

    private static void assertJsonRefused(String action, Map<String, Object> request, String message) {
        given()
            .contentType("application/x-amz-json-1.0")
            .header("X-Amz-Target", "SNS_20100331." + action)
            .body(request, ObjectMapperType.JACKSON_3)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameter"))
            .body("message", equalTo(message));
    }

    private static void assertRefused(String message, Executable call) {
        assertEquals(message, assertAwsError("InvalidParameter", 400, call).awsErrorDetails().errorMessage());
    }

    private String createFifoTopic() {
        return createTopic(unique + ".fifo", Map.of("FifoTopic", "true"));
    }

    private String createTopic(String name, Map<String, String> attributes) {
        String arn = sns.createTopic(r -> r.name(name).attributes(attributes)).topicArn();
        topicArns.add(arn);
        return arn;
    }

    private void setFifoTopic(String topicArn, String value) {
        sns.setTopicAttributes(r -> r.topicArn(topicArn).attributeName("FifoTopic").attributeValue(value));
    }

    private Map<String, String> attributes(String topicArn) {
        return sns.getTopicAttributes(r -> r.topicArn(topicArn)).attributes();
    }
}
