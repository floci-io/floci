package io.floci.aws.services.organizations;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Supplies the resource policy of an organization to IAM policy evaluation, owned by its management account, the one an
 * Organizations ARN names: it delegates the organization's administration to member accounts on the resources its
 * statements name, so a member's call on the organization's resources is judged by it beside the member's own
 * policies, as AWS judges it. A handshake is one of them: the policy gives the actions its page lists, a handshake's
 * description among them, and no other ({@link ResourcePolicyRequirements#givenByNoPolicy}), so accepting or declining
 * one is judged on the recipient's own policies.
 *
 * <p>The ARN of a policy AWS manages names no organization ({@code arn:aws:organizations::aws:policy/...}), and a
 * delegation policy names it too, so it is governed by the policy of the caller's organization. Its management account
 * is named even with no policy to supply, for a member's request to be refused without one.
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
        return organizations.storedResourcePolicy(resourceArn)
                .filter(policy -> !policy.isBlank())
                .map(policy -> List.of(new ResourcePolicy(policy, AwsArnUtils.parse(resourceArn).accountId())))
                .or(() -> organizations.organizationWithManagedPolicy(regionResolver.getAccountId(), resourceArn)
                        .map(organization -> List.of(new ResourcePolicy(
                                organizations.resourcePolicyAsKept(organization), organization.getMasterAccountId()))))
                .orElse(List.of());
    }
}
