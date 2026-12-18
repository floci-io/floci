package io.floci.aws.services.organizations;

import io.floci.aws.core.common.AwsArnUtils;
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
 */
@ApplicationScoped
public class OrganizationsResourcePolicyProvider implements ResourcePolicyProvider {

    private final OrganizationsService organizations;

    @Inject
    public OrganizationsResourcePolicyProvider(OrganizationsService organizations) {
        this.organizations = organizations;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return organizations.storedResourcePolicy(resourceArn)
                .filter(policy -> !policy.isBlank())
                .map(policy -> List.of(new ResourcePolicy(policy, AwsArnUtils.parse(resourceArn).accountId())))
                .orElse(List.of());
    }
}
