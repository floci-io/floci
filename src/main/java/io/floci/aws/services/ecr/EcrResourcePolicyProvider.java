package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Supplies the policies ECR holds on a repository to IAM policy evaluation, owned by the account its ARN names: the
 * repository's own policy and its registry's, which grants replication into the registry and pull through cache on the
 * repositories its statements name. A call on another account's repository is judged by them beside the caller's own
 * policies, as AWS judges it, and refused when that repository holds neither.
 */
@ApplicationScoped
public class EcrResourcePolicyProvider implements ResourcePolicyProvider {

    private final EcrService ecr;
    private final ObjectMapper objectMapper;

    @Inject
    public EcrResourcePolicyProvider(EcrService ecr, ObjectMapper objectMapper) {
        this.ecr = ecr;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "ecr");
        if (parsed.isEmpty()) {
            return List.of();
        }
        List<ResourcePolicy> policies = new ArrayList<>(
                ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        ecr.storedRepositoryPolicy(resourceArn).orElse(null)));
        ecr.storedRegistryPolicy(parsed.get().accountId(), parsed.get().region())
                .filter(policy -> !policy.isBlank())
                .ifPresent(policy -> policies.add(new ResourcePolicy(policy, parsed.get().accountId())));
        if (policies.isEmpty() && ecr.holdsRepository(resourceArn)) {
            // A repository with no policy still belongs to its account, so another account's caller is refused.
            policies.add(new ResourcePolicy(null, parsed.get().accountId()));
        }
        return policies;
    }
}
