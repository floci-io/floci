package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The resource types a tag policy can require tag keys for, as the AWS Organizations user guide lists them. The table
 * is the vendored {@code aws/tag-policy-resource-types.json}, read from the guide by
 * {@code tools/aws/fetch_tag_policy_resource_types.py}.
 */
final class TagPolicyResourceTypes {

    private static final String RESOURCE_NAME = "aws/tag-policy-resource-types.json";
    private static final String ALL_SUPPORTED = ":ALL_SUPPORTED";

    /** The CloudFormation types of each resource type with reporting of required tags, wildcards left out. */
    private static final Map<String, List<String>> REQUIRED_TAG_TYPES = VendoredResources.read(RESOURCE_NAME,
            "tag policy resource types", TagPolicyResourceTypes::requiredTagTypes);

    private TagPolicyResourceTypes() {
    }

    private static Map<String, List<String>> requiredTagTypes(InputStream input) {
        JsonNode table = JacksonConfig.jsonMapper().readTree(input);
        Map<String, List<String>> types = new HashMap<>();
        for (JsonNode reported : table.path("requiredTagReporting")) {
            String type = reported.stringValue();
            if (!type.endsWith(ALL_SUPPORTED)) {
                types.put(type, table.path("cloudFormationTypes").path(type).valueStream()
                        .map(JsonNode::stringValue).toList());
            }
        }
        if (types.isEmpty()) {
            throw new IllegalStateException("Malformed table of tag policy resource types: " + RESOURCE_NAME);
        }
        return Map.copyOf(types);
    }

    /**
     * The resource types a policy's {@code entry} stands for: the type itself, or each type of the service of
     * {@code <service>:ALL_SUPPORTED}. Empty when tags can't be required for it.
     */
    static List<String> requiredTagTypes(String entry) {
        if (!entry.endsWith(ALL_SUPPORTED)) {
            return REQUIRED_TAG_TYPES.containsKey(entry) ? List.of(entry) : List.of();
        }
        String service = entry.substring(0, entry.length() - ALL_SUPPORTED.length() + 1);
        List<String> types = new ArrayList<>();
        for (String type : REQUIRED_TAG_TYPES.keySet()) {
            if (type.startsWith(service)) {
                types.add(type);
            }
        }
        return types;
    }

    /** The CloudFormation types of a resource type {@link #requiredTagTypes} gave. */
    static List<String> cloudFormationTypes(String type) {
        return REQUIRED_TAG_TYPES.get(type);
    }
}
