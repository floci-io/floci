package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CacheBehavior;
import software.amazon.awssdk.services.cloudfront.model.CopyDistributionResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionResponse;
import software.amazon.awssdk.services.cloudfront.model.CustomErrorResponse;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.DistributionSummary;
import software.amazon.awssdk.services.cloudfront.model.InvalidIfMatchVersionException;
import software.amazon.awssdk.services.cloudfront.model.Origin;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Distributions as the CloudFront SDK lists and copies them: the {@code DistributionSummary} and the staging copy. */
@QuarkusTest
class CloudFrontDistributionListSdkIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void summaryCarriesTheBehaviorsAndErrorResponsesOfTheConfig() {
        DistributionConfig requested = minimalConfig().toBuilder()
                .cacheBehaviors(behaviors -> behaviors.quantity(1).items(CacheBehavior.builder()
                        .pathPattern("api/*")
                        .targetOriginId("site")
                        .viewerProtocolPolicy("https-only")
                        .build()))
                .customErrorResponses(errors -> errors.quantity(1).items(CustomErrorResponse.builder()
                        .errorCode(404)
                        .responsePagePath("/index.html")
                        .responseCode("200")
                        .errorCachingMinTTL(15L)
                        .build()))
                .build();

        try (CloudFrontClient client = client()) {
            CreateDistributionResponse created = client.createDistribution(
                    request -> request.distributionConfig(requested));
            String id = created.distribution().id();
            try {
                DistributionConfig config = config(client, id);
                DistributionSummary summary = summary(client, id);

                assertEquals("api/*", summary.cacheBehaviors().items().getFirst().pathPattern());
                assertEquals(404, summary.customErrorResponses().items().getFirst().errorCode());
                assertEquals("site", summary.defaultCacheBehavior().targetOriginId());
                assertEquals(config.cacheBehaviors(), summary.cacheBehaviors());
                assertEquals(config.customErrorResponses(), summary.customErrorResponses());
                assertEquals(config.defaultCacheBehavior(), summary.defaultCacheBehavior());
            } finally {
                client.deleteDistribution(request -> request.id(id).ifMatch(created.eTag()));
            }
        }
    }

    @Test
    void summaryWithoutBehaviorsOrErrorResponsesReportsQuantityZero() {
        try (CloudFrontClient client = client()) {
            CreateDistributionResponse created = client.createDistribution(
                    request -> request.distributionConfig(minimalConfig()));
            String id = created.distribution().id();
            try {
                DistributionSummary summary = summary(client, id);

                assertNotNull(summary.cacheBehaviors());
                assertEquals(0, summary.cacheBehaviors().quantity());
                assertFalse(summary.cacheBehaviors().hasItems());
                assertNotNull(summary.customErrorResponses());
                assertEquals(0, summary.customErrorResponses().quantity());
                assertFalse(summary.customErrorResponses().hasItems());
            } finally {
                client.deleteDistribution(request -> request.id(id).ifMatch(created.eTag()));
            }
        }
    }

    @Test
    void copyIsListedAsStagingAndLeavesThePrimaryUnchanged() {
        DistributionConfig requested = minimalConfig();
        String copyReference = requested.callerReference() + "-copy";

        try (CloudFrontClient client = client()) {
            CreateDistributionResponse created = client.createDistribution(
                    request -> request.distributionConfig(requested));
            String primaryId = created.distribution().id();
            try {
                DistributionConfig primary = config(client, primaryId);
                CopyDistributionResponse copied = client.copyDistribution(request -> request
                        .primaryDistributionId(primaryId)
                        .ifMatch(created.eTag())
                        .staging(true)
                        .callerReference(copyReference)
                        .enabled(false));
                String copyId = copied.distribution().id();
                String copyETag = copied.eTag();
                try {
                    assertEquals(primary, config(client, primaryId));
                    assertEquals(Boolean.FALSE, primary.staging());
                    assertEquals(primary.toBuilder().callerReference(copyReference).staging(true).build(),
                            config(client, copyId));
                    assertEquals(Boolean.FALSE, summary(client, primaryId).staging());
                    assertEquals(Boolean.TRUE, summary(client, copyId).staging());

                    DistributionConfig edited = config(client, copyId).toBuilder().comment("edited copy").build();
                    copyETag = client.updateDistribution(request -> request
                            .id(copyId).ifMatch(copied.eTag()).distributionConfig(edited)).eTag();

                    assertEquals(edited, config(client, copyId));
                    assertEquals(primary, config(client, primaryId));
                } finally {
                    String currentETag = copyETag;
                    client.deleteDistribution(request -> request.id(copyId).ifMatch(currentETag));
                }
            } finally {
                client.deleteDistribution(request -> request.id(primaryId).ifMatch(created.eTag()));
            }
        }
    }

    @Test
    void copyNeedsTheCurrentETagOfThePrimary() {
        DistributionConfig requested = minimalConfig();

        try (CloudFrontClient client = client()) {
            CreateDistributionResponse created = client.createDistribution(
                    request -> request.distributionConfig(requested));
            String primaryId = created.distribution().id();
            try {
                DistributionConfig primary = config(client, primaryId);
                List<String> listedBefore = listedIds(client);
                for (String ifMatch : Arrays.asList("E3STALEVERSION", null)) {
                    InvalidIfMatchVersionException refused = assertThrows(InvalidIfMatchVersionException.class,
                            () -> client.copyDistribution(request -> request
                                    .primaryDistributionId(primaryId)
                                    .ifMatch(ifMatch)
                                    .staging(true)
                                    .callerReference(requested.callerReference() + "-copy")));
                    assertEquals(400, refused.statusCode());
                    assertEquals("The If-Match version is missing or not valid for the resource.",
                            refused.awsErrorDetails().errorMessage());
                }

                assertEquals(primary, config(client, primaryId));
                assertEquals(listedBefore, listedIds(client));
            } finally {
                client.deleteDistribution(request -> request.id(primaryId).ifMatch(created.eTag()));
            }
        }
    }

    @Test
    void copyOfADisabledPrimaryIsEnabledWhenTheRequestLeavesEnabledOut() {
        DistributionConfig requested = minimalConfig();

        try (CloudFrontClient client = client()) {
            CreateDistributionResponse created = client.createDistribution(
                    request -> request.distributionConfig(requested));
            String primaryId = created.distribution().id();
            try {
                CopyDistributionResponse copied = client.copyDistribution(request -> request
                        .primaryDistributionId(primaryId)
                        .ifMatch(created.eTag())
                        .staging(true)
                        .callerReference(requested.callerReference() + "-copy"));
                String copyId = copied.distribution().id();
                try {
                    assertEquals(Boolean.TRUE, config(client, copyId).enabled());
                    assertEquals(Boolean.FALSE, config(client, primaryId).enabled());
                } finally {
                    DistributionConfig disabled = copied.distribution().distributionConfig().toBuilder()
                            .enabled(false).build();
                    String disabledETag = client.updateDistribution(request -> request
                            .id(copyId).ifMatch(copied.eTag()).distributionConfig(disabled)).eTag();
                    client.deleteDistribution(request -> request.id(copyId).ifMatch(disabledETag));
                }
            } finally {
                client.deleteDistribution(request -> request.id(primaryId).ifMatch(created.eTag()));
            }
        }
    }

    /** Disabled, so that a test can delete the distribution without updating it first. */
    private static DistributionConfig minimalConfig() {
        return DistributionConfig.builder()
                .callerReference("list-summary-" + UUID.randomUUID())
                .comment("list summary")
                .enabled(false)
                .origins(origins -> origins.quantity(1).items(Origin.builder()
                        .id("site")
                        .domainName("example.com")
                        .customOriginConfig(origin -> origin
                                .httpPort(80).httpsPort(443).originProtocolPolicy("http-only"))
                        .build()))
                .defaultCacheBehavior(behavior -> behavior
                        .targetOriginId("site")
                        .viewerProtocolPolicy("allow-all"))
                .build();
    }

    private static DistributionConfig config(CloudFrontClient client, String id) {
        return client.getDistributionConfig(request -> request.id(id)).distributionConfig();
    }

    private static DistributionSummary summary(CloudFrontClient client, String id) {
        return client.listDistributionsPaginator().stream()
                .flatMap(page -> page.distributionList().items().stream())
                .filter(distribution -> id.equals(distribution.id()))
                .findFirst()
                .orElseThrow();
    }

    private static List<String> listedIds(CloudFrontClient client) {
        return client.listDistributionsPaginator().stream()
                .flatMap(page -> page.distributionList().items().stream())
                .map(DistributionSummary::id)
                .toList();
    }

    private CloudFrontClient client() {
        return AwsTestClients.create(CloudFrontClient.builder(), "test", Region.US_EAST_1, endpoint);
    }
}
