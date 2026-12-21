package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code s3} actions that take an S3 key the S3 user guide equates with a global key, or
 * {@code s3:ExistingObjectTag/<key>}, read from the table {@code tools/aws/regen_s3control_tag_condition_keys.py}
 * generates from the Service Reference and the guide's sentences. S3 and S3 Control authorization supply the first
 * with its global key's value and the second from the tags of the object version the request targets, not from a
 * request member. The tags an S3 Control request carries are read as every service's are, by the tag-on-create
 * table ({@code TagOnCreate}).
 */
public final class S3ControlTagConditionKeys {

    /** The existing-object-tag key as the Service Reference spells it. */
    public static final String EXISTING_OBJECT_TAG = "s3:ExistingObjectTag/<key>";

    private static final JsonNode TABLE = VendoredResources.read("aws/s3control-tag-condition-keys.json",
            "S3 Control tag condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()
                        || !document.path("equatedKeys").isObject()) {
                    throw new IllegalStateException("Malformed S3 Control tag condition key table");
                }
                return document;
            });

    private static final Map<String, String> EQUATED_KEYS = readEquatedKeys();

    private S3ControlTagConditionKeys() {}

    /**
     * Each S3 key the S3 user guide equates with a global key, with that key: "You can use either the
     * aws:ResourceAccount or s3:ResourceAccount condition key".
     */
    public static Map<String, String> equatedKeys() {
        return EQUATED_KEYS;
    }

    private static Map<String, String> readEquatedKeys() {
        Map<String, String> keys = new LinkedHashMap<>();
        TABLE.path("equatedKeys").properties()
                .forEach(entry -> keys.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return Collections.unmodifiableMap(keys);
    }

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
