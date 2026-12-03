package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ElbV2HealthIntervalIntegrationTest {

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 4, 301, Integer.MAX_VALUE})
    void invalidIntervalRejectsCreateAndPreservesUpdatedGroup(int interval) {
        try (ElasticLoadBalancingV2Client client = AwsTestClients.create(
                ElasticLoadBalancingV2Client.builder(), "000000000000", Region.US_EAST_1)) {
            String name = "interval-" + UUID.randomUUID().toString().substring(0, 8);
            ElasticLoadBalancingV2Exception createError = assertThrows(ElasticLoadBalancingV2Exception.class,
                    () -> client.createTargetGroup(r -> r.name(name).targetType("ip").protocol("HTTP")
                            .port(80).vpcId("vpc-health").healthCheckIntervalSeconds(interval)));
            assertValidationError(createError, interval);
            assertTrue(client.describeTargetGroups().targetGroups().stream()
                    .noneMatch(group -> name.equals(group.targetGroupName())));

            TargetGroup group = client.createTargetGroup(r -> r.name(name).targetType("ip").protocol("HTTP")
                    .port(80).vpcId("vpc-health").healthCheckPath("/original")).targetGroups().getFirst();
            try {
                ElasticLoadBalancingV2Exception modifyError = assertThrows(ElasticLoadBalancingV2Exception.class,
                        () -> client.modifyTargetGroup(r -> r.targetGroupArn(group.targetGroupArn())
                                .healthCheckPath("/changed").healthCheckIntervalSeconds(interval)));
                assertValidationError(modifyError, interval);
                TargetGroup retained = client.describeTargetGroups(r -> r.targetGroupArns(group.targetGroupArn()))
                        .targetGroups().getFirst();
                assertEquals("/original", retained.healthCheckPath());
                assertEquals(30, retained.healthCheckIntervalSeconds());
            } finally {
                client.deleteTargetGroup(r -> r.targetGroupArn(group.targetGroupArn()));
            }
        }
    }

    @Test
    void intervalValidationPrecedesMissingTargetGroupLookup() {
        try (ElasticLoadBalancingV2Client client = AwsTestClients.create(
                ElasticLoadBalancingV2Client.builder(), "000000000000", Region.US_EAST_1)) {
            String name = "interval-missing-" + UUID.randomUUID().toString().substring(0, 8);
            String arn = client.createTargetGroup(r -> r.name(name).targetType("ip").protocol("HTTP")
                    .port(80).vpcId("vpc-health")).targetGroups().getFirst().targetGroupArn();
            client.deleteTargetGroup(r -> r.targetGroupArn(arn));

            ElasticLoadBalancingV2Exception invalid = assertThrows(ElasticLoadBalancingV2Exception.class,
                    () -> client.modifyTargetGroup(r -> r.targetGroupArn(arn).healthCheckIntervalSeconds(301)));
            assertValidationError(invalid, 301);

            for (int interval : new int[] {5, 300}) {
                ElasticLoadBalancingV2Exception missing = assertThrows(ElasticLoadBalancingV2Exception.class,
                        () -> client.modifyTargetGroup(r -> r.targetGroupArn(arn)
                                .healthCheckIntervalSeconds(interval)));
                assertEquals("TargetGroupNotFound", missing.awsErrorDetails().errorCode());
            }
        }
    }

    private static void assertValidationError(ElasticLoadBalancingV2Exception error, int interval) {
        assertEquals("ValidationError", error.awsErrorDetails().errorCode());
        assertEquals(400, error.statusCode());
        assertTrue(error.getMessage().contains("healthCheckIntervalSeconds"));
        String constraint = interval < 5 ? "greater than or equal to 5" : "less than or equal to 300";
        assertTrue(error.getMessage().contains(constraint));
    }
}
