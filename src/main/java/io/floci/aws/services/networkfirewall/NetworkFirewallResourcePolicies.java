package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.StoredPolicyForm;
import io.floci.core.storage.InMemoryStorage;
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
import java.util.Map;
import java.util.Optional;

/** The resource policies of rule groups, firewall policies and firewalls, by the resource's ARN. */
final class NetworkFirewallResourcePolicies {

    private final StorageBackend<String, String> policies;
    // The unique id each policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them
    // when the policy is saved, by the resource's ARN.
    private final StorageBackend<String, Map<String, String>> principalIds;
    private final ObjectReader reader;
    /** Keeps the principals a resource policy names by unique id; none outside a running emulator. */
    private final IamService iamService;

    NetworkFirewallResourcePolicies(StorageBackend<String, String> policies, ObjectMapper objectMapper) {
        this(policies, new InMemoryStorage<>(), objectMapper, null);
    }

    NetworkFirewallResourcePolicies(StorageBackend<String, String> policies,
                                    StorageBackend<String, Map<String, String>> principalIds,
                                    ObjectMapper objectMapper, IamService iamService) {
        this.policies = policies;
        this.principalIds = principalIds;
        this.reader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.iamService = iamService;
    }

    void put(String resourceArn, String policy) {
        String normalized = normalized(policy, AwsArnUtils.parse(resourceArn).partition());
        policies.put(resourceArn, normalized);
        Map<String, String> kept = iamService == null ? Map.of() : iamService.keptPolicyPrincipals(normalized);
        if (kept.isEmpty()) {
            principalIds.delete(resourceArn);
        } else {
            principalIds.put(resourceArn, kept);
        }
    }

    /**
     * The policy of the resource as it is shown, by the ids it keeps: a role or user deleted since by its unique id, as
     * the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    Optional<String> get(String resourceArn) {
        return policies.get(resourceArn).map(policy -> iamService == null ? policy
                : iamService.resourcePolicyAsKept(policy, principalIds.get(resourceArn).orElse(null)));
    }

    void delete(String resourceArn) {
        policies.delete(resourceArn);
        principalIds.delete(resourceArn);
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
