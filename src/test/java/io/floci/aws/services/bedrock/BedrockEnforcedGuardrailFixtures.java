package io.floci.aws.services.bedrock;

import io.floci.aws.services.bedrock.model.Guardrail;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailResponse;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordConfig;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordPolicyConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;

final class BedrockEnforcedGuardrailFixtures {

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
