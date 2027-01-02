package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Tag;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code Tags} of a load balancer, a target group, a listener and a rule, followed through stack updates. */
@QuarkusTest
class CloudFormationElbV2TagsIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-elbv2-tags");

    @Test
    void anUpdateChangesTheTagsTheStackDeclares() {
        List<String> arns = arns(stack.create(template(Map.of("team", "a", "stage", "dev"), "")));
        elb().addTags(r -> r.resourceArns(arns).tags(Tag.builder().key("outside").value("1").build()));

        stack.update(template(Map.of("team", "b", "cost", "42"), ""), "UPDATE_COMPLETE");

        for (String arn : arns) {
            assertEquals(Map.of("team", "b", "cost", "42", "outside", "1"), tags(arn));
        }

        stack.update(template(Map.of(), ""), "UPDATE_COMPLETE");

        for (String arn : arns) {
            assertEquals(Map.of("outside", "1"), tags(arn));
        }
    }

    @Test
    void aFailedUpdatePutsTheTagsBack() {
        List<String> arns = arns(stack.create(template(Map.of("team", "a", "stage", "dev"), "")));

        stack.update(template(Map.of("team", "b", "cost", "42"), CfnStackWaits.failingResourceAfter("Rule")),
                "UPDATE_ROLLBACK_COMPLETE");

        for (String arn : arns) {
            assertEquals(Map.of("team", "a", "stage", "dev"), tags(arn));
        }

        stack.update(template(Map.of("team", "a"), ""), "UPDATE_COMPLETE");

        for (String arn : arns) {
            assertEquals(Map.of("team", "a"), tags(arn));
        }
    }

    @Test
    void anUpdateLeavesTheTagsOfAnEntityTheStackDidNotCreate() {
        List<String> subnets = stack.client(Ec2Client.builder())
                .describeSubnets(r -> r.filters(f -> f.name("default-for-az").values("true"))).subnets().stream()
                .map(Subnet::subnetId).limit(2).toList();
        Tag owner = Tag.builder().key("team").value("owner").build();
        String balancer = elb().createLoadBalancer(r -> r.name("cfn-tags-found").subnets(subnets).tags(owner))
                .loadBalancers().getFirst().loadBalancerArn();
        String group = elb().createTargetGroup(r -> r.name("cfn-tags-found").targetType(TargetTypeEnum.LAMBDA)
                .tags(owner)).targetGroups().getFirst().targetGroupArn();
        try {
            assertEquals(Set.of(balancer, group), Set.copyOf(arns(stack.create(foundTemplate(subnets, "a")))));

            stack.update(foundTemplate(subnets, "b"), "UPDATE_COMPLETE");

            assertEquals(Map.of("team", "owner"), tags(balancer));
            assertEquals(Map.of("team", "owner"), tags(group));
        } finally {
            elb().deleteLoadBalancer(r -> r.loadBalancerArn(balancer));
            elb().deleteTargetGroup(r -> r.targetGroupArn(group));
        }
    }

    private static String foundTemplate(List<String> subnets, String team) {
        return """
                {"Resources": {
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                    "Name": "cfn-tags-found", "Subnets": ["%1$s", "%2$s"], "Tags": [{"Key": "team", "Value": "%3$s"}]}},
                  "Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "Properties": {
                    "Name": "cfn-tags-found", "TargetType": "lambda", "Tags": [{"Key": "team", "Value": "%3$s"}]}}
                }, "Outputs": {"LbArn": {"Value": {"Ref": "Lb"}}, "TgArn": {"Value": {"Ref": "Tg"}}}}
                """.formatted(subnets.get(0), subnets.get(1), team);
    }

    private static List<String> arns(Stack created) {
        return created.outputs().stream().map(Output::outputValue).toList();
    }

    private Map<String, String> tags(String arn) {
        return elb().describeTags(r -> r.resourceArns(arn)).tagDescriptions().getFirst().tags().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private static String template(Map<String, String> tags, String laterResource) {
        String declared = tags.isEmpty() ? "" : tags.entrySet().stream()
                .map(tag -> "{\"Key\": \"%s\", \"Value\": \"%s\"}".formatted(tag.getKey(), tag.getValue()))
                .collect(Collectors.joining(", ", ", \"Tags\": [", "]"));
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.93.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.93.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.93.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                    "Properties": {"Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]%1$s}},
                  "Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "DependsOn": "Lb",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "Protocol": "HTTP", "Port": 80%1$s}},
                  "Listener": {"Type": "AWS::ElasticLoadBalancingV2::Listener", "DependsOn": "Tg",
                    "Properties": {"LoadBalancerArn": {"Ref": "Lb"}, "Protocol": "HTTP", "Port": 80,
                      "DefaultActions": [{"Type": "fixed-response", "FixedResponseConfig": {"StatusCode": "404"}}]%1$s}},
                  "Rule": {"Type": "AWS::ElasticLoadBalancingV2::ListenerRule",
                    "Properties": {"ListenerArn": {"Ref": "Listener"}, "Priority": 1,
                      "Conditions": [{"Field": "path-pattern", "Values": ["/a"]}],
                      "Actions": [{"Type": "fixed-response", "FixedResponseConfig": {"StatusCode": "200"}}]%1$s}}%2$s
                }, "Outputs": {"LbArn": {"Value": {"Ref": "Lb"}}, "TgArn": {"Value": {"Ref": "Tg"}},
                  "ListenerArn": {"Value": {"Ref": "Listener"}}, "RuleArn": {"Value": {"Ref": "Rule"}}}}
                """.formatted(declared, laterResource);
    }
}
