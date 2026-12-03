package io.floci.aws.services.bedrock;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy Bedrock holds on a guardrail or guardrail profile to IAM policy evaluation, owned by
 * the account its ARN names, so a call on another account's guardrail is judged by that policy beside the caller's
 * own, as AWS judges it.
 */
@ApplicationScoped
public class BedrockResourcePolicyProvider implements ResourcePolicyProvider {

    private final BedrockService bedrock;
    private final ObjectMapper objectMapper;

    @Inject
    public BedrockResourcePolicyProvider(BedrockService bedrock, ObjectMapper objectMapper) {
        this.bedrock = bedrock;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "bedrock").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        bedrock.storedResourcePolicy(resourceArn).orElse(null));
    }
}
