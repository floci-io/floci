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
import software.amazon.awssdk.services.ec2.model.BlockDeviceMapping;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.HealthCheckPathRequestObject;
import software.amazon.awssdk.services.ec2.model.HealthCheckPathSourceRequestObject;
import software.amazon.awssdk.services.ec2.model.InstanceBlockDeviceMappingSpecification;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleUpdate;

import java.net.URI;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.IamTestPolicies.allowAllBut;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A request is checked on what a structure of each element of its lists names, and what each element of a list inside
 * it names, where nothing else in it names that type: a launch on the snapshot each of its block device mappings makes
 * a volume from, as the Service Reference has {@code ec2:RunInstances} act on a {@code snapshot}, and an application
 * status check on the subnet of each destination of each of its paths.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2HeldResourceIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "ami-12345678";
    private static final String PREFIX = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":";
    private static final String SNAPSHOTS = "arn:aws:ec2:us-east-1::snapshot/";
    private static final String DENIED = "UnauthorizedOperation";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aLaunchIsCheckedOnTheSnapshotEachOfItsBlockDeviceMappingsNames() throws Exception {
        String policy = allowAllBut("ec2:RunInstances", SNAPSHOTS + "snap-0denied");
        // The second mapping's snapshot, as each mapping makes a volume of its own.
        assertEquals(DENIED, code(policy, ec2 -> ec2.runInstances(r -> r.dryRun(true).imageId(IMAGE)
                .instanceType("t3.micro").minCount(1).maxCount(1)
                .blockDeviceMappings(mapping("/dev/sdf", "snap-0allowed"), mapping("/dev/sdg", "snap-0denied")))));
        assertNotEquals(DENIED, code(policy, ec2 -> ec2.runInstances(r -> r.dryRun(true).imageId(IMAGE)
                .instanceType("t3.micro").minCount(1).maxCount(1)
                .blockDeviceMappings(mapping("/dev/sdf", "snap-0allowed")))));
    }

    /**
     * A launch taking its template's block device mappings is checked on the snapshot each names, unless the launch
     * maps that device to a snapshot of its own.
     */
    @Test
    void aLaunchIsCheckedOnTheSnapshotItsTemplatesMappingNames() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String template = admin.createLaunchTemplate(r -> r.launchTemplateName("held-" + UUID.randomUUID())
                    .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro")
                            .blockDeviceMappings(b -> b.deviceName("/dev/sdf").ebs(e -> e.snapshotId("snap-0denied")))))
                    .launchTemplate().launchTemplateId();
            try {
                String policy = allowAllBut("ec2:RunInstances", SNAPSHOTS + "snap-0denied");
                assertEquals(DENIED, code(policy, ec2 -> ec2.runInstances(r -> r.dryRun(true).minCount(1).maxCount(1)
                        .launchTemplate(t -> t.launchTemplateId(template).version("1")))));
                // A mapping of the device giving only its size keeps the template's snapshot.
                assertEquals(DENIED, code(policy, ec2 -> ec2.runInstances(r -> r.dryRun(true).minCount(1).maxCount(1)
                        .launchTemplate(t -> t.launchTemplateId(template).version("1"))
                        .blockDeviceMappings(b -> b.deviceName("/dev/sdf").ebs(e -> e.volumeSize(20))))));
                assertNotEquals(DENIED, code(policy, ec2 -> ec2.runInstances(r -> r.dryRun(true).minCount(1)
                        .maxCount(1).launchTemplate(t -> t.launchTemplateId(template).version("1"))
                        .blockDeviceMappings(mapping("/dev/sdf", "snap-0allowed")))));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    @Test
    void aSpotRequestIsCheckedOnTheSnapshotItsLaunchSpecificationsMappingNames() throws Exception {
        String policy = allowAllBut("ec2:RequestSpotInstances", SNAPSHOTS + "snap-0denied");
        assertEquals(DENIED, code(policy, ec2 -> ec2.requestSpotInstances(r -> r.dryRun(true)
                .launchSpecification(l -> l.imageId(IMAGE).instanceType("t3.micro")
                        .blockDeviceMappings(mapping("/dev/sdf", "snap-0denied"))))));
        assertNotEquals(DENIED, code(policy, ec2 -> ec2.requestSpotInstances(r -> r.dryRun(true)
                .launchSpecification(l -> l.imageId(IMAGE).instanceType("t3.micro")
                        .blockDeviceMappings(mapping("/dev/sdf", "snap-0allowed"))))));
    }

    @Test
    void anImageIsRegisteredOnlyFromASnapshotTheCallerMayUse() throws Exception {
        String policy = allowAllBut("ec2:RegisterImage", SNAPSHOTS + "snap-0denied");
        assertEquals(DENIED, code(policy, ec2 -> ec2.registerImage(r -> r.dryRun(true)
                .name("held-" + UUID.randomUUID()).rootDeviceName("/dev/xvda")
                .blockDeviceMappings(mapping("/dev/xvda", "snap-0denied")))));
        assertNotEquals(DENIED, code(policy, ec2 -> ec2.registerImage(r -> r.dryRun(true)
                .name("held-" + UUID.randomUUID()).rootDeviceName("/dev/xvda")
                .blockDeviceMappings(mapping("/dev/xvda", "snap-0allowed")))));
    }

    @Test
    void anInstancesAttributeIsCheckedOnTheVolumeEachMappingNames() throws Exception {
        String policy = allowAllBut("ec2:ModifyInstanceAttribute", PREFIX + "volume/vol-0denied");
        assertEquals(DENIED, code(policy, ec2 -> ec2.modifyInstanceAttribute(r -> r.dryRun(true)
                .instanceId("i-0123456789abcdef0").blockDeviceMappings(attached("vol-0denied")))));
        assertNotEquals(DENIED, code(policy, ec2 -> ec2.modifyInstanceAttribute(r -> r.dryRun(true)
                .instanceId("i-0123456789abcdef0").blockDeviceMappings(attached("vol-0allowed")))));
    }

    @Test
    void aSecurityGroupRuleUpdateIsCheckedOnThePrefixListItNames() throws Exception {
        String policy = allowAllBut("ec2:ModifySecurityGroupRules", PREFIX + "prefix-list/pl-0denied");
        assertEquals(DENIED, code(policy, ec2 -> ec2.modifySecurityGroupRules(r -> r.dryRun(true)
                .groupId("sg-0123456789abcdef0").securityGroupRules(ruleTo("pl-0denied")))));
        assertNotEquals(DENIED, code(policy, ec2 -> ec2.modifySecurityGroupRules(r -> r.dryRun(true)
                .groupId("sg-0123456789abcdef0").securityGroupRules(ruleTo("pl-0allowed")))));
    }

    @Test
    void anApplicationStatusCheckIsCheckedOnTheSourceEachPathNames() throws Exception {
        String subnet = allowAllBut("ec2:CreateApplicationStatusCheck", PREFIX + "subnet/subnet-0denied");
        assertEquals(DENIED, code(subnet, ec2 -> ec2.createApplicationStatusCheck(r -> r.dryRun(true)
                .protocol("http").port(80).healthCheckPaths(from(s -> s.subnetId("subnet-0denied"))))));
        assertNotEquals(DENIED, code(subnet, ec2 -> ec2.createApplicationStatusCheck(r -> r.dryRun(true)
                .protocol("http").port(80).healthCheckPaths(from(s -> s.subnetId("subnet-0allowed"))))));
        String group = allowAllBut("ec2:ModifyApplicationStatusCheck", PREFIX + "security-group/sg-0denied");
        assertEquals(DENIED, code(group, ec2 -> ec2.modifyApplicationStatusCheck(r -> r.dryRun(true)
                .applicationStatusCheckId("asc-0123456789abcdef0")
                .healthCheckPaths(from(s -> s.securityGroupId("sg-0denied"))))));
        assertNotEquals(DENIED, code(group, ec2 -> ec2.modifyApplicationStatusCheck(r -> r.dryRun(true)
                .applicationStatusCheckId("asc-0123456789abcdef0")
                .healthCheckPaths(from(s -> s.securityGroupId("sg-0allowed"))))));
    }

    @Test
    void anApplicationStatusCheckIsCheckedOnEachDestinationOfEachPath() throws Exception {
        String subnet = allowAllBut("ec2:CreateApplicationStatusCheck", PREFIX + "subnet/subnet-0denied");
        // The second destination's subnet, as each destination is a subnet of its own.
        assertEquals(DENIED, code(subnet, ec2 -> ec2.createApplicationStatusCheck(r -> r.dryRun(true)
                .protocol("http").port(80).healthCheckPaths(p -> p.destinations(
                        d -> d.subnetId("subnet-0allowed"), d -> d.subnetId("subnet-0denied"))))));
        assertNotEquals(DENIED, code(subnet, ec2 -> ec2.createApplicationStatusCheck(r -> r.dryRun(true)
                .protocol("http").port(80).healthCheckPaths(p -> p.destinations(
                        d -> d.subnetId("subnet-0allowed"))))));
        String group = allowAllBut("ec2:ModifyApplicationStatusCheck", PREFIX + "security-group/sg-0denied");
        assertEquals(DENIED, code(group, ec2 -> ec2.modifyApplicationStatusCheck(r -> r.dryRun(true)
                .applicationStatusCheckId("asc-0123456789abcdef0")
                .healthCheckPaths(p -> p.destinations(d -> d.securityGroupId("sg-0denied"))))));
        assertNotEquals(DENIED, code(group, ec2 -> ec2.modifyApplicationStatusCheck(r -> r.dryRun(true)
                .applicationStatusCheckId("asc-0123456789abcdef0")
                .healthCheckPaths(p -> p.destinations(d -> d.securityGroupId("sg-0allowed"))))));
    }

    @Test
    void aSpotRequestIsCheckedOnTheNetworkInterfaceItsLaunchSpecificationAttaches() throws Exception {
        String policy = allowAllBut("ec2:RequestSpotInstances", PREFIX + "network-interface/eni-0denied");
        assertEquals(DENIED, code(policy, ec2 -> ec2.requestSpotInstances(r -> r.dryRun(true)
                .launchSpecification(l -> l.imageId(IMAGE).instanceType("t3.micro")
                        .networkInterfaces(n -> n.deviceIndex(0).networkInterfaceId("eni-0denied"))))));
        assertNotEquals(DENIED, code(policy, ec2 -> ec2.requestSpotInstances(r -> r.dryRun(true)
                .launchSpecification(l -> l.imageId(IMAGE).instanceType("t3.micro")
                        .networkInterfaces(n -> n.deviceIndex(0).networkInterfaceId("eni-0allowed"))))));
    }

    /** The error code {@code call} gets as a caller holding {@code policy}, or {@code OK} where it succeeds. */
    private String code(String policy, Consumer<Ec2Client> call) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "held-", "held", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            call.accept(caller);
            return "OK";
        } catch (Ec2Exception e) {
            return e.awsErrorDetails().errorCode();
        }
    }

    /** A mapping of {@code device} to an EBS volume made from {@code snapshot}. */
    private static BlockDeviceMapping mapping(String device, String snapshot) {
        return BlockDeviceMapping.builder().deviceName(device).ebs(e -> e.snapshotId(snapshot)).build();
    }

    /** A mapping of the root device to the attached {@code volume}, kept on termination. */
    private static InstanceBlockDeviceMappingSpecification attached(String volume) {
        return InstanceBlockDeviceMappingSpecification.builder().deviceName("/dev/xvda")
                .ebs(e -> e.volumeId(volume).deleteOnTermination(false)).build();
    }

    /** An update of a rule to allow HTTP from {@code prefixList}. */
    private static SecurityGroupRuleUpdate ruleTo(String prefixList) {
        return SecurityGroupRuleUpdate.builder().securityGroupRuleId("sgr-0123456789abcdef0")
                .securityGroupRule(r -> r.ipProtocol("tcp").fromPort(80).toPort(80).prefixListId(prefixList)).build();
    }

    /** A health check path from the source {@code source} sets. */
    private static HealthCheckPathRequestObject from(Consumer<HealthCheckPathSourceRequestObject.Builder> source) {
        return HealthCheckPathRequestObject.builder().source(source).build();
    }
}
