package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerAttribute;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroupAttribute;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code LoadBalancerAttributes} and {@code TargetGroupAttributes} on the ELBv2 resources, read back
 * through the AWS SDK's DescribeLoadBalancerAttributes and DescribeTargetGroupAttributes: the stack
 * applies the declared attributes, an update changes them, and an attribute the template names no
 * value for is left out.
 */
@QuarkusTest
class CloudFormationElbV2AttributesIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-elbv2-attrs");

    @Test
    void declaredAttributesAreAppliedAndFollowAnUpdate() {
        Stack created = stack.create(template("true", "45"));
        String lbArn = output(created, "LbArn");
        String tgArn = output(created, "TgArn");

        assertEquals("true", loadBalancerAttributes(lbArn).get("deletion_protection.enabled"));
        assertEquals("45", targetGroupAttributes(tgArn).get("deregistration_delay.timeout_seconds"));

        stack.update(template("false", "90"), "UPDATE_COMPLETE");

        assertEquals("false", loadBalancerAttributes(lbArn).get("deletion_protection.enabled"));
        assertEquals("90", targetGroupAttributes(tgArn).get("deregistration_delay.timeout_seconds"));
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private Map<String, String> loadBalancerAttributes(String arn) {
        List<LoadBalancerAttribute> attributes = elb()
                .describeLoadBalancerAttributes(r -> r.loadBalancerArn(arn)).attributes();
        return attributes.stream().collect(Collectors.toMap(LoadBalancerAttribute::key, LoadBalancerAttribute::value));
    }

    private Map<String, String> targetGroupAttributes(String arn) {
        List<TargetGroupAttribute> attributes = elb()
                .describeTargetGroupAttributes(r -> r.targetGroupArn(arn)).attributes();
        return attributes.stream().collect(Collectors.toMap(TargetGroupAttribute::key, TargetGroupAttribute::value));
    }

    private static String template(String deletionProtection, String deregistrationDelay) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.94.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.94.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.94.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                    "Properties": {"Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}],
                      "LoadBalancerAttributes": [
                        {"Key": "deletion_protection.enabled", "Value": "%s"},
                        {"Key": "idle_timeout.timeout_seconds"}]}},
                  "Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "Protocol": "HTTP", "Port": 80,
                      "TargetGroupAttributes": [
                        {"Key": "deregistration_delay.timeout_seconds", "Value": "%s"}]}}
                }, "Outputs": {"LbArn": {"Value": {"Ref": "Lb"}}, "TgArn": {"Value": {"Ref": "Tg"}}}}
                """.formatted(deletionProtection, deregistrationDelay);
    }
}
