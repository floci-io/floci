package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.InternetGateway;
import software.amazon.awssdk.services.ec2.model.InternetGatewayAttachment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** DeleteInternetGateway refuses a gateway still attached to a VPC, as AWS does, until it is detached. */
@QuarkusTest
class Ec2InternetGatewayDeletionIntegrationTest {

    private static final String ACCOUNT = "111122223333";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void attachedGatewayIsRefusedWithDependencyViolationUntilDetached() {
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(client::close);
        String vpc = client.createVpc(request -> request.cidrBlock("10.137.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(vpc)));
        String igw = client.createInternetGateway(request -> {}).internetGateway().internetGatewayId();
        cleanup.register(() -> removeIfPresent(client, igw));
        client.attachInternetGateway(request -> request.internetGatewayId(igw).vpcId(vpc));

        Ec2Exception refused = assertThrows(Ec2Exception.class,
                () -> client.deleteInternetGateway(request -> request.internetGatewayId(igw)));
        assertEquals("DependencyViolation", refused.awsErrorDetails().errorCode());
        assertEquals(400, refused.statusCode());
        assertEquals(1, client.describeInternetGateways(request -> request.internetGatewayIds(igw))
                .internetGateways().get(0).attachments().size());

        client.detachInternetGateway(request -> request.internetGatewayId(igw).vpcId(vpc));
        client.deleteInternetGateway(request -> request.internetGatewayId(igw));

        Ec2Exception gone = assertThrows(Ec2Exception.class,
                () -> client.deleteInternetGateway(request -> request.internetGatewayId(igw)));
        assertEquals("InvalidInternetGatewayID.NotFound", gone.awsErrorDetails().errorCode());
    }

    /** Detaches and deletes the gateway when an assertion failed before the test removed it itself. */
    private static void removeIfPresent(Ec2Client client, String igw) {
        for (InternetGateway gateway : client.describeInternetGateways(request -> request.filters(
                Filter.builder().name("internet-gateway-id").values(igw).build())).internetGateways()) {
            for (InternetGatewayAttachment attachment : gateway.attachments()) {
                client.detachInternetGateway(request -> request.internetGatewayId(igw).vpcId(attachment.vpcId()));
            }
            client.deleteInternetGateway(request -> request.internetGatewayId(igw));
        }
    }
}
