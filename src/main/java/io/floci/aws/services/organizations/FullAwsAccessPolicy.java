package io.floci.aws.services.organizations;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

/**
 * FullAWSAccess, the policy AWS manages in every organization, vendored by
 * {@code tools/aws/fetch_organizations_full_aws_access.py}: how ListPolicies answers it, and the document that allows
 * all services and actions.
 */
record FullAwsAccessPolicy(String id, String name, String description, String type, AwsArnUtils.Arn arn,
                           String document) {

    private static final String RESOURCE = "aws/organizations-full-aws-access.json";
    private static final FullAwsAccessPolicy POLICY = VendoredResources.read(RESOURCE,
            "Organizations FullAWSAccess policy", in -> read(JacksonConfig.jsonMapper().readTree(in)));

    static FullAwsAccessPolicy read(JsonNode root) {
        JsonNode document = root.path("document");
        if (!document.path("Statement").isArray()) {
            throw new IllegalStateException(RESOURCE + " has no document");
        }
        JsonNode policy = root.path("policy");
        return new FullAwsAccessPolicy(value(policy, "Id"), value(policy, "Name"), value(policy, "Description"),
                value(policy, "Type"), AwsArnUtils.parse(value(policy, "Arn")), document.toString());
    }

    private static String value(JsonNode policy, String name) {
        String value = JsonNodes.asText(policy.path(name), "");
        if (value.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has a policy with no " + name);
        }
        return value;
    }

    static FullAwsAccessPolicy get() {
        return POLICY;
    }
}
