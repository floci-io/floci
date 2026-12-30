package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SnsFilterPolicyValidationTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ENDPOINT = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":filter-queue";
    private static final String DOTTED_OR = "{\"a.$or\":[{\"b\":[\"x\"]},{\"c\":[\"y\"]}]}";
    private SnsService service;
    private String topicArn;

    @BeforeEach
    void setUp() {
        service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), null, null);
        topicArn = service.createTopic("filter-policy-validation", null, null, REGION).getTopicArn();
    }

    @Test
    void subscribeRejectsDottedOrWithoutCreatingSubscription() {
        AwsException error = assertThrows(AwsException.class, () -> subscribe(DOTTED_OR));
        assertEquals("InvalidParameter", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("Invalid parameter: Attributes Reason: FilterPolicy: Unrecognized match type b", error.getMessage());
        assertTrue(service.listSubscriptionsByTopic(topicArn, REGION).isEmpty());
    }

    @Test
    void invalidPolicyUpdateLeavesPreviousPolicyInPlace() {
        String original = "{\"event\":[\"order\"]}";
        Subscription subscription = subscribe(original);
        String arn = subscription.getSubscriptionArn();
        AwsException error = assertThrows(AwsException.class,
                () -> service.setSubscriptionAttribute(arn, "FilterPolicy", DOTTED_OR, REGION));
        assertEquals("InvalidParameter", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(error.getMessage().contains("Unrecognized match type b"));
        assertEquals(original, service.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"a\":[{\"unknown\":\"x\"}]}",
            "{\"nested\":{\"a\":[{\"unknown\":\"x\"}]}}",
            "{\"$or\":[{\"a\":[{\"unknown\":\"x\"}]},{\"b\":[\"y\"]}]}"
    })
    void subscribeRejectsUnknownRuleAtEachPolicyLevel(String policy) {
        AwsException error = assertThrows(AwsException.class, () -> subscribe(policy));
        assertTrue(error.getMessage().contains("Unrecognized match type unknown"));
        assertTrue(service.listSubscriptionsByTopic(topicArn, REGION).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"a\":{\"$or\":[{\"b\":[\"x\"]},{\"c\":[\"y\"]}]}}",
            "{\"$or\":[\"literal\"]}",
            "{\"prefix\":[\"literal\"],\"nested\":{\"anything-but\":[\"literal\"]}}",
            "{\"a\":[{\"prefix\":\"x\"},{\"suffix\":\"y\"},{\"exists\":true},{\"numeric\":[\">\",1]},"
                    + "{\"cidr\":\"10.0.0.0/8\"},{\"equals-ignore-case\":\"yes\"},{\"wildcard\":\"*x\"},"
                    + "{\"anything-but\":{\"prefix\":\"x\"}}]}",
            "{}",
            ""
    })
    void validPoliciesAreStillStored(String policy) {
        Subscription subscription = subscribe(policy);
        assertEquals(policy, service.getSubscriptionAttributes(subscription.getSubscriptionArn(), REGION).get("FilterPolicy"));
    }

    private Subscription subscribe(String policy) {
        return service.subscribe(topicArn, "sqs", ENDPOINT, REGION,
                Map.of("FilterPolicyScope", "MessageBody", "FilterPolicy", policy));
    }
}
