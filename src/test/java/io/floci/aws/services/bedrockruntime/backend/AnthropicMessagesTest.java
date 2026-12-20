package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The Anthropic Messages InvokeModel body and its translation to and from Converse.
 */
class AnthropicMessagesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MODEL_ID = "us.anthropic.claude-sonnet-4-5-20250929-v1:0";

    @Test
    void toConverseRequest_mapsMessagesSystemAndInferenceParameters() {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 256,
                 "system": "Be brief.", "temperature": 0.2, "top_p": 0.9,
                 "stop_sequences": ["END"],
                 "messages": [
                   {"role": "user", "content": "hi"},
                   {"role": "assistant", "content": [{"type": "text", "text": "hello"}]},
                   {"role": "user", "content": [{"type": "text", "text": "again"}]}]}
                """));

        assertEquals(json("""
                {"messages": [
                   {"role": "user", "content": [{"text": "hi"}]},
                   {"role": "assistant", "content": [{"text": "hello"}]},
                   {"role": "user", "content": [{"text": "again"}]}],
                 "system": [{"text": "Be brief."}],
                 "inferenceConfig": {"maxTokens": 256, "temperature": 0.2, "topP": 0.9, "stopSequences": ["END"]}}
                """), converse);
    }

    @Test
    void toConverseRequest_joinsTextSystemBlocksIntoSystemBlocks() {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10,
                 "system": [{"type": "text", "text": "One."}, {"type": "text", "text": "Two."}],
                 "messages": [{"role": "user", "content": "hi"}]}
                """));

        assertEquals(json("[{\"text\": \"One.\"}, {\"text\": \"Two.\"}]"), converse.get("system"));
    }

    @Test
    void toConverseRequest_putsModelSpecificFieldsInAdditionalModelRequestFields() {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "top_k": 40,
                 "anthropic_beta": ["interleaved-thinking-2025-05-14"],
                 "thinking": {"type": "enabled", "budget_tokens": 1024},
                 "messages": [{"role": "user", "content": "hi"}]}
                """));

        assertEquals(json("""
                {"top_k": 40, "anthropic_beta": ["interleaved-thinking-2025-05-14"],
                 "thinking": {"type": "enabled", "budget_tokens": 1024}}
                """), converse.get("additionalModelRequestFields"));
        assertFalse(converse.has("anthropic_version"));
    }

    @Test
    void toConverseRequest_mapsToolsToolUseAndToolResults() {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10,
                 "tools": [{"name": "get_weather", "description": "Weather by city",
                            "input_schema": {"type": "object", "properties": {"city": {"type": "string"}}}}],
                 "tool_choice": {"type": "tool", "name": "get_weather"},
                 "messages": [
                   {"role": "user", "content": "Weather in Taipei?"},
                   {"role": "assistant", "content": [
                     {"type": "tool_use", "id": "toolu_1", "name": "get_weather", "input": {"city": "Taipei"}}]},
                   {"role": "user", "content": [
                     {"type": "tool_result", "tool_use_id": "toolu_1", "content": "25C"},
                     {"type": "tool_result", "tool_use_id": "toolu_2", "is_error": true,
                      "content": [{"type": "text", "text": "timeout"}]}]}]}
                """));

        assertEquals(json("""
                {"tools": [{"toolSpec": {"name": "get_weather", "description": "Weather by city",
                    "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}}}],
                 "toolChoice": {"tool": {"name": "get_weather"}}}
                """), converse.get("toolConfig"));
        JsonNode messages = converse.get("messages");
        assertEquals(json("""
                {"toolUse": {"toolUseId": "toolu_1", "name": "get_weather", "input": {"city": "Taipei"}}}
                """), messages.path(1).path("content").path(0));
        assertEquals(json("""
                [{"toolResult": {"toolUseId": "toolu_1", "content": [{"text": "25C"}]}},
                 {"toolResult": {"toolUseId": "toolu_2", "content": [{"text": "timeout"}], "status": "error"}}]
                """), messages.path(2).path("content"));
    }

    @ParameterizedTest
    @CsvSource({
        "auto, '{\"auto\": {}}'",
        "any, '{\"any\": {}}'",
    })
    void toConverseRequest_mapsToolChoice(String type, String expected) {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10,
                 "tools": [{"name": "f", "input_schema": {"type": "object"}}],
                 "tool_choice": {"type": "%s"},
                 "messages": [{"role": "user", "content": "hi"}]}
                """.formatted(type)));

        assertEquals(json(expected), converse.path("toolConfig").get("toolChoice"));
    }

    @Test
    void toConverseRequest_mapsImagesAndThinkingHistory() {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10,
                 "messages": [
                   {"role": "user", "content": [
                     {"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": "iVBORw0K"}},
                     {"type": "text", "text": "What is this?"}]},
                   {"role": "assistant", "content": [
                     {"type": "thinking", "thinking": "Looks like a logo.", "signature": "sig"},
                     {"type": "redacted_thinking", "data": "b3BhcXVl"},
                     {"type": "text", "text": "A logo."}]},
                   {"role": "user", "content": "Sure?"}]}
                """));

        JsonNode messages = converse.get("messages");
        assertEquals(json("""
                {"image": {"format": "png", "source": {"bytes": "iVBORw0K"}}}
                """), messages.path(0).path("content").path(0));
        assertEquals(json("""
                [{"reasoningContent": {"reasoningText": {"text": "Looks like a logo.", "signature": "sig"}}},
                 {"reasoningContent": {"redactedContent": "b3BhcXVl"}},
                 {"text": "A logo."}]
                """), messages.path(1).path("content"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| anthropic_version must be bedrock-2023-05-31.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| max_tokens is required and must be a positive integer.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 0, \"messages\": []}"
                + "| max_tokens is required and must be a positive integer.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": []}"
                + "| messages is required and must be a non-empty array.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"system\", \"content\": \"hi\"}]}"
                + "| messages[0].role must be user or assistant.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": 5}]}"
                + "| messages[0].content must be a string or an array of content blocks.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"audio\"}]}]}"
                + "| messages[0].content[0].type audio is not supported.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"assistant\", \"content\": [{\"type\": \"tool_use\", \"id\": \"t\", \"name\": \"f\"}]}]}"
                + "| messages[0].content[0] tool_use needs a string id and name and an object input.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"tool_result\"}]}]}"
                + "| messages[0].content[0] tool_result needs a string tool_use_id.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"image\", \"source\": {\"type\": \"url\", \"url\": \"https://example.com/a.png\"}}]}]}"
                + "| messages[0].content[0] image needs a base64 source with media_type image/jpeg, image/png, image/gif or image/webp.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"system\": [{\"type\": \"image\"}], \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| system must be a string or an array of text blocks.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"temperature\": \"hot\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| temperature must be a number between 0 and 1.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"stop_sequences\": [1], \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| stop_sequences must be an array of strings.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"tools\": [{\"type\": \"bash_20241022\", \"name\": \"bash\"}], \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tools[0] must be a custom tool with a string name and an object input_schema.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"tool_choice\": {\"type\": \"none\"}, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tool_choice.type must be auto, any or tool; none is not supported by the cli backend.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": \"\"}]}"
                + "| messages[0].content must not be empty.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}, {\"role\": \"assistant\", \"content\": \"\"}, {\"role\": \"user\", \"content\": \"again\"}]}"
                + "| messages[1].content must not be empty.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"text\", \"text\": \"\"}]}]}"
                + "| messages[0].content[0] text must not be empty.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"tool_result\", \"tool_use_id\": \"t\", \"content\": [{\"type\": \"text\", \"text\": \"\"}]}]}]}"
                + "| messages[0].content[0].content[0] text must not be empty.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"system\": [{\"type\": \"text\", \"text\": \"\"}], \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| system[0] text must not be empty.",
        "{\"anthropic_version\": \"\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| anthropic_version must be bedrock-2023-05-31.",
        "{\"anthropic_version\": \"bedrock-2024-01-01\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| anthropic_version must be bedrock-2023-05-31.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"image\", \"source\": {\"type\": \"base64\", \"media_type\": \"image/png\", \"data\": \"not base64!\"}}]}]}"
                + "| messages[0].content[0] image source.data must be non-empty base64.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"image\", \"source\": {\"type\": \"base64\", \"media_type\": \"image/png\", \"data\": \"\"}}]}]}"
                + "| messages[0].content[0] image source.data must be non-empty base64.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"image\", \"source\": {\"type\": \"base64\", \"media_type\": \"image/png\", \"data\": \"AA=A\"}}]}]}"
                + "| messages[0].content[0] image source.data must be non-empty base64.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"tool_result\", \"tool_use_id\": \"t\", \"content\": [{\"type\": \"image\", \"source\": {\"type\": \"base64\", \"media_type\": \"image/png\", \"data\": \"%%%%\"}}]}]}]}"
                + "| messages[0].content[0].content[0] image source.data must be non-empty base64.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"tool_choice\": {\"type\": \"auto\"}, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tool_choice requires at least one tool in tools.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"tools\": [], \"tool_choice\": {\"type\": \"any\"}, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tool_choice requires at least one tool in tools.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"tools\": {}, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tools must be an array.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": []}]}"
                + "| messages[0].content must not be empty.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}, {\"role\": \"assistant\", \"content\": []}, {\"role\": \"user\", \"content\": \"again\"}]}"
                + "| messages[1].content must not be empty.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"tool_result\", \"tool_use_id\": \"t\"}]}]}"
                + "| messages[0].content[0] tool_result needs content.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"tool_result\", \"tool_use_id\": \"t\", \"content\": []}]}]}"
                + "| messages[0].content[0] tool_result needs content.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"tool_result\", \"tool_use_id\": \"t\", \"content\": \"\"}]}]}"
                + "| messages[0].content[0] tool_result needs content.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"temperature\": 1.5, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| temperature must be a number between 0 and 1.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"top_p\": -0.1, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| top_p must be a number between 0 and 1.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"top_k\": 501, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| top_k must be an integer between 0 and 500.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"top_k\": 1.5, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| top_k must be an integer between 0 and 500.",
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"max_tokens\": 10, \"messages\": {}}"
                + "| messages is required and must be a non-empty array.",
    })
    void toConverseRequest_rejectsAMalformedBody(String body, String message) {
        AwsException error = assertThrows(AwsException.class,
                () -> AnthropicMessages.toConverseRequest(MAPPER, body(body)));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(message, error.getMessage());
    }

    @Test
    void toConverseRequest_keepsWhitespaceOnlyText() {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10,
                 "system": [{"type": "text", "text": " "}],
                 "messages": [{"role": "user", "content": " "},
                              {"role": "assistant", "content": [{"type": "text", "text": "\\n"}]},
                              {"role": "user", "content": "hi"}]}
                """));

        assertEquals(" ", converse.path("messages").path(0).path("content").path(0).path("text").stringValue());
        assertEquals("\n", converse.path("messages").path(1).path("content").path(0).path("text").stringValue());
        assertEquals(" ", converse.path("system").path(0).path("text").stringValue());
    }

    @Test
    void toConverseRequest_omitsToolConfigForAnEmptyToolList() {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "tools": [],
                 "messages": [{"role": "user", "content": "hi"}]}
                """));

        assertFalse(converse.has("toolConfig"));
    }

    @Test
    void toConverseRequest_acceptsTheBoundsOfTheSamplingRanges() {
        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10,
                 "temperature": 1, "top_p": 0, "top_k": 500,
                 "messages": [{"role": "user", "content": "hi"}]}
                """));

        assertEquals(1, converse.path("inferenceConfig").path("temperature").intValue());
        assertEquals(500, converse.path("additionalModelRequestFields").path("top_k").intValue());
    }

    @Test
    void toInvokeModelResponse_buildsAMessagesResponse() {
        ObjectNode response = AnthropicMessages.toInvokeModelResponse(MAPPER, MODEL_ID, body("""
                {"output": {"message": {"role": "assistant", "content": [
                   {"reasoningContent": {"reasoningText": {"text": "hmm", "signature": "sig"}}},
                   {"text": "Calling the tool."},
                   {"toolUse": {"toolUseId": "toolu_1", "name": "get_weather", "input": {"city": "Taipei"}}}]}},
                 "stopReason": "tool_use",
                 "usage": {"inputTokens": 12, "outputTokens": 7, "totalTokens": 19, "cacheReadInputTokens": 4},
                 "metrics": {"latencyMs": 5}}
                """));

        assertThat(response.path("id").stringValue(), startsWith("msg_bdrk_"));
        response.remove("id");
        assertEquals(json("""
                {"type": "message", "role": "assistant", "model": "%s",
                 "content": [
                   {"type": "thinking", "thinking": "hmm", "signature": "sig"},
                   {"type": "text", "text": "Calling the tool."},
                   {"type": "tool_use", "id": "toolu_1", "name": "get_weather", "input": {"city": "Taipei"}}],
                 "stop_reason": "tool_use", "stop_sequence": null,
                 "usage": {"input_tokens": 12, "output_tokens": 7,
                           "cache_creation_input_tokens": 0, "cache_read_input_tokens": 4}}
                """.formatted(MODEL_ID)), json(response.toString()));
    }

    @Test
    void toInvokeModelResponse_reportsTheStopSequenceAndRedactedThinking() {
        ObjectNode response = AnthropicMessages.toInvokeModelResponse(MAPPER, MODEL_ID, body("""
                {"output": {"message": {"role": "assistant", "content": [
                   {"reasoningContent": {"redactedContent": "b3BhcXVl"}}, {"text": "1, 2, 3"}]}},
                 "stopReason": "stop_sequence",
                 "additionalModelResponseFields": {"stop_sequence": "4"},
                 "usage": {"inputTokens": 1, "outputTokens": 2, "totalTokens": 3}}
                """));

        assertEquals("stop_sequence", response.path("stop_reason").stringValue());
        assertEquals("4", response.path("stop_sequence").stringValue());
        assertEquals(json("{\"type\": \"redacted_thinking\", \"data\": \"b3BhcXVl\"}"),
                response.path("content").path(0));
    }

    @ParameterizedTest
    @CsvSource({
        "end_turn, end_turn",
        "tool_use, tool_use",
        "max_tokens, max_tokens",
        "stop_sequence, stop_sequence",
        "model_context_window_exceeded, model_context_window_exceeded",
        "content_filtered, refusal",
        "guardrail_intervened, refusal",
        "malformed_model_output, end_turn",
        "malformed_tool_use, end_turn",
    })
    void stopReason_mapsEachConverseStopReason(String converse, String anthropic) {
        assertEquals(anthropic, AnthropicMessages.stopReason(converse));
    }

    @Test
    void toConverseRequest_doesNotCopyLargeStrings() {
        ObjectNode body = body("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10,
                 "messages": [{"role": "user", "content": [
                   {"type": "image", "source": {"type": "base64", "media_type": "image/jpeg", "data": "AAAA"}}]}]}
                """);
        JsonNode data = body.path("messages").path(0).path("content").path(0).path("source").get("data");

        ObjectNode converse = AnthropicMessages.toConverseRequest(MAPPER, body);

        assertSame(data, converse.path("messages").path(0).path("content").path(0)
                .path("image").path("source").get("bytes"));
    }

    private static ObjectNode body(String json) {
        return assertInstanceOf(ObjectNode.class, json(json));
    }

    private static JsonNode json(String json) {
        return MAPPER.readTree(json);
    }
}
