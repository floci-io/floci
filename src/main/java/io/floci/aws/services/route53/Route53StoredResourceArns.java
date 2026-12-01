package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Route 53 of the resources a request names: the tags it keeps on a resource it holds, which the
 * request-resources table's resource-tag keys for its type take as their values ({@code aws:ResourceTag/<key>}). The
 * table gives such keys to a health check source alone, which Route 53 here does not hold yet, so no condition reads
 * them until it does; the tags of every resource it holds are read by the ARN's {@code <type>/<id>}, as the tag
 * operations keep them, so a type the table gives keys to is read once Route 53 holds its resources.
 */
@ApplicationScoped
public class Route53StoredResourceArns implements StoredResourceArns {

    private final Route53Service route53;
    private final RegionResolver regionResolver;

    @Inject
    public Route53StoredResourceArns(Route53Service route53, RegionResolver regionResolver) {
        this.route53 = route53;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "route53";
    }

    /** A request names a Route 53 resource by the id its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>A Route 53 ARN names no account ({@code arn:aws:route53:::hostedzone/<id>}): the resource is the caller's.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "route53")) {
            return Map.of();
        }
        String[] resource = AwsArnUtils.parse(arn).resource().split("/", 2);
        if (resource.length != 2 || resource[1].isEmpty()) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(
                route53.heldTags(resource[0], resource[1], regionResolver.getAccountId()));
    }
}
