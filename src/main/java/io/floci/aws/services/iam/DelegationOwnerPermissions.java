package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What IAM lets the owner of a temporary delegation request do without a policy, vendored by
 * {@code tools/aws/fetch_iam_delegation_owner_permissions.py}: the actions on a request of theirs, a resource of
 * {@code resourceType}, and each action on no resource with the condition key holding the owner it is asked for; and
 * the longest delegation, in seconds, the guide's note lets the root user approve ({@code rootApprovalMaximum}).
 *
 * <p>Approving is not among them: the guide's note leaves it to a permission an administrator grants. Nor can this give
 * the first association: a request records no owner until it is claimed, so nobody holds it before.
 */
record DelegationOwnerPermissions(String resourceType, List<String> onRequest, Map<String, String> onOwner,
                                  int rootApprovalMaximum) {

    private static final String RESOURCE = "aws/iam-delegation-owner-permissions.json";
    private static final DelegationOwnerPermissions TABLE = VendoredResources.read(RESOURCE,
            "IAM delegation request owner permissions", in -> read(JacksonConfig.jsonMapper().readTree(in)));

    private static DelegationOwnerPermissions read(JsonNode root) {
        List<String> onRequest = new ArrayList<>();
        root.path("onRequest").forEach(action -> onRequest.add(JsonNodes.asText(action)));
        Map<String, String> onOwner = new TreeMap<>();
        root.path("onOwner").properties().forEach(key -> onOwner.put(key.getKey(), JsonNodes.asText(key.getValue())));
        String resourceType = JsonNodes.asText(root.path("resourceType"), "");
        JsonNode rootApprovalMaximum = root.path("rootApprovalMaximum");
        if (resourceType.isEmpty() || onRequest.isEmpty() || onOwner.isEmpty() || !rootApprovalMaximum.isInt()) {
            throw new IllegalStateException(RESOURCE + " has no resource type, actions on a request or on an owner, or"
                    + " root approval maximum");
        }
        return new DelegationOwnerPermissions(resourceType, List.copyOf(onRequest), onOwner,
                rootApprovalMaximum.intValue());
    }

    static DelegationOwnerPermissions table() {
        return TABLE;
    }

    /** The policy the owner {@code ownerArn} of the requests {@code requestArns} is evaluated with beside their own. */
    String policy(List<String> requestArns, String ownerArn) {
        List<Map<String, Object>> statements = new ArrayList<>();
        statements.add(allow(onRequest, requestArns));
        onOwner.forEach((action, key) -> {
            Map<String, Object> statement = allow(List.of(action), List.of("*"));
            statement.put("Condition", Map.of("ArnEquals", Map.of(key, ownerArn)));
            statements.add(statement);
        });
        return JacksonConfig.jsonMapper().writeValueAsString(
                Map.of("Version", "2012-10-17", "Statement", statements));
    }

    private static Map<String, Object> allow(List<String> actions, List<String> resources) {
        Map<String, Object> statement = new LinkedHashMap<>();
        statement.put("Effect", "Allow");
        statement.put("Action", actions);
        statement.put("Resource", resources);
        return statement;
    }
}
