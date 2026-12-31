package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The transit gateway refusals as an SDK client sees them, with the read after a refusal that could have
 * moved state. The wire shapes the SDK cannot show are in {@code Ec2TransitGatewayValidationIntegrationTest}.
 */
@QuarkusTest
class Ec2TransitGatewayRefusalSdkIntegrationTest {

    private static final String BOGUS_ROUTE_TABLE = "tgw-rtb-00000000000000000";
    private static final String BOGUS_GATEWAY = "tgw-00000000000000000";

    private static void refused(Supplier<Object> call, String code, String message) {
        Ec2Exception thrown = assertThrows(Ec2Exception.class, call::get);
        assertEquals(400, thrown.statusCode());
        assertEquals(code, thrown.awsErrorDetails().errorCode());
        assertEquals(message, thrown.awsErrorDetails().errorMessage());
    }

    private static String createGateway(Ec2Client client) {
        return client.createTransitGateway(r -> { }).transitGateway().transitGatewayId();
    }

    @Test
    void routeTableReadsOfAnUnknownTableAreRefused() {
        String message = "Transit Gateway Route Table " + BOGUS_ROUTE_TABLE + " was deleted or does not exist.";
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            refused(() -> client.getTransitGatewayRouteTableAssociations(
                    r -> r.transitGatewayRouteTableId(BOGUS_ROUTE_TABLE)), "InvalidRouteTableID.NotFound", message);
            refused(() -> client.getTransitGatewayRouteTablePropagations(
                    r -> r.transitGatewayRouteTableId(BOGUS_ROUTE_TABLE)), "InvalidRouteTableID.NotFound", message);
        }
    }

    @Test
    void deletingARouteThatIsNotThereNamesTheTable() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String routeTable = client.createTransitGatewayRouteTable(r -> r.transitGatewayId(createGateway(client)))
                    .transitGatewayRouteTable().transitGatewayRouteTableId();
            client.createTransitGatewayRoute(r -> r.transitGatewayRouteTableId(routeTable)
                    .destinationCidrBlock("10.215.99.0/24").blackhole(true));
            refused(() -> client.deleteTransitGatewayRoute(
                            r -> r.transitGatewayRouteTableId(routeTable).destinationCidrBlock("192.0.2.0/24")),
                    "InvalidRoute.NotFound",
                    "Route 192.0.2.0/24 does not exists in Transit Gateway Route Table " + routeTable + ".");
            assertEquals("10.215.99.0/24", client.searchTransitGatewayRoutes(r -> r
                    .transitGatewayRouteTableId(routeTable)
                    .filters(f -> f.name("route-search.exact-match").values("10.215.99.0/24")))
                    .routes().get(0).destinationCidrBlock());
        }
    }

    @Test
    void creatingAPeeringToAnUnknownOwnGatewayIsRefused() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String requester = createGateway(client);
            refused(() -> client.createTransitGatewayPeeringAttachment(r -> r.transitGatewayId(requester)
                            .peerTransitGatewayId(BOGUS_GATEWAY).peerAccountId("000000000000").peerRegion("us-east-1")),
                    "InvalidTransitGatewayID.NotFound",
                    "Transit Gateway " + BOGUS_GATEWAY + " was deleted or does not exist.");
            assertTrue(client.describeTransitGatewayPeeringAttachments(r -> r
                    .filters(f -> f.name("transit-gateway-id").values(requester)))
                    .transitGatewayPeeringAttachments().isEmpty());
        }
    }

    @Test
    void theRequesterCannotAcceptItsOwnPeering() {
        // Two distinct gateways in the same account and Region: AWS still refuses the requester's own accept
        // (aws-emulator-evaluation-suite's check_op_contract_create_transit_gateway_peering_attachment.py
        // asserts exactly this refusal), so it is not only the literal same-gateway case that is refused.
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String attachmentId = client.createTransitGatewayPeeringAttachment(
                            r -> r.transitGatewayId(createGateway(client)).peerTransitGatewayId(createGateway(client))
                                    .peerAccountId("000000000000").peerRegion("us-east-1"))
                    .transitGatewayPeeringAttachment().transitGatewayAttachmentId();
            refused(() -> client.acceptTransitGatewayPeeringAttachment(r -> r.transitGatewayAttachmentId(attachmentId)),
                    "InvalidParameterValue", "Cannot accept " + attachmentId + " as the source of the peering request.");
            assertEquals("pendingAcceptance", client.describeTransitGatewayPeeringAttachments(
                    r -> r.transitGatewayAttachmentIds(attachmentId)).transitGatewayPeeringAttachments().get(0)
                    .stateAsString());
        }
    }

    @Test
    void vpcAttachmentsRefuseAFilterTheyDoNotModelAndRouteSearchRefusesASmallMaxResults() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            refused(() -> client.describeTransitGatewayVpcAttachments(r -> r.filters(
                            f -> f.name("resource-type").values("vpc"))),
                    "InvalidParameterValue", "Value (resource-type) for parameter Filter is invalid. ");
            // Documented only on the resource-agnostic describe, which accepts it.
            refused(() -> client.describeTransitGatewayVpcAttachments(r -> r.filters(
                            f -> f.name("association.transit-gateway-policy-table-id").values("ptb-1"))),
                    "InvalidParameterValue",
                    "Value (association.transit-gateway-policy-table-id) for parameter Filter is invalid. ");
            String routeTable = client.createTransitGatewayRouteTable(r -> r.transitGatewayId(createGateway(client)))
                    .transitGatewayRouteTable().transitGatewayRouteTableId();
            refused(() -> client.searchTransitGatewayRoutes(r -> r.transitGatewayRouteTableId(routeTable)
                            .filters(f -> f.name("state").values("active")).maxResults(4)),
                    "InvalidMaxResults",
                    "Value ( 4 ) for parameter maxResults is invalid. Expecting a value greater than or equal to 5.");
        }
    }
}
