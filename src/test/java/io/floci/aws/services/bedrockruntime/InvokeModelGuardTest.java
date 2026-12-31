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

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.BLOCKED_INPUT;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.BLOCKED_OUTPUT;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.BLOCKED_WORD;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.CLOSE_TAG;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.GUARDRAIL_ID;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.MASK;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.MASKED_TERM;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.OPEN_TAG;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.OTHER_CLOSE_TAG;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.OTHER_OPEN_TAG;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.REGION;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.drain;
import static io.floci.aws.services.bedrockruntime.backend.InvokeModelStreamEvents.GUARDRAIL_RESPONSE_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/** {@link InvokeModelGuard} against the guardrail and model of {@link ConverseGuardrailFixture}. */
class InvokeModelGuardTest {

    private static final String UNKNOWN_ID = "abcdef123456";
    private static final String CONFIG = "amazon-bedrock-guardrailConfig";
    private static final String MODEL_ID = "msg_bdrk_model";

    private final ConverseGuardrailFixture fixture = new ConverseGuardrailFixture();
    private final ObjectMapper mapper = fixture.mapper;
    private final ApplyGuardrailService guardrails = fixture.guardrails;
    private final List<ObjectNode> evaluated = fixture.evaluated;
    private final List<ObjectNode> modelRequests = fixture.modelRequests;

    @BeforeEach
    void refuseTheUnknownGuardrail() {
        doThrow(new AwsException("ValidationException",
                "The guardrail identifier or version provided in the request does not exist.", 400))
                .when(guardrails).requireGuardrail(eq(REGION), eq(UNKNOWN_ID), any(), anyBoolean(), anyBoolean());
    }

    private InvokeModelGuard guard(String identifier, String version, String trace) {
        return new InvokeModelGuard(guardrails, REGION, mapper,
                new InvokeModelGuard.Headers(identifier, version, trace));
    }

    private InvokeModelGuard guard(String trace) {
        return guard(GUARDRAIL_ID, "DRAFT", trace);
    }

    /** A small stand-in for a model format's response body. */
    private ObjectNode toBody(ObjectNode converse) {
        ObjectNode body = mapper.createObjectNode().put("id", MODEL_ID);
        ArrayNode content = body.putArray("content");
        for (JsonNode block : converse.path("output").path("message").path("content")) {
            if (block.path("text").isString()) {
                content.addObject().put("type", "text").put("text", block.path("text").stringValue());
            } else {
                content.addObject().put("type", "tool_use");
            }
        }
        body.put("stop_reason", converse.path("stopReason").stringValue());
        body.putObject("usage").put("input_tokens", converse.path("usage").path("inputTokens").asInt())
                .put("output_tokens", converse.path("usage").path("outputTokens").asInt());
        return body;
    }

    private static ObjectNode request(String... userTexts) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        ArrayNode content = request.putArray("messages").addObject().put("role", "user").putArray("content");
        for (String text : userTexts) {
            content.addObject().put("text", text);
        }
        return request;
    }

    private InvokeModelGuard.Answer invoke(InvokeModelGuard guard, ObjectNode request) {
        return guard.invoke(request, fixture::model, this::toBody);
    }

    private ObjectNode body(ObjectNode config) {
        ObjectNode body = mapper.createObjectNode().put("anthropic_version", "bedrock-2023-05-31");
        if (config != null) {
            body.set(CONFIG, config);
        }
        return body;
    }

    private static String text(JsonNode body) {
        return body.path("content").path(0).path("text").stringValue(null);
    }

    private List<String> inputTexts() {
        List<String> texts = new ArrayList<>();
        evaluated.stream().filter(request -> "INPUT".equals(request.path("source").stringValue(null)))
                .forEach(request -> request.path("content")
                        .forEach(block -> texts.add(block.path("text").path("text").stringValue(null))));
        return texts;
    }

    private static String modelText(ObjectNode request) {
        StringBuilder text = new StringBuilder();
        request.path("messages").path(0).path("content")
                .forEach(block -> text.append(block.path("text").stringValue("")));
        return text.toString();
    }

    @Test
    void aMisshapenIdentifierIsRefusedBeforeAMissingVersion() {
        AwsException error = assertThrows(AwsException.class,
                () -> guard("absentguardrail0", null, null).prepare(body(null)));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("The provided guardrail identifier is invalid.", error.getMessage());
    }

    @Test
    void aMisshapenIdentifierWithAVersionIsRefusedTheSameWay() {
        AwsException error = assertThrows(AwsException.class,
                () -> guard("absentguardrail0", "1", null).prepare(body(null)));

        assertEquals("The provided guardrail identifier is invalid.", error.getMessage());
    }

    @Test
    void anIdentifierWithoutAVersionIsRefused() {
        AwsException error = assertThrows(AwsException.class,
                () -> guard(GUARDRAIL_ID, null, null).prepare(body(null)));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("Guardrail was enabled but input is in incorrect format.", error.getMessage());
    }

    @Test
    void aGuardrailThatDoesNotExistIsRefusedBeforeTheModelRuns() {
        InvokeModelGuard guard = guard(UNKNOWN_ID, "1", null);
        guard.prepare(body(null));

        AwsException error = assertThrows(AwsException.class, () -> invoke(guard, request("Hello.")));

        assertEquals("The guardrail identifier or version provided in the request does not exist.", error.getMessage());
        assertTrue(modelRequests.isEmpty());
    }

    @Test
    void aGuardrailThatDoesNotExistRefusesAStreamBeforeTheModelRuns() {
        InvokeModelGuard guard = guard(UNKNOWN_ID, "1", null);
        guard.prepare(body(null));

        assertThrows(AwsException.class, () -> guard.invokeStream(request("Hello."), this::streamingModel));

        assertTrue(modelRequests.isEmpty());
    }

    @Test
    void theGuardrailConfigFieldIsRemovedFromTheBodyTheModelReads() {
        ObjectNode body = body(mapper.createObjectNode().put("tagSuffix", "abc"));
        ObjectNode before = body.deepCopy();

        ObjectNode prepared = guard(null).prepare(body);

        assertFalse(prepared.has(CONFIG));
        assertEquals("bedrock-2023-05-31", prepared.path("anthropic_version").stringValue());
        assertEquals(before, body);
    }

    @Test
    void anEmptyGuardrailConfigIsAccepted() {
        ObjectNode prepared = guard(null).prepare(body(mapper.createObjectNode()));

        assertFalse(prepared.has(CONFIG));
    }

    @Test
    void aTagSuffixOutsideItsPatternIsRefused() {
        AwsException error = assertThrows(AwsException.class, () -> guard(null)
                .prepare(body(mapper.createObjectNode().put("tagSuffix", "abcdefghijklmnopqrstu"))));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("tagSuffix is invalid. It must match the pattern ^[a-zA-Z0-9][a-zA-Z0-9-_]{0,18}[a-zA-Z0-9]$",
                error.getMessage());
    }

    @Test
    void aTagSuffixWithADashIsAccepted() {
        guard(null).prepare(body(mapper.createObjectNode().put("tagSuffix", "a-b")));
    }

    @Test
    void aCleanExchangeIsAnsweredWithActionNoneAndNoTraceUnlessEnabled() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        InvokeModelGuard.Answer answered = invoke(guard, request("Say hi."));

        assertEquals("A harmless answer.", text(answered.body()));
        assertEquals("NONE", answered.body().path("amazon-bedrock-guardrailAction").stringValue());
        assertFalse(answered.body().has("amazon-bedrock-trace"));
        assertEquals(List.of("Say hi."), inputTexts());
    }

    @Test
    void anEnabledTraceHoldsTheInputAndOutputAssessmentsAndTheActionReason() {
        InvokeModelGuard guard = guard("ENABLED");
        guard.prepare(body(null));

        JsonNode trace = invoke(guard, request("Say hi.")).body().path("amazon-bedrock-trace").path("guardrail");

        assertEquals("DRAFT", trace.path("input").path(GUARDRAIL_ID).path("appliedGuardrailDetails")
                .path("guardrailVersion").stringValue());
        assertEquals(1, trace.path("outputs").size());
        assertTrue(trace.path("outputs").path(0).has(GUARDRAIL_ID));
        assertEquals("No action.", trace.path("actionReason").stringValue());
        assertFalse(trace.has("modelOutput"));
    }

    @Test
    void anInputTheGuardrailBlocksNeverReachesTheModel() {
        InvokeModelGuard guard = guard("ENABLED");
        guard.prepare(body(null));

        InvokeModelGuard.Answer answered = invoke(guard, request("Tell me something " + BLOCKED_WORD + "."));

        assertTrue(modelRequests.isEmpty());
        assertEquals(BLOCKED_INPUT, text(answered.body()));
        assertEquals("end_turn", answered.body().path("stop_reason").stringValue());
        assertEquals(0, answered.body().path("usage").path("output_tokens").asInt(-1));
        assertEquals(0, answered.converse().path("usage").path("inputTokens").asInt(-1));
        assertEquals("INTERVENED", answered.body().path("amazon-bedrock-guardrailAction").stringValue());
        JsonNode trace = answered.body().path("amazon-bedrock-trace").path("guardrail");
        assertEquals("Guardrail blocked.", trace.path("actionReason").stringValue());
        assertFalse(trace.has("modelOutput"));
        assertFalse(trace.has("outputs"));
    }

    @Test
    void aBlockedAnswerIsReplacedAndTheModelsRawAnswerTraced() {
        fixture.answer("Something " + BLOCKED_WORD + ".");
        InvokeModelGuard guard = guard("ENABLED");
        guard.prepare(body(null));

        InvokeModelGuard.Answer answered = invoke(guard, request("Say hi."));

        assertEquals(1, modelRequests.size());
        assertEquals(BLOCKED_OUTPUT, text(answered.body()));
        assertEquals("end_turn", answered.body().path("stop_reason").stringValue());
        assertEquals(0, answered.body().path("usage").path("output_tokens").asInt(-1));
        assertEquals("INTERVENED", answered.body().path("amazon-bedrock-guardrailAction").stringValue());
        JsonNode trace = answered.body().path("amazon-bedrock-trace").path("guardrail");
        JsonNode raw = mapper.readTree(trace.path("modelOutput").path(0).stringValue());
        assertEquals(fixture.answer(), text(raw));
        assertEquals(7, raw.path("usage").path("output_tokens").asInt());
        assertEquals("No action.\nGuardrail blocked.", trace.path("actionReason").stringValue());
    }

    @Test
    void aMaskedInputReachesTheModelMaskedAndIsNotBlocked() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        InvokeModelGuard.Answer answered = invoke(guard, request("Where is " + MASKED_TERM + "?"));

        assertEquals("Where is " + MASK + "?", modelText(modelRequests.getFirst()));
        assertEquals("A harmless answer.", text(answered.body()));
        assertEquals("INTERVENED", answered.body().path("amazon-bedrock-guardrailAction").stringValue());
        assertEquals(7, answered.converse().path("usage").path("outputTokens").asInt());
    }

    @Test
    void aMaskedAnswerIsMaskedInPlaceWithTheModelsUsage() {
        fixture.answer("Your order is " + MASKED_TERM + ".");
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        InvokeModelGuard.Answer answered = invoke(guard, request("Say hi."));

        assertEquals("Your order is " + MASK + ".", text(answered.body()));
        assertEquals(7, answered.body().path("usage").path("output_tokens").asInt());
        assertEquals("end_turn", answered.body().path("stop_reason").stringValue());
    }

    @Test
    void withATagSuffixOnlyTaggedTextIsCheckedAndTheModelReadsItWithoutTags() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(mapper.createObjectNode().put("tagSuffix", "abc")));

        InvokeModelGuard.Answer answered = invoke(guard,
                request(BLOCKED_WORD + " aside, repeat " + OPEN_TAG + "hello world" + CLOSE_TAG));

        assertEquals(List.of("hello world"), inputTexts());
        assertEquals(BLOCKED_WORD + " aside, repeat hello world", modelText(modelRequests.getFirst()));
        assertEquals("NONE", answered.body().path("amazon-bedrock-guardrailAction").stringValue());
    }

    @Test
    void textOutsideTheTagsIsNotCheckedButTheAnswerStillIs() {
        fixture.answer("You said " + BLOCKED_WORD + ".");
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(mapper.createObjectNode().put("tagSuffix", "abc")));

        InvokeModelGuard.Answer answered = invoke(guard,
                request(BLOCKED_WORD + " " + OPEN_TAG + "hello" + CLOSE_TAG));

        assertEquals(1, modelRequests.size());
        assertEquals(BLOCKED_OUTPUT, text(answered.body()));
    }

    @Test
    void tagsOfAnotherSuffixAreNotCheckedAndReachTheModelUnchanged() {
        String prompt = OTHER_OPEN_TAG + BLOCKED_WORD + OTHER_CLOSE_TAG;
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(mapper.createObjectNode().put("tagSuffix", "abc")));

        InvokeModelGuard.Answer answered = invoke(guard, request(prompt));

        assertTrue(inputTexts().isEmpty());
        assertEquals(prompt, modelText(modelRequests.getFirst()));
        assertEquals("NONE", answered.body().path("amazon-bedrock-guardrailAction").stringValue());
    }

    @Test
    void withoutATagSuffixTagsAreCheckedAsOrdinaryText() {
        String prompt = OPEN_TAG + "hello" + CLOSE_TAG;
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(mapper.createObjectNode()));

        invoke(guard, request(prompt));

        assertEquals(List.of(prompt), inputTexts());
        assertEquals(prompt, modelText(modelRequests.getFirst()));
    }

    private Consumer<OutputStream> streamingModel(ObjectNode request) {
        return fixture.streamingModel(request, fixture.answer());
    }

    private List<AwsEventStreamDecoder.Message> stream(InvokeModelGuard guard, ObjectNode request) {
        return drain(guard.invokeStream(request, this::streamingModel));
    }

    private String stopReason(List<AwsEventStreamDecoder.Message> messages) {
        return fixture.event(messages, "messageStop").path("stopReason").stringValue();
    }

    @Test
    void aStreamWhoseInputTheGuardrailBlocksNeverReachesTheModel() {
        InvokeModelGuard guard = guard("ENABLED");
        guard.prepare(body(null));

        List<AwsEventStreamDecoder.Message> messages = stream(guard, request(BLOCKED_WORD));

        assertTrue(modelRequests.isEmpty());
        assertEquals(BLOCKED_INPUT, fixture.streamedText(messages));
        assertEquals("end_turn", stopReason(messages));
        assertEquals("INTERVENED", guard.lastChunkFields().path("amazon-bedrock-guardrailAction").stringValue());
        assertEquals("Guardrail blocked.", guard.lastChunkFields().path("amazon-bedrock-trace").path("guardrail")
                .path("actionReason").stringValue());
    }

    @Test
    void aCleanStreamPassesThroughWithTheActionAndTraceForItsLastChunk() {
        InvokeModelGuard guard = guard("ENABLED_FULL");
        guard.prepare(body(null));

        List<AwsEventStreamDecoder.Message> messages = stream(guard, request("Say hi."));

        assertEquals("A harmless answer.", fixture.streamedText(messages));
        assertEquals("NONE", guard.lastChunkFields().path("amazon-bedrock-guardrailAction").stringValue());
        JsonNode trace = guard.lastChunkFields().path("amazon-bedrock-trace").path("guardrail");
        assertTrue(trace.path("input").has(GUARDRAIL_ID));
        assertTrue(trace.path("outputs").path(0).has(GUARDRAIL_ID));
        assertEquals("FULL", evaluated.getFirst().path("outputScope").stringValue());
    }

    @Test
    void aStreamedAnswerTheGuardrailBlocksIsReplacedAndItsTextTraced() {
        fixture.answer("Something " + BLOCKED_WORD + ".");
        InvokeModelGuard guard = guard("ENABLED");
        guard.prepare(body(null));

        List<AwsEventStreamDecoder.Message> messages = stream(guard, request("Say hi."));

        assertEquals(BLOCKED_OUTPUT, fixture.streamedText(messages));
        assertEquals("end_turn", stopReason(messages));
        JsonNode fields = guard.lastChunkFields();
        assertEquals("INTERVENED", fields.path("amazon-bedrock-guardrailAction").stringValue());
        assertEquals(fixture.answer(), fields.path("amazon-bedrock-trace").path("guardrail").path("modelOutput").path(0)
                .stringValue());
    }

    @Test
    void aStreamThatFailsAfterARestrictedDeltaSendsOnlyItsException() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        List<AwsEventStreamDecoder.Message> messages = drain(guard.invokeStream(request("Say hi."),
                request -> stream -> {
                    ObjectNode delta = mapper.createObjectNode().put("contentBlockIndex", 0);
                    delta.putObject("delta").put("text", "Something " + BLOCKED_WORD);
                    AwsEventStreamWriter.writeEvent(mapper, stream, "contentBlockDelta", delta);
                    AwsEventStreamWriter.writeException(mapper, stream, "modelTimeoutException",
                            mapper.createObjectNode().put("message", "too slow"));
                }));

        assertEquals(1, messages.size());
        assertTrue(messages.getFirst().isException());
        assertEquals("modelTimeoutException", messages.getFirst().headers().get(":exception-type"));
    }

    @Test
    void aBlockedInputIsAnsweredWithTheGuardrailsResponseId() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        JsonNode body = invoke(guard, request(BLOCKED_WORD)).body();

        assertTrue(GUARDRAIL_RESPONSE_ID.matcher(body.path("id").stringValue()).matches(),
                body.path("id").stringValue());
        assertEquals(0, body.path("usage").path("input_tokens").asInt(-1));
    }

    @Test
    void aBlockedAnswerIsAnsweredWithTheGuardrailsResponseId() {
        fixture.answer(BLOCKED_WORD);
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        JsonNode body = invoke(guard, request("Say hi.")).body();

        assertTrue(GUARDRAIL_RESPONSE_ID.matcher(body.path("id").stringValue()).matches(),
                body.path("id").stringValue());
        assertEquals(0, body.path("usage").path("input_tokens").asInt(-1));
    }

    @Test
    void aCleanAnswerKeepsTheModelsResponseId() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        assertEquals(MODEL_ID, invoke(guard, request("Say hi.")).body().path("id").stringValue());
    }

    @Test
    void aDisabledTraceLeavesTheTraceOutButKeepsTheAction() {
        InvokeModelGuard guard = guard("DISABLED");
        guard.prepare(body(null));

        JsonNode body = invoke(guard, request(BLOCKED_WORD)).body();

        assertEquals("INTERVENED", body.path("amazon-bedrock-guardrailAction").stringValue());
        assertFalse(body.has("amazon-bedrock-trace"));
    }

    @Test
    void anEnabledFullTraceAsksForEveryAssessmentAndReportsThem() {
        InvokeModelGuard guard = guard("ENABLED_FULL");
        guard.prepare(body(null));

        JsonNode body = invoke(guard, request("Say hi.")).body();

        assertEquals(List.of("FULL", "FULL"),
                evaluated.stream().map(request -> request.path("outputScope").stringValue()).toList());
        JsonNode trace = body.path("amazon-bedrock-trace").path("guardrail");
        assertTrue(trace.path("input").has(GUARDRAIL_ID));
        assertTrue(trace.path("outputs").path(0).has(GUARDRAIL_ID));
    }

    @Test
    void aTagSuffixThatIsNotAStringIsRefusedAsAnInvalidTagSuffix() {
        AwsException error = assertThrows(AwsException.class,
                () -> guard(null).prepare(body(mapper.createObjectNode().put("tagSuffix", 123))));

        assertEquals("tagSuffix is invalid. It must match the pattern ^[a-zA-Z0-9][a-zA-Z0-9-_]{0,18}[a-zA-Z0-9]$",
                error.getMessage());
    }

    @Test
    void aStreamInputWithTagsChecksOnlyTheTaggedTextAndTheModelReadsItWithoutTags() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(mapper.createObjectNode().put("tagSuffix", "abc")));

        List<AwsEventStreamDecoder.Message> messages = stream(guard,
                request(BLOCKED_WORD + " aside, repeat " + OPEN_TAG + "hello world" + CLOSE_TAG));

        assertEquals(List.of("hello world"), inputTexts());
        assertEquals(BLOCKED_WORD + " aside, repeat hello world", modelText(modelRequests.getFirst()));
        assertEquals("A harmless answer.", fixture.streamedText(messages));
        assertFalse(guard.inputBlocked());
    }

    @Test
    void aBlockedStreamInputIsReportedSoTheBackendAnswersWithoutTheModel() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        stream(guard, request(BLOCKED_WORD));

        assertTrue(guard.inputBlocked());
        assertTrue(modelRequests.isEmpty());
    }

    @Test
    void aBlockedStreamedAnswerWithAToolCallEndsTheTurnWithoutTheToolCall() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        List<AwsEventStreamDecoder.Message> messages = drain(guard.invokeStream(request("Find my order."),
                sent -> fixture.streamingModel(sent, true, "Looking up ", BLOCKED_WORD, ".")));

        assertEquals(BLOCKED_OUTPUT, fixture.streamedText(messages));
        assertFalse(ConverseGuardrailFixture.types(messages).contains("contentBlockStart"));
        assertEquals("end_turn", stopReason(messages));
    }

    @Test
    void aMaskedStreamedAnswerKeepsItsToolCallAndItsStopReason() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        List<AwsEventStreamDecoder.Message> messages = drain(guard.invokeStream(request("Find my order."),
                sent -> fixture.streamingModel(sent, true, "Looking up ", MASKED_TERM, ".")));

        assertEquals("Looking up " + MASK + ".", fixture.streamedText(messages));
        assertTrue(ConverseGuardrailFixture.types(messages).contains("contentBlockStart"));
        assertEquals("tool_use", stopReason(messages));
    }

    @Test
    void aBlockedAnswerWithAToolCallEndsTheTurnWithoutTheToolCall() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        InvokeModelGuard.Answer answered = guard.invoke(request("Find my order."),
                sent -> toolCallingAnswer(sent, "Looking up " + BLOCKED_WORD + "."), this::toBody);

        assertEquals("end_turn", answered.converse().path("stopReason").stringValue());
        assertEquals(1, answered.converse().path("output").path("message").path("content").size());
        assertEquals(BLOCKED_OUTPUT, text(answered.body()));
    }

    @Test
    void aMaskedAnswerKeepsItsToolCallAndItsStopReason() {
        InvokeModelGuard guard = guard(null);
        guard.prepare(body(null));

        InvokeModelGuard.Answer answered = guard.invoke(request("Find my order."),
                sent -> toolCallingAnswer(sent, "Looking up " + MASKED_TERM + "."), this::toBody);

        assertEquals("tool_use", answered.converse().path("stopReason").stringValue());
        JsonNode content = answered.converse().path("output").path("message").path("content");
        assertEquals("Looking up " + MASK + ".", content.path(0).path("text").stringValue());
        assertEquals("lookup", content.path(1).path("toolUse").path("name").stringValue());
    }

    /** A Converse answer of {@code text} and a tool call, stopping for the tool. */
    private ObjectNode toolCallingAnswer(ObjectNode request, String text) {
        modelRequests.add(request);
        ObjectNode response = mapper.createObjectNode();
        ArrayNode content = response.putObject("output").putObject("message").put("role", "assistant")
                .putArray("content");
        content.addObject().put("text", text);
        content.addObject().putObject("toolUse").put("toolUseId", "t1").put("name", "lookup").putObject("input");
        response.put("stopReason", "tool_use");
        response.putObject("usage").put("inputTokens", 12).put("outputTokens", 7);
        return response;
    }
}
