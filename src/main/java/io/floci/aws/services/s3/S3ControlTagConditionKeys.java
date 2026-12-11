package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

/**
 * The {@code s3} actions that take {@code s3:ResourceAccount}, read from the table
 * {@code tools/aws/regen_s3control_tag_condition_keys.py} generates from the Service Reference. S3 and S3 Control
 * authorization supply the key from the resolved owner, not from a request member. The tags an S3 Control request
 * carries are read as every service's are, by the tag-on-create table ({@code TagOnCreate}).
 */
public final class S3ControlTagConditionKeys {

    private static final JsonNode TABLE = VendoredResources.read("aws/s3control-tag-condition-keys.json",
            "S3 Control tag condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()) {
                    throw new IllegalStateException("Malformed S3 Control tag condition key table");
                }
                return document;
            });

    private S3ControlTagConditionKeys() {}

    /** Whether the Service Reference lists the condition key for this S3 action. */
    public static boolean takes(String action, String key) {
        for (JsonNode taken : TABLE.path("actions").path(action == null ? "" : action)) {
            if (key.equals(JsonNodes.asText(taken))) {
                return true;
            }
        }
        return false;
    }
}
