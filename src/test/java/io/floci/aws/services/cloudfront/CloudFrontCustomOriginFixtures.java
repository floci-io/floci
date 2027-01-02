package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.testing.PartitionCleanup;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Enabled distributions with one custom origin and no caching, removed after the test. */
final class CloudFrontCustomOriginFixtures {

    static final List<String> READ_METHODS = List.of("GET", "HEAD");
    static final List<String> ALL_METHODS = List.of("GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE");

    private static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";

    private CloudFrontCustomOriginFixtures() {
    }

    static Origin customOrigin(String domain, String originPath, int httpPort, int httpsPort, String protocolPolicy) {
        Origin origin = new Origin();
        origin.setId("custom");
        origin.setDomainName(domain);
        origin.setOriginPath(originPath);
        Map<String, Object> customOriginConfig = new LinkedHashMap<>();
        customOriginConfig.put("HTTPPort", String.valueOf(httpPort));
        customOriginConfig.put("HTTPSPort", String.valueOf(httpsPort));
        customOriginConfig.put("OriginProtocolPolicy", protocolPolicy);
        origin.setCustomOriginConfig(customOriginConfig);
        return origin;
    }

    static Distribution createDistribution(CloudFrontService cloudFrontService, PartitionCleanup cleanup,
                                           Origin origin, String originRequestPolicyId,
                                           List<String> allowedMethods, String... aliases) {
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId(origin.getId());
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setAllowedMethods(allowedMethods);
        behavior.setCachePolicyId(CACHING_DISABLED);
        behavior.setOriginRequestPolicyId(originRequestPolicyId);
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setAliases(List.of(aliases));
        config.setOrigins(List.of(origin));
        config.setDefaultCacheBehavior(behavior);
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        Distribution created = cloudFrontService.createDistribution(distribution, Map.of());
        cleanup.register(() -> cloudFrontService.removeDistribution(created.getId()));
        return created;
    }
}
