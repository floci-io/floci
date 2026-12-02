package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbSubnetGroupNotFoundException;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code DBSubnetGroupName} on {@code AWS::RDS::DBCluster} and {@code AWS::RDS::DBInstance}, read back
 * through the AWS SDK: a cluster, its member and a standalone instance that name a subnet group of a
 * VPC the stack declares are placed in that group and its VPC, as {@code CreateDBCluster} and
 * {@code CreateDBInstance} place them, and not in the default subnet group. A group that does not
 * exist fails the cluster, as {@code CreateDBCluster} refuses it, and a change of group replaces the
 * cluster into the new one, since {@code DBSubnetGroupName} is create-only.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsSubnetGroupIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-subnets");

    @Test
    void aClusterItsMemberAndAnInstanceLandInTheSubnetGroupTheTemplateNames() {
        Stack created = stack.create("""
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.44.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.44.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.44.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Subnets": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {
                    "DBSubnetGroupDescription": "declared VPC",
                    "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                    "DBSubnetGroupName": {"Ref": "Subnets"}}},
                  "Member": {"Type": "AWS::RDS::DBInstance", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "Engine": "aurora-postgresql",
                    "DBInstanceClass": "db.r6g.large", "DBSubnetGroupName": {"Ref": "Subnets"}}},
                  "Standalone": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "DBSubnetGroupName": {"Ref": "Subnets"}}}
                }, "Outputs": {
                  "VpcId": {"Value": {"Ref": "Vpc"}},
                  "GroupName": {"Value": {"Ref": "Subnets"}},
                  "ClusterId": {"Value": {"Ref": "Cluster"}},
                  "MemberId": {"Value": {"Ref": "Member"}},
                  "StandaloneId": {"Value": {"Ref": "Standalone"}}
                }}
                """);
        String vpcId = output(created, "VpcId");
        String group = output(created, "GroupName");

        assertEquals(group, rds().describeDBClusters(request -> request.dbClusterIdentifier(
                output(created, "ClusterId"))).dbClusters().getFirst().dbSubnetGroup());
        for (String id : new String[] {output(created, "MemberId"), output(created, "StandaloneId")}) {
            DBInstance instance = rds().describeDBInstances(request -> request.dbInstanceIdentifier(id))
                    .dbInstances().getFirst();
            assertEquals(group, instance.dbSubnetGroup().dbSubnetGroupName(), id);
            assertEquals(vpcId, instance.dbSubnetGroup().vpcId(), id);
        }
    }

    @Test
    void aClusterNamingASubnetGroupThatDoesNotExistFailsTheStack() {
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        try {
            CfnStackWaits.createStack(cfn, stack.name(), """
                    {"Resources": {
                      "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                        "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                        "DBSubnetGroupName": "no-such-subnet-group"}}
                    }}
                    """, "ROLLBACK_COMPLETE");
            // The stack carries the message of the DBSubnetGroupNotFoundFault CreateDBCluster answers.
            DbSubnetGroupNotFoundException refused = assertThrows(DbSubnetGroupNotFoundException.class,
                    () -> rds().createDBCluster(request -> request.dbClusterIdentifier("refused-" + stack.name())
                            .engine("aurora-postgresql").masterUsername("dbadmin")
                            .masterUserPassword("password123").dbSubnetGroupName("no-such-subnet-group")));
            assertEquals("DBSubnetGroupNotFoundFault", refused.awsErrorDetails().errorCode());
            assertEquals(refused.awsErrorDetails().errorMessage(), CfnStackWaits.failedResourceReason(stack.name()));
        } finally {
            CfnStackWaits.deleteStack(cfn, stack.name());
        }
    }

    @Test
    void anUpdateThatChangesTheSubnetGroupReplacesTheClusterIntoTheNewGroup() {
        Stack created = stack.create(twoGroupsTemplate("First"));
        String first = output(created, "ClusterId");
        assertEquals(output(created, "FirstName"), cluster(first).dbSubnetGroup());

        Stack updated = stack.update(twoGroupsTemplate("Second"), "UPDATE_COMPLETE");
        String second = output(updated, "ClusterId");
        assertNotEquals(first, second);
        assertEquals(output(updated, "SecondName"), cluster(second).dbSubnetGroup());
        assertThrows(DbClusterNotFoundException.class, () -> cluster(first),
                "the replaced cluster is deleted once the update commits");
    }

    /** A VPC with two subnet groups, First and Second, and a cluster in the one {@code group} names. */
    private static String twoGroupsTemplate(String group) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.45.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.45.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.45.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "First": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {
                    "DBSubnetGroupDescription": "first", "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Second": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {
                    "DBSubnetGroupDescription": "second", "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                    "DBSubnetGroupName": {"Ref": "%s"}}}
                }, "Outputs": {
                  "FirstName": {"Value": {"Ref": "First"}},
                  "SecondName": {"Value": {"Ref": "Second"}},
                  "ClusterId": {"Value": {"Ref": "Cluster"}}
                }}
                """.formatted(group);
    }

    private DBCluster cluster(String id) {
        return rds().describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
