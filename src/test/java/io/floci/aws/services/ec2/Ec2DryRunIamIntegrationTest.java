package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AttributeValue;
import software.amazon.awssdk.services.ec2.model.ConnectivityType;
import software.amazon.awssdk.services.ec2.model.DomainType;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.Volume;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A dry run checks the caller's permission and changes nothing else: under IAM enforcement a caller the
 * policy does not allow gets UnauthorizedOperation for a dry run, as for the real call, and one it allows
 * gets DryRunOperation, with nothing created, deleted, terminated, authorized or released either way.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2DryRunIamIntegrationTest {

    private static final String ZONE = "us-east-1a";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aCallerWithoutPermissionCannotUseAVolumeDryRunToGetPastIt() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "volume-dryrun-denied-");
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String volumeId = admin.createVolume(r -> r.availabilityZone(ZONE).size(1)).volumeId();
            try {
                List<Volume> before = admin.describeVolumes().volumes();

                assertAwsError("UnauthorizedOperation", 403,
                        () -> caller.createVolume(r -> r.availabilityZone(ZONE).size(1).dryRun(true)));
                assertAwsError("UnauthorizedOperation", 403,
                        () -> caller.deleteVolume(r -> r.volumeId(volumeId).dryRun(true)));

                assertEquals(before, admin.describeVolumes().volumes());
            } finally {
                admin.deleteVolume(r -> r.volumeId(volumeId));
            }
        }
    }

    @Test
    void aVolumeDryRunNeedsTheCallersCurrentPermission() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Action":["ec2:CreateVolume","ec2:DeleteVolume"],"Resource":"*"
                }]}
                """;
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "volume-dryrun-allowed-", "volumes",
                        policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String volumeId = admin.createVolume(r -> r.availabilityZone(ZONE).size(1)).volumeId();
            try {
                List<Volume> before = admin.describeVolumes().volumes();

                assertAwsError("DryRunOperation", 412,
                        () -> caller.createVolume(r -> r.availabilityZone(ZONE).size(1).dryRun(true)));
                assertAwsError("DryRunOperation", 412, () -> caller.deleteVolume(r -> r.volumeId(volumeId).dryRun(true)));
                SignedIamUsers.iam(endpoint, "DeleteUserPolicy", Map.of("UserName", user.name(), "PolicyName", "volumes"))
                        .then().statusCode(200);
                assertAwsError("UnauthorizedOperation", 403,
                        () -> caller.deleteVolume(r -> r.volumeId(volumeId).dryRun(true)));

                assertEquals(before, admin.describeVolumes().volumes());
            } finally {
                admin.deleteVolume(r -> r.volumeId(volumeId));
            }
        }
    }

    @Test
    void aTerminateDryRunNeedsTheCallersCurrentPermission() throws Exception {
        assertAnInstanceDryRunNeedsTheCallersCurrentPermission("TerminateInstances",
                (caller, instanceId) -> caller.terminateInstances(r -> r.instanceIds(instanceId).dryRun(true)));
    }

    @Test
    void aModifyInstanceAttributeDryRunNeedsTheCallersCurrentPermission() throws Exception {
        assertAnInstanceDryRunNeedsTheCallersCurrentPermission("ModifyInstanceAttribute",
                (caller, instanceId) -> caller.modifyInstanceAttribute(r -> r.instanceId(instanceId)
                        .instanceType(AttributeValue.builder().value("t3.small").build()).dryRun(true)));
    }

    @Test
    void aDeleteVpcDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String vpcId = admin.createVpc(r -> r.cidrBlock("10.95.0.0/16")).vpc().vpcId();
            try {
                assertADryRunNeedsTheCallersCurrentPermission("DeleteVpc",
                        () -> admin.describeVpcs(r -> r.vpcIds(vpcId)).vpcs(),
                        caller -> caller.deleteVpc(r -> r.vpcId(vpcId).dryRun(true)));
            } finally {
                // There unless a dry run deleted it.
                if (!admin.describeVpcs(r -> r.filters(f -> f.name("vpc-id").values(vpcId))).vpcs().isEmpty()) {
                    admin.deleteVpc(r -> r.vpcId(vpcId));
                }
            }
        }
    }

    @Test
    void anAuthorizeSecurityGroupIngressDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String groupId = admin.createSecurityGroup(r -> r.groupName("dryrun-" + UUID.randomUUID())
                    .description("dry run")).groupId();
            try {
                assertADryRunNeedsTheCallersCurrentPermission("AuthorizeSecurityGroupIngress",
                        () -> admin.describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id")
                                .values(groupId))).securityGroupRules(),
                        caller -> caller.authorizeSecurityGroupIngress(r -> r.groupId(groupId).dryRun(true)
                                .ipPermissions(p -> p.ipProtocol("tcp").fromPort(22).toPort(22)
                                        .ipRanges(range -> range.cidrIp("10.0.0.0/8")))));
            } finally {
                admin.deleteSecurityGroup(r -> r.groupId(groupId));
            }
        }
    }

    @Test
    void aReleaseAddressDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String allocationId = admin.allocateAddress(r -> r.domain(DomainType.VPC)).allocationId();
            try {
                assertADryRunNeedsTheCallersCurrentPermission("ReleaseAddress",
                        () -> admin.describeAddresses(r -> r.allocationIds(allocationId)).addresses(),
                        caller -> caller.releaseAddress(r -> r.allocationId(allocationId).dryRun(true)));
            } finally {
                admin.releaseAddress(r -> r.allocationId(allocationId));
            }
        }
    }

    @Test
    void aDeleteNetworkInterfaceDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String vpcId = admin.createVpc(r -> r.cidrBlock("10.96.0.0/16")).vpc().vpcId();
            String subnetId = admin.createSubnet(r -> r.vpcId(vpcId).cidrBlock("10.96.1.0/24")).subnet().subnetId();
            String interfaceId = admin.createNetworkInterface(r -> r.subnetId(subnetId)).networkInterface()
                    .networkInterfaceId();
            try {
                assertADryRunNeedsTheCallersCurrentPermission("DeleteNetworkInterface",
                        () -> admin.describeNetworkInterfaces(r -> r.networkInterfaceIds(interfaceId))
                                .networkInterfaces(),
                        caller -> caller.deleteNetworkInterface(r -> r.networkInterfaceId(interfaceId).dryRun(true)));
            } finally {
                admin.deleteNetworkInterface(r -> r.networkInterfaceId(interfaceId));
                admin.deleteSubnet(r -> r.subnetId(subnetId));
                admin.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void aDeleteNatGatewayDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String vpcId = admin.createVpc(r -> r.cidrBlock("10.97.0.0/16")).vpc().vpcId();
            String subnetId = admin.createSubnet(r -> r.vpcId(vpcId).cidrBlock("10.97.1.0/24")).subnet().subnetId();
            String natGatewayId = admin.createNatGateway(r -> r.subnetId(subnetId)
                    .connectivityType(ConnectivityType.PRIVATE)).natGateway().natGatewayId();
            try {
                assertADryRunNeedsTheCallersCurrentPermission("DeleteNatGateway",
                        () -> admin.describeNatGateways(r -> r.natGatewayIds(natGatewayId)).natGateways(),
                        caller -> caller.deleteNatGateway(r -> r.natGatewayId(natGatewayId).dryRun(true)));
            } finally {
                admin.deleteNatGateway(r -> r.natGatewayId(natGatewayId));
                admin.deleteSubnet(r -> r.subnetId(subnetId));
                admin.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void aDeleteEgressOnlyInternetGatewayDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String vpcId = admin.createVpc(r -> r.cidrBlock("10.98.0.0/16")).vpc().vpcId();
            String gatewayId = admin.createEgressOnlyInternetGateway(r -> r.vpcId(vpcId))
                    .egressOnlyInternetGateway().egressOnlyInternetGatewayId();
            try {
                assertADryRunNeedsTheCallersCurrentPermission("DeleteEgressOnlyInternetGateway",
                        () -> admin.describeEgressOnlyInternetGateways(r -> r.egressOnlyInternetGatewayIds(gatewayId))
                                .egressOnlyInternetGateways(),
                        caller -> caller.deleteEgressOnlyInternetGateway(r -> r.egressOnlyInternetGatewayId(gatewayId)
                                .dryRun(true)));
            } finally {
                admin.deleteEgressOnlyInternetGateway(r -> r.egressOnlyInternetGatewayId(gatewayId));
                admin.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void aDeleteVpcEndpointsDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String vpcId = admin.createVpc(r -> r.cidrBlock("10.99.0.0/16")).vpc().vpcId();
            try {
                String endpointId = admin.createVpcEndpoint(r -> r.vpcId(vpcId)
                        .serviceName("com.amazonaws.us-east-1.s3")).vpcEndpoint().vpcEndpointId();
                try {
                    assertADryRunNeedsTheCallersCurrentPermission("DeleteVpcEndpoints",
                            () -> admin.describeVpcEndpoints(r -> r.vpcEndpointIds(endpointId)).vpcEndpoints(),
                            caller -> caller.deleteVpcEndpoints(r -> r.vpcEndpointIds(endpointId).dryRun(true)));
                } finally {
                    admin.deleteVpcEndpoints(r -> r.vpcEndpointIds(endpointId));
                }
            } finally {
                admin.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void aDeleteVpcPeeringConnectionDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String vpcId = admin.createVpc(r -> r.cidrBlock("10.100.0.0/16")).vpc().vpcId();
            try {
                String peerVpcId = admin.createVpc(r -> r.cidrBlock("10.101.0.0/16")).vpc().vpcId();
                try {
                    String peeringId = admin.createVpcPeeringConnection(r -> r.vpcId(vpcId).peerVpcId(peerVpcId))
                            .vpcPeeringConnection().vpcPeeringConnectionId();
                    try {
                        assertADryRunNeedsTheCallersCurrentPermission("DeleteVpcPeeringConnection",
                                () -> admin.describeVpcPeeringConnections(r -> r.vpcPeeringConnectionIds(peeringId))
                                        .vpcPeeringConnections(),
                                caller -> caller.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(peeringId)
                                        .dryRun(true)));
                    } finally {
                        admin.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(peeringId));
                    }
                } finally {
                    admin.deleteVpc(r -> r.vpcId(peerVpcId));
                }
            } finally {
                admin.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void aPrefixListDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String prefixListId = admin.createManagedPrefixList(r -> r.prefixListName("dry-run-iam-pl")
                    .maxEntries(5).addressFamily("IPv4")).prefixList().prefixListId();
            try {
                assertADryRunNeedsTheCallersCurrentPermission("DeleteManagedPrefixList",
                        () -> admin.describeManagedPrefixLists(r -> r.prefixListIds(prefixListId)).prefixLists(),
                        caller -> caller.deleteManagedPrefixList(r -> r.prefixListId(prefixListId).dryRun(true)));
            } finally {
                admin.deleteManagedPrefixList(r -> r.prefixListId(prefixListId));
            }
        }
    }

    @Test
    void aCapacityReservationDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String reservationId = admin.createCapacityReservation(r -> r.instanceType("t3.micro")
                    .instancePlatform("Linux/UNIX").instanceCount(1).availabilityZone(ZONE))
                    .capacityReservation().capacityReservationId();
            try {
                assertADryRunNeedsTheCallersCurrentPermission("CancelCapacityReservation",
                        () -> admin.describeCapacityReservations(r -> r.capacityReservationIds(reservationId))
                                .capacityReservations(),
                        caller -> caller.cancelCapacityReservation(
                                r -> r.capacityReservationId(reservationId).dryRun(true)));
            } finally {
                admin.cancelCapacityReservation(r -> r.capacityReservationId(reservationId));
            }
        }
    }

    /**
     * A caller the policy allows {@code action} gets DryRunOperation for {@code dryRun} on a running instance,
     * and UnauthorizedOperation once the policy is removed; the instance is unchanged either way.
     */
    private void assertAnInstanceDryRunNeedsTheCallersCurrentPermission(String action,
            BiConsumer<Ec2Client, String> dryRun) throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String instanceId = admin.runInstances(r -> r.imageId("ami-1234567890abcdef0")
                    .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)).instances().get(0).instanceId();
            try {
                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
                        .untilAsserted(() -> assertEquals("running", instance(admin, instanceId).state().nameAsString()));

                assertADryRunNeedsTheCallersCurrentPermission(action, () -> instance(admin, instanceId),
                        caller -> dryRun.accept(caller, instanceId));
            } finally {
                admin.terminateInstances(r -> r.instanceIds(instanceId));
            }
        }
    }

    @Test
    void aKeyPairDryRunNeedsTheCallersCurrentPermission() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String name = "dry-run-iam-key";
            admin.createKeyPair(r -> r.keyName(name));
            try {
                assertADryRunNeedsTheCallersCurrentPermission("DeleteKeyPair",
                        () -> admin.describeKeyPairs(r -> r.keyNames(name)).keyPairs(),
                        caller -> caller.deleteKeyPair(r -> r.keyName(name).dryRun(true)));
            } finally {
                admin.deleteKeyPair(r -> r.keyName(name));
            }
        }
    }

    /**
     * A caller the policy allows {@code action} gets DryRunOperation for {@code dryRun}, and UnauthorizedOperation
     * once the policy is removed; {@code state} reads the same before and after.
     */
    private void assertADryRunNeedsTheCallersCurrentPermission(String action, Supplier<?> state,
            Consumer<Ec2Client> dryRun) throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Action":"ec2:%s","Resource":"*"
                }]}
                """.formatted(action);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint,
                        "dryrun-" + action.toLowerCase(Locale.ROOT) + "-", "dryrun", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            Object before = state.get();

            assertAwsError("DryRunOperation", 412, () -> dryRun.accept(caller));
            SignedIamUsers.iam(endpoint, "DeleteUserPolicy", Map.of("UserName", user.name(), "PolicyName", "dryrun"))
                    .then().statusCode(200);
            assertAwsError("UnauthorizedOperation", 403, () -> dryRun.accept(caller));

            assertEquals(before, state.get());
        }
    }

    private static Instance instance(Ec2Client client, String instanceId) {
        return client.describeInstances(r -> r.instanceIds(instanceId)).reservations().get(0).instances().get(0);
    }
}
