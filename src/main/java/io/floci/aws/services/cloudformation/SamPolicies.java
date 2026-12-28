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
    private static final String METHOD = "${method}";
    private static final String PATH = "${path}";
    private static final String API_ID = "__ApiId__";
    /** The method of the translator every event's permission is made by. */
    private static final String EVENT_PERMISSION = "PushEventSource._construct_permission";
    /** The method and the path of a route the translator grants without its method, HttpApi's {@code /$default}. */
    private static final String EVERY_METHOD_DEFAULT = "*/$default";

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

    /**
     * The permission a function's event of {@code type}, on {@code method} and {@code path} of the API {@code apiId},
     * gives API Gateway on the function, but for the function's name. A type with several source ARNs has one without
     * the method, for a route that is every method of a path of its own.
     */
    static ObjectNode apiEventPermission(String type, JsonNode apiId, String method, String path) {
        JsonNode event = given(TABLE, "eventPermissions", type);
        String form = event.path("SourceArn").valueStream().map(JsonNode::asString)
                .filter(source -> source.contains(METHOD) == !EVERY_METHOD_DEFAULT.equals(method + path))
                .findFirst().orElseGet(() -> sourceArn(event));
        return permission(given(TABLE, "functionPermissions", EVENT_PERMISSION).path("Action").asString(),
                event.path("Principal").asString(), form.replace(METHOD, method).replace(PATH, path), apiId);
    }

    /**
     * The permission the translator's {@code maker}, {@code <class>.<method>}, gives the API {@code apiId} on a
     * function, but for the function's name.
     */
    static ObjectNode apiPermission(String maker, JsonNode apiId) {
        JsonNode made = given(TABLE, "functionPermissions", maker);
        return permission(made.path("Action").asString(), made.path("Principal").asString(), sourceArn(made), apiId);
    }

    private static ObjectNode permission(String action, String principal, String sourceArn, JsonNode apiId) {
        ObjectNode permission = JsonNodeFactory.instance.objectNode();
        permission.put("Action", action);
        permission.put("Principal", principal);
        permission.putObject("SourceArn").putArray("Fn::Sub").add(sourceArn).addObject().set(API_ID, apiId);
        return permission;
    }

    private static String sourceArn(JsonNode permission) {
        String sourceArn = permission.path("SourceArn").path(0).asString("");
        if (sourceArn.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " carries no SourceArn of " + permission);
        }
        return sourceArn;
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
