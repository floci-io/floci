package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.sagemaker.SageMakerTransformBatches.AssembleMode;
import io.floci.aws.services.sagemaker.SageMakerTransformBatches.SplitMode;
import io.floci.aws.services.sagemaker.SageMakerTransformBatches.Strategy;
import tools.jackson.databind.JsonNode;

import java.time.Duration;

/** How a transform job sends its input. {@code maxPayloadBytes} is 0 for no limit. */
record SageMakerTransformSettings(int maxConcurrentTransforms, Strategy strategy, long maxPayloadBytes,
                                  SplitMode splitMode, AssembleMode assembleMode, boolean gzip,
                                  String contentType, String accept, int maxRetries, Duration timeout) {

    private static final int DEFAULT_MAX_CONCURRENT_TRANSFORMS = 1;
    private static final int DEFAULT_MAX_PAYLOAD_IN_MB = 6;
    private static final int DEFAULT_MAX_RETRIES = 3;
    private static final int DEFAULT_TIMEOUT_SECONDS = 600;

    /**
     * The values of the request, then those the container answered to {@code /execution-parameters}, then the
     * defaults: https://docs.aws.amazon.com/sagemaker/latest/dg/your-algorithms-batch-code.html.
     *
     * @param container the container's answer, or a missing node when it gave none
     */
    static SageMakerTransformSettings of(JsonNode definition, JsonNode container) {
        int concurrent = JsonNodes.asInt(definition.path("MaxConcurrentTransforms"), 0);
        if (concurrent == 0) {
            concurrent = Math.max(JsonNodes.asInt(container.path("MaxConcurrentTransforms"), 0), 0);
        }
        Strategy strategy = strategy(definition);
        if (strategy == null) {
            strategy = strategy(container);
        }
        int payloadInMb = JsonNodes.asInt(definition.path("MaxPayloadInMB"), -1);
        if (payloadInMb < 0) {
            payloadInMb = JsonNodes.asInt(container.path("MaxPayloadInMB"), -1);
        }
        JsonNode input = definition.path("TransformInput");
        JsonNode output = definition.path("TransformOutput");
        JsonNode client = definition.path("ModelClientConfig");
        return new SageMakerTransformSettings(
                concurrent == 0 ? DEFAULT_MAX_CONCURRENT_TRANSFORMS : concurrent,
                strategy == null ? Strategy.MULTI_RECORD : strategy,
                (payloadInMb < 0 ? DEFAULT_MAX_PAYLOAD_IN_MB : payloadInMb) * SageMakerTransformBatches.BYTES_PER_MB,
                "Line".equals(SageMakerService.text(input, "SplitType")) ? SplitMode.LINE : SplitMode.NONE,
                "Line".equals(SageMakerService.text(output, "AssembleWith")) ? AssembleMode.LINE : AssembleMode.NONE,
                "Gzip".equals(SageMakerService.text(input, "CompressionType")),
                SageMakerService.text(input, "ContentType"),
                SageMakerService.text(output, "Accept"),
                JsonNodes.asInt(client.path("InvocationsMaxRetries"), DEFAULT_MAX_RETRIES),
                Duration.ofSeconds(JsonNodes.asInt(client.path("InvocationsTimeoutInSeconds"),
                        DEFAULT_TIMEOUT_SECONDS)));
    }

    /**
     * Whether an object is sent as it is read, in HTTP chunked encoding, which is what a payload limit of 0 is for:
     * https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_CreateTransformJob.html. A record is still sent
     * by itself when the job asks for that.
     */
    boolean streamsObjects() {
        return maxPayloadBytes == 0 && !(splitMode == SplitMode.LINE && strategy == Strategy.SINGLE_RECORD);
    }

    /** The {@code BatchStrategy} of {@code node}, in the API's spelling or the container's; null for neither. */
    static Strategy strategy(JsonNode node) {
        return switch (SageMakerService.text(node, "BatchStrategy")) {
            case "SingleRecord", "SINGLE_RECORD" -> Strategy.SINGLE_RECORD;
            case "MultiRecord", "MULTI_RECORD" -> Strategy.MULTI_RECORD;
            case null, default -> null;
        };
    }
}
