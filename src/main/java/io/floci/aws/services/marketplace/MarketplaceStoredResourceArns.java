package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks AWS Marketplace of the resources a request names: the tags the catalog keeps on an entity or a change
 * set and the tags of a deployment configuration or parameter and of a data subscription, types the Service Reference
 * gives {@code aws:ResourceTag/<key>}, which the request-resources table's resource-tag keys for the type take as
 * their values. Every type is named by the ids its ARN carries, and an entity a request names by its catalog and id
 * alone by the ARN the catalog minted it with.
 */
@ApplicationScoped
public class MarketplaceStoredResourceArns implements StoredResourceArns {

    private final MarketplaceService catalog;
    private final MarketplaceDeploymentService deployment;
    private final MarketplaceDataSubscriptionService subscriptions;

    @Inject
    public MarketplaceStoredResourceArns(MarketplaceService catalog, MarketplaceDeploymentService deployment,
                                         MarketplaceDataSubscriptionService subscriptions) {
        this.catalog = catalog;
        this.deployment = deployment;
        this.subscriptions = subscriptions;
    }

    @Override
    public String namespace() {
        return "aws-marketplace";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The catalog entity an Entity ARN with its entity type open names, as DescribeEntity or StartAssessment give it by
     * their catalog and entity id, so IAM checks the entity under the ARN its type is part of.
     */
    @Override
    public Optional<String> resolveStoredArn(String arn) {
        return catalog.storedEntityArn(arn);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        Map<String, String> tags = catalog.storedTags(arn);
        if (tags.isEmpty()) {
            tags = deployment.storedTags(arn);
        }
        if (tags.isEmpty()) {
            tags = subscriptions.storedTags(arn);
        }
        return StoredResourceArns.withEmptyValues(tags);
    }
}
