package io.floci.aws.services.bedrockruntime.backend;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.bedrockruntime.backend.BedrockValidationErrors.invalid;
import static io.floci.aws.services.bedrockruntime.backend.InvokeModelBodies.present;

/**
 * The Anthropic Claude Messages body that InvokeModel takes for Anthropic models, translated to a
 * Converse request and back. The request carries {@code anthropic_version} {@code bedrock-2023-05-31}, a required
 * {@code max_tokens} and {@code messages} of text, image, tool-use, tool-result and thinking
 * blocks. {@code max_tokens}, {@code temperature}, {@code top_p} and {@code stop_sequences} become
 * {@code inferenceConfig}; {@code system}, {@code tools} and {@code tool_choice} become their
 * Converse fields; every other field except {@code anthropic_version} (for example {@code top_k},
 * {@code thinking} or {@code anthropic_beta}) goes unchanged to
 * {@code additionalModelRequestFields}, as Bedrock's Converse takes them for Claude.
 */
final class AnthropicMessages {

    private static final Set<String> HANDLED = Set.of("anthropic_version", "max_tokens", "system", "messages",
            "temperature", "top_p", "stop_sequences", "tools", "tool_choice");

    /** The only version Bedrock accepts for Claude Messages bodies. */
    static final String ANTHROPIC_VERSION = "bedrock-2023-05-31";
    static final String ID_PREFIX = "msg_bdrk_";

    /** The largest {@code top_k} Bedrock documents for Claude. */
    private static final int TOP_K_MAX = 500;

    private static final Map<String, String> IMAGE_FORMATS = Map.of(
            "image/jpeg", "jpeg", "image/png", "png", "image/gif", "gif", "image/webp", "webp");

    /** Converse stop reasons that Anthropic Messages names differently; the rest keep their name. */
    private static final Map<String, String> STOP_REASONS = Map.of(
            "content_filtered", "refusal",
            "guardrail_intervened", "refusal",
            "malformed_model_output", "end_turn",
            "malformed_tool_use", "end_turn");

    private AnthropicMessages() {
    }

    /**
     * Builds the Converse request for an Anthropic Messages body.
     *
     * @throws io.floci.aws.core.common.AwsException a 400 {@code ValidationException} naming the
     *         first field that is missing or malformed
     */
    static ObjectNode toConverseRequest(ObjectMapper mapper, ObjectNode body) {
        if (!ANTHROPIC_VERSION.equals(body.path("anthropic_version").stringValue(null))) {
            throw invalid("anthropic_version must be " + ANTHROPIC_VERSION + ".");
        }
        int maxTokens = InvokeModelBodies.positiveInt(body, "max_tokens");
        if (maxTokens < 0) {
            throw invalid("max_tokens is required and must be a positive integer.");
        }
        ObjectNode converse = mapper.createObjectNode();
        converse.set("messages", messages(mapper, InvokeModelBodies.requireMessages(body)));
        if (present(body, "system")) {
            converse.set("system", system(mapper, body.get("system")));
        }
        ObjectNode inferenceConfig = converse.putObject("inferenceConfig");
        inferenceConfig.put("maxTokens", maxTokens);
        InvokeModelBodies.putNumber(inferenceConfig, "temperature", body, "temperature", 1);
        InvokeModelBodies.putNumber(inferenceConfig, "topP", body, "top_p", 1);
        InvokeModelBodies.putStopSequences(inferenceConfig, body, "stop_sequences", false);
        requireTopK(body);
        ObjectNode toolConfig = InvokeModelBodies.toolConfig(mapper, tools(mapper, body),
                present(body, "tool_choice") ? toolChoice(mapper, body.get("tool_choice")) : null);
        if (toolConfig != null) {
            converse.set("toolConfig", toolConfig);
        }
        InvokeModelBodies.putAdditionalFields(converse, body, HANDLED);
        return converse;
    }

    /**
     * Builds the Messages response from a Converse response. {@code stop_sequence} is the matched
     * sequence when the answer reports one in {@code additionalModelResponseFields.stop_sequence}.
     */
    static ObjectNode toInvokeModelResponse(ObjectMapper mapper, String modelId, ObjectNode converse) {
        ObjectNode response = mapper.createObjectNode();
        response.put("id", InvokeModelBodies.responseId(ID_PREFIX));
        response.put("type", "message");
        response.put("role", "assistant");
        response.put("model", modelId);
        ArrayNode content = response.putArray("content");
        for (JsonNode block : converse.path("output").path("message").path("content")) {
            appendResponseBlock(content, block);
        }
        putStop(response, converse);
        response.set("usage", usage(mapper, converse));
        return response;
    }

    /** The Anthropic {@code stop_reason} for a Converse {@code stopReason}. */
    static String stopReason(String converseStopReason) {
        return STOP_REASONS.getOrDefault(converseStopReason, converseStopReason);
    }

    /**
     * Puts {@code stop_reason} and {@code stop_sequence} for {@code converse}, a Converse response or a
     * ConverseStream {@code messageStop}: both carry {@code stopReason} and
     * {@code additionalModelResponseFields}.
     */
    static void putStop(ObjectNode target, JsonNode converse) {
        target.put("stop_reason", stopReason(converse.path("stopReason").stringValue("end_turn")));
        JsonNode stopSequence = converse.path("additionalModelResponseFields").path("stop_sequence");
        if (stopSequence.isString()) {
            target.set("stop_sequence", stopSequence);
        } else {
            target.putNull("stop_sequence");
        }
    }

    /**
     * The Anthropic {@code usage} for {@code converse}, a Converse response or a ConverseStream
     * {@code metadata}: both carry {@code usage}.
     */
    static ObjectNode usage(ObjectMapper mapper, ObjectNode converse) {
        ObjectNode usage = mapper.createObjectNode();
        usage.put("input_tokens", InvokeModelBodies.usageCounter(converse, "inputTokens"));
        usage.put("output_tokens", InvokeModelBodies.usageCounter(converse, "outputTokens"));
        usage.put("cache_creation_input_tokens", InvokeModelBodies.usageCounter(converse, "cacheWriteInputTokens"));
        usage.put("cache_read_input_tokens", InvokeModelBodies.usageCounter(converse, "cacheReadInputTokens"));
        return usage;
    }

    /** {@code top_k} goes to {@code additionalModelRequestFields} unchanged, so its range is checked here. */
    private static void requireTopK(ObjectNode body) {
        if (!present(body, "top_k")) {
            return;
        }
        JsonNode topK = body.get("top_k");
        if (!topK.isIntegralNumber() || !topK.canConvertToInt() || topK.intValue() < 0 || topK.intValue() > TOP_K_MAX) {
            throw invalid("top_k must be an integer between 0 and " + TOP_K_MAX + ".");
        }
    }

    private static ArrayNode messages(ObjectMapper mapper, JsonNode messages) {
        ArrayNode converted = mapper.createArrayNode();
        for (int i = 0; i < messages.size(); i++) {
            JsonNode message = messages.get(i);
            String where = "messages[" + i + "]";
            String role = message.path("role").stringValue("");
            if (!role.equals("user") && !role.equals("assistant")) {
                throw invalid(where + ".role must be user or assistant.");
            }
            ObjectNode out = converted.addObject();
            out.put("role", role);
            out.set("content", content(mapper, message.get("content"), where));
        }
        return converted;
    }

    private static ArrayNode content(ObjectMapper mapper, JsonNode content, String where) {
        ArrayNode blocks = mapper.createArrayNode();
        if (content != null && content.isString()) {
            // A string is shorthand for one text block, so it may not be empty either.
            if (content.stringValue().isEmpty()) {
                throw invalid(where + ".content must not be empty.");
            }
            blocks.addObject().set("text", content);
            return blocks;
        }
        if (content == null || !content.isArray()) {
            throw invalid(where + ".content must be a string or an array of content blocks.");
        }
        for (int i = 0; i < content.size(); i++) {
            blocks.add(block(mapper, content.get(i), where + ".content[" + i + "]"));
        }
        InvokeModelBodies.requireContent(blocks, where + ".content must not be empty.");
        return blocks;
    }

    private static ObjectNode block(ObjectMapper mapper, JsonNode block, String where) {
        String type = block.path("type").stringValue("");
        ObjectNode converted = mapper.createObjectNode();
        switch (type) {
            case "text" -> converted.set("text", text(block, where));
            case "image" -> converted.set("image", image(mapper, block, where));
            case "tool_use" -> {
                if (!block.path("id").isString() || !block.path("name").isString() || !block.path("input").isObject()) {
                    throw invalid(where + " tool_use needs a string id and name and an object input.");
                }
                ObjectNode toolUse = converted.putObject("toolUse");
                toolUse.set("toolUseId", block.get("id"));
                toolUse.set("name", block.get("name"));
                toolUse.set("input", block.get("input"));
            }
            case "tool_result" -> converted.set("toolResult", toolResult(mapper, block, where));
            case "thinking" -> {
                if (!block.path("thinking").isString()) {
                    throw invalid(where + " thinking needs a string thinking.");
                }
                ObjectNode reasoningText = converted.putObject("reasoningContent").putObject("reasoningText");
                reasoningText.set("text", block.get("thinking"));
                if (block.path("signature").isString()) {
                    reasoningText.set("signature", block.get("signature"));
                }
            }
            case "redacted_thinking" -> {
                if (!block.path("data").isString()) {
                    throw invalid(where + " redacted_thinking needs a string data.");
                }
                converted.putObject("reasoningContent").set("redactedContent", block.get("data"));
            }
            default -> throw invalid(where + ".type " + type + " is not supported.");
        }
        return converted;
    }

    /**
     * The text of a text block. Anthropic Messages gives a text block's {@code text} a minimum
     * length of 1, wherever the block appears; whitespace-only text is allowed.
     */
    private static JsonNode text(JsonNode block, String where) {
        JsonNode text = block.path("text");
        if (!text.isString()) {
            throw invalid(where + " text needs a string text.");
        }
        if (text.stringValue().isEmpty()) {
            throw invalid(where + " text must not be empty.");
        }
        return text;
    }

    private static ObjectNode image(ObjectMapper mapper, JsonNode block, String where) {
        JsonNode source = block.path("source");
        String format = IMAGE_FORMATS.get(source.path("media_type").stringValue(""));
        if (!"base64".equals(source.path("type").stringValue(null)) || format == null
                || !source.path("data").isString()) {
            throw invalid(where + " image needs a base64 source with media_type image/jpeg, image/png, "
                    + "image/gif or image/webp.");
        }
        InvokeModelBodies.requireBase64(source.path("data").stringValue(),
                where + " image source.data must be non-empty base64.");
        ObjectNode image = mapper.createObjectNode();
        image.put("format", format);
        image.putObject("source").set("bytes", source.get("data"));
        return image;
    }

    private static ObjectNode toolResult(ObjectMapper mapper, JsonNode block, String where) {
        if (!block.path("tool_use_id").isString()) {
            throw invalid(where + " tool_result needs a string tool_use_id.");
        }
        ObjectNode toolResult = mapper.createObjectNode();
        toolResult.set("toolUseId", block.get("tool_use_id"));
        ArrayNode content = toolResult.putArray("content");
        JsonNode raw = block.get("content");
        if (raw != null && raw.isString() && !raw.stringValue().isEmpty()) {
            content.addObject().set("text", raw);
        } else if (raw != null && raw.isArray()) {
            for (int i = 0; i < raw.size(); i++) {
                JsonNode item = raw.get(i);
                String itemWhere = where + ".content[" + i + "]";
                switch (item.path("type").stringValue("")) {
                    case "text" -> content.addObject().set("text", text(item, itemWhere));
                    case "image" -> content.addObject().set("image", image(mapper, item, itemWhere));
                    default -> throw invalid(itemWhere + " must be a text or image block.");
                }
            }
        } else if (raw != null && !raw.isNull() && !raw.isString()) {
            throw invalid(where + " tool_result content must be a string or an array of blocks.");
        }
        InvokeModelBodies.requireContent(content, where + " tool_result needs content.");
        if (block.path("is_error").asBoolean(false)) {
            toolResult.put("status", "error");
        }
        return toolResult;
    }

    private static ArrayNode system(ObjectMapper mapper, JsonNode system) {
        ArrayNode blocks = mapper.createArrayNode();
        if (system.isString()) {
            blocks.addObject().set("text", system);
            return blocks;
        }
        if (!system.isArray()) {
            throw invalid("system must be a string or an array of text blocks.");
        }
        for (int i = 0; i < system.size(); i++) {
            JsonNode block = system.get(i);
            if (!"text".equals(block.path("type").stringValue(null)) || !block.path("text").isString()) {
                throw invalid("system must be a string or an array of text blocks.");
            }
            blocks.addObject().set("text", text(block, "system[" + i + "]"));
        }
        return blocks;
    }

    private static ArrayNode tools(ObjectMapper mapper, ObjectNode body) {
        JsonNode raw = InvokeModelBodies.toolsArray(mapper, body);
        ArrayNode tools = mapper.createArrayNode();
        for (int i = 0; i < raw.size(); i++) {
            JsonNode tool = raw.get(i);
            String type = tool.path("type").stringValue("custom");
            if (!type.equals("custom") || !tool.path("name").isString() || !tool.path("input_schema").isObject()) {
                throw invalid("tools[" + i + "] must be a custom tool with a string name and an object input_schema.");
            }
            tools.add(InvokeModelBodies.toolSpec(mapper, tool.path("name").stringValue(), tool.get("description"),
                    tool.get("input_schema")));
        }
        return tools;
    }

    private static ObjectNode toolChoice(ObjectMapper mapper, JsonNode choice) {
        String type = choice.path("type").stringValue("");
        return switch (type) {
            case "auto", "any" -> InvokeModelBodies.toolChoice(mapper, type, null);
            case "tool" -> {
                if (!choice.path("name").isString()) {
                    throw invalid("tool_choice.name is required when tool_choice.type is tool.");
                }
                yield InvokeModelBodies.toolChoice(mapper, "tool", choice.path("name").stringValue());
            }
            default -> throw invalid("tool_choice.type must be auto, any or tool; none is not supported by the cli backend.");
        };
    }

    private static void appendResponseBlock(ArrayNode content, JsonNode block) {
        if (block.has("text")) {
            content.addObject().put("type", "text").set("text", block.get("text"));
        } else if (block.get("toolUse") instanceof ObjectNode toolUse) {
            ObjectNode out = content.addObject();
            out.put("type", "tool_use");
            out.set("id", toolUse.get("toolUseId"));
            out.set("name", toolUse.get("name"));
            out.set("input", toolUse.get("input"));
        } else if (block.get("reasoningContent") instanceof ObjectNode reasoning) {
            if (reasoning.has("redactedContent")) {
                content.addObject().put("type", "redacted_thinking").set("data", reasoning.get("redactedContent"));
                return;
            }
            JsonNode reasoningText = reasoning.path("reasoningText");
            ObjectNode out = content.addObject();
            out.put("type", "thinking");
            out.set("thinking", reasoningText.get("text"));
            out.put("signature", reasoningText.path("signature").stringValue(""));
        }
    }
}
