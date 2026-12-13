package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Anthropic Claude Messages stream events that InvokeModelWithResponseStream returns for the
 * ConverseStream events of a cli command, written through {@link CliStreamWriter}.
 */
class AnthropicMessagesStreamTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MODEL_ID = "anthropic.claude-3-haiku-20240307-v1:0";

    @Test
    void text_becomesATextBlockBetweenMessageStartAndMessageStop() {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"Hel\"}}}",
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"lo\"}}}",
                "{\"messageStop\":{\"stopReason\":\"end_turn\"}}",
                "{\"metadata\":{\"usage\":{\"inputTokens\":3,\"outputTokens\":5,\"cacheReadInputTokens\":2}}}");

        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_delta", "content_block_delta", "content_block_stop", "message_delta", "message_stop"));
        JsonNode message = chunks.get(0).path("message");
        assertThat(message.path("id").stringValue(), startsWith("msg_bdrk_"));
        assertEquals(json("""
                {"type": "message", "role": "assistant", "model": "%s", "content": [],
                 "stop_reason": null, "stop_sequence": null, "usage": {"input_tokens": 0, "output_tokens": 0}}
                """.formatted(MODEL_ID)), without(message, "id"));
        assertEquals(json("""
                {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}}
                """), chunks.get(1));
        assertEquals(json("""
                {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "Hel"}}
                """), chunks.get(2));
        assertEquals(json("{\"type\": \"content_block_stop\", \"index\": 0}"), chunks.get(4));
        assertEquals(json("""
                {"type": "message_delta", "delta": {"stop_reason": "end_turn", "stop_sequence": null},
                 "usage": {"input_tokens": 3, "output_tokens": 5, "cache_creation_input_tokens": 0,
                           "cache_read_input_tokens": 2}}
                """), chunks.get(5));
    }

    @Test
    void messageStop_carriesTheInvocationMetrics() {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}",
                "{\"messageStop\":{\"stopReason\":\"end_turn\"}}",
                "{\"metadata\":{\"usage\":{\"inputTokens\":3,\"outputTokens\":5}}}");

        JsonNode stop = chunks.get(chunks.size() - 1);
        assertEquals("message_stop", stop.path("type").stringValue());
        JsonNode metrics = stop.path("amazon-bedrock-invocationMetrics");
        assertEquals(3, metrics.path("inputTokenCount").intValue());
        assertEquals(5, metrics.path("outputTokenCount").intValue());
        assertTrue(metrics.path("firstByteLatency").isIntegralNumber());
        assertThat(metrics.path("invocationLatency").longValue(),
                greaterThanOrEqualTo(metrics.path("firstByteLatency").longValue()));
    }

    @Test
    void aMinimalCommand_getsAStopReasonAndZeroUsage() {
        List<JsonNode> chunks = translate("{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}");

        JsonNode delta = chunks.get(chunks.size() - 2);
        assertEquals("end_turn", delta.path("delta").path("stop_reason").stringValue());
        assertEquals(0, delta.path("usage").path("input_tokens").intValue());
        assertEquals(0, chunks.get(chunks.size() - 1).path("amazon-bedrock-invocationMetrics")
                .path("outputTokenCount").intValue());
    }

    @Test
    void toolUse_becomesAToolUseBlockWithInputJsonDeltas() {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"text\":\"Checking.\"}}}",
                "{\"contentBlockStop\":{\"contentBlockIndex\":0}}",
                "{\"contentBlockStart\":{\"contentBlockIndex\":1,\"start\":{\"toolUse\":"
                        + "{\"toolUseId\":\"t-1\",\"name\":\"get_weather\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":1,\"delta\":{\"toolUse\":{\"input\":\"{\\\"city\\\":\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":1,\"delta\":{\"toolUse\":{\"input\":\"\\\"Paris\\\"}\"}}}}",
                "{\"messageStop\":{\"stopReason\":\"tool_use\"}}");

        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_delta", "content_block_stop", "content_block_start", "content_block_delta",
                "content_block_delta", "content_block_stop", "message_delta", "message_stop"));
        assertEquals(json("""
                {"type": "content_block_start", "index": 1,
                 "content_block": {"type": "tool_use", "id": "t-1", "name": "get_weather", "input": {}}}
                """), chunks.get(4));
        assertEquals(json("""
                {"type": "content_block_delta", "index": 1,
                 "delta": {"type": "input_json_delta", "partial_json": "{\\"city\\":"}}
                """), chunks.get(5));
        assertEquals("tool_use", chunks.get(8).path("delta").path("stop_reason").stringValue());
    }

    @Test
    void reasoning_becomesAThinkingBlockWithOneSignatureDeltaBeforeItsStop() {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"text\":\"Let me think.\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"signature\":\"ab\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"signature\":\"cd\"}}}}",
                "{\"contentBlockStop\":{\"contentBlockIndex\":0}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":1,\"delta\":{\"text\":\"Answer\"}}}");

        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_delta", "content_block_delta", "content_block_stop", "content_block_start",
                "content_block_delta", "content_block_stop", "message_delta", "message_stop"));
        assertEquals(json("""
                {"type": "content_block_start", "index": 0,
                 "content_block": {"type": "thinking", "thinking": "", "signature": ""}}
                """), chunks.get(1));
        assertEquals(json("""
                {"type": "content_block_delta", "index": 0,
                 "delta": {"type": "thinking_delta", "thinking": "Let me think."}}
                """), chunks.get(2));
        assertEquals(json("""
                {"type": "content_block_delta", "index": 0, "delta": {"type": "signature_delta", "signature": "abcd"}}
                """), chunks.get(3));
        assertEquals(1, chunks.get(5).path("index").intValue());
    }

    @Test
    void redactedReasoning_arrivesWholeInARedactedThinkingBlock() {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"delta\":{\"reasoningContent\":{\"redactedContent\":\"AQI=\"}}}}",
                "{\"contentBlockDelta\":{\"delta\":{\"reasoningContent\":{\"redactedContent\":\"Aw==\"}}}}",
                "{\"contentBlockStop\":{\"contentBlockIndex\":0}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":1,\"delta\":{\"text\":\"Answer\"}}}");

        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_stop", "content_block_start", "content_block_delta", "content_block_stop",
                "message_delta", "message_stop"));
        assertEquals(json("""
                {"type": "content_block_start", "index": 0, "content_block": {"type": "redacted_thinking", "data": "AQID"}}
                """), chunks.get(1));
    }

    @Test
    void sparseConverseBlockIndexes_becomeConsecutiveIndexes() {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"contentBlockIndex\":2,\"delta\":{\"text\":\"a\"}}}",
                "{\"contentBlockStop\":{\"contentBlockIndex\":2}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":5,\"delta\":{\"text\":\"b\"}}}");

        List<Integer> indexes = chunks.stream().filter(chunk -> chunk.has("index"))
                .map(chunk -> chunk.path("index").intValue()).toList();
        assertEquals(List.of(0, 0, 0, 1, 1, 1), indexes);
    }

    @ParameterizedTest
    @CsvSource({
        "content_filtered, refusal",
        "max_tokens, max_tokens",
        "malformed_tool_use, end_turn",
    })
    void messageDelta_mapsTheStopReasonAsInvokeModelDoes(String converse, String anthropic) {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}",
                "{\"messageStop\":{\"stopReason\":\"" + converse + "\"}}");

        assertEquals(anthropic, chunks.get(chunks.size() - 2).path("delta").path("stop_reason").stringValue());
    }

    @Test
    void aRedactedBlockTakesItsIndexWhenItIsSent_soIndexesStartInOrder() {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"redactedContent\":\"AQI=\"}}}}",
                "{\"contentBlockDelta\":{\"contentBlockIndex\":1,\"delta\":{\"text\":\"Answer\"}}}",
                "{\"contentBlockStop\":{\"contentBlockIndex\":0}}",
                "{\"contentBlockStop\":{\"contentBlockIndex\":1}}");

        List<JsonNode> starts = chunks.stream()
                .filter(chunk -> "content_block_start".equals(chunk.path("type").stringValue())).toList();
        assertEquals(2, starts.size());
        assertEquals(0, starts.get(0).path("index").intValue());
        assertEquals("text", starts.get(0).path("content_block").path("type").stringValue());
        assertEquals(1, starts.get(1).path("index").intValue());
        assertEquals("redacted_thinking", starts.get(1).path("content_block").path("type").stringValue());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"contentBlockStart\":{\"start\":{\"toolUse\":{\"toolUseId\":\"t-1\",\"name\":\"f\"}}}}"
                + "| {\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}"
                + "| cli command output: block 0 mixes tool_use and text content.",
        "{\"contentBlockDelta\":{\"delta\":{\"reasoningContent\":{\"text\":\"Hmm.\"}}}}"
                + "| {\"contentBlockDelta\":{\"delta\":{\"toolUse\":{\"input\":\"{}\"}}}}"
                + "| cli command output: block 0 mixes thinking and tool_use content.",
        "{\"contentBlockDelta\":{\"delta\":{\"reasoningContent\":{\"redactedContent\":\"AQI=\"}}}}"
                + "| {\"contentBlockDelta\":{\"delta\":{\"reasoningContent\":{\"text\":\"Hmm.\"}}}}"
                + "| cli command output: block 0 mixes redacted_thinking and thinking content.",
    })
    void aDeltaOfAnotherKindOnTheSameBlock_isAProtocolError(String first, String second, String message) {
        CliStreamWriter writer = writer(new ByteArrayOutputStream());

        CliProtocol.ProtocolException error = assertThrows(CliProtocol.ProtocolException.class,
                () -> InvokeModelStreamEvents.write(writer, first, second));

        assertEquals(message, error.getMessage());
    }

    @Test
    void messageDelta_carriesTheMatchedStopSequence() {
        List<JsonNode> chunks = translate(
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}",
                "{\"messageStop\":{\"stopReason\":\"stop_sequence\","
                        + "\"additionalModelResponseFields\":{\"stop_sequence\":\"END\"}}}");

        JsonNode delta = chunks.get(chunks.size() - 2).path("delta");
        assertEquals("stop_sequence", delta.path("stop_reason").stringValue());
        assertEquals("END", delta.path("stop_sequence").stringValue());
    }

    @Test
    void aToolUseDeltaWithoutAStart_isAProtocolError() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CliStreamWriter writer = writer(out);

        assertThrows(CliProtocol.ProtocolException.class, () -> InvokeModelStreamEvents.write(writer,
                "{\"contentBlockDelta\":{\"delta\":{\"toolUse\":{\"input\":\"{}\"}}}}"));
    }

    @Test
    void anExceptionAfterContent_isForwardedAsTheSameStreamException() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CliStreamWriter writer = writer(out);
        InvokeModelStreamEvents.write(writer, "{\"contentBlockDelta\":{\"delta\":{\"text\":\"partial\"}}}");

        writer.writeException("throttlingException", "limit");

        List<InvokeModelStreamEvents.Event> events = InvokeModelStreamEvents.decode(out.toByteArray());
        InvokeModelStreamEvents.Event last = events.get(events.size() - 1);
        assertTrue(last.exception());
        assertEquals("throttlingException", last.type());
        assertEquals("limit", last.body().path("message").stringValue());
        assertEquals("content_block_delta", events.get(events.size() - 2).body().path("type").stringValue());
    }

    private static List<JsonNode> translate(String... lines) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CliStreamWriter writer = writer(out);
        InvokeModelStreamEvents.write(writer, lines);
        writer.finish();
        return InvokeModelStreamEvents.chunks(out.toByteArray());
    }

    private static CliStreamWriter writer(ByteArrayOutputStream out) {
        long start = System.nanoTime();
        return new CliStreamWriter(MAPPER, new AnthropicMessagesStream(MAPPER, out, MODEL_ID, start), start);
    }

    private static JsonNode without(JsonNode node, String field) {
        ObjectNode copy = assertInstanceOf(ObjectNode.class, node).deepCopy();
        copy.remove(field);
        return copy;
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
