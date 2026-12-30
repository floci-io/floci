package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsEventStreamWriter;
import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A mocked {@link ApplyGuardrailService} whose guardrail blocks {@value #BLOCKED_WORD} and masks {@value #MASKED_TERM},
 * and a model answering with a fixed text, for the {@link ConverseGuardrail} and {@link InvokeModelGuard} tests.
 */
final class ConverseGuardrailFixture {

    static final String BLOCKED_WORD = "forbidden";
    static final String BLOCKED_INPUT = "Input blocked.";
    static final String BLOCKED_OUTPUT = "Output blocked.";
    static final String GUARDRAIL_ID = "gr0123456789";
    static final String MASKED_TERM = "ORDER-123";
    static final String MASK = "{OrderId}";
    static final String REGION = "us-east-1";
    /** The input tags of {@code tagSuffix} {@code abc}. */
    static final String OPEN_TAG = "<amazon-bedrock-guardrails-guardContent_abc>";
    static final String CLOSE_TAG = "</amazon-bedrock-guardrails-guardContent_abc>";
    /** The input tags of another suffix, {@code xyz}. */
    static final String OTHER_OPEN_TAG = "<amazon-bedrock-guardrails-guardContent_xyz>";
    static final String OTHER_CLOSE_TAG = "</amazon-bedrock-guardrails-guardContent_xyz>";

    final ObjectMapper mapper = JacksonConfig.jsonMapper();
    final ApplyGuardrailService guardrails = mock(ApplyGuardrailService.class);
    /** Every ApplyGuardrail request the guardrail received, in order. */
    final List<ObjectNode> evaluated = new ArrayList<>();
    /** Every request the model received, in order. */
    final List<ObjectNode> modelRequests = new ArrayList<>();
    private String answer = "A harmless answer.";

    ConverseGuardrailFixture() {
        when(guardrails.apply(eq(REGION), eq(GUARDRAIL_ID), any(), any())).thenAnswer(
                call -> wordGuardrail(call.getArgument(2), call.getArgument(3)));
    }

    String answer() {
        return answer;
    }

    void answer(String text) {
        this.answer = text;
    }

    private ObjectNode wordGuardrail(String version, ObjectNode request) {
        evaluated.add(request);
        boolean input = "INPUT".equals(request.path("source").stringValue(null));
        boolean hit = false;
        boolean masked = false;
        for (JsonNode block : request.path("content")) {
            hit |= block.path("text").path("text").stringValue("").contains(BLOCKED_WORD);
            masked |= block.path("text").path("text").stringValue("").contains(MASKED_TERM);
        }
        ObjectNode response = mapper.createObjectNode().put("action", hit || masked ? "GUARDRAIL_INTERVENED" : "NONE");
        ArrayNode outputs = response.putArray("outputs");
        if (hit) {
            String message = input ? BLOCKED_INPUT : BLOCKED_OUTPUT;
            outputs.addObject().put("text", message);
            response.put("actionReason", "Guardrail blocked.").put("blockedResponse", message);
        } else if (masked) {
            response.put("actionReason", "Guardrail masked.");
            request.path("content").forEach(block -> outputs.addObject()
                    .put("text", block.path("text").path("text").stringValue("").replace(MASKED_TERM, MASK)));
        } else {
            response.put("actionReason", "No action.");
        }
        ObjectNode assessment = response.putArray("assessments").addObject();
        if (hit) {
            assessment.putObject("wordPolicy").putArray("customWords").addObject()
                    .put("match", BLOCKED_WORD).put("action", "BLOCKED").put("detected", true);
        }
        assessment.putObject("appliedGuardrailDetails").put("guardrailId", GUARDRAIL_ID)
                .put("guardrailVersion", version);
        return response;
    }

    /** A Converse response with the current answer and usage 12 in, 7 out. */
    ObjectNode model(ObjectNode request) {
        modelRequests.add(request);
        ObjectNode response = mapper.createObjectNode();
        response.putObject("output").putObject("message").put("role", "assistant")
                .putArray("content").addObject().put("text", answer);
        response.put("stopReason", "end_turn");
        response.putObject("usage").put("inputTokens", 12).put("outputTokens", 7).put("totalTokens", 19);
        return response;
    }

    Consumer<OutputStream> streamingModel(ObjectNode request, String... fragments) {
        return streamingModel(request, false, fragments);
    }

    /** A streamed answer: {@code fragments} at index 0, then with {@code toolCall} a tool call at index 1. */
    Consumer<OutputStream> streamingModel(ObjectNode request, boolean toolCall, String... fragments) {
        modelRequests.add(request);
        return out -> {
            AwsEventStreamWriter.writeEvent(mapper, out, "messageStart",
                    mapper.createObjectNode().put("role", "assistant"));
            for (String fragment : fragments) {
                ObjectNode delta = mapper.createObjectNode().put("contentBlockIndex", 0);
                delta.putObject("delta").put("text", fragment);
                AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockDelta", delta);
            }
            AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockStop",
                    mapper.createObjectNode().put("contentBlockIndex", 0));
            if (toolCall) {
                ObjectNode start = mapper.createObjectNode().put("contentBlockIndex", 1);
                start.putObject("start").putObject("toolUse").put("toolUseId", "t1").put("name", "lookup");
                AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockStart", start);
                ObjectNode input = mapper.createObjectNode().put("contentBlockIndex", 1);
                input.putObject("delta").putObject("toolUse").put("input", "{\"id\":7}");
                AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockDelta", input);
                AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockStop",
                        mapper.createObjectNode().put("contentBlockIndex", 1));
            }
            AwsEventStreamWriter.writeEvent(mapper, out, "messageStop",
                    mapper.createObjectNode().put("stopReason", toolCall ? "tool_use" : "end_turn"));
            ObjectNode metadata = mapper.createObjectNode();
            metadata.putObject("usage").put("inputTokens", 12).put("outputTokens", 7).put("totalTokens", 19);
            AwsEventStreamWriter.writeEvent(mapper, out, "metadata", metadata);
        };
    }

    static List<AwsEventStreamDecoder.Message> drain(Consumer<OutputStream> stream) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.accept(out);
        return AwsEventStreamDecoder.decode(out.toByteArray());
    }

    static List<String> types(List<AwsEventStreamDecoder.Message> frames) {
        return frames.stream().map(AwsEventStreamDecoder.Message::type).toList();
    }

    /** The payload of the first frame of {@code type}. */
    JsonNode event(List<AwsEventStreamDecoder.Message> frames, String type) {
        return mapper.readTree(frames.stream().filter(frame -> type.equals(frame.type())).findFirst().orElseThrow()
                .payload());
    }

    /** The text of every {@code contentBlockDelta}, joined. */
    String streamedText(List<AwsEventStreamDecoder.Message> frames) {
        StringBuilder text = new StringBuilder();
        frames.stream().filter(frame -> "contentBlockDelta".equals(frame.type())).forEach(frame ->
                text.append(mapper.readTree(frame.payload()).path("delta").path("text").stringValue("")));
        return text.toString();
    }

    /** The text of each block of an ApplyGuardrail request. */
    static List<String> texts(JsonNode applyRequest) {
        List<String> texts = new ArrayList<>();
        applyRequest.path("content").forEach(block -> texts.add(block.path("text").path("text").stringValue(null)));
        return texts;
    }
}
