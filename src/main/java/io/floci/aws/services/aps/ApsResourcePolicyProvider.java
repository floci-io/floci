package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

/**
 * Supplies a workspace's resource policy, as PutResourcePolicy stored it, to IAM policy evaluation, together with the
 * account that owns the workspace: the one in its ARN, also when the workspace does not exist or has no policy, so a
 * call on another account's workspace is judged as cross-account. The policy gives only the actions of the
 * Prometheus-compatible APIs ("Only Prometheus-compatible APIs can be used for workspace sharing"), which the vendored
 * resource policy requirements list, so the evaluation ignores it for any other action.
 */
@ApplicationScoped
public class ApsResourcePolicyProvider implements ResourcePolicyProvider {

    private final ApsService workspaces;
    private final ObjectMapper objectMapper;

    @Inject
    public ApsResourcePolicyProvider(ApsService workspaces, ObjectMapper objectMapper) {
        this.workspaces = workspaces;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "aps");
        // Only a workspace takes a policy, not a rule groups namespace, a scraper or a detector; an ARN with its id
        // open (a create) names no one workspace.
        Optional<String> workspaceId = parsed.flatMap(arn -> ApsService.workspaceIdOf(arn.resource()));
        if (workspaceId.isEmpty() || workspaceId.get().contains("*")) {
            return List.of();
        }
        String policy = workspaces.resourcePolicyOf(resourceArn)
                .map(document -> ResourcePolicyProvider.withResource(objectMapper, document, resourceArn))
                .orElse(null);
        return List.of(new ResourcePolicy(policy, parsed.get().accountId()));
    }
}
