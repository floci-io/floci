package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.TransitGateway;
import software.amazon.awssdk.services.ec2.model.TransitGatewayAttachment;
import software.amazon.awssdk.services.ec2.model.TransitGatewayRoute;
import software.amazon.awssdk.services.ec2.model.TransitGatewayVpcAttachment;
import software.amazon.awssdk.services.ram.RamClient;
import software.amazon.awssdk.services.ram.model.ResourceOwner;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2RamSharedTransitGatewayIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "333333333333";
    private static final String CONSUMER = "444444444444";
    // Consumers of their own, so the gateways shared with them stay out of CONSUMER's listings, whatever the order.
    private static final String PROPAGATING_CONSUMER = "444444444401";
    private static final String MANAGED_CONSUMER = "444444444402";
    private static final String STRANGER = "555555555555";

    @Inject
    Ec2Service ec2Service;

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

            share(ownerRam, consumerRam, CONSUMER, arn);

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
            // The gateway doesn't accept shared attachments on its own, so this one waits for the owner.
            assertEquals("pendingAcceptance", attachment.stateAsString());
            assertEquals(CONSUMER, attachment.vpcOwnerId());
            String attachmentId = attachment.transitGatewayAttachmentId();

            TransitGatewayAttachment ownersView = ownerEc2.describeTransitGatewayAttachments(request -> request
                    .transitGatewayAttachmentIds(attachmentId)).transitGatewayAttachments().getFirst();
            assertEquals("pendingAcceptance", ownersView.stateAsString());
            assertEquals(CONSUMER, ownersView.resourceOwnerId());
            assertNull(ownersView.association());
            Ec2Exception notTheOwner = assertThrows(Ec2Exception.class, () -> consumerEc2
                    .acceptTransitGatewayVpcAttachment(request -> request.transitGatewayAttachmentId(attachmentId)));
            assertEquals("InvalidTransitGatewayAttachmentID.NotFound", notTheOwner.awsErrorDetails().errorCode());
            Ec2Exception dryRun = assertThrows(Ec2Exception.class, () -> ownerEc2.acceptTransitGatewayVpcAttachment(
                    request -> request.transitGatewayAttachmentId(attachmentId).dryRun(true)));
            assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
            assertEquals("pendingAcceptance", ownerEc2.describeTransitGatewayVpcAttachments(request -> request
                    .transitGatewayAttachmentIds(attachmentId)).transitGatewayVpcAttachments().getFirst()
                    .stateAsString());

            TransitGatewayVpcAttachment accepted = ownerEc2.acceptTransitGatewayVpcAttachment(request -> request
                    .transitGatewayAttachmentId(attachmentId)).transitGatewayVpcAttachment();
            assertEquals("available", accepted.stateAsString());
            assertEquals(CONSUMER, accepted.vpcOwnerId());
            assertEquals(List.of(subnetId), accepted.subnetIds());
            assertEquals("available", consumerEc2.describeTransitGatewayVpcAttachments(request -> request
                    .transitGatewayAttachmentIds(attachmentId)).transitGatewayVpcAttachments().getFirst()
                    .stateAsString());
            Ec2Exception acceptedAlready = assertThrows(Ec2Exception.class, () -> ownerEc2
                    .rejectTransitGatewayVpcAttachment(request -> request.transitGatewayAttachmentId(attachmentId)));
            assertEquals("IncorrectState", acceptedAlready.awsErrorDetails().errorCode());

            Ec2Exception stillAttached = assertThrows(Ec2Exception.class, () -> ownerEc2.deleteTransitGateway(
                    request -> request.transitGatewayId(transitGatewayId)));
            assertEquals("IncorrectState", stillAttached.awsErrorDetails().errorCode());
        }
    }

    /**
     * The owner's route table shows the route a consumer's attachment propagates into it, which the consumer's
     * account holds, as it holds the attachment.
     */
    @Test
    void theOwnersRouteTableShowsTheRouteAConsumersAttachmentPropagates() {
        try (Ec2Client ownerEc2 = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
             Ec2Client consumerEc2 = AwsTestClients.create(Ec2Client.builder(), PROPAGATING_CONSUMER, Region.US_EAST_1);
             RamClient ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1);
             RamClient consumerRam = AwsTestClients.create(RamClient.builder(), PROPAGATING_CONSUMER, Region.US_EAST_1)) {
            TransitGateway gateway = ownerEc2.createTransitGateway(request -> request.description("propagating-hub"))
                    .transitGateway();
            share(ownerRam, consumerRam, PROPAGATING_CONSUMER, gateway.transitGatewayArn());
            String vpcId = consumerEc2.createVpc(request -> request.cidrBlock("10.78.0.0/16")).vpc().vpcId();
            String subnetId = consumerEc2.createSubnet(request -> request.vpcId(vpcId).cidrBlock("10.78.1.0/24")
                    .availabilityZone(REGION + "a")).subnet().subnetId();
            String attachmentId = consumerEc2.createTransitGatewayVpcAttachment(request -> request
                            .transitGatewayId(gateway.transitGatewayId()).vpcId(vpcId).subnetIds(subnetId))
                    .transitGatewayVpcAttachment().transitGatewayAttachmentId();
            ownerEc2.acceptTransitGatewayVpcAttachment(request -> request.transitGatewayAttachmentId(attachmentId));

            List<TransitGatewayRoute> routes = ownerEc2.searchTransitGatewayRoutes(request -> request
                    .transitGatewayRouteTableId(gateway.options().propagationDefaultRouteTableId())
                    .filters(Filter.builder().name("type").values("propagated").build())).routes();

            assertEquals(1, routes.size());
            assertEquals("10.78.0.0/16", routes.getFirst().destinationCidrBlock());
            assertEquals(attachmentId, routes.getFirst().transitGatewayAttachments().getFirst()
                    .transitGatewayAttachmentId());
            assertEquals(vpcId, routes.getFirst().transitGatewayAttachments().getFirst().resourceId());
        }
    }

    /**
     * The owner sees, in its own route tables, the association and propagation a consumer's attachment made, and can
     * undo them and make others: they act on the owner's tables, which the owner manages.
     */
    @Test
    void theOwnerSeesAndChangesAConsumersAttachmentInItsRouteTables() {
        try (Ec2Client ownerEc2 = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
             Ec2Client consumerEc2 = AwsTestClients.create(Ec2Client.builder(), MANAGED_CONSUMER, Region.US_EAST_1);
             RamClient ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1);
             RamClient consumerRam = AwsTestClients.create(RamClient.builder(), MANAGED_CONSUMER, Region.US_EAST_1)) {
            TransitGateway gateway = ownerEc2.createTransitGateway(request -> request.description("managed-hub"))
                    .transitGateway();
            share(ownerRam, consumerRam, MANAGED_CONSUMER, AwsArnUtils.Arn.of("ec2", REGION, OWNER,
                    "transit-gateway/" + gateway.transitGatewayId()).toString());
            String vpcId = consumerEc2.createVpc(request -> request.cidrBlock("10.79.0.0/16")).vpc().vpcId();
            String subnetId = consumerEc2.createSubnet(request -> request.vpcId(vpcId).cidrBlock("10.79.1.0/24")
                    .availabilityZone(REGION + "a")).subnet().subnetId();
            String attachmentId = consumerEc2.createTransitGatewayVpcAttachment(request -> request
                            .transitGatewayId(gateway.transitGatewayId()).vpcId(vpcId).subnetIds(subnetId))
                    .transitGatewayVpcAttachment().transitGatewayAttachmentId();
            ownerEc2.acceptTransitGatewayVpcAttachment(request -> request.transitGatewayAttachmentId(attachmentId));
            String defaultTable = gateway.options().associationDefaultRouteTableId();

            assertEquals(List.of(attachmentId), ownerEc2.getTransitGatewayRouteTableAssociations(request -> request
                            .transitGatewayRouteTableId(defaultTable)).associations().stream()
                    .map(association -> association.transitGatewayAttachmentId()).toList());
            assertEquals(List.of(attachmentId), ownerEc2.getTransitGatewayRouteTablePropagations(request -> request
                            .transitGatewayRouteTableId(defaultTable)).transitGatewayRouteTablePropagations().stream()
                    .map(propagation -> propagation.transitGatewayAttachmentId()).toList());

            assertEquals(List.of(new TransitGatewayRouters.Propagation(defaultTable, attachmentId)),
                    ec2Service.transitGatewayTopology(REGION, gateway.transitGatewayId()).orElseThrow()
                            .propagations());

            ownerEc2.disableTransitGatewayRouteTablePropagation(request -> request
                    .transitGatewayRouteTableId(defaultTable).transitGatewayAttachmentId(attachmentId));
            ownerEc2.disassociateTransitGatewayRouteTable(request -> request
                    .transitGatewayRouteTableId(defaultTable).transitGatewayAttachmentId(attachmentId));

            assertEquals(List.of(), ownerEc2.searchTransitGatewayRoutes(request -> request
                    .transitGatewayRouteTableId(defaultTable)
                    .filters(Filter.builder().name("type").values("propagated").build())).routes());
            assertEquals(List.of(), ownerEc2.getTransitGatewayRouteTableAssociations(request -> request
                    .transitGatewayRouteTableId(defaultTable)).associations());
            assertEquals(List.of(), ownerEc2.getTransitGatewayRouteTablePropagations(request -> request
                    .transitGatewayRouteTableId(defaultTable)).transitGatewayRouteTablePropagations());
            assertEquals(List.of(), ec2Service.transitGatewayTopology(REGION, gateway.transitGatewayId())
                    .orElseThrow().propagations());

            // Enabled again by the owner, the propagation is stored in the consumer's account again, as its automatic
            // one was: what the service holds in that account, read in it, shows it.
            ownerEc2.enableTransitGatewayRouteTablePropagation(request -> request
                    .transitGatewayRouteTableId(defaultTable).transitGatewayAttachmentId(attachmentId));
            List<String> inConsumersAccount = new ArrayList<>();
            RequestScopes.runAs(MANAGED_CONSUMER, REGION, () -> ec2Service.propagationsOf(REGION, defaultTable)
                    .forEach(propagation -> inConsumersAccount.add(propagation.getTransitGatewayAttachmentId())));
            assertEquals(List.of(attachmentId), inConsumersAccount);
            ownerEc2.disableTransitGatewayRouteTablePropagation(request -> request
                    .transitGatewayRouteTableId(defaultTable).transitGatewayAttachmentId(attachmentId));

            String other = ownerEc2.createTransitGatewayRouteTable(request -> request
                    .transitGatewayId(gateway.transitGatewayId())).transitGatewayRouteTable()
                    .transitGatewayRouteTableId();
            ownerEc2.associateTransitGatewayRouteTable(request -> request.transitGatewayRouteTableId(other)
                    .transitGatewayAttachmentId(attachmentId));
            ownerEc2.enableTransitGatewayRouteTablePropagation(request -> request.transitGatewayRouteTableId(other)
                    .transitGatewayAttachmentId(attachmentId));

            assertEquals(other, consumerEc2.describeTransitGatewayAttachments(request -> request
                            .transitGatewayAttachmentIds(attachmentId)).transitGatewayAttachments().getFirst()
                    .association().transitGatewayRouteTableId());
            assertEquals(List.of("10.79.0.0/16"), ownerEc2.searchTransitGatewayRoutes(request -> request
                            .transitGatewayRouteTableId(other)
                            .filters(Filter.builder().name("type").values("propagated").build())).routes().stream()
                    .map(TransitGatewayRoute::destinationCidrBlock).toList());

            // The consumer deleting its attachment ends what the owner made of it.
            consumerEc2.deleteTransitGatewayVpcAttachment(request -> request.transitGatewayAttachmentId(attachmentId));
            assertEquals(List.of(), ownerEc2.getTransitGatewayRouteTablePropagations(request -> request
                    .transitGatewayRouteTableId(other)).transitGatewayRouteTablePropagations());
        }
    }

    /** Shares {@code arn} with {@code consumer}, who accepts. */
    private static void share(RamClient ownerRam, RamClient consumerRam, String consumer, String arn) {
        String shareArn = ownerRam.createResourceShare(request -> request
                .name("tgw-accepted-" + UUID.randomUUID())
                .principals(consumer)
                .resourceArns(arn)
                .allowExternalPrincipals(true)).resourceShare().resourceShareArn();
        String invitationArn = consumerRam.getResourceShareInvitations(
                request -> request.resourceShareArns(shareArn)).resourceShareInvitations().getFirst()
                .resourceShareInvitationArn();
        consumerRam.acceptResourceShareInvitation(request -> request
                .resourceShareInvitationArn(invitationArn)
                .clientToken(UUID.randomUUID().toString()));
    }

    private static void assertNotFound(Runnable call) {
        Ec2Exception error = assertThrows(Ec2Exception.class, call::run);
        assertEquals("InvalidTransitGatewayID.NotFound", error.awsErrorDetails().errorCode());
    }
}
