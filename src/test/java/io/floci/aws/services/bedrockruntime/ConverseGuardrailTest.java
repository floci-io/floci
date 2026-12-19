package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsEventStreamWriter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ConverseGuardrail} against a guardrail that blocks {@value #BLOCKED_WORD} and masks {@value #MASKED_TERM},
 * standing in for {@link ApplyGuardrailService}, and a model that answers with a fixed text.
 */
class ConverseGuardrailTest {

    private static final String BLOCKED_WORD = "forbidden";
    private static final String BLOCKED_INPUT = "Input blocked.";
    private static final String BLOCKED_OUTPUT = "Output blocked.";
    private static final String GUARDRAIL_ID = "gr0123456789";
    private static final String MASKED_TERM = "ORDER-123";
    private static final String MASK = "{OrderId}";

    private static final String REGION = "us-east-1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ApplyGuardrailService guardrails = mock(ApplyGuardrailService.class);
    private final List<ObjectNode> evaluated = new ArrayList<>();
    private final List<ObjectNode> modelRequests = new ArrayList<>();
    private String answer = "A harmless answer.";

    private ObjectNode wordGuardrail(String version, ObjectNode request) {
        evaluated.add(request);
        boolean input = "INPUT".equals(request.path("source").stringValue(null));
        boolean hit = false;
        boolean masked = false;
        for (JsonNode block : request.path("content")) {
            hit |= block.path("text").path("text").stringValue("").contains(BLOCKED_WORD);
            masked |= block.path("text").path("text").stringValue("").contains(MASKED_TERM);
        }
        ObjectNode response = mapper.createObjectNode()
                .put("action", hit || masked ? "GUARDRAIL_INTERVENED" : "NONE");
        ArrayNode outputs = response.putArray("outputs");
        if (hit) {
            String message = input ? BLOCKED_INPUT : BLOCKED_OUTPUT;
            outputs.addObject().put("text", message);
            response.put("actionReason", "Guardrail blocked.").put("blockedResponse", message);
        } else if (masked) {
            response.put("actionReason", "Guardrail masked.");
            request.path("content").forEach(block -> outputs.addObject()
                    .put("text", block.path("text").path("text").stringValue("").replace(MASKED_TERM, MASK)));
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

    @BeforeEach
    void stubGuardrail() {
        when(guardrails.apply(eq(REGION), eq(GUARDRAIL_ID), any(), any())).thenAnswer(
                call -> wordGuardrail(call.getArgument(2), call.getArgument(3)));
    }

    private ObjectNode model(ObjectNode request) {
        modelRequests.add(request);
        ObjectNode response = mapper.createObjectNode();
        response.putObject("output").putObject("message").put("role", "assistant")
                .putArray("content").addObject().put("text", answer);
        response.put("stopReason", "end_turn");
        response.putObject("usage").put("inputTokens", 12).put("outputTokens", 7).put("totalTokens", 19);
        return response;
    }

    private ObjectNode request(String trace, String... userTexts) {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode config = request.putObject("guardrailConfig").put("guardrailIdentifier", GUARDRAIL_ID)
                .put("guardrailVersion", "DRAFT");
        if (trace != null) {
            config.put("trace", trace);
        }
        ArrayNode content = request.putArray("messages").addObject().put("role", "user").putArray("content");
        for (String text : userTexts) {
            content.addObject().put("text", text);
        }
        return request;
    }

    private ObjectNode converse(ObjectNode request) {
        return new ConverseGuardrail(guardrails, REGION, mapper, request).converse(request, this::model);
    }

    private static String text(JsonNode response) {
        return response.path("output").path("message").path("content").path(0).path("text").stringValue(null);
    }

    private static List<String> texts(JsonNode applyRequest) {
        List<String> texts = new ArrayList<>();
        applyRequest.path("content").forEach(block -> texts.add(block.path("text").path("text").stringValue(null)));
        return texts;
    }

    @Test
    void anInputTheGuardrailBlocksNeverReachesTheModel() {
        ObjectNode response = converse(request("enabled", "Tell me something " + BLOCKED_WORD + "."));

        assertTrue(modelRequests.isEmpty());
        assertEquals("guardrail_intervened", response.path("stopReason").stringValue(null));
        assertEquals(BLOCKED_INPUT, text(response));
        assertEquals("assistant", response.path("output").path("message").path("role").stringValue(null));
        JsonNode usage = response.path("usage");
        assertEquals(0, usage.path("inputTokens").asInt(-1));
        assertEquals(0, usage.path("outputTokens").asInt(-1));
        JsonNode trace = response.path("trace").path("guardrail");
        JsonNode assessment = trace.path("inputAssessment").path(GUARDRAIL_ID);
        assertEquals(BLOCKED_WORD, assessment.path("wordPolicy").path("customWords").path(0).path("match")
                .stringValue(null));
        assertEquals("DRAFT", assessment.path("appliedGuardrailDetails").path("guardrailVersion").stringValue(null));
        assertEquals("Guardrail blocked.", trace.path("actionReason").stringValue(null));
        assertFalse(trace.has("outputAssessments"));
    }

    @Test
    void aCleanExchangeIsAnsweredAndBothSidesAreAssessed() {
        ObjectNode response = converse(request("enabled", "What is the capital of France?"));

        assertEquals(1, modelRequests.size());
        assertEquals("end_turn", response.path("stopReason").stringValue(null));
        assertEquals("A harmless answer.", text(response));
        assertEquals(List.of("INPUT", "OUTPUT"),
                evaluated.stream().map(request -> request.path("source").stringValue(null)).toList());
        assertEquals(List.of("A harmless answer."), texts(evaluated.get(1)));
        JsonNode trace = response.path("trace").path("guardrail");
        assertTrue(trace.path("inputAssessment").has(GUARDRAIL_ID));
        assertTrue(trace.path("outputAssessments").path(GUARDRAIL_ID).isArray());
        assertFalse(trace.has("modelOutput"));
        assertFalse(trace.has("actionReason"));
    }

    @Test
    void anAnswerTheGuardrailBlocksIsReplacedAndKeepsTheModelsUsage() {
        answer = "The word is " + BLOCKED_WORD + ".";

        ObjectNode response = converse(request("enabled", "Say the word."));

        assertEquals("guardrail_intervened", response.path("stopReason").stringValue(null));
        assertEquals(BLOCKED_OUTPUT, text(response));
        assertEquals(1, response.path("output").path("message").path("content").size());
        assertEquals(7, response.path("usage").path("outputTokens").asInt());
        JsonNode trace = response.path("trace").path("guardrail");
        assertEquals(answer, trace.path("modelOutput").path(0).stringValue(null));
        assertEquals(BLOCKED_WORD, trace.path("outputAssessments").path(GUARDRAIL_ID).path(0).path("wordPolicy")
                .path("customWords").path(0).path("match").stringValue(null));
        assertFalse(trace.path("inputAssessment").path(GUARDRAIL_ID).has("wordPolicy"));
    }

    @Test
    void guardContentLimitsTheInputToItsBlocksAndReachesTheModelAsText() {
        ObjectNode request = request(null, "Unguarded " + BLOCKED_WORD + " context.");
        ((ArrayNode) request.path("messages").path(0).path("content")).addObject().putObject("guardContent")
                .putObject("text").put("text", "Guarded question.");

        ObjectNode response = converse(request);

        assertEquals("end_turn", response.path("stopReason").stringValue(null));
        assertEquals(List.of("Guarded question."), texts(evaluated.getFirst()));
        JsonNode sent = modelRequests.getFirst().path("messages").path(0).path("content");
        assertEquals("Guarded question.", sent.path(1).path("text").stringValue(null));
        assertFalse(sent.path(1).has("guardContent"));
    }

    @Test
    void theSystemPromptIsAssessedOnlyThroughItsGuardContent() {
        ObjectNode request = request(null, "Hello.");
        ArrayNode system = request.putArray("system");
        system.addObject().put("text", "Plain " + BLOCKED_WORD + " instructions.");

        assertEquals("end_turn", converse(request).path("stopReason").stringValue(null));
        assertEquals(List.of("Hello."), texts(evaluated.getFirst()));

        system.addObject().putObject("guardContent").putObject("text").put("text", "Guarded " + BLOCKED_WORD + ".");
        modelRequests.clear();

        assertEquals("guardrail_intervened", converse(request).path("stopReason").stringValue(null));
        assertTrue(modelRequests.isEmpty());
    }

    @Test
    void toolResultsAreNotAssessed() {
        ObjectNode request = request(null, "Use the tool.");
        ArrayNode messages = (ArrayNode) request.path("messages");
        messages.addObject().put("role", "user").putArray("content").addObject().putObject("toolResult")
                .put("toolUseId", "t1").putArray("content").addObject().put("text", BLOCKED_WORD);

        assertEquals("end_turn", converse(request).path("stopReason").stringValue(null));
        assertEquals(List.of("Use the tool."), texts(evaluated.getFirst()));
    }

    @Test
    void theTraceIsLeftOutUnlessEnabled() {
        assertFalse(converse(request(null, "Hi.")).has("trace"));
        assertFalse(converse(request("disabled", "Hi.")).has("trace"));
        assertFalse(converse(request(null, BLOCKED_WORD)).has("trace"));
    }

    @Test
    void enabledFullAsksForEveryAssessment() {
        converse(request("enabled", "Hi."));
        converse(request("enabled_full", "Hi."));

        assertEquals("INTERVENTIONS", evaluated.get(0).path("outputScope").stringValue(null));
        assertEquals("FULL", evaluated.get(2).path("outputScope").stringValue(null));
    }

    @Test
    void aGuardrailThatDoesNotExistIsRefusedBeforeTheModelRuns() {
        AwsException missing = new AwsException("ValidationException",
                "The guardrail identifier or version provided in the request does not exist.", 400);
        doThrow(missing).when(guardrails).requireGuardrail(REGION, GUARDRAIL_ID, "DRAFT", false);
        ObjectNode request = request(null);
        ((ArrayNode) request.path("messages").path(0).path("content")).addObject().putObject("image")
                .put("format", "png").putObject("source").put("bytes", "iVBORw0KGgo=");

        assertSame(missing, assertThrows(AwsException.class, () -> new ConverseGuardrail(guardrails, REGION, mapper,
                request).converse(request, this::model)));
        assertSame(missing, assertThrows(AwsException.class, () -> new ConverseGuardrail(guardrails, REGION, mapper,
                request).converseStream(request, sent -> streamingModel(sent))));
        assertTrue(modelRequests.isEmpty());
    }

    @Test
    void theGroundingSourceAndQueryGoWithTheOutputCheck() {
        ObjectNode request = request(null);
        ArrayNode content = (ArrayNode) request.path("messages").path(0).path("content");
        for (String qualifier : List.of("grounding_source", "query")) {
            content.addObject().putObject("guardContent").putObject("text").put("text", qualifier + " text")
                    .putArray("qualifiers").add(qualifier);
        }
        converse(request);

        verify(guardrails).requireGuardrail(REGION, GUARDRAIL_ID, "DRAFT", true);
        ObjectNode output = evaluated.get(1);
        assertEquals(List.of("A harmless answer.", "grounding_source text", "query text"), texts(output));
        assertEquals("grounding_source", output.path("content").path(1).path("text").path("qualifiers").path(0)
                .stringValue(null));
    }

    @Test
    void aMaskedInputReachesTheModelMaskedAndTheModelAnswers() {
        ObjectNode response = converse(request(null, "Summarize " + MASKED_TERM + "."));

        assertEquals("Summarize " + MASK + ".", modelRequests.getFirst().path("messages").path(0).path("content")
                .path(0).path("text").stringValue(null));
        assertEquals("A harmless answer.", text(response));
        assertEquals("end_turn", response.path("stopReason").stringValue(null));
    }

    @Test
    void aMaskedStreamInputReachesTheModelMasked() {
        List<AwsEventStreamDecoder.Message> messages = converseStream(request(null, "Summarize " + MASKED_TERM + "."),
                "Done.");

        assertEquals("Summarize " + MASK + ".", modelRequests.getFirst().path("messages").path(0).path("content")
                .path(0).path("text").stringValue(null));
        assertEquals("end_turn", event(messages, "messageStop").path("stopReason").stringValue(null));
    }

    @Test
    void aRequestWithAGuardrailConfigIsGuarded() {
        assertTrue(ConverseGuardrail.requested(request(null, "Hi.")));
        assertTrue(ConverseGuardrail.requested(mapper.createObjectNode().set("guardrailConfig",
                mapper.createObjectNode().put("trace", "enabled"))));
        assertFalse(ConverseGuardrail.requested(mapper.createObjectNode()));
    }

    @Test
    void aGuardrailConfigWithoutAStringIdentifierIsRefusedBeforeTheModelRuns() {
        for (ObjectNode request : withoutAStringIdentifier()) {
            AwsException refused = assertThrows(AwsException.class, () -> converse(request));
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals("The guardrail identifier or version provided in the request does not exist.",
                    refused.getMessage());
        }
        assertTrue(modelRequests.isEmpty());
    }

    @Test
    void aGuardrailConfigWithoutAStringIdentifierRefusesAStreamBeforeTheModelRuns() {
        for (ObjectNode request : withoutAStringIdentifier()) {
            AwsException refused = assertThrows(AwsException.class, () -> new ConverseGuardrail(guardrails, REGION,
                    mapper, request).converseStream(request, sent -> streamingModel(sent)));
            assertEquals("The guardrail identifier or version provided in the request does not exist.",
                    refused.getMessage());
        }
        assertTrue(modelRequests.isEmpty());
    }

    private List<ObjectNode> withoutAStringIdentifier() {
        ObjectNode missing = request(null, "Hi.");
        ((ObjectNode) missing.path("guardrailConfig")).remove("guardrailIdentifier");
        ObjectNode numeric = request(null, "Hi.");
        ((ObjectNode) numeric.path("guardrailConfig")).put("guardrailIdentifier", 123);
        return List.of(missing, numeric);
    }

    @Test
    void aMalformedGuardContentLeavesEveryTextBlockChecked() {
        ObjectNode request = request(null, "Tell me something " + BLOCKED_WORD + ".");
        ((ArrayNode) request.path("messages").path(0).path("content")).addObject().putObject("guardContent")
                .putObject("text").put("text", 123);

        ObjectNode response = converse(request);

        assertTrue(modelRequests.isEmpty());
        assertEquals("guardrail_intervened", response.path("stopReason").stringValue(null));
        assertEquals(List.of("Tell me something " + BLOCKED_WORD + "."), texts(evaluated.getFirst()));
    }

    @Test
    void aGuardedGroundingSourceAlsoGoesWithTheOutputCheck() {
        ObjectNode request = request(null);
        ((ArrayNode) request.path("messages").path(0).path("content")).addObject().putObject("guardContent")
                .putObject("text").put("text", "Guarded source.").putArray("qualifiers").add("grounding_source")
                .add("guard_content");

        converse(request);

        verify(guardrails).requireGuardrail(REGION, GUARDRAIL_ID, "DRAFT", true);
        assertEquals(List.of("Guarded source."), texts(evaluated.get(0)));
        ObjectNode output = evaluated.get(1);
        assertEquals(List.of("A harmless answer.", "Guarded source."), texts(output));
        assertEquals("[\"grounding_source\"]", output.path("content").path(1).path("text").path("qualifiers")
                .toString());
    }

    /** A model answering with text, a tool call, and more text, stopping for the tool. */
    private ObjectNode toolCallingModel(ObjectNode request, String before, String after) {
        modelRequests.add(request);
        ObjectNode response = mapper.createObjectNode();
        ArrayNode content = response.putObject("output").putObject("message").put("role", "assistant")
                .putArray("content");
        content.addObject().put("text", before);
        content.addObject().putObject("toolUse").put("toolUseId", "t1").put("name", "lookup")
                .putObject("input").put("id", 7);
        content.addObject().put("text", after);
        response.put("stopReason", "tool_use");
        return response;
    }

    @Test
    void aMaskedAnswerKeepsItsToolCallsInPlace() {
        ObjectNode request = request("enabled", "Find my order.");

        ObjectNode response = new ConverseGuardrail(guardrails, REGION, mapper, request).converse(request,
                sent -> toolCallingModel(sent, "Looking up " + MASKED_TERM + ".", "Then " + MASKED_TERM + " again."));

        assertEquals("guardrail_intervened", response.path("stopReason").stringValue(null));
        JsonNode content = response.path("output").path("message").path("content");
        assertEquals(3, content.size());
        assertEquals("Looking up " + MASK + ".", content.path(0).path("text").stringValue(null));
        assertEquals("lookup", content.path(1).path("toolUse").path("name").stringValue(null));
        assertEquals(7, content.path(1).path("toolUse").path("input").path("id").asInt());
        assertEquals("Then " + MASK + " again.", content.path(2).path("text").stringValue(null));
        assertEquals(List.of("Looking up " + MASKED_TERM + ".", "Then " + MASKED_TERM + " again."),
                mapper.convertValue(response.path("trace").path("guardrail").path("modelOutput"), List.class));
    }

    @Test
    void aBlockedAnswerIsReplacedWholeToolCallsIncluded() {
        ObjectNode request = request(null, "Find my order.");

        ObjectNode response = new ConverseGuardrail(guardrails, REGION, mapper, request).converse(request,
                sent -> toolCallingModel(sent, "Looking up " + BLOCKED_WORD + ".", "Done."));

        assertEquals("guardrail_intervened", response.path("stopReason").stringValue(null));
        JsonNode content = response.path("output").path("message").path("content");
        assertEquals(1, content.size());
        assertEquals(BLOCKED_OUTPUT, content.path(0).path("text").stringValue(null));
    }

    private Consumer<OutputStream> streamingModel(ObjectNode request, String... fragments) {
        return streamingModel(request, false, fragments);
    }

    /** A streamed answer: {@code fragments} at index 0, then with {@code toolCall} a tool call at index 1. */
    private Consumer<OutputStream> streamingModel(ObjectNode request, boolean toolCall, String... fragments) {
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

    private List<AwsEventStreamDecoder.Message> converseStream(ObjectNode request, String... fragments) {
        return converseStream(request, sent -> streamingModel(sent, fragments));
    }

    private List<AwsEventStreamDecoder.Message> converseStream(ObjectNode request,
            Function<ObjectNode, Consumer<OutputStream>> model) {
        return drain(new ConverseGuardrail(guardrails, REGION, mapper, request).converseStream(request, model));
    }

    private static List<AwsEventStreamDecoder.Message> drain(Consumer<OutputStream> stream) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.accept(out);
        return AwsEventStreamDecoder.decode(out.toByteArray());
    }

    private static List<String> types(List<AwsEventStreamDecoder.Message> frames) {
        return frames.stream().map(AwsEventStreamDecoder.Message::type).toList();
    }

    private JsonNode event(List<AwsEventStreamDecoder.Message> frames, String type) {
        return mapper.readTree(frames.stream().filter(frame -> type.equals(frame.type())).findFirst().orElseThrow()
                .payload());
    }

    @Test
    void aStreamWhoseInputTheGuardrailBlocksNeverReachesTheModel() {
        List<AwsEventStreamDecoder.Message> frames = converseStream(request("enabled", "Say " + BLOCKED_WORD + "."));

        assertTrue(modelRequests.isEmpty());
        assertEquals(List.of("messageStart", "contentBlockDelta", "contentBlockStop", "messageStop", "metadata"),
                types(frames));
        assertEquals(BLOCKED_INPUT, event(frames, "contentBlockDelta").path("delta").path("text").stringValue(null));
        assertEquals("guardrail_intervened", event(frames, "messageStop").path("stopReason").stringValue(null));
        JsonNode metadata = event(frames, "metadata");
        assertEquals(0, metadata.path("usage").path("inputTokens").asInt(-1));
        assertTrue(metadata.path("trace").path("guardrail").path("inputAssessment").has(GUARDRAIL_ID));
    }

    @Test
    void aCleanStreamPassesThroughWithTheTraceOnItsMetadata() {
        List<AwsEventStreamDecoder.Message> frames = converseStream(request("enabled", "Hi."), "Hello", " there.");

        assertEquals(List.of("messageStart", "contentBlockDelta", "contentBlockDelta", "contentBlockStop",
                "messageStop", "metadata"), types(frames));
        assertEquals(List.of("Hello there."), texts(evaluated.get(1)));
        assertEquals("end_turn", event(frames, "messageStop").path("stopReason").stringValue(null));
        JsonNode metadata = event(frames, "metadata");
        assertEquals(19, metadata.path("usage").path("totalTokens").asInt());
        assertTrue(metadata.path("trace").path("guardrail").path("outputAssessments").has(GUARDRAIL_ID));
    }

    @Test
    void aStreamedAnswerTheGuardrailBlocksIsReplacedWhole() {
        List<AwsEventStreamDecoder.Message> frames = converseStream(request("enabled", "Say the word."),
                "The word is ", BLOCKED_WORD, ".");

        assertEquals(List.of("messageStart", "contentBlockDelta", "contentBlockStop", "messageStop", "metadata"),
                types(frames));
        assertEquals(BLOCKED_OUTPUT, event(frames, "contentBlockDelta").path("delta").path("text").stringValue(null));
        assertEquals("guardrail_intervened", event(frames, "messageStop").path("stopReason").stringValue(null));
        JsonNode metadata = event(frames, "metadata");
        assertEquals(7, metadata.path("usage").path("outputTokens").asInt());
        assertEquals("The word is " + BLOCKED_WORD + ".",
                metadata.path("trace").path("guardrail").path("modelOutput").path(0).stringValue(null));
    }

    @Test
    void aMaskedStreamedAnswerRewritesOnlyItsTextAndKeepsTheToolCall() {
        List<AwsEventStreamDecoder.Message> frames = converseStream(request(null, "Find my order."),
                sent -> streamingModel(sent, true, "Looking up ", MASKED_TERM, "."));

        assertEquals(List.of("messageStart", "contentBlockDelta", "contentBlockStop", "contentBlockStart",
                "contentBlockDelta", "contentBlockStop", "messageStop", "metadata"), types(frames));
        JsonNode text = mapper.readTree(frames.get(1).payload());
        assertEquals(0, text.path("contentBlockIndex").asInt(-1));
        assertEquals("Looking up " + MASK + ".", text.path("delta").path("text").stringValue(null));
        JsonNode tool = mapper.readTree(frames.get(4).payload());
        assertEquals(1, tool.path("contentBlockIndex").asInt(-1));
        assertEquals("{\"id\":7}", tool.path("delta").path("toolUse").path("input").stringValue(null));
        assertEquals("guardrail_intervened", event(frames, "messageStop").path("stopReason").stringValue(null));
    }

    @Test
    void aBlockedStreamedAnswerIsReplacedWholeToolCallsIncluded() {
        List<AwsEventStreamDecoder.Message> frames = converseStream(request(null, "Find my order."),
                sent -> streamingModel(sent, true, "Looking up ", BLOCKED_WORD, "."));

        assertEquals(List.of("messageStart", "contentBlockDelta", "contentBlockStop", "messageStop", "metadata"),
                types(frames));
        assertEquals(BLOCKED_OUTPUT, event(frames, "contentBlockDelta").path("delta").path("text").stringValue(null));
        assertEquals("guardrail_intervened", event(frames, "messageStop").path("stopReason").stringValue(null));
    }

    @Test
    void aStreamThatFailsSendsOnlyItsException() {
        List<AwsEventStreamDecoder.Message> messages = converseStream(request(null, "Hi."), sent -> out -> {
            AwsEventStreamWriter.writeEvent(mapper, out, "messageStart", mapper.createObjectNode().put("role", "assistant"));
            ObjectNode delta = mapper.createObjectNode().put("contentBlockIndex", 0);
            delta.putObject("delta").put("text", "The word is " + BLOCKED_WORD);
            AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockDelta", delta);
            AwsEventStreamWriter.writeException(mapper, out, "modelStreamErrorException",
                    mapper.createObjectNode().put("message", "upstream closed"));
        });

        assertEquals(List.of("exception"), types(messages));
        assertEquals("modelStreamErrorException", messages.getFirst().headers().get(":exception-type"));
    }

    @Test
    void aGuardrailFailureAfterTheStreamStartedIsSentAsAnExceptionEvent() {
        ObjectNode request = request(null, "Hi.");
        Consumer<OutputStream> stream = new ConverseGuardrail(guardrails, REGION, mapper, request)
                .converseStream(request, sent -> streamingModel(sent, "Hello."));
        when(guardrails.apply(any(), any(), any(), any())).thenThrow(new AwsException("ValidationException",
                "The guardrail identifier or version provided in the request does not exist.", 400));

        List<AwsEventStreamDecoder.Message> messages = drain(stream);
        assertEquals(1, messages.size());
        assertEquals("validationException", messages.getFirst().headers().get(":exception-type"));
    }

    @Test
    void aBackendFailureWhileTheStreamIsHeldIsSentAsAnExceptionEvent() {
        List<AwsEventStreamDecoder.Message> messages = converseStream(request(null, "Hi."), sent -> out -> {
            throw new AwsException("ModelTimeoutException", "The model did not answer in time.", 408);
        });

        assertEquals(List.of("exception"), types(messages));
        assertEquals("modelTimeoutException", messages.getFirst().headers().get(":exception-type"));
    }

    @Test
    void aGroundingGuardrailWithoutItsSourceRefusesAStreamBeforeTheModelRuns() {
        AwsException noSource = new AwsException("ValidationException",
                "The provided request does not contain the grounding source.", 400);
        doThrow(noSource).when(guardrails).requireGuardrail(REGION, GUARDRAIL_ID, "DRAFT", false);
        ObjectNode request = request(null, "Hi.");

        assertSame(noSource, assertThrows(AwsException.class, () -> new ConverseGuardrail(guardrails, REGION, mapper,
                request).converseStream(request, sent -> streamingModel(sent, "Hello."))));
        assertTrue(modelRequests.isEmpty());
    }
}
