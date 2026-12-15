package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.FlowLog;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationFlowLogGroupIntegrationTest {

    @ParameterizedTest
    @CsvSource({"eu-west-1,true", "eu-west-1,false", "us-gov-west-1,true", "us-gov-west-1,false"})
    void logGroupSurvivesTagUpdateAndFlowLogIsDeletedWithItsStack(String region, boolean useGroupName) {
        String stackName = "flow-group-" + UUID.randomUUID();
        String template = template(useGroupName);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(region));
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(region))) {
            cfn.createStack(request -> request.stackName(stackName).templateBody(template)
                    .capabilitiesWithStrings("CAPABILITY_IAM"));
            String flowId;
            try {
                Stack created = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
                flowId = CfnStackWaits.output(created, "FlowId");
                assertFlow(ec2, flowId, created, "initial");

                cfn.updateStack(request -> request.stackName(stackName).templateBody(template)
                        .capabilitiesWithStrings("CAPABILITY_IAM")
                        .parameters(parameter -> parameter.parameterKey("Marker").parameterValue("updated")));
                Stack updated = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
                assertEquals(flowId, CfnStackWaits.output(updated, "FlowId"));
                assertFlow(ec2, flowId, created, "updated");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
            assertTrue(ec2.describeFlowLogs(request -> request.flowLogIds(flowId)).flowLogs().isEmpty());
        }
    }

    private static void assertFlow(Ec2Client ec2, String flowId, Stack stack, String marker) {
        FlowLog flow = ec2.describeFlowLogs(request -> request.flowLogIds(flowId)).flowLogs().getFirst();
        assertEquals(CfnStackWaits.output(stack, "GroupName"), flow.logGroupName());
        assertEquals("cloud-watch-logs", flow.logDestinationTypeAsString());
        assertEquals(CfnStackWaits.output(stack, "RoleArn"), flow.deliverLogsPermissionArn());
        assertEquals(marker, flow.tags().stream().filter(tag -> tag.key().equals("marker"))
                .findFirst().orElseThrow().value());
    }

    private static String template(boolean useGroupName) {
        String destination = useGroupName ? "\"LogGroupName\": {\"Ref\": \"Group\"}"
                : "\"LogDestination\": {\"Fn::GetAtt\": [\"Group\", \"Arn\"]}";
        return """
                {
                  "Parameters": {"Marker": {"Type": "String", "Default": "initial"}},
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.44.0.0/16"}},
                    "Group": {"Type": "AWS::Logs::LogGroup", "Properties": {"RetentionInDays": 365}},
                    "Role": {
                      "Type": "AWS::IAM::Role",
                      "Properties": {
                        "AssumeRolePolicyDocument": {
                          "Version": "2012-10-17",
                          "Statement": [{
                            "Effect": "Allow",
                            "Principal": {"Service": "vpc-flow-logs.amazonaws.com"},
                            "Action": "sts:AssumeRole"
                          }]
                        },
                        "Policies": [{
                          "PolicyName": "delivery",
                          "PolicyDocument": {
                            "Version": "2012-10-17",
                            "Statement": [{
                              "Effect": "Allow",
                              "Action": ["logs:CreateLogStream", "logs:PutLogEvents"],
                              "Resource": "*"
                            }]
                          }
                        }]
                      }
                    },
                    "Flow": {
                      "Type": "AWS::EC2::FlowLog",
                      "Properties": {
                        "ResourceId": {"Ref": "Vpc"},
                        "ResourceType": "VPC",
                        "TrafficType": "ALL",
                        %s,
                        "DeliverLogsPermissionArn": {"Fn::GetAtt": ["Role", "Arn"]},
                        "Tags": [{"Key": "marker", "Value": {"Ref": "Marker"}}]
                      }
                    }
                  },
                  "Outputs": {
                    "FlowId": {"Value": {"Ref": "Flow"}},
                    "GroupName": {"Value": {"Ref": "Group"}},
                    "RoleArn": {"Value": {"Fn::GetAtt": ["Role", "Arn"]}}
                  }
                }
                """.formatted(destination);
    }
}
