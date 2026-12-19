package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code s3} actions a bucket policy may name: those acting on a bucket or an object, read from the table
 * {@code tools/aws/regen_s3_bucket_policy_actions.py} generates from the Service Reference. S3 refuses any other
 * action, S3's own included, with {@code Policy has invalid action}.
 */
final class S3BucketPolicyActions {

    private static final List<String> ACTIONS = VendoredResources.read("aws/s3-bucket-policy-actions.json",
            "S3 bucket policy actions", input -> {
                JsonNode actions = JacksonConfig.jsonMapper().readTree(input).path("actions");
                if (!actions.isArray() || actions.isEmpty()) {
                    throw new IllegalStateException("Malformed S3 bucket policy action table");
                }
                List<String> names = new ArrayList<>();
                for (JsonNode action : actions) {
                    names.add(JsonNodes.asText(action));
                }
                return List.copyOf(names);
            });

    private S3BucketPolicyActions() {}

    /**
     * Whether {@code action}, {@code service:name} where either part may use {@code *} and {@code ?}, names at
     * least one of the actions, letter case aside.
     */
    static boolean matchesAny(String action) {
        for (String name : ACTIONS) {
            if (IamPolicyEvaluator.globMatches(action, name)) {
                return true;
            }
        }
        return false;
    }
}
