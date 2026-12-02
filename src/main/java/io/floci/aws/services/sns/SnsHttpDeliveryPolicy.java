package io.floci.aws.services.sns;

import io.floci.aws.core.common.JsonNodes;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Locale;

/**
 * The retry policy SNS follows for an HTTP or HTTPS subscription: an immediate (no-delay) phase, a
 * pre-backoff phase at the minimum delay, a backoff phase that climbs from the minimum to the maximum
 * delay, and a post-backoff phase at the maximum delay. {@code numRetries} counts every phase's retries;
 * the backoff phase takes what the other three leave.
 *
 * <p>The subscription's {@code healthyRetryPolicy} wins over the topic's {@code http.defaultHealthyRetryPolicy}
 * unless the topic sets {@code disableSubscriptionOverrides}; a field neither sets takes the AWS default
 * (3 retries, 20 seconds apart, linear). AWS adds jitter to each delay; Floci keeps them exact.
 */
record SnsHttpDeliveryPolicy(int numRetries, int numNoDelayRetries, int numMinDelayRetries,
                             int numMaxDelayRetries, int minDelayTarget, int maxDelayTarget,
                             String backoffFunction) {

    private static final Logger LOG = Logger.getLogger(SnsHttpDeliveryPolicy.class);

    static final SnsHttpDeliveryPolicy DEFAULT = new SnsHttpDeliveryPolicy(3, 0, 0, 0, 20, 20, "linear");

    private static final int MAX_RETRIES = 100;
    private static final int MAX_DELAY_SECONDS = 3600;

    /**
     * The policy a subscription's deliveries follow, from the topic's {@code DeliveryPolicy} attribute and
     * the subscription's own. A value that is blank or not JSON is ignored, as if it were not set.
     */
    static SnsHttpDeliveryPolicy effective(String topicDeliveryPolicy, String subscriptionDeliveryPolicy,
                                           ObjectMapper objectMapper) {
        JsonNode topic = parse(topicDeliveryPolicy, objectMapper).path("http");
        JsonNode topicRetry = topic.path("defaultHealthyRetryPolicy");
        boolean overridesDisabled = JsonNodes.asBoolean(topic.path("disableSubscriptionOverrides"), false);
        JsonNode subscriptionRetry = parse(subscriptionDeliveryPolicy, objectMapper).path("healthyRetryPolicy");
        JsonNode retry = !overridesDisabled && subscriptionRetry.isObject() ? subscriptionRetry : topicRetry;
        if (!retry.isObject()) {
            return DEFAULT;
        }
        int numRetries = clamp(JsonNodes.asInt(retry.path("numRetries"), DEFAULT.numRetries), 0, MAX_RETRIES);
        int minDelay = clamp(JsonNodes.asInt(retry.path("minDelayTarget"), DEFAULT.minDelayTarget), 0, MAX_DELAY_SECONDS);
        int maxDelay = clamp(JsonNodes.asInt(retry.path("maxDelayTarget"), DEFAULT.maxDelayTarget), minDelay, MAX_DELAY_SECONDS);
        return new SnsHttpDeliveryPolicy(numRetries,
                Math.max(0, JsonNodes.asInt(retry.path("numNoDelayRetries"), 0)),
                Math.max(0, JsonNodes.asInt(retry.path("numMinDelayRetries"), 0)),
                Math.max(0, JsonNodes.asInt(retry.path("numMaxDelayRetries"), 0)),
                minDelay, maxDelay,
                JsonNodes.asText(retry.path("backoffFunction"), DEFAULT.backoffFunction).toLowerCase(Locale.ROOT));
    }

    /** How long to wait before retry number {@code retry}, counted from 1 up to {@link #numRetries}. */
    Duration delayBeforeRetry(int retry) {
        if (retry < 1 || retry > numRetries) {
            throw new IllegalArgumentException("retry " + retry + " is outside 1.." + numRetries);
        }
        int noDelayEnd = Math.min(numNoDelayRetries, numRetries);
        if (retry <= noDelayEnd) {
            return Duration.ZERO;
        }
        int preBackoffEnd = Math.min(noDelayEnd + numMinDelayRetries, numRetries);
        if (retry <= preBackoffEnd) {
            return Duration.ofSeconds(minDelayTarget);
        }
        int backoffEnd = Math.max(preBackoffEnd, numRetries - numMaxDelayRetries);
        if (retry > backoffEnd) {
            return Duration.ofSeconds(maxDelayTarget);
        }
        int backoffRetries = backoffEnd - preBackoffEnd;
        if (backoffRetries == 1) {
            return Duration.ofSeconds(minDelayTarget);
        }
        double progress = (double) (retry - preBackoffEnd - 1) / (backoffRetries - 1);
        double delay = minDelayTarget + (maxDelayTarget - minDelayTarget) * backoffShape(progress);
        return Duration.ofMillis(Math.round(delay * 1000));
    }

    /**
     * Where a backoff retry sits between the minimum delay (0) and the maximum (1), for progress through the
     * backoff phase from 0 to 1. AWS publishes the curves but not their formulas: linear climbs evenly,
     * exponential reaches the maximum soonest, arithmetic and geometric fall in between.
     */
    private double backoffShape(double progress) {
        double remaining = 1 - progress;
        return switch (backoffFunction) {
            case "arithmetic" -> 1 - remaining * remaining;
            case "geometric" -> 1 - remaining * remaining * remaining;
            case "exponential" -> 1 - Math.pow(remaining, 6);
            default -> progress;
        };
    }

    private static JsonNode parse(String value, ObjectMapper objectMapper) {
        if (value == null || value.isBlank()) {
            return objectMapper.missingNode();
        }
        try {
            return objectMapper.readTree(value);
        } catch (Exception e) {
            LOG.debugv("Ignoring an SNS DeliveryPolicy that is not JSON: {0}", e.getMessage());
            return objectMapper.missingNode();
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
