package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.TransitGatewayVpcAttachment;
import software.amazon.awssdk.services.ram.RamClient;
import software.amazon.awssdk.services.ram.model.ResourceOwner;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2RamSharedTransitGatewayIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "333333333333";
    private static final String CONSUMER = "444444444444";
    private static final String STRANGER = "555555555555";

    @Test
    void acceptedRamShareMakesGatewayReadableAndAttachableFromConsumer() {
        try (Ec2Client ownerEc2 = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
             Ec2Client consumerEc2 = AwsTestClients.create(Ec2Client.builder(), CONSUMER, Region.US_EAST_1);
             Ec2Client strangerEc2 = AwsTestClients.create(Ec2Client.builder(), STRANGER, Region.US_EAST_1);
             RamClient ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1);
             RamClient consumerRam = AwsTestClients.create(RamClient.builder(), CONSUMER, Region.US_EAST_1)) {

            String transitGatewayId = ownerEc2.createTransitGateway(
                    request -> request.description("ram-shared-hub")).transitGateway().transitGatewayId();
            String arn = AwsArnUtils.Arn.of("ec2", REGION, OWNER,
                    "transit-gateway/" + transitGatewayId).toString();

            assertEquals(transitGatewayId, ownerEc2.describeTransitGateways(
                    request -> request.transitGatewayIds(transitGatewayId)).transitGateways().getFirst()
                    .transitGatewayId());

            String pendingShareArn = ownerRam.createResourceShare(request -> request
                    .name("tgw-pending-" + UUID.randomUUID())
                    .principals(CONSUMER)
                    .resourceArns(arn)
                    .allowExternalPrincipals(true)).resourceShare().resourceShareArn();
            assertEquals("PENDING", consumerRam.getResourceShareInvitations(
                    request -> request.resourceShareArns(pendingShareArn)).resourceShareInvitations().getFirst()
                    .statusAsString());
            assertNotFound(() -> consumerEc2.describeTransitGateways(
                    request -> request.transitGatewayIds(transitGatewayId)));
            assertTrue(consumerEc2.describeTransitGateways().transitGateways().isEmpty());

            String shareArn = ownerRam.createResourceShare(request -> request
                    .name("tgw-accepted-" + UUID.randomUUID())
                    .principals(CONSUMER)
                    .resourceArns(arn)
                    .allowExternalPrincipals(true)).resourceShare().resourceShareArn();
            String invitationArn = consumerRam.getResourceShareInvitations(
                    request -> request.resourceShareArns(shareArn)).resourceShareInvitations().getFirst()
                    .resourceShareInvitationArn();
            consumerRam.acceptResourceShareInvitation(request -> request
                    .resourceShareInvitationArn(invitationArn)
                    .clientToken(UUID.randomUUID().toString()));

            assertTrue(consumerRam.listResources(request -> request.resourceOwner(ResourceOwner.OTHER_ACCOUNTS))
                    .resources().stream().anyMatch(resource -> arn.equals(resource.arn())));

            assertEquals(transitGatewayId, consumerEc2.describeTransitGateways(
                    request -> request.transitGatewayIds(transitGatewayId)).transitGateways().getFirst()
                    .transitGatewayId());
            assertTrue(consumerEc2.describeTransitGateways().transitGateways().stream()
                    .anyMatch(gateway -> transitGatewayId.equals(gateway.transitGatewayId())));
            assertNotFound(() -> strangerEc2.describeTransitGateways(
                    request -> request.transitGatewayIds(transitGatewayId)));
            assertNotFound(() -> consumerEc2.modifyTransitGateway(request -> request
                    .transitGatewayId(transitGatewayId)
                    .description("consumer must not modify the owner's gateway")));

            String vpcId = consumerEc2.createVpc(
                    request -> request.cidrBlock("10.77.0.0/16")).vpc().vpcId();
            String subnetId = consumerEc2.createSubnet(request -> request
                    .vpcId(vpcId)
                    .cidrBlock("10.77.1.0/24")
                    .availabilityZone(REGION + "a")).subnet().subnetId();

            TransitGatewayVpcAttachment attachment = consumerEc2.createTransitGatewayVpcAttachment(
                    request -> request.transitGatewayId(transitGatewayId).vpcId(vpcId).subnetIds(subnetId))
                    .transitGatewayVpcAttachment();
            assertEquals(transitGatewayId, attachment.transitGatewayId());
            assertEquals(vpcId, attachment.vpcId());
            assertEquals("available", attachment.stateAsString());
            assertEquals(CONSUMER, attachment.vpcOwnerId());

            Ec2Exception stillAttached = assertThrows(Ec2Exception.class, () -> ownerEc2.deleteTransitGateway(
                    request -> request.transitGatewayId(transitGatewayId)));
            assertEquals("IncorrectState", stillAttached.awsErrorDetails().errorCode());
        }
    }

    private static void assertNotFound(Runnable call) {
        Ec2Exception error = assertThrows(Ec2Exception.class, call::run);
        assertEquals("InvalidTransitGatewayID.NotFound", error.awsErrorDetails().errorCode());
    }
}
