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
import software.amazon.awssdk.services.ec2.model.CreateNatGatewayRequest;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Route;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class Ec2NatGatewayRouteRetirementIntegrationTest {

    private static final String ACCOUNT = "111122223333";
    private static final String DEFAULT_ROUTE = "0.0.0.0/0";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private final Set<String> gateways = new HashSet<>();
    private Ec2Client client;
    private String vpc;
    private String subnet;

    @BeforeEach
    void createNetwork() {
        client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(client::close);
        vpc = client.createVpc(request -> request.cidrBlock("10.134.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(vpc)));
        subnet = client.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.134.1.0/24")).subnet().subnetId();
        cleanup.register(() -> client.deleteSubnet(request -> request.subnetId(subnet)));
        String igw = client.createInternetGateway(request -> {}).internetGateway().internetGatewayId();
        cleanup.register(() -> client.deleteInternetGateway(request -> request.internetGatewayId(igw)));
        client.attachInternetGateway(request -> request.internetGatewayId(igw).vpcId(vpc));
        cleanup.register(() -> client.detachInternetGateway(request -> request.internetGatewayId(igw).vpcId(vpc)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"public", "private"})
    void deletingGatewayRetainsBlackholesUntilRoutesAreReplacedOrDeleted(String connectivity) {
        String deleted = createGateway(connectivity);
        String surviving = createGateway(connectivity);
        String first = createRouteTable();
        String second = createRouteTable();
        createRoute(first, DEFAULT_ROUTE, deleted);
        createRoute(second, DEFAULT_ROUTE, deleted);
        createRoute(first, "198.51.100.0/24", surviving);
        assertEquals("active", route(first, DEFAULT_ROUTE).stateAsString());

        deleteGateway(deleted);

        for (String table : List.of(first, second)) {
            Route retired = route(table, DEFAULT_ROUTE);
            assertEquals("blackhole", retired.stateAsString());
            assertEquals(deleted, retired.natGatewayId());
            assertEquals("CreateRoute", retired.originAsString());
            assertEquals("active", route(table, "10.134.0.0/16").stateAsString());
        }
        Route unrelated = route(first, "198.51.100.0/24");
        assertEquals("active", unrelated.stateAsString());
        assertEquals(surviving, unrelated.natGatewayId());

        client.replaceRoute(request -> request.routeTableId(first)
                .destinationCidrBlock(DEFAULT_ROUTE).natGatewayId(surviving));
        Route replacement = route(first, DEFAULT_ROUTE);
        assertEquals("active", replacement.stateAsString());
        assertEquals(surviving, replacement.natGatewayId());
        client.deleteRoute(request -> request.routeTableId(second).destinationCidrBlock(DEFAULT_ROUTE));
        assertFalse(routes(second).stream().anyMatch(route -> DEFAULT_ROUTE.equals(route.destinationCidrBlock())));
    }

    @Test
    void anotherAccountOrRegionCannotRetireTheGatewayOrItsRoutes() {
        String gateway = createGateway("private");
        String table = createRouteTable();
        createRoute(table, DEFAULT_ROUTE, gateway);
        try (Ec2Client otherAccount = AwsTestClients.create(Ec2Client.builder(), "444455556666", Region.US_EAST_1);
             Ec2Client otherRegion = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.EU_WEST_1)) {
            for (Ec2Client caller : List.of(otherAccount, otherRegion)) {
                Ec2Exception error = assertThrows(Ec2Exception.class,
                        () -> caller.deleteNatGateway(request -> request.natGatewayId(gateway)));
                assertEquals("NatGatewayNotFound", error.awsErrorDetails().errorCode());
                assertEquals("active", route(table, DEFAULT_ROUTE).stateAsString());
            }
        }
        deleteGateway(gateway);
        assertEquals("blackhole", route(table, DEFAULT_ROUTE).stateAsString());
    }

    private String createGateway(String connectivity) {
        CreateNatGatewayRequest.Builder request = CreateNatGatewayRequest.builder()
                .subnetId(subnet).connectivityType(connectivity);
        if ("public".equals(connectivity)) {
            String allocation = client.allocateAddress(address -> address.domain("vpc")).allocationId();
            cleanup.register(() -> client.releaseAddress(address -> address.allocationId(allocation)));
            request.allocationId(allocation);
        }
        String gateway = client.createNatGateway(request.build()).natGateway().natGatewayId();
        gateways.add(gateway);
        cleanup.register(() -> {
            if (gateways.contains(gateway)) {
                deleteGateway(gateway);
            }
        });
        return gateway;
    }

    private void deleteGateway(String gateway) {
        client.deleteNatGateway(request -> request.natGatewayId(gateway));
        gateways.remove(gateway);
    }

    private String createRouteTable() {
        String table = client.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        cleanup.register(() -> client.deleteRouteTable(request -> request.routeTableId(table)));
        return table;
    }

    private void createRoute(String table, String destination, String gateway) {
        client.createRoute(request -> request.routeTableId(table)
                .destinationCidrBlock(destination).natGatewayId(gateway));
    }

    private List<Route> routes(String table) {
        return client.describeRouteTables(request -> request.routeTableIds(table)).routeTables().getFirst().routes();
    }

    private Route route(String table, String destination) {
        return routes(table).stream().filter(route -> destination.equals(route.destinationCidrBlock()))
                .findFirst().orElseThrow();
    }
}
