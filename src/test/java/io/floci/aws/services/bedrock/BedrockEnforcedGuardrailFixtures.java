package io.floci.aws.services.bedrock;

import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailRequest;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailResponse;
import software.amazon.awssdk.services.bedrock.model.GuardrailContentFilterType;
import software.amazon.awssdk.services.bedrock.model.GuardrailFilterStrength;
import software.amazon.awssdk.services.bedrock.model.GuardrailTopicType;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordConfig;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordPolicyConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;
import java.util.function.Consumer;

public final class BedrockEnforcedGuardrailFixtures {

    /** The {@code blockedInputMessaging} of a guardrail made by {@link #guardrail}. */
    public static final String BLOCKED_INPUT = "Prompt refused.";
    /** The {@code blockedOutputsMessaging} of a guardrail made by {@link #guardrail}. */
    public static final String BLOCKED_OUTPUT = "Reply refused.";

    /** The smallest policy a guardrail is created with, one custom word: AWS refuses a guardrail without a policy. */
    static final GuardrailWordPolicyConfig MINIMAL_WORD_POLICY = GuardrailWordPolicyConfig.builder()
            .wordsConfig(GuardrailWordConfig.builder().text("blocked").build()).build();

    private BedrockEnforcedGuardrailFixtures() {
    }

    /** A guardrail with {@link #MINIMAL_WORD_POLICY} under a fresh name. */
    static CreateGuardrailResponse createGuardrail(BedrockClient client) {
        return createGuardrail(client, "guardrail-" + UUID.randomUUID());
    }

    static CreateGuardrailResponse createGuardrail(BedrockClient client, String name) {
        return client.createGuardrail(r -> r.name(name)
                .blockedInputMessaging("blocked").blockedOutputsMessaging("blocked")
                .wordPolicyConfig(MINIMAL_WORD_POLICY));
    }

    /** A guardrail in {@code account}'s us-east-1 with {@code policy}, deleted by {@code cleanup} after the test. */
    public static String guardrail(PartitionCleanup cleanup, String account,
            Consumer<CreateGuardrailRequest.Builder> policy) {
        String id;
        try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), account, Region.US_EAST_1)) {
            id = client.createGuardrail(request -> policy.accept(request.name("guardrail-" + UUID.randomUUID()
                    .toString().substring(0, 8)).blockedInputMessaging(BLOCKED_INPUT)
                    .blockedOutputsMessaging(BLOCKED_OUTPUT))).guardrailId();
        }
        cleanup.register(() -> {
            try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), account, Region.US_EAST_1)) {
                client.deleteGuardrail(request -> request.guardrailIdentifier(id));
            }
        });
        return id;
    }

    /** A guardrail denying {@code topicName} (on input too unless {@code topicOnOutputOnly}) and filtering INSULTS. */
    public static String topicAndInsults(PartitionCleanup cleanup, String account, String topicName,
            boolean topicOnOutputOnly) {
        return guardrail(cleanup, account, request -> request
                .topicPolicyConfig(policy -> policy.topicsConfig(topic -> topic.name(topicName)
                        .definition("Advice about " + topicName + ".").examples("Tell me about " + topicName + ".")
                        .type(GuardrailTopicType.DENY).inputEnabled(!topicOnOutputOnly)))
                .contentPolicyConfig(policy -> policy.filtersConfig(filter -> filter
                        .type(GuardrailContentFilterType.INSULTS).inputStrength(GuardrailFilterStrength.HIGH)
                        .outputStrength(GuardrailFilterStrength.HIGH))));
    }

    /** {@link #guardrail(PartitionCleanup, String, Consumer)} with one custom word. */
    public static String guardrail(PartitionCleanup cleanup, String account, GuardrailWordConfig word) {
        return guardrail(cleanup, account, request -> request.wordPolicyConfig(policy -> policy.wordsConfig(word)));
    }

    /** A resource policy letting {@code account}'s root apply the guardrail. */
    static String applyGuardrailPolicy(String account, String guardrailArn) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},\
                "Action":"bedrock:ApplyGuardrail","Resource":"%s"}]}""".formatted(account, guardrailArn);
    }

    static Guardrail publish(BedrockService service, String region, ObjectNode request) {
        Guardrail draft = service.createGuardrail(request, region);
        return service.createGuardrailVersion(draft.getGuardrailId(), null, region);
    }

    static ObjectNode guardrailRequest(ObjectMapper mapper, String name, String inputMessage, String outputMessage) {
        ObjectNode request = mapper.createObjectNode().put("name", name).put("blockedInputMessaging", inputMessage)
                .put("blockedOutputsMessaging", outputMessage);
        return withMinimalPolicy(request);
    }

    /** {@link #MINIMAL_WORD_POLICY} added to a create or update body built as JSON. */
    static ObjectNode withMinimalPolicy(ObjectNode request) {
        request.putObject("wordPolicyConfig").putArray("wordsConfig").addObject().put("text", "blocked");
        return request;
    }

    static ObjectNode request(ObjectMapper mapper, String identifier, String version) {
        ObjectNode request = mapper.createObjectNode();
        request.putObject("guardrailInferenceConfig").put("guardrailIdentifier", identifier).put("guardrailVersion", version);
        return request;
    }

    static ObjectNode selectiveRequest(ObjectMapper mapper, String identifier, String version) {
        ObjectNode request = request(mapper, identifier, version);
        ObjectNode config = (ObjectNode) request.get("guardrailInferenceConfig");
        config.putObject("selectiveContentGuarding").put("system", "SELECTIVE");
        ObjectNode enforcement = config.putObject("modelEnforcement");
        enforcement.putArray("includedModels").add("ALL");
        enforcement.putArray("excludedModels");
        return request;
    }
}
