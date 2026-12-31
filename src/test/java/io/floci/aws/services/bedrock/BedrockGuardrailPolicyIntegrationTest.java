package io.floci.aws.services.bedrock;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailRequest;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailResponse;
import software.amazon.awssdk.services.bedrock.model.GetGuardrailResponse;
import software.amazon.awssdk.services.bedrock.model.GuardrailContentFilterType;
import software.amazon.awssdk.services.bedrock.model.GuardrailContextualGroundingFilterType;
import software.amazon.awssdk.services.bedrock.model.GuardrailFilterStrength;
import software.amazon.awssdk.services.bedrock.model.GuardrailPiiEntityType;
import software.amazon.awssdk.services.bedrock.model.GuardrailSensitiveInformationAction;
import software.amazon.awssdk.services.bedrock.model.GuardrailTopicType;
import software.amazon.awssdk.services.bedrock.model.UpdateGuardrailRequest;
import software.amazon.awssdk.services.bedrock.model.ValidationException;

import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The guardrail policy rules the AWS model does not state, through the AWS SDK. Every message here is the one AWS
 * answered in ap-northeast-1 on 2026-12-17 (probes E3 to E19 and U1 to U4) or on 2026-12-18 (R1 to R4).
 */
@QuarkusTest
class BedrockGuardrailPolicyIntegrationTest {

    private static final String ACCOUNT = "741623800045";
    private static final String GROUNDING_THRESHOLD =
            "The Contextual Grounding policy grounding threshold cannot be greater than or equal to 1.";
    private static final String RELEVANCE_THRESHOLD =
            "The Contextual Grounding policy relevance threshold cannot be greater than or equal to 1.";

    private static BedrockClient client() {
        return AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    private static String name() {
        return "policy-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static CreateGuardrailRequest.Builder base(CreateGuardrailRequest.Builder request) {
        return request.name(name()).blockedInputMessaging("blocked").blockedOutputsMessaging("blocked");
    }

    private static void assertRefused(Runnable call, String message) {
        ValidationException error = assertThrows(ValidationException.class, call::run);
        assertEquals(400, error.statusCode());
        assertEquals(message, error.awsErrorDetails().errorMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-policy", "regex-paren", "regex-range", "prompt-attack", "duplicate-filter",
            "duplicate-pii", "duplicate-word", "long-word", "duplicate-topic", "duplicate-regex", "grounding-one",
            "relevance-one", "grounding-and-relevance-one"})
    void createRefusesWhatAwsRefuses(String rule) {
        Consumer<CreateGuardrailRequest.Builder> policies = switch (rule) {
            case "no-policy" -> r -> { };
            case "regex-paren" -> r -> r.sensitiveInformationPolicyConfig(s -> s.regexesConfig(x -> x.name("ids")
                    .pattern("(").action(GuardrailSensitiveInformationAction.BLOCK)));
            case "regex-range" -> r -> r.sensitiveInformationPolicyConfig(s -> s.regexesConfig(x -> x.name("ids")
                    .pattern("[a-").action(GuardrailSensitiveInformationAction.BLOCK)));
            case "prompt-attack" -> r -> r.contentPolicyConfig(c -> c.filtersConfig(f -> f
                    .type(GuardrailContentFilterType.PROMPT_ATTACK).inputStrength(GuardrailFilterStrength.HIGH)
                    .outputStrength(GuardrailFilterStrength.HIGH)));
            case "duplicate-filter" -> r -> r.contentPolicyConfig(c -> c.filtersConfig(
                    f -> f.type(GuardrailContentFilterType.HATE).inputStrength(GuardrailFilterStrength.HIGH)
                            .outputStrength(GuardrailFilterStrength.HIGH),
                    f -> f.type(GuardrailContentFilterType.HATE).inputStrength(GuardrailFilterStrength.LOW)
                            .outputStrength(GuardrailFilterStrength.LOW)));
            case "duplicate-pii" -> r -> r.sensitiveInformationPolicyConfig(s -> s.piiEntitiesConfig(
                    p -> p.type(GuardrailPiiEntityType.EMAIL).action(GuardrailSensitiveInformationAction.BLOCK),
                    p -> p.type(GuardrailPiiEntityType.EMAIL).action(GuardrailSensitiveInformationAction.BLOCK)));
            case "duplicate-word" -> r -> r.wordPolicyConfig(w -> w.wordsConfig(x -> x.text("Forbidden"),
                    x -> x.text("forbidden")));
            case "long-word" -> r -> r.wordPolicyConfig(w -> w.wordsConfig(x -> x.text("w".repeat(101))));
            case "duplicate-topic" -> r -> r.topicPolicyConfig(t -> t.topicsConfig(
                    x -> x.name("Investments").definition("one").type(GuardrailTopicType.DENY),
                    x -> x.name("Investments").definition("two").type(GuardrailTopicType.DENY)));
            case "duplicate-regex" -> r -> r.sensitiveInformationPolicyConfig(s -> s.regexesConfig(
                    x -> x.name("ids").pattern("[0-9]+").action(GuardrailSensitiveInformationAction.BLOCK),
                    x -> x.name("ids").pattern("[a-z]+").action(GuardrailSensitiveInformationAction.BLOCK)));
            case "grounding-one" -> r -> r.contextualGroundingPolicyConfig(g -> g.filtersConfig(f -> f
                    .type(GuardrailContextualGroundingFilterType.GROUNDING).threshold(1.0)));
            case "relevance-one" -> r -> r.contextualGroundingPolicyConfig(g -> g.filtersConfig(f -> f
                    .type(GuardrailContextualGroundingFilterType.RELEVANCE).threshold(1.0)));
            case "grounding-and-relevance-one" -> r -> r.contextualGroundingPolicyConfig(g -> g.filtersConfig(
                    f -> f.type(GuardrailContextualGroundingFilterType.GROUNDING).threshold(1.0),
                    f -> f.type(GuardrailContextualGroundingFilterType.RELEVANCE).threshold(1.0)));
            default -> throw new IllegalArgumentException(rule);
        };
        String message = switch (rule) {
            case "no-policy" -> "Guardrail must have at least one policy.";
            case "regex-paren", "regex-range" -> "Regex pattern is invalid.";
            case "prompt-attack" -> "PROMPT ATTACK content filter strength for response must be NONE.";
            case "duplicate-filter" -> "Content policy must not include duplicate filters.";
            case "duplicate-pii" -> "The PII entity configs cannot have duplicates.";
            case "duplicate-word" -> "Custom words cannot have case-insensitive duplicates.";
            case "long-word" -> "The custom word length in this Word policy exceeds quota limit.";
            case "duplicate-topic" -> "Topic policy topic names are not unique.";
            case "duplicate-regex" -> "All regex names must be unique.";
            case "grounding-one" -> GROUNDING_THRESHOLD;
            case "relevance-one" -> RELEVANCE_THRESHOLD;
            default -> GROUNDING_THRESHOLD + "\n" + RELEVANCE_THRESHOLD;
        };
        try (BedrockClient client = client()) {
            CreateGuardrailRequest.Builder request = base(CreateGuardrailRequest.builder());
            policies.accept(request);
            String requested = request.build().name();

            assertRefused(() -> client.createGuardrail(request.build()), message);
            assertTrue(client.listGuardrails(r -> { }).guardrails().stream()
                    .noneMatch(guardrail -> requested.equals(guardrail.name())), "nothing is stored");
        }
    }

    @Test
    void createAcceptsWhatAwsAccepts() {
        try (BedrockClient client = client()) {
            CreateGuardrailResponse created = client.createGuardrail(base(CreateGuardrailRequest.builder())
                    .sensitiveInformationPolicyConfig(s -> s.piiEntitiesConfig(p -> p.type(GuardrailPiiEntityType.EMAIL)
                            .action(GuardrailSensitiveInformationAction.NONE)
                            .inputAction(GuardrailSensitiveInformationAction.BLOCK)))
                    .wordPolicyConfig(w -> w.wordsConfig(x -> x.text("quiet").inputEnabled(false)
                            .outputEnabled(false)))
                    .contextualGroundingPolicyConfig(g -> g.filtersConfig(
                            f -> f.type(GuardrailContextualGroundingFilterType.GROUNDING).threshold(0.99),
                            f -> f.type(GuardrailContextualGroundingFilterType.RELEVANCE).threshold(0.99)))
                    .build());
            try {
                GetGuardrailResponse read = client.getGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
                assertEquals(0.99, read.contextualGroundingPolicy().filters().get(0).threshold());
                assertEquals(0.99, read.contextualGroundingPolicy().filters().get(1).threshold());
            } finally {
                client.deleteGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"regex", "prompt-attack", "duplicate-topic", "no-policy"})
    void updateRefusesWhatAwsRefusesAndLeavesTheGuardrailUnchanged(String rule) {
        try (BedrockClient client = client()) {
            CreateGuardrailResponse created = client.createGuardrail(base(CreateGuardrailRequest.builder())
                    .topicPolicyConfig(t -> t.topicsConfig(x -> x.name("Investments").definition("Investment advice")
                            .type(GuardrailTopicType.DENY)))
                    .build());
            try {
                GetGuardrailResponse before = client.getGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
                UpdateGuardrailRequest.Builder update = UpdateGuardrailRequest.builder()
                        .guardrailIdentifier(created.guardrailId()).name(before.name())
                        .blockedInputMessaging("changed").blockedOutputsMessaging("changed");
                String message = switch (rule) {
                    case "regex" -> {
                        update.sensitiveInformationPolicyConfig(s -> s.regexesConfig(x -> x.name("ids").pattern("(")
                                .action(GuardrailSensitiveInformationAction.BLOCK)));
                        yield "Regex pattern is invalid.";
                    }
                    case "prompt-attack" -> {
                        update.contentPolicyConfig(c -> c.filtersConfig(f -> f
                                .type(GuardrailContentFilterType.PROMPT_ATTACK)
                                .inputStrength(GuardrailFilterStrength.HIGH)
                                .outputStrength(GuardrailFilterStrength.HIGH)));
                        yield "PROMPT ATTACK content filter strength for response must be NONE.";
                    }
                    case "duplicate-topic" -> {
                        update.topicPolicyConfig(t -> t.topicsConfig(
                                x -> x.name("Crypto").definition("one").type(GuardrailTopicType.DENY),
                                x -> x.name("Crypto").definition("two").type(GuardrailTopicType.DENY)));
                        yield "Topic policy topic names are not unique.";
                    }
                    default -> "Guardrail must have at least one policy.";
                };

                assertRefused(() -> client.updateGuardrail(update.build()), message);

                GetGuardrailResponse after = client.getGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
                assertEquals(before.name(), after.name());
                assertEquals(before.blockedInputMessaging(), after.blockedInputMessaging());
                assertEquals(before.blockedOutputsMessaging(), after.blockedOutputsMessaging());
                assertEquals(before.topicPolicy(), after.topicPolicy());
                assertEquals(before.contentPolicy(), after.contentPolicy());
                assertEquals(before.sensitiveInformationPolicy(), after.sensitiveInformationPolicy());
                assertEquals(before.updatedAt(), after.updatedAt());
            } finally {
                client.deleteGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
            }
        }
    }
}
