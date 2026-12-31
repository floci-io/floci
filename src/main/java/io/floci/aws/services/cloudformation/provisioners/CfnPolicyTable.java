package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.VendoredResources;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/** The two-column resource type tables for CloudFormation update policies. */
final class CfnPolicyTable {

    private CfnPolicyTable() {
    }

    static Map<String, String> load(String resourceName, String description,
                                    Function<List<String>, Map<String, String>> parser) {
        return VendoredResources.read(resourceName, description,
                in -> parser.apply(new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList()));
    }

    static Map<String, String> parse(String resourceName, List<String> lines, Predicate<String> validPolicy) {
        Map<String, String> byType = new HashMap<>();
        int lineNumber = 0;
        for (String line : lines) {
            lineNumber++;
            if (line.isBlank()) {
                continue;
            }
            String[] columns = line.split("\t", -1);
            if (columns.length != 2 || columns[0].isBlank() || !validPolicy.test(columns[1])) {
                throw new IllegalStateException("Expected 'type<TAB>policy' in " + resourceName
                        + " at line " + lineNumber + " but found: " + line);
            }
            if (byType.putIfAbsent(columns[0], columns[1]) != null) {
                throw new IllegalStateException("Duplicate resource type in " + resourceName
                        + " at line " + lineNumber + ": " + line);
            }
        }
        return Map.copyOf(byType);
    }
}
