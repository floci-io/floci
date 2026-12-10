package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTable;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTablePropagation;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The owner of a transit gateway shared through RAM sees and changes a consumer's attachment in its own route tables,
 * where the consumer's account stores it; and every account's records are read once, the account-scoped entry over a
 * copy an older Floci left under the key from before accounts.
 */
class Ec2TransitGatewayCrossAccountTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private Ec2Service service;
    private String gateway;
    private String defaultTable;

    @BeforeEach
    void setUp() {
        service = Ec2ServiceFixtures.mockModeService(storage);
        TransitGateway created = service.createTransitGateway(REGION, "hub", null, List.of());
        gateway = created.getTransitGatewayId();
        defaultTable = created.getOptions().getAssociationDefaultRouteTableId();
    }

    /**
     * The owner associating a consumer's attachment with its route table writes the association back into the
     * consumer's account, which stores the attachment, even when the record names no VPC owner, as one stored by an
     * older Floci doesn't: no copy of it lands in the owner's account.
     */
    @Test
    void theOwnerChangesAConsumersAttachmentWhereTheConsumerStoresIt() {
        String consumer = "111111111111";
        String attachmentId = "tgw-attach-0123456789abcdef0";
        TransitGatewayVpcAttachment stored = new TransitGatewayVpcAttachment();
        stored.setTransitGatewayAttachmentId(attachmentId);
        stored.setTransitGatewayId(gateway);
        stored.setVpcId("vpc-0123456789abcdef0");
        stored.setState("available");
        stored.setRegion(REGION);
        AccountAwareStorageBackend<TransitGatewayVpcAttachment> attachments = attachments();
        attachments.putForAccount(consumer, REGION + "::" + attachmentId, stored);

        service.associateTransitGatewayRouteTable(REGION, defaultTable, attachmentId);

        assertEquals(Optional.empty(), attachments.getForAccount(ACCOUNT, REGION + "::" + attachmentId));
        assertEquals(defaultTable, attachments.getForAccount(consumer, REGION + "::" + attachmentId).orElseThrow()
                .getAssociationRouteTableId());
    }

    /**
     * Found in another account, an attachment is read as that account reads it: its account-scoped entry over an
     * unmigrated copy under the key from before accounts, whichever the store lists first.
     */
    @Test
    void anAttachmentFoundInAnyAccountIsItsAccountScopedEntry() {
        String key = REGION + "::tgw-attach-0123456789abcdef0";
        for (boolean legacyFirst : List.of(true, false)) {
            Map<String, TransitGatewayVpcAttachment> raw = new LinkedHashMap<>();
            TransitGatewayVpcAttachment legacy = attachmentOf(gateway, "tgw-rtb-stale");
            TransitGatewayVpcAttachment scoped = attachmentOf(gateway, null);
            if (legacyFirst) {
                raw.put(key, legacy);
                raw.put(ACCOUNT + "/" + key, scoped);
            } else {
                raw.put(ACCOUNT + "/" + key, scoped);
                raw.put(key, legacy);
            }
            AccountAwareStorageBackend<TransitGatewayVpcAttachment> store =
                    new AccountAwareStorageBackend<>(new MapStorage<>(raw), null, ACCOUNT);

            AccountAwareStorageBackend.AccountEntry<TransitGatewayVpcAttachment> found = Ec2Service.entryInAnyAccount(
                    store, ACCOUNT, key, attachment -> gateway.equals(attachment.getTransitGatewayId())).orElseThrow();

            assertEquals(ACCOUNT, found.accountId());
            assertSame(scoped, found.value(), "legacy listed first: " + legacyFirst);
        }
    }

    /**
     * A copy an older Floci left under the key from before accounts doesn't show as an association: the
     * account-scoped record, disassociated, is the one read.
     */
    @Test
    void anUnmigratedAttachmentCopyIsNotListed() {
        Map<String, TransitGatewayVpcAttachment> raw = new LinkedHashMap<>();
        Ec2Service legacy = serviceOver(raw, new LinkedHashMap<>());
        TransitGateway hub = legacy.createTransitGateway(REGION, "hub", null, List.of());
        String table = hub.getOptions().getAssociationDefaultRouteTableId();
        String vpc = legacy.createVpc(REGION, "10.91.0.0/16", false).getVpcId();
        String subnet = legacy.createSubnet(REGION, vpc, "10.91.1.0/24", REGION + "a").getSubnetId();
        String attachmentId = legacy.createTransitGatewayVpcAttachment(REGION, hub.getTransitGatewayId(), vpc,
                List.of(subnet), null, List.of()).getTransitGatewayAttachmentId();
        legacy.disassociateTransitGatewayRouteTable(REGION, table, attachmentId);
        TransitGatewayVpcAttachment stale = legacy.describeTransitGatewayVpcAttachments(REGION,
                List.of(attachmentId), Map.of()).getFirst();
        TransitGatewayVpcAttachment copy = attachmentOf(hub.getTransitGatewayId(), table);
        copy.setTransitGatewayAttachmentId(attachmentId);
        copy.setVpcId(stale.getVpcId());
        copy.setVpcOwnerId(stale.getVpcOwnerId());
        copy.setRegion(REGION);
        raw.put(REGION + "::" + attachmentId, copy);

        assertEquals(List.of(), legacy.associationsOf(REGION, table));

        // Written back, the record leaves no copy under the old key.
        legacy.associateTransitGatewayRouteTable(REGION, table, attachmentId);
        assertEquals(Set.of(ACCOUNT + "/" + REGION + "::" + attachmentId), raw.keySet());
    }

    /** Disabling a propagation an older Floci stored under the key from before accounts ends it. */
    @Test
    void disablingAnUnmigratedPropagationEndsIt() {
        Map<String, TransitGatewayRouteTablePropagation> raw = new LinkedHashMap<>();
        Ec2Service legacy = serviceOver(new LinkedHashMap<>(), raw);
        TransitGateway hub = legacy.createTransitGateway(REGION, "hub", null, List.of());
        String vpc = legacy.createVpc(REGION, "10.92.0.0/16", false).getVpcId();
        String subnet = legacy.createSubnet(REGION, vpc, "10.92.1.0/24", REGION + "a").getSubnetId();
        String attachmentId = legacy.createTransitGatewayVpcAttachment(REGION, hub.getTransitGatewayId(), vpc,
                List.of(subnet), null, List.of()).getTransitGatewayAttachmentId();
        String other = legacy.createTransitGatewayRouteTable(REGION, hub.getTransitGatewayId(), List.of())
                .getTransitGatewayRouteTableId();
        TransitGatewayRouteTablePropagation old = new TransitGatewayRouteTablePropagation();
        old.setTransitGatewayRouteTableId(other);
        old.setTransitGatewayAttachmentId(attachmentId);
        old.setResourceId(vpc);
        old.setResourceType("vpc");
        old.setState("enabled");
        old.setRegion(REGION);
        raw.put(REGION + "::" + other + "::" + attachmentId, old);

        legacy.disableTransitGatewayRouteTablePropagation(REGION, other, attachmentId);

        assertEquals(List.of(), legacy.propagationsOf(REGION, other));
        // Neither the scoped entry nor the copy under the old key is left.
        assertEquals(List.of(), raw.keySet().stream().filter(key -> key.contains(other)).toList());
    }

    /**
     * The owner's search shows the route a consumer's attachment propagates when an older Floci stored that
     * attachment without its VPC's owner: the VPC is read in the account storing the attachment.
     */
    @Test
    void theOwnersSearchFindsTheVpcOfAConsumersAttachmentThatNamesNoOwner() {
        String consumer = "111111111111";
        String attachmentId = "tgw-attach-0123456789abcdef0";
        String vpcId = "vpc-0123456789abcdef0";
        TransitGatewayVpcAttachment stored = attachmentOf(gateway, defaultTable);
        stored.setTransitGatewayAttachmentId(attachmentId);
        stored.setVpcId(vpcId);
        stored.setRegion(REGION);
        attachments().putForAccount(consumer, REGION + "::" + attachmentId, stored);
        Vpc vpc = new Vpc();
        vpc.setVpcId(vpcId);
        vpc.setCidrBlock("10.93.0.0/16");
        vpc.setRegion(REGION);
        vpc.setOwnerId(consumer);
        vpc.setCidrBlockAssociationSet(new ArrayList<>());
        storage.create("ec2", "ec2-vpcs.json", new TypeReference<Map<String, Vpc>>() {})
                .putForAccount(consumer, REGION + "::" + vpcId, vpc);
        TransitGatewayRouteTablePropagation propagation = new TransitGatewayRouteTablePropagation();
        propagation.setTransitGatewayRouteTableId(defaultTable);
        propagation.setTransitGatewayAttachmentId(attachmentId);
        propagation.setResourceId(vpcId);
        propagation.setResourceType("vpc");
        propagation.setState("enabled");
        propagation.setRegion(REGION);
        storage.create("ec2", "ec2-transit-gateway-propagations.json",
                        new TypeReference<Map<String, TransitGatewayRouteTablePropagation>>() {})
                .putForAccount(consumer, REGION + "::" + defaultTable + "::" + attachmentId, propagation);

        assertEquals(List.of("10.93.0.0/16"), service.searchTransitGatewayRoutes(REGION, defaultTable, Map.of())
                .stream().map(route -> route.getDestinationCidrBlock()).toList());
    }

    /**
     * Another account listing the associations or propagations of a route table an older Floci stored under the key
     * from before accounts leaves it where it is: such a record is the default account's, so the listing neither moves
     * it into the caller's account nor treats it as the caller's own.
     */
    @Test
    void anotherAccountsListingLeavesAnUnmigratedRouteTableWhereItIs() {
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        @SuppressWarnings("unchecked")
        Instance<RequestContext> contexts = mock(Instance.class);
        when(contexts.isResolvable()).thenReturn(true);
        when(contexts.get()).thenReturn(context);
        Map<String, TransitGatewayRouteTable> raw = new LinkedHashMap<>();
        InMemoryStorageFactory stores = new InMemoryStorageFactory(ACCOUNT).withStore(
                "ec2-transit-gateway-route-tables.json",
                new AccountAwareStorageBackend<>(new MapStorage<>(raw), contexts, ACCOUNT));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().ec2().mock()).thenReturn(true);
        Ec2Service scoped = new Ec2Service(config, mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), stores,
                contexts);
        String tableId = "tgw-rtb-0123456789abcdef0";
        TransitGatewayRouteTable table = new TransitGatewayRouteTable();
        table.setTransitGatewayRouteTableId(tableId);
        table.setTransitGatewayId("tgw-0123456789abcdef0");
        table.setState("available");
        table.setRegion(REGION);
        raw.put(REGION + "::" + tableId, table);

        context.setAccountId("111111111111");
        assertEquals(List.of(), scoped.associationsOf(REGION, tableId));
        assertEquals(List.of(), scoped.propagationsOf(REGION, tableId));

        assertEquals(Set.of(REGION + "::" + tableId), raw.keySet());
    }

    /**
     * Disabling a propagation stored both in its account and, from an older Floci, under the key from before accounts
     * removes the two in one batch: a batch the store refuses leaves both, so the old copy never shows alone.
     */
    @Test
    void aRefusedDisableLeavesAPropagationAndItsOldCopyAsTheyWere() {
        Map<String, TransitGatewayRouteTablePropagation> raw = new LinkedHashMap<>();
        MapStorage<TransitGatewayRouteTablePropagation> propagations = new MapStorage<>(raw);
        InMemoryStorageFactory stores = new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-transit-gateway-propagations.json", propagations);
        Ec2Service legacy = Ec2ServiceFixtures.mockModeService(stores);
        TransitGateway hub = legacy.createTransitGateway(REGION, "hub", null, List.of());
        String table = hub.getOptions().getPropagationDefaultRouteTableId();
        String vpc = legacy.createVpc(REGION, "10.94.0.0/16", false).getVpcId();
        String subnet = legacy.createSubnet(REGION, vpc, "10.94.1.0/24", REGION + "a").getSubnetId();
        String attachmentId = legacy.createTransitGatewayVpcAttachment(REGION, hub.getTransitGatewayId(), vpc,
                List.of(subnet), null, List.of()).getTransitGatewayAttachmentId();
        String key = REGION + "::" + table + "::" + attachmentId;
        raw.put(key, raw.get(ACCOUNT + "/" + key));
        propagations.refuseBatches().set(true);

        assertThrows(RuntimeException.class,
                () -> legacy.disableTransitGatewayRouteTablePropagation(REGION, table, attachmentId));

        assertEquals(Set.of(ACCOUNT + "/" + key, key), Set.copyOf(raw.keySet()));
    }

    private Ec2Service serviceOver(Map<String, TransitGatewayVpcAttachment> attachments,
                                   Map<String, TransitGatewayRouteTablePropagation> propagations) {
        InMemoryStorageFactory legacy = new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-transit-gateway-vpc-attachments.json", new MapStorage<>(attachments))
                .withStore("ec2-transit-gateway-propagations.json", new MapStorage<>(propagations));
        return Ec2ServiceFixtures.mockModeService(legacy);
    }

    /** A store over a map, listing its keys in the map's order. */
    private record MapStorage<V>(Map<String, V> entries, AtomicBoolean refuseBatches)
            implements StorageBackend<String, V> {

        MapStorage(Map<String, V> entries) {
            this(entries, new AtomicBoolean());
        }

        @Override
        public void put(String key, V value) {
            entries.put(key, value);
        }

        @Override
        public Optional<V> get(String key) {
            return Optional.ofNullable(entries.get(key));
        }

        @Override
        public void delete(String key) {
            entries.remove(key);
        }

        @Override
        public List<V> scan(Predicate<String> keyFilter) {
            return entries.entrySet().stream().filter(entry -> keyFilter.test(entry.getKey()))
                    .map(Map.Entry::getValue).toList();
        }

        @Override
        public Set<String> keys() {
            return new LinkedHashSet<>(entries.keySet());
        }

        @Override
        public void flush() {
        }

        @Override
        public void load() {
        }

        @Override
        public void clear() {
            entries.clear();
        }

        @Override
        public void apply(StorageBatch<String, V> batch) {
            if (refuseBatches.get()) {
                throw new IllegalStateException("batch refused");
            }
            entries.putAll(batch.puts());
            batch.deletes().forEach(entries::remove);
        }
    }

    private static TransitGatewayVpcAttachment attachmentOf(String gatewayId, String routeTableId) {
        TransitGatewayVpcAttachment attachment = new TransitGatewayVpcAttachment();
        attachment.setTransitGatewayId(gatewayId);
        attachment.setAssociationRouteTableId(routeTableId);
        attachment.setState("available");
        return attachment;
    }

    private AccountAwareStorageBackend<TransitGatewayVpcAttachment> attachments() {
        return storage.create("ec2", "ec2-transit-gateway-vpc-attachments.json",
                new TypeReference<Map<String, TransitGatewayVpcAttachment>>() {});
    }
}
