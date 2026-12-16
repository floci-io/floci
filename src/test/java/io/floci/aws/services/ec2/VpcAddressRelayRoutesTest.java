package io.floci.aws.services.ec2;

import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.net.VpcRoutes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A relay of {@link VpcAddressRelays} gets the routes of its subnet's table in its network namespace, as an EC2
 * instance does, so its replies to a peered VPC or one behind a transit gateway go back through that router.
 */
class VpcAddressRelayRoutesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String VPC = "vpc-1";

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final VpcAddressRelayRoutes.NamespaceRunner runner = mock(VpcAddressRelayRoutes.NamespaceRunner.class);
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final AtomicReference<Optional<String>> hostGateway = new AtomicReference<>(Optional.empty());
    private final VpcAddressRelayRoutes routes = new VpcAddressRelayRoutes(ec2, runner, enabled::get,
            hostGateway::get);
    private VpcRelayFixture fixture;
    private final RouteTable subnetTable = table("rtb-a", false, "subnet-1");
    private final RouteTable main = table("rtb-main", true, null);
    private VpcAddressRelays relays;

    @BeforeEach
    void setUp() {
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-1");
        subnet.setVpcId(VPC);
        subnet.setCidrBlock("10.0.1.0/24");
        when(ec2.describeSubnets(REGION, List.of("subnet-1"), Map.of())).thenReturn(List.of(subnet));
        when(ec2.describeRouteTables(eq(ACCOUNT), eq(REGION), anyList(), anyMap()))
                .thenAnswer(call -> List.of(subnetTable, main));
        when(ec2.vpcPeeringRouterAddress("pcx-1", ACCOUNT, REGION, VPC)).thenReturn(Optional.of("10.0.0.3"));
        when(ec2.transitGatewayRouterAddress("tgw-1", ACCOUNT, REGION, VPC)).thenReturn(Optional.of("10.0.0.4"));
        when(runner.run(anyString(), anyString(), anyInt())).thenReturn(new ContainerExec.Result(0, "", "", false));
        fixture = new VpcRelayFixture(ec2);
        relays = fixture.relays("test-endpoint", "floci-net", routes);
    }

    /** Through the routers of the peering connection and the transit gateway; the VPC's own range stays connected. */
    @Test
    void aRelayGetsItsSubnetsRoutesThroughPeeringAndTransitGatewayRouters() {
        subnetTable.getRoutes().add(peeringRoute("10.98.0.0/16"));
        subnetTable.getRoutes().add(transitGatewayRoute("10.10.0.0/16"));
        main.getRoutes().add(peeringRoute("10.77.0.0/16"));

        assertEquals(List.of(new VpcRoutes.Entry("10.98.0.0/16", "10.0.0.3", null, true),
                new VpcRoutes.Entry("10.10.0.0/16", "10.0.0.4", null, true)), routes.routesOf(target("subnet-1")));
    }

    @Test
    void aServedRelayIsProgrammedInItsNamespaceKeepingItsWayToFloci() throws Exception {
        subnetTable.getRoutes().add(transitGatewayRoute("10.10.0.0/16"));

        relays.serve(relay("lb1"), null);
        routes.awaitUpdates();

        verify(runner).run(eq("relay-1"), eq(VpcRoutes.script(List.of(new VpcRoutes.Entry("10.10.0.0/16",
                "10.0.0.4", null, true)), List.of(), List.of("host.docker.internal"))), anyInt());
    }

    /**
     * Floci's address is guarded as the script must resolve it; {@code host.docker.internal} as it may, as the helper
     * running the script lacks the relay's hosts file entry for it, with the address that entry gives it on native
     * Linux, Docker's bridge gateway, guarded as given.
     */
    @Test
    void theRelaysWayToFlociIsGuardedHowItCanBeResolved() {
        List<VpcRoutes.Entry> entries = List.of(new VpcRoutes.Entry("10.10.0.0/16", "10.0.0.4", null, true));

        assertEquals(VpcRoutes.script(entries, List.of("172.18.0.2")),
                VpcAddressRelayRoutes.script(entries, "172.18.0.2", Optional.of("172.17.0.1")));
        assertEquals(VpcRoutes.script(entries, List.of(), List.of("host.docker.internal")),
                VpcAddressRelayRoutes.script(entries, "host.docker.internal", Optional.empty()));
        assertEquals(VpcRoutes.script(entries, List.of("172.17.0.1"), List.of("host.docker.internal")),
                VpcAddressRelayRoutes.script(entries, "host.docker.internal", Optional.of("172.17.0.1")));
    }

    /**
     * A route covering Docker's bridge, where {@code host.docker.internal} points from a relay on native Linux, would
     * take the relay's way to Floci: the script refuses it rather than install it, as the address is guarded even
     * where the helper cannot resolve the name.
     */
    @Test
    void aRouteOverDockersBridgeCannotTakeTheRelaysWayToFloci() throws Exception {
        hostGateway.set(Optional.of("172.17.0.1"));
        subnetTable.getRoutes().add(transitGatewayRoute("172.16.0.0/12"));

        relays.serve(relay("lb1"), null);
        routes.awaitUpdates();

        verify(runner).run(eq("relay-1"), argThat(script -> script.contains("172.17.0.1")), anyInt());
    }

    /**
     * A relay an earlier Floci left, taken up as it starts, holds the routes it had then: it is brought to its
     * routes now, even with none due.
     */
    @Test
    void aRelayTakenUpOnRestartIsBroughtToItsRoutes() throws Exception {
        relays.serve(relay("lb1"), null);
        routes.awaitUpdates();
        VpcAddressRelayRoutes restartedRoutes = new VpcAddressRelayRoutes(ec2, runner, enabled::get,
                hostGateway::get);
        VpcAddressRelays restarted = fixture.relays("test-endpoint", "floci-net", restartedRoutes);
        String name = restarted.containerName("lb1");
        doThrow(new IllegalStateException("daemon busy")).when(fixture.lifecycleManager).removeIfExistsStrict(name);
        fixture.leased.clear();

        restarted.recoverAll();
        restartedRoutes.awaitUpdates();

        verify(runner).run(name, VpcRoutes.script(List.of(), List.of(), List.of("host.docker.internal")), 30);
    }

    /**
     * Shutting down stops the program thread, and one not started yet stays unstarted: a relay served or a change
     * after it programs nothing.
     */
    @Test
    void closedRoutesProgramNothing() throws Exception {
        subnetTable.getRoutes().add(peeringRoute("10.98.0.0/16"));
        routes.close();

        relays.serve(relay("lb1"), null);
        relays.routeTableUpdated(REGION, subnetTable);

        assertThrows(RejectedExecutionException.class, routes::awaitUpdates);
        verify(runner, never()).run(anyString(), anyString(), anyInt());
    }

    @Test
    void routesClosedWhileProgrammingProgramNothingMore() throws Exception {
        subnetTable.getRoutes().add(peeringRoute("10.98.0.0/16"));
        relays.serve(relay("lb1"), null);
        routes.awaitUpdates();
        clearInvocations(runner);

        routes.close();
        relays.routeTableUpdated(REGION, subnetTable);

        assertThrows(RejectedExecutionException.class, routes::awaitUpdates);
        verify(runner, never()).run(anyString(), anyString(), anyInt());
    }

    @Test
    void aRouteTableChangeProgramsTheRelaysOfItsVpcOnly() throws Exception {
        relays.serve(relay("lb1"), null);
        routes.awaitUpdates();
        verify(runner, never()).run(anyString(), anyString(), anyInt());

        subnetTable.getRoutes().add(peeringRoute("10.98.0.0/16"));
        RouteTable otherVpc = table("rtb-other", true, null);
        otherVpc.setVpcId("vpc-2");
        relays.routeTableUpdated(REGION, otherVpc);
        relays.routeTableUpdated("eu-west-1", subnetTable);
        routes.awaitUpdates();
        verify(runner, never()).run(anyString(), anyString(), anyInt());

        relays.routeTableUpdated(REGION, subnetTable);
        routes.awaitUpdates();
        verify(runner).run(eq("relay-1"), eq(VpcRoutes.script(List.of(new VpcRoutes.Entry("10.98.0.0/16",
                "10.0.0.3", null, true)), List.of(), List.of("host.docker.internal"))), anyInt());
    }

    /** An instance a route goes through coming up, or a router moving, reprograms the VPC's relays as it changes. */
    @Test
    void aTargetChangeInTheVpcReprogramsItsRelays() throws Exception {
        subnetTable.getRoutes().add(peeringRoute("10.98.0.0/16"));
        relays.serve(relay("lb1"), null);
        routes.awaitUpdates();
        when(ec2.vpcPeeringRouterAddress("pcx-1", ACCOUNT, REGION, VPC)).thenReturn(Optional.of("10.0.0.8"));
        clearInvocations(runner);

        relays.vpcChanged("111111111111", REGION, VPC);
        routes.awaitUpdates();
        verify(runner, never()).run(anyString(), anyString(), anyInt());

        relays.vpcChanged(ACCOUNT, REGION, VPC);
        routes.awaitUpdates();
        verify(runner).run(eq("relay-1"), eq(VpcRoutes.script(List.of(new VpcRoutes.Entry("10.98.0.0/16",
                "10.0.0.8", null, true)), List.of(), List.of("host.docker.internal"))), anyInt());
    }

    /** A namespace that held Floci's routes is brought to none once, then left alone. */
    @Test
    void theLastRouteRemovedIsRemovedFromTheRelayOnce() throws Exception {
        subnetTable.getRoutes().add(peeringRoute("10.98.0.0/16"));
        relays.serve(relay("lb1"), null);
        routes.awaitUpdates();
        subnetTable.getRoutes().removeLast();
        clearInvocations(runner);

        relays.routeTableUpdated(REGION, subnetTable);
        routes.awaitUpdates();
        relays.routeTableUpdated(REGION, subnetTable);
        routes.awaitUpdates();

        verify(runner).run("relay-1", VpcRoutes.script(List.of(), List.of(), List.of("host.docker.internal")), 30);
    }

    @Test
    void aStoppedRelayOrRouteProgrammingOffProgramsNothing() throws Exception {
        relays.serve(relay("lb1"), null);
        routes.awaitUpdates();
        relays.stop("lb1");
        subnetTable.getRoutes().add(peeringRoute("10.98.0.0/16"));
        relays.routeTableUpdated(REGION, subnetTable);
        routes.awaitUpdates();

        enabled.set(false);
        relays.serve(relay("lb2"), null);
        routes.awaitUpdates();

        verify(runner, never()).run(anyString(), anyString(), anyInt());
        assertTrue(relays.address("lb2").isPresent());
    }

    private static VpcAddressRelays.Relay relay(String id) {
        return new VpcAddressRelays.Relay(id, ACCOUNT, REGION, VPC, "subnet-1", 80, "host.docker.internal", 7001,
                "Load balancer " + id);
    }

    private static VpcAddressRelayRoutes.Target target(String subnetId) {
        return new VpcAddressRelayRoutes.Target("relay-1", ACCOUNT, REGION, VPC, subnetId, "host.docker.internal",
                "Load balancer lb1");
    }

    private static Route peeringRoute(String destination) {
        Route route = new Route();
        route.setDestinationCidrBlock(destination);
        route.setVpcPeeringConnectionId("pcx-1");
        return route;
    }

    private static Route transitGatewayRoute(String destination) {
        Route route = new Route();
        route.setDestinationCidrBlock(destination);
        route.setTransitGatewayId("tgw-1");
        return route;
    }

    private static RouteTable table(String id, boolean main, String subnet) {
        RouteTable table = new RouteTable();
        table.setRouteTableId(id);
        table.setVpcId(VPC);
        table.setOwnerId(ACCOUNT);
        table.setRegion(REGION);
        table.setRoutes(new ArrayList<>(List.of(new Route("10.0.0.0/16", "local", "CreateRouteTable"))));
        RouteTableAssociation association = new RouteTableAssociation();
        association.setRouteTableId(id);
        association.setMain(main);
        association.setSubnetId(subnet);
        table.setAssociations(new ArrayList<>(List.of(association)));
        return table;
    }
}
