package io.floci.aws.services.bedrockruntime.backend;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

/**
 * Builds a non-streaming Converse response from the events a cli command printed: text deltas are
 * joined per block, tool-use input fragments are joined and parsed into an object, and reasoning
 * deltas become a {@code reasoningContent} block. {@code messageStop.additionalModelResponseFields}
 * and the {@code trace}, {@code performanceConfig} and {@code serviceTier} of {@code metadata} go to
 * the top level of the response, where Converse returns them.
 */
final class CliConverseAssembler {

    private final ObjectMapper mapper;
    private final Map<Integer, Block> blocks = new TreeMap<>();
    private static final String[] METADATA_FIELDS = {"trace", "performanceConfig", "serviceTier"};

    private String stopReason;
    private JsonNode additionalModelResponseFields;
    private ObjectNode metadata;
    private ObjectNode usage;
    private boolean sawContent;

    CliConverseAssembler(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    private static final class Block {
        String kind;
        String toolUseId;
        String toolName;
        final StringBuilder text = new StringBuilder();
        final StringBuilder signature = new StringBuilder();
        final ByteArrayOutputStream redactedContent = new ByteArrayOutputStream();
        boolean redacted;
    }

    void accept(CliProtocol.Event event, int lineNumber) {
        ObjectNode body = event.body();
        switch (event.name()) {
            case CliProtocol.CONTENT_BLOCK_START -> {
                requireNotStopped(lineNumber);
                Block block = block(CliProtocol.blockIndex(body, lineNumber), "toolUse", lineNumber);
                JsonNode toolUse = body.path("start").path("toolUse");
                block.toolUseId = toolUse.path("toolUseId").stringValue();
                block.toolName = toolUse.path("name").stringValue();
                sawContent = true;
            }
            case CliProtocol.CONTENT_BLOCK_DELTA -> {
                requireNotStopped(lineNumber);
                acceptDelta(body, lineNumber);
                sawContent = true;
            }
            case CliProtocol.MESSAGE_STOP -> {
                stopReason = body.path("stopReason").stringValue();
                additionalModelResponseFields = body.get("additionalModelResponseFields");
            }
            case CliProtocol.METADATA -> {
                if (stopReason == null) {
                    throw CliProtocol.metadataBeforeStop(lineNumber);
                }
                metadata = body;
                usage = body.get("usage") instanceof ObjectNode reported ? reported : null;
            }
            default -> {
                // messageStart and contentBlockStop add nothing to a non-streaming response.
            }
        }
    }

    private void requireNotStopped(int lineNumber) {
        if (stopReason != null) {
            throw CliProtocol.contentAfterStop(lineNumber);
        }
    }

    boolean sawContent() {
        return sawContent;
    }

    boolean sawMessageStop() {
        return stopReason != null;
    }

    private void acceptDelta(ObjectNode body, int lineNumber) {
        int index = CliProtocol.blockIndex(body, lineNumber);
        String kind = CliProtocol.deltaKind(body, lineNumber);
        JsonNode delta = body.path("delta");
        if ("toolUse".equals(kind)) {
            Block block = blocks.get(index);
            if (block == null || !"toolUse".equals(block.kind)) {
                throw new CliProtocol.ProtocolException("cli command output line " + lineNumber
                        + ": a toolUse delta needs a contentBlockStart for block " + index + " first.");
            }
            block.text.append(delta.path("toolUse").path("input").stringValue());
            return;
        }
        Block block = block(index, kind, lineNumber);
        if ("text".equals(kind)) {
            block.text.append(delta.path("text").stringValue());
            return;
        }
        JsonNode reasoning = delta.path("reasoningContent");
        if (reasoning.path("text").isString()) {
            block.text.append(reasoning.path("text").stringValue());
        }
        // Signature and redacted content may arrive in several fragments, as ConverseStream forwards them.
        if (reasoning.path("signature").isString()) {
            block.signature.append(reasoning.path("signature").stringValue());
        }
        if (reasoning.path("redactedContent").isString()) {
            block.redactedContent.writeBytes(decodeBase64(reasoning.path("redactedContent").stringValue(), lineNumber));
            block.redacted = true;
        }
    }

    private static byte[] decodeBase64(String value, int lineNumber) {
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new CliProtocol.ProtocolException("cli command output line " + lineNumber
                    + ": reasoningContent.redactedContent is not base64.");
        }
    }

    private Block block(int index, String kind, int lineNumber) {
        Block block = blocks.computeIfAbsent(index, ignored -> new Block());
        if (block.kind == null) {
            block.kind = kind;
        } else if (!block.kind.equals(kind)) {
            throw new CliProtocol.ProtocolException("cli command output line " + lineNumber
                    + ": block " + index + " mixes " + block.kind + " and " + kind + " content.");
        }
        return block;
    }

    ObjectNode build(long latencyMs) {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode message = root.putObject("output").putObject("message");
        message.put("role", "assistant");
        ArrayNode content = message.putArray("content");
        for (Block block : blocks.values()) {
            appendBlock(content, block);
        }
        boolean toolUse = blocks.values().stream().anyMatch(block -> "toolUse".equals(block.kind));
        root.put("stopReason", stopReason != null ? stopReason : toolUse ? "tool_use" : "end_turn");
        root.set("usage", CliStreamWriter.normalizeUsage(mapper, usage));
        root.putObject("metrics").put("latencyMs", latencyMs);
        if (additionalModelResponseFields != null) {
            root.set("additionalModelResponseFields", additionalModelResponseFields);
        }
        for (String field : METADATA_FIELDS) {
            if (metadata != null && metadata.has(field)) {
                root.set(field, metadata.get(field));
            }
        }
        return root;
    }

    private void appendBlock(ArrayNode content, Block block) {
        switch (block.kind) {
            case "text" -> content.addObject().put("text", block.text.toString());
            case "toolUse" -> {
                ObjectNode toolUse = content.addObject().putObject("toolUse");
                toolUse.put("toolUseId", block.toolUseId);
                toolUse.put("name", block.toolName);
                toolUse.set("input", parseToolInput(block));
            }
            default -> {
                ObjectNode reasoning = content.addObject().putObject("reasoningContent");
                if (block.redacted) {
                    reasoning.put("redactedContent",
                            Base64.getEncoder().encodeToString(block.redactedContent.toByteArray()));
                } else {
                    ObjectNode reasoningText = reasoning.putObject("reasoningText");
                    reasoningText.put("text", block.text.toString());
                    if (!block.signature.isEmpty()) {
                        reasoningText.put("signature", block.signature.toString());
                    }
                }
            }
        }
    }

    private JsonNode parseToolInput(Block block) {
        String input = block.text.toString();
        if (input.isBlank()) {
            return mapper.createObjectNode();
        }
        JsonNode parsed;
        try {
            parsed = mapper.readTree(input);
        } catch (JacksonException e) {
            throw new CliProtocol.ProtocolException("cli command tool input for \"" + block.toolName
                    + "\" is not valid JSON.");
        }
        if (parsed == null || !parsed.isObject()) {
            throw new CliProtocol.ProtocolException("cli command tool input for \"" + block.toolName
                    + "\" must be a JSON object.");
        }
        return parsed;
    }
}
