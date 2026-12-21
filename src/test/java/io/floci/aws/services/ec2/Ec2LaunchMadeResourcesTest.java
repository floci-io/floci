package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a launch makes, as IAM reads it before the launch: its instances, of the type, EBS optimization, tenancy and
 * metadata options it gives them, in the zone it is placed in, of that zone's id, and the network interface it makes,
 * where the launch is placed, and each volume its image and block device mappings give it, a fleet's those its
 * overrides define, read without creating defaults or moving what is held.
 */
class Ec2LaunchMadeResourcesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "ami-0abcdef1234567890";

    private final InMemoryStorage<String, Vpc> rawVpcs = new InMemoryStorage<>();
    private final InMemoryStorage<String, Subnet> rawSubnets = new InMemoryStorage<>();
    private final InMemoryStorage<String, Snapshot> rawSnapshots = new InMemoryStorage<>();
    private final Ec2Service service = newService();
    private final Ec2StoredResourceArns reader =
            new Ec2StoredResourceArns(service, new RegionResolver(REGION, ACCOUNT));

    @Test
    void aLaunchMakesItsInterfaceInTheSubnetItIsPlacedIn() {
        // A region not given its defaults yet: the first zone's default subnet, which the launch gives it first.
        NetworkInterface seeding = onlyInterface(Map.of("ImageId", IMAGE));
        assertEquals(List.of(Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT), Ec2Service.defaultVpcId(REGION, ACCOUNT),
                REGION + "a"), placement(seeding));
        assertTrue(rawVpcs.keys().isEmpty() && rawSubnets.keys().isEmpty());

        service.ensureDefaultResources(REGION);
        Vpc other = service.createVpc(REGION, "10.20.0.0/16", false);
        Subnet placed = service.createSubnet(REGION, other.getVpcId(), "10.20.1.0/24", REGION + "b");
        assertEquals(List.of(placed.getSubnetId(), other.getVpcId(), REGION + "b"),
                placement(onlyInterface(Map.of("ImageId", IMAGE, "SubnetId", placed.getSubnetId()))));
        NetworkInterface zoned = onlyInterface(Map.of("ImageId", IMAGE, "Placement.AvailabilityZone", REGION + "b"));
        assertEquals(List.of(Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT), Ec2Service.defaultVpcId(REGION, ACCOUNT),
                REGION + "b"), placement(zoned));
        assertNull(zoned.getNetworkInterfaceId());

        // Placed on an existing interface, a launch makes none, nor where the subnet it names holds none; nor does
        // another operation.
        assertEquals(List.of(), reader.made("ec2:RunInstances", "network-interface",
                Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId", "eni-1"), REGION));
        assertEquals(List.of(), reader.made("ec2:RunInstances", "network-interface",
                Map.of("ImageId", IMAGE, "SubnetId", "subnet-0none"), REGION));
        assertEquals(List.of(), reader.made("ec2:CreateFleet", "network-interface", Map.of("ImageId", IMAGE), REGION));
    }

    @Test
    void aLaunchMakesEachVolumeItsImageAndMappingsGiveIt() {
        service.ensureDefaultResources(REGION);
        Snapshot stored = new Snapshot();
        stored.setSnapshotId("snap-legacy");
        stored.setVolumeSize(20);
        stored.setEncrypted(true);
        // Stored before accounts, under the bare key.
        rawSnapshots.put(REGION + "::snap-legacy", stored);
        String before = String.valueOf(rawSnapshots.keys());

        Volume root = volumes(Map.of("ImageId", IMAGE)).getFirst();
        assertFalse(root.isEncrypted());
        assertNull(root.getVolumeId());
        assertEquals(REGION + "a", root.getAvailabilityZone());

        List<Volume> encrypted = volumes(Map.of("ImageId", IMAGE, "Placement.AvailabilityZone", REGION + "b",
                "BlockDeviceMapping.1.DeviceName", "/dev/xvda", "BlockDeviceMapping.1.Ebs.Encrypted", "true"));
        assertEquals(1, encrypted.size());
        assertTrue(encrypted.getFirst().isEncrypted());
        assertEquals(Ec2EbsEncryptionService.AWS_MANAGED_KEY_ALIAS, encrypted.getFirst().getKmsKeyId());
        assertEquals(REGION + "b", encrypted.getFirst().getAvailabilityZone());

        // A data volume from an encrypted snapshot is encrypted, beside the image's root that is not.
        List<Volume> both = volumes(Map.of("ImageId", IMAGE, "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.SnapshotId", "snap-legacy"));
        assertEquals(List.of(false, true), both.stream().map(Volume::isEncrypted).toList());
        assertEquals(20, both.get(1).getSize());
        assertEquals(before, String.valueOf(rawSnapshots.keys()));

        // A snapshot the account holds none of refuses the launch, which makes no volume.
        assertEquals(List.of(), volumes(Map.of("ImageId", IMAGE, "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.SnapshotId", "snap-none")));

        // Placed on an existing interface, the volumes are in its subnet's zone; placed on one the caller holds none
        // under, the launch is refused and makes none.
        Vpc other = service.createVpc(REGION, "10.20.0.0/16", false);
        Subnet placed = service.createSubnet(REGION, other.getVpcId(), "10.20.1.0/24", REGION + "b");
        String existing = service.createNetworkInterface(REGION, placed.getSubnetId(), null, null, null, List.of(),
                List.of()).getNetworkInterfaceId();
        assertEquals(REGION + "b", volumes(Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId",
                existing)).getFirst().getAvailabilityZone());
        assertEquals(List.of(), volumes(Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId",
                "eni-0none")));
    }

    @Test
    void aLaunchMakesInstancesOfTheTypeAndEbsOptimizationItGives() {
        Instance plain = onlyInstance(Map.of("ImageId", IMAGE));
        assertEquals(List.of("t2.micro", false, "ebs"), keys(plain));
        assertNull(plain.getInstanceId());
        assertEquals(List.of("t3.large", true, "ebs"), keys(onlyInstance(Map.of("ImageId", IMAGE,
                "InstanceType", "t3.large", "EbsOptimized", "true"))));

        // The template's type and EBS optimization where the request gives none of its own, the request's over them.
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        data.setInstanceType("m5.large");
        data.setEbsOptimized(true);
        String template = service.createLaunchTemplate(REGION, "made-instance", data, List.of()).getLaunchTemplateId();
        assertEquals(List.of("m5.large", true, "ebs"), keys(onlyInstance(Map.of(
                "LaunchTemplate.LaunchTemplateId", template))));
        assertEquals(List.of("c5.large", false, "ebs"), keys(onlyInstance(Map.of(
                "LaunchTemplate.LaunchTemplateId", template, "InstanceType", "c5.large", "EbsOptimized", "false"))));

        assertEquals(List.of(), reader.made("ec2:CreateFleet", "volume", Map.of("ImageId", IMAGE), REGION));
    }

    @Test
    void aFleetMakesInstancesOfTheTypeEachLaunchItsCapacityReachesGivesThem() {
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        data.setInstanceType("m5.large");
        data.setEbsOptimized(true);
        String template = service.createLaunchTemplate(REGION, "made-fleet", data, List.of()).getLaunchTemplateId();
        Map<String, String> fleet = Map.of("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId",
                template, "LaunchTemplateConfigs.1.Overrides.1.InstanceType", "c5.large",
                "LaunchTemplateConfigs.1.Overrides.2.SubnetId", "subnet-1");

        // The override's type, else the template's, neither EBS-optimized: a fleet's launch never is.
        assertEquals(List.of(List.of("c5.large", false, "ebs"), List.of("m5.large", false, "ebs")),
                fleetInstances(fleet, "2"));
        assertEquals(List.of(List.of("c5.large", false, "ebs")), fleetInstances(fleet, "1"));
        assertEquals(List.of(List.of("c5.large", false, "ebs"), List.of("m5.large", false, "ebs")),
                fleetInstances(fleet, "5"));
        // Read before the fleet's own checks, a capacity past any it launches still reads one round of its launches.
        assertEquals(List.of(List.of("c5.large", false, "ebs"), List.of("m5.large", false, "ebs")),
                fleetInstances(fleet, String.valueOf(Integer.MAX_VALUE)));

        // A fleet launching nothing makes nothing: no capacity, one that is no integer, a template the caller holds
        // none of, or a launch of no type.
        assertEquals(List.of(), fleetInstances(fleet, "0"));
        assertEquals(List.of(), fleetInstances(fleet, "two"));
        assertEquals(List.of(), fleetInstances(Map.of(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", "lt-0none"), "1"));
        LaunchTemplateData untyped = new LaunchTemplateData();
        untyped.setImageId(IMAGE);
        String plain = service.createLaunchTemplate(REGION, "made-fleet-untyped", untyped, List.of())
                .getLaunchTemplateId();
        assertEquals(List.of(), fleetInstances(Map.of(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.2.LaunchTemplateSpecification.LaunchTemplateId", plain), "1"));
    }

    @Test
    void aLaunchMakesItsInstancesWhereItIsPlacedOfTheTenancyItNames() {
        service.ensureDefaultResources(REGION);
        // In its zone, of the id the zone's subnets report.
        assertEquals(List.of(REGION + "a", zoneId("a"), "default"), placement(onlyInstance(Map.of("ImageId", IMAGE))));
        assertEquals(List.of(REGION + "b", zoneId("b"), "dedicated"), placement(onlyInstance(Map.of("ImageId", IMAGE,
                "Placement.AvailabilityZone", REGION + "b", "Placement.Tenancy", "dedicated"))));
        // A launch onto a host is of host tenancy unless it names its own.
        assertEquals("host", placement(onlyInstance(Map.of("ImageId", IMAGE, "Placement.HostId", "h-0one")))
                .getLast());
        // Placed on an interface the caller holds none under, the launch is refused, placed nowhere.
        assertEquals(Arrays.asList(null, null, "default"), placement(onlyInstance(Map.of("ImageId", IMAGE,
                "NetworkInterface.1.NetworkInterfaceId", "eni-0none"))));
    }

    @Test
    void aLaunchMakesItsInstancesOfTheMetadataOptionsItApplies() {
        service.ensureDefaultResources(REGION);
        // The launch default where neither the request nor its template gives any, else the request's own.
        assertEquals("disabled", metadataTags(onlyInstance(Map.of("ImageId", IMAGE))));
        assertEquals("enabled", metadataTags(onlyInstance(Map.of("ImageId", IMAGE,
                "MetadataOptions.InstanceMetadataTags", "enabled"))));
        // Its template's, else the request's own over them.
        String template = service.createLaunchTemplate(REGION, "made-metadata", taggingMetadata(), List.of())
                .getLaunchTemplateId();
        assertEquals("enabled", metadataTags(onlyInstance(Map.of("LaunchTemplate.LaunchTemplateId", template))));
        assertEquals("disabled", metadataTags(onlyInstance(Map.of("LaunchTemplate.LaunchTemplateId", template,
                "MetadataOptions.InstanceMetadataTags", "disabled"))));
    }

    @Test
    void aFleetMakesItsInstancesWhereEachLaunchIsPlacedAndTheVolumesItsOverridesDefine() {
        service.ensureDefaultResources(REGION);
        LaunchTemplateData data = taggingMetadata();
        data.setInstanceType("m5.large");
        String template = service.createLaunchTemplate(REGION, "made-fleet-placed", data, List.of())
                .getLaunchTemplateId();
        Map<String, String> fleet = new HashMap<>(Map.of(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.1.Overrides.1.SubnetId", Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT),
                "LaunchTemplateConfigs.1.Overrides.2.AvailabilityZone", REGION + "c",
                "LaunchTemplateConfigs.1.Overrides.2.BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "LaunchTemplateConfigs.1.Overrides.2.BlockDeviceMapping.1.Ebs.VolumeSize", "200",
                "TargetCapacitySpecification.TotalTargetCapacity", "2"));
        // Each launch's instance in its override subnet's zone, else its override's zone, of default tenancy, and of
        // its template's metadata options.
        List<Instance> instances = reader.made("ec2:CreateFleet", "instance", fleet, REGION).stream()
                .map(Instance.class::cast).toList();
        assertEquals(List.of(List.of(REGION + "b", zoneId("b"), "default"), List.of(REGION + "c", zoneId("c"),
                "default")), instances.stream().map(Ec2LaunchMadeResourcesTest::placement).toList());
        assertEquals(List.of("enabled", "enabled"),
                instances.stream().map(Ec2LaunchMadeResourcesTest::metadataTags).toList());
        // The volume the override defines, not its image's root, in its launch's zone.
        List<Object> volumes = reader.made("ec2:CreateFleet", "volume", fleet, REGION);
        assertEquals(1, volumes.size());
        assertEquals(200, ((Volume) volumes.getFirst()).getSize());
        assertEquals(REGION + "c", ((Volume) volumes.getFirst()).getAvailabilityZone());
        // Used as a resource the fleet makes, which has no id until it is made.
        assertEquals(List.of(StoredResourceArns.Used.made()), reader.used("ec2:CreateFleet", "volume", fleet, REGION));
        // A launch past the fleet's capacity defines none.
        fleet.put("TargetCapacitySpecification.TotalTargetCapacity", "1");
        assertEquals(List.of(), reader.made("ec2:CreateFleet", "volume", fleet, REGION));
        assertEquals(List.of(), reader.used("ec2:CreateFleet", "volume", fleet, REGION));
    }

    private static List<String> placement(Instance made) {
        return Arrays.asList(made.getPlacement().getAvailabilityZone(), made.getPlacement().getAvailabilityZoneId(),
                made.getPlacement().getTenancy());
    }

    private String zoneId(String letter) {
        return service.requireSubnet(REGION, Ec2Service.defaultSubnetId(REGION, letter, ACCOUNT))
                .getAvailabilityZoneId();
    }

    private static String metadataTags(Instance made) {
        return made.getMetadataOptions().getInstanceMetadataTags();
    }

    /** Launch template data of the test image, whose instances' tags are in their metadata. */
    private static LaunchTemplateData taggingMetadata() {
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        LaunchTemplateData.MetadataOptions options = new LaunchTemplateData.MetadataOptions();
        options.setInstanceMetadataTags("enabled");
        data.setMetadataOptions(options);
        return data;
    }

    private List<List<Object>> fleetInstances(Map<String, String> configs, String capacity) {
        Map<String, String> request = new HashMap<>(configs);
        request.put("TargetCapacitySpecification.TotalTargetCapacity", capacity);
        return reader.made("ec2:CreateFleet", "instance", request, REGION).stream()
                .map(made -> {
                    assertNull(((Instance) made).getInstanceId());
                    return keys((Instance) made);
                }).toList();
    }

    private Instance onlyInstance(Map<String, String> request) {
        List<Object> made = reader.made("ec2:RunInstances", "instance", request, REGION);
        assertEquals(1, made.size());
        return (Instance) made.getFirst();
    }

    private static List<Object> keys(Instance made) {
        return List.of(made.getInstanceType(), made.isEbsOptimized(), made.getRootDeviceType());
    }

    private NetworkInterface onlyInterface(Map<String, String> request) {
        List<Object> made = reader.made("ec2:RunInstances", "network-interface", request, REGION);
        assertEquals(1, made.size());
        return (NetworkInterface) made.getFirst();
    }

    private static List<String> placement(NetworkInterface made) {
        return List.of(made.getSubnetId(), made.getVpcId(), made.getAvailabilityZone());
    }

    private List<Volume> volumes(Map<String, String> request) {
        return reader.made("ec2:RunInstances", "volume", request, REGION).stream().map(Volume.class::cast).toList();
    }

    private Ec2Service newService() {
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
                new AccountAwareStorageBackend<>(rawVpcs, null, ACCOUNT),
                new AccountAwareStorageBackend<>(rawSubnets, null, ACCOUNT), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawSnapshots, null, ACCOUNT), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
    }
}
