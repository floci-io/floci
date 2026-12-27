package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * The policies AWS's SAM translator writes into the template it generates, from {@code aws/sam-policies.json}, which
 * {@code tools/aws/fetch_sam_policies.py} vendors from the translator's source.
 */
final class SamPolicies {

    static final String RESOURCE = "aws/sam-policies.json";
    private static final JsonNode TABLE = VendoredResources.read(RESOURCE, "SAM policies",
            input -> JacksonConfig.jsonMapper().readTree(input));
    private static final String LOGICAL_ID = "${logical_id}";

    private SamPolicies() {
    }

    /** The trust policy of the execution role SAM creates for a function. */
    static JsonNode functionTrustPolicy() {
        return given(TABLE, "rolePolicies", "lambda_assume_role_policy").deepCopy();
    }

    /**
     * The inline policy SAM adds to a function's execution role for an asynchronous invocation destination of
     * {@code type}, reaching {@code destination}, with {@code logicalId} in its name.
     */
    static JsonNode destinationPolicy(String type, String logicalId, JsonNode destination) {
        String method = given(TABLE, "destinationPolicies", type).asString();
        return filled(given(TABLE, "rolePolicies", method), logicalId, destination);
    }

    /** The action of the function permission the translator's {@code method}, {@code <class>.<method>}, makes. */
    static String permissionAction(String method) {
        return given(TABLE, "functionPermissions", method).path("Action").asString();
    }

    /** {@code policy} with the parameters its method takes: the logical id where it is named, else the destination. */
    private static JsonNode filled(JsonNode policy, String logicalId, JsonNode destination) {
        if (policy.isObject()) {
            ObjectNode object = JsonNodeFactory.instance.objectNode();
            for (Map.Entry<String, JsonNode> member : policy.properties()) {
                object.set(member.getKey(), filled(member.getValue(), logicalId, destination));
            }
            return object;
        }
        if (policy.isArray()) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode();
            policy.forEach(element -> array.add(filled(element, logicalId, destination)));
            return array;
        }
        String text = policy.asString();
        if (text.contains(LOGICAL_ID)) {
            return JsonNodeFactory.instance.stringNode(text.replace(LOGICAL_ID, logicalId));
        }
        return text.startsWith("${") ? destination.deepCopy() : policy;
    }

    private static JsonNode given(JsonNode table, String section, String name) {
        JsonNode value = table.path(section).path(name);
        if (value.isMissingNode()) {
            throw new IllegalStateException(RESOURCE + " carries no " + section + " " + name);
        }
        return value;
    }
}
