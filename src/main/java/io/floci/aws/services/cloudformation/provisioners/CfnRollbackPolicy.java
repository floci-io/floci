package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.VendoredResources;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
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
        static final Map<String, String> BY_TYPE = load();
    }

    private CfnRollbackPolicy() {
    }

    static boolean replays(String resourceType) {
        return "replay".equals(Holder.BY_TYPE.get(resourceType));
    }

    private static Map<String, String> load() {
        return VendoredResources.read(RESOURCE_NAME, "CloudFormation rollback policy table",
                in -> parse(new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList()));
    }

    static Map<String, String> parse(List<String> lines) {
        Map<String, String> byType = new HashMap<>();
        int lineNumber = 0;
        for (String line : lines) {
            lineNumber++;
            if (line.isBlank()) {
                continue;
            }
            String[] columns = line.split("\t", -1);
            if (columns.length != 2 || columns[0].isBlank() || !validPolicy(columns[1])) {
                throw new IllegalStateException("Expected 'type<TAB>policy' in " + RESOURCE_NAME
                        + " at line " + lineNumber + " but found: " + line);
            }
            if (byType.putIfAbsent(columns[0], columns[1]) != null) {
                throw new IllegalStateException("Duplicate resource type in " + RESOURCE_NAME
                        + " at line " + lineNumber + ": " + line);
            }
        }
        return Map.copyOf(byType);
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
