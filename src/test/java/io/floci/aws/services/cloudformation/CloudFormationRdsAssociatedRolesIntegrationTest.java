package io.floci.aws.services.cloudformation;

import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.floci.aws.testing.Ec2Requests.createDefaultVpcSecurityGroup;
import static io.floci.aws.testing.Ec2Requests.ec2;
import static io.floci.aws.testing.RdsRequests.auroraClusterWithMember;
import static io.floci.aws.testing.RdsRequests.rds;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AssociatedRoles} on {@code AWS::RDS::DBCluster} and {@code AWS::RDS::DBInstance}: the
 * roles are associated on create, an update adds the ones the template gained and removes the
 * ones it dropped (leaving roles associated outside the stack alone), and a list RDS refuses fails
 * the resource without leaving the database behind.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsAssociatedRolesIntegrationTest {

    @Inject
    RdsService rdsService;

    @Inject
    CloudFormationService cloudFormation;

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261014/us-east-1/cloudformation/aws4_request";
    private static final String EXPORT_ROLE = "arn:aws:iam::000000000000:role/cfn-rds-export";
    private static final String LAMBDA_ROLE = "arn:aws:iam::000000000000:role/cfn-rds-lambda";
    private static final String MANUAL_ROLE = "arn:aws:iam::000000000000:role/cfn-rds-manual";

    @Test
    void rolesFollowTheTemplateAcrossCreateAndUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-" + suffix;
        String clusterId = "cfn-roles-cluster-" + suffix;
        String instanceId = "cfn-roles-db-" + suffix;
        try {
            stack("CreateStack", stackName, template(clusterId, instanceId, """
                    [{"RoleArn": {"Fn::GetAtt": ["ImportRole", "Arn"]}, "FeatureName": "s3Import"}]
                    """));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            String importRole = clusterRoles(clusterId).get(0);
            assertTrue(importRole.endsWith(":role/cfn-rds-import-" + suffix), importRole);
            assertEquals(List.of(LAMBDA_ROLE), instanceRoles(instanceId));

            // A role associated outside the stack is not the stack's to remove.
            rds("AddRoleToDBCluster").formParam("DBClusterIdentifier", clusterId)
                    .formParam("RoleArn", MANUAL_ROLE)
            .when().post("/").then().statusCode(200);

            stack("UpdateStack", stackName, template(clusterId, instanceId, """
                    [{"RoleArn": "%s", "FeatureName": "s3Export"}]
                    """.formatted(EXPORT_ROLE)));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertThat(clusterRoles(clusterId), containsInAnyOrder(MANUAL_ROLE, EXPORT_ROLE));
            assertEquals(List.of(LAMBDA_ROLE), instanceRoles(instanceId));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void aRefusedRoleListLeavesNoClusterBehind() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-twice-" + suffix;
        String clusterId = "cfn-roles-twice-" + suffix;
        try {
            stack("CreateStack", stackName, """
                    {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                      "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                      "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                      "AssociatedRoles": [{"RoleArn": "%s"}, {"RoleArn": "%s"}]}}}}
                    """.formatted(clusterId, EXPORT_ROLE, EXPORT_ROLE));
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            assertTrue(state.status().startsWith("ROLLBACK") || state.status().equals("CREATE_FAILED"),
                    state.status());
            rds("DescribeDBClusters").formParam("DBClusterIdentifier", clusterId)
            .when().post("/").then().statusCode(404);
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void anAuroraMemberCannotCarryItsOwnRoles() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-member-" + suffix;
        try {
            stack("CreateStack", stackName, "{\"Resources\": {%s}}".formatted(auroraClusterWithMember(
                    "\"AssociatedRoles\": [{\"RoleArn\": \"%s\", \"FeatureName\": \"s3Import\"}]".formatted(EXPORT_ROLE))));
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            assertTrue(state.status().startsWith("ROLLBACK") || state.status().equals("CREATE_FAILED"),
                    state.status());
            String events = stack("DescribeStackEvents", stackName, null);
            assertTrue(events.contains("AssociatedRoles is not applicable"), events);
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void conditionsAroundTheListAndItsEntriesAreResolved() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-if-" + suffix;
        String listCluster = "cfn-roles-if-list-" + suffix;
        String entryCluster = "cfn-roles-if-entry-" + suffix;
        try {
            stack("CreateStack", stackName, """
                    {"Conditions": {"Yes": {"Fn::Equals": ["a", "a"]}, "No": {"Fn::Equals": ["a", "b"]}},
                     "Resources": {
                      "ListCluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                        "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                        "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                        "AssociatedRoles": {"Fn::If": ["Yes", [{"RoleArn": "%s", "FeatureName": "s3Export"}],
                                                       {"Ref": "AWS::NoValue"}]}}},
                      "EntryCluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                        "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                        "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                        "AssociatedRoles": [
                          {"Fn::If": ["Yes", {"RoleArn": "%s", "FeatureName": "Lambda"}, {"Ref": "AWS::NoValue"}]},
                          {"Fn::If": ["No", {"RoleArn": "%s"}, {"Ref": "AWS::NoValue"}]}]}}}}
                    """.formatted(listCluster, EXPORT_ROLE, entryCluster, LAMBDA_ROLE, MANUAL_ROLE));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of(EXPORT_ROLE), clusterRoles(listCluster));
            assertEquals(List.of(LAMBDA_ROLE), clusterRoles(entryCluster));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void anUpdateWithAMalformedOrRepeatedListKeepsTheRoles() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-bad-update-" + suffix;
        String clusterId = "cfn-roles-bad-update-" + suffix;
        String cluster = """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                  "AssociatedRoles": %s}}}}
                """;
        try {
            stack("CreateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\", \"FeatureName\": \"s3Export\"}]".formatted(EXPORT_ROLE)));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            // A value that is not a list is refused, not read as "no roles".
            stack("UpdateStack", stackName, cluster.formatted(clusterId, "\"%s\"".formatted(LAMBDA_ROLE)));
            assertTrue(CfnStackWaits.awaitTerminal(stackName).status().startsWith("UPDATE_ROLLBACK"));
            assertEquals(List.of(EXPORT_ROLE), clusterRoles(clusterId));

            // A role named twice is refused on an update as on a create, before anything changes.
            stack("UpdateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}, {\"RoleArn\": \"%s\"}]".formatted(LAMBDA_ROLE, LAMBDA_ROLE)));
            assertTrue(CfnStackWaits.awaitTerminal(stackName).status().startsWith("UPDATE_ROLLBACK"));
            assertEquals(List.of(EXPORT_ROLE), clusterRoles(clusterId));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void aRepeatedInstanceRoleIsSkippedAsAwsDoes() {
        // AWS's DBInstance handler ignores DBInstanceRoleAlreadyExists, so a repeated role or
        // feature does not fail the resource.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-instance-twice-" + suffix;
        String instanceId = "cfn-roles-instance-twice-" + suffix;
        try {
            stack("CreateStack", stackName, """
                    {"Resources": {"Database": {"Type": "AWS::RDS::DBInstance", "Properties": {
                      "DBInstanceIdentifier": "%s", "Engine": "postgres", "DBInstanceClass": "db.t3.micro",
                      "MasterUsername": "dbadmin", "MasterUserPassword": "password123", "AllocatedStorage": 20,
                      "AssociatedRoles": [{"RoleArn": "%s", "FeatureName": "Lambda"},
                                          {"RoleArn": "%s", "FeatureName": "Lambda"},
                                          {"RoleArn": "%s", "FeatureName": "Lambda"}]}}}}
                    """.formatted(instanceId, LAMBDA_ROLE, LAMBDA_ROLE, EXPORT_ROLE));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of(LAMBDA_ROLE), instanceRoles(instanceId));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void declaringARoleAttachedByHandFailsTheClusterUpdate() {
        // On AWS a cluster update that newly declares a role already attached outside the stack
        // fails with DBClusterRoleAlreadyExists.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-hand-" + suffix;
        String clusterId = "cfn-roles-hand-" + suffix;
        String cluster = """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                  "AssociatedRoles": %s}}}}
                """;
        try {
            stack("CreateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}]".formatted(EXPORT_ROLE)));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            rds("AddRoleToDBCluster").formParam("DBClusterIdentifier", clusterId)
                    .formParam("RoleArn", MANUAL_ROLE)
            .when().post("/").then().statusCode(200);

            stack("UpdateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}, {\"RoleArn\": \"%s\"}]".formatted(EXPORT_ROLE, MANUAL_ROLE)));
            assertTrue(CfnStackWaits.awaitTerminal(stackName).status().startsWith("UPDATE_ROLLBACK"));
            String events = stack("DescribeStackEvents", stackName, null);
            assertTrue(events.contains("already associated"), events);
            assertThat(clusterRoles(clusterId), containsInAnyOrder(EXPORT_ROLE, MANUAL_ROLE));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void aFailedUpdateUndoesItsOwnRoleChanges() {
        // The update removes EXPORT_ROLE and adds LAMBDA_ROLE before MANUAL_ROLE, attached by hand,
        // is refused. Both changes are undone, so the cluster matches the record the stack keeps
        // and a retry without MANUAL_ROLE goes through.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-undo-" + suffix;
        String clusterId = "cfn-roles-undo-" + suffix;
        String cluster = """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                  "AssociatedRoles": %s}}}}
                """;
        try {
            stack("CreateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}]".formatted(EXPORT_ROLE)));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            rds("AddRoleToDBCluster").formParam("DBClusterIdentifier", clusterId)
                    .formParam("RoleArn", MANUAL_ROLE)
            .when().post("/").then().statusCode(200);

            stack("UpdateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}, {\"RoleArn\": \"%s\"}]".formatted(LAMBDA_ROLE, MANUAL_ROLE)));
            assertTrue(CfnStackWaits.awaitTerminal(stackName).status().startsWith("UPDATE_ROLLBACK"));
            assertThat(clusterRoles(clusterId), containsInAnyOrder(EXPORT_ROLE, MANUAL_ROLE));

            stack("UpdateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}, {\"RoleArn\": \"%s\"}]".formatted(EXPORT_ROLE, LAMBDA_ROLE)));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertThat(clusterRoles(clusterId), containsInAnyOrder(EXPORT_ROLE, LAMBDA_ROLE, MANUAL_ROLE));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void aClusterWithNoTemplateGroupsGetsTheVpcDefaultAndADroppedListGoesBackToIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-sg-" + suffix;
        String clusterId = "cfn-sg-cluster-" + suffix;
        String cluster = """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "%s"%s}}}}
                """;
        try {
            stack("CreateStack", stackName, cluster.formatted(clusterId, "password123", ""));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            List<String> defaultGroup = clusterGroups(clusterId);
            assertEquals(1, defaultGroup.size(), defaultGroup.toString());

            stack("UpdateStack", stackName, cluster.formatted(clusterId, "password123",
                    ", \"VpcSecurityGroupIds\": [\"sg-named\"]"));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of("sg-named"), clusterGroups(clusterId));

            // A list the previous template declared and this one drops goes back to the VPC default.
            stack("UpdateStack", stackName, cluster.formatted(clusterId, "password456", ""));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(defaultGroup, clusterGroups(clusterId));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void anUpdateLeavesGroupsSetOutsideTheStackAndDroppedSettingsKeepTheirValues() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-sg-out-" + suffix;
        String clusterId = "cfn-sg-out-" + suffix;
        // ModifyDBCluster refuses a group EC2 does not know; the cluster is in the default VPC
        String outside = createDefaultVpcSecurityGroup("test", "us-east-1", "cfn-sg-outside-" + suffix);
        String cluster = """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "%s"%s}}}}
                """;
        try {
            stack("CreateStack", stackName, cluster.formatted(clusterId, "password123",
                    ", \"DeletionProtection\": true, \"PreferredBackupWindow\": \"03:00-04:00\","
                    + " \"PreferredMaintenanceWindow\": \"mon:05:00-mon:06:00\""));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            rds("ModifyDBCluster").formParam("DBClusterIdentifier", clusterId)
                    .formParam("VpcSecurityGroupIds.VpcSecurityGroupId.1", outside)
            .when().post("/").then().statusCode(200);

            stack("UpdateStack", stackName, cluster.formatted(clusterId, "password456", ""));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of(outside), clusterGroups(clusterId));
            XmlPath xml = rds("DescribeDBClusters").formParam("DBClusterIdentifier", clusterId)
                    .when().post("/").then().statusCode(200).extract().xmlPath();
            assertEquals("true", xml.getString("**.find { it.name() == 'DeletionProtection' }"));
            assertEquals("03:00-04:00", xml.getString("**.find { it.name() == 'PreferredBackupWindow' }"));
            assertEquals("mon:05:00-mon:06:00",
                    xml.getString("**.find { it.name() == 'PreferredMaintenanceWindow' }"));
        } finally {
            rds("ModifyDBCluster").formParam("DBClusterIdentifier", clusterId)
                    .formParam("DeletionProtection", "false").when().post("/");
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
            ec2("DeleteSecurityGroup", "test", "us-east-1").formParam("GroupId", outside).when().post("/");
        }
    }

    @Test
    void anExplicitEmptyGroupListKeepsTheDefaultOnCreateAndRestoresItOnUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-sg-empty-" + suffix;
        String clusterId = "cfn-sg-empty-" + suffix;
        String cluster = """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                  "VpcSecurityGroupIds": %s}}}}
                """;
        try {
            List<String> vpcDefault = vpcDefaultGroup(suffix);
            stack("CreateStack", stackName, cluster.formatted(clusterId, "[]"));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(vpcDefault, clusterGroups(clusterId));

            stack("UpdateStack", stackName, cluster.formatted(clusterId, "[\"sg-named\"]"));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of("sg-named"), clusterGroups(clusterId));

            stack("UpdateStack", stackName, cluster.formatted(clusterId, "[]"));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(vpcDefault, clusterGroups(clusterId));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {", \"VpcSecurityGroupIds\": [\"sg-second\"]", ""})
    void aGroupChangeIsUndoneWhenALaterResourceFailsTheUpdate(String updatedGroups) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-sg-undo-" + suffix;
        String clusterId = "cfn-sg-undo-" + suffix;
        String cluster = """
                "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123"%s}}""";
        // A member carrying its own roles is refused, after the cluster has been updated.
        String failingMember = """
                , "Member": {"Type": "AWS::RDS::DBInstance", "Properties": {
                  "DBClusterIdentifier": {"Ref": "Cluster"}, "Engine": "aurora-postgresql",
                  "DBInstanceClass": "db.r6g.large",
                  "AssociatedRoles": [{"RoleArn": "%s", "FeatureName": "s3Import"}]}}""".formatted(EXPORT_ROLE);
        try {
            stack("CreateStack", stackName, "{\"Resources\": {"
                    + cluster.formatted(clusterId, ", \"VpcSecurityGroupIds\": [\"sg-first\"]") + "}}");
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            stack("UpdateStack", stackName, "{\"Resources\": {"
                    + cluster.formatted(clusterId, updatedGroups) + failingMember + "}}");
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of("sg-first"), clusterGroups(clusterId));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void aClusterUpdatesRolesAreUndoneWhenALaterResourceFailsTheUpdate() {
        // The update adds LAMBDA_ROLE and drops EXPORT_ROLE, then a later resource fails: the cluster
        // has EXPORT_ROLE again and no LAMBDA_ROLE, and the stack reports the rollback complete.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-roles-rollback-" + suffix;
        String clusterId = "cfn-roles-rollback-" + suffix;
        String cluster = """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                  "AssociatedRoles": %s}}%s}}
                """;
        String failingMember = """
                , "Member": {"Type": "AWS::RDS::DBInstance", "Properties": {
                  "DBClusterIdentifier": {"Ref": "Cluster"}, "Engine": "aurora-postgresql",
                  "DBInstanceClass": "db.r6g.large",
                  "AssociatedRoles": [{"RoleArn": "%s", "FeatureName": "s3Import"}]}}""".formatted(EXPORT_ROLE);
        try {
            stack("CreateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}]".formatted(EXPORT_ROLE), ""));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            stack("UpdateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}]".formatted(LAMBDA_ROLE), failingMember));
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of(EXPORT_ROLE), clusterRoles(clusterId));

            // a role whose feature the failed update changed gets its own feature back
            stack("UpdateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\", \"FeatureName\": \"s3Export\"}]".formatted(EXPORT_ROLE), ""));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            stack("UpdateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\", \"FeatureName\": \"s3Import\"}]".formatted(EXPORT_ROLE),
                    failingMember));
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of(EXPORT_ROLE), clusterRoles(clusterId));
            assertEquals(List.of("s3Export"), clusterRoleFeatures(clusterId));

            // and a role the update added to a cluster that had none comes off again
            stack("UpdateStack", stackName, cluster.formatted(clusterId, "[]", ""));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of(), clusterRoles(clusterId));
            stack("UpdateStack", stackName, cluster.formatted(clusterId,
                    "[{\"RoleArn\": \"%s\"}]".formatted(LAMBDA_ROLE), failingMember));
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals(List.of(), clusterRoles(clusterId));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void aClusterUpdateIsUndoneWhenALaterResourceFailsTheUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-settings-undo-" + suffix;
        String clusterId = "cfn-settings-undo-" + suffix;
        String cluster = """
                "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                  "DeletionProtection": %s, "PreferredBackupWindow": "%s",
                  "PreferredMaintenanceWindow": "%s", "EnableIAMDatabaseAuthentication": %s,
                  "EnableHttpEndpoint": %s,
                  "ServerlessV2ScalingConfiguration": {"MinCapacity": %s, "MaxCapacity": %s,
                    "SecondsUntilAutoPause": %s}}}""";
        String failingMember = """
                , "Member": {"Type": "AWS::RDS::DBInstance", "Properties": {
                  "DBClusterIdentifier": {"Ref": "Cluster"}, "Engine": "aurora-postgresql",
                  "DBInstanceClass": "db.r6g.large",
                  "AssociatedRoles": [{"RoleArn": "%s", "FeatureName": "s3Import"}]}}""".formatted(EXPORT_ROLE);
        try {
            stack("CreateStack", stackName, "{\"Resources\": {" + cluster.formatted(clusterId, "false",
                    "03:00-04:00", "mon:05:00-mon:06:00", "false", "false", "0", "2", "900") + "}}");
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            stack("UpdateStack", stackName, "{\"Resources\": {" + cluster.formatted(clusterId, "true",
                    "07:00-08:00", "tue:09:00-tue:10:00", "true", "true", "0", "4", "1800") + failingMember + "}}");
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            XmlPath xml = rds("DescribeDBClusters").formParam("DBClusterIdentifier", clusterId)
                    .when().post("/").then().statusCode(200).extract().xmlPath();
            assertEquals("false", xml.getString("**.find { it.name() == 'DeletionProtection' }"));
            assertEquals("03:00-04:00", xml.getString("**.find { it.name() == 'PreferredBackupWindow' }"));
            assertEquals("mon:05:00-mon:06:00",
                    xml.getString("**.find { it.name() == 'PreferredMaintenanceWindow' }"));
            assertEquals(0.0, Double.parseDouble(xml.getString("**.find { it.name() == 'MinCapacity' }")));
            assertEquals(2.0, Double.parseDouble(xml.getString("**.find { it.name() == 'MaxCapacity' }")));
            assertEquals("false", xml.getString("**.find { it.name() == 'IAMDatabaseAuthenticationEnabled' }"));
            assertEquals("false", xml.getString("**.find { it.name() == 'HttpEndpointEnabled' }"));
            assertEquals("900", xml.getString("**.find { it.name() == 'SecondsUntilAutoPause' }"));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void aClusterPasswordChangeIsUndoneWhenALaterResourceFailsTheUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-pw-undo-" + suffix;
        String clusterId = "cfn-pw-undo-" + suffix;
        String cluster = """
                "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "%s"}}""";
        String failingMember = """
                , "Member": {"Type": "AWS::RDS::DBInstance", "Properties": {
                  "DBClusterIdentifier": {"Ref": "Cluster"}, "Engine": "aurora-postgresql",
                  "DBInstanceClass": "db.r6g.large",
                  "AssociatedRoles": [{"RoleArn": "%s", "FeatureName": "s3Import"}]}}""".formatted(EXPORT_ROLE);
        try {
            stack("CreateStack", stackName, "{\"Resources\": {" + cluster.formatted(clusterId, "password123") + "}}");
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            stack("UpdateStack", stackName,
                    "{\"Resources\": {" + cluster.formatted(clusterId, "changed-password-456") + failingMember + "}}");
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            assertEquals("password123", rdsService.getDbCluster(clusterId).getMasterPassword());
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void theRollbackRecordHoldingThePasswordIsDroppedOnceAnUpdateCommits() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-record-" + suffix;
        String clusterId = "cfn-record-" + suffix;
        String cluster = """
                {"Resources": {"Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "%s"}}}}""";
        try {
            stack("CreateStack", stackName, cluster.formatted(clusterId, "password123"));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            stack("UpdateStack", stackName, cluster.formatted(clusterId, "changed-password-456"));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            assertEquals("changed-password-456", rdsService.getDbCluster(clusterId).getMasterPassword());
            assertTrue(cloudFormation.describeStacks(stackName, "us-east-1").get(0).getResources()
                    .get("Cluster").getAttributes().keySet().stream().noneMatch(k -> k.startsWith("__Floci")
                            && k.contains("InPlace")));
        } finally {
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    @Test
    void aSettingThePreviousTemplateDidNotDeclareStaysAfterTheRollback() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-undeclared-" + suffix;
        String clusterId = "cfn-undeclared-" + suffix;
        String cluster = """
                "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                  "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin"%s}}""";
        String failingMember = """
                , "Member": {"Type": "AWS::RDS::DBInstance", "Properties": {
                  "DBClusterIdentifier": {"Ref": "Cluster"}, "Engine": "aurora-postgresql",
                  "DBInstanceClass": "db.r6g.large",
                  "AssociatedRoles": [{"RoleArn": "%s", "FeatureName": "s3Import"}]}}""".formatted(EXPORT_ROLE);
        try {
            stack("CreateStack", stackName, "{\"Resources\": {" + cluster.formatted(clusterId, ", \"MasterUserPassword\": \"password123\"") + "}}");
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            stack("UpdateStack", stackName, "{\"Resources\": {"
                    + cluster.formatted(clusterId, ", \"MasterUserPassword\": \"password123\", \"DeletionProtection\": true,"
                    + " \"EnableIAMDatabaseAuthentication\": true,"
                    + " \"PreferredBackupWindow\": \"07:00-08:00\"") + failingMember + "}}");
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
            DbCluster kept = rdsService.getDbCluster(clusterId);
            assertTrue(kept.isDeletionProtection());
            assertTrue(kept.isIamDatabaseAuthenticationEnabled());
            assertEquals("07:00-08:00", kept.getPreferredBackupWindow());
        } finally {
            rdsService.setDeletionProtection("us-east-1", clusterId, false);
            stack("DeleteStack", stackName, null);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    /** The group a cluster created with none lands on, read from a throwaway cluster. */
    private static List<String> vpcDefaultGroup(String suffix) {
        String id = "cfn-sg-ref-" + suffix;
        rds("CreateDBCluster").formParam("DBClusterIdentifier", id).formParam("Engine", "aurora-postgresql")
                .formParam("MasterUsername", "dbadmin").formParam("MasterUserPassword", "password123")
        .when().post("/").then().statusCode(200);
        try {
            return clusterGroups(id);
        } finally {
            rds("DeleteDBCluster").formParam("DBClusterIdentifier", id).formParam("SkipFinalSnapshot", "true")
                    .when().post("/").then().statusCode(200);
        }
    }

    private static List<String> clusterGroups(String clusterId) {
        XmlPath xml = rds("DescribeDBClusters").formParam("DBClusterIdentifier", clusterId)
                .when().post("/").then().statusCode(200).extract().xmlPath();
        return xml.getList("**.findAll { it.name() == 'VpcSecurityGroupId' }", String.class);
    }

    private static String template(String clusterId, String instanceId, String clusterRoles) {
        return """
                {"Resources": {
                  "ImportRole": {"Type": "AWS::IAM::Role", "Properties": {
                    "RoleName": "cfn-rds-import-%s",
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                      "Principal": {"Service": "rds.amazonaws.com"}, "Action": "sts:AssumeRole"}]}}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                    "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                    "AssociatedRoles": %s}},
                  "Database": {"Type": "AWS::RDS::DBInstance", "Properties": {
                    "DBInstanceIdentifier": "%s", "Engine": "postgres", "DBInstanceClass": "db.t3.micro",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123", "AllocatedStorage": 20,
                    "AssociatedRoles": [{"RoleArn": "%s", "FeatureName": "Lambda"}]}}}}
                """.formatted(clusterId.substring(clusterId.lastIndexOf('-') + 1), clusterId, clusterRoles.strip(),
                instanceId, LAMBDA_ROLE);
    }

    private static List<String> clusterRoles(String clusterId) {
        XmlPath xml = rds("DescribeDBClusters").formParam("DBClusterIdentifier", clusterId)
                .when().post("/").then().statusCode(200).extract().xmlPath();
        return xml.getList("**.findAll { it.name() == 'DBClusterRole' }.RoleArn", String.class);
    }

    private static List<String> clusterRoleFeatures(String clusterId) {
        XmlPath xml = rds("DescribeDBClusters").formParam("DBClusterIdentifier", clusterId)
                .when().post("/").then().statusCode(200).extract().xmlPath();
        return xml.getList("**.findAll { it.name() == 'DBClusterRole' }.FeatureName", String.class);
    }

    private static List<String> instanceRoles(String instanceId) {
        XmlPath xml = rds("DescribeDBInstances").formParam("DBInstanceIdentifier", instanceId)
                .when().post("/").then().statusCode(200).extract().xmlPath();
        return xml.getList("**.findAll { it.name() == 'DBInstanceRole' }.RoleArn", String.class);
    }

    private static String stack(String action, String stackName, String template) {
        RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stackName);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        return request.when().post("/").then().statusCode(200).extract().asString();
    }
}
