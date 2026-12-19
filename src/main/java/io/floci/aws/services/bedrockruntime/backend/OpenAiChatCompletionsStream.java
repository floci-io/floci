package io.floci.aws.services.bedrockruntime.backend;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Translates ConverseStream events into the OpenAI {@code chat.completion.chunk} objects that
 * InvokeModelWithResponseStream returns for OpenAI models. Every chunk has the same {@code id},
 * {@code created} and {@code model} and one choice, except the usage chunk.
 *
 * <ul>
 *   <li>The first chunk's delta is {@code {"role": "assistant", "content": ""}}.</li>
 *   <li>Text becomes {@code content}. Reasoning text also goes in {@code content}, inside
 *       {@code <reasoning>} tags, so the joined content matches the InvokeModel response;
 *       signatures and redacted reasoning are dropped, as there.</li>
 *   <li>A tool-use block becomes a {@code tool_calls} entry: the first chunk carries its
 *       {@code index}, {@code id}, {@code type} and {@code function.name}, later chunks
 *       {@code function.arguments} fragments.</li>
 *   <li>{@code metadata} ends the stream with a chunk whose delta is empty and whose
 *       {@code finish_reason} maps the stop reason, then, when the body asked for
 *       {@code stream_options.include_usage}, a chunk with no choices and the {@code usage}. The last
 *       chunk carries {@code amazon-bedrock-invocationMetrics}. No {@code [DONE]} is sent.</li>
 * </ul>
 */
final class OpenAiChatCompletionsStream extends InvokeModelStreamSink {

    private final boolean includeUsage;
    private final String id = InvokeModelBodies.responseId(OpenAiChatCompletions.ID_PREFIX);
    private final long created = Instant.now().getEpochSecond();
    /** The tool call index of each Converse tool-use block. */
    private final Map<Integer, Integer> toolCalls = new HashMap<>();
    /** The Converse tool-use blocks that have sent argument text. */
    private final Set<Integer> withArguments = new HashSet<>();
    private boolean inReasoning;
    private ObjectNode messageStop;

    OpenAiChatCompletionsStream(ObjectMapper mapper, OutputStream out, String modelId, boolean includeUsage,
            long startNanos) {
        super(mapper, out, modelId, startNanos);
        this.includeUsage = includeUsage;
    }

    @Override
    public void event(String eventType, ObjectNode payload) {
        switch (eventType) {
            case CliProtocol.MESSAGE_START -> {
                ObjectNode delta = mapper.createObjectNode();
                delta.put("role", "assistant");
                delta.put("content", "");
                chunk(choiceChunk(delta, null));
            }
            case CliProtocol.CONTENT_BLOCK_START -> toolCallStart(payload);
            case CliProtocol.CONTENT_BLOCK_DELTA -> delta(payload);
            case CliProtocol.CONTENT_BLOCK_STOP -> toolCallStop(payload);
            case CliProtocol.MESSAGE_STOP -> messageStop = payload;
            case CliProtocol.METADATA -> finish(payload);
            default -> {
                // CliStreamWriter writes no other event.
            }
        }
    }

    /**
     * Sends {@code "{}"} as the arguments of a tool call that closes without any, as InvokeModel does,
     * since OpenAI defines {@code arguments} as a JSON object in a string.
     */
    private void toolCallStop(ObjectNode payload) {
        int converseIndex = CliProtocol.blockIndex(payload, 0);
        Integer index = toolCalls.get(converseIndex);
        if (index != null && withArguments.add(converseIndex)) {
            chunk(toolCallChunk(arguments(index, mapper.getNodeFactory().stringNode("{}"))));
        }
    }

    private void toolCallStart(ObjectNode payload) {
        closeReasoning();
        int index = toolCalls.size();
        toolCalls.put(CliProtocol.blockIndex(payload, 0), index);
        JsonNode toolUse = payload.path("start").path("toolUse");
        ObjectNode call = mapper.createObjectNode();
        call.put("index", index);
        call.set("id", toolUse.get("toolUseId"));
        call.put("type", "function");
        ObjectNode function = call.putObject("function");
        function.set("name", toolUse.get("name"));
        function.put("arguments", "");
        chunk(toolCallChunk(call));
    }

    private void delta(ObjectNode payload) {
        JsonNode delta = payload.path("delta");
        if (delta.path("text").isString()) {
            String text = delta.path("text").stringValue();
            content(inReasoning ? OpenAiChatCompletions.REASONING_CLOSE + text : text);
            inReasoning = false;
        } else if (delta.path("toolUse").path("input").isString()) {
            int converseIndex = CliProtocol.blockIndex(payload, 0);
            Integer index = toolCalls.get(converseIndex);
            if (index == null) {
                throw toolUseDeltaWithoutStart(converseIndex);
            }
            JsonNode input = delta.path("toolUse").get("input");
            if (!input.stringValue().isEmpty()) {
                withArguments.add(converseIndex);
            }
            chunk(toolCallChunk(arguments(index, input)));
        } else if (delta.path("reasoningContent").path("text").isString()) {
            String text = delta.path("reasoningContent").path("text").stringValue();
            content(inReasoning ? text : OpenAiChatCompletions.REASONING_OPEN + text);
            inReasoning = true;
        }
    }

    private void finish(ObjectNode metadata) {
        closeReasoning();
        // CliStreamWriter always writes messageStop before metadata.
        String finishReason = OpenAiChatCompletions.finishReason(messageStop.path("stopReason").stringValue("end_turn"));
        ObjectNode last = choiceChunk(mapper.createObjectNode(), finishReason);
        if (includeUsage) {
            chunk(last);
            last = baseChunk();
            last.putArray("choices");
            last.set("usage", OpenAiChatCompletions.usage(mapper, metadata));
        }
        last.set("amazon-bedrock-invocationMetrics", invocationMetrics(metadata));
        chunk(last);
    }

    private void closeReasoning() {
        if (inReasoning) {
            inReasoning = false;
            content(OpenAiChatCompletions.REASONING_CLOSE);
        }
    }

    private void content(String text) {
        ObjectNode delta = mapper.createObjectNode();
        delta.put("content", text);
        chunk(choiceChunk(delta, null));
    }

    private ObjectNode arguments(int index, JsonNode arguments) {
        ObjectNode call = mapper.createObjectNode();
        call.put("index", index);
        call.putObject("function").set("arguments", arguments);
        return call;
    }

    private ObjectNode toolCallChunk(ObjectNode call) {
        ObjectNode delta = mapper.createObjectNode();
        delta.putArray("tool_calls").add(call);
        return choiceChunk(delta, null);
    }

    private ObjectNode choiceChunk(ObjectNode delta, String finishReason) {
        ObjectNode chunk = baseChunk();
        ObjectNode choice = chunk.putArray("choices").addObject();
        choice.put("index", 0);
        choice.set("delta", delta);
        if (finishReason == null) {
            choice.putNull("finish_reason");
        } else {
            choice.put("finish_reason", finishReason);
        }
        if (includeUsage) {
            // With include_usage, every chunk but the last carries a null usage.
            chunk.putNull("usage");
        }
        return chunk;
    }

    private ObjectNode baseChunk() {
        ObjectNode chunk = mapper.createObjectNode();
        chunk.put("id", id);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", created);
        chunk.put("model", modelId);
        return chunk;
    }
}
