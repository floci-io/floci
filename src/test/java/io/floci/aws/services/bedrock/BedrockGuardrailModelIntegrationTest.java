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
import software.amazon.awssdk.services.bedrock.model.GuardrailContentFilterConfig;
import software.amazon.awssdk.services.bedrock.model.GuardrailFilterStrength;
import software.amazon.awssdk.services.bedrock.model.GuardrailRegexConfig;
import software.amazon.awssdk.services.bedrock.model.GuardrailSensitiveInformationAction;
import software.amazon.awssdk.services.bedrock.model.GuardrailTopicConfig;
import software.amazon.awssdk.services.bedrock.model.GuardrailTopicType;
import software.amazon.awssdk.services.bedrock.model.UpdateGuardrailRequest;
import software.amazon.awssdk.services.bedrock.model.ValidationException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code CreateGuardrail} and {@code UpdateGuardrail} checked against the AWS model's constraints and the places AWS
 * departs from it, through the AWS SDK. Every message here is the one AWS answered in ap-northeast-1 on 2026-12-17
 * (probes E1, E13, E14, E16, U2, H1 to H4), and the regex quota is the one the aws-emulator-evaluation-suite check
 * {@code guardrail-regexes-over-max-count-rejected} pins (REGEX31), and the filter strengths are listed in the order
 * {@code create-guardrail-prompt-attack-input-strength-outside-enum-rejected} pins (STRENGTH). The custom word quota (E15) is pinned in
 * {@code BedrockGuardrailPolicyIntegrationTest}.
 */
@QuarkusTest
class BedrockGuardrailModelIntegrationTest {

    private static final String ACCOUNT = "741623800045";

    private static final String QUOTED_FILTER = "GuardrailContentFilterConfig(type=*** REDACTED ***, "
            + "inputStrength=*** REDACTED ***, outputStrength=*** REDACTED ***, inputModalities=*** REDACTED ***, "
            + "outputModalities=*** REDACTED ***, inputAction=*** REDACTED ***, outputAction=*** REDACTED ***, "
            + "inputEnabled=null, outputEnabled=null)";

    private static BedrockClient client() {
        return AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    private static String name() {
        return "model-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static CreateGuardrailRequest.Builder base() {
        return CreateGuardrailRequest.builder().name(name()).blockedInputMessaging("blocked")
                .blockedOutputsMessaging("blocked");
    }

    private static GuardrailTopicConfig topic(String name) {
        return GuardrailTopicConfig.builder().name(name).definition("Investment advice")
                .type(GuardrailTopicType.DENY).build();
    }

    private static GuardrailContentFilterConfig filter(String type) {
        return GuardrailContentFilterConfig.builder().type(type).inputStrength(GuardrailFilterStrength.HIGH)
                .outputStrength(GuardrailFilterStrength.HIGH).build();
    }

    private static void assertRefused(Runnable call, String message) {
        ValidationException error = assertThrows(ValidationException.class, call::run);
        assertEquals(400, error.statusCode());
        assertEquals(message, error.awsErrorDetails().errorMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"E1", "E13", "E14", "E16", "H1", "H2", "H4", "REGEX31", "STRENGTH"})
    void createAnswersWhatAwsAnswers(String probe) {
        Consumer<CreateGuardrailRequest.Builder> shape = switch (probe) {
            case "E1" -> r -> r.topicPolicyConfig(t -> t.topicsConfig(topic("Investments").toBuilder()
                    .inputAction("FOO").build()));
            case "E13" -> r -> r.name("n".repeat(51)).topicPolicyConfig(t -> t.topicsConfig(
                    topic("Investments").toBuilder().type("FOO").build()));
            case "E14" -> r -> r.wordPolicyConfig(w -> w.wordsConfig(new ArrayList<>()));
            case "E16" -> r -> r.contentPolicyConfig(c -> c.filtersConfig(f -> f.type("HATE")
                    .inputStrength(GuardrailFilterStrength.HIGH)));
            case "H1" -> r -> {
                List<GuardrailTopicConfig> topics = new ArrayList<>();
                for (int i = 0; i < 31; i++) {
                    topics.add(topic("Topic" + i));
                }
                r.topicPolicyConfig(t -> t.topicsConfig(topics));
            };
            case "H2" -> r -> r.contentPolicyConfig(c -> c.filtersConfig(filter("SEXUAL"), filter("VIOLENCE"),
                    filter("HATE"), filter("INSULTS"), filter("MISCONDUCT"), filter("SEXUAL"), filter("VIOLENCE")));
            case "H4" -> r -> r.topicPolicyConfig(t -> t.topicsConfig(topic("Investments").toBuilder()
                    .examples("example 0", "example 1", "example 2", "example 3", "example 4", "example 5")
                    .build()));
            case "REGEX31" -> r -> {
                List<GuardrailRegexConfig> regexes = new ArrayList<>();
                for (int i = 0; i < 31; i++) {
                    regexes.add(GuardrailRegexConfig.builder().name("r" + i).pattern("ORD-" + i)
                            .action(GuardrailSensitiveInformationAction.ANONYMIZE).build());
                }
                r.sensitiveInformationPolicyConfig(c -> c.regexesConfig(regexes));
            };
            case "STRENGTH" -> r -> r.contentPolicyConfig(c -> c.filtersConfig(f -> f.type("PROMPT_ATTACK")
                    .inputStrength("EXTREME").outputStrength(GuardrailFilterStrength.NONE)));
            default -> throw new IllegalArgumentException(probe);
        };
        String message = switch (probe) {
            case "E1" -> "1 validation error detected: Value at "
                    + "'topicPolicyConfig.topicsConfig.1.member.inputAction' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [BLOCK, NONE]";
            case "E13" -> "2 validation errors detected: Value at 'name' failed to satisfy constraint: "
                    + "Member must have length less than or equal to 50; Value at "
                    + "'topicPolicyConfig.topicsConfig.1.member.type' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [ALLOW, DENY]";
            case "E14" -> "1 validation error detected: Value '[]' at 'wordPolicyConfig.wordsConfig' failed to "
                    + "satisfy constraint: Member must have length greater than or equal to 1";
            case "E16" -> "1 validation error detected: Value at "
                    + "'contentPolicyConfig.filtersConfig.1.member.outputStrength' failed to satisfy constraint: "
                    + "Member must not be null";
            case "H1" -> "Number of topics in topic policy exceeds quota limit.";
            case "H2" -> "1 validation error detected: Value '" + Collections.nCopies(7, QUOTED_FILTER)
                    + "' at 'contentPolicyConfig.filtersConfig' failed to satisfy constraint: "
                    + "Member must have length less than or equal to 6";
            case "H4" -> "Number of examples in topic policy exceeds quota limit.";
            case "REGEX31" -> "Number of regexes in sensitive information policy exceeds quota limit.";
            case "STRENGTH" -> "1 validation error detected: Value at "
                    + "'contentPolicyConfig.filtersConfig.1.member.inputStrength' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [HIGH, LOW, MEDIUM, NONE]";
            default -> throw new IllegalArgumentException(probe);
        };
        try (BedrockClient client = client()) {
            CreateGuardrailRequest.Builder request = base();
            shape.accept(request);
            String requested = request.build().name();

            assertRefused(() -> client.createGuardrail(request.build()), message);
            assertTrue(client.listGuardrails(r -> { }).guardrails().stream()
                    .noneMatch(guardrail -> requested.equals(guardrail.name())), "nothing is stored");
        }
    }

    @Test
    void createAcceptsElevenRegexesAndAnAllowTopic() {
        // H3, and ALLOW from the enum AWS listed in E13.
        List<GuardrailRegexConfig> regexes = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            regexes.add(GuardrailRegexConfig.builder().name("r" + i).pattern("ORD-" + i)
                    .action(GuardrailSensitiveInformationAction.ANONYMIZE).build());
        }
        try (BedrockClient client = client()) {
            CreateGuardrailResponse created = client.createGuardrail(base()
                    .sensitiveInformationPolicyConfig(s -> s.regexesConfig(regexes))
                    .topicPolicyConfig(t -> t.topicsConfig(topic("Investments").toBuilder().type("ALLOW").build()))
                    .build());
            try {
                GetGuardrailResponse read = client.getGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
                assertEquals(11, read.sensitiveInformationPolicy().regexes().size());
                assertEquals("ALLOW", read.topicPolicy().topics().get(0).typeAsString());
            } finally {
                client.deleteGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
            }
        }
    }

    @Test
    void updateAnswersTheModelAndLeavesTheGuardrailUnchanged() {
        // U2
        try (BedrockClient client = client()) {
            CreateGuardrailResponse created = client.createGuardrail(base()
                    .topicPolicyConfig(t -> t.topicsConfig(topic("Investments"))).build());
            try {
                GetGuardrailResponse before = client.getGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
                UpdateGuardrailRequest update = UpdateGuardrailRequest.builder()
                        .guardrailIdentifier(created.guardrailId()).name(before.name())
                        .blockedInputMessaging("changed").blockedOutputsMessaging("changed")
                        .topicPolicyConfig(t -> t.topicsConfig(topic("Investments").toBuilder()
                                .inputAction("FOO").build()))
                        .build();

                assertRefused(() -> client.updateGuardrail(update), "1 validation error detected: Value at "
                        + "'topicPolicyConfig.topicsConfig.1.member.inputAction' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [BLOCK, NONE]");

                GetGuardrailResponse after = client.getGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
                assertEquals(before.blockedInputMessaging(), after.blockedInputMessaging());
                assertEquals(before.updatedAt(), after.updatedAt());
            } finally {
                client.deleteGuardrail(r -> r.guardrailIdentifier(created.guardrailId()));
            }
        }
    }
}
