package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The resource types whose own policy must allow a request, which identity policies cannot grant without it within
 * the account either, the types whose grants allow their grantees, and the permissions a type's policy does not give:
 * {@code aws/resource-policy-requirements.json}, which {@code tools/aws/fetch_resource_policy_requirements.py} vendors
 * from the AWS pages saying so ("Unless the key policy explicitly allows it, you cannot use IAM policies to allow
 * access to a KMS key") and nothing else writes. Each names its type as the Service Reference does, and an ARN is of it
 * when it matches that type's ARN format in the IAM request resources table.
 */
public final class ResourcePolicyRequirements {

    private static final String RESOURCE_NAME = "aws/resource-policy-requirements.json";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** A resource type of {@code namespace}, as the ARN format of the Service Reference's type gives it. */
    record Type(String namespace, Pattern arn) {

        boolean names(String resourceArn) {
            return resourceArn != null && arn.matcher(resourceArn).matches();
        }
    }

    /** A permission, lowercased, which the policy of a resource of {@code type} does not give. */
    record NotEffective(String action, Type type) {
    }

    /** What the vendored file says, by section. */
    record Table(List<Type> required, List<Type> granted, List<NotEffective> notEffective) {
    }

    private static final class Holder {
        static final Table TABLE = VendoredResources.read(RESOURCE_NAME,
                "resource policy requirements", in -> parse(in, RequestResourceMembers.table().formats()));
    }

    private ResourcePolicyRequirements() {
    }

    /** Whether {@code resourceArn} names a resource whose own policy must allow a request made on it. */
    public static boolean requires(String resourceArn) {
        return Holder.TABLE.required().stream().anyMatch(type -> type.names(resourceArn));
    }

    /**
     * Whether the grants on the resource {@code resourceArn} names allow their grantees what no policy does, as a KMS
     * key's do ("When you create a grant for a KMS key, the grant allows the grantee principal to call the specified
     * grant operations on the KMS key provided that all conditions specified in the grant are met").
     */
    public static boolean grantsAllow(String resourceArn) {
        return Holder.TABLE.granted().stream().anyMatch(type -> type.names(resourceArn));
    }

    /**
     * Whether {@code action} is of a namespace with a type whose grants allow their grantees, so a grant the request
     * names may decide it where the request names no resource of the type.
     */
    public static boolean grantsAllowIn(String action) {
        int colon = action == null ? -1 : action.indexOf(':');
        String namespace = colon < 0 ? null : action.substring(0, colon).toLowerCase(Locale.ROOT);
        return namespace != null
                && Holder.TABLE.granted().stream().anyMatch(type -> type.namespace().equals(namespace));
    }

    /**
     * Whether the policy of the resource {@code resourceArn} names can give {@code action} at all, which a KMS key's
     * cannot give {@code kms:RetireGrant} ("The kms:RetireGrant permission is not effective in a key policy or resource
     * control policy").
     */
    public static boolean effectiveIn(String action, String resourceArn) {
        if (action == null) {
            return true;
        }
        String lowered = action.toLowerCase(Locale.ROOT);
        return Holder.TABLE.notEffective().stream()
                .noneMatch(permission -> permission.action().equals(lowered) && permission.type().names(resourceArn));
    }

    static Table parse(InputStream in, Map<String, Map<String, RequestResourceMembers.ArnFormat>> formats)
            throws IOException {
        JsonNode root = MAPPER.readTree(in);
        List<Type> required = types(root.path("requirements"), formats, "requires the policy of");
        if (required.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " requires no resource type's policy");
        }
        List<NotEffective> notEffective = new ArrayList<>();
        for (JsonNode permission : root.path("notEffective")) {
            String action = JsonNodes.asText(permission.path("action"), "");
            if (action.indexOf(':') <= 0) {
                throw new IllegalStateException(RESOURCE_NAME + " names a permission no policy gives without naming "
                        + "it as an action");
            }
            notEffective.add(new NotEffective(action.toLowerCase(Locale.ROOT),
                    type(permission, formats, "says a policy does not give " + action + " on")));
        }
        return new Table(required, types(root.path("grants"), formats, "lets the grants allow on"),
                List.copyOf(notEffective));
    }

    private static List<Type> types(JsonNode section,
                                    Map<String, Map<String, RequestResourceMembers.ArnFormat>> formats, String says) {
        List<Type> types = new ArrayList<>();
        for (JsonNode entry : section) {
            types.add(type(entry, formats, says));
        }
        return List.copyOf(types);
    }

    private static Type type(JsonNode entry, Map<String, Map<String, RequestResourceMembers.ArnFormat>> formats,
                             String says) {
        String namespace = JsonNodes.asText(entry.path("namespace"), "");
        String type = JsonNodes.asText(entry.path("resourceType"), "");
        RequestResourceMembers.ArnFormat format = formats.getOrDefault(namespace, Map.of()).get(type);
        if (format == null) {
            throw new IllegalStateException(RESOURCE_NAME + " " + says + " " + namespace + "'s " + type
                    + ", which the IAM request resources table gives no ARN format");
        }
        return new Type(namespace, format.pattern());
    }
}
