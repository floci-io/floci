package io.floci.aws.services.backup;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the access policy AWS Backup holds on a backup vault to IAM policy evaluation, owned by the account its
 * ARN names, so a call on another account's vault is judged by that policy beside the caller's own, as AWS judges
 * it.
 */
@ApplicationScoped
public class BackupResourcePolicyProvider implements ResourcePolicyProvider {

    private final BackupService backup;
    private final ObjectMapper objectMapper;

    @Inject
    public BackupResourcePolicyProvider(BackupService backup, ObjectMapper objectMapper) {
        this.backup = backup;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "backup").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        backup.storedAccessPolicy(resourceArn).orElse(null));
    }
}
