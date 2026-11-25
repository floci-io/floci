package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

class Ec2GatewayRouteRetirementTest {

    private static final String REGION = "us-east-1";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void routeTableDeletionWaitsForTheGatewayRouteWrite(boolean nat) throws Exception {
        ParkingStore<RouteTable> tables = new ParkingStore<>();
        Ec2Service service = serviceWithRouteTables(tables);
        String vpc = service.createVpc(REGION, "10.134.0.0/16", false).getVpcId();
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        Runnable retireGateway;
        if (nat) {
            String gateway = createNatGatewayAndRoute(service, vpc, table);
            retireGateway = () -> service.deleteNatGateway(REGION, gateway);
        } else {
            String gateway = service.createEgressOnlyInternetGateway(REGION, vpc, null, List.of())
                    .getEgressOnlyInternetGatewayId();
            service.createRoute(REGION, table, null, "::/0", null, null, null, gateway, null);
            retireGateway = () -> service.deleteEgressOnlyInternetGateway(REGION, gateway);
        }

        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables, retireGateway, () -> service.deleteRouteTable(REGION, table));

        AwsException missing = assertThrows(AwsException.class, () -> service.deleteRouteTable(REGION, table));
        assertEquals("InvalidRouteTableID.NotFound", missing.getErrorCode());
    }

    @Test
    void failedRouteWriteLeavesTheNatGatewayAvailableForRetry() {
        AccountAwareStorageBackend<RouteTable> tables =
                spy(AccountAwareStorageBackend.<RouteTable>inMemory(Ec2ServiceFixtures.ACCOUNT));
        Ec2Service service = serviceWithRouteTables(tables);
        String vpc = service.createVpc(REGION, "10.134.0.0/16", false).getVpcId();
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        String gateway = createNatGatewayAndRoute(service, vpc, table);
        IllegalStateException failure = new IllegalStateException("route table write failed");
        doThrow(failure).doCallRealMethod().when(tables).put(eq(REGION + "::" + table), any(RouteTable.class));

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.deleteNatGateway(REGION, gateway)));
        assertEquals(gateway, service.describeNatGateways(REGION, List.of(gateway), List.of())
                .getFirst().getNatGatewayId());

        service.deleteNatGateway(REGION, gateway);
        RouteTable updated = service.describeRouteTables(REGION, List.of(table), Map.of()).getFirst();
        assertEquals("blackhole", updated.getRoutes().stream().filter(route -> gateway.equals(route.getNatGatewayId()))
                .findFirst().orElseThrow().getState());
    }

    private static Ec2Service serviceWithRouteTables(StorageBackend<String, RouteTable> tables) {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(Ec2ServiceFixtures.ACCOUNT)
                .withStore("ec2-route-tables.json", tables);
        return Ec2ServiceFixtures.mockModeService(storage);
    }

    private static String createNatGatewayAndRoute(Ec2Service service, String vpc, String table) {
        String subnet = service.createSubnet(REGION, vpc, "10.134.1.0/24", REGION + "a").getSubnetId();
        String gateway = service.createNatGateway(REGION, subnet, null, "private", List.of()).getNatGatewayId();
        service.createRoute(REGION, table, "0.0.0.0/0", null, null, null, gateway, null, null);
        return gateway;
    }
}
