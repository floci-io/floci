package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Invokes the model for one record of a batch inference job, as the same request made to Bedrock Runtime is: checked
 * alike, and answered by the backend that answers it.
 */
@ApplicationScoped
public class BatchModelInvoker {

    private static final InvokeModelGuard.Headers NO_GUARDRAIL = new InvokeModelGuard.Headers(null, null, null);

    private final BedrockRuntimeService runtime;
    private final ObjectMapper objectMapper;

    @Inject
    public BatchModelInvoker(BedrockRuntimeService runtime, ObjectMapper objectMapper) {
        this.runtime = runtime;
        this.objectMapper = objectMapper;
    }

    /** A model's answer to one record: its response body and the tokens it reported. */
    public record Answer(JsonNode output, long inputTokens, long outputTokens) {
    }

    /** Answers {@code input}, the body of an InvokeModel request. */
    public Answer invokeModel(String modelId, ObjectNode input, String region) {
        InvokeModelResult result = runtime.buildInvokeModelResponse(modelId, objectMapper.writeValueAsBytes(input),
                NO_GUARDRAIL, () -> region);
        JsonNode output;
        try {
            output = objectMapper.readTree(result.body());
        } catch (JacksonException e) {
            throw new AwsException("ModelErrorException", "The model's response is not JSON.", 424);
        }
        return new Answer(output, result.metrics().inputTokenCount(), result.metrics().outputTokenCount());
    }

    /** Answers {@code input}, the body of a Converse request. */
    public Answer converse(String modelId, ObjectNode input, String region) {
        BedrockRuntimeController.validateMessages(input);
        ConverseToolValidator.validate(input);
        ObjectNode output = runtime.buildConverseResponse(modelId, input, region);
        JsonNode usage = output.path("usage");
        return new Answer(output, usage.path("inputTokens").asLong(0), usage.path("outputTokens").asLong(0));
    }
}
