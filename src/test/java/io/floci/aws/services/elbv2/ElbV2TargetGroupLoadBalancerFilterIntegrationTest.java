package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class ElbV2TargetGroupLoadBalancerFilterIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private ElasticLoadBalancingV2Client elb;
    private String loadBalancerArn;
    private String attachedGroupArn;
    private String unattachedGroupArn;
    private String listenerArn;

    @BeforeEach
    void createResources() throws IOException {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        loadBalancerArn = AlbFixtures.createLoadBalancer(ACCOUNT, "tg-scope-" + suffix);
        attachedGroupArn = AlbFixtures.createTargetGroup(ACCOUNT, "tg-scope-" + suffix, "ip", 80);
        unattachedGroupArn = AlbFixtures.createTargetGroup(ACCOUNT, "tg-other-" + suffix, "ip", 80);
        listenerArn = AlbFixtures.createListener(loadBalancerArn, attachedGroupArn, FreePorts.anyInterfacePort());
    }

    @AfterEach
    void removeResources() {
        if (elb == null) {
            return;
        }
        try {
            AlbFixtures.deleteListener(listenerArn);
        } finally {
            try {
                AlbFixtures.deleteTargetGroup(attachedGroupArn);
            } finally {
                try {
                    AlbFixtures.deleteTargetGroup(unattachedGroupArn);
                } finally {
                    try {
                        AlbFixtures.deleteLoadBalancer(loadBalancerArn);
                    } finally {
                        elb.close();
                    }
                }
            }
        }
    }

    @Test
    void describeTargetGroupsRejectsUnknownLoadBalancer() {
        LoadBalancerNotFoundException rejected = assertThrows(LoadBalancerNotFoundException.class,
                () -> elb.describeTargetGroups(r -> r.loadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:"
                        + ACCOUNT + ":loadbalancer/app/tg-absent/0123456789abcdef")));
        assertEquals("LoadBalancerNotFound", rejected.awsErrorDetails().errorCode());
    }

    @Test
    void describeTargetGroupsListsOnlyGroupsAttachedToTheLoadBalancer() {
        List<String> arns = elb.describeTargetGroups(r -> r.loadBalancerArn(loadBalancerArn)).targetGroups().stream()
                .map(TargetGroup::targetGroupArn)
                .toList();
        assertEquals(List.of(attachedGroupArn), arns);
    }
}
