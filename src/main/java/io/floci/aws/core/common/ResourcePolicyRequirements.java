package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The resource types whose own policy must allow a request, which identity policies cannot grant without it within
 * the account either, the types whose grants allow their grantees, the permissions a type's policy does not give, the
 * services whose resources take no resource-based policy, the actions a service's policy alone gives and the services
 * whose policies do not restrict the root of the account owning the resource:
 * {@code aws/resource-policy-requirements.json}, which {@code tools/aws/fetch_resource_policy_requirements.py} vendors
 * from the AWS pages saying so ("Unless the key policy explicitly allows it, you cannot use IAM policies to allow
 * access to a KMS key", "Systems Manager doesn't support resource-based policies") and nothing else writes. Each names
 * its type as the Service Reference does, and an ARN is of it when it matches that type's ARN format in the IAM request
 * resources table; a service is named by its namespace, and an ARN is of it when it names that service.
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

    /** A resource type whose own policy must allow each action starting with {@code actionPrefix}, lowercased. */
    record Requirement(String actionPrefix, Type type) {
    }

    /**
     * A permission, lowercased, which the policy of a resource of {@code type} does not give; {@code givenByGrant}
     * when a grant on the resource gives it to the principals it names.
     */
    record NotEffective(String action, Type type, boolean givenByGrant) {
    }

    /**
     * What the vendored file says, by section: {@code unsupported} the namespaces whose resources take no
     * resource-based policy, {@code givenOnly} each namespace whose resource-based policy gives only the actions it
     * maps to, lowercased, {@code rootUnrestricted} the namespaces whose resource-based policies do not restrict the
     * root of the account owning the resource.
     */
    record Table(List<Requirement> required, List<Type> granted, List<NotEffective> notEffective,
                 Set<String> unsupported, Map<String, Set<String>> givenOnly, Set<String> rootUnrestricted) {
    }

    private static final class Holder {
        static final Table TABLE = VendoredResources.read(RESOURCE_NAME,
                "resource policy requirements", in -> parse(in, RequestResourceMembers.table().formats()));
    }

    private ResourcePolicyRequirements() {
    }

    /**
     * Whether {@code resourceArn} names a resource whose own policy must allow {@code action} on it, as a KMS key's
     * must every action it gives ("all actions (kms:*) on the KMS key"). Another service's action checked on the key,
     * as {@code kinesis:StartStreamEncryption} is, is left to the caller's identity policies.
     */
    public static boolean requires(String action, String resourceArn) {
        if (action == null) {
            return false;
        }
        String lowered = action.toLowerCase(Locale.ROOT);
        return Holder.TABLE.required().stream().anyMatch(requirement ->
                lowered.startsWith(requirement.actionPrefix()) && requirement.type().names(resourceArn));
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
     * Whether {@code action} is a permission a grant itself gives the principals it names, as {@code kms:RetireGrant}
     * is ("Principals specified in the grant can retire a grant without the kms:RetireGrant permission").
     */
    public static boolean givenByGrant(String action) {
        return action != null && Holder.TABLE.notEffective().stream().anyMatch(
                permission -> permission.givenByGrant() && permission.action().equalsIgnoreCase(action));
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
                .noneMatch(permission -> permission.action().equals(lowered) && permission.type().names(resourceArn))
                && !outsideWhatItsPolicyGives(Holder.TABLE, lowered, resourceArn);
    }

    /**
     * Whether no resource-based policy can give {@code action} on the resource {@code resourceArn} names: its service's
     * resources take none ("Systems Manager doesn't support resource-based policies"), or its service's policy gives
     * only the actions its page lists and not this one, as an Organizations delegation policy gives no
     * {@code organizations:AcceptHandshake}. Such a request on another account's resource has no resource-based policy
     * to be judged by in that account, its service sharing the resource by its own means.
     */
    public static boolean givenByNoPolicy(String action, String resourceArn) {
        return givenByNoPolicy(Holder.TABLE, action, resourceArn);
    }

    static boolean givenByNoPolicy(Table table, String action, String resourceArn) {
        String namespace = namespaceOf(resourceArn);
        if (namespace == null || action == null) {
            return false;
        }
        return table.unsupported().contains(namespace)
                || outsideWhatItsPolicyGives(table, action.toLowerCase(Locale.ROOT), resourceArn);
    }

    /**
     * Whether the policy of the resource {@code resourceArn} names restricts the root of the account owning it, as it
     * restricts any other principal ("you can specify the root user as the principal in a resource-based policy or an
     * ACL", IAM User Guide). Not where the resource's service's guide says its policies do not, as Aurora DSQL's says
     * of a cluster's ("Resource-based policies don't restrict access for the root user").
     */
    public static boolean restrictsOwnerRoot(String resourceArn) {
        return restrictsOwnerRoot(Holder.TABLE, resourceArn);
    }

    static boolean restrictsOwnerRoot(Table table, String resourceArn) {
        String namespace = namespaceOf(resourceArn);
        return namespace == null || !table.rootUnrestricted().contains(namespace);
    }

    private static boolean outsideWhatItsPolicyGives(Table table, String loweredAction, String resourceArn) {
        String namespace = namespaceOf(resourceArn);
        Set<String> given = namespace == null ? null : table.givenOnly().get(namespace);
        return given != null && !given.contains(loweredAction);
    }

    private static String namespaceOf(String resourceArn) {
        if (!AwsArnUtils.isArn(resourceArn)) {
            return null;
        }
        String service = AwsArnUtils.parse(resourceArn).service();
        return service.isEmpty() ? null : service;
    }

    static Table parse(InputStream in, Map<String, Map<String, RequestResourceMembers.ArnFormat>> formats)
            throws IOException {
        JsonNode root = MAPPER.readTree(in);
        List<Requirement> required = new ArrayList<>();
        for (JsonNode requirement : root.path("requirements")) {
            Type type = type(requirement, formats, "requires the policy of");
            String prefix = type.namespace() + ":";
            if (!(prefix + "*").equals(JsonNodes.asText(requirement.path("actions"), ""))) {
                throw new IllegalStateException(RESOURCE_NAME + " requires the policy of a type of "
                        + type.namespace() + " for other actions than all of its own");
            }
            required.add(new Requirement(prefix, type));
        }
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
                    type(permission, formats, "says a policy does not give " + action + " on"),
                    permission.path("givenByGrant").asBoolean(false)));
        }
        Set<String> unsupported = new HashSet<>();
        for (JsonNode service : root.path("unsupported")) {
            unsupported.add(namespace(service, formats, "takes no resource-based policy in"));
        }
        Map<String, Set<String>> givenOnly = new HashMap<>();
        for (JsonNode service : root.path("givenOnly")) {
            String namespace = namespace(service, formats, "lists the only actions the policy gives of");
            Set<String> actions = new HashSet<>();
            for (JsonNode action : service.path("actions")) {
                String name = JsonNodes.asText(action, "");
                if (!name.toLowerCase(Locale.ROOT).startsWith(namespace + ":")) {
                    throw new IllegalStateException(RESOURCE_NAME + " lists " + name + " as an action the policy of "
                            + namespace + " gives");
                }
                actions.add(name.toLowerCase(Locale.ROOT));
            }
            if (actions.isEmpty()) {
                throw new IllegalStateException(RESOURCE_NAME + " lists no action the policy of " + namespace
                        + " gives");
            }
            givenOnly.put(namespace, Set.copyOf(actions));
        }
        Set<String> rootUnrestricted = new HashSet<>();
        for (JsonNode service : root.path("rootUnrestricted")) {
            rootUnrestricted.add(namespace(service, formats, "says the owner's root is not restricted by the policies "
                    + "of"));
        }
        return new Table(List.copyOf(required), types(root.path("grants"), formats, "lets the grants allow on"),
                List.copyOf(notEffective), Set.copyOf(unsupported), Map.copyOf(givenOnly),
                Set.copyOf(rootUnrestricted));
    }

    private static String namespace(JsonNode entry, Map<String, Map<String, RequestResourceMembers.ArnFormat>> formats,
                                    String says) {
        String namespace = JsonNodes.asText(entry.path("namespace"), "");
        if (!formats.containsKey(namespace)) {
            throw new IllegalStateException(RESOURCE_NAME + " " + says + " " + namespace
                    + ", which the IAM request resources table gives no ARN format of");
        }
        return namespace;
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
