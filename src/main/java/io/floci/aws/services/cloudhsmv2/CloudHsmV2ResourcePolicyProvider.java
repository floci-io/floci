package io.floci.aws.services.cloudhsmv2;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy CloudHSM holds on a backup, which shares it with other accounts, to IAM policy
 * evaluation, owned by the account its ARN names, so a call on another account's backup is judged by that policy
 * beside the caller's own, as AWS judges it.
 */
@ApplicationScoped
public class CloudHsmV2ResourcePolicyProvider implements ResourcePolicyProvider {

    private final CloudHsmV2Service cloudHsm;
    private final ObjectMapper objectMapper;

    @Inject
    public CloudHsmV2ResourcePolicyProvider(CloudHsmV2Service cloudHsm, ObjectMapper objectMapper) {
        this.cloudHsm = cloudHsm;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "cloudhsm").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        cloudHsm.storedBackupPolicy(resourceArn).orElse(null));
    }
}
