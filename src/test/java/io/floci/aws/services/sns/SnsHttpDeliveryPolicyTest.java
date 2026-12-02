package io.floci.aws.services.sns;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnsHttpDeliveryPolicyTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void defaultIsThreeRetriesTwentySecondsApart() {
        SnsHttpDeliveryPolicy policy = SnsHttpDeliveryPolicy.effective(null, null, MAPPER);

        assertEquals(SnsHttpDeliveryPolicy.DEFAULT, policy);
        assertEquals(List.of(Duration.ofSeconds(20), Duration.ofSeconds(20), Duration.ofSeconds(20)), delays(policy));
    }

    @Test
    void phasesRunNoDelayThenPreBackoffThenBackoffThenPostBackoff() {
        SnsHttpDeliveryPolicy policy = subscriptionPolicy("{\"numRetries\":10,\"numNoDelayRetries\":2,"
                + "\"numMinDelayRetries\":2,\"numMaxDelayRetries\":2,\"minDelayTarget\":1,\"maxDelayTarget\":10,"
                + "\"backoffFunction\":\"linear\"}");

        assertEquals(List.of(Duration.ZERO, Duration.ZERO,
                Duration.ofSeconds(1), Duration.ofSeconds(1),
                Duration.ofSeconds(1), Duration.ofSeconds(4), Duration.ofSeconds(7), Duration.ofSeconds(10),
                Duration.ofSeconds(10), Duration.ofSeconds(10)), delays(policy));
    }

    @Test
    void phaseCountsBeyondNumRetriesAreCutShort() {
        SnsHttpDeliveryPolicy policy = subscriptionPolicy(
                "{\"numRetries\":3,\"numNoDelayRetries\":2,\"numMinDelayRetries\":5,\"minDelayTarget\":3}");

        assertEquals(List.of(Duration.ZERO, Duration.ZERO, Duration.ofSeconds(3)), delays(policy));
    }

    @Test
    void everyBackoffFunctionClimbsFromTheMinimumToTheMaximum() {
        Duration previousMidpoint = Duration.ZERO;
        for (String function : List.of("linear", "arithmetic", "geometric", "exponential")) {
            List<Duration> delays = delays(subscriptionPolicy("{\"numRetries\":5,\"minDelayTarget\":2,"
                    + "\"maxDelayTarget\":50,\"backoffFunction\":\"" + function + "\"}"));
            assertEquals(Duration.ofSeconds(2), delays.get(0), function);
            assertEquals(Duration.ofSeconds(50), delays.get(4), function);
            for (int i = 1; i < delays.size(); i++) {
                assertTrue(delays.get(i).compareTo(delays.get(i - 1)) >= 0, function + " " + delays);
            }
            assertTrue(delays.get(2).compareTo(previousMidpoint) > 0,
                    function + " should reach the maximum sooner than the function before it: " + delays);
            previousMidpoint = delays.get(2);
        }
    }

    @Test
    void subscriptionPolicyOverridesTheTopicUnlessTheTopicDisablesOverrides() {
        String subscription = "{\"healthyRetryPolicy\":{\"numRetries\":7}}";

        assertEquals(1, SnsHttpDeliveryPolicy.effective(topicPolicy(false), null, MAPPER).numRetries());
        assertEquals(7, SnsHttpDeliveryPolicy.effective(topicPolicy(false), subscription, MAPPER).numRetries());
        assertEquals(1, SnsHttpDeliveryPolicy.effective(topicPolicy(true), subscription, MAPPER).numRetries());
    }

    @Test
    void unsetFieldsTakeTheDefaultAndInvalidPoliciesAreIgnored() {
        SnsHttpDeliveryPolicy partial = subscriptionPolicy("{\"numRetries\":5}");
        assertEquals(new SnsHttpDeliveryPolicy(5, 0, 0, 0, 20, 20, "linear"), partial);

        assertEquals(SnsHttpDeliveryPolicy.DEFAULT, SnsHttpDeliveryPolicy.effective("not json", "{", MAPPER));
        assertEquals(SnsHttpDeliveryPolicy.DEFAULT, SnsHttpDeliveryPolicy.effective("", "", MAPPER));
    }

    @Test
    void retryOutsideThePolicyIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> SnsHttpDeliveryPolicy.DEFAULT.delayBeforeRetry(4));
        assertThrows(IllegalArgumentException.class, () -> SnsHttpDeliveryPolicy.DEFAULT.delayBeforeRetry(0));
    }

    private static String topicPolicy(boolean disableSubscriptionOverrides) {
        return "{\"http\":{\"defaultHealthyRetryPolicy\":{\"numRetries\":1},\"disableSubscriptionOverrides\":"
                + disableSubscriptionOverrides + "}}";
    }

    private static SnsHttpDeliveryPolicy subscriptionPolicy(String retryPolicy) {
        return SnsHttpDeliveryPolicy.effective(null, "{\"healthyRetryPolicy\":" + retryPolicy + "}", MAPPER);
    }

    private static List<Duration> delays(SnsHttpDeliveryPolicy policy) {
        List<Duration> delays = new ArrayList<>();
        for (int retry = 1; retry <= policy.numRetries(); retry++) {
            delays.add(policy.delayBeforeRetry(retry));
        }
        return delays;
    }
}
