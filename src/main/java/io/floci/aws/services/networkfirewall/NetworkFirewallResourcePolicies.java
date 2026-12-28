package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.StoredPolicyForm;
import io.floci.core.storage.StorageBackend;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

/** The resource policies of rule groups, firewall policies and firewalls, by the resource's ARN. */
final class NetworkFirewallResourcePolicies {

    private final StorageBackend<String, String> policies;
    private final ObjectReader reader;

    NetworkFirewallResourcePolicies(StorageBackend<String, String> policies, ObjectMapper objectMapper) {
        this.policies = policies;
        this.reader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    void put(String resourceArn, String policy) {
        policies.put(resourceArn, normalized(policy, AwsArnUtils.parse(resourceArn).partition()));
    }

    Optional<String> get(String resourceArn) {
        return policies.get(resourceArn);
    }

    void delete(String resourceArn) {
        policies.delete(resourceArn);
    }

    /** The policy as AWS returns it, with an account ID principal written as the ARN of that account. */
    private String normalized(String policy, String partition) {
        JsonNode document;
        try {
            document = reader.readTree(policy);
        } catch (JacksonException e) {
            throw malformed();
        }
        if (!document.isObject() || PolicyDocument.statementsOf(document).isEmpty()) {
            throw malformed();
        }
        for (JsonNode statement : PolicyDocument.statementsOf(document)) {
            if (!isComplete(statement)) {
                throw malformed();
            }
            if (statement.path("Principal") instanceof ObjectNode principal && principal.has("AWS")) {
                principal.set("AWS", principals(principal.get("AWS"), partition));
            }
        }
        return document.toString();
    }

    /** Whether the statement has an effect and says who may do what to which resource. */
    private static boolean isComplete(JsonNode statement) {
        String effect = JsonNodes.asText(statement.path("Effect"));
        return ("Allow".equals(effect) || "Deny".equals(effect))
                && (namesTexts(statement.path("Action")) || namesTexts(statement.path("NotAction")))
                && (namesTexts(statement.path("Resource")) || namesTexts(statement.path("NotResource")))
                && (namesPrincipal(statement.path("Principal")) || namesPrincipal(statement.path("NotPrincipal")));
    }

    /** Whether {@code value} is a text or a list of texts, none of them blank. */
    private static boolean namesTexts(JsonNode value) {
        List<String> texts = value.isString() ? List.of(JsonNodes.asText(value))
                : value.valueStream().map(text -> text.isString() ? JsonNodes.asText(text) : "").toList();
        return !texts.isEmpty() && texts.stream().noneMatch(String::isBlank);
    }

    private static boolean namesPrincipal(JsonNode principal) {
        return principal.isObject()
                ? !principal.isEmpty() && principal.valueStream().allMatch(NetworkFirewallResourcePolicies::namesTexts)
                : "*".equals(JsonNodes.asText(principal));
    }

    private static JsonNode principals(JsonNode value, String partition) {
        if (value.isArray()) {
            ArrayNode each = JsonNodeFactory.instance.arrayNode();
            value.forEach(principal -> each.add(principals(principal, partition)));
            return each;
        }
        String text = JsonNodes.asText(value);
        return JsonNodeFactory.instance.stringNode(StoredPolicyForm.accountAsRoot(partition, text));
    }

    private static AwsException malformed() {
        return new AwsException("InvalidResourcePolicyException", "The resource policy is not a valid IAM policy "
                + "document.", 400);
    }
}
