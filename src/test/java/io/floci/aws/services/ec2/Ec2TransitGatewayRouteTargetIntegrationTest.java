package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateRouteRequest;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Route;
import software.amazon.awssdk.services.ec2.model.RouteTable;

import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A VPC route whose target is a transit gateway, as AWS answers it (measured in us-east-1, 2026-12-09): accepted only
 * while the gateway has an available attachment in the route table's VPC, active while it has, and a blackhole, kept,
 * once the attachment is deleted.
 */
@QuarkusTest
class Ec2TransitGatewayRouteTargetIntegrationTest {

    private static final String ACCOUNT = "210987654321";
    private static final String DESTINATION = "10.99.0.0/16";
    private static final String UNKNOWN = "tgw-0123456789abcdef0";
    private static final String COMBINED = "The request must contain exactly one of gatewayId, localGatewayId,"
            + " carrierGatewayId, natGatewayId, networkInterfaceId, vpcPeeringConnectionId, egressOnlyInternetGatewayId,"
            + " transitGatewayId, vpcEndpointId, coreNetworkArn or instanceId";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private Ec2Client client;
    private String vpc;
    private String subnet;
    private String table;
    private String gateway;
    private String internetGateway;

    @BeforeEach
    void createNetwork() {
        client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(client::close);
        vpc = client.createVpc(request -> request.cidrBlock("10.98.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(vpc)));
        subnet = client.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.98.1.0/24")).subnet().subnetId();
        cleanup.register(() -> client.deleteSubnet(request -> request.subnetId(subnet)));
        table = client.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        cleanup.register(() -> client.deleteRouteTable(request -> request.routeTableId(table)));
        internetGateway = client.createInternetGateway(request -> {}).internetGateway().internetGatewayId();
        cleanup.register(() -> client.deleteInternetGateway(request -> request.internetGatewayId(internetGateway)));
        client.attachInternetGateway(request -> request.internetGatewayId(internetGateway).vpcId(vpc));
        cleanup.register(() -> client.detachInternetGateway(request -> request.internetGatewayId(internetGateway)
                .vpcId(vpc)));
        gateway = client.createTransitGateway(request -> {}).transitGateway().transitGatewayId();
        cleanup.register(() -> client.deleteTransitGateway(request -> request.transitGatewayId(gateway)));
    }

    @Test
    void aRouteToAnAttachedTransitGatewayIsActiveAndFoundByItsFilter() {
        attach();

        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .transitGatewayId(gateway));

        Route route = route(DESTINATION);
        assertEquals(gateway, route.transitGatewayId());
        assertEquals("active", route.stateAsString());
        assertEquals("CreateRoute", route.originAsString());
        assertEquals(List.of(table), client.describeRouteTables(request -> request.filters(
                        Filter.builder().name("route.transit-gateway-id").values(gateway).build()))
                .routeTables().stream().map(RouteTable::routeTableId).toList());
        assertEquals(List.of(), client.describeRouteTables(request -> request.filters(
                        Filter.builder().name("route.transit-gateway-id").values(UNKNOWN).build()))
                .routeTables());
    }

    @Test
    void replaceRouteRepointsARouteToAnAttachedTransitGateway() {
        attach();
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .gatewayId(internetGateway));

        client.replaceRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .transitGatewayId(gateway));

        Route route = route(DESTINATION);
        assertEquals(gateway, route.transitGatewayId());
        assertNull(route.gatewayId());
        assertEquals("active", route.stateAsString());
    }

    @ParameterizedTest
    @ValueSource(strings = {UNKNOWN, "tgw-zz", "the gateway, not attached to the VPC"})
    void aTransitGatewayWithoutAnAttachmentInTheVpcIsRefusedAsNotFound(String target) {
        String id = target.startsWith("tgw-") ? target : gateway;

        assertRefused("InvalidTransitGatewayID.NotFound", "The transitGateway ID '" + id + "' does not exist.",
                request -> request.transitGatewayId(id));
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .gatewayId(internetGateway));
        Ec2Exception replaced = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).transitGatewayId(id)));
        assertEquals("InvalidTransitGatewayID.NotFound", replaced.awsErrorDetails().errorCode());
    }

    @Test
    void aTransitGatewayAttachedToAnotherVpcIsRefusedAndItsRouteIsABlackhole() {
        attach();
        String otherVpc = client.createVpc(request -> request.cidrBlock("10.97.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(otherVpc)));
        String otherTable = client.createRouteTable(request -> request.vpcId(otherVpc)).routeTable().routeTableId();
        cleanup.register(() -> client.deleteRouteTable(request -> request.routeTableId(otherTable)));

        Ec2Exception error = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> request
                .routeTableId(otherTable).destinationCidrBlock(DESTINATION).transitGatewayId(gateway)));

        assertEquals("InvalidTransitGatewayID.NotFound", error.awsErrorDetails().errorCode());
        assertEquals("The transitGateway ID '" + gateway + "' does not exist.", error.awsErrorDetails().errorMessage());
    }

    @Test
    void aDeletedAttachmentIsNoLongerATarget() {
        String attachment = attach();
        client.deleteTransitGatewayVpcAttachment(request -> request.transitGatewayAttachmentId(attachment));

        assertRefused("InvalidTransitGatewayID.NotFound", "The transitGateway ID '" + gateway + "' does not exist.",
                request -> request.transitGatewayId(gateway));
    }

    @Test
    void aBlankTransitGatewayIdIsRefusedAsMalformed() {
        assertRefused("InvalidTransitGatewayID.Malformed", "Invalid id: \"\"", request -> request.transitGatewayId(""));
    }

    @Test
    void aTransitGatewayWithAnotherTargetIsRefusedInAwsWording() {
        attach();

        assertRefused("InvalidParameterCombination", COMBINED,
                request -> request.transitGatewayId(gateway).gatewayId(internetGateway));
        assertRefused("InvalidParameterCombination", COMBINED,
                request -> request.vpcPeeringConnectionId("pcx-0123456789abcdef0").natGatewayId("nat-0123456789abcdef0"));
        // A blank id is a target AWS counts: with another one, the request has two.
        assertRefused("InvalidParameterCombination", COMBINED,
                request -> request.transitGatewayId("").gatewayId(internetGateway));
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .gatewayId(internetGateway));
        Ec2Exception replaced = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).transitGatewayId(gateway)
                .gatewayId(internetGateway)));
        assertEquals("InvalidParameterCombination", replaced.awsErrorDetails().errorCode());
        assertEquals(COMBINED + ", or must have localTarget set to true", replaced.awsErrorDetails().errorMessage());
    }

    @Test
    void aTargetFlociDoesNotModelStillCountsTowardsCreateRoutesOneTarget() {
        attach();

        assertRefused("InvalidParameterCombination", COMBINED,
                request -> request.transitGatewayId(gateway).vpcEndpointId("vpce-0123456789abcdef0"));
        assertRefused("InvalidParameterCombination", COMBINED,
                request -> request.gatewayId(internetGateway).carrierGatewayId("cagw-0123456789abcdef0"));
        assertRefused("InvalidParameterCombination", COMBINED,
                request -> request.vpcEndpointId("vpce-0123456789abcdef0").localGatewayId("lgw-0123456789abcdef0"));
        // A blank one is named all the same, as a blank TransitGatewayId is.
        assertRefused("InvalidParameterCombination", COMBINED,
                request -> request.gatewayId(internetGateway).vpcEndpointId(""));
        // And next to one, a blank modeled target counts too, rather than being stored as the route's target.
        assertRefused("InvalidParameterCombination", COMBINED,
                request -> request.gatewayId("").vpcEndpointId("vpce-0123456789abcdef0"));
    }

    @Test
    void aTargetFlociDoesNotModelStillCountsTowardsReplaceRoutesOneTarget() {
        attach();
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .gatewayId(internetGateway));

        Ec2Exception withTransitGateway = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).transitGatewayId(gateway)
                .vpcEndpointId("vpce-0123456789abcdef0")));
        Ec2Exception withLocalTarget = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).coreNetworkArn(
                        "arn:aws:networkmanager::" + ACCOUNT + ":core-network/core-network-0123456789abcdef0")
                .localTarget(true)));
        Ec2Exception dryRun = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).transitGatewayId(gateway)
                .vpcEndpointId("vpce-0123456789abcdef0").dryRun(true)));
        Ec2Exception dryRunAlone = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).vpcEndpointId("vpce-0123456789abcdef0")
                .dryRun(true)));
        Ec2Exception alone = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).vpcEndpointId("vpce-0123456789abcdef0")));

        for (Ec2Exception error : List.of(withTransitGateway, withLocalTarget)) {
            assertEquals("InvalidParameterCombination", error.awsErrorDetails().errorCode());
            assertEquals(COMBINED + ", or must have localTarget set to true", error.awsErrorDetails().errorMessage());
        }
        assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
        assertEquals("UnsupportedOperation", dryRunAlone.awsErrorDetails().errorCode());
        assertEquals("UnsupportedOperation", alone.awsErrorDetails().errorCode());
        assertEquals(internetGateway, route(DESTINATION).gatewayId());
    }

    @Test
    void aBlankTargetNextToLocalTargetIsCountedAndADryRunDoesNotLookTheInstanceUp() {
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .gatewayId(internetGateway));

        Ec2Exception blankGateway = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).gatewayId("").localTarget(true)));
        Ec2Exception dryRun = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).vpcEndpointId("vpce-0123456789abcdef0")
                .instanceId("i-0123456789abcdef0").dryRun(true)));

        assertEquals("InvalidParameterCombination", blankGateway.awsErrorDetails().errorCode());
        assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
        assertEquals(internetGateway, route(DESTINATION).gatewayId());
    }

    @Test
    void aBlankTransitGatewayIdAloneIsRefusedAsMalformedByReplaceRoute() {
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .gatewayId(internetGateway));

        Ec2Exception error = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).transitGatewayId("")));

        assertEquals("InvalidTransitGatewayID.Malformed", error.awsErrorDetails().errorCode());
        assertEquals("Invalid id: \"\"", error.awsErrorDetails().errorMessage());
        assertEquals(internetGateway, route(DESTINATION).gatewayId());
    }

    @Test
    void aDryRunOfReplaceRouteIsAnsweredBeforeTheTransitGatewayIsLookedUp() {
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .gatewayId(internetGateway));

        Ec2Exception dryRun = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).transitGatewayId(UNKNOWN).dryRun(true)));

        assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
    }

    @Test
    void aDryRunOfReplaceRouteIsAnsweredBeforeItsTargetsAreCounted() {
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .gatewayId(internetGateway));

        Ec2Exception twoTargets = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).transitGatewayId(gateway)
                .gatewayId(internetGateway).dryRun(true)));
        Ec2Exception withLocalTarget = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).transitGatewayId(gateway).localTarget(true)
                .dryRun(true)));

        assertEquals("DryRunOperation", twoTargets.awsErrorDetails().errorCode());
        assertEquals("DryRunOperation", withLocalTarget.awsErrorDetails().errorCode());
        assertEquals(internetGateway, route(DESTINATION).gatewayId());
    }

    @Test
    void anIdWithACharacterXmlCannotCarryIsEchoedCleaned() {
        assertRefused("InvalidTransitGatewayID.NotFound", "The transitGateway ID 'tgw-1\uFFFD2' does not exist.",
                request -> request.transitGatewayId("tgw-1\u00012"));
    }

    @Test
    void theRouteBecomesABlackholeOnceTheAttachmentIsDeletedAndStaysAfterTheGateway() {
        String attachment = attach();
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .transitGatewayId(gateway));

        client.deleteTransitGatewayVpcAttachment(request -> request.transitGatewayAttachmentId(attachment));
        Route afterAttachment = route(DESTINATION);
        assertEquals("blackhole", afterAttachment.stateAsString());
        assertEquals(gateway, afterAttachment.transitGatewayId());

        client.deleteTransitGateway(request -> request.transitGatewayId(gateway));
        Route afterGateway = route(DESTINATION);
        assertEquals("blackhole", afterGateway.stateAsString());
        assertEquals(gateway, afterGateway.transitGatewayId());
        assertEquals("CreateRoute", afterGateway.originAsString());
    }

    private String attach() {
        String attachment = client.createTransitGatewayVpcAttachment(request -> request.transitGatewayId(gateway)
                .vpcId(vpc).subnetIds(subnet)).transitGatewayVpcAttachment().transitGatewayAttachmentId();
        cleanup.register(() -> client.deleteTransitGatewayVpcAttachment(request -> request
                .transitGatewayAttachmentId(attachment)));
        return attachment;
    }

    private void assertRefused(String code, String message,
                               Consumer<CreateRouteRequest.Builder> target) {
        Ec2Exception error = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> target.accept(
                request.routeTableId(table).destinationCidrBlock(DESTINATION))));
        assertEquals(code, error.awsErrorDetails().errorCode());
        assertEquals(message, error.awsErrorDetails().errorMessage());
        assertEquals(List.of("local"), client.describeRouteTables(request -> request.routeTableIds(table))
                .routeTables().get(0).routes().stream().map(Route::gatewayId).toList());
    }

    private Route route(String destination) {
        return client.describeRouteTables(request -> request.routeTableIds(table)).routeTables().get(0).routes()
                .stream().filter(route -> destination.equals(route.destinationCidrBlock())).findFirst().orElseThrow();
    }
}
