package io.floci.aws.services.efs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.efs.model.CreateFileSystemRequest;
import io.floci.aws.services.efs.model.CreateMountSessionRequest;
import io.floci.aws.services.efs.model.CreateMountTargetRequest;
import io.floci.aws.services.efs.model.IpAddressType;
import io.floci.aws.services.efs.model.MountSession;
import io.floci.aws.services.efs.model.MountTarget;
import io.floci.aws.services.efs.model.PerformanceMode;
import io.floci.aws.services.efs.model.PutAccountPreferencesRequest;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EfsServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private EfsService service;
    private String fileSystemId;

    @BeforeEach
    void setUp() {
        service = new EfsService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                EfsTestSubnets.ec2WithEverySubnet(REGION));
        fileSystemId = service.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
    }

    private CreateMountTargetRequest request(String subnetId, IpAddressType type) {
        CreateMountTargetRequest request = new CreateMountTargetRequest();
        request.setFileSystemId(fileSystemId);
        request.setSubnetId(subnetId);
        request.setIpAddressType(type);
        return request;
    }

    private static Subnet subnetIn(String id, String vpcId, String zone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(id);
        subnet.setVpcId(vpcId);
        subnet.setAvailabilityZone(zone);
        subnet.setAvailabilityZoneId("use1-az1");
        return subnet;
    }

    private EfsService serviceWith(Subnet... subnets) {
        Ec2Service ec2 = Mockito.mock(Ec2Service.class);
        for (Subnet subnet : subnets) {
            Mockito.when(ec2.requireSubnet(REGION, subnet.getSubnetId())).thenReturn(subnet);
        }
        return new EfsService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), ec2);
    }

    private static CreateMountTargetRequest mountTargetIn(String fileSystemId, String subnetId) {
        CreateMountTargetRequest request = new CreateMountTargetRequest();
        request.setFileSystemId(fileSystemId);
        request.setSubnetId(subnetId);
        return request;
    }

    @Test
    void aOneZoneFileSystemRefusesASubnetOfAnotherZone() {
        EfsService efs = serviceWith(subnetIn("subnet-a", "vpc-1", "us-east-1a"), subnetIn("subnet-b", "vpc-1", "us-east-1b"));
        CreateFileSystemRequest oneZone = new CreateFileSystemRequest();
        oneZone.setAvailabilityZoneName("us-east-1b");
        String id = efs.createFileSystem(oneZone, REGION).getFileSystemId();

        AwsException refused = assertThrows(AwsException.class, () -> efs.createMountTarget(mountTargetIn(id, "subnet-a"), REGION));

        assertEquals("AvailabilityZonesMismatch", refused.getErrorCode());
        assertEquals(0, efs.getFileSystem(REGION, id).getNumberOfMountTargets());
        assertEquals("us-east-1b", efs.createMountTarget(mountTargetIn(id, "subnet-b"), REGION).getAvailabilityZoneName());
    }

    @Test
    void theMountTargetsOfAFileSystemMustAllBeInOneVpc() {
        EfsService efs = serviceWith(subnetIn("subnet-a", "vpc-1", "us-east-1a"), subnetIn("subnet-b", "vpc-1", "us-east-1b"),
                subnetIn("subnet-c", "vpc-2", "us-east-1a"));
        String id = efs.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
        efs.createMountTarget(mountTargetIn(id, "subnet-a"), REGION);

        efs.createMountTarget(mountTargetIn(id, "subnet-b"), REGION);
        AwsException refused = assertThrows(AwsException.class, () -> efs.createMountTarget(mountTargetIn(id, "subnet-c"), REGION));

        assertEquals("MountTargetConflict", refused.getErrorCode());
        assertEquals(2, efs.getFileSystem(REGION, id).getNumberOfMountTargets());
    }

    @Test
    void aFileSystemHasOneMountTargetPerAvailabilityZone() {
        EfsService efs = serviceWith(subnetIn("subnet-a", "vpc-1", "us-east-1a"), subnetIn("subnet-a2", "vpc-1", "us-east-1a"),
                subnetIn("subnet-b", "vpc-1", "us-east-1b"));
        String id = efs.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
        efs.createMountTarget(mountTargetIn(id, "subnet-a"), REGION);

        AwsException refused = assertThrows(AwsException.class, () -> efs.createMountTarget(mountTargetIn(id, "subnet-a2"), REGION));

        assertEquals("MountTargetConflict", refused.getErrorCode());
        assertEquals(1, efs.getFileSystem(REGION, id).getNumberOfMountTargets());
        efs.createMountTarget(mountTargetIn(id, "subnet-b"), REGION);
        assertEquals(2, efs.getFileSystem(REGION, id).getNumberOfMountTargets());
    }

    @Test
    void anotherFileSystemMayHaveAMountTargetInTheSameZone() {
        EfsService efs = serviceWith(subnetIn("subnet-a", "vpc-1", "us-east-1a"));
        String first = efs.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
        String second = efs.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
        efs.createMountTarget(mountTargetIn(first, "subnet-a"), REGION);

        assertEquals("us-east-1a", efs.createMountTarget(mountTargetIn(second, "subnet-a"), REGION).getAvailabilityZoneName());
    }

    @Test
    void aTargetStoredWithTheMadeUpVpcAndZoneOfAnOlderVersionDoesNotBlockARealOne() {
        EfsService efs = serviceWith(subnetIn("subnet-old", "vpc-12345678", "us-east-1a"),
                subnetIn("subnet-new", "vpc-real", "us-east-1a"));
        String id = efs.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
        efs.createMountTarget(mountTargetIn(id, "subnet-old"), REGION);

        assertEquals("vpc-real", efs.createMountTarget(mountTargetIn(id, "subnet-new"), REGION).getVpcId());
    }

    @Test
    void aMissingFileSystemIsReportedBeforeAMissingSubnet() {
        Ec2Service ec2 = Mockito.mock(Ec2Service.class);
        Mockito.when(ec2.requireSubnet(Mockito.anyString(), Mockito.anyString()))
                .thenThrow(new AwsException("InvalidSubnetID.NotFound", "no such subnet", 400));
        EfsService efs = new EfsService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), ec2);

        AwsException refused = assertThrows(AwsException.class,
                () -> efs.createMountTarget(mountTargetIn("fs-0123456789abcdef0", "subnet-unknown"), REGION));

        assertEquals("FileSystemNotFound", refused.getErrorCode());
    }

    @Test
    void mountTargetTakesTheZoneAndVpcOfItsSubnet() {
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-b");
        subnet.setVpcId("vpc-abc");
        subnet.setAvailabilityZone("us-east-1b");
        subnet.setAvailabilityZoneId("use1-az2");
        Ec2Service ec2 = Mockito.mock(Ec2Service.class);
        Mockito.when(ec2.requireSubnet(REGION, "subnet-b")).thenReturn(subnet);
        EfsService withEc2 = new EfsService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), ec2);
        CreateMountTargetRequest request = new CreateMountTargetRequest();
        request.setFileSystemId(withEc2.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId());
        request.setSubnetId("subnet-b");

        MountTarget created = withEc2.createMountTarget(request, REGION);

        assertEquals("us-east-1b", created.getAvailabilityZoneName());
        assertEquals("use1-az2", created.getAvailabilityZoneId());
        assertEquals("vpc-abc", created.getVpcId());
    }

    @Test
    void aMountTargetInASubnetEc2DoesNotHoldIsRefusedAndNothingIsStored() {
        Ec2Service ec2 = Mockito.mock(Ec2Service.class);
        Mockito.when(ec2.requireSubnet(REGION, "subnet-unknown"))
                .thenThrow(new AwsException("InvalidSubnetID.NotFound", "The subnet ID 'subnet-unknown' does not exist", 400));
        EfsService withEc2 = new EfsService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), ec2);
        CreateMountTargetRequest request = new CreateMountTargetRequest();
        request.setFileSystemId(withEc2.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId());
        request.setSubnetId("subnet-unknown");

        AwsException refused = assertThrows(AwsException.class, () -> withEc2.createMountTarget(request, REGION));

        assertEquals("SubnetNotFound", refused.getErrorCode());
        assertEquals(0, withEc2.getFileSystem(REGION, request.getFileSystemId()).getNumberOfMountTargets());
    }

    @Test
    void mountTargetWithoutAnAddressTypeGetsTheDefaultIpv4Address() {
        MountTarget created = service.createMountTarget(request("subnet-1", null), REGION);

        assertEquals("10.0.0.10", created.getIpAddress());
    }

    @Test
    void mountTargetWithoutAnAddressTypeHasNoIpv6Address() {
        MountTarget created = service.createMountTarget(request("subnet-1", null), REGION);

        assertEquals("10.0.0.10", created.getIpAddress());
        assertNull(created.getIpv6Address());
    }

    @Test
    void ipv4OnlyMountTargetHasNoIpv6Address() {
        MountTarget created = service.createMountTarget(request("subnet-1", IpAddressType.IPV4_ONLY), REGION);

        assertEquals("10.0.0.10", created.getIpAddress());
        assertNull(created.getIpv6Address());
    }

    @Test
    void dualStackMountTargetGetsBothDefaultAddresses() {
        MountTarget created = service.createMountTarget(request("subnet-1", IpAddressType.DUAL_STACK), REGION);

        assertEquals("10.0.0.10", created.getIpAddress());
        assertEquals("2001:db8::10", created.getIpv6Address());
    }

    @Test
    void ipv6OnlyMountTargetGetsAnIpv6AddressAndNoIpv4Address() {
        MountTarget created = service.createMountTarget(request("subnet-1", IpAddressType.IPV6_ONLY), REGION);

        assertNull(created.getIpAddress());
        assertEquals("2001:db8::10", created.getIpv6Address());
        assertEquals(IpAddressType.IPV6_ONLY, created.getIpAddressType());
    }

    @Test
    void theAddressesTheCallerGivesAreKept() {
        CreateMountTargetRequest ipv4 = request("subnet-1", IpAddressType.IPV4_ONLY);
        ipv4.setIpAddress("10.0.5.5");
        assertEquals("10.0.5.5", service.createMountTarget(ipv4, REGION).getIpAddress());

        CreateMountTargetRequest dual = request("subnet-2", IpAddressType.DUAL_STACK);
        dual.setIpAddress("10.0.6.6");
        dual.setIpv6Address("2600:1f18::6");
        MountTarget created = service.createMountTarget(dual, REGION);
        assertEquals("10.0.6.6", created.getIpAddress());
        assertEquals("2600:1f18::6", created.getIpv6Address());

        CreateMountTargetRequest ipv6 = request("subnet-3", IpAddressType.IPV6_ONLY);
        ipv6.setIpv6Address("2600:1f18::7");
        assertEquals("2600:1f18::7", service.createMountTarget(ipv6, REGION).getIpv6Address());
    }

    @Test
    void anIpv6AddressOnAnIpv4OnlyOrUntypedMountTargetIsRejectedAndNothingIsStored() {
        for (IpAddressType type : new IpAddressType[] {null, IpAddressType.IPV4_ONLY}) {
            CreateMountTargetRequest request = request("subnet-1", type);
            request.setIpv6Address("2600:1f18::1");

            EfsException e = assertThrows(EfsException.class, () -> service.createMountTarget(request, REGION));

            assertEquals("BadRequest", e.getErrorCode());
            assertEquals("Ipv6Address cannot be specified when IpAddressType is IPV4_ONLY.", e.getMessage());
        }
        assertEquals(0, service.getFileSystem(REGION, fileSystemId).getNumberOfMountTargets());
    }

    @Test
    void anIpv4AddressOnAnIpv6OnlyMountTargetIsRejectedAndNothingIsStored() {
        CreateMountTargetRequest request = request("subnet-1", IpAddressType.IPV6_ONLY);
        request.setIpAddress("10.0.5.5");

        EfsException e = assertThrows(EfsException.class, () -> service.createMountTarget(request, REGION));

        assertEquals("BadRequest", e.getErrorCode());
        assertEquals("IpAddress cannot be specified when IpAddressType is IPV6_ONLY.", e.getMessage());
        assertEquals(0, service.getFileSystem(REGION, fileSystemId).getNumberOfMountTargets());
    }

    @Test
    void mountTargetWithoutASubnetIsRejectedAndNothingIsStored() {
        for (String subnet : new String[] {null, " "}) {
            EfsException e = assertThrows(EfsException.class,
                    () -> service.createMountTarget(request(subnet, null), REGION));
            assertEquals("BadRequest", e.getErrorCode());
        }

        // A stored mount target with no subnet would break the duplicate scan of the next create.
        service.createMountTarget(request("subnet-1", null), REGION);
        assertThrows(AwsException.class, () -> service.createMountTarget(request("subnet-1", null), REGION));
    }

    @Test
    void aMountSessionIsInThePreferredZoneWhenTheFileSystemCanBe() {
        assertEquals("use1-az2", sessionZone(fileSystemId, "use1-az2"));
        assertEquals("use1-az1", sessionZone(fileSystemId, null));
        // The preference is best effort: a zone EFS has no endpoint in gives one in another.
        assertEquals("use1-az1", sessionZone(fileSystemId, "use1-az42"));

        CreateFileSystemRequest oneZone = new CreateFileSystemRequest();
        oneZone.setAvailabilityZoneName("us-east-1b");
        String id = service.createFileSystem(oneZone, REGION).getFileSystemId();
        assertEquals("use1-az2", sessionZone(id, "use1-az1"));
    }

    private String sessionZone(String id, String preferred) {
        MountSession session = service.createMountSession(REGION, id, new CreateMountSessionRequest(preferred, null));
        assertEquals(preferred, session.preferredAvailabilityZoneId());
        return session.endpoints().getFirst().availabilityZoneId();
    }

    @Test
    void aMountSessionIsRefusedWhereEfsOffersNone() {
        assertSessionRefused("BadRequest", fileSystemId, new CreateMountSessionRequest(null, "EXTERNAL_NETWORK"));
        assertSessionRefused("BadRequest", fileSystemId, new CreateMountSessionRequest("usw2-az1", null));
        assertSessionRefused("FileSystemNotFound", "fs-00000000000000000", null);

        CreateFileSystemRequest maxIo = new CreateFileSystemRequest();
        maxIo.setPerformanceMode(PerformanceMode.maxIO);
        assertSessionRefused("BadRequest", service.createFileSystem(maxIo, REGION).getFileSystemId(), null);

        service.getFileSystem(REGION, fileSystemId).setLifeCycleState("updating");
        assertSessionRefused("IncorrectFileSystemLifeCycleState", fileSystemId, null);
    }

    @Test
    void aValueOutsideTheModelIsNamedInTheRefusal() {
        assertEquals("1 validation error detected: Value 'other' at 'networkOrigin' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [AWS_NETWORK, EXTERNAL_NETWORK]",
                assertThrows(EfsException.class, () -> service.createMountSession(REGION, fileSystemId,
                        new CreateMountSessionRequest(null, "other"))).getMessage());
        assertEquals("1 validation error detected: Value 'other' at 'resourceIdType' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [LONG_ID, SHORT_ID]",
                assertThrows(EfsException.class, () -> service.putAccountPreferences(
                        new PutAccountPreferencesRequest("other"))).getMessage());
        assertEquals("1 validation error detected: Value null at 'resourceIdType' failed to satisfy constraint: "
                        + "Member must not be null",
                assertThrows(EfsException.class, () -> service.putAccountPreferences(null)).getMessage());
    }

    private void assertSessionRefused(String code, String id, CreateMountSessionRequest request) {
        assertEquals(code, assertThrows(EfsException.class,
                () -> service.createMountSession(REGION, id, request)).getErrorCode());
    }
}
