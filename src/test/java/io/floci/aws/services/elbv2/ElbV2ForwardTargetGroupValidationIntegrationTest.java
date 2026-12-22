package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A forward action has to name a target group that exists: every operation that takes one refuses it otherwise, and
 * keeps nothing of the request.
 */
@QuarkusTest
class ElbV2ForwardTargetGroupValidationIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Test
    void aForwardToNoTargetGroupIsRefused() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String lb = null;
        String group = null;
        String listener = null;
        try {
            lb = AlbFixtures.createLoadBalancer(ACCOUNT, "forward-" + suffix);
            group = AlbFixtures.createTargetGroup(ACCOUNT, "forward-" + suffix, "ip", 80);
            listener = AlbFixtures.createListener(ACCOUNT, lb, group, FreePorts.anyInterfacePort());
            String unknown = group.substring(0, group.lastIndexOf('/') + 1) + "0123456789abcdef";

            assertRefused(createRule(listener, "Actions.member.1.TargetGroupArn", ""), "ValidationError");
            assertRefused(createRule(listener, "Actions.member.1.TargetGroupArn", "not-an-arn"), "ValidationError");
            assertRefused(createRule(listener, "Actions.member.1.TargetGroupArn",
                    group.substring(0, group.indexOf("targetgroup/")) + "targetgroup/"), "ValidationError");
            assertRefused(createRule(listener, "Actions.member.1.TargetGroupArn", unknown), "TargetGroupNotFound");
            assertRefused(createRule(listener, "Actions.member.1.ForwardConfig.TargetGroups.member.1.TargetGroupArn",
                    unknown), "TargetGroupNotFound");
            assertRefused(createRule(listener, "Actions.member.1.Order", "1"), "ValidationError");
            assertRefused(send("ModifyListener", "ListenerArn", listener, "DefaultActions.member.1.Type", "forward",
                    "DefaultActions.member.1.TargetGroupArn", unknown), "TargetGroupNotFound");
            assertRefused(send("CreateListener", "LoadBalancerArn", lb, "Protocol", "HTTP",
                    "Port", String.valueOf(FreePorts.anyInterfacePort()), "DefaultActions.member.1.Type", "forward",
                    "DefaultActions.member.1.TargetGroupArn", unknown), "TargetGroupNotFound");

            send("DescribeRules", "ListenerArn", listener).then().statusCode(200)
                    .body("DescribeRulesResponse.DescribeRulesResult.Rules.member.size()", equalTo(1));

            String rule = createRule(listener, "Actions.member.1.TargetGroupArn", group).then().statusCode(200)
                    .extract().path("CreateRuleResponse.CreateRuleResult.Rules.member.RuleArn");
            XmlParser.XmlElement rulesBefore = described("DescribeRules", "ListenerArn", listener);
            XmlParser.XmlElement listenersBefore = described("DescribeListeners", "LoadBalancerArn", lb);
            for (String name : List.of("TargetGroupArn", "ForwardConfig.TargetGroups.member.1.TargetGroupArn")) {
                assertRefused(send("ModifyRule", "RuleArn", rule, "Conditions.member.1.Field", "path-pattern",
                        "Conditions.member.1.Values.member.1", "/other/*", "Actions.member.1.Type", "forward",
                        "Actions.member.1." + name, unknown), "TargetGroupNotFound");
                assertRefused(send("ModifyListener", "ListenerArn", listener,
                        "Port", String.valueOf(FreePorts.anyInterfacePort()), "DefaultActions.member.1.Type", "forward",
                        "DefaultActions.member.1." + name, unknown), "TargetGroupNotFound");
            }
            assertEquals(rulesBefore, described("DescribeRules", "ListenerArn", listener));
            assertEquals(listenersBefore, described("DescribeListeners", "LoadBalancerArn", lb));

            send("DescribeListeners", "LoadBalancerArn", lb).then().statusCode(200)
                    .body("DescribeListenersResponse.DescribeListenersResult.Listeners.member.size()", equalTo(1));
        } finally {
            AlbFixtures.deleteListener(ACCOUNT, listener);
            AlbFixtures.deleteLoadBalancer(ACCOUNT, lb);
            AlbFixtures.deleteTargetGroup(ACCOUNT, group);
        }
    }

    /** What the action reports of its resources, without the ID of the request. */
    private static XmlParser.XmlElement described(String action, String name, String value) {
        String body = send(action, name, value).then().statusCode(200).extract().asString();
        XmlParser.XmlElement result = XmlParser.extractElementTree(body, action + "Result");
        assertNotNull(result, body);
        return result;
    }

    private static Response createRule(String listener, String name, String value) {
        return send("CreateRule", "ListenerArn", listener, "Priority", "10",
                "Conditions.member.1.Field", "path-pattern", "Conditions.member.1.Values.member.1", "/app/*",
                "Actions.member.1.Type", "forward", name, value);
    }

    private static void assertRefused(Response response, String code) {
        response.then().statusCode(400).body("ErrorResponse.Error.Code", equalTo(code));
    }

    private static Response send(String action, String... params) {
        return QueryRequests.request(ACCOUNT, REGION, "elasticloadbalancing", action, params).when().post("/");
    }
}
