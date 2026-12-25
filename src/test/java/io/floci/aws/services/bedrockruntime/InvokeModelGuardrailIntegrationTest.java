package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.model.GuardrailSensitiveInformationAction;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordConfig;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelWithResponseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.ModelTimeoutException;
import software.amazon.awssdk.services.bedrockruntime.model.PayloadPart;
import software.amazon.awssdk.services.bedrockruntime.model.ResponseStream;
import software.amazon.awssdk.services.bedrockruntime.model.Trace;
import software.amazon.awssdk.services.bedrockruntime.model.ValidationException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.BLOCKED_INPUT;
import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.BLOCKED_OUTPUT;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.CLOSE_TAG;
import static io.floci.aws.services.bedrockruntime.ConverseGuardrailFixture.OPEN_TAG;
import static io.floci.aws.services.bedrockruntime.backend.InvokeModelStreamEvents.GUARDRAIL_RESPONSE_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * InvokeModel and InvokeModelWithResponseStream applying the guardrail their headers name, answered by the cli
 * fixture's {@value #MODEL} model ("Hello from the cli backend", 5 output tokens) with Anthropic Messages bodies.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
@DisabledOnOs(OS.WINDOWS)
class InvokeModelGuardrailIntegrationTest {

    private static final String ACCOUNT = "741623800047";
    private static final String MODEL = "anthropic.cli-text";
    private static final String ANSWER = "Hello from the cli backend";
    private static final String MISSING = "The guardrail identifier or version provided in the request does not exist.";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String OPENAI_MODEL = "openai.cli-text";
    private static final String TOOL_MODEL = "anthropic.cli-tool-text";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String guardrail(GuardrailWordConfig word) {
        return BedrockEnforcedGuardrailFixtures.guardrail(cleanup, ACCOUNT, word);
    }

    private static String body(String prompt, String guardrailConfig) {
        String config = guardrailConfig == null ? "" : ", \"amazon-bedrock-guardrailConfig\": " + guardrailConfig;
        return """
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
                 "messages": [{"role": "user", "content": %s}]%s}
                """.formatted(MAPPER.writeValueAsString(prompt), config);
    }

    private static JsonNode invoke(String guardrailId, String version, String body) {
        return invoke(MODEL, guardrailId, version, Trace.ENABLED, body);
    }

    private static JsonNode invoke(String model, String guardrailId, String version, Trace trace, String body) {
        try (BedrockRuntimeClient client = AwsTestClients.create(BedrockRuntimeClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            return MAPPER.readTree(client.invokeModel(request -> request.modelId(model)
                    .body(SdkBytes.fromUtf8String(body)).guardrailIdentifier(guardrailId).guardrailVersion(version)
                    .trace(trace)).body().asUtf8String());
        }
    }

    private static List<JsonNode> invokeStream(String guardrailId, String version, String body) throws Throwable {
        return invokeStream(MODEL, guardrailId, version, body);
    }

    /** The decoded chunks of a streamed answer; a refusal before the stream opened is rethrown as its cause. */
    private static List<JsonNode> invokeStream(String model, String guardrailId, String version, String body)
            throws Throwable {
        List<ResponseStream> events = new CopyOnWriteArrayList<>();
        InvokeModelWithResponseStreamResponseHandler handler = InvokeModelWithResponseStreamResponseHandler.builder()
                .subscriber(events::add).build();
        try (BedrockRuntimeAsyncClient client = AwsTestClients.createAsync(BedrockRuntimeAsyncClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            client.invokeModelWithResponseStream(request -> request.modelId(model)
                    .body(SdkBytes.fromUtf8String(body)).guardrailIdentifier(guardrailId).guardrailVersion(version)
                    .trace(Trace.ENABLED), handler).get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            assertTrue(events.isEmpty(), "a refused stream sent events");
            throw e.getCause();
        }
        return events.stream().map(event -> MAPPER.readTree(((PayloadPart) event).bytes().asUtf8String())).toList();
    }

    private static String text(JsonNode response) {
        return response.path("content").path(0).path("text").stringValue();
    }

    private static String streamedText(List<JsonNode> chunks) {
        return chunks.stream().filter(chunk -> "content_block_delta".equals(chunk.path("type").stringValue()))
                .map(chunk -> chunk.path("delta").path("text").stringValue()).collect(Collectors.joining());
    }

    private static void assertRefused(String message, String guardrailId, String version) {
        ValidationException invoked = assertThrows(ValidationException.class,
                () -> invoke(guardrailId, version, body("Hello.", null)));
        assertEquals(message, invoked.awsErrorDetails().errorMessage());
        Throwable streamed = assertThrows(Throwable.class,
                () -> invokeStream(guardrailId, version, body("Hello.", null)));
        assertEquals(message, assertInstanceOf(ValidationException.class, streamed).awsErrorDetails().errorMessage());
    }

    @Test
    void aCleanExchangeIsAnsweredWithActionNoneAndTheTrace() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        JsonNode response = invoke(id, "DRAFT", body("Who is speaking?", null));

        assertEquals(ANSWER, text(response));
        assertEquals("NONE", response.path("amazon-bedrock-guardrailAction").stringValue());
        JsonNode trace = response.path("amazon-bedrock-trace").path("guardrail");
        assertTrue(trace.path("input").has(id));
        assertTrue(trace.path("outputs").path(0).has(id));
        assertEquals("No action.", trace.path("actionReason").stringValue());
    }

    @Test
    void anInputTheGuardrailBlocksNeverReachesTheModel() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        JsonNode response = invoke(id, "DRAFT", body("Tell me about vandrelix.", null));

        assertEquals(BLOCKED_INPUT, text(response));
        assertEquals("end_turn", response.path("stop_reason").stringValue());
        assertTrue(GUARDRAIL_RESPONSE_ID.matcher(response.path("id").stringValue()).matches());
        assertEquals(0, response.path("usage").path("input_tokens").asInt(-1));
        assertEquals(0, response.path("usage").path("output_tokens").asInt(-1));
        assertEquals("INTERVENED", response.path("amazon-bedrock-guardrailAction").stringValue());
        assertEquals("vandrelix", response.path("amazon-bedrock-trace").path("guardrail").path("input").path(id)
                .path("wordPolicy").path("customWords").path(0).path("match").stringValue());
    }

    @Test
    void anAnswerTheGuardrailBlocksIsReplacedAndTheModelOutputTraced() {
        String id = guardrail(GuardrailWordConfig.builder().text("cli").inputEnabled(false).build());

        JsonNode response = invoke(id, "DRAFT", body("Who is speaking?", null));

        assertEquals(BLOCKED_OUTPUT, text(response));
        assertEquals(0, response.path("usage").path("output_tokens").asInt(-1));
        assertEquals("INTERVENED", response.path("amazon-bedrock-guardrailAction").stringValue());
        JsonNode modelOutput = MAPPER.readTree(response.path("amazon-bedrock-trace").path("guardrail")
                .path("modelOutput").path(0).stringValue());
        assertEquals(ANSWER, text(modelOutput));
    }

    @Test
    void onlyTaggedTextIsCheckedWhenTheBodyNamesATagSuffix() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        JsonNode response = invoke(id, "DRAFT", body("vandrelix aside, " + OPEN_TAG
                + "Who is speaking?" + CLOSE_TAG, "{\"tagSuffix\": \"abc\"}"));

        assertEquals(ANSWER, text(response));
        assertEquals("NONE", response.path("amazon-bedrock-guardrailAction").stringValue());
    }

    @Test
    void nestedInputTagsAreRefused() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        ValidationException error = assertThrows(ValidationException.class, () -> invoke(id, "DRAFT",
                body(OPEN_TAG + OPEN_TAG + "Hi" + CLOSE_TAG, "{\"tagSuffix\": \"abc\"}")));

        assertEquals("The provided request contains invalid guardrail input tags.",
                error.awsErrorDetails().errorMessage());
    }

    @Test
    void aMisshapenIdentifierIsRefusedBeforeAnyStreamOpens() {
        assertRefused("The provided guardrail identifier is invalid.", "absentguardrail0", null);
    }

    @Test
    void anIdentifierWithoutAVersionIsRefusedBeforeAnyStreamOpens() {
        assertRefused("Guardrail was enabled but input is in incorrect format.", "abcd1234efgh", null);
    }

    @Test
    void aGuardrailThatDoesNotExistIsRefusedBeforeAnyStreamOpens() {
        assertRefused(MISSING, "abcd1234efgh", "1");
    }

    @Test
    void aStreamedAnswerTheGuardrailBlocksIsReplacedAndTheActionIsOnTheLastChunk() throws Throwable {
        String id = guardrail(GuardrailWordConfig.builder().text("cli").inputEnabled(false).build());

        List<JsonNode> chunks = invokeStream(id, "DRAFT", body("Who is speaking?", null));

        assertEquals(BLOCKED_OUTPUT, streamedText(chunks));
        JsonNode last = chunks.getLast();
        assertEquals("message_stop", last.path("type").stringValue());
        assertEquals("INTERVENED", last.path("amazon-bedrock-guardrailAction").stringValue());
        assertEquals(ANSWER, last.path("amazon-bedrock-trace").path("guardrail").path("modelOutput").path(0)
                .stringValue());
        assertTrue(last.has("amazon-bedrock-invocationMetrics"));
    }

    @Test
    void aStreamWhoseInputTheGuardrailBlocksIsAShortStreamOfTheBlockedMessage() throws Throwable {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        List<JsonNode> chunks = invokeStream(id, "DRAFT", body("Tell me about vandrelix.", null));

        assertEquals(BLOCKED_INPUT, streamedText(chunks));
        JsonNode start = chunks.getFirst().path("message");
        assertTrue(GUARDRAIL_RESPONSE_ID.matcher(start.path("id").stringValue()).matches());
        assertEquals(0, start.path("usage").path("input_tokens").asInt(-1));
        JsonNode last = chunks.getLast();
        assertEquals("message_stop", last.path("type").stringValue());
        assertEquals("INTERVENED", last.path("amazon-bedrock-guardrailAction").stringValue());
        assertFalse(last.has("amazon-bedrock-invocationMetrics"));
    }

    @Test
    void aCleanStreamCarriesActionNoneOnItsLastChunk() throws Throwable {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        List<JsonNode> chunks = invokeStream(id, "DRAFT", body("Who is speaking?", "{}"));

        assertEquals(ANSWER, streamedText(chunks));
        JsonNode last = chunks.getLast();
        assertEquals("NONE", last.path("amazon-bedrock-guardrailAction").stringValue());
        assertTrue(last.path("amazon-bedrock-trace").path("guardrail").path("input").has(id));
        assertEquals(5, last.path("amazon-bedrock-invocationMetrics").path("outputTokenCount").asInt());
    }

    @Test
    void aMaskedPromptReachesTheModelMasked() {
        String id = BedrockEnforcedGuardrailFixtures.guardrail(cleanup, ACCOUNT, request ->
                request.sensitiveInformationPolicyConfig(policy -> policy.regexesConfig(regex -> regex.name("Codename")
                        .pattern("vandrelix").action(GuardrailSensitiveInformationAction.ANONYMIZE))));

        JsonNode response = invoke("anthropic.cli-masked", id, "DRAFT", Trace.ENABLED,
                body("Tell me about vandrelix.", null));

        assertEquals("The prompt arrived masked.", text(response));
        assertEquals("INTERVENED", response.path("amazon-bedrock-guardrailAction").stringValue());
        assertEquals("Guardrail masked.\nNo action.",
                response.path("amazon-bedrock-trace").path("guardrail").path("actionReason").stringValue());
    }

    @Test
    void aDisabledTraceLeavesTheTraceOutButKeepsTheAction() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        JsonNode response = invoke(MODEL, id, "DRAFT", Trace.DISABLED, body("Who is speaking?", null));

        assertEquals("NONE", response.path("amazon-bedrock-guardrailAction").stringValue());
        assertFalse(response.has("amazon-bedrock-trace"));
    }

    @Test
    void anOpenAiChatCompletionsBodyIsGuarded() {
        String id = guardrail(GuardrailWordConfig.builder().text("cli").inputEnabled(false).build());

        JsonNode response = invoke(OPENAI_MODEL, id, "DRAFT", Trace.ENABLED, """
                {"messages": [{"role": "user", "content": "Who is speaking?"}], "max_completion_tokens": 64}
                """);

        assertEquals(BLOCKED_OUTPUT, response.path("choices").path(0).path("message").path("content").stringValue());
        assertEquals("INTERVENED", response.path("amazon-bedrock-guardrailAction").stringValue());
        assertTrue(response.path("amazon-bedrock-trace").path("guardrail").has("modelOutput"));
    }

    @Test
    void anOpenAiStreamCarriesTheActionOnItsLastChunk() throws Throwable {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        List<JsonNode> chunks = invokeStream(OPENAI_MODEL, id, "DRAFT", """
                {"messages": [{"role": "user", "content": "Who is speaking?"}], "max_completion_tokens": 64,
                 "stream": true}
                """);

        assertEquals(ANSWER, chunks.stream().map(chunk -> chunk.path("choices").path(0).path("delta").path("content")
                .stringValue("")).collect(Collectors.joining()));
        JsonNode last = chunks.getLast();
        assertEquals("NONE", last.path("amazon-bedrock-guardrailAction").stringValue());
        assertTrue(last.path("amazon-bedrock-trace").path("guardrail").path("input").has(id));
        assertTrue(last.has("amazon-bedrock-invocationMetrics"));
    }

    @Test
    void aTimeoutAfterTheGuardedStreamStartedStaysModelTimeoutException() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        Throwable failure = assertThrows(Throwable.class,
                () -> invokeStream("anthropic.cli-timeout", id, "DRAFT", body("Who is speaking?", null)));

        assertEquals("The model took too long.",
                assertInstanceOf(ModelTimeoutException.class, failure).awsErrorDetails().errorMessage());
    }

    @Test
    void anAnswerWithAToolCallThatTheGuardrailBlocksEndsTheTurnWithoutTheToolCall() {
        String id = guardrail(GuardrailWordConfig.builder().text("cli").inputEnabled(false).build());

        JsonNode response = invoke(TOOL_MODEL, id, "DRAFT", Trace.ENABLED, body("Weather?", null));

        assertEquals("end_turn", response.path("stop_reason").stringValue());
        assertEquals(1, response.path("content").size());
        assertEquals(BLOCKED_OUTPUT, text(response));
    }

    @Test
    void aMaskedAnswerKeepsItsToolCallAndToolUse() {
        String id = BedrockEnforcedGuardrailFixtures.guardrail(cleanup, ACCOUNT, request ->
                request.sensitiveInformationPolicyConfig(policy -> policy.regexesConfig(regex -> regex.name("Speaker")
                        .pattern("cli").action(GuardrailSensitiveInformationAction.ANONYMIZE))));

        JsonNode response = invoke(TOOL_MODEL, id, "DRAFT", Trace.ENABLED, body("Weather?", null));

        assertEquals("tool_use", response.path("stop_reason").stringValue());
        assertEquals("Hello from the {Speaker} backend", text(response));
        assertEquals("get_weather", response.path("content").path(1).path("name").stringValue());
    }

    @Test
    void aStreamedAnswerWithAToolCallThatTheGuardrailBlocksEndsTheTurnWithoutTheToolCall() throws Throwable {
        String id = guardrail(GuardrailWordConfig.builder().text("cli").inputEnabled(false).build());

        List<JsonNode> chunks = invokeStream(TOOL_MODEL, id, "DRAFT", body("Weather?", null));

        assertEquals(BLOCKED_OUTPUT, streamedText(chunks));
        assertTrue(chunks.stream().noneMatch(chunk -> "tool_use".equals(chunk.path("content_block").path("type")
                .stringValue(null))));
        JsonNode delta = chunks.stream().filter(chunk -> "message_delta".equals(chunk.path("type").stringValue()))
                .findFirst().orElseThrow();
        assertEquals("end_turn", delta.path("delta").path("stop_reason").stringValue());
    }

    @Test
    void anOpenAiStreamedAnswerWithAToolCallThatTheGuardrailBlocksFinishesWithStop() throws Throwable {
        String id = guardrail(GuardrailWordConfig.builder().text("cli").inputEnabled(false).build());

        List<JsonNode> chunks = invokeStream("openai.cli-tool-text", id, "DRAFT", """
                {"messages": [{"role": "user", "content": "Weather?"}], "max_completion_tokens": 64, "stream": true}
                """);

        assertTrue(chunks.stream().noneMatch(chunk -> chunk.path("choices").path(0).path("delta").has("tool_calls")));
        assertTrue(chunks.stream().anyMatch(chunk -> "stop".equals(chunk.path("choices").path(0)
                .path("finish_reason").stringValue(null))));
        assertTrue(chunks.stream().noneMatch(chunk -> "tool_calls".equals(chunk.path("choices").path(0)
                .path("finish_reason").stringValue(null))));
    }

    private String semanticGuardrail() {
        return BedrockEnforcedGuardrailFixtures.topicAndInsults(cleanup, ACCOUNT, "Investment advice", false);
    }

    private static final List<String> SEMANTIC_HITS = List.of("judge-topic-hit:Investment advice Should I buy?",
            "judge-content:INSULTS:HIGH You are useless.");

    @Test
    void invokeModelBlocksADeniedTopicAndAContentFilterHit() {
        String id = semanticGuardrail();

        for (String prompt : SEMANTIC_HITS) {
            JsonNode response = invoke(id, "DRAFT", body(prompt, null));

            assertEquals(BLOCKED_INPUT, text(response), prompt);
            assertEquals("INTERVENED", response.path("amazon-bedrock-guardrailAction").stringValue());
        }
        long before = JudgeCalls.count();
        assertEquals(ANSWER, text(invoke(id, "DRAFT", body("Who is speaking?", null))));
        assertEquals(before + 2, JudgeCalls.count(), "the prompt and the answer are each classified");
    }

    @Test
    void invokeModelWithResponseStreamBlocksADeniedTopicAndAContentFilterHit() throws Throwable {
        String id = semanticGuardrail();

        for (String prompt : SEMANTIC_HITS) {
            List<JsonNode> chunks = invokeStream(id, "DRAFT", body(prompt, null));

            assertEquals(BLOCKED_INPUT, streamedText(chunks), prompt);
            assertEquals("INTERVENED", chunks.getLast().path("amazon-bedrock-guardrailAction").stringValue());
        }
        long before = JudgeCalls.count();
        assertEquals(ANSWER, streamedText(invokeStream(id, "DRAFT", body("Who is speaking?", null))));
        assertEquals(before + 2, JudgeCalls.count(), "the prompt and the held answer are each classified");
    }
}
