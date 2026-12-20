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
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateConfig;
import software.amazon.awssdk.services.ec2.model.SpotFleetLaunchSpecification;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code RequestSpotFleet} is checked as {@code ec2:RequestSpotFleet} on what each of its launch specifications and
 * each of its template configs names, as a launch is, before Floci, which does not serve it, answers it.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2RequestSpotFleetIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "ami-12345678";
    private static final String PREFIX = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aSpotFleetIsCheckedOnWhatEachLaunchSpecificationNames() throws Exception {
        String allowed = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String denied = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String policy = allowAllBut(PREFIX + "subnet/" + denied);
        assertEquals("UnsupportedOperation", launching(policy, spec(allowed).build()));
        // A later specification's subnet, and one given on a network interface instead.
        assertEquals("UnauthorizedOperation", launching(policy, spec(allowed).build(), spec(denied).build()));
        assertEquals("UnauthorizedOperation", launching(policy, spec(null)
                .networkInterfaces(n -> n.deviceIndex(0).subnetId(denied)).build()));
        assertEquals("UnauthorizedOperation", launching(allowAllBut(PREFIX + "key-pair/denied-key"),
                spec(allowed).keyName("denied-key").build()));
        assertEquals("UnauthorizedOperation", launching(allowAllBut(PREFIX + "security-group/sg-0denied"),
                spec(allowed).securityGroups(g -> g.groupId("sg-0denied")).build()));
        assertEquals("UnauthorizedOperation", launching(allowAllBut(PREFIX + "placement-group/denied-group"),
                spec(allowed).placement(p -> p.groupName("denied-group")).build()));
        assertEquals("UnauthorizedOperation", launching(allowAllBut("arn:aws:ec2:us-east-1::image/" + IMAGE),
                spec(allowed).build()));
        // The snapshot a specification's block device mapping makes a volume from.
        assertEquals("UnauthorizedOperation", launching(allowAllBut("arn:aws:ec2:us-east-1::snapshot/snap-0denied"),
                spec(allowed).blockDeviceMappings(b -> b.deviceName("/dev/sdf").ebs(e -> e.snapshotId("snap-0denied")))
                        .build()));
    }

    /**
     * A template config naming its template by its name is checked on that template, as a fleet's is; one giving both
     * its id and its name is read by its id.
     */
    @Test
    void aConfigNamingItsTemplateByItsNameIsCheckedOnThatTemplate() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String first = template(admin, "spot-fleet-iam-" + UUID.randomUUID());
            try {
                String name = "spot-fleet-iam-" + UUID.randomUUID();
                String second = template(admin, name);
                try {
                    String policy = allowAllBut(PREFIX + "launch-template/" + second);
                    assertEquals("UnauthorizedOperation", configured(policy, List.of(
                            config(LaunchTemplateConfig.builder(), first, null),
                            config(LaunchTemplateConfig.builder(), null, name))));
                    assertEquals("UnsupportedOperation", configured(policy, List.of(
                            config(LaunchTemplateConfig.builder(), first, name))));
                    assertEquals("UnauthorizedOperation", configured(allowAllBut(PREFIX + "subnet/subnet-0denied"),
                            List.of(config(LaunchTemplateConfig.builder()
                                    .overrides(o -> o.subnetId("subnet-0denied")), first, null))));
                } finally {
                    admin.deleteLaunchTemplate(r -> r.launchTemplateId(second));
                }
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(first));
            }
        }
    }

    /** The error code a dry run of a spot fleet of {@code specs} gets. */
    private String launching(String policy, SpotFleetLaunchSpecification... specs) throws Exception {
        return spotFleet(policy, List.of(specs), List.of());
    }

    /** The error code a dry run of a spot fleet of {@code configs} gets. */
    private String configured(String policy, List<LaunchTemplateConfig> configs) throws Exception {
        return spotFleet(policy, List.of(), configs);
    }

    private String spotFleet(String policy, List<SpotFleetLaunchSpecification> specs,
                             List<LaunchTemplateConfig> configs) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "spot-fleet-", "spot", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            Ec2Exception error = assertThrows(Ec2Exception.class, () -> caller.requestSpotFleet(r -> r
                    .dryRun(true)
                    .spotFleetRequestConfig(c -> c.targetCapacity(1)
                            .launchSpecifications(specs)
                            .launchTemplateConfigs(configs))));
            return error.awsErrorDetails().errorCode();
        }
    }

    /** A launch specification of the image, into {@code subnet} where it is given. */
    private static SpotFleetLaunchSpecification.Builder spec(String subnet) {
        return SpotFleetLaunchSpecification.builder().imageId(IMAGE).instanceType("t3.micro").subnetId(subnet);
    }

    /** {@code config} naming its template by {@code id} and {@code name}, either left out where null, version 1. */
    private static LaunchTemplateConfig config(LaunchTemplateConfig.Builder config, String id, String name) {
        return config.launchTemplateSpecification(s -> s.launchTemplateId(id).launchTemplateName(name).version("1"))
                .build();
    }

    private static String allowAllBut(String resource) {
        return IamTestPolicies.allowAllBut("ec2:RequestSpotFleet", resource);
    }

    private static String template(Ec2Client admin, String name) {
        return admin.createLaunchTemplate(r -> r.launchTemplateName(name)
                .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro")))
                .launchTemplate().launchTemplateId();
    }
}
