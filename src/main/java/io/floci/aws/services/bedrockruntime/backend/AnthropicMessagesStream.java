package io.floci.aws.services.bedrockruntime.backend;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Translates ConverseStream events into the Anthropic Claude Messages stream events that
 * InvokeModelWithResponseStream returns for Anthropic models: {@code message_start},
 * {@code content_block_start}, {@code content_block_delta} ({@code text_delta},
 * {@code input_json_delta}, {@code thinking_delta}, {@code signature_delta}),
 * {@code content_block_stop}, {@code message_delta} and {@code message_stop}.
 *
 * <p>Each Converse block becomes one Anthropic block, numbered in the order their
 * {@code content_block_start} events are sent, so a client always sees index {@code n} start before
 * index {@code n + 1}. A Converse block holds one kind of content; a delta of another kind is a
 * protocol error, since Anthropic clients cannot apply it to the block. A text
 * or reasoning block gets its {@code content_block_start} with its first delta. The signature of a
 * reasoning block is sent whole in one {@code signature_delta} just before its
 * {@code content_block_stop}, and redacted reasoning arrives whole as a {@code redacted_thinking}
 * block when the Converse block stops, as the Messages API streams them; only those two are held
 * back. {@code message_delta} carries the stop reason, stop sequence and usage, so it is written when
 * {@code metadata} arrives, followed by {@code message_stop} with the invocation metrics.
 */
final class AnthropicMessagesStream extends InvokeModelStreamSink {

    /** One open Anthropic content block. */
    private static final class Block {

        final int converseIndex;
        /** The Anthropic index, assigned when the block's {@code content_block_start} is sent. */
        int index = -1;
        /** The Anthropic block type, set by the block's first event. */
        String type;
        boolean started;
        final StringBuilder signature = new StringBuilder();
        ByteArrayOutputStream redacted;

        Block(int converseIndex) {
            this.converseIndex = converseIndex;
        }
    }

    private final Map<Integer, Block> open = new HashMap<>();
    private int nextIndex;
    private ObjectNode messageStop;

    AnthropicMessagesStream(ObjectMapper mapper, OutputStream out, String modelId, long startNanos) {
        super(mapper, out, modelId, startNanos);
    }

    @Override
    public void event(String eventType, ObjectNode payload) {
        switch (eventType) {
            case CliProtocol.MESSAGE_START -> chunk(messageStart());
            case CliProtocol.CONTENT_BLOCK_START -> {
                Block block = block(payload);
                type(block, "tool_use");
                JsonNode toolUse = payload.path("start").path("toolUse");
                ObjectNode contentBlock = mapper.createObjectNode();
                contentBlock.put("type", "tool_use");
                contentBlock.set("id", toolUse.get("toolUseId"));
                contentBlock.set("name", toolUse.get("name"));
                contentBlock.putObject("input");
                start(block, contentBlock);
            }
            case CliProtocol.CONTENT_BLOCK_DELTA -> delta(payload);
            case CliProtocol.CONTENT_BLOCK_STOP -> stop(payload);
            case CliProtocol.MESSAGE_STOP -> messageStop = payload;
            case CliProtocol.METADATA -> finish(payload);
            default -> {
                // CliStreamWriter writes no other event.
            }
        }
    }

    private ObjectNode messageStart() {
        ObjectNode message = mapper.createObjectNode();
        message.put("id", InvokeModelBodies.responseId(AnthropicMessages.ID_PREFIX));
        message.put("type", "message");
        message.put("role", "assistant");
        message.put("model", modelId);
        message.putArray("content");
        message.putNull("stop_reason");
        message.putNull("stop_sequence");
        // Converse reports usage only at the end; message_delta carries the real counts.
        message.putObject("usage").put("input_tokens", 0).put("output_tokens", 0);
        ObjectNode event = event("message_start");
        event.set("message", message);
        return event;
    }

    private void delta(ObjectNode payload) {
        Block block = block(payload);
        JsonNode delta = payload.path("delta");
        if (delta.path("text").isString()) {
            type(block, "text");
            startIfNeeded(block, "text", "text");
            writeDelta(block, "text_delta", "text", delta.get("text"));
        } else if (delta.path("toolUse").path("input").isString()) {
            if (block.type == null) {
                throw toolUseDeltaWithoutStart(block.converseIndex);
            }
            type(block, "tool_use");
            writeDelta(block, "input_json_delta", "partial_json", delta.path("toolUse").get("input"));
        } else {
            reasoning(block, delta.path("reasoningContent"));
        }
    }

    private void reasoning(Block block, JsonNode reasoning) {
        if (reasoning.path("redactedContent").isString()) {
            type(block, "redacted_thinking");
            if (block.redacted == null) {
                block.redacted = new ByteArrayOutputStream();
            }
            try {
                block.redacted.writeBytes(Base64.getDecoder().decode(reasoning.path("redactedContent").stringValue()));
            } catch (IllegalArgumentException e) {
                throw new CliProtocol.ProtocolException("cli command output: reasoningContent.redactedContent is not base64.");
            }
            return;
        }
        type(block, "thinking");
        startIfNeeded(block, "thinking", "thinking");
        if (reasoning.path("text").isString()) {
            writeDelta(block, "thinking_delta", "thinking", reasoning.get("text"));
        }
        if (reasoning.path("signature").isString()) {
            block.signature.append(reasoning.path("signature").stringValue());
        }
    }

    private void stop(ObjectNode payload) {
        Block block = open.remove(CliProtocol.blockIndex(payload, 0));
        if (block == null) {
            return;
        }
        if ("redacted_thinking".equals(block.type)) {
            ObjectNode contentBlock = mapper.createObjectNode();
            contentBlock.put("type", "redacted_thinking");
            contentBlock.put("data", Base64.getEncoder().encodeToString(block.redacted.toByteArray()));
            start(block, contentBlock);
        }
        if (!block.signature.isEmpty()) {
            writeDelta(block, "signature_delta", "signature", mapper.getNodeFactory().stringNode(block.signature.toString()));
        }
        ObjectNode event = event("content_block_stop");
        event.put("index", block.index);
        chunk(event);
    }

    private void finish(ObjectNode metadata) {
        ObjectNode messageDelta = event("message_delta");
        // CliStreamWriter always writes messageStop before metadata.
        AnthropicMessages.putStop(messageDelta.putObject("delta"), messageStop);
        messageDelta.set("usage", AnthropicMessages.usage(mapper, metadata));
        chunk(messageDelta);
        ObjectNode stop = event("message_stop");
        stop.set("amazon-bedrock-invocationMetrics", invocationMetrics(metadata));
        chunk(stop);
    }

    /** The open block for the event's Converse index. */
    private Block block(ObjectNode payload) {
        return open.computeIfAbsent(CliProtocol.blockIndex(payload, 0), Block::new);
    }

    /** Records the block's type on its first event and rejects content of another type after it. */
    private static void type(Block block, String type) {
        if (block.type == null) {
            block.type = type;
        } else if (!block.type.equals(type)) {
            throw new CliProtocol.ProtocolException("cli command output: block " + block.converseIndex
                    + " mixes " + block.type + " and " + type + " content.");
        }
    }

    private void startIfNeeded(Block block, String type, String field) {
        if (block.started) {
            return;
        }
        ObjectNode contentBlock = mapper.createObjectNode();
        contentBlock.put("type", type);
        contentBlock.put(field, "");
        if ("thinking".equals(type)) {
            contentBlock.put("signature", "");
        }
        start(block, contentBlock);
    }

    private void start(Block block, ObjectNode contentBlock) {
        block.started = true;
        block.index = nextIndex++;
        ObjectNode event = event("content_block_start");
        event.put("index", block.index);
        event.set("content_block", contentBlock);
        chunk(event);
    }

    private void writeDelta(Block block, String type, String field, JsonNode value) {
        ObjectNode event = event("content_block_delta");
        event.put("index", block.index);
        ObjectNode delta = event.putObject("delta");
        delta.put("type", type);
        delta.set(field, value);
        chunk(event);
    }

    private ObjectNode event(String type) {
        return mapper.createObjectNode().put("type", type);
    }
}
