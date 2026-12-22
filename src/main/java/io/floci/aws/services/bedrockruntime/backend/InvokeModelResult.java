package io.floci.aws.services.bedrockruntime.backend;

import tools.jackson.databind.node.ObjectNode;

/**
 * An InvokeModel answer: the model-native response body and the invocation metrics Bedrock reports
 * in the {@code X-Amzn-Bedrock-*} response headers.
 *
 * @param body    the response body, returned as is
 * @param metrics the token counts and latency
 */
public record InvokeModelResult(byte[] body, Metrics metrics) {

    /**
     * The invocation metrics of one call.
     *
     * @param inputTokenCount           the input tokens the model reported
     * @param outputTokenCount          the output tokens the model reported
     * @param cacheReadInputTokenCount  the input tokens read from the prompt cache
     * @param cacheWriteInputTokenCount the input tokens written to the prompt cache
     * @param invocationLatencyMs       the latency in milliseconds
     */
    public record Metrics(long inputTokenCount, long outputTokenCount, long cacheReadInputTokenCount,
            long cacheWriteInputTokenCount, long invocationLatencyMs) {

        /**
         * Reads the metrics of a Converse response or a ConverseStream {@code metadata} event: token
         * counts from {@code usage} (0 when absent), latency from {@code metrics.latencyMs}.
         */
        static Metrics of(ObjectNode converse) {
            return new Metrics(InvokeModelBodies.usageCounter(converse, "inputTokens"),
                    InvokeModelBodies.usageCounter(converse, "outputTokens"),
                    InvokeModelBodies.usageCounter(converse, "cacheReadInputTokens"),
                    InvokeModelBodies.usageCounter(converse, "cacheWriteInputTokens"),
                    converse.path("metrics").path("latencyMs").asLong(0L));
        }
    }
}
