package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.LaunchTemplateData;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.anyParamStartsWith;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.boolParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;

/**
 * What RunInstances takes from its launch template beside the request's own parameters, read by the launch and by its
 * authorization alike, so that IAM checks the resources the launch applies: the template's image, key pair, security
 * groups, primary network interface and capacity reservation, and the instance type and EBS optimization of the
 * instances it makes, each where the request gives none of its own. A
 * template's other resources (its placement group, license configurations, other interfaces) are not applied by the
 * launch, and are not taken, nor are its security groups or subnet where the launch uses an existing interface, which
 * brings its own ({@code Ec2Service.runInstances}).
 */
final class Ec2LaunchTemplateInputs {

    private Ec2LaunchTemplateInputs() {
    }

    /**
     * The parts of {@code template} a launch whose own parameters are {@code request} takes: the image and key pair
     * where the request gives none that is not blank; the template's security groups (its own, else its interfaces')
     * where the request gives none ({@link #requestSecurityGroupIds}) and the launch uses no existing interface; its
     * primary interface, without its groups, which travel as the launch's, and without its subnet where it names an
     * existing interface, where the request sends no interface; its capacity reservation where the request sends
     * none; and its instance type and EBS optimization where the request gives none that is not blank.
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
        return taken;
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
     * The block device mappings a launch applies: the request's own ({@code own}) merged over those of its
     * {@code template}, device by device; {@code own} where the launch has no template.
     */
    static List<LaunchTemplateData.BlockDeviceMapping> launchMappings(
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

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
