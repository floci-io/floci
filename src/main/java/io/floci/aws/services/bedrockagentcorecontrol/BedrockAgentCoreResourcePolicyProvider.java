package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy Bedrock AgentCore holds on a runtime, endpoint or gateway to IAM policy evaluation,
 * owned by the account its ARN names, so a call on another account's resource is judged by that policy beside the
 * caller's own, as AWS judges it.
 */
@ApplicationScoped
public class BedrockAgentCoreResourcePolicyProvider implements ResourcePolicyProvider {

    private final BedrockAgentCoreResourcePolicyService policies;
    private final ObjectMapper objectMapper;

    @Inject
    public BedrockAgentCoreResourcePolicyProvider(BedrockAgentCoreResourcePolicyService policies,
                                                  ObjectMapper objectMapper) {
        this.policies = policies;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "bedrock-agentcore").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn, policies.stored(resourceArn).orElse(null));
    }
}
