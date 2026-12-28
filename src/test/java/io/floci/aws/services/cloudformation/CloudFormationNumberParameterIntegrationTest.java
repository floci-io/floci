package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.CapacityProviderStrategyItem;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Integer properties a template takes from a {@code Number} parameter, read back from the service that owns them. */
@QuarkusTest
class CloudFormationNumberParameterIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-number-param");

    @Test
    void lifecycleHookTakesItsHeartbeatTimeoutFromAParameter() {
        String template = """
                {
                  "Parameters": {"Heartbeat": {"Type": "Number", "Default": 120}},
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.81.0.0/16"}},
                    "Subnet": {
                      "Type": "AWS::EC2::Subnet",
                      "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.81.1.0/24"}
                    },
                    "Lc": {
                      "Type": "AWS::AutoScaling::LaunchConfiguration",
                      "Properties": {"ImageId": "ami-11111111", "InstanceType": "t3.micro"}
                    },
                    "Asg": {
                      "Type": "AWS::AutoScaling::AutoScalingGroup",
                      "Properties": {
                        "MinSize": "0", "MaxSize": "0", "DesiredCapacity": "0",
                        "LaunchConfigurationName": {"Ref": "Lc"},
                        "VPCZoneIdentifier": [{"Ref": "Subnet"}]
                      }
                    },
                    "Hook": {
                      "Type": "AWS::AutoScaling::LifecycleHook",
                      "Properties": {
                        "AutoScalingGroupName": {"Ref": "Asg"},
                        "LifecycleTransition": "autoscaling:EC2_INSTANCE_TERMINATING",
                        "HeartbeatTimeout": {"Ref": "Heartbeat"}
                      }
                    }
                  },
                  "Outputs": {"AsgName": {"Value": {"Ref": "Asg"}}}
                }
                """;

        String asgName = CfnStackWaits.output(stack.create(template), "AsgName");
        assertEquals(120, heartbeatTimeout(asgName));

        stack.update(template.replace("\"Default\": 120", "\"Default\": 300"), "UPDATE_COMPLETE");
        assertEquals(300, heartbeatTimeout(asgName));
    }

    @Test
    void flowLogTakesItsMaxAggregationIntervalFromAParameter() {
        Stack created = stack.create("""
                {
                  "Parameters": {"Interval": {"Type": "Number", "Default": 60}},
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.82.0.0/16"}},
                    "Bucket": {"Type": "AWS::S3::Bucket"},
                    "Flow": {
                      "Type": "AWS::EC2::FlowLog",
                      "Properties": {
                        "ResourceId": {"Ref": "Vpc"},
                        "ResourceType": "VPC",
                        "TrafficType": "ALL",
                        "LogDestinationType": "s3",
                        "LogDestination": {"Fn::GetAtt": ["Bucket", "Arn"]},
                        "MaxAggregationInterval": {"Ref": "Interval"}
                      }
                    }
                  },
                  "Outputs": {"FlowId": {"Value": {"Ref": "Flow"}}}
                }
                """);

        String flowId = CfnStackWaits.output(created, "FlowId");
        assertEquals(60, stack.client(Ec2Client.builder()).describeFlowLogs(request -> request.flowLogIds(flowId))
                .flowLogs().getFirst().maxAggregationInterval());
    }

    @Test
    void clusterDefaultStrategyTakesItsWeightAndBaseFromParameters() {
        String template = """
                {
                  "Parameters": {
                    "Weight": {"Type": "Number", "Default": 3},
                    "Base": {"Type": "Number", "Default": 2}
                  },
                  "Resources": {
                    "Cluster": {"Type": "AWS::ECS::Cluster"},
                    "Associations": {
                      "Type": "AWS::ECS::ClusterCapacityProviderAssociations",
                      "Properties": {
                        "Cluster": {"Ref": "Cluster"},
                        "CapacityProviders": ["FARGATE"],
                        "DefaultCapacityProviderStrategy": [
                          {"CapacityProvider": "FARGATE", "Weight": {"Ref": "Weight"}, "Base": {"Ref": "Base"}}
                        ]
                      }
                    }
                  },
                  "Outputs": {"ClusterName": {"Value": {"Ref": "Cluster"}}}
                }
                """;

        String cluster = CfnStackWaits.output(stack.create(template), "ClusterName");
        assertEquals(List.of(fargate(3, 2)), defaultStrategy(cluster));

        stack.update(template.replace("\"Default\": 3", "\"Default\": 5"), "UPDATE_COMPLETE");
        assertEquals(List.of(fargate(5, 2)), defaultStrategy(cluster));
    }

    @Test
    void apiDestinationTakesItsInvocationRateLimitFromAParameter() {
        Stack created = stack.create("""
                {
                  "Parameters": {"RateLimit": {"Type": "Number", "Default": 10}},
                  "Resources": {
                    "Connection": {
                      "Type": "AWS::Events::Connection",
                      "Properties": {
                        "AuthorizationType": "API_KEY",
                        "AuthParameters": {"ApiKeyAuthParameters": {"ApiKeyName": "x-api-key", "ApiKeyValue": "secret"}}
                      }
                    },
                    "Destination": {
                      "Type": "AWS::Events::ApiDestination",
                      "Properties": {
                        "ConnectionArn": {"Fn::GetAtt": ["Connection", "Arn"]},
                        "InvocationEndpoint": "https://api.example.com/orders",
                        "HttpMethod": "POST",
                        "InvocationRateLimitPerSecond": {"Ref": "RateLimit"}
                      }
                    }
                  },
                  "Outputs": {"DestinationName": {"Value": {"Ref": "Destination"}}}
                }
                """);

        String name = CfnStackWaits.output(created, "DestinationName");
        assertEquals(10, stack.client(EventBridgeClient.builder()).describeApiDestination(request -> request.name(name))
                .invocationRateLimitPerSecond());
    }

    @Test
    void securityGroupRulesTakeTheirPortsFromParameters() {
        String template = """
                {
                  "Parameters": {
                    "From": {"Type": "Number", "Default": 8000},
                    "To": {"Type": "Number", "Default": 8010}
                  },
                  "Resources": {
                    "Group": {
                      "Type": "AWS::EC2::SecurityGroup",
                      "Properties": {
                        "GroupDescription": "ports from parameters",
                        "SecurityGroupIngress": [{"IpProtocol": "tcp", "FromPort": {"Ref": "From"},
                                                  "ToPort": {"Ref": "To"}, "CidrIp": "10.1.0.0/16"}],
                        "SecurityGroupEgress": [{"IpProtocol": "tcp", "FromPort": {"Ref": "From"},
                                                 "ToPort": {"Ref": "To"}, "CidrIp": "10.3.0.0/16"}]
                      }
                    },
                    "Ingress": {
                      "Type": "AWS::EC2::SecurityGroupIngress",
                      "Properties": {"GroupId": {"Ref": "Group"}, "IpProtocol": "tcp", "FromPort": {"Ref": "From"},
                                     "ToPort": {"Ref": "To"}, "CidrIp": "10.2.0.0/16"}
                    },
                    "Egress": {
                      "Type": "AWS::EC2::SecurityGroupEgress",
                      "Properties": {"GroupId": {"Ref": "Group"}, "IpProtocol": "tcp", "FromPort": {"Ref": "From"},
                                     "ToPort": {"Ref": "To"}, "CidrIp": "10.4.0.0/16"}
                    }
                  },
                  "Outputs": {"GroupId": {"Value": {"Ref": "Group"}}}
                }
                """;

        String groupId = CfnStackWaits.output(stack.create(template), "GroupId");
        List<String> created = List.of("10.1.0.0/16 8000-8010", "10.2.0.0/16 8000-8010",
                "10.3.0.0/16 8000-8010", "10.4.0.0/16 8000-8010");
        assertEquals(created, tcpRules(groupId));
        assertEquals(created, tcpPermissions(groupId));

        stack.update(template.replace("8000", "9000").replace("8010", "9010"), "UPDATE_COMPLETE");
        List<String> updated = List.of("10.1.0.0/16 9000-9010", "10.2.0.0/16 9000-9010",
                "10.3.0.0/16 9000-9010", "10.4.0.0/16 9000-9010");
        assertEquals(updated, tcpRules(groupId));
        assertEquals(updated, tcpPermissions(groupId));
    }

    @Test
    void securityGroupRulesForOneCidrKeepTheirOwnParameterPorts() {
        Stack created = stack.create("""
                {
                  "Parameters": {
                    "Http": {"Type": "Number", "Default": 80},
                    "Https": {"Type": "Number", "Default": 443}
                  },
                  "Resources": {
                    "Group": {
                      "Type": "AWS::EC2::SecurityGroup",
                      "Properties": {
                        "GroupDescription": "two ports for one CIDR",
                        "SecurityGroupIngress": [
                          {"IpProtocol": "tcp", "FromPort": {"Ref": "Http"}, "ToPort": {"Ref": "Http"},
                           "CidrIp": "10.1.0.0/16"},
                          {"IpProtocol": "tcp", "FromPort": {"Ref": "Https"}, "ToPort": {"Ref": "Https"},
                           "CidrIp": "10.1.0.0/16"}
                        ]
                      }
                    },
                    "HttpRule": {
                      "Type": "AWS::EC2::SecurityGroupIngress",
                      "Properties": {"GroupId": {"Ref": "Group"}, "IpProtocol": "tcp", "FromPort": {"Ref": "Http"},
                                     "ToPort": {"Ref": "Http"}, "CidrIp": "10.2.0.0/16"}
                    },
                    "HttpsRule": {
                      "Type": "AWS::EC2::SecurityGroupIngress",
                      "Properties": {"GroupId": {"Ref": "Group"}, "IpProtocol": "tcp", "FromPort": {"Ref": "Https"},
                                     "ToPort": {"Ref": "Https"}, "CidrIp": "10.2.0.0/16"}
                    }
                  },
                  "Outputs": {"GroupId": {"Value": {"Ref": "Group"}}}
                }
                """);

        assertEquals(List.of("10.1.0.0/16 443-443", "10.1.0.0/16 80-80", "10.2.0.0/16 443-443", "10.2.0.0/16 80-80"),
                tcpRules(CfnStackWaits.output(created, "GroupId")));
    }

    @Test
    void securityGroupRuleTakesItsPortsFromAMappingAndAStringParameter() {
        Stack created = stack.create("""
                {
                  "Parameters": {"To": {"Type": "String", "Default": "8010"}},
                  "Mappings": {"Ports": {"App": {"From": 8000}}},
                  "Resources": {
                    "Group": {
                      "Type": "AWS::EC2::SecurityGroup",
                      "Properties": {
                        "GroupDescription": "ports from a mapping and a string",
                        "SecurityGroupIngress": [{"IpProtocol": "tcp", "CidrIp": "10.1.0.0/16",
                                                  "FromPort": {"Fn::FindInMap": ["Ports", "App", "From"]},
                                                  "ToPort": {"Ref": "To"}}]
                      }
                    }
                  },
                  "Outputs": {"GroupId": {"Value": {"Ref": "Group"}}}
                }
                """);

        assertEquals(List.of("10.1.0.0/16 8000-8010"), tcpRules(CfnStackWaits.output(created, "GroupId")));
    }

    @Test
    void aSecurityGroupWhosePortIsNoIntegerIsNotLeftBehind() {
        String groupName = stack.name() + "-group";
        stack.create("""
                {
                  "Parameters": {"Port": {"Type": "String", "Default": "https"}},
                  "Resources": {
                    "Group": {
                      "Type": "AWS::EC2::SecurityGroup",
                      "Properties": {
                        "GroupName": "%s",
                        "GroupDescription": "a port that is no integer",
                        "SecurityGroupIngress": [{"IpProtocol": "tcp", "CidrIp": "10.1.0.0/16",
                                                  "FromPort": {"Ref": "Port"}, "ToPort": {"Ref": "Port"}}]
                      }
                    }
                  }
                }
                """.formatted(groupName), "ROLLBACK_COMPLETE");

        assertEquals(List.of(), stack.client(Ec2Client.builder()).describeSecurityGroups(request -> request.filters(
                filter -> filter.name("group-name").values(groupName))).securityGroups());
    }

    /** The group's TCP rules as sorted "cidr from-to", which leaves out the all-traffic egress EC2 adds. */
    private List<String> tcpRules(String groupId) {
        return stack.client(Ec2Client.builder())
                .describeSecurityGroupRules(request -> request.filters(
                        filter -> filter.name("group-id").values(groupId)))
                .securityGroupRules().stream()
                .filter(rule -> "tcp".equals(rule.ipProtocol()))
                .map(rule -> rule.cidrIpv4() + " " + rule.fromPort() + "-" + rule.toPort())
                .sorted()
                .toList();
    }

    /** The same rules as {@link #tcpRules}, read from the group's own permissions. */
    private List<String> tcpPermissions(String groupId) {
        SecurityGroup group = stack.client(Ec2Client.builder())
                .describeSecurityGroups(request -> request.groupIds(groupId)).securityGroups().getFirst();
        return Stream.concat(group.ipPermissions().stream(), group.ipPermissionsEgress().stream())
                .filter(permission -> "tcp".equals(permission.ipProtocol()))
                .flatMap(permission -> permission.ipRanges().stream()
                        .map(range -> range.cidrIp() + " " + permission.fromPort() + "-" + permission.toPort()))
                .sorted()
                .toList();
    }

    private int heartbeatTimeout(String asgName) {
        return stack.client(AutoScalingClient.builder())
                .describeLifecycleHooks(request -> request.autoScalingGroupName(asgName))
                .lifecycleHooks().getFirst().heartbeatTimeout();
    }

    private List<CapacityProviderStrategyItem> defaultStrategy(String cluster) {
        return stack.client(EcsClient.builder()).describeClusters(request -> request.clusters(cluster))
                .clusters().getFirst().defaultCapacityProviderStrategy();
    }

    private static CapacityProviderStrategyItem fargate(int weight, int base) {
        return CapacityProviderStrategyItem.builder().capacityProvider("FARGATE").weight(weight).base(base).build();
    }
}
