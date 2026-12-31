package io.floci.aws.services.ec2;

import io.floci.aws.core.common.PlannedResources;
import io.floci.aws.core.common.RecordMembers;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.testing.Ec2ServiceFixtures;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What a request makes and uses, as EC2's handler tells its authorization while serving the request as a dry run
 * ({@link Ec2StoredResourceArns#planned}): a launch's instance, of the type, EBS optimization and placement it gives
 * it, the interface it makes where it is placed, and each volume its image and block device mappings give it, with the
 * subnet it is placed in and the groups it applies; a CreateVolume's volume; and each launch of a fleet, with what each
 * its capacity reaches makes. Each as EC2 would store it, without the id it gets when made; nothing is stored.
 */
class Ec2PlannedResourcesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String IMAGE = "ami-0abcdef1234567890";

    private final Ec2Service service = Ec2ServiceFixtures.realCatalogService();
    private final Ec2QueryHandler handler = queryHandler(service);
    private final Ec2StoredResourceArns reader = reader(handler, null);

    @Test
    void aLaunchTellsTheInstanceItMakesOfTheTypeAndEbsOptimizationItGives() {
        Instance plain = only(Instance.class, planned("RunInstances", "ImageId", IMAGE));
        assertEquals(List.of("t2.micro", false), keys(plain));
        assertNull(plain.getInstanceId());
        assertEquals(List.of("t3.large", true), keys(only(Instance.class, planned("RunInstances", "ImageId", IMAGE,
                "InstanceType", "t3.large", "EbsOptimized", "true"))));

        // The template's type and EBS optimization where the request gives none of its own, the request's over them.
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        data.setInstanceType("m5.large");
        data.setEbsOptimized(true);
        String template = service.createLaunchTemplate(REGION, "told-instance", data, List.of()).getLaunchTemplateId();
        assertEquals(List.of("m5.large", true), keys(only(Instance.class, planned("RunInstances",
                "LaunchTemplate.LaunchTemplateId", template))));
        assertEquals(List.of("c5.large", false), keys(only(Instance.class, planned("RunInstances",
                "LaunchTemplate.LaunchTemplateId", template, "InstanceType", "c5.large", "EbsOptimized", "false"))));
        assertStoredNothing();
    }

    @Test
    void aLaunchTellsTheInterfaceItMakesWhereItIsPlacedAndTheSubnetAndGroupsItUses() {
        service.ensureDefaultResources(REGION);
        String defaultGroup = Ec2Service.defaultSecurityGroupId(REGION, ACCOUNT);
        // No subnet and no zone: the first zone's default subnet, in the default VPC, with its default group.
        PlannedResources.Plan plain = planned("RunInstances", "ImageId", IMAGE);
        NetworkInterface made = only(NetworkInterface.class, plain);
        assertNull(made.getNetworkInterfaceId());
        assertEquals(List.of(Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT), Ec2Service.defaultVpcId(REGION, ACCOUNT),
                REGION + "a"), placement(made));
        assertEquals(List.of(Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT), defaultGroup), used(plain));

        // A subnet of another VPC: the interface in it, and that VPC's default group.
        Vpc other = service.createVpc(REGION, "10.20.0.0/16", false);
        Subnet placed = service.createSubnet(REGION, other.getVpcId(), "10.20.1.0/24", REGION + "b");
        String otherDefault = service.defaultSecurityGroupOf(REGION, other.getVpcId()).orElseThrow().getGroupId();
        PlannedResources.Plan inSubnet = planned("RunInstances", "ImageId", IMAGE, "SubnetId", placed.getSubnetId());
        assertEquals(List.of(placed.getSubnetId(), other.getVpcId(), REGION + "b"),
                placement(only(NetworkInterface.class, inSubnet)));
        assertEquals(List.of(placed.getSubnetId(), otherDefault), used(inSubnet));
        // A zone: its default subnet. A group it names in place of the default one.
        assertEquals(List.of(Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT), Ec2Service.defaultVpcId(REGION, ACCOUNT),
                REGION + "b"), placement(only(NetworkInterface.class, planned("RunInstances", "ImageId", IMAGE,
                "Placement.AvailabilityZone", REGION + "b"))));
        String web = service.createSecurityGroup(REGION, "web", "web", other.getVpcId()).getGroupId();
        assertEquals(List.of(placed.getSubnetId(), web), used(planned("RunInstances", "ImageId", IMAGE,
                "SubnetId", placed.getSubnetId(), "SecurityGroupId.1", web)));

        // Placed on an existing interface, which brings its own groups, a launch makes none and applies none: it uses
        // the interface's subnet.
        String existing = service.createNetworkInterface(REGION, placed.getSubnetId(), null, null, null, List.of(),
                List.of()).getNetworkInterfaceId();
        PlannedResources.Plan onExisting = planned("RunInstances", "ImageId", IMAGE,
                "NetworkInterface.1.NetworkInterfaceId", existing, "NetworkInterface.1.DeviceIndex", "0");
        assertEquals(List.of(), records(NetworkInterface.class, onExisting));
        assertEquals(List.of(placed.getSubnetId()), used(onExisting));
        // A launch the handler refuses tells nothing: a subnet the caller holds none of.
        PlannedResources.Plan refused = planned("RunInstances", "ImageId", IMAGE, "SubnetId", "subnet-0none");
        assertEquals(List.of(), refused.made());
        assertEquals(List.of(), refused.used());
        assertStoredNothing();
    }

    @Test
    void aLaunchTellsEachVolumeItsImageAndMappingsGiveIt() {
        service.ensureDefaultResources(REGION);
        Volume root = only(Volume.class, planned("RunInstances", "ImageId", IMAGE));
        assertFalse(root.isEncrypted());
        assertNull(root.getVolumeId());
        assertEquals(REGION + "a", root.getAvailabilityZone());
        assertEquals("in-use", root.getState());

        Volume encrypted = only(Volume.class, planned("RunInstances", "ImageId", IMAGE,
                "Placement.AvailabilityZone", REGION + "b", "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.Ebs.Encrypted", "true"));
        assertTrue(encrypted.isEncrypted());
        assertEquals(Ec2EbsEncryptionService.AWS_MANAGED_KEY_ALIAS, encrypted.getKmsKeyId());
        assertEquals(REGION + "b", encrypted.getAvailabilityZone());

        // A data volume from an encrypted snapshot is encrypted, beside the image's root that is not.
        Volume source = service.createVolume(REGION, REGION + "a", "gp3", 20, true, 0, null, null, List.of());
        String snapshot = service.createSnapshot(REGION, source.getVolumeId(), null, List.of(), false).getSnapshotId();
        List<Volume> both = records(Volume.class, planned("RunInstances", "ImageId", IMAGE,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf", "BlockDeviceMapping.1.Ebs.SnapshotId", snapshot));
        assertEquals(List.of(false, true), both.stream().map(Volume::isEncrypted).toList());
        assertEquals(20, both.get(1).getSize());
        assertEquals("/dev/sdf", both.get(1).getAttachments().getFirst().getDevice());

        // A snapshot the account holds none of refuses the launch once it has told the rest: its volumes come last.
        PlannedResources.Plan noSnapshot = planned("RunInstances", "ImageId", IMAGE, "BlockDeviceMapping.1.DeviceName",
                "/dev/sdf", "BlockDeviceMapping.1.Ebs.SnapshotId", "snap-0none");
        assertEquals(1, records(Instance.class, noSnapshot).size());
        assertEquals(List.of(), records(Volume.class, noSnapshot));
        assertEquals(1, XmlParser.extractAll(ok(handler, "DescribeVolumes"), "volumeId").size());
    }

    @Test
    void aLaunchRefusedForWhatEc2HoldsNowStillTellsTheInstanceItMakes() {
        service.ensureDefaultResources(REGION);
        // Held to a Capacity Reservation none matches: refused for capacity, after the instance is told.
        assertEquals(List.of("t2.micro", false), keys(only(Instance.class, planned("RunInstances", "ImageId", IMAGE,
                "CapacityReservationSpecification.CapacityReservationPreference", "capacity-reservations-only"))));

        // Onto an existing interface another launch has taken, as a ClientToken retry of that launch finds it: the
        // retry is answered with the first launch, and its dry run is refused for the interface after its tell.
        String existing = service.createNetworkInterface(REGION, Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT),
                null, null, null, List.of(), List.of()).getNetworkInterfaceId();
        String[] onExisting = {"ImageId", IMAGE, "InstanceType", "t3.large", "ClientToken", "retried", "MinCount", "1",
                "MaxCount", "1", "NetworkInterface.1.NetworkInterfaceId", existing,
                "NetworkInterface.1.DeviceIndex", "0"};
        ok(handler, "RunInstances", onExisting);
        PlannedResources.Plan retry = planned("RunInstances", onExisting);
        assertEquals(List.of("t3.large", false), keys(only(Instance.class, retry)));
        assertEquals(List.of(Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT)), used(retry));
    }

    @Test
    void aCreateVolumeTellsTheVolumeItMakes() {
        Volume made = only(Volume.class, planned("CreateVolume", "AvailabilityZone", REGION + "b", "Size", "10",
                "Encrypted", "true"));
        assertNull(made.getVolumeId());
        assertEquals(10, made.getSize());
        assertTrue(made.isEncrypted());
        assertEquals(REGION + "b", made.getAvailabilityZone());
        // One the handler refuses tells nothing.
        assertEquals(List.of(), planned("CreateVolume", "AvailabilityZone", REGION + "b", "Size", "10",
                "SnapshotId", "snap-0none").made());
        assertEquals(List.of(), XmlParser.extractAll(ok(handler, "DescribeVolumes"), "volumeId"));
    }

    @Test
    void aFleetTellsEachLaunchAndWhatEachItsCapacityReachesMakes() {
        service.ensureDefaultResources(REGION);
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        data.setInstanceType("m5.large");
        data.setEbsOptimized(true);
        String template = service.createLaunchTemplate(REGION, "told-fleet", data, List.of()).getLaunchTemplateId();
        String[] fleet = {"LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1",
                "LaunchTemplateConfigs.1.Overrides.1.SubnetId", Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT),
                "LaunchTemplateConfigs.1.Overrides.2.AvailabilityZone", REGION + "c",
                "LaunchTemplateConfigs.1.Overrides.2.BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "LaunchTemplateConfigs.1.Overrides.2.BlockDeviceMapping.1.Ebs.VolumeSize", "200"};

        PlannedResources.Plan plan = planned("CreateFleet", with(fleet,
                "TargetCapacitySpecification.TotalTargetCapacity", "2"));
        // Each launch names the template as its config does.
        assertEquals(2, plan.launches().size());
        assertEquals(List.of(template, "1"), List.of(
                RecordMembers.scalar(plan.launches().getFirst().thing(), "LaunchTemplateId"),
                RecordMembers.scalar(plan.launches().getFirst().thing(), "Version")));
        // Each launch's instance where its override places it, of the template's type, never EBS-optimized.
        List<Instance> instances = RequestResources.madeRecords("ec2:CreateFleet", "instance", plan).stream()
                .map(Instance.class::cast).toList();
        assertEquals(List.of(List.of("m5.large", false), List.of("m5.large", false)),
                instances.stream().map(Ec2PlannedResourcesTest::keys).toList());
        assertEquals(List.of(REGION + "b", REGION + "c"),
                instances.stream().map(instance -> instance.getPlacement().getAvailabilityZone()).toList());
        // The fleet's own volume is the one an override defines; each launch's root is its launch's own.
        List<Object> defined = RequestResources.madeRecords("ec2:CreateFleet", "volume", plan);
        assertEquals(1, defined.size());
        assertEquals(200, ((Volume) defined.getFirst()).getSize());
        assertEquals(REGION + "c", ((Volume) defined.getFirst()).getAvailabilityZone());
        assertEquals(List.of(false, false, true), plan.launches().getLast().made().stream()
                .filter(made -> made.record() instanceof Volume || made.record() instanceof NetworkInterface)
                .map(PlannedResources.Made::defined).toList());

        // A launch past the fleet's capacity is told, making nothing.
        PlannedResources.Plan one = planned("CreateFleet", with(fleet,
                "TargetCapacitySpecification.TotalTargetCapacity", "1"));
        assertEquals(2, one.launches().size());
        assertEquals(List.of(), one.launches().getLast().made());
        assertEquals(List.of(), RequestResources.madeRecords("ec2:CreateFleet", "volume", one));
        // A fleet the handler refuses tells nothing: no capacity, or a template the caller holds none of.
        assertEquals(List.of(), planned("CreateFleet", with(fleet,
                "TargetCapacitySpecification.TotalTargetCapacity", "0")).launches());
        assertEquals(List.of(), planned("CreateFleet",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", "lt-0none",
                "TargetCapacitySpecification.TotalTargetCapacity", "1").launches());
        assertStoredNothing();
    }

    @Test
    void aRequestIsAskedOfItsOwnActionOnceForTheRequest() {
        Map<String, String> launch = request("RunInstances", "ImageId", IMAGE);
        // Asked as another action, a request tells nothing of its own.
        assertSame(PlannedResources.Plan.NONE, reader.planned("ec2:CreateTags", launch, REGION));
        assertSame(PlannedResources.Plan.NONE, reader.planned("ec2:RunInstances", Map.of("ImageId", IMAGE), REGION));

        Ec2QueryHandler asked = spy(handler);
        Ec2StoredResourceArns inRequest = reader(asked, new Ec2LaunchTemplateSelections());
        PlannedResources.Plan first = inRequest.planned("ec2:RunInstances", launch, REGION);
        assertSame(first, inRequest.planned("ec2:RunInstances", launch, REGION));
        verify(asked, times(1)).handle(eq("RunInstances"), any(MultivaluedMap.class), eq(REGION));
    }

    /** A reader asking {@code handler}, in a request keeping its reads in {@code selections}, null for outside one. */
    private Ec2StoredResourceArns reader(Ec2QueryHandler handler, Ec2LaunchTemplateSelections selections) {
        return new Ec2StoredResourceArns(service, new RegionResolver(REGION, ACCOUNT),
                Ec2ServiceFixtures.resolving(handler), selections == null ? Ec2ServiceFixtures.outsideRequest()
                        : Ec2ServiceFixtures.resolving(selections));
    }

    private PlannedResources.Plan planned(String action, String... params) {
        return reader.planned("ec2:" + action, request(action, params), REGION);
    }

    private static Map<String, String> request(String action, String... params) {
        Map<String, String> request = new LinkedHashMap<>();
        request.put("Action", action);
        for (int i = 0; i < params.length; i += 2) {
            request.put(params[i], params[i + 1]);
        }
        return request;
    }

    private static String[] with(String[] params, String... more) {
        String[] all = new String[params.length + more.length];
        System.arraycopy(params, 0, all, 0, params.length);
        System.arraycopy(more, 0, all, params.length, more.length);
        return all;
    }

    private static <T> List<T> records(Class<T> type, PlannedResources.Plan plan) {
        return plan.made().stream().map(PlannedResources.Made::record).filter(type::isInstance).map(type::cast)
                .toList();
    }

    private static <T> T only(Class<T> type, PlannedResources.Plan plan) {
        List<T> found = records(type, plan);
        assertEquals(1, found.size(), String.valueOf(plan));
        return found.getFirst();
    }

    /** The subnets and groups the plan says the request uses, by id, subnets first. */
    private static List<String> used(PlannedResources.Plan plan) {
        return plan.used().stream().map(used -> used instanceof Subnet subnet ? subnet.getSubnetId()
                : ((SecurityGroup) used).getGroupId()).toList();
    }

    private static List<Object> keys(Instance made) {
        return List.of(made.getInstanceType(), made.isEbsOptimized());
    }

    private static List<String> placement(NetworkInterface made) {
        return List.of(made.getSubnetId(), made.getVpcId(), made.getAvailabilityZone());
    }

    private void assertStoredNothing() {
        assertEquals(List.of(), XmlParser.extractAll(ok(handler, "DescribeInstances"), "instanceId"));
    }
}
