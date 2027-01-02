package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
class ElbV2GrpcMatcherIntegrationTest {

    @Test
    void grpcMatcherRoundTripsThroughCreateDescribeAndModify() {
        try (ElasticLoadBalancingV2Client elb = client()) {
            TargetGroup created = elb.createTargetGroup(request -> request.name(name()).protocol("HTTP")
                    .protocolVersion("GRPC").port(50051).targetType("ip").vpcId("vpc-local")
                    .healthCheckPath("/grpc.health.v1.Health/Check")
                    .matcher(matcher -> matcher.grpcCode("0"))).targetGroups().getFirst();
            String arn = created.targetGroupArn();
            try {
                assertGrpcMatcher("0", created);
                assertGrpcMatcher("0", describe(elb, arn));
                TargetGroup updated = elb.modifyTargetGroup(request -> request.targetGroupArn(arn)
                        .matcher(matcher -> matcher.grpcCode("0-5"))).targetGroups().getFirst();
                assertGrpcMatcher("0-5", updated);
                assertGrpcMatcher("0-5", describe(elb, arn));
                TargetGroup unrelated = elb.modifyTargetGroup(request -> request.targetGroupArn(arn)
                        .healthCheckIntervalSeconds(20)).targetGroups().getFirst();
                assertGrpcMatcher("0-5", unrelated);
                assertEquals("/grpc.health.v1.Health/Check", unrelated.healthCheckPath());
            } finally {
                elb.deleteTargetGroup(request -> request.targetGroupArn(arn));
            }
        }
    }

    @Test
    void defaultsToGrpcCode12AndLeavesHttp2MatchersAsHttpCodes() {
        try (ElasticLoadBalancingV2Client elb = client()) {
            TargetGroup grpc = elb.createTargetGroup(request -> request.name(name()).protocol("HTTPS")
                    .protocolVersion("GRPC").port(50051).targetType("ip").vpcId("vpc-local")).targetGroups().getFirst();
            try {
                assertGrpcMatcher("12", grpc);
                assertEquals("/AWS.ALB/healthcheck", grpc.healthCheckPath());
                TargetGroup http = elb.createTargetGroup(request -> request.name(name()).protocol("HTTPS")
                        .protocolVersion("HTTP2").port(443).targetType("ip").vpcId("vpc-local")
                        .matcher(matcher -> matcher.httpCode("200-204"))).targetGroups().getFirst();
                try {
                    assertEquals("200-204", http.matcher().httpCode());
                    assertNull(http.matcher().grpcCode());
                } finally {
                    elb.deleteTargetGroup(request -> request.targetGroupArn(http.targetGroupArn()));
                }
            } finally {
                elb.deleteTargetGroup(request -> request.targetGroupArn(grpc.targetGroupArn()));
            }
        }
    }

    private static ElasticLoadBalancingV2Client client() {
        return AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "000000000000", Region.US_EAST_1);
    }

    private static TargetGroup describe(ElasticLoadBalancingV2Client elb, String arn) {
        return elb.describeTargetGroups(request -> request.targetGroupArns(arn)).targetGroups().getFirst();
    }

    private static void assertGrpcMatcher(String expected, TargetGroup group) {
        assertEquals("GRPC", group.protocolVersion());
        assertEquals(expected, group.matcher().grpcCode());
        assertNull(group.matcher().httpCode());
    }

    private static String name() {
        return "grpc-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
