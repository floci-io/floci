package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Subnet;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnTemplates.followingTags;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code Tags} of a DB subnet group and of both kinds of parameter group, followed through stack updates. */
@QuarkusTest
class CloudFormationRdsGroupTagsIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-tags");

    @Test
    void anUpdateChangesTheTagsTheStackDeclares() {
        stack.create(template(Map.of("team", "a", "stage", "dev"), ""));
        List<String> arns = arns();
        for (String arn : arns) {
            assertEquals(Map.of("team", "a", "stage", "dev"), tags(arn));
            rds().addTagsToResource(r -> r.resourceName(arn).tags(Tag.builder().key("outside").value("1").build()));
        }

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
    void aFailedUpdatePutsTheTagsAndTheSubnetsBack() {
        stack.create(template(Map.of("team", "a", "stage", "dev"), ""));
        List<String> subnets = subnets();

        stack.update(template(Map.of("team", "b", "cost", "42"), CfnStackWaits.failingResourceAfter("ClusterParameters"))
                .replace("{\"Ref\": \"SubnetB\"}]", "{\"Ref\": \"SubnetB\"}, {\"Ref\": \"SubnetC\"}]"),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(subnets, subnets());
        for (String arn : arns()) {
            assertEquals(Map.of("team", "a", "stage", "dev"), tags(arn));
        }

        stack.update(template(Map.of("team", "a"), ""), "UPDATE_COMPLETE");

        for (String arn : arns()) {
            assertEquals(Map.of("team", "a"), tags(arn));
        }
    }

    private List<String> arns() {
        return List.of(
                rds().describeDBSubnetGroups(r -> r.dbSubnetGroupName(stack.name())).dbSubnetGroups().getFirst()
                        .dbSubnetGroupArn(),
                rds().describeDBParameterGroups(r -> r.dbParameterGroupName(stack.name())).dbParameterGroups()
                        .getFirst().dbParameterGroupArn(),
                rds().describeDBClusterParameterGroups(r -> r.dbClusterParameterGroupName(stack.name()))
                        .dbClusterParameterGroups().getFirst().dbClusterParameterGroupArn());
    }

    private List<String> subnets() {
        return rds().describeDBSubnetGroups(r -> r.dbSubnetGroupName(stack.name())).dbSubnetGroups().getFirst()
                .subnets().stream().map(Subnet::subnetIdentifier).sorted().toList();
    }

    private Map<String, String> tags(String arn) {
        return rds().listTagsForResource(r -> r.resourceName(arn)).tagList().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }

    private String template(Map<String, String> tags, String laterResource) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.45.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.45.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.45.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "SubnetC": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.45.3.0/24", "AvailabilityZone": "us-east-1c"}},
                  "Subnets": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {"DBSubnetGroupName": "%1$s",
                    "DBSubnetGroupDescription": "tagged", "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]%2$s}},
                  "Parameters": {"Type": "AWS::RDS::DBParameterGroup", "DependsOn": "Subnets", "Properties": {
                    "DBParameterGroupName": "%1$s", "Family": "postgres16", "Description": "tagged"%2$s}},
                  "ClusterParameters": {"Type": "AWS::RDS::DBClusterParameterGroup", "DependsOn": "Parameters",
                    "Properties": {"DBClusterParameterGroupName": "%1$s", "Family": "aurora-postgresql16",
                      "Description": "tagged", "Parameters": {"max_connections": "200"}%2$s}}%3$s
                }}
                """.formatted(stack.name(), followingTags(tags), laterResource);
    }
}
