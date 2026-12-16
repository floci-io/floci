package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayAssociation;
import io.floci.aws.services.ec2.model.TransitGatewayPeeringAttachment;
import io.floci.aws.services.ec2.model.TransitGatewayRoute;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A transit gateway peering attachment, once accepted, is associated on each side with a route table of that side's
 * gateway and is the target of static routes there, as on AWS; each gateway's router is given it with its side's
 * association. Deleting it takes its associations away, turns the routes to it, on both sides, into blackholes, and
 * removes the link between the two routers once both are updated.
 */
class Ec2TransitGatewayPeeringRoutingTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String EAST = "us-east-1";
    private static final String WEST = "eu-west-1";
    private static final String STRANGER = "222222222222";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final TransitGatewayRouters routers = mock(TransitGatewayRouters.class);
    private Ec2Service service;
    private String east;
    private String west;
    private String eastTable;
    private String westTable;
    private String peering;

    @BeforeEach
    void setUp() {
        when(routers.enabled()).thenReturn(true);
        when(routers.ensure(anyString(), any())).thenReturn(true);
        service = Ec2ServiceFixtures.mockModeService(storage);
        service.setTransitGatewayRouters(routers);
        TransitGateway eastGateway = service.createTransitGateway(EAST, "east", null, List.of());
        east = eastGateway.getTransitGatewayId();
        eastTable = eastGateway.getOptions().getAssociationDefaultRouteTableId();
        TransitGateway westGateway = service.createTransitGateway(WEST, "west", null, List.of());
        west = westGateway.getTransitGatewayId();
        westTable = westGateway.getOptions().getAssociationDefaultRouteTableId();
        peering = service.createTransitGatewayPeeringAttachment(EAST, east, west, ACCOUNT, WEST, null, List.of())
                .getTransitGatewayAttachmentId();
        service.acceptTransitGatewayPeeringAttachment(WEST, peering);
    }

    @Test
    void eachSideAssociatesThePeeringAndRoutesToItStatically() throws Exception {
        TransitGatewayAssociation associated = service.associateTransitGatewayRouteTable(EAST, eastTable, peering);
        service.associateTransitGatewayRouteTable(WEST, westTable, peering);
        TransitGatewayRoute toWest = service.createTransitGatewayRoute(EAST, eastTable, "10.11.0.0/16", peering,
                false);
        service.createTransitGatewayRoute(WEST, westTable, "10.10.0.0/16", peering, false);
        service.awaitRouterUpdates();

        // Its resource is the other side's gateway, from either side.
        assertEquals(List.of(eastTable, peering, west, "peering"), List.of(associated.getTransitGatewayRouteTableId(),
                associated.getTransitGatewayAttachmentId(), associated.getResourceId(), associated.getResourceType()));
        assertEquals(List.of(List.of(peering, west, "peering", "associated")), fields(service.associationsOf(EAST,
                eastTable)));
        assertEquals(List.of(List.of(peering, east, "peering", "associated")), fields(service.associationsOf(WEST,
                westTable)));
        assertEquals(List.of(peering, west, "peering", "active"), List.of(toWest.getTransitGatewayAttachmentId(),
                toWest.getResourceId(), toWest.getResourceType(), toWest.getState()));
        assertEquals(List.of(List.of("10.11.0.0/16", "active", peering)), routes(EAST, eastTable));
        // Each gateway's router is given the peering with its own side's association, and its routes to it.
        TransitGatewayRouters.Topology eastTopology = lastTopology(east);
        assertEquals(List.of(new TransitGatewayRouters.Peering(peering, true, eastTable)), eastTopology.peerings());
        assertEquals(List.of(new TransitGatewayRouters.StaticRoute(eastTable, "10.11.0.0/16", peering)),
                eastTopology.routes());
        TransitGatewayRouters.Topology westTopology = lastTopology(west);
        assertEquals(List.of(new TransitGatewayRouters.Peering(peering, false, westTable)), westTopology.peerings());
        assertEquals(List.of(new TransitGatewayRouters.StaticRoute(westTable, "10.10.0.0/16", peering)),
                westTopology.routes());

        TransitGatewayAssociation disassociated = service.disassociateTransitGatewayRouteTable(WEST, westTable,
                peering);

        assertEquals(List.of(westTable, peering, east, "peering"), List.of(
                disassociated.getTransitGatewayRouteTableId(), disassociated.getTransitGatewayAttachmentId(),
                disassociated.getResourceId(), disassociated.getResourceType()));
        service.awaitRouterUpdates();
        assertEquals(List.of(), service.associationsOf(WEST, westTable));
        assertEquals(List.of(new TransitGatewayRouters.Peering(peering, false, null)), lastTopology(west).peerings());
        assertEquals("InvalidparameterValue", assertThrows(AwsException.class,
                () -> service.disassociateTransitGatewayRouteTable(WEST, westTable, peering)).getErrorCode());
    }

    @Test
    void aPeeringAssociatesOnceAndOnlyWhileAvailable() {
        service.associateTransitGatewayRouteTable(EAST, eastTable, peering);
        String other = service.createTransitGatewayRouteTable(EAST, east, List.of()).getTransitGatewayRouteTableId();
        String pending = service.createTransitGatewayPeeringAttachment(EAST, east, west, ACCOUNT, WEST, null,
                List.of()).getTransitGatewayAttachmentId();

        assertEquals("Resource.AlreadyAssociated", assertThrows(AwsException.class,
                () -> service.associateTransitGatewayRouteTable(EAST, other, peering)).getErrorCode());
        assertEquals("IncorrectState", assertThrows(AwsException.class,
                () -> service.associateTransitGatewayRouteTable(EAST, other, pending)).getErrorCode());
        assertEquals("IncorrectState", assertThrows(AwsException.class,
                () -> service.createTransitGatewayRoute(EAST, other, "10.11.0.0/16", pending, false)).getErrorCode());
        // A table with the peering associated stays, as with a VPC attachment.
        service.disassociateTransitGatewayRouteTable(EAST, eastTable, peering);
        service.associateTransitGatewayRouteTable(EAST, other, peering);
        AwsException refused = assertThrows(AwsException.class,
                () -> service.deleteTransitGatewayRouteTable(EAST, other));
        assertEquals(List.of("IncorrectState", other + " has associated attachments"),
                List.of(refused.getErrorCode(), refused.getMessage()));
    }

    @Test
    void deletingThePeeringDropsItsAssociationsAndBlackholesItsRoutes() throws Exception {
        service.associateTransitGatewayRouteTable(EAST, eastTable, peering);
        service.associateTransitGatewayRouteTable(WEST, westTable, peering);
        service.createTransitGatewayRoute(EAST, eastTable, "10.11.0.0/16", peering, false);
        service.createTransitGatewayRoute(WEST, westTable, "10.10.0.0/16", peering, false);

        service.awaitRouterUpdates();
        // So the order checked below is the delete's own, not the set-up's updates.
        clearInvocations(routers);
        service.deleteTransitGatewayPeeringAttachment(WEST, peering);
        service.awaitRouterUpdates();

        assertEquals(List.of(), service.associationsOf(EAST, eastTable));
        assertEquals(List.of(), service.associationsOf(WEST, westTable));
        assertEquals(List.of(List.of("10.11.0.0/16", "blackhole", "")), routes(EAST, eastTable));
        assertEquals(List.of(List.of("10.10.0.0/16", "blackhole", "")), routes(WEST, westTable));
        assertEquals(List.of(), lastTopology(east).peerings());
        assertEquals(List.of(), lastTopology(west).peerings());
        // The link goes once both routers have left it.
        InOrder order = inOrder(routers);
        order.verify(routers).ensure(eq(east), any());
        order.verify(routers).ensure(eq(west), any());
        order.verify(routers).removeLink(peering);
        // Deleted, it is no longer a peering of either table's gateway.
        assertEquals("InvalidTransitGatewayAttachmentID.NotFound", assertThrows(AwsException.class,
                () -> service.associateTransitGatewayRouteTable(EAST, eastTable, peering)).getErrorCode());
    }

    /** Both sides in one Region: each route to it is a blackhole once, and a repeat delete changes nothing more. */
    @Test
    void deletingAPeeringWithinOneRegionBlackholesItsRoutes() throws Exception {
        // Two accounts, as a requester cannot accept its own peering, even between two of its gateways in a Region.
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        Ec2Service accounts = Ec2ServiceFixtures.mockModeService(context, mock(RamService.class));
        accounts.setTransitGatewayRouters(routers);
        TransitGateway own = accounts.createTransitGateway(EAST, "own", null, List.of());
        String ownTable = own.getOptions().getAssociationDefaultRouteTableId();
        context.setAccountId(STRANGER);
        TransitGateway other = accounts.createTransitGateway(EAST, "other", null, List.of());
        String otherTable = other.getOptions().getAssociationDefaultRouteTableId();
        String local = accounts.createTransitGatewayPeeringAttachment(EAST, other.getTransitGatewayId(),
                own.getTransitGatewayId(), ACCOUNT, EAST, null, List.of()).getTransitGatewayAttachmentId();
        context.setAccountId(ACCOUNT);
        accounts.acceptTransitGatewayPeeringAttachment(EAST, local);
        accounts.createTransitGatewayRoute(EAST, ownTable, "10.12.0.0/16", local, false);
        context.setAccountId(STRANGER);
        accounts.createTransitGatewayRoute(EAST, otherTable, "10.10.0.0/16", local, false);

        assertEquals("deleted", accounts.deleteTransitGatewayPeeringAttachment(EAST, local).getState());
        accounts.awaitRouterUpdates();
        clearInvocations(routers);
        assertEquals("deleted", accounts.deleteTransitGatewayPeeringAttachment(EAST, local).getState());
        accounts.awaitRouterUpdates();

        assertEquals(List.of(List.of("10.10.0.0/16", "blackhole", "")), routes(accounts, EAST, otherTable));
        context.setAccountId(ACCOUNT);
        assertEquals(List.of(List.of("10.12.0.0/16", "blackhole", "")), routes(accounts, EAST, ownTable));
        // The repeat delete updates the routers and removes the link again, after them, so a link whose removal
        // failed the first time goes now (removing one that's gone already does nothing).
        InOrder order = inOrder(routers);
        order.verify(routers, atLeastOnce()).ensure(eq(own.getTransitGatewayId()), any());
        order.verify(routers).removeLink(local);
    }

    /**
     * A request from another account naming the caller's gateway, but not the caller's account as the peer, names
     * a gateway that is not the caller's to the caller's own account: it is refused, so no such peering exists.
     */
    @Test
    void aRequestNamingTheCallersGatewayForAnotherAccountIsRefused() {
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        Ec2Service accounts = Ec2ServiceFixtures.mockModeService(context, mock(RamService.class));
        TransitGateway own = accounts.createTransitGateway(EAST, "own", null, List.of());
        context.setAccountId(STRANGER);
        String strangers = accounts.createTransitGateway(EAST, "strangers", null, List.of()).getTransitGatewayId();

        assertEquals("InvalidTransitGatewayID.NotFound", assertThrows(AwsException.class,
                () -> accounts.createTransitGatewayPeeringAttachment(EAST, strangers, own.getTransitGatewayId(),
                        STRANGER, EAST, null, List.of())).getErrorCode());
    }

    /** Requested from another account naming the caller's, and accepted, each account works its own side. */
    @Test
    void acrossAccountsEachSideAssociatesAndRoutesFromItsOwnAccount() {
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        Ec2Service accounts = Ec2ServiceFixtures.mockModeService(context, mock(RamService.class));
        TransitGateway own = accounts.createTransitGateway(EAST, "own", null, List.of());
        context.setAccountId(STRANGER);
        TransitGateway strangers = accounts.createTransitGateway(EAST, "strangers", null, List.of());
        String request = accounts.createTransitGatewayPeeringAttachment(EAST, strangers.getTransitGatewayId(),
                own.getTransitGatewayId(), ACCOUNT, EAST, null, List.of()).getTransitGatewayAttachmentId();
        context.setAccountId(ACCOUNT);
        accounts.acceptTransitGatewayPeeringAttachment(EAST, request);
        String ownTable = own.getOptions().getAssociationDefaultRouteTableId();
        String strangersTable = strangers.getOptions().getAssociationDefaultRouteTableId();

        TransitGatewayAssociation accepters = accounts.associateTransitGatewayRouteTable(EAST, ownTable, request);
        TransitGatewayRoute toStranger = accounts.createTransitGatewayRoute(EAST, ownTable, "10.14.0.0/16", request,
                false);
        context.setAccountId(STRANGER);
        TransitGatewayAssociation requesters = accounts.associateTransitGatewayRouteTable(EAST, strangersTable,
                request);
        TransitGatewayRoute toOwn = accounts.createTransitGatewayRoute(EAST, strangersTable, "10.15.0.0/16", request,
                false);
        List<List<String>> requestersListing = fields(accounts.associationsOf(EAST, strangersTable));
        context.setAccountId(ACCOUNT);

        assertEquals(List.of(strangers.getTransitGatewayId(), own.getTransitGatewayId()),
                List.of(accepters.getResourceId(), requesters.getResourceId()));
        assertEquals(List.of(List.of("active", strangers.getTransitGatewayId()),
                        List.of("active", own.getTransitGatewayId())),
                List.of(List.of(toStranger.getState(), toStranger.getResourceId()),
                        List.of(toOwn.getState(), toOwn.getResourceId())));
        assertEquals(List.of(List.of(request, strangers.getTransitGatewayId(), "peering", "associated")),
                fields(accounts.associationsOf(EAST, ownTable)));
        assertEquals(List.of(List.of(request, own.getTransitGatewayId(), "peering", "associated")),
                requestersListing);
    }

    /**
     * As for a VPC attachment, its routes are turned into blackholes before it is shown deleted: while the delete is
     * held at writing its route as a blackhole, the peering is still available.
     */
    @Test
    void itsRoutesTurnIntoBlackholesBeforeItIsShownDeleted() throws Exception {
        ParkingStore<TransitGatewayRoute> routeStore = new ParkingStore<>();
        Ec2Service parked = Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-transit-gateway-routes.json", routeStore));
        TransitGateway near = parked.createTransitGateway(EAST, "near", null, List.of());
        TransitGateway far = parked.createTransitGateway(WEST, "far", null, List.of());
        String nearTable = near.getOptions().getAssociationDefaultRouteTableId();
        String held = parked.createTransitGatewayPeeringAttachment(EAST, near.getTransitGatewayId(),
                far.getTransitGatewayId(), ACCOUNT, WEST, null, List.of()).getTransitGatewayAttachmentId();
        parked.acceptTransitGatewayPeeringAttachment(WEST, held);
        parked.createTransitGatewayRoute(EAST, nearTable, "10.16.0.0/16", held, false);
        routeStore.parkNextWrite();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<TransitGatewayPeeringAttachment> deleting = executor.submit(
                    () -> parked.deleteTransitGatewayPeeringAttachment(EAST, held));
            assertTrue(routeStore.awaitParked(), "the delete never wrote a route");

            assertEquals("available", parked.describeTransitGatewayPeeringAttachments(EAST, List.of(held), Map.of())
                    .getFirst().getState());

            routeStore.release();
            assertEquals("deleted", deleting.get(5, TimeUnit.SECONDS).getState());
        } finally {
            executor.shutdownNow();
        }
        assertEquals(List.of(List.of("10.16.0.0/16", "blackhole", "")), routes(parked, EAST, nearTable));
    }

    @Test
    void deletingWithoutAnAttachmentIdIsAMissingParameter() {
        assertEquals("MissingParameter", assertThrows(AwsException.class,
                () -> service.deleteTransitGatewayPeeringAttachment(EAST, null)).getErrorCode());
    }

    private static List<List<String>> fields(List<TransitGatewayAssociation> associations) {
        return associations.stream().map(association -> List.of(association.getTransitGatewayAttachmentId(),
                association.getResourceId(), association.getResourceType(), association.getState())).toList();
    }

    /** Each route's destination, state and attachment, blank for none. */
    private List<List<String>> routes(String region, String routeTableId) {
        return routes(service, region, routeTableId);
    }

    private static List<List<String>> routes(Ec2Service on, String region, String routeTableId) {
        return on.searchTransitGatewayRoutes(region, routeTableId, Map.of()).stream()
                .map(route -> List.of(route.getDestinationCidrBlock(), route.getState(),
                        route.getTransitGatewayAttachmentId() == null ? "" : route.getTransitGatewayAttachmentId()))
                .toList();
    }

    private TransitGatewayRouters.Topology lastTopology(String gateway) {
        ArgumentCaptor<TransitGatewayRouters.Topology> topology =
                ArgumentCaptor.forClass(TransitGatewayRouters.Topology.class);
        verify(routers, atLeastOnce()).ensure(eq(gateway), topology.capture());
        return topology.getValue();
    }
}
