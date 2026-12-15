package io.floci.aws.services.wafv2;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the permission policy WAF holds on a rule group, which shares it with other accounts, to IAM policy
 * evaluation, owned by the account its ARN names, so a call on another account's rule group is judged by that
 * policy beside the caller's own, as AWS judges it.
 */
@ApplicationScoped
public class WafV2ResourcePolicyProvider implements ResourcePolicyProvider {

    private final WafV2Service waf;
    private final ObjectMapper objectMapper;

    @Inject
    public WafV2ResourcePolicyProvider(WafV2Service waf, ObjectMapper objectMapper) {
        this.waf = waf;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "wafv2").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        waf.storedPermissionPolicy(resourceArn).orElse(null));
    }
}
