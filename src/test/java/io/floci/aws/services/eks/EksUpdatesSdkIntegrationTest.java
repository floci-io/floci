package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.InvalidRequestException;
import software.amazon.awssdk.services.eks.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eks.model.UpdateType;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ListUpdates, deletion protection and the VPC update through the AWS SDK's EKS client. */
@QuarkusTest
class EksUpdatesSdkIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    Ec2Service ec2Service;

    @Test
    void listUpdatesAndTheVpcUpdateAndDeletionProtectionWorkThroughTheSdk() {
        ec2Service.ensureDefaultResources("us-east-1");
        String subnetA = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String subnetB = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String subnetC = Ec2Service.defaultSubnetId("us-east-1", "c", ACCOUNT);
        String name = "updates-sdk-" + UUID.randomUUID().toString().substring(0, 8);
        try (EksClient eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            eks.createCluster(r -> r.name(name).roleArn("arn:aws:iam::" + ACCOUNT + ":role/eks-role")
                    .deletionProtection(true)
                    .resourcesVpcConfig(v -> v.subnetIds(subnetA, subnetB)));
            try {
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
            } finally {
                eks.updateClusterConfig(r -> r.name(name).deletionProtection(false));
                eks.deleteCluster(r -> r.name(name));
            }
        }
    }
}
