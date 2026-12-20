package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbClusterSnapshotNotFoundException;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.rds.model.DbSubnetGroupNotFoundException;
import software.amazon.awssdk.services.rds.model.InsufficientStorageClusterCapacityException;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A DB cluster reports the {@code AvailabilityZones} its create named, or the zones of its DB subnet
 * group when it named none, topped up to three as Aurora does. A snapshot keeps them; a restore takes the
 * zones it names, or its subnet group's.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsClusterAvailabilityZonesIntegrationTest {

    private static final String ACCOUNT = "864213579024";
    private static final String GROUP = "cluster-azs-group";
    private static final String CLUSTER = "cluster-azs";
    private static final String MEMBER = "cluster-azs-writer";
    private static final String SNAPSHOT = "cluster-azs-snap";
    private static final List<String> RESTORED = List.of("cluster-azs-restored", "cluster-azs-pitr");

    @AfterEach
    void cleanUp() {
        try (RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            try {
                rds.deleteDBInstance(request -> request.dbInstanceIdentifier(MEMBER).skipFinalSnapshot(true));
            } catch (DbInstanceNotFoundException expected) {
                // the test created no member
            }
            try {
                rds.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(SNAPSHOT));
            } catch (DbClusterSnapshotNotFoundException expected) {
                // the test took no snapshot
            }
            for (String cluster : List.of(CLUSTER, RESTORED.get(0), RESTORED.get(1))) {
                try {
                    rds.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true));
                } catch (DbClusterNotFoundException expected) {
                    // the test never created this cluster, or it was refused
                }
            }
            try {
                rds.deleteDBSubnetGroup(request -> request.dbSubnetGroupName(GROUP));
            } catch (DbSubnetGroupNotFoundException expected) {
                // the test failed before it created the subnet group
            }
        }
    }

    @Test
    void withoutAvailabilityZonesTheClusterReportsItsSubnetGroupsZones() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            subnetGroup(ec2, rds);

            List<String> created = rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER)
                    .engine("aurora-postgresql").masterUsername("dbadmin").masterUserPassword("password123")
                    .dbSubnetGroupName(GROUP)).dbCluster().availabilityZones();

            assertEquals(List.of("us-east-1a", "us-east-1b", "us-east-1c"), created);
            assertEquals(created, zones(rds, CLUSTER));
        }
    }

    @Test
    void theRequestedZonesAreKeptAndTheWriterIsPlacedInOne() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            subnetGroup(ec2, rds);

            cluster(rds, "us-east-1b");
            rds.createDBInstance(request -> request.dbInstanceIdentifier(MEMBER).dbClusterIdentifier(CLUSTER)
                    .engine("aurora-postgresql").dbInstanceClass("db.r5.large"));

            assertEquals(List.of("us-east-1b", "us-east-1a", "us-east-1c"), zones(rds, CLUSTER));
            assertEquals("us-east-1b", rds.describeDBInstances(request -> request.dbInstanceIdentifier(MEMBER))
                    .dbInstances().getFirst().availabilityZone());
        }
    }

    @Test
    void aZoneOutsideTheSubnetGroupIsRefused() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            subnetGroup(ec2, rds);

            assertAwsError("InvalidVPCNetworkStateFault", 400, () -> cluster(rds, "us-east-1a", "us-east-1c"));
            RdsException refused = assertThrows(RdsException.class, () -> cluster(rds, "us-east-1c"));
            assertEquals("Availability zone '[us-east-1c]' is unavailable in this region, please choose another"
                    + " zone set.", refused.awsErrorDetails().errorMessage());
            assertThrows(DbClusterNotFoundException.class,
                    () -> rds.describeDBClusters(request -> request.dbClusterIdentifier(CLUSTER)));
        }
    }

    @Test
    void aSnapshotKeepsTheZonesAndARestoreNamingNoneTakesItsSubnetGroups() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            subnetGroup(ec2, rds);
            cluster(rds, "us-east-1b", "us-east-1a");

            List<String> snapshotZones = rds.createDBClusterSnapshot(request -> request
                    .dbClusterIdentifier(CLUSTER).dbClusterSnapshotIdentifier(SNAPSHOT))
                    .dbClusterSnapshot().availabilityZones();
            List<String> restored = rds.restoreDBClusterFromSnapshot(request -> request
                    .dbClusterIdentifier(RESTORED.get(0)).snapshotIdentifier(SNAPSHOT)
                    .engine("aurora-postgresql").dbSubnetGroupName(GROUP))
                    .dbCluster().availabilityZones();

            assertEquals(List.of("us-east-1b", "us-east-1a", "us-east-1c"), snapshotZones);
            assertEquals(List.of("us-east-1a", "us-east-1b", "us-east-1c"), restored);
        }
    }

    @Test
    void aRestoreFromSnapshotKeepsTheZonesItNames() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            subnetGroup(ec2, rds);
            cluster(rds, "us-east-1a", "us-east-1b");
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier(CLUSTER)
                    .dbClusterSnapshotIdentifier(SNAPSHOT));

            List<String> restored = rds.restoreDBClusterFromSnapshot(request -> request
                    .dbClusterIdentifier(RESTORED.get(0)).snapshotIdentifier(SNAPSHOT)
                    .engine("aurora-postgresql").dbSubnetGroupName(GROUP).availabilityZones("us-east-1b"))
                    .dbCluster().availabilityZones();

            assertEquals(List.of("us-east-1b", "us-east-1a", "us-east-1c"), restored);
            assertEquals(restored, zones(rds, RESTORED.get(0)));
        }
    }

    @Test
    void aRestoreFromSnapshotAcceptsAZoneOutsideItsSubnetGroup() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            subnetGroup(ec2, rds);
            cluster(rds, "us-east-1a");
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier(CLUSTER)
                    .dbClusterSnapshotIdentifier(SNAPSHOT));

            List<String> restored = rds.restoreDBClusterFromSnapshot(request -> request
                    .dbClusterIdentifier(RESTORED.get(0)).snapshotIdentifier(SNAPSHOT)
                    .engine("aurora-postgresql").dbSubnetGroupName(GROUP).availabilityZones("us-east-1c"))
                    .dbCluster().availabilityZones();

            assertEquals(List.of("us-east-1c", "us-east-1a", "us-east-1b"), restored);
        }
    }

    @Test
    void aRestoreFromSnapshotRefusesAZoneTheRegionDoesNotHave() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            subnetGroup(ec2, rds);
            cluster(rds, "us-east-1a");
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier(CLUSTER)
                    .dbClusterSnapshotIdentifier(SNAPSHOT));

            InsufficientStorageClusterCapacityException refused = assertThrows(
                    InsufficientStorageClusterCapacityException.class,
                    () -> rds.restoreDBClusterFromSnapshot(request -> request
                            .dbClusterIdentifier(RESTORED.get(0)).snapshotIdentifier(SNAPSHOT)
                            .engine("aurora-postgresql").dbSubnetGroupName(GROUP).availabilityZones("eu-west-1a")));

            assertEquals("Could not find any valid AZ combination for cluster",
                    refused.awsErrorDetails().errorMessage());
            assertThrows(DbClusterNotFoundException.class,
                    () -> rds.describeDBClusters(request -> request.dbClusterIdentifier(RESTORED.get(0))));
        }
    }

    @Test
    void aPointInTimeRestoreTakesItsSubnetGroupsZones() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            subnetGroup(ec2, rds);
            cluster(rds, "us-east-1b");

            List<String> restored = rds.restoreDBClusterToPointInTime(request -> request
                    .dbClusterIdentifier(RESTORED.get(1)).sourceDBClusterIdentifier(CLUSTER)
                    .useLatestRestorableTime(true).dbSubnetGroupName(GROUP))
                    .dbCluster().availabilityZones();

            assertEquals(List.of("us-east-1a", "us-east-1b", "us-east-1c"), restored);
        }
    }

    private static void subnetGroup(Ec2Client ec2, RdsClient rds) {
        String vpcId = ec2.createVpc(request -> request.cidrBlock("10.62.0.0/16")).vpc().vpcId();
        List<String> subnetIds = List.of(subnet(ec2, vpcId, "10.62.1.0/24", "us-east-1a"),
                subnet(ec2, vpcId, "10.62.2.0/24", "us-east-1b"));
        rds.createDBSubnetGroup(request -> request.dbSubnetGroupName(GROUP).dbSubnetGroupDescription(GROUP)
                .subnetIds(subnetIds));
    }

    private static String subnet(Ec2Client ec2, String vpcId, String cidr, String zone) {
        return ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock(cidr).availabilityZone(zone))
                .subnet().subnetId();
    }

    private static void cluster(RdsClient rds, String... zones) {
        rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER).engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserPassword("password123").dbSubnetGroupName(GROUP)
                .availabilityZones(zones));
    }

    private static List<String> zones(RdsClient rds, String id) {
        return rds.describeDBClusters(request -> request.dbClusterIdentifier(id))
                .dbClusters().getFirst().availabilityZones();
    }
}
