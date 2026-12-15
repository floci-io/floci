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
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The OpenAI Chat Completions InvokeModel body of {@code openai.*} models and its translation to
 * and from Converse.
 */
class OpenAiChatCompletionsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MODEL_ID = "openai.gpt-oss-20b-1:0";

    @Test
    void toConverseRequest_mapsMessagesSystemAndInferenceParameters() {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"model": "openai.gpt-oss-20b-1:0", "stream": false,
                 "messages": [
                   {"role": "system", "content": "You are helpful."},
                   {"role": "developer", "content": [{"type": "text", "text": "Answer in English."}]},
                   {"role": "user", "content": "hi"},
                   {"role": "assistant", "content": "Hello! How can I help?"},
                   {"role": "user", "content": [{"type": "text", "text": "Weather?"}]}],
                 "max_completion_tokens": 150, "temperature": 0.7, "top_p": 0.9, "stop": "END"}
                """), false);

        assertEquals(json("""
                {"messages": [
                   {"role": "user", "content": [{"text": "hi"}]},
                   {"role": "assistant", "content": [{"text": "Hello! How can I help?"}]},
                   {"role": "user", "content": [{"text": "Weather?"}]}],
                 "system": [{"text": "You are helpful."}, {"text": "Answer in English."}],
                 "inferenceConfig": {"maxTokens": 150, "temperature": 0.7, "topP": 0.9, "stopSequences": ["END"]}}
                """), converse);
    }

    @Test
    void toConverseRequest_prefersMaxCompletionTokensOverMaxTokens() {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"messages": [{"role": "user", "content": "hi"}], "max_tokens": 10, "max_completion_tokens": 20}
                """), false);

        assertEquals(20, converse.path("inferenceConfig").path("maxTokens").intValue());
    }

    @Test
    void toConverseRequest_putsOtherFieldsInAdditionalModelRequestFields() {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"messages": [{"role": "user", "content": "hi"}], "n": 1,
                 "reasoning_effort": "low", "seed": 7}
                """), false);

        assertEquals(json("{\"reasoning_effort\": \"low\", \"seed\": 7}"),
                converse.get("additionalModelRequestFields"));
    }

    @Test
    void toConverseRequest_mapsToolCallsAndJoinsToolResultsIntoOneUserMessage() {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"tools": [{"type": "function", "function": {"name": "get_weather", "description": "Weather by city",
                    "parameters": {"type": "object", "properties": {"city": {"type": "string"}}}}},
                           {"type": "function", "function": {"name": "get_time"}}],
                 "tool_choice": "required",
                 "messages": [
                   {"role": "user", "content": "Weather and time in Taipei?"},
                   {"role": "assistant", "content": null, "tool_calls": [
                     {"id": "call_1", "type": "function", "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"Taipei\\"}"}},
                     {"id": "call_2", "type": "function", "function": {"name": "get_time", "arguments": "{}"}}]},
                   {"role": "tool", "tool_call_id": "call_1", "content": "25C"},
                   {"role": "tool", "tool_call_id": "call_2", "content": [{"type": "text", "text": "10:00"}]}]}
                """), false);

        assertEquals(json("""
                {"tools": [
                   {"toolSpec": {"name": "get_weather", "description": "Weather by city",
                      "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}}},
                   {"toolSpec": {"name": "get_time", "inputSchema": {"json": {"type": "object", "properties": {}}}}}],
                 "toolChoice": {"any": {}}}
                """), converse.get("toolConfig"));
        assertEquals(json("""
                [{"role": "user", "content": [{"text": "Weather and time in Taipei?"}]},
                 {"role": "assistant", "content": [
                   {"toolUse": {"toolUseId": "call_1", "name": "get_weather", "input": {"city": "Taipei"}}},
                   {"toolUse": {"toolUseId": "call_2", "name": "get_time", "input": {}}}]},
                 {"role": "user", "content": [
                   {"toolResult": {"toolUseId": "call_1", "content": [{"text": "25C"}]}},
                   {"toolResult": {"toolUseId": "call_2", "content": [{"text": "10:00"}]}}]}]
                """), converse.get("messages"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'\"auto\"' | '{\"auto\": {}}'",
        "'{\"type\": \"function\", \"function\": {\"name\": \"f\"}}' | '{\"tool\": {\"name\": \"f\"}}'",
    })
    void toConverseRequest_mapsToolChoice(String toolChoice, String expected) {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"tools": [{"type": "function", "function": {"name": "f"}}], "tool_choice": %s,
                 "messages": [{"role": "user", "content": "hi"}]}
                """.formatted(toolChoice)), false);

        assertEquals(json(expected), converse.path("toolConfig").get("toolChoice"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"anthropic_version\": \"bedrock-2023-05-31\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| The model openai.gpt-oss-20b-1:0 takes an OpenAI Chat Completions body; remove anthropic_version.",
        "{\"model\": \"openai.gpt-oss-120b-1:0\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| model in the request body must match the model ID in the request path.",
        "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| stream must be false or omitted for InvokeModel.",
        "{\"n\": 2, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| n must be 1.",
        "{\"messages\": []}"
                + "| messages is required and must be a non-empty array.",
        "{\"messages\": [{\"role\": \"system\", \"content\": \"only a system prompt\"}]}"
                + "| messages must contain at least one user message.",
        "{\"messages\": [{\"role\": \"function\", \"content\": \"hi\"}]}"
                + "| messages[0].role must be system, developer, user, assistant or tool.",
        "{\"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"image_url\", \"image_url\": {\"url\": \"data:image/png;base64,AA\"}}]}]}"
                + "| messages[0].content[0] must be a text part: OpenAI models on Bedrock take text input only.",
        "{\"messages\": [{\"role\": \"user\", \"content\": 5}]}"
                + "| messages[0].content must be a string or an array of text parts.",
        "{\"messages\": [{\"role\": \"tool\", \"content\": \"25C\"}]}"
                + "| messages[0].tool_call_id is required.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"id\": \"c\", \"type\": \"function\", \"function\": {\"name\": \"f\", \"arguments\": \"[1]\"}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0].function.arguments must be a JSON object string.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"type\": \"function\", \"function\": {\"name\": \"f\"}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0] must be a function call with a string id and function.name.",
        "{\"max_completion_tokens\": -1, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| max_completion_tokens must be a positive integer.",
        "{\"stop\": [\"a\", 1], \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| stop must be a string or an array of strings.",
        "{\"tools\": [{\"type\": \"function\", \"function\": {}}], \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tools[0] must be a function tool with a string function.name.",
        "{\"tool_choice\": \"none\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tool_choice must be auto, required or a function choice; none is not supported by the cli backend.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"id\": \"c\", \"type\": \"function\", \"function\": {\"name\": \"f\", \"arguments\": \"{\\\"a\\\": 1} {\\\"b\\\": 2}\"}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0].function.arguments must be a JSON object string.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"id\": \"c\", \"type\": \"function\", \"function\": {\"name\": \"f\", \"arguments\": \"{\\\"a\\\": 1} garbage\"}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0].function.arguments must be a JSON object string.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"id\": \"c\", \"type\": \"function\", \"function\": {\"name\": \"f\"}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0].function.arguments must be a JSON object string.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"id\": \"c\", \"type\": \"function\", \"function\": {\"name\": \"f\", \"arguments\": \"\"}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0].function.arguments must be a JSON object string.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"id\": \"c\", \"type\": \"function\", \"function\": {\"name\": \"f\", \"arguments\": null}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0].function.arguments must be a JSON object string.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"id\": \"c\", \"type\": \"function\", \"function\": {\"name\": \"f\", \"arguments\": 5}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0].function.arguments must be a JSON object string.",
        "{\"messages\": [{\"role\": \"assistant\", \"tool_calls\": [{\"id\": \"c\", \"type\": \"function\", \"function\": {\"name\": \"f\", \"arguments\": {\"a\": 1}}}]}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[0].tool_calls[0].function.arguments must be a JSON object string.",
        "{\"tool_choice\": \"auto\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tool_choice requires at least one tool in tools.",
        "{\"tools\": [], \"tool_choice\": \"required\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tool_choice requires at least one tool in tools.",
        "{\"tools\": {}, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| tools must be an array.",
        "{\"messages\": {}}"
                + "| messages is required and must be a non-empty array.",
        "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}, {\"role\": \"assistant\", \"content\": \"\"}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[1] needs content or tool_calls.",
        "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}, {\"role\": \"assistant\", \"content\": null, \"tool_calls\": []}, {\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| messages[1] needs content or tool_calls.",
        "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}, {\"role\": \"user\", \"content\": []}]}"
                + "| messages[1].content must not be empty.",
        "{\"messages\": [{\"role\": \"tool\", \"tool_call_id\": \"c\", \"content\": []}]}"
                + "| messages[0].content must not be empty.",
        "{\"temperature\": 2.5, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| temperature must be a number between 0 and 2.",
        "{\"temperature\": -1, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| temperature must be a number between 0 and 2.",
        "{\"top_p\": 1.5, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"
                + "| top_p must be a number between 0 and 1.",
    })
    void toConverseRequest_rejectsAMalformedBody(String body, String message) {
        AwsException error = assertThrows(AwsException.class,
                () -> OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body(body), false));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(message, error.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}",
        "{\"stream\": null, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}",
        "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}",
    })
    void toConverseRequest_acceptsStreamTrueOrOmittedForInvokeModelWithResponseStream(String body) {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body(body), true);

        assertEquals(json("{\"messages\": [{\"role\": \"user\", \"content\": [{\"text\": \"hi\"}]}]}"), converse);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "false | stream must be true or omitted for InvokeModelWithResponseStream.",
        "\"yes\" | stream must be true or omitted for InvokeModelWithResponseStream.",
    })
    void toConverseRequest_rejectsAStreamThatIsNotTrueForInvokeModelWithResponseStream(String stream, String message) {
        AwsException error = assertThrows(AwsException.class, () -> OpenAiChatCompletions.toConverseRequest(MAPPER,
                MODEL_ID, body("{\"stream\": " + stream + ", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"),
                true));

        assertEquals(400, error.getHttpStatus());
        assertEquals(message, error.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "true | stream_options must be an object.",
        "{\"include_usage\": \"yes\"} | stream_options.include_usage must be a boolean.",
    })
    void toConverseRequest_rejectsMalformedStreamOptions(String streamOptions, String message) {
        AwsException error = assertThrows(AwsException.class, () -> OpenAiChatCompletions.toConverseRequest(MAPPER,
                MODEL_ID, body("{\"stream_options\": " + streamOptions
                        + ", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}"), true));

        assertEquals(400, error.getHttpStatus());
        assertEquals(message, error.getMessage());
    }

    @Test
    void toConverseRequest_keepsStreamOptionsAwayFromTheCommand() {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"stream": true, "stream_options": {"include_usage": true},
                 "messages": [{"role": "user", "content": "hi"}]}
                """), true);

        assertFalse(converse.has("additionalModelRequestFields"));
    }

    @Test
    void includeUsage_readsStreamOptions() {
        assertTrue(OpenAiChatCompletions.includeUsage(body("{\"stream_options\": {\"include_usage\": true}}")));
        assertFalse(OpenAiChatCompletions.includeUsage(body("{\"stream_options\": {\"include_usage\": false}}")));
        assertFalse(OpenAiChatCompletions.includeUsage(body("{}")));
    }

    @Test
    void toConverseRequest_omitsToolConfigForAnEmptyToolList() {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"tools": [], "messages": [{"role": "user", "content": "hi"}]}
                """), false);

        assertFalse(converse.has("toolConfig"));
    }

    @Test
    void toConverseRequest_acceptsTheBoundsOfTheSamplingRanges() {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"temperature": 2, "top_p": 1, "messages": [{"role": "user", "content": "hi"}]}
                """), false);

        assertEquals(2, converse.path("inferenceConfig").path("temperature").intValue());
        assertEquals(1, converse.path("inferenceConfig").path("topP").intValue());
    }

    @Test
    void toConverseRequest_keepsAnAssistantTurnWithOnlyToolCalls() {
        ObjectNode converse = OpenAiChatCompletions.toConverseRequest(MAPPER, MODEL_ID, body("""
                {"messages": [
                   {"role": "user", "content": "Weather?"},
                   {"role": "assistant", "content": "", "tool_calls": [
                     {"id": "call_1", "type": "function", "function": {"name": "get_weather", "arguments": "{}"}}]},
                   {"role": "tool", "tool_call_id": "call_1", "content": "25C"}]}
                """), false);

        assertEquals(json("""
                [{"toolUse": {"toolUseId": "call_1", "name": "get_weather", "input": {}}}]
                """), converse.path("messages").path(1).path("content"));
    }

    @Test
    void toInvokeModelResponse_buildsAChatCompletion() {
        ObjectNode response = OpenAiChatCompletions.toInvokeModelResponse(MAPPER, MODEL_ID, body("""
                {"output": {"message": {"role": "assistant", "content": [
                   {"reasoningContent": {"reasoningText": {"text": "Think first."}}},
                   {"text": "Hello"}]}},
                 "stopReason": "end_turn",
                 "usage": {"inputTokens": 12, "outputTokens": 7, "totalTokens": 19},
                 "metrics": {"latencyMs": 5}}
                """));

        assertThat(response.path("id").stringValue(), startsWith("chatcmpl-"));
        assertThat(response.path("created").longValue(), greaterThan(0L));
        response.remove("id");
        response.remove("created");
        assertEquals(json("""
                {"object": "chat.completion", "model": "%s",
                 "choices": [{"index": 0,
                   "message": {"role": "assistant", "content": "<reasoning>Think first.</reasoning>Hello"},
                   "finish_reason": "stop"}],
                 "usage": {"prompt_tokens": 12, "completion_tokens": 7, "total_tokens": 19}}
                """.formatted(MODEL_ID)), json(response.toString()));
    }

    @Test
    void toInvokeModelResponse_returnsToolCallsWithNullContent() {
        ObjectNode response = OpenAiChatCompletions.toInvokeModelResponse(MAPPER, MODEL_ID, body("""
                {"output": {"message": {"role": "assistant", "content": [
                   {"toolUse": {"toolUseId": "call_1", "name": "get_weather", "input": {"city": "Taipei"}}}]}},
                 "stopReason": "tool_use",
                 "usage": {"inputTokens": 1, "outputTokens": 2, "totalTokens": 3}}
                """));

        JsonNode choice = response.path("choices").path(0);
        assertEquals("tool_calls", choice.path("finish_reason").stringValue());
        assertTrue(choice.path("message").get("content").isNull());
        assertEquals(json("""
                [{"id": "call_1", "type": "function",
                  "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"Taipei\\"}"}}]
                """), choice.path("message").get("tool_calls"));
    }

    @ParameterizedTest
    @CsvSource({
        "end_turn, stop",
        "stop_sequence, stop",
        "tool_use, tool_calls",
        "max_tokens, length",
        "model_context_window_exceeded, length",
        "content_filtered, content_filter",
        "guardrail_intervened, content_filter",
        "malformed_model_output, stop",
        "malformed_tool_use, stop",
    })
    void finishReason_mapsEachConverseStopReason(String converse, String openAi) {
        assertEquals(openAi, OpenAiChatCompletions.finishReason(converse));
    }

    private static ObjectNode body(String json) {
        return assertInstanceOf(ObjectNode.class, json(json));
    }

    private static JsonNode json(String json) {
        return MAPPER.readTree(json);
    }
}
