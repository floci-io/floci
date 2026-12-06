package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

class Ec2GatewayRouteRetirementTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ROUTE = "0.0.0.0/0";
    private static final String SECOND_ROUTE = "198.51.100.0/24";

    @Test
    void routeTableDeletionWaitsForTheEgressOnlyGatewayRouteWrite() throws Exception {
        ParkingStore<RouteTable> tables = new ParkingStore<>();
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT).withStore("ec2-route-tables.json", tables);
        Ec2Service service = Ec2ServiceFixtures.mockModeService(storage);
        String vpc = service.createVpc(REGION, "10.134.0.0/16", false).getVpcId();
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        String gateway = service.createEgressOnlyInternetGateway(REGION, vpc, null, List.of())
                .getEgressOnlyInternetGatewayId();
        service.createRoute(REGION, table, null, "::/0", null, null, null, gateway, null);

        tables.parkNextWrite();
        assertOperationWaitsForParkedStore(tables, () -> service.deleteEgressOnlyInternetGateway(REGION, gateway),
                () -> service.deleteRouteTable(REGION, table));

        AwsException missing = assertThrows(AwsException.class, () -> service.deleteRouteTable(REGION, table));
        assertEquals("InvalidRouteTableID.NotFound", missing.getErrorCode());
    }

    @Test
    void retiringRoutesNeedsNoTableWritesAndAFreshServiceReadsTheirState() {
        AccountAwareStorageBackend<RouteTable> tables = spy(AccountAwareStorageBackend.<RouteTable>inMemory(ACCOUNT));
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT).withStore("ec2-route-tables.json", tables);
        Ec2Service service = Ec2ServiceFixtures.mockModeService(storage);
        String vpc = service.createVpc(REGION, "10.134.0.0/16", false).getVpcId();
        String gateway = createNatGateway(service, vpc);
        String first = createRoutedTable(service, vpc, gateway);
        String second = createRoutedTable(service, vpc, gateway);
        Map<String, String> notifications = new HashMap<>();
        service.addRouteTableListener((region, table) -> notifications.put(table.getRouteTableId(),
                routeState(table, DEFAULT_ROUTE)));
        doCallRealMethod().doThrow(new IllegalStateException("second route table write failed"))
                .when(tables).put(anyString(), any());

        service.deleteNatGateway(REGION, gateway);

        assertEquals(Map.of(first, "blackhole", second, "blackhole"), notifications);
        Ec2Service reopened = Ec2ServiceFixtures.mockModeService(storage);
        for (String id : List.of(first, second)) {
            assertEquals("blackhole", routeState(readTable(reopened, id), DEFAULT_ROUTE));
            assertEquals("active", routeState(tables.get(REGION + "::" + id).orElseThrow(), DEFAULT_ROUTE));
        }
    }

    @Test
    void failedGatewayDeleteKeepsAllRoutesActiveUntilTheDeleteSucceeds() {
        AccountAwareStorageBackend<NatGateway> gateways = spy(AccountAwareStorageBackend.<NatGateway>inMemory(ACCOUNT));
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT).withStore("ec2-nat-gateways.json", gateways);
        Ec2Service service = Ec2ServiceFixtures.mockModeService(storage);
        String vpc = service.createVpc(REGION, "10.134.0.0/16", false).getVpcId();
        String gateway = createNatGateway(service, vpc);
        String first = createRoutedTable(service, vpc, gateway);
        String second = createRoutedTable(service, vpc, gateway);
        IllegalStateException failure = new IllegalStateException("gateway deletion failed");
        doThrow(failure).doCallRealMethod().when(gateways).delete(REGION + "::" + gateway);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> service.deleteNatGateway(REGION, gateway)));
        assertEquals("available", service.describeNatGateways(REGION, List.of(gateway), Map.of()).getFirst().getState());
        assertEquals("active", routeState(readTable(service, first), DEFAULT_ROUTE));
        assertEquals("active", routeState(readTable(service, second), DEFAULT_ROUTE));

        service.deleteNatGateway(REGION, gateway);
        assertEquals("blackhole", routeState(readTable(service, first), DEFAULT_ROUTE));
        assertEquals("blackhole", routeState(readTable(service, second), DEFAULT_ROUTE));
    }

    @Test
    void createAndReplaceDuringDeletionFollowTheCommittedGatewayState() throws Exception {
        AccountAwareStorageBackend<NatGateway> gateways = spy(AccountAwareStorageBackend.<NatGateway>inMemory(ACCOUNT));
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT).withStore("ec2-nat-gateways.json", gateways);
        Ec2Service service = Ec2ServiceFixtures.mockModeService(storage);
        String vpc = service.createVpc(REGION, "10.134.0.0/16", false).getVpcId();
        String gateway = createNatGateway(service, vpc);
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        service.createRoute(REGION, table, DEFAULT_ROUTE, null, null, "local", null, null, null);
        CountDownLatch deleting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            deleting.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS), "route writes finished");
            return call.callRealMethod();
        }).when(gateways).delete(REGION + "::" + gateway);

        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            Future<NatGateway> deletion = worker.submit(() -> service.deleteNatGateway(REGION, gateway));
            try {
                assertTrue(deleting.await(5, TimeUnit.SECONDS), "delete reached the gateway store");
                service.createRoute(REGION, table, SECOND_ROUTE, null, null, null, gateway, null, null);
                service.replaceRoute(REGION, table, DEFAULT_ROUTE, null, null, null, gateway, null);
                RouteTable before = readTable(service, table);
                assertEquals("active", routeState(before, SECOND_ROUTE));
                assertEquals("active", routeState(before, DEFAULT_ROUTE));
            } finally {
                release.countDown();
            }
            deletion.get(5, TimeUnit.SECONDS);
        }
        RouteTable after = readTable(service, table);
        assertEquals("blackhole", routeState(after, SECOND_ROUTE));
        assertEquals("blackhole", routeState(after, DEFAULT_ROUTE));
    }

    private static String createNatGateway(Ec2Service service, String vpc) {
        String subnet = service.createSubnet(REGION, vpc, "10.134.1.0/24", REGION + "a").getSubnetId();
        return service.createNatGateway(REGION, subnet, null, "private", List.of()).getNatGatewayId();
    }

    private static String createRoutedTable(Ec2Service service, String vpc, String gateway) {
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        service.createRoute(REGION, table, DEFAULT_ROUTE, null, null, null, gateway, null, null);
        return table;
    }

    private static RouteTable readTable(Ec2Service service, String id) {
        return service.describeRouteTables(REGION, List.of(id), Map.of()).getFirst();
    }

    private static String routeState(RouteTable table, String destination) {
        return table.getRoutes().stream().filter(route -> destination.equals(route.getDestinationCidrBlock()))
                .findFirst().map(Route::getState).orElseThrow();
    }
}
