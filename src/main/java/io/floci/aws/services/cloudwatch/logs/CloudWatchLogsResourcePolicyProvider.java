package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies a CloudWatch Logs destination's access policy to IAM policy evaluation, owned by the account the ARN names:
 * the policy that authorizes other accounts to register a subscription filter against the destination. A call on
 * another account's destination is judged by it beside the caller's own policies, as AWS judges it. The resource
 * policies {@code PutResourcePolicy} sets are not supplied: AWS enforces them only for AWS service principals, "not IAM
 * users, roles, or cross-account principals".
 */
@ApplicationScoped
public class CloudWatchLogsResourcePolicyProvider implements ResourcePolicyProvider {

    private final CloudWatchLogsCrossAccountService crossAccount;
    private final ObjectMapper objectMapper;

    @Inject
    public CloudWatchLogsResourcePolicyProvider(CloudWatchLogsCrossAccountService crossAccount,
                                                ObjectMapper objectMapper) {
        this.crossAccount = crossAccount;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "logs").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        crossAccount.storedDestinationPolicy(resourceArn).orElse(null));
    }
}
