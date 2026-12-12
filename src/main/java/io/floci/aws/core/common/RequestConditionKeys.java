package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The service condition keys each action takes that Floci reads from the request or from the resource it acts on,
 * and the request members that carry them, generated from the AWS Service Reference and pinned botocore by
 * {@code tools/aws/regen_request_condition_keys.py}.
 */
final class RequestConditionKeys {

    private static final JsonNode TABLE = VendoredResources.read("aws/request-condition-keys.json",
            "request condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()
                        || !document.path("members").isObject() || document.path("members").isEmpty()) {
                    throw new IllegalStateException("Malformed request condition key table");
                }
                return document;
            });

    private RequestConditionKeys() {}

    static boolean takes(String action, String key) {
        for (JsonNode taken : TABLE.path("actions").path(action)) {
            if (key.equals(JsonNodes.asText(taken))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The name the table gives a request's members under: its operation's, {@code <namespace>:<Operation>}, where the
     * table gives an operation AWS authorizes under another action's name apart, with the keys its own request carries,
     * none included (Bedrock's Converse, authorized as {@code bedrock:InvokeModel}, carries its guardrail and its tier
     * in its body, not InvokeModel's headers, and StartAsyncInvoke no tier at all); else its action's.
     */
    static String entry(String action, String operation) {
        return operation != null && !operation.equals(action) && TABLE.path("actions").has(operation)
                ? operation : action;
    }

    /**
     * The values of the request member at {@code member} that leave its place in a format of members, and the
     * separator before it, out ({@code DRAFT}, of a guardrail's version); empty when none.
     */
    static Set<String> omitted(String entry, String member) {
        Set<String> values = new HashSet<>();
        TABLE.path("omittedPlaces").path(entry).path(member).forEach(value -> values.add(JsonNodes.asText(value)));
        return values;
    }

    /** The dotted paths of the request members that carry {@code key} for {@code action}; empty when none. */
    static List<String> members(String action, String key) {
        List<String> members = new ArrayList<>();
        TABLE.path("members").path(action).path(key).forEach(member -> members.add(JsonNodes.asText(member)));
        return members;
    }

    /** The keys a request for {@code action} carries in its own members; empty when none. */
    static List<String> requestKeys(String action) {
        List<String> keys = new ArrayList<>();
        TABLE.path("members").path(action).properties().forEach(key -> keys.add(key.getKey()));
        return keys;
    }

    /**
     * The keys {@code action} takes that hold the caller's account, read from no member: the Service Authorization
     * Reference gives {@code kms:CallerAccount} as "based on the AWS account ID of the caller". Empty when none.
     */
    static List<String> callerAccountKeys(String action) {
        List<String> keys = new ArrayList<>();
        for (JsonNode key : TABLE.path("callerAccountKeys")) {
            if (takes(action, JsonNodes.asText(key))) {
                keys.add(JsonNodes.asText(key));
            }
        }
        return keys;
    }

    /**
     * The protocol a request for {@code action} is read in, the one botocore gives the SDK client whose model gives its
     * members ({@code rest-xml}); null without one.
     */
    static String protocol(String action) {
        JsonNode protocol = TABLE.path("protocols").path(action);
        return protocol.isString() ? JsonNodes.asText(protocol) : null;
    }

    /** The botocore shape of the request member at {@code member} of {@code action}; null when the table has none. */
    static String shape(String action, String member) {
        JsonNode shape = TABLE.path("memberShapes").path(action).path(member);
        return shape.isString() ? JsonNodes.asText(shape) : null;
    }

    /**
     * The botocore type of the request member at {@code member} of {@code action} ({@code boolean}); null when the
     * table has none.
     */
    static String type(String action, String member) {
        JsonNode type = TABLE.path("memberTypes").path(action).path(member);
        return type.isString() ? JsonNodes.asText(type) : null;
    }

    /** Whether the Service Reference gives {@code key} an ARN, or a list of them, as its value. */
    static boolean takesArns(String key) {
        for (JsonNode type : TABLE.path("keyTypes").path(key)) {
            String name = JsonNodes.asText(type);
            if ("ARN".equals(name) || "ArrayOfARN".equals(name)) {
                return true;
            }
        }
        return false;
    }
}
