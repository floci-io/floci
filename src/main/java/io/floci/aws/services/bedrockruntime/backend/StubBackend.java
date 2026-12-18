package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsEventStreamWriter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.util.List;
import java.util.function.Consumer;

/**
 * Dummy response builder for Bedrock Runtime. Stateless.
 * No real model inference: returns a fixed assistant turn plus token usage metadata.
 */
@ApplicationScoped
public class StubBackend implements BedrockBackend {

    private static final int INPUT_TOKENS = 10;
    private static final int OUTPUT_TOKENS = 12;
    private static final int LATENCY_MS = 1;

    private final ObjectMapper objectMapper;

    @Inject
    public StubBackend(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ObjectNode converse(String modelId, ObjectNode bedrockRequest) {
        ObjectNode root = objectMapper.createObjectNode();

        ObjectNode output = root.putObject("output");
        ObjectNode message = output.putObject("message");
        message.put("role", "assistant");
        ArrayNode content = message.putArray("content");
        ObjectNode textBlock = content.addObject();
        textBlock.put("text", "Floci stub response for model=" + modelId);

        root.put("stopReason", "end_turn");

        ObjectNode usage = root.putObject("usage");
        usage.put("inputTokens", INPUT_TOKENS);
        usage.put("outputTokens", OUTPUT_TOKENS);
        usage.put("totalTokens", INPUT_TOKENS + OUTPUT_TOKENS);

        ObjectNode metrics = root.putObject("metrics");
        metrics.put("latencyMs", LATENCY_MS);

        return root;
    }

    @Override
    public InvokeModelResult invokeModel(String modelId, byte[] body) {
        ObjectNode root = objectMapper.createObjectNode();
        String lower = modelId == null ? "" : modelId.toLowerCase();
        if (lower.startsWith("anthropic.") || lower.contains(".anthropic.")) {
            root.put("id", "msg_stub");
            root.put("type", "message");
            root.put("role", "assistant");
            ArrayNode content = root.putArray("content");
            ObjectNode block = content.addObject();
            block.put("type", "text");
            block.put("text", "Floci stub response");
            root.put("model", modelId);
            root.put("stop_reason", "end_turn");
            ObjectNode usage = root.putObject("usage");
            usage.put("input_tokens", INPUT_TOKENS);
            usage.put("output_tokens", OUTPUT_TOKENS);
        } else {
            // Generic minimal shape for Meta, Mistral, Titan and others.
            // Bedrock returns provider-specific bodies; callers parse by model family.
            ArrayNode outputs = root.putArray("outputs");
            ObjectNode item = outputs.addObject();
            item.put("text", "Floci stub response");
        }
        try {
            return new InvokeModelResult(objectMapper.writeValueAsBytes(root),
                    new InvokeModelResult.Metrics(INPUT_TOKENS, OUTPUT_TOKENS, 0, 0, LATENCY_MS));
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize InvokeModel response", e);
        }
    }

    @Override
    public Consumer<OutputStream> converseStream(String modelId, ObjectNode bedrockRequest) {
        return output -> {
            AwsEventStreamWriter.writeEvent(objectMapper, output, "messageStart",
                    objectMapper.createObjectNode().put("role", "assistant"));

            List<String> flociStubResponse = List.of("Floci stub response", " for model=", modelId);
            for (String fragment : flociStubResponse) {
                ObjectNode contentBlockDelta = objectMapper.createObjectNode();
                contentBlockDelta.put("contentBlockIndex", 0);
                contentBlockDelta.putObject("delta").put("text", fragment);
                AwsEventStreamWriter.writeEvent(objectMapper, output, "contentBlockDelta", contentBlockDelta);
            }

            AwsEventStreamWriter.writeEvent(objectMapper, output, "contentBlockStop",
                    objectMapper.createObjectNode().put("contentBlockIndex", 0));

            AwsEventStreamWriter.writeEvent(objectMapper, output, "messageStop",
                    objectMapper.createObjectNode().put("stopReason", "end_turn"));

            ObjectNode metadata = objectMapper.createObjectNode();
            metadata.putObject("usage")
                    .put("inputTokens", INPUT_TOKENS)
                    .put("outputTokens", OUTPUT_TOKENS)
                    .put("totalTokens", INPUT_TOKENS + OUTPUT_TOKENS);
            metadata.putObject("metrics").put("latencyMs", LATENCY_MS);
            AwsEventStreamWriter.writeEvent(objectMapper, output, "metadata", metadata);
        };
    }
}
