package io.floci.aws.services.organizations;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Supplies the resource policy of an organization to IAM policy evaluation, owned by its management account, the one an
 * Organizations ARN names: it delegates the organization's administration to member accounts on the resources its
 * statements name, so a member's call on the organization's resources is judged by it beside the member's own
 * policies, as AWS judges it. A handshake the asking account receives is none of them: its recipient accepts,
 * declines or reads it on its own policies ({@link StoredResourceArns#reachedInItsAccount}), an invitee belonging to
 * no organization and accepting or declining a handshake being no action a delegation policy grants.
 */
@ApplicationScoped
public class OrganizationsResourcePolicyProvider implements ResourcePolicyProvider {

    private final OrganizationsService organizations;
    private final RegionResolver regionResolver;

    @Inject
    public OrganizationsResourcePolicyProvider(OrganizationsService organizations, RegionResolver regionResolver) {
        this.organizations = organizations;
        this.regionResolver = regionResolver;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        if (organizations.handshakeSentTo(resourceArn, regionResolver.getAccountId())) {
            return List.of();
        }
        return organizations.storedResourcePolicy(resourceArn)
                .filter(policy -> !policy.isBlank())
                .map(policy -> List.of(new ResourcePolicy(policy, AwsArnUtils.parse(resourceArn).accountId())))
                .orElse(List.of());
    }
}
