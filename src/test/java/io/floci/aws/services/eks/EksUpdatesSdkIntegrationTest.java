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
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.CreateClusterRequest;
import software.amazon.awssdk.services.eks.model.InvalidParameterException;
import software.amazon.awssdk.services.eks.model.InvalidRequestException;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ListUpdates, deletion protection, the VPC update and the version update through the AWS SDK's EKS client. */
@QuarkusTest
class EksUpdatesSdkIntegrationTest {

    private static final String ACCOUNT = "000000000000";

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

        eks.createNodegroup(r -> r.clusterName(name).nodegroupName("old").subnets(subnetA)
                .nodeRole("arn:aws:iam::" + ACCOUNT + ":role/node"));
        cleanup.register(() -> eks.deleteNodegroup(r -> r.clusterName(name).nodegroupName("old")));
        for (String next : List.of("1.33", "1.34", "1.35")) {
            eks.updateClusterVersion(r -> r.name(name).version(next));
        }
        InvalidRequestException refused = assertThrows(InvalidRequestException.class,
                () -> eks.updateClusterVersion(r -> r.name(name).version("1.36")));
        assertTrue(refused.getMessage().contains("old"), refused.getMessage());
        assertEquals("1.35", eks.describeCluster(r -> r.name(name)).cluster().version());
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
