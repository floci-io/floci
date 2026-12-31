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
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeListenersResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeRulesResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTargetGroupsResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Listener;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Rule;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class ElbV2DescribePagingIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private ElasticLoadBalancingV2Client elb;
    private final List<String> loadBalancerArns = new ArrayList<>();
    private final List<String> loadBalancerNames = new ArrayList<>();
    private final List<String> targetGroupArns = new ArrayList<>();
    private final List<String> listenerArns = new ArrayList<>();

    @BeforeEach
    void createResources() throws IOException {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i < 3; i++) {
            String name = "page-lb-" + i + "-" + suffix;
            loadBalancerNames.add(name);
            loadBalancerArns.add(AlbFixtures.createLoadBalancer(ACCOUNT, name));
            targetGroupArns.add(AlbFixtures.createTargetGroup(ACCOUNT, "page-tg-" + i + "-" + suffix, "ip", 80));
        }
        // The three listeners are on one load balancer, so their ports are chosen together: three separate choices
        // may return the same port, which the load balancer refuses as a duplicate listener.
        int[] ports = FreePorts.anyInterfacePorts(3);
        for (int i = 0; i < 3; i++) {
            listenerArns.add(AlbFixtures.createListener(loadBalancerArns.get(0), targetGroupArns.get(0), ports[i]));
        }
        elb.createRule(r -> r.listenerArn(listenerArns.get(0)).priority(1)
                .conditions(c -> c.field("path-pattern").values("/paged"))
                .actions(Action.builder().type("forward").targetGroupArn(targetGroupArns.get(0)).build()));
    }

    @AfterEach
    void removeResources() {
        if (elb == null) {
            return;
        }
        try {
            listenerArns.forEach(AlbFixtures::deleteListener);
            targetGroupArns.forEach(AlbFixtures::deleteTargetGroup);
            loadBalancerArns.forEach(AlbFixtures::deleteLoadBalancer);
        } finally {
            elb.close();
        }
    }

    @Test
    void describeLoadBalancersPagesByPageSizeAndMarker() {
        DescribeLoadBalancersResponse first = elb.describeLoadBalancers(r -> r.names(loadBalancerNames).pageSize(2));
        assertEquals(2, first.loadBalancers().size());
        assertNotNull(first.nextMarker());
        DescribeLoadBalancersResponse second = elb.describeLoadBalancers(
                r -> r.names(loadBalancerNames).pageSize(2).marker(first.nextMarker()));
        assertEquals(1, second.loadBalancers().size());
        assertNull(second.nextMarker());
        List<String> paged = new ArrayList<>(first.loadBalancers().stream().map(LoadBalancer::loadBalancerArn).toList());
        paged.add(second.loadBalancers().get(0).loadBalancerArn());
        assertEquals(loadBalancerArns.stream().sorted().toList(), paged.stream().sorted().toList());
    }

    @Test
    void describeTargetGroupsPagesByPageSizeAndMarker() {
        DescribeTargetGroupsResponse first = elb.describeTargetGroups(r -> r.targetGroupArns(targetGroupArns).pageSize(2));
        assertEquals(2, first.targetGroups().size());
        assertNotNull(first.nextMarker());
        DescribeTargetGroupsResponse second = elb.describeTargetGroups(
                r -> r.targetGroupArns(targetGroupArns).pageSize(2).marker(first.nextMarker()));
        assertEquals(1, second.targetGroups().size());
        assertNull(second.nextMarker());
        List<String> paged = new ArrayList<>(first.targetGroups().stream().map(TargetGroup::targetGroupArn).toList());
        paged.add(second.targetGroups().get(0).targetGroupArn());
        assertEquals(targetGroupArns.stream().sorted().toList(), paged.stream().sorted().toList());
    }

    @Test
    void describeListenersPagesByPageSizeAndMarker() {
        DescribeListenersResponse first = elb.describeListeners(
                r -> r.loadBalancerArn(loadBalancerArns.get(0)).pageSize(2));
        assertEquals(2, first.listeners().size());
        assertNotNull(first.nextMarker());
        DescribeListenersResponse second = elb.describeListeners(
                r -> r.loadBalancerArn(loadBalancerArns.get(0)).pageSize(2).marker(first.nextMarker()));
        assertEquals(1, second.listeners().size());
        assertNull(second.nextMarker());
        List<String> paged = new ArrayList<>(first.listeners().stream().map(Listener::listenerArn).toList());
        paged.add(second.listeners().get(0).listenerArn());
        assertEquals(listenerArns.stream().sorted().toList(), paged.stream().sorted().toList());
    }

    @Test
    void describeRulesPagesInPriorityOrder() {
        List<String> all = elb.describeRules(r -> r.listenerArn(listenerArns.get(0))).rules().stream()
                .map(Rule::ruleArn).toList();
        assertEquals(2, all.size());
        DescribeRulesResponse first = elb.describeRules(r -> r.listenerArn(listenerArns.get(0)).pageSize(1));
        assertEquals(all.subList(0, 1), first.rules().stream().map(Rule::ruleArn).toList());
        assertNotNull(first.nextMarker());
        DescribeRulesResponse second = elb.describeRules(
                r -> r.listenerArn(listenerArns.get(0)).pageSize(1).marker(first.nextMarker()));
        assertEquals(all.subList(1, 2), second.rules().stream().map(Rule::ruleArn).toList());
        assertNull(second.nextMarker());
    }

    @Test
    void pageSizeOutsideOneToFourHundredIsRejected() {
        for (int pageSize : new int[] {0, 401}) {
            ElasticLoadBalancingV2Exception rejected = assertThrows(ElasticLoadBalancingV2Exception.class,
                    () -> elb.describeLoadBalancers(r -> r.pageSize(pageSize)));
            assertEquals("ValidationError", rejected.awsErrorDetails().errorCode());
        }
    }

    @Test
    void blankPageSizeIsRejected() {
        ElasticLoadBalancingV2Exception rejected = assertThrows(ElasticLoadBalancingV2Exception.class,
                () -> elb.describeListeners(r -> r.loadBalancerArn(loadBalancerArns.get(0))
                        .overrideConfiguration(c -> c.putRawQueryParameter("PageSize", ""))));
        assertEquals("ValidationError", rejected.awsErrorDetails().errorCode());
    }

    @Test
    void pageResumesAfterTheLastReturnedTargetGroupWasDeleted() {
        DescribeTargetGroupsResponse first = elb.describeTargetGroups(r -> r.targetGroupArns(targetGroupArns).pageSize(2));
        String lastReturned = first.targetGroups().get(1).targetGroupArn();
        AlbFixtures.deleteTargetGroup(lastReturned);
        DescribeTargetGroupsResponse second = elb.describeTargetGroups(
                r -> r.pageSize(400).marker(first.nextMarker()));
        assertEquals(false, second.targetGroups().stream().anyMatch(g -> g.targetGroupArn().equals(lastReturned)));
        assertEquals(true, second.targetGroups().stream()
                .anyMatch(g -> targetGroupArns.contains(g.targetGroupArn())));
    }

    @Test
    void unknownMarkerIsRejected() {
        ElasticLoadBalancingV2Exception rejected = assertThrows(ElasticLoadBalancingV2Exception.class,
                () -> elb.describeTargetGroups(r -> r.marker("not a marker!")));
        assertEquals("ValidationError", rejected.awsErrorDetails().errorCode());
    }
}
