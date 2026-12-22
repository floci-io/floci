package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateFleetRequest;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.FleetLaunchTemplateConfigRequest;
import software.amazon.awssdk.services.ec2.model.FleetLaunchTemplateOverridesRequest;
import software.amazon.awssdk.services.ec2.model.FleetLaunchTemplateSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.TagSpecification;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An instant {@code CreateFleet} is checked as {@code ec2:CreateFleet} on what its request names: each config's
 * launch template, each override's subnet, image and placement group, and each Capacity Reservation its reserved
 * capacity targets; on the instances it launches and the volumes its overrides define; and as
 * {@code ec2:RunInstances} on what a launch takes from its template and on the network interface, security group and
 * volumes it uses.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2CreateFleetIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "ami-12345678";
    private static final String PREFIX = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aFleetIsCheckedOnItsTemplateAndOnEachOverridesSubnetAndImage() throws Exception {
        String allowed = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String other = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                String granted = allow(List.of(PREFIX + "fleet/*", PREFIX + "instance/*",
                        PREFIX + "launch-template/" + template, "arn:aws:ec2:us-east-1::image/" + IMAGE,
                        PREFIX + "subnet/" + allowed));
                assertEquals("DryRunOperation", fleet(granted, template,
                        override(allowed).build()));
                assertEquals("UnauthorizedOperation", fleet(granted, template,
                        override(other).build()));
                assertEquals("UnauthorizedOperation", fleet(granted, template,
                        override(allowed).imageId("ami-87654321").build()));
                String withoutTemplate = allow(List.of(PREFIX + "fleet/*", PREFIX + "instance/*",
                        "arn:aws:ec2:us-east-1::image/" + IMAGE, PREFIX + "subnet/" + allowed));
                assertEquals("UnauthorizedOperation", fleet(withoutTemplate, template,
                        override(allowed).build()));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    @Test
    void aFleetIsCheckedOnTheInstancesItLaunches() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                // The Service Authorization Reference stars instance* for CreateFleet, whose request names none.
                String withoutInstances = allow(List.of(PREFIX + "fleet/*", PREFIX + "launch-template/" + template,
                        "arn:aws:ec2:us-east-1::image/" + IMAGE, PREFIX + "subnet/" + subnet));
                assertEquals("UnauthorizedOperation", fleet(withoutInstances, template, override(subnet).build()));
                assertEquals("UnauthorizedOperation", fleet(allowAllBut(PREFIX + "instance/*"), template,
                        override(subnet).build()));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    /**
     * Each instance a fleet launches is checked on the keys it will hold: of the launches its target capacity reaches,
     * the instance type each override gives, else its launch template's.
     */
    @Test
    void aFleetsInstancesAreCheckedOnTheTypeEachLaunchGivesThem() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet",
                "ec2:RunInstances"],"Resource":"*"},{"Effect":"Deny","Action":"ec2:CreateFleet","Resource":"%s",
                "Condition":{"StringEquals":{"ec2:InstanceType":"t3.large"}}}]}
                """.formatted(PREFIX + "instance/*");
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            String large = admin.createLaunchTemplate(r -> r.launchTemplateName("fleet-iam-" + UUID.randomUUID())
                    .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.large")))
                    .launchTemplate().launchTemplateId();
            try {
                assertEquals("DryRunOperation", fleet(policy, template, override(subnet).build()));
                assertEquals("UnauthorizedOperation", fleet(policy, template,
                        override(subnet).instanceType("t3.large").build()));
                // An override giving no type launches its template's.
                assertEquals("UnauthorizedOperation", fleet(policy, large,
                        FleetLaunchTemplateOverridesRequest.builder().imageId(IMAGE).subnetId(subnet).build()));
                assertEquals("DryRunOperation", fleet(policy, large, override(subnet).build()));
                // A launch past the target capacity launches nothing.
                FleetLaunchTemplateOverridesRequest[] both = {override(subnet).build(),
                        override(subnet).instanceType("t3.large").build()};
                assertEquals("DryRunOperation", fleet(policy, 1, template, both));
                assertEquals("UnauthorizedOperation", fleet(policy, 2, template, both));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(large));
            }
        }
    }

    /**
     * Each launch is checked as {@code ec2:RunInstances} on the snapshot its template's block device mapping names,
     * where its override maps that device with no snapshot of its own.
     */
    @Test
    void aFleetIsCheckedOnTheSnapshotsItsTemplatesMappingsName() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        try (Ec2Client admin = admin()) {
            String template = admin.createLaunchTemplate(r -> r.launchTemplateName("fleet-iam-" + UUID.randomUUID())
                    .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro").blockDeviceMappings(m -> m
                            .deviceName("/dev/sdf").ebs(e -> e.snapshotId("snap-0denied")))))
                    .launchTemplate().launchTemplateId();
            try {
                String denied = allowAllBut("ec2:RunInstances", "arn:aws:ec2:us-east-1::snapshot/snap-0denied");
                assertEquals("UnauthorizedOperation", fleet(denied, template, override(subnet).build()));
                assertEquals("DryRunOperation", fleet(allowAllBut("ec2:RunInstances",
                        "arn:aws:ec2:us-east-1::snapshot/snap-0other"), template, override(subnet).build()));
                assertEquals("UnauthorizedOperation", fleet(denied, template, override(subnet)
                        .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(e -> e.volumeSize(50))).build()));
                assertEquals("DryRunOperation", fleet(denied, template, override(subnet).blockDeviceMappings(m -> m
                        .deviceName("/dev/sdf").ebs(e -> e.snapshotId("snap-0mine"))).build()));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    @Test
    void aFleetTaggingOnlyItselfLaunchesInstancesItsTagsNeitherSatisfyNorRefuse() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet","ec2:CreateTags",
                "ec2:RunInstances"],"Resource":"*"},{"Effect":"Deny","Action":"ec2:CreateFleet","Resource":"%s",
                "Condition":{"StringEquals":{"aws:RequestTag/team":"blue"}}}]}
                """.formatted(PREFIX + "instance/*");
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                // The fleet's own tag is none of its instances': they are launched untagged.
                assertEquals("DryRunOperation", fleet(policy, template, List.of(tagged(ResourceType.FLEET)),
                        override(subnet).build()));
                assertEquals("UnauthorizedOperation", fleet(policy, template, List.of(tagged(ResourceType.INSTANCE)),
                        override(subnet).build()));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    /**
     * A config naming its template by its name is checked on that template, past a config naming another by its id;
     * one giving both is read by its id, as the handler reads it.
     */
    @Test
    void aConfigNamingItsTemplateByItsNameIsCheckedOnThatTemplate() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        try (Ec2Client admin = admin()) {
            String first = template(admin);
            String name = "fleet-iam-" + UUID.randomUUID();
            String second = admin.createLaunchTemplate(r -> r.launchTemplateName(name)
                    .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro")))
                    .launchTemplate().launchTemplateId();
            String policy = """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet",
                    "ec2:RunInstances"],"Resource":"*"},{"Effect":"Deny","Action":"ec2:CreateFleet","Resource":"%s"}]}
                    """.formatted(PREFIX + "launch-template/" + second);
            try {
                assertEquals("UnauthorizedOperation", fleet(policy, List.of(config(s -> s.launchTemplateId(first),
                        subnet), config(s -> s.launchTemplateName(name), subnet))));
                assertEquals("DryRunOperation", fleet(policy, List.of(config(s -> s.launchTemplateId(first)
                        .launchTemplateName(name), subnet))));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(first));
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(second));
            }
        }
    }

    @Test
    void aLaterOverridesSubnetIsCheckedPastAnOverrideNamingNone() throws Exception {
        String denied = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                String policy = allowAllBut(PREFIX + "subnet/" + denied);
                assertEquals("DryRunOperation", fleet(policy, template,
                        FleetLaunchTemplateOverridesRequest.builder().instanceType("t3.micro").build()));
                // The override giving no image takes the template's, checked as ec2:RunInstances.
                assertEquals("UnauthorizedOperation", fleet(allowAllBut("ec2:RunInstances",
                        "arn:aws:ec2:us-east-1::image/" + IMAGE), template,
                        FleetLaunchTemplateOverridesRequest.builder().instanceType("t3.micro").build()));
                assertEquals("UnauthorizedOperation", fleet(policy, template,
                        FleetLaunchTemplateOverridesRequest.builder().instanceType("t3.micro").build(),
                        override(denied).build()));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    @Test
    void anOverridesPlacementGroupIsChecked() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                String policy = allowAllBut(PREFIX + "placement-group/denied-group");
                assertEquals("UnauthorizedOperation", fleet(policy, template,
                        override(subnet).placement(p -> p.groupName("denied-group")).build()));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    /** A fleet is checked on each Capacity Reservation its reserved capacity targets. */
    @Test
    void aFleetIsCheckedOnTheCapacityReservationsItsReservedCapacityTargets() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                String policy = allowAllBut(PREFIX + "capacity-reservation/cr-0denied");
                assertEquals("UnauthorizedOperation", fleet(policy, 1, configs(template, override(subnet).build()),
                        r -> r.reservedCapacityOptions(o -> o.capacityReservationTarget(
                                t -> t.capacityReservationIds("cr-0other", "cr-0denied")))));
                assertEquals("DryRunOperation", fleet(policy, 1, configs(template, override(subnet).build()),
                        r -> r.reservedCapacityOptions(o -> o.capacityReservationTarget(
                                t -> t.capacityReservationIds("cr-0other")))));
                // Granted only what the fleet names, the reservation it targets among them, and nothing else.
                String scoped = allow(List.of(PREFIX + "fleet/*", PREFIX + "instance/*",
                        PREFIX + "launch-template/" + template, "arn:aws:ec2:us-east-1::image/" + IMAGE,
                        PREFIX + "subnet/" + subnet, PREFIX + "capacity-reservation/cr-0other"));
                assertEquals("DryRunOperation", fleet(scoped, 1, configs(template, override(subnet).build()),
                        r -> r.reservedCapacityOptions(o -> o.capacityReservationTarget(
                                t -> t.capacityReservationIds("cr-0other")))));
                assertEquals("UnauthorizedOperation", fleet(scoped, 1, configs(template, override(subnet).build()),
                        r -> r.reservedCapacityOptions(o -> o.capacityReservationTarget(
                                t -> t.capacityReservationIds("cr-0other", "cr-0denied")))));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    /**
     * A fleet is checked on the volumes its overrides' block device mappings define, each on the keys it will hold, and
     * on none for an override defining none: its template's and its image's volumes are none of the request's own.
     */
    @Test
    void aFleetIsCheckedOnTheVolumesItsOverridesDefine() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String large = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet",
                "ec2:RunInstances"],"Resource":"*"},{"Effect":"Deny","Action":"ec2:CreateFleet","Resource":"%s",
                "Condition":{"NumericGreaterThan":{"ec2:VolumeSize":"100"}}}]}
                """.formatted(PREFIX + "volume/*");
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                FleetLaunchTemplateOverridesRequest sized = override(subnet).blockDeviceMappings(mapping -> mapping
                        .deviceName("/dev/sdf").ebs(ebs -> ebs.volumeSize(200))).build();
                FleetLaunchTemplateOverridesRequest small = override(subnet).blockDeviceMappings(mapping -> mapping
                        .deviceName("/dev/sdf").ebs(ebs -> ebs.volumeSize(8))).build();
                String noVolumes = allowAllBut(PREFIX + "volume/*");
                assertEquals("UnauthorizedOperation", fleet(noVolumes, template, sized));
                assertEquals("DryRunOperation", fleet(noVolumes, template, override(subnet).build()));
                assertEquals("UnauthorizedOperation", fleet(large, template, sized));
                assertEquals("DryRunOperation", fleet(large, template, small));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    /**
     * Each launch is also checked as {@code ec2:RunInstances} on what it uses that the Auto Scaling guide lists among
     * the resources a launch template specifies ("AMIs, instance types, volumes, key pairs, network interfaces, and
     * security groups"): the network interface it makes, in the subnet it is placed in; the {@code default} security
     * group, where its template gives it none; and the volumes its image and its template give it, each on the keys it
     * will hold. A device its override maps is the request's own, checked as {@code ec2:CreateFleet} alone.
     */
    @Test
    void aFleetsLaunchesAreCheckedAsRunInstancesOnTheInterfaceGroupAndVolumesTheyUse() throws Exception {
        String inA = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String inB = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String defaultGroup = PREFIX + "security-group/" + Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT);
        String large = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet",
                "ec2:RunInstances"],"Resource":"*"},{"Effect":"Deny","Action":"ec2:RunInstances","Resource":"%s",
                "Condition":{"NumericGreaterThan":{"ec2:VolumeSize":"100"}}}]}
                """.formatted(PREFIX + "volume/*");
        String notInB = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet",
                "ec2:RunInstances"],"Resource":"*"},{"Effect":"Deny","Action":"ec2:RunInstances","Resource":"%s",
                "Condition":{"StringEquals":{"ec2:Subnet":"%s"}}}]}
                """.formatted(PREFIX + "network-interface/*", PREFIX + "subnet/" + inB);
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            String sized = admin.createLaunchTemplate(r -> r.launchTemplateName("fleet-iam-" + UUID.randomUUID())
                    .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro").blockDeviceMappings(m -> m
                            .deviceName("/dev/sdf").ebs(e -> e.volumeSize(200)))))
                    .launchTemplate().launchTemplateId();
            String group = admin.createSecurityGroup(r -> r.groupName("fleet-iam-" + UUID.randomUUID())
                    .description("fleet")).groupId();
            String grouped = admin.createLaunchTemplate(r -> r.launchTemplateName("fleet-iam-" + UUID.randomUUID())
                    .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro").securityGroupIds(group)))
                    .launchTemplate().launchTemplateId();
            try {
                assertEquals("UnauthorizedOperation", fleet(allowAllBut("ec2:RunInstances",
                        PREFIX + "network-interface/*"), template, override(inA).build()));
                assertEquals("UnauthorizedOperation", fleet(allowAllBut("ec2:RunInstances", PREFIX + "volume/*"),
                        template, override(inA).build()));
                assertEquals("UnauthorizedOperation", fleet(allowAllBut("ec2:RunInstances", defaultGroup), template,
                        override(inA).build()));
                // A template giving a group of its own takes the default no more.
                assertEquals("DryRunOperation", fleet(allowAllBut("ec2:RunInstances", defaultGroup), grouped,
                        override(inA).build()));
                assertEquals("DryRunOperation", fleet(notInB, template, override(inA).build()));
                assertEquals("UnauthorizedOperation", fleet(notInB, template, override(inB).build()));
                // The template's 200 GiB volume, unless the override maps its device, making it the request's own.
                assertEquals("DryRunOperation", fleet(large, template, override(inA).build()));
                assertEquals("UnauthorizedOperation", fleet(large, sized, override(inA).build()));
                FleetLaunchTemplateOverridesRequest small = override(inA).blockDeviceMappings(m -> m
                        .deviceName("/dev/sdf").ebs(e -> e.volumeSize(50))).build();
                assertEquals("DryRunOperation", fleet(large, sized, small));
                assertEquals("DryRunOperation", fleet(large, template, override(inA).blockDeviceMappings(m -> m
                        .deviceName("/dev/sdf").ebs(e -> e.volumeSize(200))).build()));
                // A launch past the target capacity uses nothing.
                FleetLaunchTemplateOverridesRequest[] both = {small, override(inA).instanceType("t3.small").build()};
                assertEquals("DryRunOperation", fleet(large, 1, sized, both));
                assertEquals("UnauthorizedOperation", fleet(large, 2, sized, both));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(sized));
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(grouped));
                admin.deleteSecurityGroup(r -> r.groupId(group));
            }
        }
    }

    /** Each instance a fleet launches is checked on the zone each launch places it in. */
    @Test
    void aFleetsInstancesAreCheckedOnTheZoneEachLaunchPlacesThemIn() throws Exception {
        String inA = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String inB = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet",
                "ec2:RunInstances"],"Resource":"*"},{"Effect":"Deny","Action":"ec2:CreateFleet","Resource":"%s",
                "Condition":{"StringEquals":{"ec2:AvailabilityZone":"us-east-1b"}}}]}
                """.formatted(PREFIX + "instance/*");
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                assertEquals("DryRunOperation", fleet(policy, template, override(inA).build()));
                assertEquals("UnauthorizedOperation", fleet(policy, template, override(inB).build()));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    /** The error code a dry run of an instant fleet from {@code template} with {@code overrides} gets. */
    private String fleet(String policy, String template, FleetLaunchTemplateOverridesRequest... overrides)
            throws Exception {
        return fleet(policy, template, List.of(), overrides);
    }

    /** As {@link #fleet(String, String, FleetLaunchTemplateOverridesRequest...)}, the request carrying {@code tags}. */
    private String fleet(String policy, String template, List<TagSpecification> tags,
                         FleetLaunchTemplateOverridesRequest... overrides) throws Exception {
        return fleet(policy, 1, tags, configs(template, overrides));
    }

    /** As {@link #fleet(String, String, FleetLaunchTemplateOverridesRequest...)}, of {@code capacity} instances. */
    private String fleet(String policy, int capacity, String template, FleetLaunchTemplateOverridesRequest... overrides)
            throws Exception {
        return fleet(policy, capacity, List.of(), configs(template, overrides));
    }

    private static List<FleetLaunchTemplateConfigRequest> configs(String template,
                                                                  FleetLaunchTemplateOverridesRequest... overrides) {
        return List.of(FleetLaunchTemplateConfigRequest.builder()
                .launchTemplateSpecification(s -> s.launchTemplateId(template).version("1"))
                .overrides(overrides).build());
    }

    /** The error code a dry run of an instant fleet of {@code configs} gets. */
    private String fleet(String policy, List<FleetLaunchTemplateConfigRequest> configs) throws Exception {
        return fleet(policy, 1, List.of(), configs);
    }

    private String fleet(String policy, int capacity, List<TagSpecification> tags,
                         List<FleetLaunchTemplateConfigRequest> configs) throws Exception {
        return fleet(policy, capacity, configs, request -> request.tagSpecifications(tags));
    }

    /** The error code a dry run of an instant fleet of {@code configs} gets, {@code more} added to its request. */
    private String fleet(String policy, int capacity, List<FleetLaunchTemplateConfigRequest> configs,
                         Consumer<CreateFleetRequest.Builder> more) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "fleet-", "fleet", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            Ec2Exception error = assertThrows(Ec2Exception.class, () -> caller.createFleet(r -> more.accept(r
                    .type("instant")
                    .dryRun(true)
                    .targetCapacitySpecification(t -> t.totalTargetCapacity(capacity)
                            .defaultTargetCapacityType("on-demand"))
                    .launchTemplateConfigs(configs))));
            return error.awsErrorDetails().errorCode();
        }
    }

    /** A config of the template {@code template} names, version 1, launching into {@code subnet}. */
    private static FleetLaunchTemplateConfigRequest config(
            Consumer<FleetLaunchTemplateSpecificationRequest.Builder> template, String subnet) {
        return FleetLaunchTemplateConfigRequest.builder()
                .launchTemplateSpecification(s -> template.accept(s.version("1")))
                .overrides(override(subnet).build()).build();
    }

    private static TagSpecification tagged(ResourceType type) {
        return TagSpecification.builder().resourceType(type).tags(tag -> tag.key("team").value("blue")).build();
    }

    private static FleetLaunchTemplateOverridesRequest.Builder override(String subnet) {
        return FleetLaunchTemplateOverridesRequest.builder().instanceType("t3.micro").imageId(IMAGE).subnetId(subnet);
    }

    /**
     * Allows {@code ec2:CreateFleet} on {@code resources} alone, and {@code ec2:RunInstances}, which each launch is
     * checked as on the network interface, security group and volumes it uses.
     */
    private static String allow(List<String> resources) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateFleet","Resource":%s},
                {"Effect":"Allow","Action":"ec2:RunInstances","Resource":"*"}]}
                """.formatted(resources.stream().map(resource -> "\"" + resource + "\"").toList());
    }

    /**
     * Allows {@code ec2:CreateFleet} on everything but {@code resource}, and {@code ec2:RunInstances}, which each
     * launch is checked as on what it takes from its template and on what it uses.
     */
    private static String allowAllBut(String resource) {
        return allowAllBut("ec2:CreateFleet", resource);
    }

    /** As {@link #allowAllBut(String)}, denying {@code action} on {@code resource}. */
    private static String allowAllBut(String action, String resource) {
        return IamTestPolicies.allowAllBut(action, resource, "ec2:CreateFleet", "ec2:RunInstances");
    }

    private Ec2Client admin() {
        return AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
    }

    private static String template(Ec2Client admin) {
        return admin.createLaunchTemplate(r -> r.launchTemplateName("fleet-iam-" + UUID.randomUUID())
                .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro")))
                .launchTemplate().launchTemplateId();
    }
}
