package io.floci.aws.services.ec2;

import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A VPC peering connection gets its router when it is accepted and loses it when it is deleted, and each time the
 * tables of both VPCs that route to it are programmed again; a restarted Floci keeps the routers of the connections
 * still active only.
 */
class Ec2VpcPeeringRoutersTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";
    private static final String PEER_REGION = "eu-west-1";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final VpcPeeringRouters routers = mock(VpcPeeringRouters.class);
    private final List<String> programmed = new CopyOnWriteArrayList<>();
    private Ec2Service service;
    private String vpcA;
    private String vpcB;
    private String tableA;
    private String tableB;

    @BeforeEach
    void setUp() {
        when(routers.enabled()).thenReturn(true);
        when(routers.ensure(anyString(), any(), any())).thenReturn(true);
        when(routers.address(anyString(), any(), anyString(), anyString())).thenReturn(Optional.empty());
        service = Ec2ServiceFixtures.mockModeService(storage);
        service.setVpcPeeringRouters(routers);
        vpcA = service.createVpc(REGION, "10.61.0.0/16", false).getVpcId();
        vpcB = service.createVpc(PEER_REGION, "10.62.0.0/16", false).getVpcId();
        tableA = service.createRouteTable(REGION, vpcA).getRouteTableId();
        tableB = service.createRouteTable(PEER_REGION, vpcB).getRouteTableId();
        // A table of A that doesn't route to the connection, which nothing needs to program again.
        service.createRouteTable(REGION, vpcA);
    }

    @Test
    void anAcceptedConnectionGetsARouterAndADeletedOneLosesIt() throws Exception {
        String pcx = service.createVpcPeeringConnection(REGION, vpcA, vpcB, null, PEER_REGION, List.of())
                .getVpcPeeringConnectionId();
        service.createRoute(REGION, tableA, "10.62.0.0/16", null, null, null, null, null, pcx);
        service.createRoute(PEER_REGION, tableB, "10.61.0.0/16", null, null, null, null, null, pcx);
        service.addRouteTableListener((region, table) -> programmed.add(region + " " + table.getRouteTableId()));
        service.awaitPeeringRouterUpdates();
        verify(routers, never()).ensure(anyString(), any(), any());

        service.acceptVpcPeeringConnection(PEER_REGION, pcx);
        service.awaitPeeringRouterUpdates();

        verify(routers).ensure(pcx, new VpcPeeringRouters.Side(ACCOUNT, REGION, vpcA),
                new VpcPeeringRouters.Side(ACCOUNT, PEER_REGION, vpcB));
        assertEquals(List.of(REGION + " " + tableA, PEER_REGION + " " + tableB), programmed);

        programmed.clear();
        service.deleteVpcPeeringConnection(REGION, pcx);
        service.awaitPeeringRouterUpdates();

        InOrder order = inOrder(routers);
        order.verify(routers).ensure(anyString(), any(), any());
        order.verify(routers).remove(pcx);
        assertEquals(List.of(REGION + " " + tableA, PEER_REGION + " " + tableB), programmed);
    }

    /** Forgotten at once; their containers removed on the thread set-ups run on, so the reset waits for none. */
    @Test
    void aResetRemovesEveryRouter() throws Exception {
        service.clear();
        verify(routers).reset();

        service.awaitPeeringRouterUpdates();
        InOrder order = inOrder(routers);
        order.verify(routers).reset();
        order.verify(routers).retainOnly(Set.of());
    }

    /** Its router would hold an endpoint on the VPC's network, which Docker would then refuse to remove. */
    @Test
    void aDeletedVpcLosesTheRoutersOfItsConnections() throws Exception {
        String vpc = service.createVpc(REGION, "10.63.0.0/16", false).getVpcId();
        String pcx = service.createVpcPeeringConnection(REGION, vpc, vpcB, null, PEER_REGION, List.of())
                .getVpcPeeringConnectionId();
        service.acceptVpcPeeringConnection(PEER_REGION, pcx);
        service.awaitPeeringRouterUpdates();
        when(routers.retire(new VpcPeeringRouters.Side(ACCOUNT, REGION, vpc))).thenReturn(List.of(pcx));

        service.deleteVpc(REGION, vpc);
        service.awaitPeeringRouterUpdates();

        // Its routers retired before the network goes; the connection's update then removes, not sets up, its router.
        InOrder order = inOrder(routers);
        order.verify(routers).retire(new VpcPeeringRouters.Side(ACCOUNT, REGION, vpc));
        order.verify(routers).remove(pcx);
        verify(routers).ensure(anyString(), any(), any());
    }

    @Test
    void aRestartKeepsTheRoutersOfActiveConnectionsOnly() throws Exception {
        String active = service.createVpcPeeringConnection(REGION, vpcA, vpcB, null, PEER_REGION, List.of())
                .getVpcPeeringConnectionId();
        service.acceptVpcPeeringConnection(PEER_REGION, active);
        service.createVpcPeeringConnection(REGION, vpcA, vpcB, null, PEER_REGION, List.of());
        // Active still, as DeleteVpc leaves it, but one of its VPCs is gone.
        String deletedVpc = service.createVpc(REGION, "10.64.0.0/16", false).getVpcId();
        String orphaned = service.createVpcPeeringConnection(REGION, deletedVpc, vpcB, null, PEER_REGION, List.of())
                .getVpcPeeringConnectionId();
        service.acceptVpcPeeringConnection(PEER_REGION, orphaned);
        service.deleteVpc(REGION, deletedVpc);
        Ec2Service restarted = Ec2ServiceFixtures.mockModeService(storage);
        VpcPeeringRouters restartedRouters = mock(VpcPeeringRouters.class);
        when(restartedRouters.enabled()).thenReturn(true);
        restarted.setVpcPeeringRouters(restartedRouters);

        restarted.restorePeeringRouters();
        restarted.awaitPeeringRouterUpdates();

        InOrder order = inOrder(restartedRouters);
        order.verify(restartedRouters).retainOnly(Set.of(active));
        order.verify(restartedRouters).restoring(active, new VpcPeeringRouters.Side(ACCOUNT, REGION, vpcA),
                new VpcPeeringRouters.Side(ACCOUNT, PEER_REGION, vpcB));
        order.verify(restartedRouters).ensure(active, new VpcPeeringRouters.Side(ACCOUNT, REGION, vpcA),
                new VpcPeeringRouters.Side(ACCOUNT, PEER_REGION, vpcB));
        verify(restartedRouters).ensure(anyString(), any(), any());
        verify(restartedRouters).restoring(anyString(), any(), any());
        verify(restartedRouters, never()).restoring(eq(orphaned), any(), any());
    }
}
