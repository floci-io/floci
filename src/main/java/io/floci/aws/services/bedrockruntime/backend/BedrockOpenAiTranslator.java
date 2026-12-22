package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsEventStreamWriter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.bedrockruntime.backend.BedrockValidationErrors.invalid;

/**
 * Translates between the Bedrock Runtime Converse wire shape and the OpenAI
 * Chat Completions wire shape used by Ollama, OpenRouter, LiteLLM, vLLM, etc.
 */
final class BedrockOpenAiTranslator {

    private static final Logger LOG = Logger.getLogger(BedrockOpenAiTranslator.class);

    /** Content block members that carry no prompt text, so the proxy leaves them out: prompt caching, and the model's own reasoning and citations. */
    private static final List<String> IGNORED_BLOCKS = List.of("cachePoint", "reasoningContent", "citationsContent");

    private BedrockOpenAiTranslator() {
    }

    static ObjectNode toOpenAiRequest(ObjectMapper mapper, ObjectNode bedrockRequest, String resolvedModel, boolean stream) {
        ObjectNode openAi = mapper.createObjectNode();
        openAi.put("model", resolvedModel);
        openAi.put("stream", stream);
        if (stream) {
            // Not all OpenAI-compatible backends honor this, but the ones that do (including
            // OpenAI itself) only include token usage in the final chunk when asked for it.
            openAi.putObject("stream_options").put("include_usage", true);
        }
        ArrayNode openAiMessages = openAi.putArray("messages");

        JsonNode system = bedrockRequest.path("system");
        if (system.isArray()) {
            for (JsonNode block : system) {
                String text = plainText(block);
                if (text != null) {
                    ObjectNode msg = openAiMessages.addObject();
                    msg.put("role", "system");
                    msg.put("content", text);
                }
            }
        }

        JsonNode messages = bedrockRequest.path("messages");
        if (messages.isArray()) {
            for (JsonNode message : messages) {
                translateMessage(mapper, openAiMessages, message);
            }
        }

        JsonNode toolConfig = bedrockRequest.path("toolConfig");
        JsonNode tools = toolConfig.path("tools");
        if (tools.isArray() && !tools.isEmpty()) {
            ArrayNode openAiTools = openAi.putArray("tools");
            for (JsonNode tool : tools) {
                JsonNode toolSpec = tool.path("toolSpec");
                if (!toolSpec.isObject()) {
                    continue;
                }
                ObjectNode function = putFunctionRef(openAiTools.addObject(), JsonNodes.asText(toolSpec.path("name"), ""));
                if (toolSpec.hasNonNull("description")) {
                    function.put("description", JsonNodes.asText(toolSpec.path("description")));
                }
                JsonNode schema = toolSpec.path("inputSchema").path("json");
                if (schema.isObject()) {
                    function.set("parameters", schema.deepCopy());
                }
            }

            // "auto" needs no explicit output: it's OpenAI's default whenever tools are present.
            JsonNode toolChoice = toolConfig.path("toolChoice");
            if (toolChoice.hasNonNull("any")) {
                openAi.put("tool_choice", "required");
            } else if (toolChoice.hasNonNull("tool")) {
                String toolName = JsonNodes.asText(toolChoice.path("tool").path("name"), "");
                if (!toolName.isBlank()) {
                    putFunctionRef(openAi.putObject("tool_choice"), toolName);
                }
            }
        }

        JsonNode inferenceConfig = bedrockRequest.path("inferenceConfig");
        JsonNode maxTokens = inferenceConfig.path("maxTokens");
        if (maxTokens.isNumber()) {
            openAi.put("max_tokens", JsonNodes.asInt(maxTokens, 0));
        }
        JsonNode temperature = inferenceConfig.path("temperature");
        if (temperature.isNumber()) {
            openAi.put("temperature", JsonNodes.asDouble(temperature, 0.0));
        }
        JsonNode topP = inferenceConfig.path("topP");
        if (topP.isNumber()) {
            openAi.put("top_p", JsonNodes.asDouble(topP, 0.0));
        }
        JsonNode stopSequences = inferenceConfig.path("stopSequences");
        if (stopSequences.isArray() && !stopSequences.isEmpty()) {
            openAi.set("stop", stopSequences.deepCopy());
        }

        translateOutputConfig(mapper, bedrockRequest.path("outputConfig"), openAi);

        return openAi;
    }

    /**
     * Converts Bedrock output controls to the OpenAI wire shape, rejecting malformed
     * configuration before either Converse operation contacts the backend.
     */
    private static void translateOutputConfig(ObjectMapper mapper, JsonNode outputConfig, ObjectNode openAi) {
        if (outputConfig.isMissingNode()) {
            return;
        }
        if (!outputConfig.isObject()) {
            throw invalid("outputConfig must be an object.");
        }
        // Effort is independent of textFormat, so effort-only requests must survive the return below.
        if (outputConfig.has("effort")) {
            JsonNode effort = outputConfig.path("effort");
            if (!effort.isString() || !List.of("low", "medium", "high", "xhigh", "max").contains(JsonNodes.asText(effort))) {
                throw invalid("outputConfig.effort must be low, medium, high, xhigh, or max.");
            }
            openAi.put("reasoning_effort", JsonNodes.asText(effort));
        }
        JsonNode textFormat = outputConfig.path("textFormat");
        if (textFormat.isMissingNode()) {
            return;
        }
        JsonNode structure = textFormat.path("structure");
        JsonNode definition = structure.path("jsonSchema");
        JsonNode schemaString = definition.path("schema");
        // structure is an AWS union: jsonSchema must be its only member.
        if (!"json_schema".equals(JsonNodes.asText(textFormat.path("type")))
                || !structure.isObject() || structure.size() != 1 || !definition.isObject()
                || !schemaString.isString()
                || (definition.has("name") && !definition.path("name").isString())
                || (definition.has("description") && !definition.path("description").isString())) {
            throw invalid("outputConfig.textFormat requires type json_schema and structure.jsonSchema with a schema string"
                    + " and optional string name/description.");
        }
        JsonNode schema;
        try {
            // Decimal constraints must retain their precision, and trailing JSON values are malformed input.
            schema = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(JsonNodes.asText(schemaString));
        } catch (JacksonException e) {
            throw invalid("Structured output schema must be a JSON object.");
        }
        if (schema == null || !schema.isObject()) {
            throw invalid("Structured output schema must be a JSON object.");
        }
        // OpenAI requires a name that Bedrock makes optional, so use a stable default.
        // Leave strict unset: its extra restrictions would reject schemas with optional properties.
        ObjectNode responseFormat = openAi.putObject("response_format").put("type", "json_schema");
        ObjectNode jsonSchema = responseFormat.putObject("json_schema");
        jsonSchema.put("name", JsonNodes.asText(definition.path("name"), "response"));
        jsonSchema.set("schema", schema);
        if (definition.has("description")) {
            jsonSchema.set("description", definition.path("description").deepCopy());
        }
    }

    /** Builds the OpenAI {@code {type: "function", function: {name}}} shape shared by tools[] entries and tool_choice. */
    private static ObjectNode putFunctionRef(ObjectNode target, String name) {
        target.put("type", "function");
        return target.putObject("function").put("name", name);
    }

    /**
     * Text-only messages retain string content; messages with images use ordered
     * content parts. Tool uses stay on the message, while tool results become
     * standalone OpenAI messages with role=tool.
     */
    private static void translateMessage(ObjectMapper mapper, ArrayNode openAiMessages, JsonNode message) {
        String role = JsonNodes.asText(message.path("role"), "user");
        JsonNode content = message.path("content");
        StringBuilder text = new StringBuilder();
        ArrayNode parts = mapper.createArrayNode();
        boolean hasImages = false;
        ArrayNode toolCalls = null;

        if (content.isArray()) {
            for (JsonNode block : content) {
                if (block.has("toolResult")) {
                    JsonNode toolResult = block.path("toolResult");
                    ObjectNode toolMsg = openAiMessages.addObject();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_call_id", JsonNodes.asText(toolResult.path("toolUseId"), ""));
                    toolMsg.put("content", extractToolResultText(toolResult.path("content")));
                    continue;
                }
                if (block.has("toolUse")) {
                    if (toolCalls == null) {
                        toolCalls = mapper.createArrayNode();
                    }
                    toolCalls.add(toolCall(mapper, block.path("toolUse")));
                    continue;
                }
                if (block.has("image")) {
                    parts.addObject().put("type", "image_url").putObject("image_url")
                            .put("url", imageDataUrl(block.path("image")));
                    hasImages = true;
                    continue;
                }
                String blockText = plainText(block);
                if (blockText != null) {
                    parts.addObject().put("type", "text").put("text", blockText);
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append(blockText);
                }
            }
        }

        if (text.length() > 0 || hasImages || toolCalls != null) {
            ObjectNode msg = openAiMessages.addObject();
            msg.put("role", role);
            if (hasImages) {
                msg.set("content", parts);
            } else if (text.length() > 0) {
                msg.put("content", text.toString());
            } else {
                // OpenAI's spec treats content as optional when tool_calls is present; some
                // strict backends reject an empty string here instead of null.
                msg.putNull("content");
            }
            if (toolCalls != null) {
                msg.set("tool_calls", toolCalls);
            }
        }
    }

    /**
     * The prompt text of a text or guardContent text block. A block the proxy cannot translate is refused rather
     * than dropped, so the model never answers a partial prompt; a block that carries no prompt text yields null.
     */
    private static String plainText(JsonNode block) {
        JsonNode guarded = GuardContentBlocks.guardedText(block);
        if (guarded.isString()) {
            JsonNode guardContent = block.path("guardContent");
            if (block.size() != 1 || guardContent.size() != 1) {
                throw invalid("The proxy supports only guardContent text blocks.");
            }
            return JsonNodes.asText(guarded);
        }
        if (block.has("text")) {
            for (String member : block.propertyNames()) {
                if (!"text".equals(member)) {
                    throw invalid("The proxy cannot translate " + member + " content blocks.");
                }
            }
            return JsonNodes.asText(block.path("text"), null);
        }
        if (block.has("guardContent")) {
            throw invalid("The proxy supports only guardContent text blocks.");
        }
        for (String member : block.propertyNames()) {
            if (!IGNORED_BLOCKS.contains(member)) {
                throw invalid("The proxy cannot translate " + member + " content blocks.");
            }
        }
        return null;
    }

    private static String imageDataUrl(JsonNode image) {
        String format = JsonNodes.asText(image.path("format"), "");
        if (!List.of("png", "jpeg", "gif", "webp").contains(format)) {
            throw invalid("Image format must be png, jpeg, gif, or webp.");
        }
        JsonNode source = image.path("source");
        JsonNode bytes = source.path("bytes");
        if (!source.isObject() || source.size() != 1 || !bytes.isString() || JsonNodes.asText(bytes).isEmpty()) {
            throw invalid("The proxy supports only inline image source.bytes; provide non-empty Base64 bytes, not S3 sources.");
        }
        String encoded = JsonNodes.asText(bytes);
        try {
            checkBase64(encoded);
        } catch (IllegalArgumentException e) {
            throw invalid("Image source.bytes must contain valid Base64.");
        }
        return "data:image/" + format + ";base64," + encoded;
    }

    /**
     * Checks that {@code encoded} is standard Base64, padding only at the end. Aligned quartets are
     * decoded in bounded chunks, so a large image is never held decoded in full. Callers choose
     * the error they report; an empty string passes.
     *
     * @throws IllegalArgumentException when {@code encoded} is not valid Base64
     */
    static void checkBase64(String encoded) {
        for (int offset = 0; offset < encoded.length();) {
            int end = offset + Math.min(8192, encoded.length() - offset);
            int decodedLength = Base64.getDecoder().decode(encoded.substring(offset, end)).length;
            if (end < encoded.length() && decodedLength != (end - offset) / 4 * 3) {
                throw new IllegalArgumentException("Image padding must occur only at the end.");
            }
            offset = end;
        }
    }

    /**
     * The OpenAI {@code tool_calls} entry for a Converse {@code toolUse} block: its id, a
     * {@code function} type, the tool name, and the input serialized as the JSON string OpenAI
     * expects in {@code arguments}. A missing id or name becomes an empty string.
     */
    static ObjectNode toolCall(ObjectMapper mapper, JsonNode toolUse) {
        ObjectNode toolCall = mapper.createObjectNode();
        toolCall.put("id", JsonNodes.asText(toolUse.path("toolUseId"), ""));
        toolCall.put("type", "function");
        ObjectNode function = toolCall.putObject("function");
        function.put("name", JsonNodes.asText(toolUse.path("name"), ""));
        function.put("arguments", toJsonString(mapper, toolUse.path("input")));
        return toolCall;
    }

    private static String extractToolResultText(JsonNode toolResultContent) {
        if (!toolResultContent.isArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : toolResultContent) {
            if (!part.isObject() || part.size() != 1 || (!part.has("text") && !part.has("json"))) {
                throw invalid("The proxy supports only text or json blocks in toolResult.content.");
            }
            String text = JsonNodes.asText(part.path("text"), null);
            if (text == null && part.has("json")) {
                text = part.path("json").toString();
            }
            if (text != null) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(text);
            }
        }
        return sb.toString();
    }

    private static String toJsonString(ObjectMapper mapper, JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            LOG.warnv("Failed to serialize toolUse input as JSON: {0}", e.getMessage());
            return "{}";
        }
    }

    static ObjectNode toBedrockResponse(ObjectMapper mapper, JsonNode openAiResponse, long latencyMs) {
        JsonNode choice = openAiResponse.path("choices").path(0);
        if (!choice.isObject()) {
            // A 2xx response with no choices at all (e.g. an error object the backend still
            // returned with a success status) is not a completion - don't fabricate an empty
            // assistant message out of it.
            throw new AwsException("ModelErrorException",
                    "Proxy backend's response had no choices: " + truncate(openAiResponse.toString(), 512), 424);
        }
        JsonNode message = choice.path("message");
        String finishReason = JsonNodes.asText(choice.path("finish_reason"), "stop");
        JsonNode toolCallsNode = message.path("tool_calls");
        boolean hasToolCalls = toolCallsNode.isArray() && !toolCallsNode.isEmpty();

        ObjectNode root = mapper.createObjectNode();
        ObjectNode output = root.putObject("output");
        ObjectNode outMessage = output.putObject("message");
        outMessage.put("role", "assistant");
        ArrayNode content = outMessage.putArray("content");

        if (hasToolCalls) {
            // Some OpenAI-compatible backends emit assistant text alongside tool_calls (e.g. a
            // preamble like "Let me check that for you") — preserve it as a leading text block
            // instead of dropping it.
            String leadingText = extractMessageText(message);
            if (!leadingText.isBlank()) {
                content.addObject().put("text", leadingText);
            }
            for (JsonNode toolCall : toolCallsNode) {
                ObjectNode toolUse = content.addObject().putObject("toolUse");
                toolUse.put("toolUseId", JsonNodes.asText(toolCall.path("id"), ""));
                JsonNode function = toolCall.path("function");
                toolUse.put("name", JsonNodes.asText(function.path("name"), ""));
                toolUse.set("input", parseToolArguments(mapper, JsonNodes.asText(function.path("arguments"), "{}")));
            }
        } else {
            content.addObject().put("text", extractMessageText(message));
        }

        // stopReason is derived from whether we actually emitted toolUse content, not from
        // finish_reason alone: a backend can report finish_reason=tool_calls without a usable
        // tool_calls array, which must not produce a Converse response claiming tool_use with
        // no toolUse blocks in it.
        root.put("stopReason", hasToolCalls ? "tool_use" : mapFinishReason(finishReason));

        JsonNode usage = openAiResponse.path("usage");
        ObjectNode usageOut = root.putObject("usage");
        usageOut.put("inputTokens", JsonNodes.asInt(usage.path("prompt_tokens"), 0));
        usageOut.put("outputTokens", JsonNodes.asInt(usage.path("completion_tokens"), 0));
        usageOut.put("totalTokens", JsonNodes.asInt(usage.path("total_tokens"), 0));

        root.putObject("metrics").put("latencyMs", latencyMs);

        return root;
    }

    /**
     * Translates an OpenAI Chat Completions SSE stream ({@code data: {...}} lines, terminated by
     * {@code data: [DONE]}) into Bedrock ConverseStream events, writing each frame to {@code out}
     * as soon as it's known instead of buffering the whole response - text deltas reach the
     * client as they arrive from the upstream.
     *
     * <p>By the time this runs, JAX-RS has already committed the 200 response (messageStart is
     * about to be written), so a failure discovered here - a truncated stream that never reaches
     * a finish_reason or "[DONE]" - can no longer become an HTTP error status. It's written as an
     * in-band {@code modelStreamErrorException} event instead, matching how real Bedrock reports
     * a mid-stream failure after the response has already started.
     *
     * <p>Tool calls are accumulated across chunks and emitted as a single complete
     * contentBlockDelta once the stream ends, rather than as incremental argument fragments -
     * simpler than real Bedrock's fragment-by-fragment streaming, but SDKs consume both the same
     * way since they just concatenate delta.toolUse.input across events for a given
     * contentBlockIndex before parsing it as JSON.
     */
    static void streamBedrockEvents(ObjectMapper mapper, Stream<String> sseLines, OutputStream out, long startNanos) {
        AwsEventStreamWriter.writeEvent(mapper, out, "messageStart", mapper.createObjectNode().put("role", "assistant"));

        boolean anyContentDeltaWritten = false;
        Map<Integer, ToolCallAccumulator> toolCalls = new LinkedHashMap<>();
        String finishReason = "stop";
        boolean sawFinishReason = false;
        boolean sawDone = false;
        int promptTokens = 0;
        int completionTokens = 0;
        int totalTokens = 0;

        try (sseLines) {
            Iterator<String> lineIterator = sseLines.iterator();
            String rawLine;
            while ((rawLine = readLine(lineIterator)) != null) {
                String line = rawLine.strip();
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).strip();
                if (data.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(data)) {
                    sawDone = true;
                    continue;
                }
                JsonNode chunk;
                try {
                    chunk = mapper.readTree(data);
                } catch (Exception e) {
                    LOG.warnv("Skipping malformed SSE chunk from proxy backend: {0}", e.getMessage());
                    continue;
                }

                JsonNode usage = chunk.path("usage");
                if (usage.isObject()) {
                    promptTokens = JsonNodes.asInt(usage.path("prompt_tokens"), promptTokens);
                    completionTokens = JsonNodes.asInt(usage.path("completion_tokens"), completionTokens);
                    totalTokens = JsonNodes.asInt(usage.path("total_tokens"), totalTokens);
                }

                JsonNode choice = chunk.path("choices").path(0);
                String reason = JsonNodes.asText(choice.path("finish_reason"), null);
                if (reason != null) {
                    finishReason = reason;
                    sawFinishReason = true;
                }

                JsonNode delta = choice.path("delta");
                if (writeContentDelta(mapper, out, delta)) {
                    anyContentDeltaWritten = true;
                }
                writeToolCalls(delta, toolCalls);
            }
        }

        boolean streamCompleted = sawFinishReason || sawDone;
        if (!streamCompleted) {
            writeTruncatedException(mapper, out);
            return;
        }

        if (anyContentDeltaWritten) {
            AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockStop",
                    mapper.createObjectNode().put("contentBlockIndex", 0));
        }

        List<ToolCallAccumulator> validToolCalls = collectValidToolCalls(mapper, toolCalls);
        int blockIndex = anyContentDeltaWritten ? 1 : 0;
        for (ToolCallAccumulator acc : validToolCalls) {
            writeToolCalls(mapper, out, acc, blockIndex);
            blockIndex++;
        }

        boolean hasToolCalls = !validToolCalls.isEmpty();
        AwsEventStreamWriter.writeEvent(mapper, out, "messageStop",
                mapper.createObjectNode().put("stopReason", hasToolCalls ? "tool_use" : mapFinishReason(finishReason)));

        writeMetadata(mapper, out, startNanos, promptTokens, completionTokens, totalTokens);
    }

    private static String readLine(Iterator<String> lineIterator) {
        try {
            if (!lineIterator.hasNext()) {
                return null;
            }
            return lineIterator.next();
        } catch (RuntimeException e) {
            // The upstream connection failed mid-read (e.g. it dropped the connection).
            // Treat exactly like reaching EOF without a finish_reason/[DONE]: fall through
            // to the truncation handling instead of letting an UncheckedIOException
            // propagate and abruptly kill the response mid-stream.
            LOG.warnv(e, "Bedrock proxy backend connection failed while streaming");
            return null;
        }
    }

    private static void writeMetadata(ObjectMapper mapper, OutputStream out, long startNanos, int promptTokens, int completionTokens, int totalTokens) {
        long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
        ObjectNode metadata = mapper.createObjectNode();
        metadata.putObject("usage")
                .put("inputTokens", promptTokens)
                .put("outputTokens", completionTokens)
                .put("totalTokens", totalTokens);
        metadata.putObject("metrics").put("latencyMs", latencyMs);
        AwsEventStreamWriter.writeEvent(mapper, out, "metadata", metadata);
    }

    private static void writeToolCalls(ObjectMapper mapper, OutputStream out, ToolCallAccumulator acc, int blockIndex) {
        ObjectNode startEvent = mapper.createObjectNode();
        startEvent.put("contentBlockIndex", blockIndex);
        ObjectNode toolUseStart = startEvent.putObject("start").putObject("toolUse");
        toolUseStart.put("toolUseId", acc.id);
        toolUseStart.put("name", acc.name);
        AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockStart", startEvent);

        ObjectNode deltaEvent = mapper.createObjectNode();
        deltaEvent.put("contentBlockIndex", blockIndex);
        deltaEvent.putObject("delta").putObject("toolUse").put("input", acc.arguments.toString());
        AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockDelta", deltaEvent);

        AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockStop",
                mapper.createObjectNode().put("contentBlockIndex", blockIndex));
    }

    private static List<ToolCallAccumulator> collectValidToolCalls(ObjectMapper mapper, Map<Integer, ToolCallAccumulator> toolCalls) {
        // A tool_calls delta only becomes a usable toolUse block once it has a non-blank id,
        // a non-blank name, and arguments that actually form a JSON object - a partial or
        // truncated fragment (e.g. an id with no name, or unclosed argument JSON) is dropped
        // instead of being surfaced as a broken tool_use block with empty identity fields.
        List<ToolCallAccumulator> validToolCalls = new ArrayList<>();
        for (ToolCallAccumulator acc : toolCalls.values()) {
            if (isUsableToolCall(mapper, acc)) {
                validToolCalls.add(acc);
            } else {
                LOG.warnv("Dropping incomplete or invalid tool_calls fragment from proxy backend: id={0}, name={1}",
                        acc.id, acc.name);
            }
        }
        return validToolCalls;
    }

    private static void writeTruncatedException(ObjectMapper mapper, OutputStream out) {
        // The stream ended (upstream closed the connection, or we ran out of lines) without
        // ever reaching a finish_reason or "[DONE]" - a truncated generation. The HTTP status
        // is already 200, so this can only be reported in-band.
        ObjectNode errorPayload = mapper.createObjectNode();
        errorPayload.put("message", "Proxy backend's ConverseStream response ended without a finish_reason "
                + "or \"[DONE]\" terminator - the stream may have been truncated.");
        AwsEventStreamWriter.writeException(mapper, out, "modelStreamErrorException", errorPayload);
    }

    private static void writeToolCalls(JsonNode delta, Map<Integer, ToolCallAccumulator> toolCalls) {
        JsonNode toolCallDeltas = delta.path("tool_calls");
        if (!toolCallDeltas.isArray()) {
            return;
        }
        for (JsonNode toolCallDelta : toolCallDeltas) {
            int index = JsonNodes.asInt(toolCallDelta.path("index"), 0);
            ToolCallAccumulator acc = toolCalls.computeIfAbsent(index, i -> new ToolCallAccumulator());
            String id = JsonNodes.asText(toolCallDelta.path("id"), null);
            if (id != null) {
                acc.id = id;
            }
            JsonNode function = toolCallDelta.path("function");
            String name = JsonNodes.asText(function.path("name"), null);
            if (name != null) {
                acc.name = name;
            }
            String argsFragment = JsonNodes.asText(function.path("arguments"), null);
            if (argsFragment != null) {
                acc.arguments.append(argsFragment);
            }
        }
    }

    private static boolean writeContentDelta(ObjectMapper mapper, OutputStream out, JsonNode delta) {
        String contentDelta = JsonNodes.asText(delta.path("content"), null);
        if (contentDelta == null || contentDelta.isEmpty()) {
            return false;
        }

        ObjectNode deltaEvent = mapper.createObjectNode();
        deltaEvent.put("contentBlockIndex", 0);
        deltaEvent.putObject("delta").put("text", contentDelta);
        AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockDelta", deltaEvent);
        return true;
    }

    private static boolean isUsableToolCall(ObjectMapper mapper, ToolCallAccumulator acc) {
        if (acc.id == null || acc.id.isBlank() || acc.name == null || acc.name.isBlank()) {
            return false;
        }
        try {
            return mapper.readTree(acc.arguments.toString()).isObject();
        } catch (Exception e) {
            return false;
        }
    }

    private static final class ToolCallAccumulator {
        String id;
        String name;
        final StringBuilder arguments = new StringBuilder();
    }

    private static String extractMessageText(JsonNode message) {
        JsonNode content = message.path("content");
        if (content.isString()) {
            return JsonNodes.asText(content, "");
        }
        if (!content.isArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : content) {
            String text = JsonNodes.asText(part.path("text"), null);
            if (text == null) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(text);
        }
        return sb.toString();
    }

    private static ObjectNode parseToolArguments(ObjectMapper mapper, String argumentsJson) {
        try {
            JsonNode parsed = mapper.readTree(argumentsJson);
            if (parsed.isObject()) {
                return (ObjectNode) parsed;
            }
        } catch (Exception e) {
            LOG.warnv("Failed to parse tool_call arguments as JSON: {0}", e.getMessage());
        }
        return mapper.createObjectNode();
    }

    private static String mapFinishReason(String finishReason) {
        return "length".equals(finishReason) ? "max_tokens" : "end_turn";
    }

    private static String truncate(String value, int maxLength) {
        return value != null && value.length() > maxLength ? value.substring(0, maxLength) + "…" : value;
    }
}
