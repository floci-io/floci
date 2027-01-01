package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CachePolicyConfig;
import software.amazon.awssdk.services.cloudfront.model.CreateCachePolicyResponse;
import software.amazon.awssdk.services.cloudfront.model.InvalidArgumentException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class CloudFrontCachePolicyTest {

    private static final String NEGATIVE_MIN_TTL = "The parameter MinTTL is not within allowed range.";
    private static final String TTL_ORDER = "MinTTL, MaxTTL and DefaultTTL should follow order MinTTL less than or"
            + " equal to DefaultTTL less than or equal to MaxTTL";

    @Test
    void refusesANegativeMinTtlAndTtlsOutOfOrderAndAcceptsZero() {
        String name = TestFixtures.uniqueName("cloudfront-cache-ttl");
        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient()) {
            assertCreateRefused(cloudFront, config(name, -1, 0, 3600), NEGATIVE_MIN_TTL);
            assertCreateRefused(cloudFront, config(name, 3600, 86400, 60), TTL_ORDER);
            assertCreateRefused(cloudFront, config(name, 100, 50, 1000), TTL_ORDER);
            assertCreateRefused(cloudFront, config(name, 100, 5000, 1000), TTL_ORDER);

            CreateCachePolicyResponse created = cloudFront.createCachePolicy(
                    request -> request.cachePolicyConfig(config(name, 0, 0, 3600)));
            String id = created.cachePolicy().id();
            try {
                assertRefused(catchThrowableOfType(
                        () -> cloudFront.updateCachePolicy(request -> request
                                .id(id).ifMatch(created.eTag()).cachePolicyConfig(config(name, -1, 0, 3600))),
                        InvalidArgumentException.class), NEGATIVE_MIN_TTL);

                assertThat(cloudFront.getCachePolicyConfig(request -> request.id(id)).cachePolicyConfig().minTTL())
                        .isZero();
            } finally {
                cloudFront.deleteCachePolicy(request -> request.id(id).ifMatch(created.eTag()));
            }
        }
    }

    private static void assertCreateRefused(CloudFrontClient cloudFront, CachePolicyConfig config, String message) {
        assertRefused(catchThrowableOfType(
                () -> cloudFront.createCachePolicy(request -> request.cachePolicyConfig(config)),
                InvalidArgumentException.class), message);
    }

    private static void assertRefused(InvalidArgumentException refused, String message) {
        assertThat(refused).isNotNull();
        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(refused.awsErrorDetails().errorMessage()).isEqualTo(message);
    }

    private static CachePolicyConfig config(String name, long minTtl, long defaultTtl, long maxTtl) {
        return CachePolicyConfig.builder()
                .name(name)
                .comment("")
                .minTTL(minTtl)
                .defaultTTL(defaultTtl)
                .maxTTL(maxTtl)
                .parametersInCacheKeyAndForwardedToOrigin(parameters -> parameters
                        .enableAcceptEncodingGzip(false)
                        .enableAcceptEncodingBrotli(false)
                        .headersConfig(headers -> headers.headerBehavior("none"))
                        .cookiesConfig(cookies -> cookies.cookieBehavior("none"))
                        .queryStringsConfig(queryStrings -> queryStrings.queryStringBehavior("none")))
                .build();
    }
}
