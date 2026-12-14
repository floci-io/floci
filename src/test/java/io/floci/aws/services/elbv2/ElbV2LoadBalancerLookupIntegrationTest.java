package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerNotFoundException;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class ElbV2LoadBalancerLookupIntegrationTest {

    private static final String MISSING_ARN =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/missing-lb/0123456789abcdef";

    @Test
    void describeLoadBalancersRefusesARequestNamingOneMissingBalancer() {
        try (ElasticLoadBalancingV2Client client = AwsTestClients.create(
                ElasticLoadBalancingV2Client.builder(), "000000000000", Region.US_EAST_1)) {
            String name = "sdk-lookup-" + UUID.randomUUID().toString().substring(0, 8);
            String arn = AlbFixtures.createLoadBalancer(name);
            try {
                String missingName = "missing-lb-" + UUID.randomUUID().toString().substring(0, 8);

                assertEquals(List.of(arn), client.describeLoadBalancers(r -> r.names(name, name))
                        .loadBalancers().stream().map(LoadBalancer::loadBalancerArn).toList());

                for (List<String> names : List.of(List.of(name, missingName), List.of(missingName, name))) {
                    LoadBalancerNotFoundException error = assertThrows(LoadBalancerNotFoundException.class,
                            () -> client.describeLoadBalancers(r -> r.names(names)));
                    assertEquals(400, error.statusCode());
                    assertEquals("LoadBalancerNotFound", error.awsErrorDetails().errorCode());
                }
                for (List<String> arns : List.of(List.of(arn, MISSING_ARN), List.of(MISSING_ARN, arn))) {
                    LoadBalancerNotFoundException error = assertThrows(LoadBalancerNotFoundException.class,
                            () -> client.describeLoadBalancers(r -> r.loadBalancerArns(arns)));
                    assertEquals(400, error.statusCode());
                    assertEquals("LoadBalancerNotFound", error.awsErrorDetails().errorCode());
                }
            } finally {
                AlbFixtures.deleteLoadBalancer(arn);
            }
        }
    }
}
