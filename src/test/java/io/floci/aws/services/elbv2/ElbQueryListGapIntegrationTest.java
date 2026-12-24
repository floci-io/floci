package io.floci.aws.services.elbv2;

import io.floci.aws.services.ec2.Ec2Service;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * Both Elastic Load Balancing APIs apply every member a Query list numbers, past a gap and in the bare
 * {@code List.N} spelling, which are the members IAM checks the request on.
 */
@QuarkusTest
class ElbQueryListGapIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20260427/us-east-1/elasticloadbalancing/aws4_request";
    private static final String V1 = "2012-06-01";
    private static final String V2 = "2015-12-01";

    @Test
    void theClassicApiAppliesEveryMemberPastAGap() {
        String name = "gap-" + suffix();
        query(V1, "Action", "CreateLoadBalancer", "LoadBalancerName", name,
                "Listeners.member.1.Protocol", "HTTP", "Listeners.member.1.LoadBalancerPort", "80",
                "Listeners.member.1.InstancePort", "8080",
                "Listeners.member.3.Protocol", "TCP", "Listeners.member.3.LoadBalancerPort", "81",
                "Listeners.member.3.InstancePort", "8081",
                "AvailabilityZones.member.2", "us-east-1a", "AvailabilityZones.4", "us-east-1b",
                "Tags.member.1.Key", "team", "Tags.member.1.Value", "blue", "Tags.member.3.Key", "owner",
                "Tags.member.5.Key", "env").statusCode(200);
        try {
            String description = "DescribeLoadBalancersResponse.DescribeLoadBalancersResult"
                    + ".LoadBalancerDescriptions.member.";
            query(V1, "Action", "DescribeLoadBalancers", "LoadBalancerNames.member.2", name).statusCode(200)
                    .body(description + "ListenerDescriptions.member.Listener.LoadBalancerPort",
                            containsInAnyOrder("80", "81"))
                    .body(description + "AvailabilityZones.member", containsInAnyOrder("us-east-1a", "us-east-1b"));

            query(V1, "Action", "RemoveTags", "LoadBalancerNames.member.2", name, "Tags.member.1.Key", "team",
                    "Tags.member.3.Key", "owner").statusCode(200);
            // Without a Version, a Classic list of names tells the API, whichever number it starts at.
            query(null, "Action", "DescribeTags", "LoadBalancerNames.member.2", name).statusCode(200)
                    .body("DescribeTagsResponse.DescribeTagsResult.TagDescriptions.member.Tags.member.Key",
                            equalTo("env"));
        } finally {
            query(V1, "Action", "DeleteLoadBalancer", "LoadBalancerName", name).statusCode(200);
        }
    }

    @Test
    void theV2ApiAppliesEveryMemberPastAGap() {
        String created = "CreateLoadBalancerResponse.CreateLoadBalancerResult.LoadBalancers.member.";
        String subnetA = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String subnetB = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String balancer = query(V2, "Action", "CreateLoadBalancer", "Name", "gap-" + suffix(),
                "SubnetMappings.member.1.SubnetId", subnetA, "SubnetMappings.member.3.SubnetId", subnetB,
                "Tags.member.1.Key", "team", "Tags.member.3.Key", "owner").statusCode(200)
                .body(created + "AvailabilityZones.member.SubnetId", containsInAnyOrder(subnetA, subnetB))
                .extract().path(created + "LoadBalancerArn");
        try {
            query(V2, "Action", "RemoveTags", "ResourceArns.member.2", balancer, "TagKeys.member.4", "team")
                    .statusCode(200);
            query(V2, "Action", "DescribeTags", "ResourceArns.2", balancer).statusCode(200)
                    .body("DescribeTagsResponse.DescribeTagsResult.TagDescriptions.member.Tags.member.Key",
                            equalTo("owner"));

            String listener = query(V2, "Action", "CreateListener", "LoadBalancerArn", balancer, "Protocol", "HTTP",
                    "Port", "18473", "DefaultActions.member.2.Type", "fixed-response",
                    "DefaultActions.member.2.FixedResponseConfig.StatusCode", "200").statusCode(200)
                    .extract().path("CreateListenerResponse.CreateListenerResult.Listeners.member.ListenerArn");
            String rule = "CreateRuleResponse.CreateRuleResult.Rules.member.Conditions.member.";
            query(V2, "Action", "CreateRule", "ListenerArn", listener, "Priority", "5",
                    "Conditions.member.1.Field", "path-pattern",
                    "Conditions.member.1.PathPatternConfig.Values.member.1", "/a",
                    "Conditions.member.1.PathPatternConfig.Values.member.3", "/b",
                    "Conditions.member.3.Field", "http-request-method",
                    "Conditions.member.3.HttpRequestMethodConfig.Values.member.2", "GET",
                    "Actions.member.3.Type", "fixed-response",
                    "Actions.member.3.FixedResponseConfig.StatusCode", "404").statusCode(200)
                    .body(rule + "Field", contains("path-pattern", "http-request-method"))
                    .body(rule + "find { it.Field == 'path-pattern' }.PathPatternConfig.Values.member",
                            contains("/a", "/b"));
        } finally {
            query(V2, "Action", "DeleteLoadBalancer", "LoadBalancerArn", balancer).statusCode(200);
        }
    }

    @Test
    void aMemberWithoutAFieldTheApiRequiresOrNumberedZeroIsRefused() {
        String group = "CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn";
        String arn = query(V2, "Action", "CreateTargetGroup", "Name", "gap-" + suffix(), "Protocol", "HTTP",
                "Port", "80", "VpcId", Ec2Service.defaultVpcId("us-east-1", ACCOUNT)).statusCode(200)
                .extract().path(group);
        try {
            query(V2, "Action", "RegisterTargets", "TargetGroupArn", arn, "Targets.member.1.Id", "10.0.0.10",
                    "Targets.member.2.Port", "80").statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                    .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value null at "
                            + "'targets.2.member.id' failed to satisfy constraint: Member must not be null"));
            query(V2, "Action", "AddTags", "ResourceArns.member.0", arn, "Tags.member.1.Key", "team")
                    .statusCode(400).body("ErrorResponse.Error.Code", equalTo("MalformedInput"));
            query(V2, "Action", "DescribeTargetHealth", "TargetGroupArn", arn).statusCode(200)
                    .body(not(containsString("10.0.0.10")));
            query(V2, "Action", "DescribeTags", "ResourceArns.member.1", arn).statusCode(200)
                    .body(not(containsString("team")));
        } finally {
            query(V2, "Action", "DeleteTargetGroup", "TargetGroupArn", arn).statusCode(200);
        }
        query(V1, "Action", "AddTags", "LoadBalancerNames.member.1", "missing-" + suffix(),
                "Tags.member.1.Value", "blue").statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
    }

    /** A Query POST of the parameters given as name, value, name, value, declaring {@code version} unless null. */
    private static ValidatableResponse query(String version, String... parameters) {
        Map<String, String> form = new LinkedHashMap<>();
        for (int i = 0; i < parameters.length; i += 2) {
            form.put(parameters[i], parameters[i + 1]);
        }
        if (version != null) {
            form.put("Version", version);
        }
        return given().header("Authorization", AUTH).contentType("application/x-www-form-urlencoded")
                .formParams(form).post("/").then();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
