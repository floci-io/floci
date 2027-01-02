package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBClusterSnapshot;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbClusterSnapshotNotFoundException;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CloudFormation RDS cluster resources")
class CloudFormationRdsClusterTest {

    private static final Duration DEPLOY_TIMEOUT =
            TestFixtures.isRealAws() ? Duration.ofMinutes(15) : Duration.ofSeconds(60);

    @Test
    @DisplayName("ManageMasterUserPassword reports a MasterUserSecret on the cluster")
    void managedMasterUserPasswordReportsSecret() throws InterruptedException {
        String clusterId = TestFixtures.uniqueName("cfn-cluster-secret");
        String template = """
                {
                  "Resources": {
                    "Cluster": {
                      "Type": "AWS::RDS::DBCluster",
                      "Properties": {
                        "DBClusterIdentifier": "%s",
                        "Engine": "aurora-postgresql",
                        "MasterUsername": "admin",
                        "ManageMasterUserPassword": true
                      }
                    }
                  }
                }
                """.formatted(clusterId);

        try (CloudFormationClient cloudFormation = TestFixtures.cloudFormationClient();
             RdsClient rds = TestFixtures.rdsClient()) {
            String stackName = TestFixtures.uniqueName("cfn-cluster-secret");
            try {
                cloudFormation.createStack(r -> r.stackName(stackName).templateBody(template));
                assertThat(TestFixtures.awaitStackTerminal(cloudFormation, stackName, DEPLOY_TIMEOUT))
                        .isEqualTo("CREATE_COMPLETE");

                assertThat(rds.describeDBClusters(r -> r.dbClusterIdentifier(clusterId))
                        .dbClusters().get(0).masterUserSecret().secretArn()).isNotBlank();
            } finally {
                CloudFormationStackTestHelper.deleteStack(cloudFormation, stackName, stackName);
            }
        }
    }

    @Test
    @DisplayName("DBClusterSnapshot exists after create and is removed with the stack")
    void clusterSnapshotLifecycle() throws InterruptedException {
        String clusterId = TestFixtures.uniqueName("cfn-cluster-snap");
        String snapshotId = TestFixtures.uniqueName("cfn-snap");
        String template = """
                {
                  "Resources": {
                    "Cluster": {
                      "Type": "AWS::RDS::DBCluster",
                      "Properties": {
                        "DBClusterIdentifier": "%s",
                        "Engine": "aurora-postgresql",
                        "MasterUsername": "admin",
                        "MasterUserPassword": "Secret12345"
                      }
                    },
                    "Snapshot": {
                      "Type": "AWS::RDS::ClusterSnapshot",
                      "Properties": {
                        "DBClusterSnapshotIdentifier": "%s",
                        "DBClusterIdentifier": {"Ref": "Cluster"}
                      }
                    }
                  },
                  "Outputs": {
                    "SnapshotRef": {"Value": {"Ref": "Snapshot"}},
                    "SnapshotArn": {"Value": {"Fn::GetAtt": ["Snapshot", "DBClusterSnapshotArn"]}}
                  }
                }
                """.formatted(clusterId, snapshotId);

        try (CloudFormationClient cloudFormation = TestFixtures.cloudFormationClient();
             RdsClient rds = TestFixtures.rdsClient()) {
            String stackName = TestFixtures.uniqueName("cfn-cluster-snap");
            try {
                cloudFormation.createStack(r -> r.stackName(stackName).templateBody(template));
                assertThat(TestFixtures.awaitStackTerminal(cloudFormation, stackName, DEPLOY_TIMEOUT))
                        .isEqualTo("CREATE_COMPLETE");

                List<DBClusterSnapshot> snapshots = rds
                        .describeDBClusterSnapshots(r -> r.dbClusterSnapshotIdentifier(snapshotId))
                        .dbClusterSnapshots();
                assertThat(snapshots).hasSize(1);
                List<Output> outputs = cloudFormation.describeStacks(r -> r.stackName(stackName))
                        .stacks().get(0).outputs();
                assertThat(outputs).filteredOn(o -> o.outputKey().equals("SnapshotRef"))
                        .singleElement().extracting(o -> o.outputValue())
                        .isEqualTo(snapshots.get(0).dbClusterSnapshotArn());
                assertThat(outputs).filteredOn(o -> o.outputKey().equals("SnapshotArn"))
                        .singleElement().extracting(o -> o.outputValue())
                        .isEqualTo(snapshots.get(0).dbClusterSnapshotArn());

                CloudFormationStackTestHelper.deleteStack(cloudFormation, stackName, stackName);
                assertThatThrownBy(() -> rds.describeDBClusterSnapshots(
                        r -> r.dbClusterSnapshotIdentifier(snapshotId)))
                        .isInstanceOf(DbClusterSnapshotNotFoundException.class);
                assertThatThrownBy(() -> rds.describeDBClusters(r -> r.dbClusterIdentifier(clusterId)))
                        .isInstanceOf(DbClusterNotFoundException.class);
            } finally {
                CloudFormationStackTestHelper.deleteStack(cloudFormation, stackName, stackName);
            }
        }
    }
}
