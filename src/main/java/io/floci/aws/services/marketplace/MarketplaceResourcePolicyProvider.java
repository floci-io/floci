package io.floci.aws.services.marketplace;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy AWS Marketplace Catalog holds on an entity or change set to IAM policy evaluation,
 * owned by the account its ARN names, so a call on another account's entity is judged by that policy beside the
 * caller's own, as AWS judges it.
 */
@ApplicationScoped
public class MarketplaceResourcePolicyProvider implements ResourcePolicyProvider {

    private final MarketplaceService marketplace;
    private final ObjectMapper objectMapper;

    @Inject
    public MarketplaceResourcePolicyProvider(MarketplaceService marketplace, ObjectMapper objectMapper) {
        this.marketplace = marketplace;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "aws-marketplace").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        marketplace.storedResourcePolicy(resourceArn).orElse(null));
    }
}
