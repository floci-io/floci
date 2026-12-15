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
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.FleetLaunchTemplateOverridesRequest;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.TagSpecification;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An instant {@code CreateFleet} is checked as {@code ec2:CreateFleet} on what its request names: each config's
 * launch template, and each override's subnet, image and placement group, and on the instances it launches.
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

    @Test
    void aFleetTaggingOnlyItselfLaunchesInstancesItsTagsNeitherSatisfyNorRefuse() throws Exception {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet","ec2:CreateTags"],
                "Resource":"*"},{"Effect":"Deny","Action":"ec2:CreateFleet","Resource":"%s",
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

    @Test
    void aLaterOverridesSubnetIsCheckedPastAnOverrideNamingNone() throws Exception {
        String denied = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        try (Ec2Client admin = admin()) {
            String template = template(admin);
            try {
                String policy = allowAllBut(PREFIX + "subnet/" + denied);
                assertEquals("DryRunOperation", fleet(policy, template,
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

    /** The error code a dry run of an instant fleet from {@code template} with {@code overrides} gets. */
    private String fleet(String policy, String template, FleetLaunchTemplateOverridesRequest... overrides)
            throws Exception {
        return fleet(policy, template, List.of(), overrides);
    }

    /** As {@link #fleet(String, String, FleetLaunchTemplateOverridesRequest...)}, the request carrying {@code tags}. */
    private String fleet(String policy, String template, List<TagSpecification> tags,
                         FleetLaunchTemplateOverridesRequest... overrides) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "fleet-", "fleet", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            Ec2Exception error = assertThrows(Ec2Exception.class, () -> caller.createFleet(r -> r
                    .type("instant")
                    .dryRun(true)
                    .tagSpecifications(tags)
                    .targetCapacitySpecification(t -> t.totalTargetCapacity(1).defaultTargetCapacityType("on-demand"))
                    .launchTemplateConfigs(c -> c
                            .launchTemplateSpecification(s -> s.launchTemplateId(template).version("1"))
                            .overrides(overrides))));
            return error.awsErrorDetails().errorCode();
        }
    }

    private static TagSpecification tagged(ResourceType type) {
        return TagSpecification.builder().resourceType(type).tags(tag -> tag.key("team").value("blue")).build();
    }

    private static FleetLaunchTemplateOverridesRequest.Builder override(String subnet) {
        return FleetLaunchTemplateOverridesRequest.builder().instanceType("t3.micro").imageId(IMAGE).subnetId(subnet);
    }

    private static String allow(List<String> resources) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateFleet","Resource":%s}]}
                """.formatted(resources.stream().map(resource -> "\"" + resource + "\"").toList());
    }

    private static String allowAllBut(String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateFleet","Resource":"*"},
                {"Effect":"Deny","Action":"ec2:CreateFleet","Resource":"%s"}]}
                """.formatted(resource);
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
