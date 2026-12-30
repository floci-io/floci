package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

/**
 * Resolves EC2 names, attachments, and IAM instance profile and network ACL associations, the resource a record it
 * holds gives in the member the request-resources table names, and reads the tags of the resource an ARN names.
 */
@ApplicationScoped
public class Ec2StoredResourceArns implements StoredResourceArns {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder().build();

    private final Ec2Service ec2;
    private final RegionResolver regionResolver;

    @Inject
    public Ec2StoredResourceArns(Ec2Service ec2, RegionResolver regionResolver) {
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "ec2";
    }

    @Override
    public Map<String, String> storedTags(String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return Map.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String[] parts = arn.resource().split("/", 2);
        if (!"ec2".equals(arn.service()) || parts.length != 2 || parts[1].isEmpty()
                || resource.contains("*") || resource.contains("?")) {
            return Map.of();
        }
        String account = arn.accountId().isEmpty() ? regionResolver.getAccountId() : arn.accountId();
        String region = arn.region().isEmpty() ? regionResolver.getRegion() : arn.region();
        String id = parts[1];
        if ("key-pair".equals(parts[0])) {
            // A key pair's ARN names it by its name; its tags are kept under its id.
            Optional<String> keyPairId = ec2.keyPairId(account, region, id);
            if (keyPairId.isEmpty()) {
                return Map.of();
            }
            id = keyPairId.get();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (Tag tag : ec2.resourceTags(account, region, id)) {
            tags.put(tag.getKey(), tag.getValue() == null ? "" : tag.getValue());
        }
        return tags;
    }

    /**
     * The ARN of the resource the caller's record named by {@code value} gives in its {@code described} member, filled
     * by the structure key the request-resources table reads from that member of an EC2 type's record (a peering
     * connection's {@code AccepterVpcInfo}, by {@code ec2:AccepterVpc}: the accepter VPC, in its own Region and
     * account), as EC2 holds the record of that type for the caller ({@link Ec2Service#heldResources}, a read that
     * writes nothing). Empty when no type's key reads that member, the caller holds no such record, as for a
     * connection the caller does not see from the Region, which the handler refuses, or the structure leaves out a
     * field the ARN needs.
     */
    @Override
    public Optional<String> described(String member, String value, String described, JsonNode request,
                                      String region) {
        return RequestResources.describedArn(namespace(), described,
                type -> ec2.heldResources(region, type, List.of(value)).get(value), region, ec2.callerAccountId(),
                regionResolver::partitionForRegion);
    }

    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        if (("instance".equals(type) || "network-interface".equals(type)) && names.size() == 1) {
            return ec2.networkInterfaceAttachmentArns(region, names.getFirst()).stream()
                    .filter(arn -> AwsArnUtils.parse(arn).resource().startsWith(type + "/"))
                    .findFirst();
        }
        return find(type, names, region);
    }

    /**
     * As {@link #findByMembers(String, List, String)}, and the instance an IAM instance profile association links,
     * which ReplaceIamInstanceProfileAssociation and DisassociateIamInstanceProfile name by its {@code AssociationId},
     * and the subnet a network ACL association links, which ReplaceNetworkAclAssociation names so, as EC2 holds each
     * for the caller; none for an association it does not hold, which the handler refuses.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        boolean association = List.of("AssociationId").equals(members) && names.size() == 1;
        if (association && "instance".equals(type)) {
            return ec2.iamInstanceProfileAssociationInstanceArn(region, names.getFirst());
        }
        if (association && "subnet".equals(type)) {
            return ec2.networkAclAssociationSubnetArn(region, names.getFirst());
        }
        return findByMembers(type, names, region);
    }

    /**
     * Of the data of the version of a launch template a launch names by its id, its name and its version, what the
     * launch takes beside its own parameters ({@link Ec2LaunchTemplateInputs#taken}), as RunInstances applies it.
     */
    @Override
    public Optional<JsonNode> parameters(String type, Map<String, String> names, Map<String, String> request,
                                         String region) {
        if (!"launch-template".equals(type)) {
            return Optional.empty();
        }
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        return ec2.heldLaunchTemplateData(region, names.get("LaunchTemplateId"), names.get("LaunchTemplateName"),
                names.get("Version")).map(data -> MAPPER.valueToTree(Ec2LaunchTemplateInputs.taken(data, sent)));
    }

    /**
     * The launches of a CreateFleet request ({@link Ec2LaunchTemplateInputs#fleetConfigs}), one for each override of
     * each config, or for a config giving none, each from the version of the launch template its config names, with
     * what it takes from that version's data ({@link Ec2LaunchTemplateInputs#fleetTaken}), as the fleet applies them,
     * and, for each its target capacity reaches ({@link #fleetLaunches}), what it uses beside them ({@link #using}).
     * A config naming no template the caller holds is left out.
     */
    @Override
    public List<StoredResourceArns.Launch> launches(String operation, String type, Map<String, String> request,
                                                   String region) {
        if (!"ec2:CreateFleet".equals(operation) || !"launch-template".equals(type)) {
            return List.of();
        }
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        // Launched only where every config's template is held, so the launches line up with these.
        List<FleetLaunch> reached = fleetLaunches(request, region);
        List<StoredResourceArns.Launch> launches = new ArrayList<>();
        for (Ec2LaunchTemplateInputs.FleetConfig config : Ec2LaunchTemplateInputs.fleetConfigs(sent)) {
            Optional<LaunchTemplateData> data = ec2.heldLaunchTemplateData(region, config.launchTemplateId(),
                    config.launchTemplateName(), config.version());
            if (data.isEmpty()) {
                continue;
            }
            Map<String, String> names = new LinkedHashMap<>();
            putIfSent(names, "LaunchTemplateId", config.launchTemplateId());
            putIfSent(names, "LaunchTemplateName", config.launchTemplateName());
            putIfSent(names, "Version", config.version());
            for (Ec2LaunchTemplateInputs.FleetOverride override : config.launches()) {
                JsonNode parameters = MAPPER.valueToTree(Ec2LaunchTemplateInputs.fleetTaken(data.get(), override));
                launches.add(launches.size() < reached.size()
                        ? using(Map.copyOf(names), parameters, reached.get(launches.size()), region)
                        : new StoredResourceArns.Launch(Map.copyOf(names), parameters));
            }
        }
        return List.copyOf(launches);
    }

    /**
     * A launch of a CreateFleet request with what it uses beside what it takes from its template, as a RunInstances
     * request naming that template would ({@link #used}, {@link #made}), as its handler launches it
     * ({@link Ec2Service#runInstances}): the network interface it makes, a fleet's launch being placed on none its
     * template names, in the subnet, VPC and zone it is placed in ({@link Ec2LaunchTemplateInputs#fleetPlacement}); the
     * {@code default} security group of that VPC where its template gives it no group; and the volumes its image and
     * its template give it in that zone, those of the devices its override maps aside, which are the request's own
     * ({@link #fleetVolumes}).
     */
    private StoredResourceArns.Launch using(Map<String, String> names, JsonNode parameters, FleetLaunch launch,
                                            String region) {
        Ec2LaunchTemplateInputs.FleetPlacement placed = Ec2LaunchTemplateInputs.fleetPlacement(launch.template(),
                launch.override());
        Optional<Ec2Service.LaunchPlacement> placement = ec2.launchPlacement(region, placed.subnetId(),
                placed.availabilityZone(), null);
        Map<String, List<Used>> used = new LinkedHashMap<>();
        Map<String, List<Object>> made = new LinkedHashMap<>();
        used.put("network-interface", List.of(Used.made()));
        made.put("network-interface", placement.<List<Object>>map(found -> List.of(Ec2Service.launchInterface(found)))
                .orElse(List.of()));
        if (Ec2LaunchTemplateInputs.fleetTaken(launch.template(), launch.override()).getSecurityGroupIds().isEmpty()) {
            used.put("security-group", ec2.launchDefaultSecurityGroupId(region, placed.subnetId(),
                    placed.availabilityZone(), null).map(Used::new).stream().toList());
        }
        List<Object> volumes = fleetMappings(launch).<List<Object>>map(mappings -> List.copyOf(ec2.launchVolumesBeside(
                region, fleetImageId(launch), mappings,
                placement.map(Ec2Service.LaunchPlacement::availabilityZone).orElse(null),
                launch.override().blockDeviceMappings()))).orElse(List.of());
        if (!volumes.isEmpty()) {
            used.put("volume", List.of(Used.made()));
            made.put("volume", volumes);
        }
        return new StoredResourceArns.Launch(names, parameters, Map.copyOf(used), Map.copyOf(made));
    }

    private static void putIfSent(Map<String, String> names, String member, String value) {
        if (value != null) {
            names.put(member, value);
        }
    }

    /**
     * The resources RunInstances uses beside those its request names and those its launch template gives, as the
     * launch applies them ({@link Ec2Service#runInstances}): the {@code default} security group of the launch's VPC
     * where it has no group of its own or of its template's and is placed on no existing network interface, which
     * brings its own; the network interface it makes where it is placed on none; and the root volume each launch makes
     * from its EBS-backed image; and the volumes a CreateFleet request's overrides define ({@link #fleetVolumes}). None
     * for another operation, or another type.
     */
    @Override
    public List<Used> used(String operation, String type, Map<String, String> request, String region) {
        if ("ec2:CreateFleet".equals(operation)) {
            return "volume".equals(type) && !fleetVolumes(request, region).isEmpty() ? List.of(Used.made()) : List.of();
        }
        if (!"ec2:RunInstances".equals(operation)) {
            return List.of();
        }
        Launch launch = launch(request, region);
        return switch (type) {
            case "volume" -> List.of(Used.made());
            case "network-interface" -> launch.existingInterface() != null ? List.of() : List.of(Used.made());
            case "security-group" -> launch.existingInterface() != null
                    || !Ec2LaunchTemplateInputs.requestSecurityGroupIds(launch.sent()).isEmpty()
                    || launch.taken() != null && !launch.taken().getSecurityGroupIds().isEmpty() ? List.of()
                    : ec2.launchDefaultSecurityGroupId(region, launch.subnetId(),
                            request.get("Placement.AvailabilityZone"), request.get("Placement.HostId"))
                            .map(Used::new).stream().toList();
            default -> List.of();
        };
    }

    /**
     * The resources RunInstances makes, each as EC2 will hold it once made ({@link Ec2Service#runInstances}): its
     * instances, of the type and EBS optimization the request gives, else its launch template's, as the handler applies
     * them, in the zone it is placed in ({@link Ec2Service#launchPlacement}), of the tenancy it names
     * ({@link Ec2Service#launchInstance}), one standing for them all as each holds the same keys; the network interface
     * it makes where it is placed on none, in the subnet, VPC and zone it is placed in; and each volume its image and
     * block device mappings give it, in that zone
     * ({@link Ec2Service#launchVolumes}); the instances a CreateFleet request launches ({@link #fleetInstances})
     * and the volumes its overrides define ({@link #fleetVolumes}); and the volume a CreateVolume request makes
     * ({@link #createdVolume}). None for another operation, or another type.
     */
    @Override
    public List<Object> made(String operation, String type, Map<String, String> request, String region) {
        if ("ec2:CreateVolume".equals(operation)) {
            return "volume".equals(type) ? createdVolume(request, region) : List.of();
        }
        if ("ec2:CreateFleet".equals(operation)) {
            return switch (type) {
                case "instance" -> fleetInstances(request, region);
                case "volume" -> fleetVolumes(request, region);
                default -> List.of();
            };
        }
        if (!"ec2:RunInstances".equals(operation)
                || !"instance".equals(type) && !"volume".equals(type) && !"network-interface".equals(type)) {
            return List.of();
        }
        Launch launch = launch(request, region);
        // Placed on an existing interface, the launch is in that interface's subnet, and refused where it names one the
        // caller holds none under, making nothing.
        Optional<String> held = launch.existingInterface() == null ? Optional.empty()
                : ec2.heldInterfaceSubnetId(region, launch.existingInterface());
        boolean refused = launch.existingInterface() != null && held.isEmpty();
        Optional<Ec2Service.LaunchPlacement> placement = refused ? Optional.empty()
                : ec2.launchPlacement(region, held.orElse(launch.subnetId()), request.get("Placement.AvailabilityZone"),
                        request.get("Placement.HostId"));
        if ("instance".equals(type)) {
            // A launch onto a host it names is of host tenancy unless it names its tenancy (Ec2Service#runInstances).
            String tenancy = isSet(request.get("Placement.Tenancy")) ? request.get("Placement.Tenancy")
                    : isSet(request.get("Placement.HostId")) ? "host" : null;
            return List.of(Ec2Service.launchInstance(
                    Ec2LaunchTemplateInputs.instanceType(launch.sent(), launch.taken()),
                    Ec2LaunchTemplateInputs.ebsOptimized(launch.sent(), launch.taken()),
                    Ec2Service.instancePlacement(region, placement.map(Ec2Service.LaunchPlacement::availabilityZone)
                            .orElse(null), tenancy, null),
                    Ec2LaunchTemplateInputs.launchMetadataOptions(launch.template(),
                            Ec2LaunchTemplateInputs.metadataOptions(launch.sent(), "MetadataOptions."))));
        }
        if ("network-interface".equals(type) && launch.existingInterface() != null || refused) {
            return List.of();
        }
        if ("network-interface".equals(type)) {
            return placement.<List<Object>>map(found -> List.of(Ec2Service.launchInterface(found))).orElse(List.of());
        }
        Optional<List<LaunchTemplateData.BlockDeviceMapping>> mappings = Ec2LaunchTemplateInputs.appliedMappings(
                launch.template(), Ec2LaunchTemplateInputs.blockDeviceMappings(launch.sent(), ""));
        if (mappings.isEmpty()) {
            return List.of();
        }
        String imageId = isSet(request.get("ImageId")) ? request.get("ImageId")
                : launch.taken() == null ? null : launch.taken().getImageId();
        return List.copyOf(ec2.launchVolumes(region, imageId, mappings.get(),
                placement.map(Ec2Service.LaunchPlacement::availabilityZone).orElse(null)));
    }

    /**
     * The volume a CreateVolume request makes, as EC2 will hold it once made ({@link Ec2Service#createdVolume}), of the
     * parameters its handler reads ({@link Ec2CreateVolumeInputs}); none where the handler refuses a parameter that is
     * not a number, making none.
     */
    private List<Object> createdVolume(Map<String, String> request, String region) {
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        Ec2CreateVolumeInputs inputs;
        try {
            inputs = Ec2CreateVolumeInputs.from(sent);
        } catch (NumberFormatException | AwsException expected) {
            return List.of();
        }
        return ec2.createdVolume(region, inputs).<List<Object>>map(List::of).orElse(List.of());
    }

    /**
     * The instances a CreateFleet request launches, as its handler launches them ({@link #fleetLaunches}): one for each
     * launch, of the type its override gives, else its launch template's
     * ({@link Ec2LaunchTemplateInputs#fleetInstanceType}), not EBS-optimized, which a fleet's launch never is, in the
     * zone it is placed in ({@link #fleetZone}), of default tenancy, which is all a fleet's launch gives, and of its
     * template's metadata options. None where the fleet launches nothing.
     */
    private List<Object> fleetInstances(Map<String, String> request, String region) {
        return fleetLaunches(request, region).stream().<Object>map(launch -> Ec2Service.launchInstance(
                Ec2LaunchTemplateInputs.fleetInstanceType(launch.template(), launch.override()), false,
                Ec2Service.instancePlacement(region, fleetZone(launch, region), null, null),
                launch.template().getMetadataOptions())).toList();
    }

    /**
     * The volumes the block device mappings of a CreateFleet request's overrides define, as its handler launches them
     * ({@link #fleetLaunches}), each merged over its template's ({@link Ec2LaunchTemplateInputs#launchMappings}): the
     * volumes of the devices its override maps ({@link Ec2Service#launchVolumes}), from the image it launches, in the
     * zone it is placed in ({@link #fleetZone}). Its image's and its template's other volumes are none of the
     * request's own. None where the fleet launches nothing.
     */
    private List<Object> fleetVolumes(Map<String, String> request, String region) {
        List<Object> volumes = new ArrayList<>();
        for (FleetLaunch launch : fleetLaunches(request, region)) {
            Ec2LaunchTemplateInputs.FleetOverride override = launch.override();
            if (override.blockDeviceMappings().isEmpty()) {
                continue;
            }
            Optional<List<LaunchTemplateData.BlockDeviceMapping>> mappings = fleetMappings(launch);
            if (mappings.isEmpty()) {
                return List.of();
            }
            volumes.addAll(ec2.launchVolumes(region, fleetImageId(launch), mappings.get(), fleetZone(launch, region),
                    override.blockDeviceMappings()));
        }
        return List.copyOf(volumes);
    }

    /**
     * The block device mappings a fleet's launch applies: its override's merged over its template's
     * ({@link Ec2LaunchTemplateInputs#appliedMappings}); empty where the fleet refuses them, making no volume.
     */
    private static Optional<List<LaunchTemplateData.BlockDeviceMapping>> fleetMappings(FleetLaunch launch) {
        return Ec2LaunchTemplateInputs.appliedMappings(launch.template(), launch.override().blockDeviceMappings());
    }

    /**
     * The image a fleet's launch launches: its override's where it gives one that is not blank, else its template's.
     */
    private static String fleetImageId(FleetLaunch launch) {
        return isSet(launch.override().imageId()) ? launch.override().imageId() : launch.template().getImageId();
    }

    /** A launch of a CreateFleet request: one of a config's overrides, with the launch template data it names. */
    private record FleetLaunch(LaunchTemplateData template, Ec2LaunchTemplateInputs.FleetOverride override) {
    }

    /**
     * The launches a CreateFleet request makes, as its handler makes them: in turn until its target capacity
     * ({@link Ec2LaunchTemplateInputs#fleetLaunchAt}). Past one round they only repeat, so one round at most says what
     * they make, whatever capacity the request asks for. None where the fleet launches nothing: a target capacity that
     * is no integer, a config naming no launch template the caller holds, or a launch of no type, past its capacity
     * too.
     */
    private List<FleetLaunch> fleetLaunches(Map<String, String> request, String region) {
        int capacity;
        try {
            capacity = Integer.parseInt(request.getOrDefault("TargetCapacitySpecification.TotalTargetCapacity", "0"));
        } catch (NumberFormatException expected) {
            // The fleet refuses a capacity that is no integer, launching nothing.
            return List.of();
        }
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        List<FleetLaunch> launches = new ArrayList<>();
        for (Ec2LaunchTemplateInputs.FleetConfig config : Ec2LaunchTemplateInputs.fleetConfigs(sent)) {
            Optional<LaunchTemplateData> data = ec2.heldLaunchTemplateData(region, config.launchTemplateId(),
                    config.launchTemplateName(), config.version());
            if (data.isEmpty()) {
                return List.of();
            }
            for (Ec2LaunchTemplateInputs.FleetOverride override : config.launches()) {
                launches.add(new FleetLaunch(data.get(), override));
            }
        }
        if (launches.stream().map(launch -> Ec2LaunchTemplateInputs.fleetInstanceType(launch.template(),
                launch.override())).anyMatch(kind -> kind == null || kind.isBlank())) {
            return List.of();
        }
        return IntStream.range(0, Math.min(capacity, launches.size()))
                .mapToObj(launch -> Ec2LaunchTemplateInputs.fleetLaunchAt(launches, launch)).toList();
    }

    /**
     * The zone a fleet's launch is placed in, as its handler places it
     * ({@link Ec2LaunchTemplateInputs#fleetPlacement}); for none, where {@link Ec2Service#launchPlacement} places a
     * launch naming none. Null where the subnet it names is none the caller holds, which refuses the launch.
     */
    private String fleetZone(FleetLaunch launch, String region) {
        Ec2LaunchTemplateInputs.FleetPlacement placed = Ec2LaunchTemplateInputs.fleetPlacement(launch.template(),
                launch.override());
        return ec2.launchPlacement(region, placed.subnetId(), placed.availabilityZone(), null)
                .map(Ec2Service.LaunchPlacement::availabilityZone).orElse(null);
    }

    /**
     * A launch request as the handler reads it: its own parameters ({@code sent}), its launch template's data and what
     * it takes from them ({@link Ec2LaunchTemplateInputs#taken}), null for none, the existing interface it is placed
     * on, its own or its template's, null for none, and the subnet it names, its own else its template's primary
     * interface's.
     */
    private record Launch(MultivaluedMap<String, String> sent, LaunchTemplateData template, LaunchTemplateData taken,
                          String existingInterface, String subnetId) {
    }

    private Launch launch(Map<String, String> request, String region) {
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        LaunchTemplateData template = ec2.heldLaunchTemplateData(region,
                request.get("LaunchTemplate.LaunchTemplateId"), request.get("LaunchTemplate.LaunchTemplateName"),
                request.get("LaunchTemplate.Version")).orElse(null);
        LaunchTemplateData taken = template == null ? null : Ec2LaunchTemplateInputs.taken(template, sent);
        LaunchTemplateData.NetworkInterface placed = taken == null ? null : taken.primaryNetworkInterface();
        String existingInterface = isSet(request.get("NetworkInterface.1.NetworkInterfaceId"))
                ? request.get("NetworkInterface.1.NetworkInterfaceId")
                : placed != null && isSet(placed.getNetworkInterfaceId()) ? placed.getNetworkInterfaceId() : null;
        return new Launch(sent, template, taken, existingInterface, launchSubnetId(sent, placed));
    }

    /** The subnet a launch names, as the handler reads it: its own, else its launch template's primary interface's. */
    private static String launchSubnetId(MultivaluedMap<String, String> request,
                                         LaunchTemplateData.NetworkInterface placed) {
        String own = Ec2LaunchTemplateInputs.requestSubnetId(request);
        return own == null && placed != null ? placed.getSubnetId() : own;
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "launch-template".equals(type) && names.size() == 1
                ? ec2.findLaunchTemplateArn(region, names.getFirst()) : Optional.empty();
    }
}
