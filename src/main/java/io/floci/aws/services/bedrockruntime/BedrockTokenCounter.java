package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Iterator;
import java.util.Map;

/**
 * Deterministic token estimator for Bedrock Runtime {@code CountTokens}.
 *
 * <p>Validates the {@code input} tagged union ({@code converse} or {@code invokeModel}) and
 * estimates input tokens from text, tool definitions, and binary payloads without calling an
 * inference backend.
 */
final class BedrockTokenCounter {

    private static final int CHARS_PER_TOKEN = 4;
    private static final int MESSAGE_OVERHEAD_TOKENS = 3;
    private static final int BYTES_PER_MEDIA_TOKEN = 750;

    private BedrockTokenCounter() {}

    static int countTokens(ObjectNode request, ObjectMapper objectMapper) {
        JsonNode input = request.path("input");
        if (!input.isObject()) {
            throw new AwsException("ValidationException", "input is required and must be an object.", 400);
        }
        boolean hasConverse = input.hasNonNull("converse");
        boolean hasInvokeModel = input.hasNonNull("invokeModel");
        if (hasConverse == hasInvokeModel) {
            throw new AwsException("ValidationException",
                    "input must specify exactly one of converse or invokeModel.", 400);
        }
        if (hasConverse) {
            return countConverseTokens(input.path("converse"), objectMapper);
        }
        return countInvokeModelTokens(input.path("invokeModel"), objectMapper);
    }

    private static int countConverseTokens(JsonNode converse, ObjectMapper objectMapper) {
        if (!converse.isObject()) {
            throw new AwsException("ValidationException", "input.converse must be an object.", 400);
        }
        JsonNode messages = converse.path("messages");
        if (!messages.isArray() || messages.isEmpty()) {
            throw new AwsException("ValidationException",
                    "messages is required and must be a non-empty array.", 400);
        }

        int tokens = 0;
        JsonNode system = converse.path("system");
        if (system.isArray()) {
            for (JsonNode block : system) {
                tokens += countContentBlock(block, objectMapper);
            }
        }
        for (JsonNode message : messages) {
            tokens += MESSAGE_OVERHEAD_TOKENS;
            if (message.hasNonNull("role")) {
                tokens += estimateTextTokens(message.path("role").asString(""));
            }
            JsonNode content = message.path("content");
            if (content.isArray()) {
                for (JsonNode block : content) {
                    tokens += countContentBlock(block, objectMapper);
                }
            }
        }
        JsonNode toolConfig = converse.path("toolConfig");
        if (toolConfig.isObject()) {
            tokens += countJsonTokens(toolConfig, objectMapper);
        }
        JsonNode additionalFields = converse.path("additionalModelRequestFields");
        if (additionalFields.isObject() && !additionalFields.isEmpty()) {
            tokens += countJsonTokens(additionalFields, objectMapper);
        }
        return Math.max(1, tokens);
    }

    private static int countInvokeModelTokens(JsonNode invokeModel, ObjectMapper objectMapper) {
        if (!invokeModel.isObject()) {
            throw new AwsException("ValidationException", "input.invokeModel must be an object.", 400);
        }
        JsonNode bodyNode = invokeModel.path("body");
        if (!bodyNode.isString() || bodyNode.asString("").isBlank()) {
            throw new AwsException("ValidationException",
                    "input.invokeModel.body is required and must be a non-empty base64 string.", 400);
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(bodyNode.asString(""));
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationException",
                    "input.invokeModel.body must be valid base64.", 400);
        }
        if (decoded.length == 0) {
            throw new AwsException("ValidationException",
                    "input.invokeModel.body must not be empty.", 400);
        }

        try {
            JsonNode parsed = objectMapper.readTree(decoded);
            return Math.max(1, countInvokeModelJson(parsed, objectMapper));
        } catch (Exception ignored) {
            // Non-JSON opaque model payload: estimate directly from UTF-8 text/byte length.
            return Math.max(1, estimateTextTokens(new String(decoded, StandardCharsets.UTF_8)));
        }
    }

    private static int countInvokeModelJson(JsonNode payload, ObjectMapper objectMapper) {
        if (!payload.isObject()) {
            return countJsonTokens(payload, objectMapper);
        }
        int tokens = 0;
        if (payload.hasNonNull("system")) {
            JsonNode system = payload.path("system");
            if (system.isString()) {
                tokens += estimateTextTokens(system.asString(""));
            } else if (system.isArray()) {
                for (JsonNode block : system) {
                    tokens += countContentBlock(block, objectMapper);
                }
            }
        }
        if (payload.path("messages").isArray()) {
            for (JsonNode message : payload.path("messages")) {
                tokens += MESSAGE_OVERHEAD_TOKENS;
                JsonNode content = message.path("content");
                if (content.isString()) {
                    tokens += estimateTextTokens(content.asString(""));
                } else if (content.isArray()) {
                    for (JsonNode block : content) {
                        tokens += countContentBlock(block, objectMapper);
                    }
                }
            }
        }
        if (payload.hasNonNull("prompt") && payload.path("prompt").isString()) {
            tokens += estimateTextTokens(payload.path("prompt").asString(""));
        }
        if (payload.hasNonNull("inputText") && payload.path("inputText").isString()) {
            tokens += estimateTextTokens(payload.path("inputText").asString(""));
        }
        if (payload.path("tools").isArray()) {
            tokens += countJsonTokens(payload.path("tools"), objectMapper);
        }
        if (tokens == 0) {
            tokens = countJsonTokens(payload, objectMapper);
        }
        return tokens;
    }

    private static int countContentBlock(JsonNode block, ObjectMapper objectMapper) {
        if (block == null || block.isNull() || block.isMissingNode()) {
            return 0;
        }
        if (block.isString()) {
            return estimateTextTokens(block.asString(""));
        }
        if (!block.isObject()) {
            return countJsonTokens(block, objectMapper);
        }
        if (block.hasNonNull("text")) {
            return estimateTextTokens(block.path("text").asString(""));
        }
        if (block.hasNonNull("guardContent")) {
            JsonNode guardText = block.path("guardContent").path("text").path("text");
            if (guardText.isString()) {
                return estimateTextTokens(guardText.asString(""));
            }
        }
        if (block.hasNonNull("reasoningContent")) {
            JsonNode reasoningText = block.path("reasoningContent").path("reasoningText").path("text");
            if (reasoningText.isString()) {
                return estimateTextTokens(reasoningText.asString(""));
            }
        }
        if (block.hasNonNull("image")) {
            return estimateMediaBlockTokens(block.path("image").path("source").path("bytes"));
        }
        if (block.hasNonNull("document")) {
            return estimateMediaBlockTokens(block.path("document").path("source").path("bytes"));
        }
        if (block.hasNonNull("video")) {
            return estimateMediaBlockTokens(block.path("video").path("source").path("bytes"));
        }
        return countJsonTokens(block, objectMapper);
    }

    private static int estimateMediaBlockTokens(JsonNode bytesNode) {
        if (bytesNode == null || !bytesNode.isString()) {
            return 1;
        }
        String base64 = bytesNode.asString("");
        int approxBytes = (base64.length() * 3) / 4;
        return Math.max(1, (approxBytes + BYTES_PER_MEDIA_TOKEN - 1) / BYTES_PER_MEDIA_TOKEN);
    }

    private static int countJsonTokens(JsonNode node, ObjectMapper objectMapper) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return 0;
        }
        if (node.isString()) {
            return estimateTextTokens(node.asString(""));
        }
        if (node.isNumber() || node.isBoolean()) {
            return 1;
        }
        if (node.isArray()) {
            int total = 0;
            for (JsonNode child : node) {
                total += countJsonTokens(child, objectMapper);
            }
            return total;
        }
        if (node.isObject()) {
            int total = 0;
            Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                total += estimateTextTokens(entry.getKey());
                total += countJsonTokens(entry.getValue(), objectMapper);
            }
            return total;
        }
        return estimateTextTokens(node.toString());
    }

    static int estimateTextTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return 1;
        }
        int utf8Bytes = trimmed.getBytes(StandardCharsets.UTF_8).length;
        return Math.max(1, (utf8Bytes + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN);
    }
}
