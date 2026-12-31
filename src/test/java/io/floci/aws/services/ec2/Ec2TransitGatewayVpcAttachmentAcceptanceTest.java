package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayAssociation;
import io.floci.aws.services.ec2.model.TransitGatewayOptions;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTablePropagation;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Another account's VPC attachment to a gateway shared through RAM waits for the gateway's owner to accept it, unless
 * the gateway accepts shared attachments on its own, and carries no traffic until then; the owner's own VPC is
 * attached at once. Only the owner accepts or rejects, and only a pending attachment.
 */
class Ec2TransitGatewayVpcAttachmentAcceptanceTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = Ec2ServiceFixtures.ACCOUNT;
    private static final String CONSUMER = "111111111111";
    private static final String STRANGER = "222222222222";

    private final RequestContext context = new RequestContext();
    private final RamService ram = mock(RamService.class);
    private final TransitGatewayRouters routers = mock(TransitGatewayRouters.class);
    private Ec2Service service;

    @BeforeEach
    void setUp() {
        when(ram.isResourceSharedWithAccount(anyString(), eq(CONSUMER), eq(REGION))).thenReturn(true);
        when(routers.enabled()).thenReturn(true);
        when(routers.ensure(anyString(), any())).thenReturn(true);
        context.setAccountId(OWNER);
        service = Ec2ServiceFixtures.mockModeService(context, ram);
        service.setTransitGatewayRouters(routers);
    }

    @Test
    void aConsumersAttachmentWaitsForTheOwnerByDefault() {
        TransitGateway gateway = gateway(null);
        assertEquals("disable", gateway.getOptions().getAutoAcceptSharedAttachments());

        TransitGatewayVpcAttachment created = consumersAttachment(gateway, "10.61.0.0/16");

        assertEquals("pendingAcceptance", created.getState());
        assertNull(created.getAssociationRouteTableId());
        assertNull(created.getAssociationState());
        String table = gateway.getOptions().getAssociationDefaultRouteTableId();
        String attachmentId = created.getTransitGatewayAttachmentId();
        // The owner sees it waiting, without the consumer's tags; nothing is associated or propagated yet.
        TransitGatewayVpcAttachment ownersView = describe(attachmentId);
        assertEquals("pendingAcceptance", ownersView.getState());
        assertEquals(CONSUMER, ownersView.getVpcOwnerId());
        assertEquals(OWNER, ownersView.getTransitGatewayOwnerId());
        assertEquals(List.of(), ownersView.getTags());
        assertEquals(List.of(), service.associationsOf(REGION, table));
        assertEquals(List.of(), service.propagationsOf(REGION, table));
        TransitGatewayVpcAttachment consumersView = as(CONSUMER, () -> describe(attachmentId));
        assertEquals("pendingAcceptance", consumersView.getState());
        assertEquals(List.of("consumer"), consumersView.getTags().stream().map(Tag::getValue).toList());
    }

    @Test
    void aGatewayThatAutoAcceptsMakesAConsumersAttachmentAvailable() {
        TransitGatewayOptions options = new TransitGatewayOptions();
        options.setAutoAcceptSharedAttachments("enable");
        TransitGateway gateway = gateway(options);

        TransitGatewayVpcAttachment created = consumersAttachment(gateway, "10.62.0.0/16");

        String table = gateway.getOptions().getAssociationDefaultRouteTableId();
        assertEquals("available", created.getState());
        assertEquals(table, created.getAssociationRouteTableId());
        assertEquals("associated", created.getAssociationState());
        assertEquals(List.of(created.getTransitGatewayAttachmentId()), service.propagationsOf(REGION, table).stream()
                .map(TransitGatewayRouteTablePropagation::getTransitGatewayAttachmentId).toList());
        assertEquals("available", describe(created.getTransitGatewayAttachmentId()).getState());
    }

    /** On the same gateway, which doesn't accept shared attachments on its own: the owner's VPC, not the other. */
    @Test
    void theOwnersOwnVpcIsAvailableAtOnceWhereAConsumersWaits() {
        TransitGateway gateway = gateway(null);

        TransitGatewayVpcAttachment owners = attachment(gateway, "10.63.0.0/16");
        TransitGatewayVpcAttachment consumers = consumersAttachment(gateway, "10.72.0.0/16");

        assertEquals("available", owners.getState());
        assertEquals(gateway.getOptions().getAssociationDefaultRouteTableId(), owners.getAssociationRouteTableId());
        assertEquals("associated", owners.getAssociationState());
        assertEquals("pendingAcceptance", consumers.getState());
    }

    @Test
    void theOwnerAcceptsAPendingAttachment() {
        TransitGateway gateway = gateway(null);
        String attachmentId = consumersAttachment(gateway, "10.64.0.0/16").getTransitGatewayAttachmentId();
        String table = gateway.getOptions().getAssociationDefaultRouteTableId();

        TransitGatewayVpcAttachment accepted = service.acceptTransitGatewayVpcAttachment(REGION, attachmentId);

        assertEquals("available", accepted.getState());
        assertEquals(CONSUMER, accepted.getVpcOwnerId());
        assertEquals(table, accepted.getAssociationRouteTableId());
        assertEquals("associated", accepted.getAssociationState());
        assertEquals(List.of(), accepted.getTags());
        assertEquals(List.of(attachmentId), service.associationsOf(REGION, table).stream()
                .map(TransitGatewayAssociation::getTransitGatewayAttachmentId).toList());
        assertEquals(List.of(attachmentId), service.propagationsOf(REGION, table).stream()
                .map(TransitGatewayRouteTablePropagation::getTransitGatewayAttachmentId).toList());
        // Stored in the consumer's account, which sees it available too.
        assertEquals("available", as(CONSUMER, () -> describe(attachmentId)).getState());
    }

    @Test
    void onlyTheGatewaysOwnerAcceptsOrRejects() {
        TransitGateway gateway = gateway(null);
        String attachmentId = consumersAttachment(gateway, "10.65.0.0/16").getTransitGatewayAttachmentId();

        for (String caller : List.of(CONSUMER, STRANGER)) {
            for (boolean accept : List.of(true, false)) {
                AwsException refused = assertThrows(AwsException.class,
                        () -> as(caller, () -> settle(attachmentId, accept)));
                assertEquals("InvalidTransitGatewayAttachmentID.NotFound", refused.getErrorCode());
                assertEquals("Transit Gateway Attachment " + attachmentId + " was deleted or does not exist.",
                        refused.getMessage());
            }
        }
        assertEquals("pendingAcceptance", describe(attachmentId).getState());
    }

    @Test
    void anAttachmentNotPendingIsInIncorrectState() {
        TransitGateway gateway = gateway(null);
        String own = attachment(gateway, "10.66.0.0/16").getTransitGatewayAttachmentId();
        String consumers = consumersAttachment(gateway, "10.67.0.0/16").getTransitGatewayAttachmentId();
        service.acceptTransitGatewayVpcAttachment(REGION, consumers);

        for (String attachmentId : List.of(own, consumers)) {
            for (boolean accept : List.of(true, false)) {
                AwsException refused = assertThrows(AwsException.class, () -> settle(attachmentId, accept));
                assertEquals("IncorrectState", refused.getErrorCode());
                assertEquals("tgw-attach " + attachmentId + " is in invalid state available.", refused.getMessage());
            }
        }
    }

    @Test
    void aRejectedAttachmentHoldsNothingAndOnlyAgesOut() {
        TransitGateway gateway = gateway(null);
        String attachmentId = consumersAttachment(gateway, "10.68.0.0/16").getTransitGatewayAttachmentId();

        TransitGatewayVpcAttachment rejected = service.rejectTransitGatewayVpcAttachment(REGION, attachmentId);

        assertEquals("rejected", rejected.getState());
        assertNull(rejected.getAssociationRouteTableId());
        assertEquals("rejected", as(CONSUMER, () -> describe(attachmentId)).getState());
        AwsException again = assertThrows(AwsException.class,
                () -> service.acceptTransitGatewayVpcAttachment(REGION, attachmentId));
        assertEquals("tgw-attach " + attachmentId + " is in invalid state rejected.", again.getMessage());
        // The consumer can neither delete nor modify it, and may attach the VPC again.
        String vpcId = rejected.getVpcId();
        AwsException deleted = assertThrows(AwsException.class, () -> as(CONSUMER,
                () -> service.deleteTransitGatewayVpcAttachment(REGION, attachmentId)));
        assertEquals("IncorrectState", deleted.getErrorCode());
        AwsException modified = assertThrows(AwsException.class, () -> as(CONSUMER,
                () -> service.modifyTransitGatewayVpcAttachment(REGION, attachmentId, null, null, null)));
        assertEquals("IncorrectState", modified.getErrorCode());
        String subnetId = rejected.getSubnetIds().getFirst();
        assertEquals("pendingAcceptance", as(CONSUMER, () -> service.createTransitGatewayVpcAttachment(REGION,
                gateway.getTransitGatewayId(), vpcId, List.of(subnetId), null, List.of())).getState());
    }

    @Test
    void theConsumerDeletesAPendingAttachment() {
        TransitGateway gateway = gateway(null);
        String attachmentId = consumersAttachment(gateway, "10.69.0.0/16").getTransitGatewayAttachmentId();

        assertEquals("deleted", as(CONSUMER, () -> service.deleteTransitGatewayVpcAttachment(REGION, attachmentId))
                .getState());

        assertEquals("deleted", describe(attachmentId).getState());
        service.deleteTransitGateway(REGION, gateway.getTransitGatewayId());
    }

    @Test
    void theRouterCarriesAPendingAttachmentsVpcOnlyOnceAccepted() throws Exception {
        TransitGateway gateway = gateway(null);
        String gatewayId = gateway.getTransitGatewayId();
        String table = gateway.getOptions().getAssociationDefaultRouteTableId();
        TransitGatewayVpcAttachment owners = attachment(gateway, "10.70.0.0/16");
        TransitGatewayVpcAttachment consumers = consumersAttachment(gateway, "10.71.0.0/16");
        TransitGatewayRouters.Attachment ownersRouted = new TransitGatewayRouters.Attachment(
                owners.getTransitGatewayAttachmentId(), new VpcRouters.Side(OWNER, REGION, owners.getVpcId()), table);

        assertEquals(List.of(ownersRouted), service.transitGatewayTopology(REGION, gatewayId).orElseThrow()
                .attachments());

        service.acceptTransitGatewayVpcAttachment(REGION, consumers.getTransitGatewayAttachmentId());
        service.awaitRouterUpdates();

        TransitGatewayRouters.Topology routed = lastTopology(gatewayId);
        assertEquals(Set.of(ownersRouted, new TransitGatewayRouters.Attachment(
                        consumers.getTransitGatewayAttachmentId(),
                        new VpcRouters.Side(CONSUMER, REGION, consumers.getVpcId()), table)),
                Set.copyOf(routed.attachments()));
        assertEquals(List.of(new TransitGatewayRouters.Propagation(table, consumers.getTransitGatewayAttachmentId())),
                routed.propagations().stream().filter(propagation -> propagation.attachmentId()
                        .equals(consumers.getTransitGatewayAttachmentId())).toList());
    }

    /**
     * Only an available attachment takes a route table: a pending or rejected one is associated, propagated and routed
     * to by none, so rejecting it leaves no table held and no active route to a VPC the router doesn't carry.
     */
    @Test
    void aPendingOrRejectedAttachmentTakesNoRouteTable() {
        TransitGateway gateway = gateway(null);
        String table = service.createTransitGatewayRouteTable(REGION, gateway.getTransitGatewayId(), List.of())
                .getTransitGatewayRouteTableId();
        String pending = consumersAttachment(gateway, "10.73.0.0/16").getTransitGatewayAttachmentId();
        String rejected = consumersAttachment(gateway, "10.74.0.0/16").getTransitGatewayAttachmentId();
        service.rejectTransitGatewayVpcAttachment(REGION, rejected);

        for (String attachmentId : List.of(pending, rejected)) {
            String state = attachmentId.equals(pending) ? "pendingAcceptance" : "rejected";
            List<Runnable> calls = List.of(
                    () -> service.associateTransitGatewayRouteTable(REGION, table, attachmentId),
                    () -> service.enableTransitGatewayRouteTablePropagation(REGION, table, attachmentId),
                    () -> service.createTransitGatewayRoute(REGION, table, "10.99.0.0/16", attachmentId, false),
                    () -> service.replaceTransitGatewayRoute(REGION, table, "10.98.0.0/16", attachmentId, false));
            for (Runnable call : calls) {
                AwsException refused = assertThrows(AwsException.class, call::run);
                assertEquals("IncorrectState", refused.getErrorCode());
                assertEquals("tgw-attach " + attachmentId + " is in invalid state " + state + ".",
                        refused.getMessage());
            }
        }
        assertEquals(List.of(), service.associationsOf(REGION, table));
        assertEquals(List.of(), service.propagationsOf(REGION, table));
        // A blackhole names no attachment, and the table, holding nothing, is deleted.
        service.createTransitGatewayRoute(REGION, table, "10.97.0.0/16", null, true);
        assertEquals("deleted", service.deleteTransitGatewayRouteTable(REGION, table).getState());
    }

    @Test
    void anAcceptedAttachmentTakesARouteTable() {
        TransitGateway gateway = gateway(null);
        String table = service.createTransitGatewayRouteTable(REGION, gateway.getTransitGatewayId(), List.of())
                .getTransitGatewayRouteTableId();
        String attachmentId = consumersAttachment(gateway, "10.75.0.0/16").getTransitGatewayAttachmentId();
        service.acceptTransitGatewayVpcAttachment(REGION, attachmentId);

        service.enableTransitGatewayRouteTablePropagation(REGION, table, attachmentId);
        assertEquals("active", service.createTransitGatewayRoute(REGION, table, "10.99.0.0/16", attachmentId, false)
                .getState());
        assertEquals(List.of(attachmentId), service.propagationsOf(REGION, table).stream()
                .map(TransitGatewayRouteTablePropagation::getTransitGatewayAttachmentId).toList());
    }

    /** The VPC's owner changes its attachment once accepted, not while the gateway's owner decides on it. */
    @Test
    void aPendingAttachmentIsModifiedOnlyOnceAccepted() {
        TransitGateway gateway = gateway(null);
        TransitGatewayVpcAttachment created = consumersAttachment(gateway, "10.76.0.0/16");
        String attachmentId = created.getTransitGatewayAttachmentId();
        String added = as(CONSUMER, () -> service.createSubnet(REGION, created.getVpcId(), "10.76.2.0/24",
                REGION + "b").getSubnetId());

        AwsException refused = assertThrows(AwsException.class, () -> as(CONSUMER,
                () -> service.modifyTransitGatewayVpcAttachment(REGION, attachmentId, List.of(added), null, null)));
        assertEquals("IncorrectState", refused.getErrorCode());
        assertEquals("tgw-attach " + attachmentId + " is in invalid state pendingAcceptance.", refused.getMessage());
        assertEquals(created.getSubnetIds(), as(CONSUMER, () -> describe(attachmentId)).getSubnetIds());

        service.acceptTransitGatewayVpcAttachment(REGION, attachmentId);
        TransitGatewayVpcAttachment modified = as(CONSUMER,
                () -> service.modifyTransitGatewayVpcAttachment(REGION, attachmentId, List.of(added), null, null));
        assertEquals(Set.of(created.getSubnetIds().getFirst(), added), Set.copyOf(modified.getSubnetIds()));
    }

    /**
     * The gateway's owner tags another account's attachment to its gateway in its own account, as it sees it; the VPC
     * owner's tags stay its own, and an unrelated account can't tag it.
     */
    @Test
    void theGatewaysOwnerTagsAConsumersAttachmentInItsOwnAccount() {
        TransitGateway gateway = gateway(null);
        String attachmentId = consumersAttachment(gateway, "10.77.0.0/16").getTransitGatewayAttachmentId();

        service.createTags(REGION, List.of(attachmentId), List.of(new Tag("Name", "hub-side")));

        assertEquals(List.of("hub-side"), describe(attachmentId).getTags().stream().map(Tag::getValue).toList());
        assertEquals(List.of("consumer"), as(CONSUMER, () -> describe(attachmentId)).getTags().stream()
                .map(Tag::getValue).toList());
        AwsException refused = assertThrows(AwsException.class, () -> as(STRANGER, () -> {
            service.createTags(REGION, List.of(attachmentId), List.of(new Tag("Name", "stranger")));
            return null;
        }));
        assertEquals("InvalidTransitGatewayAttachmentID.NotFound", refused.getErrorCode());
        service.deleteTags(REGION, List.of(attachmentId), List.of(new Tag("Name", "hub-side")));
        assertEquals(List.of(), describe(attachmentId).getTags());
        assertEquals(List.of("consumer"), as(CONSUMER, () -> describe(attachmentId)).getTags().stream()
                .map(Tag::getValue).toList());
    }

    /** The owner tells apart its own attachment and a consumer's pending one by the documented filters. */
    @Test
    void theOwnerFiltersAttachmentsByOwnerAndAssociation() {
        TransitGateway gateway = gateway(null);
        String owners = attachment(gateway, "10.65.0.0/16").getTransitGatewayAttachmentId();
        String consumers = consumersAttachment(gateway, "10.73.0.0/16").getTransitGatewayAttachmentId();
        String table = gateway.getOptions().getAssociationDefaultRouteTableId();

        assertEquals(List.of(consumers), filtered("resource-owner-id", CONSUMER));
        assertEquals(List.of(owners), filtered("resource-owner-id", OWNER));
        assertEquals(List.of(), filtered("resource-owner-id", STRANGER));
        assertEquals(Set.of(owners, consumers), Set.copyOf(filtered("transit-gateway-owner-id", OWNER)));
        assertEquals(List.of(), filtered("transit-gateway-owner-id", STRANGER));
        assertEquals(List.of(owners), filtered("association.state", "associated"));
        assertEquals(List.of(owners), filtered("association.transit-gateway-route-table-id", table));

        service.acceptTransitGatewayVpcAttachment(REGION, consumers);
        assertEquals(Set.of(owners, consumers), Set.copyOf(filtered("association.state", "associated")));
    }

    private List<String> filtered(String name, String value) {
        return service.describeTransitGatewayVpcAttachments(REGION, List.of(), Map.of(name, List.of(value))).stream()
                .map(TransitGatewayVpcAttachment::getTransitGatewayAttachmentId).toList();
    }

    private TransitGateway gateway(TransitGatewayOptions options) {
        return service.createTransitGateway(REGION, "hub", options, List.of());
    }

    /** An attachment of a new VPC of the caller's, {@code cidr}, to {@code gateway}. */
    private TransitGatewayVpcAttachment attachment(TransitGateway gateway, String cidr) {
        return Ec2ServiceFixtures.attachNewVpc(service, REGION, gateway.getTransitGatewayId(), cidr,
                List.of(new Tag("Name", context.getAccountId().equals(OWNER) ? "owner" : "consumer")));
    }

    private TransitGatewayVpcAttachment consumersAttachment(TransitGateway gateway, String cidr) {
        return as(CONSUMER, () -> attachment(gateway, cidr));
    }

    private TransitGatewayVpcAttachment settle(String attachmentId, boolean accept) {
        return accept ? service.acceptTransitGatewayVpcAttachment(REGION, attachmentId)
                : service.rejectTransitGatewayVpcAttachment(REGION, attachmentId);
    }

    private TransitGatewayVpcAttachment describe(String attachmentId) {
        return service.describeTransitGatewayVpcAttachments(REGION, List.of(attachmentId), Map.of()).getFirst();
    }

    /** {@code call}, made as {@code account}; the owner's account again after it. */
    private <T> T as(String account, Supplier<T> call) {
        context.setAccountId(account);
        try {
            return call.get();
        } finally {
            context.setAccountId(OWNER);
        }
    }

    private TransitGatewayRouters.Topology lastTopology(String gatewayId) {
        ArgumentCaptor<TransitGatewayRouters.Topology> topology =
                ArgumentCaptor.forClass(TransitGatewayRouters.Topology.class);
        verify(routers, atLeastOnce()).ensure(eq(gatewayId), topology.capture());
        return topology.getValue();
    }
}
