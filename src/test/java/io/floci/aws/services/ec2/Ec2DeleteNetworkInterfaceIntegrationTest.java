package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class Ec2DeleteNetworkInterfaceIntegrationTest {

    @Test
    void deletingThePrimaryInterfaceOfALaunchedInstanceReportsItInUse() {
        try (Ec2Client owner = AwsTestClients.create(Ec2Client.builder(), "100000002120", Region.US_EAST_1);
             Ec2Client other = AwsTestClients.create(Ec2Client.builder(), "100000002121", Region.US_EAST_1)) {
            Instance instance = owner.runInstances(request -> request.imageId("ami-amazonlinux2023")
                    .instanceType("t2.micro").minCount(1).maxCount(1)).instances().getFirst();
            try {
                String eni = instance.networkInterfaces().getFirst().networkInterfaceId();
                assertAwsError("InvalidParameterValue", 400, "Network interface '" + eni + "' is currently in use.",
                        () -> owner.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
                assertAwsError("InvalidNetworkInterfaceID.NotFound", 400,
                        () -> other.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));

                NetworkInterface described = owner.describeNetworkInterfaces(request -> request.networkInterfaceIds(eni))
                        .networkInterfaces().getFirst();
                assertEquals(instance.instanceId(), described.attachment().instanceId());
            } finally {
                owner.terminateInstances(request -> request.instanceIds(instance.instanceId()));
            }
        }
    }
}
