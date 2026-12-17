package io.floci.aws.services.cloudformation.provisioners;

import java.util.List;
import java.util.Map;

/**
 * The failed update rollback policy for each supported resource type, read from {@value #RESOURCE_NAME}.
 *
 * <p>A type qualifies for a {@code replay} row if an update writes every property it applies in one call
 * and clears omitted properties. On a ContinueUpdateRollback retry, the provisioner receives no prior
 * properties, no prior engine, and changes that list every previous property as added.
 */
final class CfnRollbackPolicy {

    private static final String RESOURCE_NAME = "cloudformation/rollback-policy.tsv";

    private static final class Holder {
        static final Map<String, String> BY_TYPE = CfnPolicyTable.load(RESOURCE_NAME,
                "CloudFormation rollback policy table", CfnRollbackPolicy::parse);
    }

    private CfnRollbackPolicy() {
    }

    static boolean replays(String resourceType) {
        return "replay".equals(Holder.BY_TYPE.get(resourceType));
    }

    static Map<String, String> parse(List<String> lines) {
        return CfnPolicyTable.parse(RESOURCE_NAME, lines, CfnRollbackPolicy::validPolicy);
    }

    private static boolean validPolicy(String policy) {
        String[] parts = policy.split(":", 2);
        return switch (parts[0]) {
            case "replay", "own" -> parts.length == 1;
            case "none", "unchecked" -> parts.length == 2 && !parts[1].isBlank();
            default -> false;
        };
    }
}
