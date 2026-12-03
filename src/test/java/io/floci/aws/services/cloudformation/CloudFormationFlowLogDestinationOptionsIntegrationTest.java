package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DestinationOptionsResponse;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationFlowLogDestinationOptionsIntegrationTest {

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.45.0.0/16"}},
                "Bucket": {"Type": "AWS::S3::Bucket"},
                "Flow": {
                  "Type": "AWS::EC2::FlowLog",
                  "Properties": {
                    "ResourceId": {"Ref": "Vpc"},
                    "ResourceType": "VPC",
                    "TrafficType": "ALL",
                    "LogDestinationType": "s3",
                    "LogDestination": {"Fn::GetAtt": ["Bucket", "Arn"]},
                    "DestinationOptions": {
                      "FileFormat": "parquet",
                      "HiveCompatiblePartitions": true,
                      "PerHourPartition": true
                    }
                  }
                }
              },
              "Outputs": {"FlowId": {"Value": {"Ref": "Flow"}}}
            }
            """;

    @Test
    void destinationOptionsReadBackFromDescribeFlowLogs() {
        String stackName = "flow-options-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            cfn.createStack(request -> request.stackName(stackName).templateBody(TEMPLATE));
            try {
                Stack created = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
                String flowId = CfnStackWaits.output(created, "FlowId");
                DestinationOptionsResponse options = ec2.describeFlowLogs(request -> request.flowLogIds(flowId))
                        .flowLogs().getFirst().destinationOptions();
                assertEquals("parquet", options.fileFormatAsString());
                assertTrue(options.hiveCompatiblePartitions());
                assertTrue(options.perHourPartition());
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }
}
