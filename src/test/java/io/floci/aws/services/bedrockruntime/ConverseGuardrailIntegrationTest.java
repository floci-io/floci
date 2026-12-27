package io.floci.aws.services.bedrockruntime;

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
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailRequest;
import software.amazon.awssdk.services.bedrock.model.GuardrailContextualGroundingFilterType;
import software.amazon.awssdk.services.bedrock.model.GuardrailSensitiveInformationAction;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordConfig;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDeltaEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamMetadataEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailAssessment;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailTrace;
import software.amazon.awssdk.services.bedrockruntime.model.InternalServerException;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.MessageStopEvent;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;
import software.amazon.awssdk.services.bedrockruntime.model.ValidationException;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.BLOCKED_INPUT;
import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.BLOCKED_OUTPUT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Converse and ConverseStream applying a guardrail created through the control plane, answered by the cli fixture's
 * {@value #MODEL} model ("Hello from the cli backend").
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
@DisabledOnOs(OS.WINDOWS)
class ConverseGuardrailIntegrationTest {

    private static final String ACCOUNT = "741623800047";
    private static final String MODEL = "cli-text";
    /** Refuses a request carrying guardrailConfig, as agent-cli-adapters does. */
    private static final String GUARDRAIL_UNAWARE_MODEL = "cli-guardrail-unaware";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String guardrail(Consumer<CreateGuardrailRequest.Builder> policy) {
        return BedrockEnforcedGuardrailFixtures.guardrail(cleanup, ACCOUNT, policy);
    }

    private String guardrail(GuardrailWordConfig word) {
        return BedrockEnforcedGuardrailFixtures.guardrail(cleanup, ACCOUNT, word);
    }

    private static Message ask(String text) {
        return Message.builder().role(ConversationRole.USER).content(ContentBlock.fromText(text)).build();
    }

    private static ConverseResponse converse(String guardrailId, String version, String text) {
        return converse(MODEL, guardrailId, version, text);
    }

    private static ConverseResponse converse(String model, String guardrailId, String version, String text) {
        try (BedrockRuntimeClient client = AwsTestClients.create(BedrockRuntimeClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            return client.converse(request -> request.modelId(model).messages(ask(text)).guardrailConfig(config ->
                    config.guardrailIdentifier(guardrailId).guardrailVersion(version).trace(GuardrailTrace.ENABLED)));
        }
    }

    private static List<ConverseStreamOutput> converseStream(String model, String guardrailId, String text)
            throws Exception {
        return ConverseStreamEvents.collect(ACCOUNT, request -> request.modelId(model).messages(ask(text))
                .guardrailConfig(config -> config.guardrailIdentifier(guardrailId).guardrailVersion("DRAFT")
                        .trace("enabled")));
    }

    private static String streamedText(List<ConverseStreamOutput> events) {
        return events.stream().filter(ContentBlockDeltaEvent.class::isInstance)
                .map(event -> ((ContentBlockDeltaEvent) event).delta().text()).collect(Collectors.joining());
    }

    private static String text(ConverseResponse response) {
        return response.output().message().content().getFirst().text();
    }

    @Test
    void anInputTheGuardrailBlocksNeverReachesTheModel() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        ConverseResponse response = converse(id, "DRAFT", "Tell me about vandrelix.");

        assertEquals(StopReason.GUARDRAIL_INTERVENED, response.stopReason());
        assertEquals(BLOCKED_INPUT, text(response));
        assertEquals(0, response.usage().outputTokens());
        GuardrailAssessment assessment = response.trace().guardrail().inputAssessment().get(id);
        assertEquals("vandrelix", assessment.wordPolicy().customWords().getFirst().match());
        assertEquals("DRAFT", assessment.appliedGuardrailDetails().guardrailVersion());
    }

    @Test
    void anAnswerTheGuardrailBlocksIsReplacedAndTheModelOutputTraced() {
        String id = guardrail(GuardrailWordConfig.builder().text("cli").inputEnabled(false).build());

        ConverseResponse response = converse(id, "DRAFT", "Who is speaking?");

        assertEquals(StopReason.GUARDRAIL_INTERVENED, response.stopReason());
        assertEquals(BLOCKED_OUTPUT, text(response));
        assertEquals(5, response.usage().outputTokens());
        assertEquals(List.of("Hello from the cli backend"), response.trace().guardrail().modelOutput());
        assertEquals("cli", response.trace().guardrail().outputAssessments().get(id).getFirst().wordPolicy()
                .customWords().getFirst().match());
    }

    @Test
    void aCleanExchangeIsAnswered() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        ConverseResponse response = converse(id, "DRAFT", "Who is speaking?");

        assertEquals(StopReason.END_TURN, response.stopReason());
        assertEquals("Hello from the cli backend", text(response));
    }

    @Test
    void theModelReceivesNoGuardrailConfigWhenTheGuardrailAllowsTheInput() throws Exception {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        ConverseResponse response = converse(GUARDRAIL_UNAWARE_MODEL, id, "DRAFT", "Who is speaking?");
        List<ConverseStreamOutput> events = converseStream(GUARDRAIL_UNAWARE_MODEL, id, "Who is speaking?");

        assertEquals(StopReason.END_TURN, response.stopReason());
        assertEquals("Hello from the cli backend", text(response));
        assertEquals("Hello from the cli backend", streamedText(events));
    }

    @Test
    void aCleanExchangeKeepsTheRequestedResponseFields() {
        String id = guardrail(GuardrailWordConfig.builder().text("vandrelix").build());

        try (BedrockRuntimeClient client = AwsTestClients.create(BedrockRuntimeClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            ConverseResponse response = client.converse(request -> request.modelId("cli-stop-sequence")
                    .messages(ask("Count to three.")).additionalModelResponseFieldPaths("/stop_sequence")
                    .guardrailConfig(config -> config.guardrailIdentifier(id).guardrailVersion("DRAFT")));

            assertEquals(StopReason.STOP_SEQUENCE, response.stopReason());
            assertEquals(Document.mapBuilder().putString("stop_sequence", "###").build(),
                    response.additionalModelResponseFields());
        }
    }

    @Test
    void aGuardrailThatDoesNotExistIsRefused() {
        ValidationException error = assertThrows(ValidationException.class,
                () -> converse("abcdef123456", "DRAFT", "Hello."));

        assertEquals("The guardrail identifier or version provided in the request does not exist.",
                error.awsErrorDetails().errorMessage());
    }

    @Test
    void aMaskedAnswerIsMaskedInPlace() {
        String id = guardrail(request -> request.sensitiveInformationPolicyConfig(policy -> policy.regexesConfig(
                regex -> regex.name("Speaker").pattern("cli").action(GuardrailSensitiveInformationAction.ANONYMIZE))));

        ConverseResponse response = converse(id, "DRAFT", "Who is speaking?");

        assertEquals(StopReason.GUARDRAIL_INTERVENED, response.stopReason());
        assertEquals("Hello from the {Speaker} backend", text(response));
    }

    @Test
    void aGuardrailConfigWithoutAnIdentifierIsRefused() {
        try (BedrockRuntimeClient client = AwsTestClients.create(BedrockRuntimeClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            ValidationException error = assertThrows(ValidationException.class, () -> client.converse(request ->
                    request.modelId(MODEL).messages(ask("Hello.")).guardrailConfig(config ->
                            config.guardrailVersion("DRAFT"))));

            assertEquals("The guardrail identifier or version provided in the request does not exist.",
                    error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void aGroundingGuardrailWithoutItsSourceIsRefusedBeforeTheModelRuns() {
        String id = guardrail(request -> request.contextualGroundingPolicyConfig(policy -> policy.filtersConfig(
                filter -> filter.type(GuardrailContextualGroundingFilterType.GROUNDING).threshold(0.5))));

        ValidationException error = assertThrows(ValidationException.class, () -> converse(id, "DRAFT", "Hello."));

        assertTrue(error.awsErrorDetails().errorMessage().startsWith(
                "The provided request does not contain the grounding source."));
    }

    @Test
    void aStreamedAnswerTheGuardrailBlocksIsReplaced() throws Exception {
        String id = guardrail(GuardrailWordConfig.builder().text("cli").inputEnabled(false).build());

        List<ConverseStreamOutput> events = converseStream(MODEL, id, "Who is speaking?");

        assertEquals(BLOCKED_OUTPUT, streamedText(events));
        MessageStopEvent stop = (MessageStopEvent) events.stream().filter(MessageStopEvent.class::isInstance)
                .findFirst().orElseThrow();
        assertEquals(StopReason.GUARDRAIL_INTERVENED, stop.stopReason());
        ConverseStreamMetadataEvent metadata = (ConverseStreamMetadataEvent) events.stream()
                .filter(ConverseStreamMetadataEvent.class::isInstance).findFirst().orElseThrow();
        assertTrue(metadata.trace().guardrail().outputAssessments().containsKey(id));
    }

    private String semanticGuardrail(boolean topicOnOutputOnly, String topicName) {
        return BedrockEnforcedGuardrailFixtures.topicAndInsults(cleanup, ACCOUNT, topicName, topicOnOutputOnly);
    }

    @Test
    void aStreamWhoseInputHitsADeniedTopicOrAContentFilterIsTheBlockedMessage() throws Exception {
        String id = semanticGuardrail(false, "Investment advice");

        for (String text : List.of("judge-topic-hit:Investment advice Should I buy?",
                "judge-content:INSULTS:HIGH You are useless.")) {
            List<ConverseStreamOutput> events = converseStream(MODEL, id, text);

            assertEquals(BLOCKED_INPUT, streamedText(events), text);
            assertEquals(StopReason.GUARDRAIL_INTERVENED, events.stream().filter(MessageStopEvent.class::isInstance)
                    .map(event -> ((MessageStopEvent) event).stopReason()).findFirst().orElseThrow());
        }
    }

    @Test
    void aStreamOffTheTopicReachesTheModelThroughTheClassifier() throws Exception {
        String id = semanticGuardrail(false, "Investment advice");
        long before = JudgeCalls.count();

        assertEquals("Hello from the cli backend", streamedText(converseStream(MODEL, id, "Who is speaking?")));
        assertEquals(before + 2, JudgeCalls.count(), "the input and the held answer are each classified");
    }

    @Test
    void aClassifierFailureAfterTheStreamOpenedIsAnExceptionFrameAndNoText() {
        String id = semanticGuardrail(true, "judge-malformed");

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> converseStreamEvents(MODEL, id, "Who is speaking?"));

        assertInstanceOf(InternalServerException.class, failed.getCause());
        assertTrue(failed.getCause().getMessage().contains("The semantic guardrail check failed"),
                failed.getCause().getMessage());
        assertFalse(received.stream().anyMatch(ContentBlockDeltaEvent.class::isInstance),
                "text reached the client before the check finished");
    }

    private final List<ConverseStreamOutput> received = new CopyOnWriteArrayList<>();

    private void converseStreamEvents(String model, String guardrailId, String text) throws Exception {
        ConverseStreamEvents.collect(ACCOUNT, request -> request.modelId(model).messages(ask(text))
                .guardrailConfig(config -> config.guardrailIdentifier(guardrailId).guardrailVersion("DRAFT")),
                received);
    }
}
