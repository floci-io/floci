package io.floci.aws.services.organizations;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A policy AWS manages that the Organizations User Guide says the root, every OU and every account have when its
 * policy type is enabled, vendored by {@code tools/aws/fetch_organizations_full_aws_access.py} as the API Reference's
 * examples of ListPolicies answer it: FullAWSAccess when SCPs are enabled again, and RCPFullAWSAccess, which cannot be
 * detached ({@code detachable} false) and whose document no page prints.
 */
record AttachedOnEnablePolicy(String id, String name, String description, String type, AwsArnUtils.Arn arn,
                              boolean detachable) {

    private static final String RESOURCE = "aws/organizations-full-aws-access.json";
    private static final Map<String, AttachedOnEnablePolicy> POLICIES = VendoredResources.read(RESOURCE,
            "Organizations policies attached when their type is enabled",
            in -> read(JacksonConfig.jsonMapper().readTree(in)));

    /** Each policy {@code attached_on_enable} names, by id, as {@code managed} lists it. */
    static Map<String, AttachedOnEnablePolicy> read(JsonNode root) {
        Set<String> attached = ids(root.path("attached_on_enable"));
        Set<String> fixed = ids(root.path("not_detachable"));
        if (!attached.containsAll(fixed)) {
            throw new IllegalStateException(RESOURCE + " has a policy that cannot be detached but is not attached");
        }
        Map<String, AttachedOnEnablePolicy> policies = new LinkedHashMap<>();
        for (JsonNode policy : root.path("managed")) {
            String id = value(policy, "Id");
            if (attached.remove(id)) {
                policies.put(id, new AttachedOnEnablePolicy(id, value(policy, "Name"), value(policy, "Description"),
                        value(policy, "Type"), AwsArnUtils.parse(value(policy, "Arn")), !fixed.contains(id)));
            }
        }
        if (!attached.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " attaches on enable policies it does not list: " + attached);
        }
        return Map.copyOf(policies);
    }

    private static Set<String> ids(JsonNode list) {
        Set<String> ids = new HashSet<>();
        list.forEach(id -> ids.add(JsonNodes.asText(id, "")));
        return ids;
    }

    private static String value(JsonNode policy, String name) {
        String value = JsonNodes.asText(policy.path(name), "");
        if (value.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has a managed policy with no " + name);
        }
        return value;
    }

    /** Every policy attached when its type is enabled. */
    static Collection<AttachedOnEnablePolicy> all() {
        return POLICIES.values();
    }

    /** The policy of that id attached when its type is enabled, if it is one. */
    static Optional<AttachedOnEnablePolicy> byId(String id) {
        return Optional.ofNullable(POLICIES.get(id));
    }
}
