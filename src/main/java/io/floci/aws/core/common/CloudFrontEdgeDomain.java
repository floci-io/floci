package io.floci.aws.core.common;

import java.util.Optional;
import java.util.UUID;

/**
 * The CloudFront distribution AWS puts in front of a custom domain, an edge-optimized API Gateway
 * domain or an AppSync custom domain: a distribution domain name on the CloudFront suffix of the
 * partition (or the configured one), and the partition's CloudFront hosted zone, which a Route 53
 * alias record targets. A name generated on the commercial fallback suffix has no alias zone.
 *
 * @param domainName   the distribution domain name, {@code d<13 hex>.<suffix>}
 * @param hostedZoneId the partition's CloudFront hosted zone, or null for a fallback name or an unpublished zone
 */
public record CloudFrontEdgeDomain(String domainName, String hostedZoneId) {

    /**
     * @param partition        the partition the domain is created in, as the caller's
     *                         {@link RegionResolver#partitionForRegion} resolves it, so a region no
     *                         partition publishes falls to the deployment's partition, not the
     *                         commercial one
     * @param configuredSuffix {@code floci.services.cloudfront.domain-suffix}, or null when unset
     */
    public static CloudFrontEdgeDomain create(String partition, String configuredSuffix) {
        String distributionId = "d" + UUID.randomUUID().toString().replace("-", "").substring(0, 13);
        Optional<String> suffix = configuredOrPartitionSuffix(configuredSuffix, partition);
        String hostedZoneId = suffix.isPresent() ? AwsRegionFacts.cloudFrontHostedZoneId(partition).orElse(null) : null;
        return new CloudFrontEdgeDomain(distributionId + "." + suffix.orElseGet(CloudFrontEdgeDomain::commercialSuffix),
                hostedZoneId);
    }

    /**
     * The suffix of a generated distribution domain name. An explicitly configured suffix wins in
     * every partition; otherwise it is the partition's own ({@code cloudfront.cn} in China), and
     * the commercial one when the region facts supply no suffix.
     *
     * @param configuredSuffix {@code floci.services.cloudfront.domain-suffix}, or null when unset
     */
    public static String domainSuffix(String configuredSuffix, String partition) {
        return configuredOrPartitionSuffix(configuredSuffix, partition).orElseGet(CloudFrontEdgeDomain::commercialSuffix);
    }

    private static Optional<String> configuredOrPartitionSuffix(String configuredSuffix, String partition) {
        if (configuredSuffix != null && !configuredSuffix.isBlank()) {
            return Optional.of(configuredSuffix);
        }
        return AwsRegionFacts.cloudFrontDomainSuffix(partition);
    }

    private static String commercialSuffix() {
        return AwsRegionFacts.cloudFrontDomainSuffix(AwsRegions.DEFAULT_PARTITION).orElseThrow();
    }
}
