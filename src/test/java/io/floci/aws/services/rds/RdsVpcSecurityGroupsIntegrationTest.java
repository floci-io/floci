package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.Ec2Requests.defaultSecurityGroupId;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static io.floci.aws.testing.RdsRequests.vpcSecurityGroupIds;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The VPC security groups of a DB instance, checked through the AWS SDK against a VPC, subnets and
 * groups that EC2 made: {@code CreateDBInstance} and {@code ModifyDBInstance} refuse a group that
 * does not exist or sits in another VPC than the instance's DB subnet group, and keep nothing of the
 * refused request. An instance that names no groups, or moves to another VPC without naming any, gets
 * its VPC's default security group, and an Aurora member, which keeps none, reports it.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsVpcSecurityGroupsIntegrationTest {

    private static final String ACCOUNT = "246813579024";
    private static final String INSTANCE = "vpc-groups-db";
    private static final String CLUSTER = "vpc-groups-cluster";
    private static final String MEMBER = "vpc-groups-member";

    @Test
    void anInstancesGroupsMustExistAndSitInItsVpc() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            String vpcId = ec2.createVpc(request -> request.cidrBlock("10.41.0.0/16")).vpc().vpcId();
            String group = group(ec2, vpcId, "app");
            String otherVpcId = ec2.createVpc(request -> request.cidrBlock("10.42.0.0/16")).vpc().vpcId();
            String otherVpcGroup = group(ec2, otherVpcId, "elsewhere");
            subnetGroup(ec2, rds, "vpc-groups-subnets", vpcId, "10.41");
            subnetGroup(ec2, rds, "vpc-groups-elsewhere", otherVpcId, "10.42");

            AwsServiceException otherVpc = assertAwsError("InvalidParameterCombination", 400,
                    () -> create(rds, List.of(otherVpcGroup)));
            assertEquals("The DB instance and EC2 security group are in different VPCs. The DB instance is in "
                    + vpcId + " and the EC2 security group is in " + otherVpcId, otherVpc.awsErrorDetails().errorMessage());
            assertEquals("Invalid security group , groupId= sg-0123456789abcdef0, groupName=.",
                    assertAwsError("InvalidParameterValue", 400, () -> create(rds, List.of("sg-0123456789abcdef0")))
                            .awsErrorDetails().errorMessage());
            assertThrows(DbInstanceNotFoundException.class,
                    () -> rds.describeDBInstances(request -> request.dbInstanceIdentifier(INSTANCE)));

            // An instance that names no groups gets its VPC's default group.
            create(rds, List.of());
            assertEquals(vpcId, rds.describeDBInstances(request -> request.dbInstanceIdentifier(INSTANCE))
                    .dbInstances().getFirst().dbSubnetGroup().vpcId());
            List<String> defaultGroup = List.of(defaultSecurityGroupId(ec2, vpcId));
            assertEquals(defaultGroup, vpcSecurityGroupIds(rds, INSTANCE));

            assertAwsError("InvalidParameterCombination", 400, () -> rds.modifyDBInstance(request -> request
                    .dbInstanceIdentifier(INSTANCE).vpcSecurityGroupIds(otherVpcGroup)));
            assertEquals(defaultGroup, vpcSecurityGroupIds(rds, INSTANCE));

            rds.modifyDBInstance(request -> request.dbInstanceIdentifier(INSTANCE).vpcSecurityGroupIds(group));
            assertEquals(List.of(group), vpcSecurityGroupIds(rds, INSTANCE));

            // An Aurora member's groups are its cluster's, so it keeps none and reports its VPC's default group.
            rds.createDBCluster(request -> request.dbClusterIdentifier(CLUSTER).engine("aurora-postgresql")
                    .masterUsername("dbadmin").masterUserPassword("password123")
                    .dbSubnetGroupName("vpc-groups-subnets"));
            rds.createDBInstance(request -> request.dbInstanceIdentifier(MEMBER).dbClusterIdentifier(CLUSTER)
                    .engine("aurora-postgresql").dbInstanceClass("db.r5.large"));
            assertEquals(defaultGroup, vpcSecurityGroupIds(rds, MEMBER));

            // Its groups cannot follow it to another VPC, so a move that names none gets that VPC's default group.
            rds.modifyDBInstance(request -> request.dbInstanceIdentifier(INSTANCE)
                    .dbSubnetGroupName("vpc-groups-elsewhere"));
            assertEquals(List.of(defaultSecurityGroupId(ec2, otherVpcId)), vpcSecurityGroupIds(rds, INSTANCE));
        }
    }

    @Test
    void multiAzMoveRefusesOneZoneWithoutApplyingOtherSettings() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            String vpc = ec2.createVpc(request -> request.cidrBlock("10.43.0.0/16")).vpc().vpcId();
            String a = subnet(ec2, vpc, "10.43.1.0/24", "us-east-1a");
            String b = subnet(ec2, vpc, "10.43.2.0/24", "us-east-1b");
            String both = "placement-two-zones";
            String one = "placement-one-zone";
            String id = "placement-multi-az";
            try {
                rds.createDBSubnetGroup(request -> request.dbSubnetGroupName(both)
                        .dbSubnetGroupDescription(both).subnetIds(a, b));
                rds.createDBSubnetGroup(request -> request.dbSubnetGroupName(one)
                        .dbSubnetGroupDescription(one).subnetIds(a));
                rds.createDBInstance(request -> request.dbInstanceIdentifier(id).engine("postgres")
                        .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("dbadmin")
                        .masterUserPassword("password123").dbSubnetGroupName(both).multiAZ(true));
                String standby = rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().secondaryAvailabilityZone();

                assertAwsError("InvalidVPCNetworkStateFault", 400, () -> rds.modifyDBInstance(request -> request
                        .dbInstanceIdentifier(id).dbSubnetGroupName(one).enableIAMDatabaseAuthentication(true)));

                assertEquals(both, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().dbSubnetGroup().dbSubnetGroupName());
                assertEquals(false, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().iamDatabaseAuthenticationEnabled());
                assertEquals(standby, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().secondaryAvailabilityZone());
                rds.modifyDBInstance(request -> request.dbInstanceIdentifier(id).dbSubnetGroupName(both)
                        .enableIAMDatabaseAuthentication(true));
                assertEquals(true, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().iamDatabaseAuthenticationEnabled());
            } finally {
                rds.deleteDBInstance(request -> request.dbInstanceIdentifier(id).skipFinalSnapshot(true));
                rds.deleteDBSubnetGroup(request -> request.dbSubnetGroupName(one));
                rds.deleteDBSubnetGroup(request -> request.dbSubnetGroupName(both));
                ec2.deleteSubnet(request -> request.subnetId(b));
                ec2.deleteSubnet(request -> request.subnetId(a));
                ec2.deleteVpc(request -> request.vpcId(vpc));
            }
        }
    }

    @Test
    void singleAzMoveRefusesMissingPrimaryWithoutApplyingOtherSettings() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            String vpc = ec2.createVpc(request -> request.cidrBlock("10.45.0.0/16")).vpc().vpcId();
            String a = subnet(ec2, vpc, "10.45.1.0/24", "us-east-1a");
            String b = subnet(ec2, vpc, "10.45.2.0/24", "us-east-1b");
            String both = "single-placement-two-zones";
            String one = "single-placement-other-zone";
            String id = "placement-single-az";
            try {
                rds.createDBSubnetGroup(request -> request.dbSubnetGroupName(both)
                        .dbSubnetGroupDescription(both).subnetIds(a, b));
                rds.createDBInstance(request -> request.dbInstanceIdentifier(id).engine("postgres")
                        .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("dbadmin")
                        .masterUserPassword("password123").dbSubnetGroupName(both).multiAZ(false));
                DBInstance before = rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst();
                String standby = before.secondaryAvailabilityZone();
                String otherSubnet = "us-east-1a".equals(before.availabilityZone()) ? b : a;
                rds.createDBSubnetGroup(request -> request.dbSubnetGroupName(one)
                        .dbSubnetGroupDescription(one).subnetIds(otherSubnet));

                assertAwsError("InvalidVPCNetworkStateFault", 400, () -> rds.modifyDBInstance(request -> request
                        .dbInstanceIdentifier(id).dbSubnetGroupName(one).enableIAMDatabaseAuthentication(true)));

                assertEquals(both, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().dbSubnetGroup().dbSubnetGroupName());
                assertEquals(false, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().iamDatabaseAuthenticationEnabled());
                assertEquals(standby, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().secondaryAvailabilityZone());
                rds.modifyDBInstance(request -> request.dbInstanceIdentifier(id).dbSubnetGroupName(both)
                        .enableIAMDatabaseAuthentication(true));
                assertEquals(true, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().iamDatabaseAuthenticationEnabled());
            } finally {
                rds.deleteDBInstance(request -> request.dbInstanceIdentifier(id).skipFinalSnapshot(true));
                rds.deleteDBSubnetGroup(request -> request.dbSubnetGroupName(one));
                rds.deleteDBSubnetGroup(request -> request.dbSubnetGroupName(both));
                ec2.deleteSubnet(request -> request.subnetId(b));
                ec2.deleteSubnet(request -> request.subnetId(a));
                ec2.deleteVpc(request -> request.vpcId(vpc));
            }
        }
    }

    @Test
    void subnetGroupCannotRemoveAnOccupiedStandbyZone() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             RdsClient rds = rdsClient("us-east-1", ACCOUNT)) {
            String vpc = ec2.createVpc(request -> request.cidrBlock("10.44.0.0/16")).vpc().vpcId();
            String a = subnet(ec2, vpc, "10.44.1.0/24", "us-east-1a");
            String b = subnet(ec2, vpc, "10.44.2.0/24", "us-east-1b");
            String c = subnet(ec2, vpc, "10.44.3.0/24", "us-east-1c");
            String name = "occupied-standby-group";
            String id = "occupied-standby-db";
            try {
                rds.createDBSubnetGroup(request -> request.dbSubnetGroupName(name)
                        .dbSubnetGroupDescription(name).subnetIds(a, b, c));
                rds.createDBInstance(request -> request.dbInstanceIdentifier(id).engine("postgres")
                        .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("dbadmin")
                        .masterUserPassword("password123").dbSubnetGroupName(name).multiAZ(true));
                DBInstance before = rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst();
                String standby = before.secondaryAvailabilityZone();
                Map<String, String> idsByZone = Map.of("us-east-1a", a, "us-east-1b", b, "us-east-1c", c);
                List<String> withoutStandby = idsByZone.entrySet().stream()
                        .filter(entry -> !entry.getKey().equals(standby)).map(Map.Entry::getValue).toList();
                assertEquals(2, withoutStandby.size());

                assertAwsError("SubnetAlreadyInUse", 400, () -> rds.modifyDBSubnetGroup(request -> request
                        .dbSubnetGroupName(name).subnetIds(withoutStandby)));

                assertEquals(3, rds.describeDBSubnetGroups(request -> request.dbSubnetGroupName(name))
                        .dbSubnetGroups().getFirst().subnets().size());
                assertEquals(standby, rds.describeDBInstances(request -> request.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().secondaryAvailabilityZone());
                rds.modifyDBSubnetGroup(request -> request.dbSubnetGroupName(name)
                        .subnetIds(idsByZone.get(before.availabilityZone()), idsByZone.get(standby)));
                assertEquals(2, rds.describeDBSubnetGroups(request -> request.dbSubnetGroupName(name))
                        .dbSubnetGroups().getFirst().subnets().size());
            } finally {
                rds.deleteDBInstance(request -> request.dbInstanceIdentifier(id).skipFinalSnapshot(true));
                rds.deleteDBSubnetGroup(request -> request.dbSubnetGroupName(name));
                ec2.deleteSubnet(request -> request.subnetId(c));
                ec2.deleteSubnet(request -> request.subnetId(b));
                ec2.deleteSubnet(request -> request.subnetId(a));
                ec2.deleteVpc(request -> request.vpcId(vpc));
            }
        }
    }

    /** DB subnet group {@code name} over two new subnets of {@code vpcId}, {@code prefix}.1.0/24 and .2.0/24. */
    private static void subnetGroup(Ec2Client ec2, RdsClient rds, String name, String vpcId, String prefix) {
        List<String> subnetIds = List.of(subnet(ec2, vpcId, prefix + ".1.0/24", "us-east-1a"),
                subnet(ec2, vpcId, prefix + ".2.0/24", "us-east-1b"));
        rds.createDBSubnetGroup(request -> request.dbSubnetGroupName(name).dbSubnetGroupDescription(name)
                .subnetIds(subnetIds));
    }

    private static String subnet(Ec2Client ec2, String vpcId, String cidr, String zone) {
        return ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock(cidr).availabilityZone(zone))
                .subnet().subnetId();
    }

    private static String group(Ec2Client ec2, String vpcId, String name) {
        return ec2.createSecurityGroup(request -> request.vpcId(vpcId).groupName(name).description(name)).groupId();
    }

    /** Creates the instance on DB subnet group vpc-groups-subnets, naming {@code groups} when there are any. */
    private static void create(RdsClient rds, List<String> groups) {
        rds.createDBInstance(request -> {
            request.dbInstanceIdentifier(INSTANCE).engine("postgres").dbInstanceClass("db.t3.micro")
                    .allocatedStorage(20).masterUsername("dbadmin").masterUserPassword("password123")
                    .dbSubnetGroupName("vpc-groups-subnets");
            if (!groups.isEmpty()) {
                request.vpcSecurityGroupIds(groups);
            }
        });
    }
}
