package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.CreateClusterRequest;
import software.amazon.awssdk.services.eks.model.CreateNodegroupRequest;
import software.amazon.awssdk.services.eks.model.InvalidParameterException;
import software.amazon.awssdk.services.eks.model.InvalidRequestException;
import software.amazon.awssdk.services.eks.model.Nodegroup;
import software.amazon.awssdk.services.eks.model.NodegroupStatus;
import software.amazon.awssdk.services.eks.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eks.model.Update;
import software.amazon.awssdk.services.eks.model.UpdateParamType;
import software.amazon.awssdk.services.eks.model.UpdateStatus;
import software.amazon.awssdk.services.eks.model.UpdateType;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ListUpdates, deletion protection, the VPC update and the version updates through the AWS SDK's EKS client. */
@QuarkusTest
class EksUpdatesSdkIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String NODE_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/node";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    Ec2Service ec2Service;

    @RegisterExtension
    final PartitionCleanup cleanup = PartitionCleanup.strict();

    private final String subnetA = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
    private final String subnetB = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
    private EksClient eks;

    @BeforeEach
    void setUp() {
        ec2Service.ensureDefaultResources("us-east-1");
        eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        cleanup.register(eks::close);
    }

    @Test
    void listUpdatesAndTheVpcUpdateAndDeletionProtectionWorkThroughTheSdk() {
        String subnetC = Ec2Service.defaultSubnetId("us-east-1", "c", ACCOUNT);
        String name = createCluster("updates-sdk-", r -> r.deletionProtection(true));
        cleanup.register(() -> eks.updateClusterConfig(r -> r.name(name).deletionProtection(false)));

        assertEquals("AWS_MANAGED", eks.describeCluster(r -> r.name(name)).cluster()
                .resourcesVpcConfig().controlPlaneEgressModeAsString());
        assertEquals(List.of(), eks.listUpdates(r -> r.name(name)).updateIds());

        InvalidRequestException refused = assertThrows(InvalidRequestException.class,
                () -> eks.deleteCluster(r -> r.name(name)));
        assertTrue(refused.getMessage().contains("DeletionProtection"), refused.getMessage());

        String updateId = eks.updateClusterConfig(r -> r.name(name)
                .resourcesVpcConfig(v -> v.subnetIds(subnetB, subnetC))).update().id();
        assertEquals(List.of(subnetB, subnetC),
                eks.describeCluster(r -> r.name(name)).cluster().resourcesVpcConfig().subnetIds());
        assertEquals(UpdateType.VPC_CONFIG_UPDATE, eks.describeUpdate(r -> r.name(name).updateId(updateId))
                .update().type());
        assertEquals(List.of(updateId), eks.listUpdates(r -> r.name(name)).updateIds());

        assertThrows(ResourceNotFoundException.class,
                () -> eks.listUpdates(r -> r.name(name).nodegroupName("no-such-nodegroup")));
        ResourceNotFoundException missing = assertThrows(ResourceNotFoundException.class,
                () -> eks.listUpdates(r -> r.name(name + "-missing")));
        assertTrue(missing.getMessage().contains("No cluster found for name: " + name + "-missing."),
                missing.getMessage());
    }

    @Test
    void theVersionMovesOneMinorUpAsAnUpdateDescribeUpdateFinds() {
        String name = createCluster("version-sdk-", r -> r.version("1.35"));

        for (String refused : List.of("1.34", "1.35", "1.37", "latest", "1.99999999999")) {
            assertThrows(InvalidParameterException.class,
                    () -> eks.updateClusterVersion(r -> r.name(name).version(refused)), refused);
        }
        assertEquals("1.35", eks.describeCluster(r -> r.name(name)).cluster().version());
        assertEquals(List.of(), eks.listUpdates(r -> r.name(name)).updateIds());

        Update started = eks.updateClusterVersion(r -> r.name(name).version("1.36").clientRequestToken("t1"))
                .update();
        assertEquals(UpdateType.VERSION_UPDATE, started.type());
        assertEquals(UpdateStatus.IN_PROGRESS, started.status());
        assertEquals("1.36", started.params().stream()
                .filter(p -> p.type() == UpdateParamType.VERSION).findFirst().orElseThrow().value());

        assertEquals("1.36", eks.describeCluster(r -> r.name(name)).cluster().version());
        assertEquals(UpdateStatus.SUCCESSFUL, eks.describeUpdate(r -> r.name(name).updateId(started.id()))
                .update().status());
        // A retry with the token finds the update rather than being refused for naming the current version.
        assertEquals(started.id(), eks.updateClusterVersion(r -> r.name(name).version("1.36")
                .clientRequestToken("t1")).update().id());
        assertThrows(InvalidParameterException.class, () -> eks.updateClusterVersion(r -> r.name(name)
                .version("1.37").clientRequestToken("t1")));
        assertEquals(List.of(started.id()), eks.listUpdates(r -> r.name(name)).updateIds());
        assertThrows(ResourceNotFoundException.class,
                () -> eks.updateClusterVersion(r -> r.name(name + "-missing").version("1.36")));
    }

    @Test
    void aNodeGroupMoreThanThreeMinorsBehindRefusesTheUpdate() {
        String name = createCluster("skew-sdk-", r -> r.version("1.32"));

        createNodegroup(name, "old", r -> { });
        for (String next : List.of("1.33", "1.34", "1.35")) {
            eks.updateClusterVersion(r -> r.name(name).version(next));
        }
        InvalidRequestException refused = assertThrows(InvalidRequestException.class,
                () -> eks.updateClusterVersion(r -> r.name(name).version("1.36")));
        assertTrue(refused.getMessage().contains("old"), refused.getMessage());
        assertEquals("1.35", eks.describeCluster(r -> r.name(name)).cluster().version());

        eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("old").version("1.35"));
        eks.updateClusterVersion(r -> r.name(name).version("1.36"));
        assertEquals("1.36", eks.describeCluster(r -> r.name(name)).cluster().version());
    }

    @Test
    void aNodeGroupFollowsTheClusterAndRollsBackOneMinor() {
        String name = createCluster("nodegroup-version-sdk-", r -> r.version("1.35"));
        createNodegroup(name, "system", r -> { });
        eks.updateClusterVersion(r -> r.name(name).version("1.36"));
        assertEquals("1.35", nodegroup(name, "system").version());

        for (String refused : List.of("1.37", "1.33", "latest")) {
            assertThrows(InvalidParameterException.class, () -> eks.updateNodegroupVersion(r -> r.clusterName(name)
                    .nodegroupName("system").version(refused)), refused);
        }
        for (String release : List.of("1.36.0-20260101", "1.36-eks-1")) {
            InvalidParameterException otherRelease = assertThrows(InvalidParameterException.class,
                    () -> eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("system")
                            .releaseVersion(release)), release);
            assertTrue(otherRelease.getMessage().contains(release), otherRelease.getMessage());
        }

        Update started = eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("system").version("1.36")
                .releaseVersion("1.36.0-20260101").clientRequestToken("t1")).update();
        assertEquals(UpdateType.VERSION_UPDATE, started.type());
        assertEquals(UpdateStatus.IN_PROGRESS, started.status());
        assertEquals("1.36", param(started, UpdateParamType.VERSION));
        assertEquals("1.36.0-20260101", param(started, UpdateParamType.RELEASE_VERSION));
        assertEquals("1.36", nodegroup(name, "system").version());
        assertEquals("1.36.0-20260101", nodegroup(name, "system").releaseVersion());
        assertEquals(NodegroupStatus.ACTIVE, nodegroup(name, "system").status());

        assertEquals(UpdateStatus.SUCCESSFUL, eks.describeUpdate(r -> r.name(name).nodegroupName("system")
                .updateId(started.id())).update().status());
        assertEquals(List.of(started.id()),
                eks.listUpdates(r -> r.name(name).nodegroupName("system")).updateIds());
        List<String> clusterUpdates = eks.listUpdates(r -> r.name(name)).updateIds();
        assertEquals(1, clusterUpdates.size());
        assertThrows(ResourceNotFoundException.class, () -> eks.describeUpdate(r -> r.name(name)
                .nodegroupName("system").updateId(clusterUpdates.getFirst())));
        assertThrows(ResourceNotFoundException.class,
                () -> eks.describeUpdate(r -> r.name(name).updateId(started.id())), "without nodegroupName");

        assertEquals(started.id(), eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("system")
                .version("1.36").releaseVersion("1.36.0-20260101").clientRequestToken("t1")).update().id());
        assertThrows(InvalidParameterException.class, () -> eks.updateNodegroupVersion(r -> r.clusterName(name)
                .nodegroupName("system").version("1.35").clientRequestToken("t1")));

        // No version: the newest release of the version the node group is on, which is not the one requested above.
        eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("system"));
        assertEquals("1.36", nodegroup(name, "system").version());
        assertNotEquals("1.36.0-20260101", nodegroup(name, "system").releaseVersion());

        eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("system").version("1.35"));
        assertEquals("1.35", nodegroup(name, "system").version());
        assertThrows(InvalidParameterException.class, () -> eks.updateNodegroupVersion(r -> r.clusterName(name)
                .nodegroupName("system").version("1.34")), "a second version back");
        assertThrows(ResourceNotFoundException.class,
                () -> eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("missing")));
    }

    @Test
    void theUpdatesOfADeletedNodeGroupAreNotThoseOfOneMadeAgain() {
        String name = createCluster("nodegroup-again-sdk-", r -> r.version("1.35"));
        createNodegroup(name, "again", r -> { });
        eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("again"));
        eks.deleteNodegroup(r -> r.clusterName(name).nodegroupName("again"));
        // The cleanup of the first one, registered when it was created, deletes this one.
        eks.createNodegroup(r -> r.clusterName(name).nodegroupName("again").subnets(subnetA).nodeRole(NODE_ROLE));

        assertEquals(List.of(), eks.listUpdates(r -> r.name(name).nodegroupName("again")).updateIds());
    }

    @Test
    void aNodeGroupMovesToAnotherVersionOfItsOwnLaunchTemplateOnly() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        cleanup.register(ec2::close);
        String own = launchTemplate(ec2, "own-" + suffix, "ami-0123456789abcdef0");
        String other = launchTemplate(ec2, "other-" + suffix, null);
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(own)
                .launchTemplateData(d -> d.imageId("ami-0fedcba9876543210")));
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(own).launchTemplateData(d -> d.ebsOptimized(true)));
        String name = createCluster("nodegroup-template-sdk-", r -> r.version("1.35"));
        createNodegroup(name, "custom", r -> r.launchTemplate(t -> t.id(own).version("1")));
        createNodegroup(name, "plain", r -> { });

        InvalidParameterException version = assertThrows(InvalidParameterException.class,
                () -> eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("custom").version("1.35")));
        assertTrue(version.getMessage().contains("kubernetesVersion"), version.getMessage());
        assertThrows(InvalidParameterException.class,
                () -> eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("custom")));
        for (String nodegroup : List.of("custom", "plain")) {
            assertThrows(InvalidParameterException.class, () -> eks.updateNodegroupVersion(r -> r.clusterName(name)
                    .nodegroupName(nodegroup).launchTemplate(t -> t.id(other).version("1"))), nodegroup);
        }

        InvalidParameterException noAmi = assertThrows(InvalidParameterException.class,
                () -> eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("custom")
                        .launchTemplate(t -> t.id(own).version("3"))));
        assertTrue(noAmi.getMessage().contains("must specify an AMI"), noAmi.getMessage());
        assertEquals("1", nodegroup(name, "custom").launchTemplate().version());

        // Named another way than at creation: still its template, and the node group keeps the id it was created with.
        Update update = eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("custom")
                .launchTemplate(t -> t.name("own-" + suffix).version("2"))).update();
        assertEquals("own-" + suffix, param(update, UpdateParamType.LAUNCH_TEMPLATE_NAME));
        assertEquals("2", param(update, UpdateParamType.LAUNCH_TEMPLATE_VERSION));
        Nodegroup updated = nodegroup(name, "custom");
        assertEquals(own, updated.launchTemplate().id());
        assertEquals("2", updated.launchTemplate().version());
        assertEquals("ami-0fedcba9876543210", updated.releaseVersion());
        assertEquals("1.35", updated.version());

        // No version: the template's default one, which the node group then reports.
        eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("custom").launchTemplate(t -> t.id(own)));
        assertEquals("1", nodegroup(name, "custom").launchTemplate().version());
        assertEquals("ami-0123456789abcdef0", nodegroup(name, "custom").releaseVersion());
    }

    @Test
    void aNodeGroupWithoutACustomAmiDoesNotMoveToATemplateVersionWithOne() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        cleanup.register(ec2::close);
        String template = launchTemplate(ec2, "no-ami-" + suffix, null);
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template)
                .launchTemplateData(d -> d.imageId("ami-0123456789abcdef0")));
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template)
                .launchTemplateData(d -> d.ebsOptimized(false)));
        String name = createCluster("nodegroup-no-ami-sdk-", r -> r.version("1.35"));
        createNodegroup(name, "optimized", r -> r.launchTemplate(t -> t.id(template).version("1")));
        String release = nodegroup(name, "optimized").releaseVersion();

        InvalidParameterException ami = assertThrows(InvalidParameterException.class,
                () -> eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("optimized")
                        .launchTemplate(t -> t.id(template).version("2"))));
        assertTrue(ami.getMessage().contains("must not specify an AMI"), ami.getMessage());
        assertEquals("1", nodegroup(name, "optimized").launchTemplate().version());
        assertEquals(release, nodegroup(name, "optimized").releaseVersion());

        eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("optimized")
                .launchTemplate(t -> t.id(template).version("3")));
        assertEquals("3", nodegroup(name, "optimized").launchTemplate().version());
        assertEquals(release, nodegroup(name, "optimized").releaseVersion());
    }

    @Test
    void aNodeGroupReportsTheNumberThatLatestAndDefaultStoodFor() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        cleanup.register(ec2::close);
        String template = launchTemplate(ec2, "named-" + suffix, "ami-0123456789abcdef0");
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template)
                .launchTemplateData(d -> d.imageId("ami-0fedcba9876543210")));
        String name = createCluster("nodegroup-latest-sdk-", r -> r.version("1.35"));
        createNodegroup(name, "custom", r -> r.launchTemplate(t -> t.id(template).version("1")));

        Update latest = eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("custom")
                .launchTemplate(t -> t.id(template).version("$Latest"))).update();
        assertEquals("2", param(latest, UpdateParamType.LAUNCH_TEMPLATE_VERSION));
        // A later version of the template is not the one the node group moved to.
        ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template)
                .launchTemplateData(d -> d.imageId("ami-00000000000000003")));
        assertEquals("2", nodegroup(name, "custom").launchTemplate().version());
        assertEquals("ami-0fedcba9876543210", nodegroup(name, "custom").releaseVersion());

        Update byDefault = eks.updateNodegroupVersion(r -> r.clusterName(name).nodegroupName("custom")
                .launchTemplate(t -> t.id(template).version("$Default"))).update();
        assertEquals("1", param(byDefault, UpdateParamType.LAUNCH_TEMPLATE_VERSION));
        assertEquals("1", nodegroup(name, "custom").launchTemplate().version());
        assertEquals("ami-0123456789abcdef0", nodegroup(name, "custom").releaseVersion());
    }

    private String launchTemplate(Ec2Client ec2, String name, String imageId) {
        String id = ec2.createLaunchTemplate(r -> r.launchTemplateName(name)
                .launchTemplateData(d -> d.imageId(imageId).ebsOptimized(true))).launchTemplate().launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(r -> r.launchTemplateId(id)));
        return id;
    }

    private void createNodegroup(String cluster, String nodegroup, Consumer<CreateNodegroupRequest.Builder> settings) {
        eks.createNodegroup(r -> settings.accept(r.clusterName(cluster).nodegroupName(nodegroup).subnets(subnetA)
                .nodeRole(NODE_ROLE)));
        cleanup.register(() -> eks.deleteNodegroup(r -> r.clusterName(cluster).nodegroupName(nodegroup)));
    }

    private Nodegroup nodegroup(String cluster, String nodegroup) {
        return eks.describeNodegroup(r -> r.clusterName(cluster).nodegroupName(nodegroup)).nodegroup();
    }

    private static String param(Update update, UpdateParamType type) {
        return update.params().stream().filter(p -> p.type() == type).findFirst().orElseThrow().value();
    }

    /**
     * Creates a cluster in {@link #subnetA} and {@link #subnetB}, with {@code settings} on top, and returns its name.
     * It is deleted after the test, once everything the test registered later is, and also when one of those fails.
     */
    private String createCluster(String namePrefix, Consumer<CreateClusterRequest.Builder> settings) {
        String name = namePrefix + UUID.randomUUID().toString().substring(0, 8);
        eks.createCluster(r -> settings.accept(r.name(name).roleArn("arn:aws:iam::" + ACCOUNT + ":role/eks-role")
                .resourcesVpcConfig(v -> v.subnetIds(subnetA, subnetB))));
        cleanup.register(() -> eks.deleteCluster(r -> r.name(name)));
        return name;
    }
}
