package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.SnsException;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class SnsFilterPolicyValidationIntegrationTest {
    private static final String DOTTED_OR = "{\"a.$or\":[{\"b\":[\"x\"]},{\"c\":[\"y\"]}]}";
    private static final String VALID_OR = "{\"a\":{\"$or\":[{\"b\":[\"x\"]},{\"c\":[\"y\"]}]}}";
    private static final String ENDPOINT = "arn:aws:sqs:us-east-1:000000000000:filter-policy";

    @BeforeAll
    static void configureAwsContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void unknownMatchTypeIsRefusedOnBothProtocolsWithoutStoringIt() {
        try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1)) {
            String topic = sns.createTopic(r -> r.name("filter-validation-" + UUID.randomUUID())).topicArn();
            try {
                Map<String, String> attributes = Map.of("FilterPolicyScope", "MessageBody", "FilterPolicy", DOTTED_OR);
                SnsException refused = assertThrows(SnsException.class, () -> sns.subscribe(r -> r
                        .topicArn(topic).protocol("sqs").endpoint(ENDPOINT).attributes(attributes)));
                assertEquals(400, refused.statusCode());
                assertEquals("InvalidParameter", refused.awsErrorDetails().errorCode());
                assertEquals("Invalid parameter: Attributes Reason: FilterPolicy: Unrecognized match type b",
                        refused.awsErrorDetails().errorMessage());

                given().contentType("application/x-amz-json-1.0")
                        .header("X-Amz-Target", "SNS_20100331.Subscribe")
                        .body(Map.of("TopicArn", topic, "Protocol", "sqs", "Endpoint", ENDPOINT, "Attributes", attributes))
                        .when().post("/").then().statusCode(400)
                        .body(containsString("Unrecognized match type b"));
                assertTrue(sns.listSubscriptionsByTopic(r -> r.topicArn(topic)).subscriptions().isEmpty());

                String subscription = sns.subscribe(r -> r.topicArn(topic).protocol("sqs").endpoint(ENDPOINT)
                        .attributes(Map.of("FilterPolicyScope", "MessageBody", "FilterPolicy", VALID_OR))).subscriptionArn();
                SnsException update = assertThrows(SnsException.class, () -> sns.setSubscriptionAttributes(r -> r
                        .subscriptionArn(subscription).attributeName("FilterPolicy").attributeValue(DOTTED_OR)));
                assertEquals(400, update.statusCode());
                assertEquals("InvalidParameter", update.awsErrorDetails().errorCode());
                given().contentType("application/x-amz-json-1.0")
                        .header("X-Amz-Target", "SNS_20100331.SetSubscriptionAttributes")
                        .body(Map.of("SubscriptionArn", subscription, "AttributeName", "FilterPolicy",
                                "AttributeValue", DOTTED_OR))
                        .when().post("/").then().statusCode(400)
                        .body(containsString("Unrecognized match type b"));
                assertEquals(VALID_OR, sns.getSubscriptionAttributes(r -> r.subscriptionArn(subscription))
                        .attributes().get("FilterPolicy"));
            } finally {
                sns.deleteTopic(r -> r.topicArn(topic));
            }
        }
    }
}
