package io.floci.aws.services.iam;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import jakarta.enterprise.inject.Instance;

import java.util.ArrayList;
import java.util.List;

/**
 * Collects what the registered {@link ResourcePolicyProvider}s supply for one resource. Shared by the
 * request filter, for the resource a request names, and by the authorizer for calls one AWS service
 * makes to another's resource, so both see the same policies and the same owning account.
 */
public final class ResourcePolicyProviders {

    private ResourcePolicyProviders() {
    }

    /**
     * The resource-based policies every provider supplies for {@code resourceArn}, in provider order,
     * or an empty list when there are no providers or none applies.
     */
    public static List<ResourcePolicyProvider.ResourcePolicy> policiesFor(
            Instance<ResourcePolicyProvider> providers, String credentialScope, String resourceArn) {
        return policiesFor(providers, credentialScope, null, resourceArn);
    }

    /** The ARN policies are evaluated on for {@code resourceArn}, as each provider resolves it. */
    public static String resolveResourceArn(Instance<ResourcePolicyProvider> providers, String credentialScope,
                                            String resourceArn) {
        if (providers == null || providers.isUnsatisfied()) {
            return resourceArn;
        }
        String resolved = resourceArn;
        for (ResourcePolicyProvider provider : providers) {
            resolved = provider.resolveResourceArn(credentialScope, resolved);
        }
        return resolved;
    }

    /**
     * The account that owns {@code resourceArn}: the one the first policy supplied for it names, or else the account
     * its ARN names, so a request on another account's resource that supplies no policy is judged as cross-account,
     * where the owner's resource-based policy must allow it too ("AWS allows the request only if both account policy
     * evaluations allow the request", IAM's cross-account policy evaluation logic). Null for an ARN that names no
     * account (an S3 bucket's, an AWS managed policy's), or no ARN.
     */
    public static String ownerAccount(List<ResourcePolicyProvider.ResourcePolicy> policies, String resourceArn) {
        if (policies != null && !policies.isEmpty()) {
            return policies.getFirst().ownerAccountId();
        }
        if (!AwsArnUtils.isArn(resourceArn)) {
            return null;
        }
        String account = AwsArnUtils.parse(resourceArn).accountId();
        return AccountResolver.isAccountId(account) ? account : null;
    }

    /** The policies applying to an action, as determined by each resource-owning service. */
    public static List<ResourcePolicyProvider.ResourcePolicy> policiesFor(
            Instance<ResourcePolicyProvider> providers, String credentialScope, String action, String resourceArn) {
        if (providers == null || providers.isUnsatisfied()) {
            return List.of();
        }
        List<ResourcePolicyProvider.ResourcePolicy> policies = new ArrayList<>();
        for (ResourcePolicyProvider provider : providers) {
            List<ResourcePolicyProvider.ResourcePolicy> supplied =
                    action == null ? provider.getResourcePolicies(credentialScope, resourceArn)
                            : provider.getResourcePolicies(credentialScope, action, resourceArn);
            if (supplied != null && !supplied.isEmpty()) {
                policies.addAll(supplied);
            }
        }
        return policies;
    }
}
