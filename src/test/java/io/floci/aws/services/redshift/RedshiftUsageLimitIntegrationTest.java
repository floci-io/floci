package io.floci.aws.services.redshift;

import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.RedshiftContainerMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.ClusterNotFoundException;
import software.amazon.awssdk.services.redshift.model.CreateUsageLimitResponse;
import software.amazon.awssdk.services.redshift.model.InvalidUsageLimitException;
import software.amazon.awssdk.services.redshift.model.ModifyUsageLimitResponse;
import software.amazon.awssdk.services.redshift.model.Tag;
import software.amazon.awssdk.services.redshift.model.TaggedResource;
import software.amazon.awssdk.services.redshift.model.UsageLimit;
import software.amazon.awssdk.services.redshift.model.UsageLimitAlreadyExistsException;
import software.amazon.awssdk.services.redshift.model.UsageLimitBreachAction;
import software.amazon.awssdk.services.redshift.model.UsageLimitFeatureType;
import software.amazon.awssdk.services.redshift.model.UsageLimitLimitType;
import software.amazon.awssdk.services.redshift.model.UsageLimitNotFoundException;
import software.amazon.awssdk.services.redshift.model.UsageLimitPeriod;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The usage limit actions of a provisioned cluster through the AWS SDK for Java: the limit an SDK reads back,
 * the filters of DescribeUsageLimits, the tag calls on a limit's ARN, the modeled faults, and the limits going
 * with their cluster. The cluster's container is mocked, so the test needs no Docker.
 */
@QuarkusTest
class RedshiftUsageLimitIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @BeforeEach
    void prepareRuntime() {
        RedshiftContainerMocks.startWithoutDocker(containers);
    }

    @Test
    void sdkRoundTripsUsageLimitsTheirTagsAndTheirFaults() {
        String cluster = "limits-" + UUID.randomUUID().toString().substring(0, 8);
        try (RedshiftClient client = client()) {
            client.createCluster(request -> request.clusterIdentifier(cluster).nodeType("dc2.large")
                    .masterUsername("admin").masterUserPassword("Secret123"));
            try {
                CreateUsageLimitResponse spectrum = client.createUsageLimit(request -> request
                        .clusterIdentifier(cluster).featureType(UsageLimitFeatureType.SPECTRUM)
                        .limitType(UsageLimitLimitType.DATA_SCANNED).amount(10L)
                        .tags(Tag.builder().key("team").value("data").build()));
                assertEquals(cluster, spectrum.clusterIdentifier());
                assertEquals(UsageLimitFeatureType.SPECTRUM, spectrum.featureType());
                assertEquals(UsageLimitLimitType.DATA_SCANNED, spectrum.limitType());
                assertEquals(10L, spectrum.amount());
                assertEquals(UsageLimitPeriod.MONTHLY, spectrum.period());
                assertEquals(UsageLimitBreachAction.LOG, spectrum.breachAction());
                assertEquals(List.of(Tag.builder().key("team").value("data").build()), spectrum.tags());

                CreateUsageLimitResponse scaling = client.createUsageLimit(request -> request
                        .clusterIdentifier(cluster).featureType(UsageLimitFeatureType.CONCURRENCY_SCALING)
                        .limitType(UsageLimitLimitType.TIME).amount(60L).period(UsageLimitPeriod.WEEKLY)
                        .breachAction(UsageLimitBreachAction.DISABLE)
                        .tags(Tag.builder().key("note").value("").build(),
                                Tag.builder().key("stage").value("prod").build()));

                assertEquals(2, client.describeUsageLimits(request -> request.clusterIdentifier(cluster))
                        .usageLimits().size());
                UsageLimit byId = client.describeUsageLimits(request -> request
                        .usageLimitId(scaling.usageLimitId())).usageLimits().getFirst();
                assertEquals(UsageLimitPeriod.WEEKLY, byId.period());
                assertEquals(UsageLimitBreachAction.DISABLE, byId.breachAction());
                assertEquals(List.of(spectrum.usageLimitId()), ids(client.describeUsageLimits(request -> request
                        .clusterIdentifier(cluster).featureType(UsageLimitFeatureType.SPECTRUM)).usageLimits()));
                assertEquals(List.of(spectrum.usageLimitId()), ids(client.describeUsageLimits(request -> request
                        .clusterIdentifier(cluster).tagKeys("team")).usageLimits()));
                assertTrue(client.describeUsageLimits(request -> request.clusterIdentifier(cluster)
                        .tagValues("absent")).usageLimits().isEmpty());
                assertEquals(List.of(scaling.usageLimitId()), ids(client.describeUsageLimits(request -> request
                        .clusterIdentifier(cluster).tagValues("")).usageLimits()));
                assertTrue(client.describeUsageLimits(request -> request.clusterIdentifier(cluster)
                        .tagValues(" ")).usageLimits().isEmpty());
                assertTrue(client.describeUsageLimits(request -> request.clusterIdentifier(cluster)
                        .tagKeys("stage").tagValues("")).usageLimits().isEmpty());
                assertEquals(List.of(scaling.usageLimitId()), ids(client.describeUsageLimits(request -> request
                        .clusterIdentifier(cluster).tagKeys("note").tagValues("")).usageLimits()));

                ModifyUsageLimitResponse modified = client.modifyUsageLimit(request -> request
                        .usageLimitId(spectrum.usageLimitId()).amount(25L)
                        .breachAction(UsageLimitBreachAction.EMIT_METRIC));
                assertEquals(25L, modified.amount());
                assertEquals(UsageLimitBreachAction.EMIT_METRIC, modified.breachAction());
                assertEquals(UsageLimitPeriod.MONTHLY, modified.period());

                TaggedResource tagged = client.describeTags(request -> request.resourceType("usagelimit"))
                        .taggedResources().stream()
                        .filter(resource -> resource.resourceName().endsWith(":" + spectrum.usageLimitId()))
                        .findFirst().orElseThrow();
                assertEquals("usagelimit", tagged.resourceType());
                assertTrue(tagged.resourceName().contains(":usagelimit:"), tagged.resourceName());
                client.createTags(request -> request.resourceName(tagged.resourceName())
                        .tags(Tag.builder().key("stage").value("prod").build()));
                client.deleteTags(request -> request.resourceName(tagged.resourceName()).tagKeys("team"));
                assertEquals(List.of(Tag.builder().key("stage").value("prod").build()),
                        client.describeUsageLimits(request -> request.usageLimitId(spectrum.usageLimitId()))
                                .usageLimits().getFirst().tags());
                assertEquals(List.of("stage"), client.describeTags(request -> request
                        .resourceName(tagged.resourceName())).taggedResources().stream()
                        .map(resource -> resource.tag().key()).toList());

                assertThrows(UsageLimitAlreadyExistsException.class, () -> client.createUsageLimit(request ->
                        request.clusterIdentifier(cluster).featureType(UsageLimitFeatureType.CONCURRENCY_SCALING)
                                .limitType(UsageLimitLimitType.TIME).amount(60L).period(UsageLimitPeriod.WEEKLY)
                                .breachAction(UsageLimitBreachAction.DISABLE)));
                assertThrows(InvalidUsageLimitException.class, () -> client.createUsageLimit(request -> request
                        .clusterIdentifier(cluster).featureType(UsageLimitFeatureType.SPECTRUM)
                        .limitType(UsageLimitLimitType.TIME).amount(10L)));
                assertEquals(404, assertThrows(ClusterNotFoundException.class, () -> client.createUsageLimit(
                        request -> request.clusterIdentifier(cluster + "-absent")
                                .featureType(UsageLimitFeatureType.SPECTRUM)
                                .limitType(UsageLimitLimitType.DATA_SCANNED).amount(10L))).statusCode());
                assertEquals(404, assertThrows(ClusterNotFoundException.class, () -> client.describeUsageLimits(
                        request -> request.clusterIdentifier(cluster + "-absent"))).statusCode());

                client.deleteUsageLimit(request -> request.usageLimitId(scaling.usageLimitId()));
                assertEquals(404, assertThrows(UsageLimitNotFoundException.class, () -> client.deleteUsageLimit(
                        request -> request.usageLimitId(scaling.usageLimitId()))).statusCode());
                assertEquals(404, assertThrows(UsageLimitNotFoundException.class, () -> client.modifyUsageLimit(
                        request -> request.usageLimitId(scaling.usageLimitId()).amount(5L))).statusCode());
            } finally {
                client.deleteCluster(request -> request.clusterIdentifier(cluster).skipFinalClusterSnapshot(true));
            }
            assertTrue(client.describeUsageLimits(request -> { }).usageLimits().stream()
                    .noneMatch(limit -> cluster.equals(limit.clusterIdentifier())));
        }
    }

    private static List<String> ids(List<UsageLimit> limits) {
        return limits.stream().map(UsageLimit::usageLimitId).toList();
    }

    private RedshiftClient client() {
        return RedshiftClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }
}
