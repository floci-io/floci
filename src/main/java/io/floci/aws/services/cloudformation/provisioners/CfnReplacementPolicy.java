package io.floci.aws.services.cloudformation.provisioners;

import java.util.List;
import java.util.Map;

/**
 * Who records a replaced resource, by type, from {@value #RESOURCE_NAME}. An {@code engine} row: the
 * dispatcher records it once the provisioner returns from an update. A {@code provisioner} row: the
 * provisioner still records it; whether that record equals the dispatcher's is decided per type when
 * the row moves. An {@code own} row names why the type keeps its own record, an {@code inline} row why
 * the old resource is still deleted during provision, and an {@code unchecked} row is not read yet.
 * The table is read by hand against the code; CI checks its coverage and the pinned counts, not each label.
 */
final class CfnReplacementPolicy {

    private static final String RESOURCE_NAME = "cloudformation/replacement-policy.tsv";

    private static final class Holder {
        static final Map<String, String> BY_TYPE = CfnPolicyTable.load(RESOURCE_NAME,
                "CloudFormation replacement policy table", CfnReplacementPolicy::parse);
    }

    private CfnReplacementPolicy() {
    }

    static boolean engineRecords(String resourceType) {
        return "engine".equals(Holder.BY_TYPE.get(resourceType));
    }

    static Map<String, String> parse(List<String> lines) {
        return CfnPolicyTable.parse(RESOURCE_NAME, lines, CfnReplacementPolicy::validPolicy);
    }

    private static boolean validPolicy(String policy) {
        String[] parts = policy.split(":", 2);
        return switch (parts[0]) {
            case "engine", "provisioner" -> parts.length == 1;
            case "own", "inline", "unchecked" -> parts.length == 2 && !parts[1].isBlank();
            default -> false;
        };
    }
}
