package io.floci.aws.services.ses;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the sending authorization policies SES holds on an identity to IAM policy evaluation, owned by the account
 * its ARN names, so a send from another account as that identity is judged by them beside the caller's own policies,
 * as AWS judges it.
 */
@ApplicationScoped
public class SesResourcePolicyProvider implements ResourcePolicyProvider {

    private final SesPolicyService policies;
    private final ObjectMapper objectMapper;

    @Inject
    public SesResourcePolicyProvider(SesPolicyService policies, ObjectMapper objectMapper) {
        this.policies = policies;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        if (ResourcePolicyProvider.regionalArn(resourceArn, "ses").isEmpty()) {
            return List.of();
        }
        return policies.storedIdentityPolicies(resourceArn).stream()
                .flatMap(policy -> ResourcePolicyProvider.attached(objectMapper, resourceArn, policy)
                        .stream())
                .toList();
    }
}
