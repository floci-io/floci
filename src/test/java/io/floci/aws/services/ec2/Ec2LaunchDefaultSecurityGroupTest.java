package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The security group a launch naming none takes, as IAM reads it before the launch: the default group of the VPC the
 * launch is placed in, read without creating defaults or moving what is held.
 */
class Ec2LaunchDefaultSecurityGroupTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final InMemoryStorage<String, Vpc> rawVpcs = new InMemoryStorage<>();
    private final InMemoryStorage<String, Subnet> rawSubnets = new InMemoryStorage<>();
    private final InMemoryStorage<String, SecurityGroup> rawGroups = new InMemoryStorage<>();
    private final Ec2Service service = newService(new AccountAwareStorageBackend<>(rawVpcs, null, ACCOUNT),
            new AccountAwareStorageBackend<>(rawSubnets, null, ACCOUNT),
            new AccountAwareStorageBackend<>(rawGroups, null, ACCOUNT));

    @Test
    void aRegionNotGivenItsDefaultsYetHasTheAccountsDefaultGroupAndIsLeftAsItIs() {
        Optional<String> defaultGroup = Optional.of(Ec2Service.defaultSecurityGroupId(REGION, ACCOUNT));
        assertEquals(defaultGroup, service.launchDefaultSecurityGroupId(REGION, null, null, null));
        assertEquals(defaultGroup, service.launchDefaultSecurityGroupId(REGION, null, REGION + "b", null));
        // A default subnet the launch gives the region first, named by the id it will have.
        assertEquals(defaultGroup, service.launchDefaultSecurityGroupId(REGION,
                Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT), null, null));
        // A subnet or a zone the default network has none in is refused by the launch, which takes no group.
        assertEquals(Optional.empty(), service.launchDefaultSecurityGroupId(REGION, "subnet-0none", null, null));
        assertEquals(Optional.empty(), service.launchDefaultSecurityGroupId(REGION, null, REGION + "z", null));
        assertTrue(rawVpcs.keys().isEmpty() && rawSubnets.keys().isEmpty() && rawGroups.keys().isEmpty());
    }

    @Test
    void aReadWhileTheRegionIsGivenItsDefaultsWaitsForTheWholeNetwork() throws Exception {
        ParkingStore<Subnet> parking = new ParkingStore<>();
        Ec2Service seeding = newService(new InMemoryStorage<>(), parking, new InMemoryStorage<>());
        // Holds the seeding after the default VPC is stored, before its subnets and its group are.
        parking.parkNextWrite();
        assertOperationWaitsForParkedStore(parking, () -> seeding.ensureDefaultResources(REGION),
                () -> assertEquals(Optional.of(Ec2Service.defaultSecurityGroupId(REGION, ACCOUNT)),
                        seeding.launchDefaultSecurityGroupId(REGION, null, null, null)));
    }

    @Test
    void aLaunchOnADedicatedHostNamingNoZoneIsPlacedInTheHostsZone() {
        service.ensureDefaultResources(REGION);
        // The host's zone keeps a subnet of another VPC alone.
        service.deleteSubnet(REGION, Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT));
        Vpc other = service.createVpc(REGION, "10.30.0.0/16", false);
        service.createSubnet(REGION, other.getVpcId(), "10.30.1.0/24", REGION + "b");
        String otherDefault = service.defaultSecurityGroupOf(REGION, other.getVpcId()).orElseThrow().getGroupId();
        String host = service.allocateHosts(REGION, REGION + "b", "c5.large", null, 1, null, null, null, null, null)
                .getFirst().getHostId();

        assertEquals(Optional.of(otherDefault), service.launchDefaultSecurityGroupId(REGION, null, null, host));
        // A zone the launch names itself wins over the host's.
        assertEquals(Optional.of(Ec2Service.defaultSecurityGroupId(REGION, ACCOUNT)),
                service.launchDefaultSecurityGroupId(REGION, null, REGION + "a", host));
    }

    @Test
    void aLaunchTakesTheDefaultGroupOfTheVpcItIsPlacedIn() {
        service.ensureDefaultResources(REGION);
        Vpc other = service.createVpc(REGION, "10.20.0.0/16", false);
        Subnet placed = service.createSubnet(REGION, other.getVpcId(), "10.20.1.0/24", REGION + "b");
        String otherDefault = service.defaultSecurityGroupOf(REGION, other.getVpcId()).orElseThrow().getGroupId();
        List<String> before = List.of(String.valueOf(rawVpcs.keys()), String.valueOf(rawSubnets.keys()),
                String.valueOf(rawGroups.keys()));

        String defaultGroup = Ec2Service.defaultSecurityGroupId(REGION, ACCOUNT);
        // No subnet and no zone: the first zone's default subnet, in the default VPC.
        assertEquals(Optional.of(defaultGroup), service.launchDefaultSecurityGroupId(REGION, null, null, null));
        // A zone: its default subnet before another of its own.
        assertEquals(Optional.of(defaultGroup), service.launchDefaultSecurityGroupId(REGION, null, REGION + "b", null));
        // A subnet: its VPC's default group.
        assertEquals(Optional.of(otherDefault),
                service.launchDefaultSecurityGroupId(REGION, placed.getSubnetId(), null, null));
        // A subnet or zone that holds nothing: the launch refuses it, taking no group.
        assertEquals(Optional.empty(), service.launchDefaultSecurityGroupId(REGION, "subnet-0none", null, null));
        assertEquals(Optional.empty(), service.launchDefaultSecurityGroupId(REGION, null, REGION + "z", null));
        assertEquals(before, List.of(String.valueOf(rawVpcs.keys()), String.valueOf(rawSubnets.keys()),
                String.valueOf(rawGroups.keys())));
    }

    private static Ec2Service newService(StorageBackend<String, Vpc> vpcs, StorageBackend<String, Subnet> subnets,
                                         StorageBackend<String, SecurityGroup> groups) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        Ec2ImageCatalog imageCatalog = new Ec2ImageCatalog();
        return new Ec2Service(config, null, mock(Ec2PortForwardManager.class),
                new AmiImageResolver(imageCatalog), imageCatalog,
                new Ec2InstanceTypeCatalog(),
                vpcs, subnets, groups, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
    }
}
