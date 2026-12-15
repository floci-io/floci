package io.floci.aws.services.efs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.efs.model.CreateFileSystemRequest;
import io.floci.aws.services.efs.model.CreateMountTargetRequest;
import io.floci.aws.services.efs.model.IpAddressType;
import io.floci.aws.services.efs.model.MountTarget;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EfsServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private EfsService service;
    private Ec2Service ec2Service;
    private String fileSystemId;

    @BeforeEach
    void setUp() {
        ec2Service = mock(Ec2Service.class);
        lenient().when(ec2Service.requireSubnet(eq(REGION), anyString()))
                .thenAnswer(invocation -> subnet(invocation.getArgument(1), "us-east-1a", "vpc-0123456789abcdef0"));
        service = new EfsService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                ec2Service);
        fileSystemId = service.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
    }

    private static Subnet subnet(String subnetId, String availabilityZone, String vpcId) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(subnetId);
        subnet.setRegion(REGION);
        subnet.setAvailabilityZone(availabilityZone);
        subnet.setVpcId(vpcId);
        return subnet;
    }

    private CreateMountTargetRequest request(String subnetId, IpAddressType type) {
        CreateMountTargetRequest request = new CreateMountTargetRequest();
        request.setFileSystemId(fileSystemId);
        request.setSubnetId(subnetId);
        request.setIpAddressType(type);
        return request;
    }

    @Test
    void aMountTargetIsInTheZoneAndVpcOfItsSubnet() {
        when(ec2Service.requireSubnet(REGION, "subnet-zone-b"))
                .thenReturn(subnet("subnet-zone-b", "us-east-1b", "vpc-0a1b2c3d4e5f"));

        MountTarget created = service.createMountTarget(request("subnet-zone-b", null), REGION);

        assertEquals("us-east-1b", created.getAvailabilityZoneName());
        assertEquals("use1-az2", created.getAvailabilityZoneId());
        assertEquals("vpc-0a1b2c3d4e5f", created.getVpcId());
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
}
