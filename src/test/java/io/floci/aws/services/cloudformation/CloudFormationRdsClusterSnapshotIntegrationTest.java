package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.floci.aws.testing.CfnRequests.deploy;
import static io.floci.aws.testing.CfnRequests.describe;
import static io.floci.aws.testing.CfnRequests.output;
import static io.floci.aws.testing.CfnRequests.physicalId;
import static io.floci.aws.testing.RdsRequests.rds;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AWS::RDS::ClusterSnapshot is a real RDS snapshot: Ref and GetAtt are its ARN, and DeleteStack removes it.
 * SDK coverage: compatibility-tests/sdk-test-java CloudFormationRdsClusterTest.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterSnapshotIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261120/us-east-1/cloudformation/aws4_request";

    @ParameterizedTest
    @ValueSource(strings = {"aurora-postgresql", "aurora-mysql"})
    void stackSnapshotIsARealSnapshotAndDeleteStackRemovesIt(String engine) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-snap-" + suffix;
        String clusterId = "cfn-snap-cluster-" + suffix;
        String snapshotId = "cfn-snap-" + suffix;
        String template = """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                    "DBClusterIdentifier": "%s", "Engine": "%s",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"}},
                  "Snap": {"Type": "AWS::RDS::ClusterSnapshot", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBClusterSnapshotIdentifier": "%s"}}},
                 "Outputs": {
                  "SnapRef": {"Value": {"Ref": "Snap"}},
                  "SnapArn": {"Value": {"Fn::GetAtt": ["Snap", "DBClusterSnapshotArn"]}}}}
                """.formatted(clusterId, engine, snapshotId);
        try {
            deploy("CreateStack", stackName, template, CFN_AUTH, "CREATE_COMPLETE");

            String arn = rds("DescribeDBClusterSnapshots").formParam("DBClusterSnapshotIdentifier", snapshotId)
                    .when().post("/").then().statusCode(200)
                    .body(containsString("<DBClusterIdentifier>" + clusterId + "</DBClusterIdentifier>"))
                    .extract().xmlPath().getString("**.find { it.name() == 'DBClusterSnapshotArn' }");
            assertFalse(arn.isBlank());
            XmlPath stack = describe(stackName, CFN_AUTH);
            assertEquals(arn, output(stack, "SnapRef"));
            assertEquals(arn, output(stack, "SnapArn"));

            cfn("DeleteStack", stackName).header("Authorization", CFN_AUTH)
                    .when().post("/").then().statusCode(200);
            await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50)).untilAsserted(() ->
                    rds("DescribeDBClusterSnapshots").formParam("DBClusterSnapshotIdentifier", snapshotId)
                            .when().post("/").then().statusCode(404)
                            .body(containsString("DBClusterSnapshot not found: " + snapshotId)));
        } finally {
            cfn("DeleteStack", stackName).header("Authorization", CFN_AUTH).when().post("/");
        }
    }

    @Test
    void updateStackThatChangesOnlyTagsUpdatesTheSnapshotTagsInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-snap-tags-" + suffix;
        String clusterId = "cfn-snap-tags-cluster-" + suffix;
        String snapshotId = "cfn-snap-tags-" + suffix;
        try {
            deploy("CreateStack", stackName, tagsTemplate(clusterId, snapshotId, "a", "1"), CFN_AUTH,
                    "CREATE_COMPLETE");
            String arn = physicalId(stackName, "Snap", CFN_AUTH);

            deploy("UpdateStack", stackName, tagsTemplate(clusterId, snapshotId, "b", "2"), CFN_AUTH,
                    "UPDATE_COMPLETE");

            assertEquals(arn, physicalId(stackName, "Snap", CFN_AUTH));
            String tags = rds("ListTagsForResource").formParam("ResourceName", arn)
                    .when().post("/").then().statusCode(200).extract().asString();
            assertTrue(tags.contains("<Key>b</Key>") && tags.contains("<Value>2</Value>"), tags);
            assertFalse(tags.contains("<Key>a</Key>"), tags);
        } finally {
            cfn("DeleteStack", stackName).header("Authorization", CFN_AUTH).when().post("/");
        }
    }

    @Test
    void updateStackThatChangesTheSnapshotIdentifierReplacesTheSnapshot() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rds-snap-repl-" + suffix;
        String clusterId = "cfn-snap-repl-cluster-" + suffix;
        String oldId = "cfn-snap-old-" + suffix;
        String newId = "cfn-snap-new-" + suffix;
        try {
            deploy("CreateStack", stackName, tagsTemplate(clusterId, oldId, "a", "1"), CFN_AUTH, "CREATE_COMPLETE");
            String oldArn = physicalId(stackName, "Snap", CFN_AUTH);

            deploy("UpdateStack", stackName, tagsTemplate(clusterId, newId, "a", "1"), CFN_AUTH, "UPDATE_COMPLETE");

            String newArn = physicalId(stackName, "Snap", CFN_AUTH);
            assertTrue(newArn.endsWith(":" + newId), newArn);
            rds("DescribeDBClusterSnapshots").formParam("DBClusterSnapshotIdentifier", newId)
                    .when().post("/").then().statusCode(200);
            await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50)).untilAsserted(() ->
                    rds("DescribeDBClusterSnapshots").formParam("DBClusterSnapshotIdentifier", oldId)
                            .when().post("/").then().statusCode(404));
            assertFalse(oldArn.equals(newArn));
        } finally {
            cfn("DeleteStack", stackName).header("Authorization", CFN_AUTH).when().post("/");
        }
    }

    private static String tagsTemplate(String clusterId, String snapshotId, String key, String value) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {
                    "DBClusterIdentifier": "%s", "Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"}},
                  "Snap": {"Type": "AWS::RDS::ClusterSnapshot", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBClusterSnapshotIdentifier": "%s",
                    "Tags": [{"Key": "%s", "Value": "%s"}]}}}}
                """.formatted(clusterId, snapshotId, key, value);
    }
}
