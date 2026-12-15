package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.services.docdb.DocDbClient;
import software.amazon.awssdk.services.docdb.model.DBCluster;
import software.amazon.awssdk.services.docdb.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.docdb.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.docdb.model.DocDbException;
import software.amazon.awssdk.services.rds.RdsClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("DocumentDB cluster and instance AvailabilityZones")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DocDbAvailabilityZonesTest {

    private static final String REGION = TestFixtures.region().id();
    private static final List<String> REQUESTED = List.of(REGION + "c", REGION + "a");
    private static final List<String> REGION_ZONES = List.of(REGION + "a", REGION + "b", REGION + "c");
    private static final String CLUSTER_ID = TestFixtures.uniqueName("docdb-az");
    private static final String INSTANCE_ID = TestFixtures.uniqueName("docdb-az-inst");

    private static DocDbClient docdb;
    private static RdsClient rds;

    @BeforeAll
    static void setup() {
        docdb = TestFixtures.docDbClient();
        rds = TestFixtures.rdsClient();
    }

    @AfterAll
    static void cleanup() {
        if (docdb == null) {
            return;
        }
        try {
            try {
                docdb.deleteDBInstance(r -> r.dbInstanceIdentifier(INSTANCE_ID));
            } catch (DbInstanceNotFoundException expected) {
                // Not there when the test that creates it failed first; nothing is left to remove.
            }
            try {
                docdb.deleteDBCluster(r -> r.dbClusterIdentifier(CLUSTER_ID).skipFinalSnapshot(true));
            } catch (DbClusterNotFoundException expected) {
                // Not there when the create test failed first; nothing is left to remove.
            }
        } finally {
            docdb.close();
            rds.close();
        }
    }

    @Test
    @Order(1)
    @DisplayName("CreateDBCluster reports the region's zones whatever zones it names")
    void createReportsRegionZones() {
        DBCluster cluster = docdb.createDBCluster(r -> r.dbClusterIdentifier(CLUSTER_ID).engine("docdb")
                .masterUsername("docdbadmin").masterUserPassword("secret99password")
                .availabilityZones(REQUESTED)).dbCluster();

        assertThat(cluster.availabilityZones()).containsExactlyElementsOf(REGION_ZONES);
    }

    @Test
    @Order(2)
    @DisplayName("DescribeDBClusters returns the zones on the DocumentDB and RDS clients alike")
    void describeReturnsZonesOnBothClients() {
        assertThat(docdb.describeDBClusters(r -> r.dbClusterIdentifier(CLUSTER_ID)).dbClusters().get(0)
                .availabilityZones()).containsExactlyElementsOf(REGION_ZONES);
        assertThat(rds.describeDBClusters(r -> r.dbClusterIdentifier(CLUSTER_ID)).dbClusters().get(0)
                .availabilityZones()).containsExactlyElementsOf(REGION_ZONES);
    }

    @Test
    @Order(3)
    @DisplayName("ModifyDBCluster leaves the zones unchanged")
    void modifyLeavesZones() {
        DBCluster modified = docdb.modifyDBCluster(r -> r.dbClusterIdentifier(CLUSTER_ID)
                .backupRetentionPeriod(3)).dbCluster();

        assertThat(modified.availabilityZones()).containsExactlyElementsOf(REGION_ZONES);
    }

    @Test
    @Order(4)
    @DisplayName("CreateDBInstance keeps the zone it names")
    void instanceKeepsNamedZone() {
        String zone = REGION + "a";
        docdb.createDBInstance(r -> r.dbInstanceIdentifier(INSTANCE_ID).dbClusterIdentifier(CLUSTER_ID)
                .engine("docdb").dbInstanceClass("db.r5.large").availabilityZone(zone));

        assertThat(docdb.describeDBInstances(r -> r.dbInstanceIdentifier(INSTANCE_ID)).dbInstances().get(0)
                .availabilityZone()).isEqualTo(zone);
    }

    @Test
    @Order(5)
    @DisplayName("CreateDBInstance refuses a zone the cluster does not have")
    void instanceForeignZoneRefused() {
        String foreign = REGION.equals("eu-west-1") ? "us-east-1a" : "eu-west-1a";

        assertThatThrownBy(() -> docdb.createDBInstance(r -> r.dbInstanceIdentifier(INSTANCE_ID + "-x")
                .dbClusterIdentifier(CLUSTER_ID).engine("docdb").dbInstanceClass("db.r5.large")
                .availabilityZone(foreign)))
                .isInstanceOf(DocDbException.class)
                .satisfies(e -> assertThat(((DocDbException) e).awsErrorDetails().errorCode())
                        .isEqualTo("InvalidParameterCombination"));
    }

    @Test
    @Order(6)
    @DisplayName("CreateDBCluster refuses a zone of another region")
    void foreignZoneRefused() {
        String foreign = REGION.equals("eu-west-1") ? "us-east-1a" : "eu-west-1a";

        assertThatThrownBy(() -> docdb.createDBCluster(r -> r.dbClusterIdentifier(CLUSTER_ID + "-x")
                .engine("docdb").masterUsername("docdbadmin").masterUserPassword("secret99password")
                .availabilityZones(foreign)))
                .isInstanceOf(DocDbException.class)
                .satisfies(e -> assertThat(((DocDbException) e).awsErrorDetails().errorCode())
                        .isEqualTo("InvalidVPCNetworkStateFault"));
    }
}
