package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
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
 * resource policy requirements list, so the evaluation ignores it for any other action. For those actions a workspace
 * of another account that a request names by its id alone is that account's ({@link #resolveResourceArn}).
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

    /**
     * The workspace {@code resourceArn} names as the request reaches it when checked as {@code action}: for an action
     * a workspace's policy gives, as the vendored resource policy requirements say
     * ({@link ResourcePolicyRequirements#effectiveIn}), a workspace the ARN's account does not hold is the one of that
     * id another account holds ({@link ApsService#heldInAnyAccount}), as a Prometheus-compatible API names it by its id
     * alone and AMP lets "non-workspace owner" callers its policy names use it. Unchanged for any other action, which
     * finds the workspace in the caller's account, for no action, and for an ARN no account's workspace has.
     */
    @Override
    public String resolveResourceArn(String credentialScope, String action, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "aps");
        Optional<String> workspaceId = parsed.flatMap(arn -> ApsService.workspaceIdOf(arn.resource()));
        if (workspaceId.isEmpty() || !reachableFromAnotherAccount(action, resourceArn)
                || workspaces.workspaceExists(resourceArn)) {
            return resourceArn;
        }
        return workspaces.heldInAnyAccount(parsed.get().region(), workspaceId.get())
                .map(PrometheusWorkspace::getArn)
                .orElse(resourceArn);
    }

    /**
     * Whether a request checked as {@code action} on the workspace {@code workspaceArn} names reaches it from another
     * account: for an action a workspace's policy gives, as the vendored resource policy requirements say
     * ({@link ResourcePolicyRequirements#effectiveIn}), on one workspace rather than a pattern. The data plane reaches
     * a workspace by the same rule IAM decides the request on it by.
     */
    static boolean reachableFromAnotherAccount(String action, String workspaceArn) {
        return action != null && ApsService.workspaceIdOf(AwsArnUtils.parse(workspaceArn).resource())
                .filter(id -> !id.contains("*")).isPresent()
                && ResourcePolicyRequirements.effectiveIn(action, workspaceArn);
    }
}
