package io.floci.aws.services.secretsmanager;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy Secrets Manager holds on a secret to IAM policy evaluation, owned by the account its
 * ARN names, so a call on another account's secret is judged by that policy beside the caller's own, as AWS judges
 * it.
 */
@ApplicationScoped
public class SecretsManagerResourcePolicyProvider implements ResourcePolicyProvider {

    private final SecretsManagerService secrets;
    private final ObjectMapper objectMapper;

    @Inject
    public SecretsManagerResourcePolicyProvider(SecretsManagerService secrets, ObjectMapper objectMapper) {
        this.secrets = secrets;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "secretsmanager").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        secrets.storedResourcePolicy(resourceArn).orElse(null));
    }
}
