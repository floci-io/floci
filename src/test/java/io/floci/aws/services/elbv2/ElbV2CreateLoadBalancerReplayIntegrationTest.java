package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class ElbV2CreateLoadBalancerReplayIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void repeatingACreateWithTheSameSettingsReturnsTheSameLoadBalancer() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             ElasticLoadBalancingV2Client elb = AwsTestClients.create(
                     ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            List<String> subnets = twoDefaultSubnets(ec2);
            String name = "replay-" + UUID.randomUUID().toString().substring(0, 8);
            LoadBalancer first = elb.createLoadBalancer(r -> r.name(name).scheme("internal")
                    .subnets(subnets).tags(t -> t.key("env").value("dev"))).loadBalancers().getFirst();
            try {
                LoadBalancer again = elb.createLoadBalancer(r -> r.name(name).scheme("internal")
                        .subnets(subnets.reversed()).tags(t -> t.key("env").value("dev")))
                        .loadBalancers().getFirst();
                assertEquals(first.loadBalancerArn(), again.loadBalancerArn());
                assertEquals(first.dnsName(), again.dnsName());
                assertEquals(1, elb.describeLoadBalancers(r -> r.names(name)).loadBalancers().size());

                ElasticLoadBalancingV2Exception changed = assertThrows(ElasticLoadBalancingV2Exception.class,
                        () -> elb.createLoadBalancer(r -> r.name(name).scheme("internet-facing")
                                .subnets(subnets).tags(t -> t.key("env").value("dev"))));
                assertEquals("DuplicateLoadBalancerName", changed.awsErrorDetails().errorCode());
                assertEquals("A load balancer with the same name '" + name + "' exists, but with different settings",
                        changed.awsErrorDetails().errorMessage());
                assertEquals(400, changed.statusCode());

                ElasticLoadBalancingV2Exception untagged = assertThrows(ElasticLoadBalancingV2Exception.class,
                        () -> elb.createLoadBalancer(r -> r.name(name).scheme("internal").subnets(subnets)));
                assertEquals("DuplicateLoadBalancerName", untagged.awsErrorDetails().errorCode());
            } finally {
                elb.deleteLoadBalancer(r -> r.loadBalancerArn(first.loadBalancerArn()));
            }
        }
    }

    private static List<String> twoDefaultSubnets(Ec2Client ec2) {
        List<Subnet> defaults = ec2.describeSubnets(r -> r.filters(f -> f.name("default-for-az").values("true")))
                .subnets();
        return defaults.stream()
                .collect(Collectors.toMap(Subnet::availabilityZone, Subnet::subnetId,
                        (a, b) -> a, LinkedHashMap::new))
                .values().stream().limit(2).toList();
    }
}
