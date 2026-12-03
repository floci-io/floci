package io.floci.aws.services.ssm;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy of an SSM parameter to IAM policy evaluation, owned by the account its ARN names: the
 * policy that shares the parameter with other accounts. A call on another account's parameter is judged by it beside
 * the caller's own policies, as AWS judges it.
 */
@ApplicationScoped
public class SsmResourcePolicyProvider implements ResourcePolicyProvider {

    private final SsmService ssm;
    private final ObjectMapper objectMapper;

    @Inject
    public SsmResourcePolicyProvider(SsmService ssm, ObjectMapper objectMapper) {
        this.ssm = ssm;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "ssm").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        ssm.storedParameterPolicy(resourceArn).orElse(null));
    }
}
