package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code AvailabilityZones} on {@code AWS::RDS::DBCluster}, which the resource schema makes create-only
 * under conditions and keeps in order: a change set previews a changed or reordered list as a
 * replacement and an unchanged one as an update in place, and executing it replaces the cluster.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterAvailabilityZonesIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-azs");

    @Test
    void aChangedOrReorderedZoneListPreviewsAndPerformsAReplacement() {
        Stack created = stack.create(template("\"us-east-1a\", \"us-east-1b\"", "password123"));
        String first = output(created, "ClusterId");
        assertEquals(List.of("us-east-1a", "us-east-1b", "us-east-1c"), zones(first));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());

        CfnStackTestSupport.createUpdateChangeSet(cfn, stack.name(), "rotate",
                template("\"us-east-1a\", \"us-east-1b\"", "password456"));
        assertEquals(List.of("False"), CfnStackTestSupport.replacement(cfn, stack.name(), "rotate", "Cluster"));

        CfnStackTestSupport.createUpdateChangeSet(cfn, stack.name(), "reorder",
                template("\"us-east-1b\", \"us-east-1a\"", "password123"));
        assertEquals(List.of("True"), CfnStackTestSupport.replacement(cfn, stack.name(), "reorder", "Cluster"));

        CfnStackTestSupport.createUpdateChangeSet(cfn, stack.name(), "move",
                template("\"us-east-1a\", \"us-east-1c\"", "password123"));
        assertEquals(List.of("True"), CfnStackTestSupport.replacement(cfn, stack.name(), "move", "Cluster"));

        CfnStackTestSupport.executeAndAwaitUpdate(cfn, stack.name(), "move");
        String second = CfnStackTestSupport.physicalId(cfn, stack.name(), "Cluster");
        assertNotEquals(first, second);
        assertEquals(List.of("us-east-1a", "us-east-1c", "us-east-1b"), zones(second));
        assertThrows(DbClusterNotFoundException.class, () -> zones(first),
                "the replaced cluster is deleted once the update commits");
    }

    @Test
    void anEmptyZoneListWhereThereWasNonePreviewsAndPerformsAReplacement() {
        Stack created = stack.create(template(null, "password123"));
        String first = output(created, "ClusterId");
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());

        CfnStackTestSupport.createUpdateChangeSet(cfn, stack.name(), "empty", template("", "password123"));
        assertEquals(List.of("True"), CfnStackTestSupport.replacement(cfn, stack.name(), "empty", "Cluster"));

        CfnStackTestSupport.executeAndAwaitUpdate(cfn, stack.name(), "empty");
        assertNotEquals(first, CfnStackTestSupport.physicalId(cfn, stack.name(), "Cluster"));
    }

    /**
     * A VPC with a subnet in each modelled zone, its subnet group, and a cluster naming {@code zones},
     * or leaving {@code AvailabilityZones} out when it is null.
     */
    private static String template(String zones, String password) {
        String zonesProperty = zones == null ? "" : ", \"AvailabilityZones\": [" + zones + "]";
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.46.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.46.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.46.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "SubnetC": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.46.3.0/24", "AvailabilityZone": "us-east-1c"}},
                  "Subnets": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {
                    "DBSubnetGroupDescription": "three zones",
                    "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}, {"Ref": "SubnetC"}]}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "%s",
                    "DBSubnetGroupName": {"Ref": "Subnets"}%s}}
                }, "Outputs": {
                  "ClusterId": {"Value": {"Ref": "Cluster"}}
                }}
                """.formatted(password, zonesProperty);
    }

    private List<String> zones(String clusterId) {
        RdsClient rds = stack.client(RdsClient.builder());
        return rds.describeDBClusters(request -> request.dbClusterIdentifier(clusterId))
                .dbClusters().getFirst().availabilityZones();
    }
}
