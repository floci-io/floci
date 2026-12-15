package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The OpenAI {@code chat.completion.chunk} objects that InvokeModelWithResponseStream returns for
 * the ConverseStream events of a cli command, written through {@link CliStreamWriter}.
 */
class OpenAiChatCompletionsStreamTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MODEL_ID = "openai.gpt-oss-20b-1:0";

    @Test
    void text_becomesContentDeltasEndedByAFinishChunk() {
        List<JsonNode> chunks = translate(false,
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"Hel\"}}}",
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"lo\"}}}",
                "{\"messageStop\":{\"stopReason\":\"end_turn\"}}",
                "{\"metadata\":{\"usage\":{\"inputTokens\":3,\"outputTokens\":5}}}");

        assertEquals(4, chunks.size());
        String id = chunks.get(0).path("id").stringValue();
        assertThat(id, startsWith("chatcmpl-"));
        for (JsonNode chunk : chunks) {
            assertEquals(id, chunk.path("id").stringValue());
            assertEquals("chat.completion.chunk", chunk.path("object").stringValue());
            assertEquals(MODEL_ID, chunk.path("model").stringValue());
            assertTrue(chunk.path("created").isIntegralNumber());
        }
        assertEquals(json("""
                [{"index": 0, "delta": {"role": "assistant", "content": ""}, "finish_reason": null}]
                """), chunks.get(0).path("choices"));
        assertEquals(json("""
                [{"index": 0, "delta": {"content": "Hel"}, "finish_reason": null}]
                """), chunks.get(1).path("choices"));
        assertEquals(json("""
                [{"index": 0, "delta": {}, "finish_reason": "stop"}]
                """), chunks.get(3).path("choices"));
    }

    @Test
    void theLastChunk_carriesTheInvocationMetrics() {
        List<JsonNode> chunks = translate(false,
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}",
                "{\"messageStop\":{\"stopReason\":\"end_turn\"}}",
                "{\"metadata\":{\"usage\":{\"inputTokens\":3,\"outputTokens\":5}}}");

        JsonNode metrics = chunks.get(chunks.size() - 1).path("amazon-bedrock-invocationMetrics");
        assertEquals(3, metrics.path("inputTokenCount").intValue());
        assertEquals(5, metrics.path("outputTokenCount").intValue());
        assertTrue(metrics.path("invocationLatency").isIntegralNumber());
        assertTrue(metrics.path("firstByteLatency").isIntegralNumber());
        assertFalse(chunks.get(0).has("amazon-bedrock-invocationMetrics"));
    }

    @Test
    void includeUsage_addsAUsageChunkWithNoChoicesAtTheEnd() {
        List<JsonNode> chunks = translate(true,
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}",
                "{\"messageStop\":{\"stopReason\":\"end_turn\"}}",
                "{\"metadata\":{\"usage\":{\"inputTokens\":3,\"outputTokens\":5}}}");

        JsonNode finish = chunks.get(chunks.size() - 2);
        JsonNode usage = chunks.get(chunks.size() - 1);
        assertEquals("stop", finish.path("choices").path(0).path("finish_reason").stringValue());
        assertFalse(finish.has("amazon-bedrock-invocationMetrics"));
        assertTrue(usage.path("choices").isArray() && usage.path("choices").isEmpty());
        assertEquals(json("{\"prompt_tokens\": 3, \"completion_tokens\": 5, \"total_tokens\": 8}"), usage.path("usage"));
        assertEquals(5, usage.path("amazon-bedrock-invocationMetrics").path("outputTokenCount").intValue());
    }

    @Test
    void toolUse_becomesAToolCallWithArgumentFragments() {
        List<JsonNode> chunks = translate(false,
                "{\"contentBlockStart\":{\"contentBlockIndex\":0,\"start\":{\"toolUse\":"
                        + "{\"toolUseId\":\"t-1\",\"name\":\"get_weather\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"toolUse\":{\"input\":\"{\\\"city\\\":\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"toolUse\":{\"input\":\"\\\"Paris\\\"}\"}}}}",
                "{\"contentBlockStart\":{\"contentBlockIndex\":1,\"start\":{\"toolUse\":"
                        + "{\"toolUseId\":\"t-2\",\"name\":\"get_time\"}}}}",
                "{\"messageStop\":{\"stopReason\":\"tool_use\"}}");

        assertEquals(json("""
                {"tool_calls": [{"index": 0, "id": "t-1", "type": "function",
                                 "function": {"name": "get_weather", "arguments": ""}}]}
                """), delta(chunks.get(1)));
        assertEquals(json("""
                {"tool_calls": [{"index": 0, "function": {"arguments": "{\\"city\\":"}}]}
                """), delta(chunks.get(2)));
        assertEquals(1, delta(chunks.get(4)).path("tool_calls").path(0).path("index").intValue());
        assertEquals("tool_calls", chunks.get(chunks.size() - 1).path("choices").path(0).path("finish_reason").stringValue());
    }

    @Test
    void aToolCallWithoutArguments_getsAnEmptyObjectBeforeItsBlockStops() {
        List<JsonNode> chunks = translate(false,
                "{\"contentBlockStart\":{\"contentBlockIndex\":0,\"start\":{\"toolUse\":"
                        + "{\"toolUseId\":\"t-1\",\"name\":\"get_time\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"toolUse\":{\"input\":\"\"}}}}",
                "{\"contentBlockStop\":{\"contentBlockIndex\":0}}",
                "{\"contentBlockStart\":{\"contentBlockIndex\":1,\"start\":{\"toolUse\":"
                        + "{\"toolUseId\":\"t-2\",\"name\":\"get_weather\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":1,\"delta\":{\"toolUse\":{\"input\":\"{}\"}}}}",
                "{\"messageStop\":{\"stopReason\":\"tool_use\"}}");

        assertEquals(List.of("", "", "{}"), arguments(chunks, 0));
        assertEquals(List.of("", "{}"), arguments(chunks, 1));
    }

    @Test
    void includeUsage_givesEveryChunkButTheLastANullUsage() {
        List<JsonNode> chunks = translate(true,
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}",
                "{\"messageStop\":{\"stopReason\":\"end_turn\"}}");

        for (JsonNode chunk : chunks.subList(0, chunks.size() - 1)) {
            assertTrue(chunk.has("usage") && chunk.get("usage").isNull(), chunk.toString());
        }
        assertTrue(chunks.get(chunks.size() - 1).path("usage").isObject());
        assertFalse(translate(false, "{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}").get(0).has("usage"));
    }

    @Test
    void reasoning_comesFirstInTheContentInsideReasoningTags() {
        List<JsonNode> chunks = translate(false,
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"text\":\"Let me \"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"text\":\"think.\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"signature\":\"sig\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":1,\"delta\":{\"text\":\"Answer\"}}}");

        assertEquals("<reasoning>Let me think.</reasoning>Answer", content(chunks));
    }

    @Test
    void reasoningWithoutText_isClosedBeforeTheFinishChunk() {
        List<JsonNode> chunks = translate(false,
                "{\"contentBlockDelta\":{\"delta\":{\"reasoningContent\":{\"text\":\"Hmm.\"}}}}");

        assertEquals("<reasoning>Hmm.</reasoning>", content(chunks));
        assertEquals("stop", chunks.get(chunks.size() - 1).path("choices").path(0).path("finish_reason").stringValue());
    }

    @ParameterizedTest
    @CsvSource({
        "max_tokens, length",
        "content_filtered, content_filter",
        "stop_sequence, stop",
    })
    void finishChunk_mapsTheStopReasonAsInvokeModelDoes(String converse, String openAi) {
        List<JsonNode> chunks = translate(false,
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}",
                "{\"messageStop\":{\"stopReason\":\"" + converse + "\"}}");

        assertEquals(openAi, chunks.get(chunks.size() - 1).path("choices").path(0).path("finish_reason").stringValue());
    }

    @Test
    void aToolUseDeltaWithoutAStart_isAProtocolError() {
        CliStreamWriter writer = writer(new ByteArrayOutputStream(), false);

        assertThrows(CliProtocol.ProtocolException.class, () -> InvokeModelStreamEvents.write(writer,
                "{\"contentBlockDelta\":{\"delta\":{\"toolUse\":{\"input\":\"{}\"}}}}"));
    }

    @Test
    void anExceptionAfterContent_isForwardedAsTheSameStreamException() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CliStreamWriter writer = writer(out, false);
        InvokeModelStreamEvents.write(writer, "{\"contentBlockDelta\":{\"delta\":{\"text\":\"partial\"}}}");

        writer.writeException("modelStreamErrorException", "The cli command exited with code 1.", "crashed");

        List<InvokeModelStreamEvents.Event> events = InvokeModelStreamEvents.decode(out.toByteArray());
        InvokeModelStreamEvents.Event last = events.get(events.size() - 1);
        assertTrue(last.exception());
        assertEquals("modelStreamErrorException", last.type());
        assertEquals("crashed", last.body().path("stderr").stringValue());
    }

    private static List<JsonNode> translate(boolean includeUsage, String... lines) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CliStreamWriter writer = writer(out, includeUsage);
        InvokeModelStreamEvents.write(writer, lines);
        writer.finish();
        return InvokeModelStreamEvents.chunks(out.toByteArray());
    }

    private static CliStreamWriter writer(ByteArrayOutputStream out, boolean includeUsage) {
        long start = System.nanoTime();
        return new CliStreamWriter(MAPPER, new OpenAiChatCompletionsStream(MAPPER, out, MODEL_ID, includeUsage, start),
                start);
    }

    /** The {@code function.arguments} of every tool call chunk for the tool call at {@code index}. */
    private static List<String> arguments(List<JsonNode> chunks, int index) {
        return chunks.stream().map(chunk -> delta(chunk).path("tool_calls").path(0))
                .filter(call -> call.path("index").isIntegralNumber() && call.path("index").intValue() == index)
                .map(call -> call.path("function").path("arguments").stringValue())
                .toList();
    }

    private static JsonNode delta(JsonNode chunk) {
        return chunk.path("choices").path(0).path("delta");
    }

    private static String content(List<JsonNode> chunks) {
        return chunks.stream().map(chunk -> delta(chunk).path("content").stringValue(""))
                .collect(Collectors.joining());
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
