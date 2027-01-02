package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionResponse;
import software.amazon.awssdk.services.cloudfront.model.CustomErrorResponse;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.InvalidArgumentException;
import software.amazon.awssdk.services.cloudfront.model.Origin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class CloudFrontCustomErrorResponseTest {

    @Test
    void refusesANegativeErrorCachingMinTtlAndAcceptsZero() {
        assumeFalse(
                TestFixtures.isRealAws(),
                "The immediate distribution lifecycle in this test is emulator-specific");

        try (CloudFrontClient cloudFront = TestFixtures.cloudFrontClient()) {
            assertRefused(catchThrowableOfType(
                    () -> cloudFront.createDistribution(request -> request.distributionConfig(config(-1))),
                    InvalidArgumentException.class));

            CreateDistributionResponse created = cloudFront.createDistribution(
                    request -> request.distributionConfig(config(0)));
            String id = created.distribution().id();
            try {
                DistributionConfig negative = created.distribution().distributionConfig().toBuilder()
                        .customErrorResponses(config(-1).customErrorResponses())
                        .build();
                assertRefused(catchThrowableOfType(
                        () -> cloudFront.updateDistribution(request -> request
                                .id(id).ifMatch(created.eTag()).distributionConfig(negative)),
                        InvalidArgumentException.class));

                assertThat(cloudFront.getDistributionConfig(request -> request.id(id)).distributionConfig()
                        .customErrorResponses().items().get(0).errorCachingMinTTL()).isZero();
            } finally {
                cloudFront.deleteDistribution(request -> request.id(id).ifMatch(created.eTag()));
            }
        }
    }

    private static void assertRefused(InvalidArgumentException refused) {
        assertThat(refused).isNotNull();
        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(refused.awsErrorDetails().errorMessage())
                .isEqualTo("The parameter ErrorCachingMinTTL is not within allowed range.");
    }

    /** Disabled, so that the test can delete the distribution without updating it first. */
    private static DistributionConfig config(long errorCachingMinTtl) {
        return DistributionConfig.builder()
                .callerReference(TestFixtures.uniqueName("cloudfront-error-ttl"))
                .comment("")
                .enabled(false)
                .origins(origins -> origins.quantity(1).items(Origin.builder()
                        .id("origin")
                        .domainName("example.com")
                        .customOriginConfig(origin -> origin
                                .httpPort(80).httpsPort(443).originProtocolPolicy("https-only"))
                        .build()))
                .customErrorResponses(errors -> errors.quantity(1).items(CustomErrorResponse.builder()
                        .errorCode(502)
                        .errorCachingMinTTL(errorCachingMinTtl)
                        .build()))
                .defaultCacheBehavior(behavior -> behavior
                        .targetOriginId("origin")
                        .viewerProtocolPolicy("allow-all"))
                .build();
    }
}
