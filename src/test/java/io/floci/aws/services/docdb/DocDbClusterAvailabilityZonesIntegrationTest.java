package io.floci.aws.services.docdb;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.docdb.DocDbClient;
import software.amazon.awssdk.services.docdb.model.DBCluster;
import software.amazon.awssdk.services.docdb.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.docdb.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.docdb.model.DocDbException;
import software.amazon.awssdk.services.rds.RdsClient;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.RdsRequests.rds;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code DBCluster.AvailabilityZones} through the DocumentDB SDK, as a live account answers: always the
 * region's zones, with the zones a request names only checked against the region and the subnet group.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class DocDbClusterAvailabilityZonesIntegrationTest {

    private static final List<String> REGION_ZONES = List.of("us-east-1a", "us-east-1b", "us-east-1c");

    @Inject
    Ec2Service ec2Service;

    private DocDbClient client;

    @BeforeEach
    void setUp() {
        client = client(Region.US_EAST_1);
    }

    private static DocDbClient client(Region region) {
        return DocDbClient.builder()
                .endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(region)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    @AfterEach
    void cleanUp() {
        for (String id : List.of("az-named-1", "az-named-2", "az-eu-1")) {
            rds("DeleteDBInstance").formParam("DBInstanceIdentifier", id).when().post("/");
        }
        try (DocDbClient eu = client(Region.EU_WEST_1)) {
            try {
                eu.deleteDBInstance(r -> r.dbInstanceIdentifier("az-eu-1"));
            } catch (DbInstanceNotFoundException expected) {
                // Only the test that creates it leaves an instance behind.
            }
            try {
                eu.deleteDBCluster(r -> r.dbClusterIdentifier("az-eu").skipFinalSnapshot(true));
            } catch (DbClusterNotFoundException expected) {
                // Only the test that creates it leaves a cluster behind.
            }
        }
        for (String id : List.of("az-default", "az-named", "az-subnets", "az-restored")) {
            rds("DeleteDBCluster").formParam("DBClusterIdentifier", id).formParam("SkipFinalSnapshot", "true")
                    .when().post("/");
        }
        rds("DeleteDBClusterSnapshot").formParam("DBClusterSnapshotIdentifier", "az-snap").when().post("/");
        rds("DeleteDBSubnetGroup").formParam("DBSubnetGroupName", "az-subnets").when().post("/");
        client.close();
    }

    @Test
    void aClusterThatNamesNoZonesReportsEveryZoneOfTheRegion() {
        DBCluster created = create("az-default", List.of());

        assertEquals(REGION_ZONES, created.availabilityZones());
        assertEquals(REGION_ZONES, describe("az-default").availabilityZones());
    }

    @Test
    void namedZonesAreCheckedButTheRegionsAreReportedAsAreTheSnapshotsAndTheRestores() {
        DBCluster created = create("az-named", List.of("us-east-1c", "us-east-1a"));

        assertEquals(REGION_ZONES, created.availabilityZones());
        assertEquals(REGION_ZONES, describe("az-named").availabilityZones());

        client.createDBClusterSnapshot(r -> r.dbClusterIdentifier("az-named").dbClusterSnapshotIdentifier("az-snap"));
        assertEquals(REGION_ZONES, client.describeDBClusterSnapshots(r -> r.dbClusterSnapshotIdentifier("az-snap"))
                .dbClusterSnapshots().getFirst().availabilityZones());

        client.restoreDBClusterFromSnapshot(r -> r.dbClusterIdentifier("az-restored")
                .snapshotIdentifier("az-snap").engine("docdb").availabilityZones("us-east-1b"));
        assertEquals(REGION_ZONES, describe("az-restored").availabilityZones());
    }

    @Test
    void aClusterInASubnetGroupOfTwoZonesReportsTheRegionsAndIsRefusedAZoneOutsideIt() {
        String vpcId = ec2Service.createVpc("us-east-1", "10.42.0.0/16", false).getVpcId();
        String first = ec2Service.createSubnet("us-east-1", vpcId, "10.42.1.0/24", "us-east-1b").getSubnetId();
        String second = ec2Service.createSubnet("us-east-1", vpcId, "10.42.2.0/24", "us-east-1c").getSubnetId();
        rds("CreateDBSubnetGroup")
                .formParam("DBSubnetGroupName", "az-subnets")
                .formParam("DBSubnetGroupDescription", "docdb zones")
                .formParam("SubnetIds.SubnetIdentifier.1", first)
                .formParam("SubnetIds.SubnetIdentifier.2", second)
                .when().post("/").then().statusCode(200);

        DocDbException outside = assertThrows(DocDbException.class, () -> client.createDBCluster(r -> r
                .dbClusterIdentifier("az-subnets").engine("docdb").masterUsername("u")
                .masterUserPassword("secret99password").dbSubnetGroupName("az-subnets")
                .availabilityZones("us-east-1a")));
        assertEquals("InvalidVPCNetworkStateFault", outside.awsErrorDetails().errorCode());

        client.createDBCluster(r -> r.dbClusterIdentifier("az-subnets").engine("docdb")
                .masterUsername("u").masterUserPassword("secret99password").dbSubnetGroupName("az-subnets"));
        assertEquals(REGION_ZONES, describe("az-subnets").availabilityZones());
    }

    @Test
    void aZoneOutsideTheRegionIsRefused() {
        DocDbException e = assertThrows(DocDbException.class, () -> create("az-default", List.of("eu-west-1a")));

        assertEquals("InvalidVPCNetworkStateFault", e.awsErrorDetails().errorCode());
        assertEquals(400, e.statusCode());
    }

    @Test
    void theRdsEndpointReportsTheSameZones() {
        create("az-named", List.of("us-east-1b", "us-east-1a"));

        try (RdsClient rdsClient = rdsClient("us-east-1", "test")) {
            assertEquals(REGION_ZONES, rdsClient.describeDBClusters(r -> r.dbClusterIdentifier("az-named"))
                    .dbClusters().getFirst().availabilityZones());
            assertEquals(REGION_ZONES, rdsClient.describeDBClusters().dbClusters().stream()
                    .filter(c -> c.dbClusterIdentifier().equals("az-named")).findFirst().orElseThrow()
                    .availabilityZones());
        }
    }

    @Test
    void modifyLeavesTheZonesAlone() {
        create("az-named", List.of("us-east-1b"));

        client.modifyDBCluster(r -> r.dbClusterIdentifier("az-named").backupRetentionPeriod(3));

        assertEquals(REGION_ZONES, describe("az-named").availabilityZones());
    }

    @Test
    void anInstanceReportsTheZoneItWasCreatedInAndIsRefusedOneTheClusterDoesNotHave() {
        create("az-named", List.of("us-east-1b", "us-east-1c"));

        client.createDBInstance(r -> r.dbInstanceIdentifier("az-named-1").dbClusterIdentifier("az-named")
                .engine("docdb").dbInstanceClass("db.r5.large").availabilityZone("us-east-1c"));

        assertEquals("us-east-1c", client.describeDBInstances(r -> r.dbInstanceIdentifier("az-named-1"))
                .dbInstances().getFirst().availabilityZone());

        DocDbException foreign = assertThrows(DocDbException.class, () -> client.createDBInstance(r -> r
                .dbInstanceIdentifier("az-named-2").dbClusterIdentifier("az-named").engine("docdb")
                .dbInstanceClass("db.r5.large").availabilityZone("eu-west-1a")));
        assertEquals("InvalidParameterCombination", foreign.awsErrorDetails().errorCode());
    }

    @Test
    void anInstanceInAnotherRegionReportsThatRegionsZone() {
        try (DocDbClient eu = client(Region.EU_WEST_1)) {
            eu.createDBCluster(r -> r.dbClusterIdentifier("az-eu").engine("docdb")
                    .masterUsername("u").masterUserPassword("secret99password"));
            eu.createDBInstance(r -> r.dbInstanceIdentifier("az-eu-1").dbClusterIdentifier("az-eu")
                    .engine("docdb").dbInstanceClass("db.r5.large").availabilityZone("eu-west-1a"));

            assertEquals("eu-west-1a", eu.describeDBInstances(r -> r.dbInstanceIdentifier("az-eu-1"))
                    .dbInstances().getFirst().availabilityZone());
            assertEquals(List.of("eu-west-1a", "eu-west-1b", "eu-west-1c"),
                    eu.describeDBClusters(r -> r.dbClusterIdentifier("az-eu")).dbClusters().getFirst()
                            .availabilityZones());
        }
    }

    private DBCluster create(String id, List<String> zones) {
        return client.createDBCluster(r -> r.dbClusterIdentifier(id).engine("docdb").masterUsername("u")
                .masterUserPassword("secret99password").availabilityZones(zones.isEmpty() ? null : zones))
                .dbCluster();
    }

    private DBCluster describe(String id) {
        return client.describeDBClusters(r -> r.dbClusterIdentifier(id)).dbClusters().getFirst();
    }
}
