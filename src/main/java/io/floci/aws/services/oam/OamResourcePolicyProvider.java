package io.floci.aws.services.oam;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the policy OAM holds on a sink to IAM policy evaluation, owned by the account its ARN names, so a link
 * to another account's sink is judged by that policy beside the caller's own, as AWS judges it.
 */
@ApplicationScoped
public class OamResourcePolicyProvider implements ResourcePolicyProvider {

    private final OamService oam;
    private final ObjectMapper objectMapper;

    @Inject
    public OamResourcePolicyProvider(OamService oam, ObjectMapper objectMapper) {
        this.oam = oam;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "oam").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        oam.storedSinkPolicy(resourceArn).orElse(null));
    }
}
