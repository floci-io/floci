package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.anyParamStartsWith;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.boolParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;

/**
 * What RunInstances takes from its launch template beside the request's own parameters, read by the launch and by its
 * authorization alike, so that IAM checks the resources the launch applies: the template's image, key pair, security
 * groups, primary network interface and capacity reservation, the snapshots its block device mappings make volumes
 * from, and the instance type and EBS optimization of the instances it makes, each where the request gives none of
 * its own. A
 * template's other resources (its placement group, license configurations, other interfaces) are not applied by the
 * launch, and are not taken, nor are its security groups or subnet where the launch uses an existing interface, which
 * brings its own ({@code Ec2Service.runInstances}). And what each launch of a fleet takes from its config's launch
 * template beside the config's override, read by the fleet and by its authorization alike ({@link #fleetConfigs},
 * {@link #fleetTaken}).
 */
public final class Ec2LaunchTemplateInputs {

    private Ec2LaunchTemplateInputs() {
    }

    /**
     * The parts of {@code template} a launch whose own parameters are {@code request} takes: the image and key pair
     * where the request gives none that is not blank; the template's security groups (its own, else its interfaces')
     * where the request gives none ({@link #requestSecurityGroupIds}) and the launch uses no existing interface; its
     * primary interface, without its groups, which travel as the launch's, and without its subnet where it names an
     * existing interface, where the request sends no interface; its capacity reservation where the request sends
     * none; its block device mappings, as the launch applies them, for each device the request gives no snapshot of
     * its own ({@link #takenMappings}); and its instance type and EBS optimization where the request gives none that
     * is not blank.
     */
    static LaunchTemplateData taken(LaunchTemplateData template, MultivaluedMap<String, String> request) {
        LaunchTemplateData taken = new LaunchTemplateData();
        if (!isSet(request.getFirst("ImageId"))) {
            taken.setImageId(template.getImageId());
        }
        if (!isSet(request.getFirst("KeyName"))) {
            taken.setKeyName(template.getKeyName());
        }
        LaunchTemplateData.NetworkInterface primary = template.primaryNetworkInterface();
        boolean templateInterface = primary != null && !suppliesInterfaces(request);
        boolean existingInterface = isSet(request.getFirst("NetworkInterface.1.NetworkInterfaceId"))
                || templateInterface && isSet(primary.getNetworkInterfaceId());
        if (requestSecurityGroupIds(request).isEmpty() && !existingInterface) {
            taken.setSecurityGroupIds(new ArrayList<>(template.effectiveSecurityGroupIds()));
        }
        if (templateInterface) {
            LaunchTemplateData.NetworkInterface placed = new LaunchTemplateData.NetworkInterface();
            placed.setDeviceIndex(0);
            placed.setSubnetId(existingInterface ? null : primary.getSubnetId());
            placed.setPrivateIpAddress(primary.getPrivateIpAddress());
            placed.setDescription(primary.getDescription());
            placed.setAssociatePublicIpAddress(primary.getAssociatePublicIpAddress());
            placed.setNetworkInterfaceId(primary.getNetworkInterfaceId());
            taken.setNetworkInterfaces(new ArrayList<>(List.of(placed)));
        }
        if (request.keySet().stream().noneMatch(name -> name.startsWith("CapacityReservationSpecification."))) {
            taken.setCapacityReservationSpecification(template.getCapacityReservationSpecification());
        }
        if (!isSet(request.getFirst("InstanceType"))) {
            taken.setInstanceType(template.getInstanceType());
        }
        if (boolParam(request, "EbsOptimized") == null) {
            taken.setEbsOptimized(template.getEbsOptimized());
        }
        taken.setBlockDeviceMappings(takenMappings(template, blockDeviceMappings(request, "")));
        return taken;
    }

    /**
     * The block device mappings a launch whose own are {@code own} (a request's, a fleet override's) applies from
     * {@code template}, each as the launch merges it ({@link #launchMappings}): those of each device its own map with
     * no snapshot of their own, so the snapshot each gives is the template's. None where the launch refuses its
     * mappings, making no volume.
     */
    private static List<LaunchTemplateData.BlockDeviceMapping> takenMappings(
            LaunchTemplateData template, List<LaunchTemplateData.BlockDeviceMapping> own) {
        Optional<List<LaunchTemplateData.BlockDeviceMapping>> applied = appliedMappings(template, own);
        if (applied.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> snapshotted = Ec2Service.spelledAs(template.getBlockDeviceMappings(), own).stream()
                .filter(mapping -> mapping.getEbs() != null && mapping.getEbs().getSnapshotId() != null)
                .map(LaunchTemplateData.BlockDeviceMapping::getDeviceName).collect(Collectors.toSet());
        return applied.get().stream().filter(mapping -> !snapshotted.contains(mapping.getDeviceName()))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /**
     * The security groups a launch request gives: its {@code SecurityGroupId.N}, numbered from 1 to the first missing
     * number, else those of its first interface where that one is the primary (device index 0, or none given), the
     * shape Terraform's {@code aws_instance} sends.
     */
    static List<String> requestSecurityGroupIds(MultivaluedMap<String, String> request) {
        List<String> own = Ec2QueryProtocol.getList(request, "SecurityGroupId");
        if (!own.isEmpty()) {
            return own;
        }
        return primary(request.getFirst("NetworkInterface.1.DeviceIndex"))
                ? Ec2QueryProtocol.getList(request, "NetworkInterface.1.SecurityGroupId") : List.of();
    }

    /**
     * Whether an interface of the device index is the primary, as the handler reads the number: none, or 0. A value
     * that is no integer, which the handler refuses, is none here.
     */
    private static boolean primary(String deviceIndex) {
        if (deviceIndex == null || deviceIndex.isEmpty()) {
            return true;
        }
        try {
            return Integer.parseInt(deviceIndex) == 0;
        } catch (NumberFormatException refused) {
            return true;
        }
    }

    /** The subnet a launch request names: its {@code SubnetId}, else its first interface's, as the handler reads it. */
    static String requestSubnetId(MultivaluedMap<String, String> request) {
        String subnetId = request.getFirst("SubnetId");
        return subnetId != null ? subnetId : request.getFirst("NetworkInterface.1.SubnetId");
    }

    public static void validateInstanceGroups(boolean instanceGroups, boolean anyInterfaces) {
        if (instanceGroups && anyInterfaces) {
            throw new AwsException("InvalidParameterCombination",
                    "Network interfaces and an instance-level security groups may not be specified on the same request", 400);
        }
    }

    public static void validateInstancePlacement(String subnetId, String instancePrivateIp, boolean anyInterfaces) {
        if (subnetId != null && anyInterfaces) {
            throw new AwsException("InvalidParameterCombination",
                    "Network interfaces and an instance-level subnet ID may not be specified on the same request", 400);
        }
        if (instancePrivateIp != null && anyInterfaces) {
            throw new AwsException("InvalidParameterCombination",
                    "Network interfaces and an instance-level private IP address may not be specified on the same request", 400);
        }
    }

    public static void validateInterfaceDeletion(String networkInterfaceId, Boolean deleteOnTermination) {
        // AWS only allows DeleteOnTermination=true for a newly created interface.
        if (Boolean.TRUE.equals(deleteOnTermination) && isSet(networkInterfaceId)) {
            throw new AwsException("InvalidParameterCombination",
                    "You can specify true for DeleteOnTermination only when creating a new network interface.", 400);
        }
    }

    /** Whether a launch request sends a network interface of its own, which the template's then do not place. */
    static boolean suppliesInterfaces(MultivaluedMap<String, String> request) {
        return request.keySet().stream().anyMatch(name -> name.startsWith("NetworkInterface."));
    }

    /**
     * The block device mappings a launch request gives, its own {@code BlockDeviceMapping.N} for an empty
     * {@code prefix}, else those of the launch template data under it.
     */
    static List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings(MultivaluedMap<String, String> p,
                                                                          String prefix) {
        List<LaunchTemplateData.BlockDeviceMapping> mappings = new ArrayList<>();
        for (int i = 1; ; i++) {
            // An empty prefix reads RunInstances' own top-level BlockDeviceMapping.N members.
            String base = (prefix.isEmpty() ? "" : prefix + ".") + "BlockDeviceMapping." + i;
            if (!anyParamStartsWith(p, base + ".")) {
                break;
            }
            LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
            mapping.setDeviceName(p.getFirst(base + ".DeviceName"));
            mapping.setVirtualName(p.getFirst(base + ".VirtualName"));
            mapping.setNoDevice(p.getFirst(base + ".NoDevice"));
            if (anyParamStartsWith(p, base + ".Ebs.")) {
                LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
                ebs.setEncrypted(boolParam(p, base + ".Ebs.Encrypted"));
                ebs.setDeleteOnTermination(boolParam(p, base + ".Ebs.DeleteOnTermination"));
                ebs.setIops(intParam(p, base + ".Ebs.Iops"));
                ebs.setKmsKeyId(p.getFirst(base + ".Ebs.KmsKeyId"));
                ebs.setSnapshotId(p.getFirst(base + ".Ebs.SnapshotId"));
                ebs.setVolumeSize(intParam(p, base + ".Ebs.VolumeSize"));
                ebs.setVolumeType(p.getFirst(base + ".Ebs.VolumeType"));
                ebs.setThroughput(intParam(p, base + ".Ebs.Throughput"));
                mapping.setEbs(ebs);
            }
            mappings.add(mapping);
        }
        return mappings;
    }

    /**
     * The block device mappings a launch whose own are {@code own} applies from {@code template}, as
     * {@link #launchMappings} merges them; empty where the launch refuses them, making no volume.
     */
    static Optional<List<LaunchTemplateData.BlockDeviceMapping>> appliedMappings(
            LaunchTemplateData template, List<LaunchTemplateData.BlockDeviceMapping> own) {
        try {
            return Optional.of(launchMappings(template, own));
        } catch (AwsException expected) {
            // The launch refuses the same mappings itself, so it makes no volume and takes no snapshot to check.
            return Optional.empty();
        }
    }

    /**
     * The block device mappings a launch applies: the request's own ({@code own}) merged over those of its
     * {@code template}, device by device; {@code own} where the launch has no template.
     */
    public static List<LaunchTemplateData.BlockDeviceMapping> launchMappings(
            LaunchTemplateData template, List<LaunchTemplateData.BlockDeviceMapping> own) {
        if (template == null) {
            return own;
        }
        // Checked on each side before the merge, which would fold a device named twice into one;
        // a request entry spelling a template device differently ("xvdf") then merges into it.
        Ec2Service.requireValidLaunchDevices(template.getBlockDeviceMappings());
        Ec2Service.requireValidLaunchDevices(own);
        return LaunchTemplateData.BlockDeviceMapping.merge(template.getBlockDeviceMappings(),
                Ec2Service.spelledAs(template.getBlockDeviceMappings(), own));
    }

    /**
     * The metadata options a request sends under {@code prefix} (RunInstances' {@code MetadataOptions.}, a launch
     * template's, ModifyInstanceMetadataOptions' own), each field null where it sends none, so that a template's or
     * the launch default applies ({@link #launchMetadataOptions}).
     */
    static LaunchTemplateData.MetadataOptions metadataOptions(MultivaluedMap<String, String> p, String prefix) {
        LaunchTemplateData.MetadataOptions options = new LaunchTemplateData.MetadataOptions();
        options.setHttpTokens(p.getFirst(prefix + "HttpTokens"));
        options.setHttpPutResponseHopLimit(intParam(p, prefix + "HttpPutResponseHopLimit"));
        options.setHttpEndpoint(p.getFirst(prefix + "HttpEndpoint"));
        options.setHttpProtocolIpv6(p.getFirst(prefix + "HttpProtocolIpv6"));
        options.setInstanceMetadataTags(p.getFirst(prefix + "InstanceMetadataTags"));
        return options;
    }

    /**
     * The metadata options a launch applies: those it sends ({@code own}) merged over those of its {@code template},
     * field by field; {@code own} where the launch has no template or the template gives none. The launch defaults
     * fill the rest when the instance is made ({@code Ec2Service.runInstances}).
     */
    static LaunchTemplateData.MetadataOptions launchMetadataOptions(LaunchTemplateData template,
                                                                    LaunchTemplateData.MetadataOptions own) {
        return template == null || template.getMetadataOptions() == null ? own
                : LaunchTemplateData.MetadataOptions.merge(template.getMetadataOptions(), own);
    }

    /**
     * The instance type a launch applies: its own, else its launch template's ({@link #taken}), else none, for
     * {@link Ec2Service#runInstances} to give its default. The launch and IAM's check of the instances it makes both
     * read it here, so they agree.
     */
    static String instanceType(MultivaluedMap<String, String> request, LaunchTemplateData taken) {
        String own = request.getFirst("InstanceType");
        return isSet(own) || taken == null ? own : taken.getInstanceType();
    }

    /**
     * The EBS optimization a launch applies: its own, else its launch template's ({@link #taken}), else null where
     * neither gives one. Read by the launch and by IAM's check of the instances it makes, as {@link #instanceType} is.
     */
    static Boolean ebsOptimized(MultivaluedMap<String, String> request, LaunchTemplateData taken) {
        Boolean own = boolParam(request, "EbsOptimized");
        return own != null || taken == null ? own : taken.getEbsOptimized();
    }

    /**
     * One override of a fleet's config: the parameters the fleet's launch reads from it in place of its launch
     * template's, its block device mappings merged over the template's ({@link #launchMappings}).
     */
    record FleetOverride(String instanceType, String imageId, String subnetId, String availabilityZone,
                         List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings) {

        /** The override of a config giving none, whose launch takes its template's parameters alone. */
        static final FleetOverride NONE = new FleetOverride(null, null, null, null);

        FleetOverride(String instanceType, String imageId, String subnetId, String availabilityZone) {
            this(instanceType, imageId, subnetId, availabilityZone, List.of());
        }
    }

    /**
     * A config of a fleet: the launch template it names, by its id, its name and the version, as the request sends
     * them, and its overrides, each launching apart; none where it gives none.
     */
    record FleetConfig(String launchTemplateId, String launchTemplateName, String version,
                       List<FleetOverride> overrides) {

        /** The overrides the config launches with: its own, else one giving nothing. */
        List<FleetOverride> launches() {
            return overrides.isEmpty() ? List.of(FleetOverride.NONE) : overrides;
        }
    }

    /**
     * The configs of a request of {@code operation} (CreateFleet's), under the wire name the generated IAM table reads
     * them by, as the fleet launches them: numbered from 1 to the first the request sends nothing of, each with its
     * overrides numbered from 1 to the first giving none of an instance type, an image, a subnet, an availability zone
     * and a block device mapping.
     */
    static List<FleetConfig> fleetConfigs(String operation, MultivaluedMap<String, String> p) {
        String configs = RequestResources.ec2WireName(operation, "LaunchTemplateConfigs")
                .orElseThrow(() -> new IllegalStateException("The IAM request resources table gives " + operation
                        + "'s LaunchTemplateConfigs no wire name"));
        List<FleetConfig> found = new ArrayList<>();
        for (int i = 1; anyParamStartsWith(p, configs + "." + i + "."); i++) {
            String base = configs + "." + i;
            List<FleetOverride> overrides = new ArrayList<>();
            for (int j = 1; ; j++) {
                String overrideBase = base + ".Overrides." + j;
                FleetOverride override = new FleetOverride(p.getFirst(overrideBase + ".InstanceType"),
                        p.getFirst(overrideBase + ".ImageId"), p.getFirst(overrideBase + ".SubnetId"),
                        p.getFirst(overrideBase + ".AvailabilityZone"),
                        List.copyOf(blockDeviceMappings(p, overrideBase)));
                if (override.equals(FleetOverride.NONE)) {
                    break;
                }
                overrides.add(override);
            }
            found.add(new FleetConfig(p.getFirst(base + ".LaunchTemplateSpecification.LaunchTemplateId"),
                    p.getFirst(base + ".LaunchTemplateSpecification.LaunchTemplateName"),
                    p.getFirst(base + ".LaunchTemplateSpecification.Version"), List.copyOf(overrides)));
        }
        return List.copyOf(found);
    }

    /**
     * The instance type a fleet's launch with {@code override} launches: the override's where it gives one that is not
     * blank, else its template's.
     */
    static String fleetInstanceType(LaunchTemplateData template, FleetOverride override) {
        return isSet(override.instanceType()) ? override.instanceType() : template.getInstanceType();
    }

    /**
     * The launch a fleet makes its instance numbered {@code instance} with, counting from 0: its {@code launches} in
     * turn, starting again from the first.
     */
    static <T> T fleetLaunchAt(List<T> launches, int instance) {
        return launches.get(instance % launches.size());
    }

    /**
     * The parts of {@code template} a fleet's launch with {@code override} takes: the image where the override gives
     * none that is not blank; the key pair; the security groups (its own, else its interfaces'); the subnet it takes
     * ({@link #fleetTemplateSubnetId}) where the override gives none that is not blank, as its primary interface's; its
     * capacity reservation; and its block device mappings, as the launch merges its override's over them, for each
     * device its override gives no snapshot of its own ({@link #takenMappings}), the snapshots of which the launch
     * makes volumes from. A fleet places no launch on an interface its template names.
     */
    static LaunchTemplateData fleetTaken(LaunchTemplateData template, FleetOverride override) {
        LaunchTemplateData taken = new LaunchTemplateData();
        if (!isSet(override.imageId())) {
            taken.setImageId(template.getImageId());
        }
        taken.setKeyName(template.getKeyName());
        taken.setSecurityGroupIds(new ArrayList<>(template.effectiveSecurityGroupIds()));
        String subnetId = fleetTemplateSubnetId(template);
        if (!isSet(override.subnetId()) && subnetId != null) {
            LaunchTemplateData.NetworkInterface placed = new LaunchTemplateData.NetworkInterface();
            placed.setDeviceIndex(0);
            placed.setSubnetId(subnetId);
            taken.setNetworkInterfaces(new ArrayList<>(List.of(placed)));
        }
        taken.setCapacityReservationSpecification(template.getCapacityReservationSpecification());
        taken.setBlockDeviceMappings(takenMappings(template, override.blockDeviceMappings()));
        return taken;
    }

    /**
     * Where a fleet's launch is placed, as the fleet places it and IAM's check of the instances it makes reads it: in
     * its override's zone, else, where its override names a subnet, that subnet's, else in its template's zone, else
     * its template subnet's ({@link #fleetTemplateSubnetId}). The subnet is its override's, else its template's.
     */
    static FleetPlacement fleetPlacement(LaunchTemplateData template, FleetOverride override) {
        String subnetId = isSet(override.subnetId()) ? override.subnetId() : fleetTemplateSubnetId(template);
        String zone = isSet(override.availabilityZone()) || isSet(override.subnetId()) || template.getPlacement() == null
                ? override.availabilityZone() : template.getPlacement().getAvailabilityZone();
        return new FleetPlacement(isSet(zone) ? zone : null, subnetId);
    }

    /**
     * Where a fleet's launch is placed ({@link #fleetPlacement}): in the zone it names, null for none, else in the
     * subnet's, null for none, else where a launch naming neither is placed.
     */
    record FleetPlacement(String availabilityZone, String subnetId) {
    }

    /**
     * The subnet a fleet's launch takes from {@code template}: its primary interface's (device index 0), else the
     * first of its interfaces naming one; null where none does.
     */
    static String fleetTemplateSubnetId(LaunchTemplateData template) {
        LaunchTemplateData.NetworkInterface primary = template.primaryNetworkInterface();
        if (primary != null && isSet(primary.getSubnetId())) {
            return primary.getSubnetId();
        }
        return template.getNetworkInterfaces().stream()
                .map(LaunchTemplateData.NetworkInterface::getSubnetId)
                .filter(Ec2LaunchTemplateInputs::isSet)
                .findFirst()
                .orElse(null);
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
