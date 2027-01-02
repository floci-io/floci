package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.ManagedPrefixList;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.services.ec2.model.NatGatewayZoneAddress;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for the EC2 networking types: {@code AWS::EC2::Subnet},
 * {@code InternetGateway}, {@code EgressOnlyInternetGateway}, {@code RouteTable}, {@code Route}, {@code NatGateway}, {@code EIP}, {@code PrefixList},
 * {@code SubnetRouteTableAssociation} and {@code VPCCidrBlock}. Extracted from the former CloudFormation monolith as
 * part of the per-service decomposition. The physical id is the EC2 id the service assigns, except
 * for a Route, whose id is the registry primary identifier {@code <RouteTableId>|<destination>} (what
 * Ref returns on AWS and what a delete needs), and an EIP, whose Ref is its public IP.
 *
 * <p>{@code provision} runs again on every {@code UpdateStack}. A resource whose create-only
 * properties (the schema's {@code createOnlyProperties} that Floci emulates) are unchanged is kept:
 * its prior entity is described and reused, and the mutable properties are applied in place. A
 * changed create-only property creates the replacement. The engine writes the {@link ReplacementCleanup}
 * record so the displaced entity is deleted once the update commits or restored on rollback, as
 * CloudFormation does. A prior entity that is gone out of band is created anew.
 *
 * <p>Deletes tolerate only the service's own not-found code for each type; a
 * {@code DependencyViolation} still fails the stack delete, as on AWS.
 */
@ApplicationScoped
public class Ec2NetworkCfnProvisioner implements CfnResourceProvisioner {

    private static final String SUBNET = "AWS::EC2::Subnet";
    private static final String INTERNET_GATEWAY = "AWS::EC2::InternetGateway";
    private static final String EGRESS_ONLY_INTERNET_GATEWAY = "AWS::EC2::EgressOnlyInternetGateway";
    private static final String ROUTE_TABLE = "AWS::EC2::RouteTable";
    private static final String ROUTE = "AWS::EC2::Route";
    private static final String NAT_GATEWAY = "AWS::EC2::NatGateway";
    private static final String EIP = "AWS::EC2::EIP";
    private static final String PREFIX_LIST = "AWS::EC2::PrefixList";
    private static final String SUBNET_ROUTE_TABLE_ASSOCIATION = "AWS::EC2::SubnetRouteTableAssociation";
    private static final String VPC_CIDR_BLOCK = "AWS::EC2::VPCCidrBlock";
    private static final String ROUTE_ID_SEPARATOR = "|";
    /**
     * What an in-place update changed on a reused entity, recorded before the change so a stack
     * rollback can put it back: the prior tags (and the keys the update wrote), a subnet's prior IPv6
     * block, MapPublicIpOnLaunch and AssignIpv6AddressOnCreation, a route's prior target, a prefix
     * list's prior name, capacity and entries.
     * Internal, like the other {@code __Floci} attributes.
     */
    static final String IN_PLACE_PRIOR_ATTR = "__FlociEc2NetworkPrior";
    /** The tag keys the last deployment wrote: the ones an update may remove. */
    static final String TAG_KEYS_ATTR = "__FlociEc2NetworkTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2Service;

    @Inject
    public Ec2NetworkCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SUBNET, INTERNET_GATEWAY, EGRESS_ONLY_INTERNET_GATEWAY, ROUTE_TABLE, ROUTE, NAT_GATEWAY, EIP,
                PREFIX_LIST, SUBNET_ROUTE_TABLE_ASSOCIATION, VPC_CIDR_BLOCK);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(PREFIX_LIST, Set.of("Version"));
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(SUBNET, Set.of("Ipv6CidrBlocks"));
    }

    /** The registry schema lists it under {@code conditionalCreateOnlyProperties}; see {@link #changesOnlyBlock}. */
    @Override
    public Set<String> conditionallyReplacingProperties(String resourceType) {
        return SUBNET.equals(resourceType) ? Set.of("Ipv6CidrBlock") : Set.of();
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case SUBNET -> provisionSubnet(r, props, ctx);
            case INTERNET_GATEWAY -> provisionInternetGateway(r, props, ctx);
            case EGRESS_ONLY_INTERNET_GATEWAY -> provisionEgressOnlyInternetGateway(r, props, ctx);
            case ROUTE_TABLE -> provisionRouteTable(r, props, ctx);
            case ROUTE -> provisionRoute(r, props, ctx);
            case NAT_GATEWAY -> provisionNatGateway(r, props, ctx);
            case EIP -> provisionEip(r, props, ctx);
            case PREFIX_LIST -> provisionPrefixList(r, props, ctx);
            case SUBNET_ROUTE_TABLE_ASSOCIATION -> provisionSubnetRouteTableAssociation(r, props, ctx);
            case VPC_CIDR_BLOCK -> provisionVpcCidrBlock(r, props, ctx);
            default -> throw new IllegalStateException("Ec2NetworkCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record: the displaced entity was never touched.
     * A reused entity that an update changed in place (tags, a subnet's IPv6 block or launch flags, a
     * route's target, a prefix list's name, capacity or entries) is put back from the snapshot
     * taken before the change; the snapshot is removed only after the restore succeeds, so a
     * restore that throws keeps it for a ContinueUpdateRollback retry. Without either, the update
     * changed nothing about the entity.
     * A provision that fails mid-way restores its own snapshot before the failure propagates (see
     * {@link #guarded}), so the previous metadata the engine restores for that resource matches
     * the entity again.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
            return true;
        }
        undoInPlace(resource);
        return true;
    }

    private void restoreInPlace(StackResource resource, String snapshot) {
        ObjectNode prior;
        try {
            prior = (ObjectNode) MAPPER.readTree(snapshot);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable in-place snapshot on " + resource.getLogicalId(), e);
        }
        String region = JsonNodes.asText(prior.path("region"));
        String entityId = JsonNodes.asText(prior.path("entityId"));
        if (prior.has("tags")) {
            if (!prior.has("touched")) {
                // A snapshot written before the shared helper took over names the touched keys in two fields.
                ArrayNode touched = prior.putArray("touched");
                prior.get("tags").propertyNames().forEach(touched::add);
                prior.path("appliedKeys").forEach(touched::add);
            }
            Ec2Tags.restoreOwned(ec2Service, region, entityId, resource, TAG_KEYS_ATTR, prior);
        }
        if (prior.has("natSecondaries")) {
            JsonNode before = prior.get("natSecondaries");
            List<String> eips = new ArrayList<>();
            List<String> ips = new ArrayList<>();
            before.path("allocationIds").forEach(id -> eips.add(JsonNodes.asText(id)));
            before.path("privateIps").forEach(ip -> ips.add(JsonNodes.asText(ip)));
            ec2Service.updateNatGatewaySecondaryAddresses(region, entityId, eips, ips, null);
        }
        if (prior.has("ipv6CidrBlock")) {
            replaceIpv6Block(resource, region, entityId, text(prior, "ipv6CidrBlock"));
        }
        // After the block: a subnet without one cannot have AssignIpv6AddressOnCreation on.
        for (String flag : List.of("mapPublicIpOnLaunch", "assignIpv6AddressOnCreation")) {
            if (prior.has(flag)) {
                ec2Service.modifySubnetAttribute(region, entityId, flag, JsonNodes.asText(prior.get(flag)));
            }
        }
        if (prior.has("prefixList")) {
            // Putting the entries back is a modification like any other, so the list moves on to a
            // new version rather than returning to the old one, and Fn::GetAtt Version follows it.
            JsonNode before = prior.get("prefixList");
            List<PrefixListEntry> entries = new ArrayList<>();
            before.path("entries").forEach(entry -> entries.add(
                    new PrefixListEntry(JsonNodes.asText(entry.path("cidr")), JsonNodes.asText(entry.path("description"), null))));
            ManagedPrefixList current = ec2Service.describeManagedPrefixLists(region, List.of(entityId), Map.of())
                    .getFirst();
            ManagedPrefixList restored = modifyPrefixList(region, current, JsonNodes.asText(before.path("name")),
                    JsonNodes.asInt(before.path("maxEntries"), 0), EntryChanges.between(current.currentEntries(), entries));
            resource.getAttributes().put("Version", Long.toString(restored.getVersion()));
        }
        if (prior.has("route")) {
            ObjectNode target = (ObjectNode) prior.get("route");
            String routeTableId = JsonNodes.asText(target.path("routeTableId"));
            String cidr = text(target, "destinationCidrBlock");
            String ipv6 = text(target, "destinationIpv6CidrBlock");
            String prefixList = text(target, "destinationPrefixListId");
            String egressOnly = text(target, "egressOnlyInternetGatewayId");
            if (egressOnly != null) {
                CfnDeletes.safeDelete("route", routeTableId, () -> ec2Service.deleteRoute(region, routeTableId, cidr,
                        ipv6, prefixList), "InvalidRoute.NotFound");
                ec2Service.createRoute(region, routeTableId, cidr, ipv6, prefixList, null, null, egressOnly, null,
                        null, null, null);
            } else {
                ec2Service.replaceRoute(region, routeTableId, cidr, ipv6, prefixList,
                        text(target, "gatewayId"), text(target, "natGatewayId"), text(target, "vpcPeeringConnectionId"),
                        text(target, "instanceId"), text(target, "networkInterfaceId"), text(target, "transitGatewayId"),
                        false);
            }
        }
    }

    private static String text(ObjectNode node, String field) {
        return node.hasNonNull(field) ? JsonNodes.asText(node.get(field)) : null;
    }

    /** The snapshot for this resource, created on first use so the fields of several changes accumulate. */
    private static ObjectNode inPlacePrior(StackResource r, String entityId, ProvisionContext ctx) {
        String existing = r.getAttributes().get(IN_PLACE_PRIOR_ATTR);
        try {
            ObjectNode node = existing == null ? MAPPER.createObjectNode() : (ObjectNode) MAPPER.readTree(existing);
            node.put("region", ctx.region());
            node.put("entityId", entityId);
            return node;
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable in-place snapshot on " + r.getLogicalId(), e);
        }
    }

    private static void writeInPlacePrior(StackResource r, ObjectNode node) {
        r.getAttributes().put(IN_PLACE_PRIOR_ATTR, node.toString());
    }

    /** An EIP's Ref is its public IP, so its release needs the AllocationId recorded at create time. */
    @Override
    public void delete(StackResource resource, String region) {
        if (EIP.equals(resource.getResourceType()) && resource.getAttributes() != null
                && resource.getAttributes().get("AllocationId") != null) {
            String allocationId = resource.getAttributes().get("AllocationId");
            CfnDeletes.safeDelete("elastic IP", allocationId,
                    () -> ec2Service.releaseAddress(region, allocationId), "InvalidAllocationID.NotFound");
            return;
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            case SUBNET -> CfnDeletes.safeDelete("subnet", physicalId,
                    () -> ec2Service.deleteSubnet(region, physicalId), "InvalidSubnetID.NotFound");
            case INTERNET_GATEWAY -> CfnDeletes.safeDelete("internet gateway", physicalId,
                    () -> ec2Service.deleteInternetGateway(region, physicalId), "InvalidInternetGatewayID.NotFound");
            case EGRESS_ONLY_INTERNET_GATEWAY -> CfnDeletes.safeDelete("egress-only internet gateway", physicalId,
                    () -> ec2Service.deleteEgressOnlyInternetGateway(region, physicalId), "InvalidGatewayID.NotFound");
            case ROUTE_TABLE -> CfnDeletes.safeDelete("route table", physicalId,
                    () -> ec2Service.deleteRouteTable(region, physicalId), "InvalidRouteTableID.NotFound");
            case ROUTE -> deleteRoute(physicalId, region);
            case NAT_GATEWAY -> CfnDeletes.safeDelete("NAT gateway", physicalId,
                    () -> ec2Service.deleteNatGateway(region, physicalId), "NatGatewayNotFound");
            case EIP -> releaseByPublicIp(physicalId, region);
            case PREFIX_LIST -> CfnDeletes.safeDelete("prefix list", physicalId,
                    () -> ec2Service.deleteManagedPrefixList(region, physicalId), "InvalidPrefixListID.NotFound");
            case SUBNET_ROUTE_TABLE_ASSOCIATION -> CfnDeletes.safeDelete("route table association", physicalId,
                    () -> ec2Service.disassociateRouteTable(region, physicalId), "InvalidAssociationID.NotFound");
            // Answers an association that is already gone, or whose VPC is, as success.
            case VPC_CIDR_BLOCK -> ec2Service.disassociateVpcCidrBlock(region, physicalId);
            default -> { }
        }
    }

    /**
     * The route's id names its table and destination; a route created by the switch before this
     * provisioner existed carries a generated id with no separator and cannot be located, so it is
     * left alone rather than guessed at. A table that is already gone took its routes with it.
     */
    private void deleteRoute(String physicalId, String region) {
        int separator = physicalId.indexOf(ROUTE_ID_SEPARATOR);
        if (separator <= 0 || separator == physicalId.length() - 1) {
            return;
        }
        String routeTableId = physicalId.substring(0, separator);
        String destination = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("route", physicalId, () -> ec2Service.deleteRoute(region, routeTableId,
                        isIpv4Cidr(destination) ? destination : null,
                        isIpv6Cidr(destination) ? destination : null,
                        isPrefixList(destination) ? destination : null),
                "InvalidRoute.NotFound", "InvalidRouteTableID.NotFound");
    }

    /** Without the recorded AllocationId (a rollback of a failed create, for instance), the address is looked up by IP. */
    private void releaseByPublicIp(String publicIp, String region) {
        ec2Service.describeAddresses(region, List.of(), Map.of("public-ip", List.of(publicIp))).stream()
                .findFirst()
                .ifPresent(address -> CfnDeletes.safeDelete("elastic IP", address.getAllocationId(),
                        () -> ec2Service.releaseAddress(region, address.getAllocationId()), "InvalidAllocationID.NotFound"));
    }

    /**
     * Reconciles the template's {@code Tags} onto an entity: the keys the stack wrote and the
     * template no longer declares are removed, the declared ones written. A tag added outside the
     * stack stays, as AWS keeps it. A template without a Tags property clears the stack's keys when
     * the previous template declared Tags, and leaves whatever the entity carries when no template
     * ever did.
     */
    private void applyTags(StackResource r, boolean reused, String resourceId, JsonNode props, ProvisionContext ctx) {
        boolean declared = props != null && props.has("Tags");
        if (!declared && !ctx.changes(r.getResourceType(), props).dropped().contains("Tags")) {
            return;
        }
        Map<String, String> desired = ctx.resolveTags(props, "Tags");
        Set<String> owned = reused && ctx.isUpdate() ? Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx) : Set.of();
        // An entity this provision created carries no user tag yet, so only a reused one is read.
        Map<String, String> current = reused ? Ec2Tags.current(ec2Service, ctx.region(), resourceId) : Map.of();
        if (reused && ctx.isUpdate() && Ec2Tags.changesOwned(owned, desired, current)) {
            ObjectNode prior = inPlacePrior(r, resourceId, ctx);
            Ec2Tags.snapshotOwned(prior, owned, desired, current, r.getAttributes().get(TAG_KEYS_ATTR));
            writeInPlacePrior(r, prior);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desired);
        Ec2Tags.reconcileOwned(ec2Service, ctx.region(), resourceId, owned, desired, current);
    }

    private static List<Tag> tagList(JsonNode props, ProvisionContext ctx) {
        return toTagList(ctx.resolveTags(props, "Tags"));
    }

    private static List<Tag> toTagList(Map<String, String> tags) {
        List<Tag> out = new ArrayList<>();
        tags.forEach((key, value) -> out.add(new Tag(key, value)));
        return out;
    }

    private Subnet findSubnet(String subnetId, String region) {
        return CfnLookups.findOrNull("subnet", subnetId,
                () -> ec2Service.describeSubnets(region, List.of(subnetId), Map.of()).stream()
                        .findFirst().orElse(null),
                "InvalidSubnetID.NotFound");
    }

    private InternetGateway findInternetGateway(String igwId, String region) {
        return CfnLookups.findOrNull("internet gateway", igwId,
                () -> ec2Service.describeInternetGateways(region, List.of(igwId), Map.of()).stream()
                        .findFirst().orElse(null),
                "InvalidInternetGatewayID.NotFound");
    }

    /** EC2 answers an unknown egress-only gateway id with an empty set, not an error. */
    private EgressOnlyInternetGateway findEgressOnlyInternetGateway(String eigwId, String region) {
        return ec2Service.describeEgressOnlyInternetGateways(region, List.of(eigwId), Map.of()).stream()
                .findFirst().orElse(null);
    }

    private RouteTable findRouteTable(String routeTableId, String region) {
        return CfnLookups.findOrNull("route table", routeTableId,
                () -> ec2Service.describeRouteTables(region, List.of(routeTableId), Map.of()).stream()
                        .findFirst().orElse(null),
                "InvalidRouteTableID.NotFound");
    }

    private RouteTableAssociation findAssociation(String associationId, String region) {
        return ec2Service.describeRouteTables(region, List.of(),
                        Map.of("association.route-table-association-id", List.of(associationId))).stream()
                .flatMap(rt -> rt.getAssociations().stream())
                .filter(a -> associationId.equals(a.getRouteTableAssociationId()))
                .findFirst().orElse(null);
    }

    private NatGateway findNatGateway(String natGatewayId, String region) {
        return CfnLookups.findOrNull("NAT gateway", natGatewayId,
                () -> ec2Service.describeNatGateways(region, List.of(natGatewayId), Map.of()).stream()
                        .filter(nat -> !"deleted".equals(nat.getState()))
                        .findFirst().orElse(null),
                "NatGatewayNotFound");
    }

    /** Whether the gateway's primary address is {@code privateIpAddress}, both in canonical form. */
    private static boolean holdsPrivateIp(NatGateway nat, String privateIpAddress) {
        return nat.getNatGatewayAddresses().stream()
                .filter(NatGatewayAddress::isPrimary)
                .map(NatGatewayAddress::getPrivateIp)
                .filter(Objects::nonNull)
                .anyMatch(ip -> CidrCanonicalizer.sameBlock(ip + "/32", privateIpAddress + "/32"));
    }

    /**
     * Whether the gateway's secondary addresses are the ones the template asks for: the same
     * Elastic IPs in order, each listed private address at its position, and as many in all.
     */
    private static boolean holdsSecondaries(NatGateway nat, List<String> allocationIds, List<String> privateIps,
                                            int count) {
        List<NatGatewayAddress> secondaries = nat.getNatGatewayAddresses().stream()
                .filter(a -> !a.isPrimary())
                .toList();
        if (secondaries.size() != Math.max(allocationIds.size(), privateIps.size()) + count
                || !secondaries.stream().map(NatGatewayAddress::getAllocationId).filter(Objects::nonNull).toList()
                        .equals(allocationIds)) {
            return false;
        }
        for (int i = 0; i < privateIps.size(); i++) {
            String held = secondaries.get(i).getPrivateIp();
            if (held == null || !CidrCanonicalizer.sameBlock(held + "/32", privateIps.get(i) + "/32")) {
                return false;
            }
        }
        return true;
    }

    /**
     * The gateway's secondary addresses as the request that sets them back: the Elastic IPs in
     * order (they come first, see {@link Ec2Service#createNatGateway}) and every private address.
     */
    private static ObjectNode natSecondaries(NatGateway nat) {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode eips = node.putArray("allocationIds");
        ArrayNode ips = node.putArray("privateIps");
        nat.getNatGatewayAddresses().stream().filter(a -> !a.isPrimary()).forEach(a -> {
            if (a.getAllocationId() != null) {
                eips.add(a.getAllocationId());
            }
            ips.add(a.getPrivateIp());
        });
        return node;
    }

    private ManagedPrefixList findPrefixList(String prefixListId, String region) {
        return CfnLookups.findOrNull("prefix list", prefixListId,
                () -> ec2Service.describeManagedPrefixLists(region, List.of(prefixListId), Map.of()).stream()
                        .findFirst().orElse(null),
                "InvalidPrefixListID.NotFound");
    }

    private Address findAddress(String allocationId, String publicIp, String region) {
        List<Address> matches = allocationId != null
                ? ec2Service.describeAddresses(region, List.of(allocationId), Map.of())
                : ec2Service.describeAddresses(region, List.of(), Map.of("public-ip", List.of(publicIp)));
        return matches.stream().findFirst().orElse(null);
    }

    private Route findRoute(String routeTableId, String destination, String region) {
        RouteTable table = findRouteTable(routeTableId, region);
        return table == null ? null : table.getRoutes().stream()
                .filter(route -> destination.equals(routeDestination(route)))
                .findFirst().orElse(null);
    }

    private static String routeDestination(Route route) {
        if (route.getDestinationCidrBlock() != null) {
            return route.getDestinationCidrBlock();
        }
        if (route.getDestinationIpv6CidrBlock() != null) {
            return route.getDestinationIpv6CidrBlock();
        }
        return route.getDestinationPrefixListId();
    }

    /** The schema's required properties fail the resource with the repo's ValidationError wording, not a null into the service. */
    private static void require(String type, String property, String value) {
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", type + " requires " + property, 400);
        }
    }

    private static boolean isPrefixList(String destination) {
        return destination.startsWith("pl-");
    }

    private static boolean isIpv6Cidr(String destination) {
        return destination.contains(":");
    }

    private static boolean isIpv4Cidr(String destination) {
        return !isPrefixList(destination) && !isIpv6Cidr(destination);
    }

    private void provisionSubnet(StackResource r, JsonNode props, ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        String cidr = ctx.resolveOptional(props, "CidrBlock");
        String az = ctx.resolveOptional(props, "AvailabilityZone");
        String azId = ctx.resolveOptional(props, "AvailabilityZoneId");
        String ipv6Cidr = ctx.resolveOptionalWritten(props, "Ipv6CidrBlock");
        String mapPublicIpOnLaunch = ctx.resolveOptional(props, "MapPublicIpOnLaunch");
        String assignIpv6AddressOnCreation = ctx.resolveOptional(props, "AssignIpv6AddressOnCreation");
        require(SUBNET, "VpcId", vpcId);
        // VpcId, CidrBlock, AvailabilityZone and AvailabilityZoneId are createOnly: unchanged, the subnet
        // is kept and the other properties are applied in place; changed, a new subnet replaces it.
        Subnet existing = ctx.isUpdate() ? findSubnet(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && Objects.equals(vpcId, existing.getVpcId())
                // Both sides canonical: a subnet saved before canonicalization may still hold host bits.
                && CidrCanonicalizer.sameBlock(cidr, existing.getCidrBlock())
                && (az == null || az.equals(existing.getAvailabilityZone()))
                && (azId == null || azId.isBlank() || azId.equals(existing.getAvailabilityZoneId()))
                && !changesOnlyBlock(existing, ipv6Cidr);
        Subnet subnet = reuse ? existing : ec2Service.createSubnet(ctx.region(), vpcId, cidr, az, azId, ipv6Cidr);
        r.setPhysicalId(subnet.getSubnetId());
        r.getAttributes().put("SubnetId", subnet.getSubnetId());
        r.getAttributes().put("VpcId", subnet.getVpcId());
        r.getAttributes().put("AvailabilityZone", subnet.getAvailabilityZone());
        r.getAttributes().put("AvailabilityZoneId", subnet.getAvailabilityZoneId());
        r.getAttributes().put("Ipv6CidrBlocks", Objects.requireNonNullElse(ipv6Block(subnet), ""));
        CfnRollback.guarded(r, ctx, !reuse, () -> ec2Service.deleteSubnet(ctx.region(), subnet.getSubnetId()),
                () -> undoInPlace(r), () -> {
            applyTags(r, reuse, subnet.getSubnetId(), props, ctx);
            if (reuse) {
                applyIpv6Block(r, existing, ipv6Cidr, props, ctx);
            }
            applySubnetFlag(r, subnet, reuse, "MapPublicIpOnLaunch", mapPublicIpOnLaunch,
                    subnet.isMapPublicIpOnLaunch(), props, ctx);
            applySubnetFlag(r, subnet, reuse, "AssignIpv6AddressOnCreation", assignIpv6AddressOnCreation,
                    subnet.isAssignIpv6AddressOnCreation(), props, ctx);
        });
    }

    /** Whether the update takes the only block of an IPv6-only subnet, which has to have one, so it is replaced. */
    private static boolean changesOnlyBlock(Subnet existing, String ipv6Cidr) {
        String held = ipv6Block(existing);
        return existing.getCidrBlock() == null && held != null && !CidrCanonicalizer.sameBlock(ipv6Cidr, held);
    }

    /** The subnet's IPv6 block, of which it holds one at most, or null. */
    private static String ipv6Block(Subnet subnet) {
        return subnet.getIpv6CidrBlockAssociationSet().stream()
                .map(VpcIpv6CidrBlockAssociation::getIpv6CidrBlock).findFirst().orElse(null);
    }

    /** Gives a kept subnet the template's IPv6 block. One the previous template declared and this one drops goes. */
    private void applyIpv6Block(StackResource r, Subnet existing, String desired, JsonNode props, ProvisionContext ctx) {
        String held = ipv6Block(existing);
        // Fn::Cidr writes a block without the :: that EC2 stores.
        if (CidrCanonicalizer.sameBlock(desired, held)
                || desired == null && !ctx.changes(SUBNET, props).dropped().contains("Ipv6CidrBlock")) {
            return;
        }
        ObjectNode prior = inPlacePrior(r, existing.getSubnetId(), ctx);
        prior.put("ipv6CidrBlock", held);
        writeInPlacePrior(r, prior);
        replaceIpv6Block(r, ctx.region(), existing.getSubnetId(), desired);
    }

    private void replaceIpv6Block(StackResource r, String region, String subnetId, String ipv6Cidr) {
        Subnet changed = ec2Service.replaceSubnetIpv6CidrBlock(region, subnetId, ipv6Cidr);
        r.getAttributes().put("Ipv6CidrBlocks", Objects.requireNonNullElse(ipv6Block(changed), ""));
    }

    /** Applies a launch flag of the subnet. One the previous template declared and this one drops goes back to false. */
    private void applySubnetFlag(StackResource r, Subnet subnet, boolean reuse, String property, String value,
                                 boolean current, JsonNode props, ProvisionContext ctx) {
        String desired = value == null && reuse && ctx.changes(SUBNET, props).dropped().contains(property) ? "false" : value;
        if (desired == null) {
            return;
        }
        String attribute = Character.toLowerCase(property.charAt(0)) + property.substring(1);
        if (reuse && ctx.isUpdate() && current != Boolean.parseBoolean(desired)) {
            ObjectNode prior = inPlacePrior(r, subnet.getSubnetId(), ctx);
            prior.put(attribute, String.valueOf(current));
            writeInPlacePrior(r, prior);
        }
        ec2Service.modifySubnetAttribute(ctx.region(), subnet.getSubnetId(), attribute, desired);
    }

    /**
     * The in-place undo handed to {@link CfnRollback#guarded}: puts a reused entity back from its
     * snapshot and spends it, leaving it in place when the restore fails so the next rollback can
     * retry.
     */
    private void undoInPlace(StackResource r) {
        String snapshot = r.getAttributes().get(IN_PLACE_PRIOR_ATTR);
        if (snapshot != null) {
            restoreInPlace(r, snapshot);
            r.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        }
    }

    private void provisionInternetGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        InternetGateway existing = ctx.isUpdate() ? findInternetGateway(ctx.priorPhysicalId(), ctx.region()) : null;
        InternetGateway igw = existing != null ? existing : ec2Service.createInternetGateway(ctx.region());
        r.setPhysicalId(igw.getInternetGatewayId());
        r.getAttributes().put("InternetGatewayId", igw.getInternetGatewayId());
        CfnRollback.guarded(r, ctx, existing == null,
                () -> ec2Service.deleteInternetGateway(ctx.region(), igw.getInternetGatewayId()), () -> undoInPlace(r),
                () -> applyTags(r, existing != null, igw.getInternetGatewayId(), props, ctx));
    }

    private void provisionEgressOnlyInternetGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        require(EGRESS_ONLY_INTERNET_GATEWAY, "VpcId", vpcId);
        // VpcId is createOnly, and the gateway is created attached: one in the same VPC is kept, one in another
        // VPC is replaced.
        EgressOnlyInternetGateway existing = ctx.isUpdate()
                ? findEgressOnlyInternetGateway(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && existing.getAttachments().stream()
                .anyMatch(attachment -> vpcId.equals(attachment.getVpcId()));
        EgressOnlyInternetGateway eigw = reuse ? existing
                : ec2Service.createEgressOnlyInternetGateway(ctx.region(), vpcId, null, List.of());
        String eigwId = eigw.getEgressOnlyInternetGatewayId();
        r.setPhysicalId(eigwId);
        r.getAttributes().put("Id", eigwId);
        CfnRollback.guarded(r, ctx, !reuse, () -> ec2Service.deleteEgressOnlyInternetGateway(ctx.region(), eigwId),
                () -> undoInPlace(r),
                () -> applyTags(r, reuse, eigwId, props, ctx));
    }

    private void provisionRouteTable(StackResource r, JsonNode props, ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        require(ROUTE_TABLE, "VpcId", vpcId);
        // VpcId is createOnly: a table in the same VPC is kept, one in another VPC is replaced.
        RouteTable existing = ctx.isUpdate() ? findRouteTable(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && Objects.equals(vpcId, existing.getVpcId());
        RouteTable rt = reuse ? existing : ec2Service.createRouteTable(ctx.region(), vpcId);
        r.setPhysicalId(rt.getRouteTableId());
        r.getAttributes().put("RouteTableId", rt.getRouteTableId());
        CfnRollback.guarded(r, ctx, !reuse, () -> ec2Service.deleteRouteTable(ctx.region(), rt.getRouteTableId()),
                () -> undoInPlace(r),
                () -> applyTags(r, reuse, rt.getRouteTableId(), props, ctx));
    }

    private void provisionSubnetRouteTableAssociation(StackResource r, JsonNode props, ProvisionContext ctx) {
        String routeTableId = ctx.resolveOptional(props, "RouteTableId");
        String subnetId = ctx.resolveOptional(props, "SubnetId");
        require(SUBNET_ROUTE_TABLE_ASSOCIATION, "RouteTableId", routeTableId);
        require(SUBNET_ROUTE_TABLE_ASSOCIATION, "SubnetId", subnetId);
        // Both properties are createOnly: the same pair keeps the association, anything else is a
        // new association and the prior one is removed once the update commits.
        RouteTableAssociation existing = ctx.isUpdate() ? findAssociation(ctx.priorPhysicalId(), ctx.region()) : null;
        RouteTableAssociation assoc = existing != null && Objects.equals(routeTableId, existing.getRouteTableId())
                && Objects.equals(subnetId, existing.getSubnetId())
                ? existing : ec2Service.associateRouteTable(ctx.region(), routeTableId, subnetId);
        r.setPhysicalId(assoc.getRouteTableAssociationId());
        r.getAttributes().put("Id", assoc.getRouteTableAssociationId());
    }

    /**
     * Associates the block as {@code AssociateVpcCidrBlock} does, with its checks. Every property is createOnly: an
     * unchanged resource keeps its association, a changed one is a new association and the prior one is removed once
     * the update commits.
     */
    private void provisionVpcCidrBlock(StackResource r, JsonNode props, ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        String cidrBlock = ctx.resolveOptionalWritten(props, "CidrBlock");
        boolean amazonProvidedIpv6 = Boolean.parseBoolean(ctx.resolveOptional(props, "AmazonProvidedIpv6CidrBlock"));
        require(VPC_CIDR_BLOCK, "VpcId", vpcId);
        boolean reuse = ctx.isUpdate() && !ctx.changes(VPC_CIDR_BLOCK, props).requiresReplacement()
                && holdsCidrBlockAssociation(vpcId, ctx.priorPhysicalId(), ctx.region());
        String associationId;
        if (reuse) {
            associationId = ctx.priorPhysicalId();
        } else if (amazonProvidedIpv6) {
            associationId = ec2Service.associateAmazonProvidedIpv6CidrBlock(ctx.region(), vpcId).getAssociationId();
        } else {
            associationId = ec2Service.associateVpcCidrBlock(ctx.region(), vpcId, cidrBlock).getAssociationId();
        }
        r.setPhysicalId(associationId);
        r.getAttributes().put("Id", associationId);
        if (amazonProvidedIpv6) {
            r.getAttributes().put("IpSource", "amazon");
            r.getAttributes().put("Ipv6AddressAttribute", "public");
        } else {
            r.getAttributes().remove("IpSource");
            r.getAttributes().remove("Ipv6AddressAttribute");
        }
    }

    private boolean holdsCidrBlockAssociation(String vpcId, String associationId, String region) {
        return ec2Service.describeVpcs(region, List.of(vpcId), Map.of()).stream()
                .flatMap(vpc -> Stream.concat(
                        vpc.getCidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::getAssociationId),
                        vpc.getIpv6CidrBlockAssociationSet().stream().map(VpcIpv6CidrBlockAssociation::getAssociationId)))
                .anyMatch(associationId::equals);
    }

    private void provisionRoute(StackResource r, JsonNode props, ProvisionContext ctx) {
        String routeTableId = ctx.resolveOptional(props, "RouteTableId");
        String destinationCidr = ctx.resolveOptional(props, "DestinationCidrBlock");
        String destinationIpv6Cidr = ctx.resolveOptional(props, "DestinationIpv6CidrBlock");
        String destinationPrefixListId = ctx.resolveOptional(props, "DestinationPrefixListId");
        String gatewayId = ctx.resolveOptional(props, "GatewayId");
        String natGatewayId = ctx.resolveOptional(props, "NatGatewayId");
        String egressOnlyInternetGatewayId = ctx.resolveOptional(props, "EgressOnlyInternetGatewayId");
        String vpcPeeringConnectionId = ctx.resolveOptional(props, "VpcPeeringConnectionId");
        String instanceId = ctx.resolveOptional(props, "InstanceId");
        String networkInterfaceId = ctx.resolveOptional(props, "NetworkInterfaceId");
        String transitGatewayId = ctx.resolveOptional(props, "TransitGatewayId");
        require(ROUTE, "RouteTableId", routeTableId);
        long destinations = Stream.of(destinationCidr, destinationIpv6Cidr, destinationPrefixListId)
                .filter(value -> value != null && !value.isBlank()).count();
        if (destinations != 1) {
            throw new AwsException("ValidationError", ROUTE + " requires exactly one of DestinationCidrBlock,"
                    + " DestinationIpv6CidrBlock or DestinationPrefixListId", 400);
        }
        // The registry primary identifier is RouteTableId|CidrBlock, which is also what Ref returns
        // on AWS, and the only id a later delete can act on. CidrBlock is the schema's read-only
        // attribute: the destination the route was created with, whichever property carried it.
        // Ec2Service stores an IPv4 destination in canonical form (10.0.0.18/24 is 10.0.0.0/24), so
        // the id, the attribute and the reuse check use that form too, or an unchanged update
        // would miss its own route and try to create it again.
        String canonicalCidr = destinationCidr == null ? null
                : CidrCanonicalizer.canonicalize(destinationCidr).orElse(destinationCidr);
        String destination = canonicalCidr != null ? canonicalCidr
                : destinationIpv6Cidr != null ? destinationIpv6Cidr : destinationPrefixListId;
        String physicalId = routeTableId + ROUTE_ID_SEPARATOR + destination;
        Supplier<Void> create = () -> {
            ec2Service.createRoute(ctx.region(), routeTableId, destinationCidr, destinationIpv6Cidr,
                    destinationPrefixListId, gatewayId, natGatewayId, egressOnlyInternetGatewayId,
                    vpcPeeringConnectionId, instanceId, networkInterfaceId, transitGatewayId);
            return null;
        };
        // The table and destination are createOnly: the same pair changes the target in place,
        // another pair is a new route and the prior one goes once the update commits.
        Route current = ctx.isUpdate() && physicalId.equals(ctx.priorPhysicalId())
                ? findRoute(routeTableId, destination, ctx.region()) : null;
        if (current != null) {
            ObjectNode prior = inPlacePrior(r, physicalId, ctx);
            ObjectNode target = prior.putObject("route");
            target.put("routeTableId", routeTableId);
            target.put("destinationCidrBlock", current.getDestinationCidrBlock());
            target.put("destinationIpv6CidrBlock", current.getDestinationIpv6CidrBlock());
            target.put("destinationPrefixListId", current.getDestinationPrefixListId());
            target.put("gatewayId", current.getGatewayId());
            target.put("natGatewayId", current.getNatGatewayId());
            target.put("egressOnlyInternetGatewayId", current.getEgressOnlyInternetGatewayId());
            target.put("vpcPeeringConnectionId", current.getVpcPeeringConnectionId());
            target.put("instanceId", current.getInstanceId());
            target.put("networkInterfaceId", current.getNetworkInterfaceId());
            target.put("transitGatewayId", current.getTransitGatewayId());
            writeInPlacePrior(r, prior);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
                if (egressOnlyInternetGatewayId != null) {
                    // ReplaceRoute has no egress-only target; re-creating the route is the same outcome. The targets
                    // are checked first, as CreateRoute checks them, so a refused combination leaves the route.
                    Ec2Service.requireOneTarget(gatewayId, natGatewayId, egressOnlyInternetGatewayId,
                            vpcPeeringConnectionId, instanceId, networkInterfaceId, transitGatewayId);
                    ec2Service.deleteRoute(ctx.region(), routeTableId, destinationCidr, destinationIpv6Cidr, destinationPrefixListId);
                    create.get();
                } else {
                    ec2Service.replaceRoute(ctx.region(), routeTableId, destinationCidr, destinationIpv6Cidr,
                            destinationPrefixListId, gatewayId, natGatewayId, vpcPeeringConnectionId, instanceId,
                            networkInterfaceId, transitGatewayId, false);
                }
            });
        } else {
            create.get();
        }
        r.setPhysicalId(physicalId);
        if (destination != null) {
            r.getAttributes().put("CidrBlock", destination);
        }
    }

    private void provisionNatGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (Ec2Service.isRegionalNatGateway(ctx.resolveOptional(props, "AvailabilityMode"))) {
            provisionRegionalNatGateway(r, props, ctx);
            return;
        }
        List<String> secondaryAllocationIds = ctx.resolveStringList(props, "SecondaryAllocationIds");
        List<String> secondaryPrivateIps = ctx.resolveStringList(props, "SecondaryPrivateIpAddresses");
        String secondaryCount = ctx.resolveOptional(props, "SecondaryPrivateIpAddressCount");
        String subnetId = ctx.resolveOptional(props, "SubnetId");
        String allocationId = ctx.resolveOptional(props, "AllocationId");
        String privateIpAddress = ctx.resolveOrDefault(props, "PrivateIpAddress", null);
        require(NAT_GATEWAY, "SubnetId", subnetId);
        // ConnectivityType defaults to public in the schema; a public gateway needs an EIP, a
        // private one must not have one, as AWS validates.
        String connectivityType = ctx.resolveOptional(props, "ConnectivityType");
        connectivityType = connectivityType == null || connectivityType.isBlank() ? "public" : connectivityType.toLowerCase();
        if ("public".equals(connectivityType) && (allocationId == null || allocationId.isBlank())) {
            throw new AwsException("ValidationError", "AWS::EC2::NatGateway requires AllocationId for a public gateway", 400);
        }
        if ("private".equals(connectivityType) && allocationId != null && !allocationId.isBlank()) {
            throw new AwsException("ValidationError", "AWS::EC2::NatGateway with ConnectivityType private cannot have an AllocationId", 400);
        }
        // SubnetId, AllocationId, ConnectivityType and PrivateIpAddress are createOnly: the same
        // values keep the gateway, a change replaces it. With no PrivateIpAddress the gateway keeps
        // the address it was given. The Secondary* properties are not createOnly: the gateway is
        // kept and its secondary addresses are changed in place, when the stack manages them.
        NatGateway existing = ctx.isUpdate() ? findNatGateway(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && Objects.equals(subnetId, existing.getSubnetId())
                && Objects.equals(allocationId, existing.getAllocationId())
                && connectivityType.equalsIgnoreCase(existing.getConnectivityType() == null ? "public" : existing.getConnectivityType())
                && (privateIpAddress == null || holdsPrivateIp(existing, privateIpAddress));
        NatGateway nat = reuse ? existing
                : ec2Service.createNatGateway(ctx.region(), subnetId, allocationId, connectivityType, privateIpAddress,
                        secondaryAllocationIds, secondaryPrivateIps, secondaryCount, tagList(props, ctx));
        if ("failed".equals(nat.getState())) {
            // The resource fails and its failed gateway is not left behind.
            ec2Service.deleteNatGateway(ctx.region(), nat.getNatGatewayId());
            throw new AwsException(nat.getFailureCode(), nat.getFailureMessage(), 400);
        }
        if (!reuse) {
            // A new gateway takes its tags at creation, so its record starts here; a replacement
            // must not inherit the keys recorded for the gateway it displaces.
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, ctx.resolveTags(props, "Tags"));
        }
        NatGateway[] current = {nat};
        int secondaryCountValue = Ec2Service.secondaryPrivateIpCount(secondaryCount, "private".equals(connectivityType));
        // The three properties are one address set: declaring any of them, now or before,
        // puts all three under the stack.
        boolean managesSecondaries = Stream.of("SecondaryAllocationIds", "SecondaryPrivateIpAddresses",
                        "SecondaryPrivateIpAddressCount")
                .anyMatch(name -> (props != null && props.hasNonNull(name)) || ctx.previouslyDeclared(name));
        if (reuse) {
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
                if (managesSecondaries && !holdsSecondaries(existing, secondaryAllocationIds, secondaryPrivateIps, secondaryCountValue)) {
                    ObjectNode prior = inPlacePrior(r, existing.getNatGatewayId(), ctx);
                    if (!prior.has("natSecondaries")) {
                        prior.set("natSecondaries", natSecondaries(existing));
                        writeInPlacePrior(r, prior);
                    }
                    current[0] = ec2Service.updateNatGatewaySecondaryAddresses(ctx.region(), existing.getNatGatewayId(),
                            secondaryAllocationIds, secondaryPrivateIps, secondaryCount);
                }
                applyTags(r, true, nat.getNatGatewayId(), props, ctx);
            });
        }
        r.setPhysicalId(nat.getNatGatewayId());
        clearNatGatewayAttributes(r);
        r.getAttributes().put("NatGatewayId", nat.getNatGatewayId());
        nat.getNatGatewayAddresses().stream()
                .filter(NatGatewayAddress::isPrimary)
                .map(NatGatewayAddress::getNetworkInterfaceId)
                .filter(Objects::nonNull)
                .findFirst()
                .ifPresent(eniId -> r.getAttributes().put("EniId", eniId));
        // The gateway holds its subnet and Elastic IP until it is deleted; an EIP's physical id is
        // its public IP.
        if (nat.getSubnetId() != null) {
            r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "SubnetId", nat.getSubnetId());
        }
        // Each secondary Elastic IP is held as the primary one is.
        List<String> secondaryPublicIps = current[0].getNatGatewayAddresses().stream()
                .filter(a -> !a.isPrimary() && a.getPublicIp() != null)
                .map(NatGatewayAddress::getPublicIp)
                .toList();
        for (int i = 0; i < secondaryPublicIps.size(); i++) {
            r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp." + i, secondaryPublicIps.get(i));
        }
        Address eip = allocationId == null || allocationId.isBlank() ? null : findAddress(allocationId, null, ctx.region());
        if (eip != null && eip.getPublicIp() != null) {
            r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "PublicIp", eip.getPublicIp());
        }
    }

    /** Drops what an earlier provision recorded, so a gateway replaced by one of the other mode leaves nothing. */
    private static void clearNatGatewayAttributes(StackResource r) {
        List.of("EniId", "RouteTableId", "AutoProvisionZones", "AutoScalingIps").forEach(r.getAttributes()::remove);
        for (String used : List.of("SubnetId", "PublicIp", "SecondaryPublicIp.", "VpcId", "ZonePublicIp.")) {
            r.getAttributes().keySet().removeIf(k -> k.startsWith(CfnRollback.USES_ATTR_PREFIX + used));
        }
    }

    /**
     * A regional gateway: AvailabilityMode and VpcId are createOnly, so a change to either replaces it.
     * AvailabilityZoneAddresses is not, but the EC2 calls that change it in place are not emulated, so an update
     * that changes it fails rather than leaving the gateway on its old addresses.
     */
    private void provisionRegionalNatGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        Ec2Service.requireRegionalNatGatewayRequest(ctx.resolveOptional(props, "ConnectivityType"),
                ctx.resolveOptional(props, "SubnetId"), ctx.resolveOptional(props, "AllocationId"),
                ctx.resolveOptional(props, "PrivateIpAddress"),
                ctx.resolveOptional(props, "SecondaryPrivateIpAddressCount"),
                ctx.resolveStringList(props, "SecondaryAllocationIds"),
                ctx.resolveStringList(props, "SecondaryPrivateIpAddresses"));
        String vpcId = ctx.resolveOptional(props, "VpcId");
        require(NAT_GATEWAY, "VpcId", vpcId);
        List<NatGatewayZoneAddress> zoneAddresses = zoneAddresses(props, ctx);
        NatGateway existing = ctx.isUpdate() ? findNatGateway(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && "regional".equals(existing.getAvailabilityMode())
                && vpcId.equals(existing.getVpcId());
        if (reuse && !holdsZoneAddresses(ctx.region(), existing, zoneAddresses)) {
            throw new AwsException("UnsupportedOperation", "Changing the AvailabilityZoneAddresses of a regional NAT "
                    + "gateway in place is not supported.", 400);
        }
        NatGateway nat = reuse ? existing
                : ec2Service.createRegionalNatGateway(ctx.region(), vpcId, zoneAddresses, tagList(props, ctx), null, false);
        if ("failed".equals(nat.getState())) {
            ec2Service.deleteNatGateway(ctx.region(), nat.getNatGatewayId());
            throw new AwsException(nat.getFailureCode(), nat.getFailureMessage(), 400);
        }
        if (reuse) {
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r),
                    () -> applyTags(r, true, nat.getNatGatewayId(), props, ctx));
        } else {
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, ctx.resolveTags(props, "Tags"));
        }
        r.setPhysicalId(nat.getNatGatewayId());
        clearNatGatewayAttributes(r);
        String automatic = nat.isAutoProvisionZones() ? "enabled" : "disabled";
        r.getAttributes().put("NatGatewayId", nat.getNatGatewayId());
        r.getAttributes().put("RouteTableId", nat.getRouteTableId());
        r.getAttributes().put("AutoProvisionZones", automatic);
        r.getAttributes().put("AutoScalingIps", automatic);
        r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "VpcId", vpcId);
        if (!nat.isAutoProvisionZones()) {
            // An EIP's physical id is its public IP; an automatic gateway's are its own.
            int i = 0;
            for (NatGatewayAddress address : nat.getNatGatewayAddresses()) {
                r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "ZonePublicIp." + i++, address.getPublicIp());
            }
        }
    }

    private static List<NatGatewayZoneAddress> zoneAddresses(JsonNode props, ProvisionContext ctx) {
        JsonNode rows = props.has("AvailabilityZoneAddresses")
                ? ctx.engine().resolveNodeOmittingNoValue(props.get("AvailabilityZoneAddresses")) : null;
        if (rows == null || rows.isNull() || rows.isMissingNode()) {
            return List.of();
        }
        if (!rows.isArray()) {
            throw new AwsException("ValidationError", NAT_GATEWAY + " AvailabilityZoneAddresses must be a list", 400);
        }
        List<NatGatewayZoneAddress> zones = new ArrayList<>();
        for (JsonNode row : rows) {
            List<String> allocationIds = new ArrayList<>();
            row.path("AllocationIds").forEach(id -> allocationIds.add(id.asText()));
            zones.add(new NatGatewayZoneAddress(JsonNodes.asText(row.path("AvailabilityZone"), null),
                    JsonNodes.asText(row.path("AvailabilityZoneId"), null), allocationIds));
        }
        return zones;
    }

    /** Whether the gateway already has the Elastic IPs the template lists for each zone, or neither lists any. */
    private static boolean holdsZoneAddresses(String region, NatGateway nat,
                                              List<NatGatewayZoneAddress> zoneAddresses) {
        if (nat.isAutoProvisionZones() || zoneAddresses.isEmpty()) {
            return nat.isAutoProvisionZones() && zoneAddresses.isEmpty();
        }
        Map<String, Set<String>> held = new HashMap<>();
        nat.getNatGatewayAddresses().forEach(address -> held
                .computeIfAbsent(address.getAvailabilityZone(), zone -> new HashSet<>()).add(address.getAllocationId()));
        Map<String, Set<String>> listed = new HashMap<>();
        Ec2Service.natGatewayZones(region, zoneAddresses)
                .forEach((zone, allocationIds) -> listed.put(zone, new HashSet<>(allocationIds)));
        return held.equals(listed);
    }

    private void provisionEip(StackResource r, JsonNode props, ProvisionContext ctx) {
        // Nothing about an EIP that Floci emulates is mutable or create-only in a way a template can
        // change, so an address that is still allocated is simply kept.
        Address existing = ctx.isUpdate() ? findAddress(r.getAttributes().get("AllocationId"), ctx.priorPhysicalId(), ctx.region()) : null;
        Address addr = existing != null ? existing : ec2Service.allocateAddress(ctx.region());
        // Ref on AWS::EC2::EIP returns the public IP; AllocationId is exposed via Fn::GetAtt.
        r.setPhysicalId(addr.getPublicIp());
        r.getAttributes().put("AllocationId", addr.getAllocationId());
        r.getAttributes().put("PublicIp", addr.getPublicIp());
        CfnRollback.guarded(r, ctx, existing == null,
                () -> ec2Service.releaseAddress(ctx.region(), addr.getAllocationId()), () -> undoInPlace(r),
                () -> applyTags(r, existing != null, addr.getAllocationId(), props, ctx));
    }

    /**
     * A customer-managed prefix list. Its schema has no create-only property, so an update changes
     * the list it already has in place, and only a list gone out of band is created anew. MaxEntries
     * is required to create a list; an update that leaves it out keeps the list's capacity.
     */
    private void provisionPrefixList(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "PrefixListName");
        String family = ctx.resolveOptional(props, "AddressFamily");
        require(PREFIX_LIST, "PrefixListName", name);
        require(PREFIX_LIST, "AddressFamily", family);
        Integer maxEntries = ctx.resolveOptionalInt(props, "MaxEntries");
        List<PrefixListEntry> entries = prefixListEntries(props, ctx);
        ManagedPrefixList existing = ctx.isUpdate() ? findPrefixList(ctx.priorPhysicalId(), ctx.region()) : null;
        if (existing == null) {
            if (maxEntries == null) {
                throw new AwsException("ValidationError", PREFIX_LIST + " requires MaxEntries", 400);
            }
            ManagedPrefixList created = ec2Service.createManagedPrefixList(ctx.region(), name, family, maxEntries,
                    entries == null ? List.of() : entries, List.of());
            setPrefixListAttributes(r, created);
            // Tags go through CreateTags, as on the other types here, so EC2 checks them all; a tag it
            // refuses removes the new list again.
            CfnRollback.guarded(r, ctx, true,
                    () -> ec2Service.deleteManagedPrefixList(ctx.region(), created.getPrefixListId()),
                    () -> undoInPlace(r), () -> applyTags(r, false, created.getPrefixListId(), props, ctx));
        } else {
            updatePrefixList(r, existing, name, family,
                    maxEntries != null ? maxEntries : existing.getMaxEntries(), entries, props, ctx);
            setPrefixListAttributes(r, ec2Service.describeManagedPrefixLists(ctx.region(),
                    List.of(existing.getPrefixListId()), Map.of()).getFirst());
        }
    }

    private static void setPrefixListAttributes(StackResource r, ManagedPrefixList list) {
        r.setPhysicalId(list.getPrefixListId());
        r.getAttributes().put("PrefixListId", list.getPrefixListId());
        r.getAttributes().put("Arn", list.getPrefixListArn());
        r.getAttributes().put("OwnerId", list.getOwnerId());
        r.getAttributes().put("Version", Long.toString(list.getVersion()));
    }

    /**
     * Applies an update to a kept prefix list. Two changes fail it before anything is touched: another
     * AddressFamily, which EC2 has no way to change on an existing list, and a new MaxEntries together
     * with changed Entries, which CloudFormation does not apply in one update. The tags go first and
     * the ModifyManagedPrefixList calls last, so a failure undoes at most the tags and leaves the
     * list on the version it had.
     *
     * <p>Entries and Tags are each brought to the template only when it declares them, or the
     * previous template did: a template that drops them clears them, and entries or tags no template
     * ever declared are left alone.
     */
    private void updatePrefixList(StackResource r, ManagedPrefixList existing, String name, String family,
                                  int maxEntries, List<PrefixListEntry> entries, JsonNode props, ProvisionContext ctx) {
        if (!family.equals(existing.getAddressFamily())) {
            throw new AwsException("ValidationError", PREFIX_LIST + " cannot change the AddressFamily of prefix list "
                    + existing.getPrefixListId() + " from " + existing.getAddressFamily() + " to " + family, 400);
        }
        if (entries != null) {
            entries.forEach(entry -> ec2Service.validatePrefixListEntry(entry, family));
        }
        List<PrefixListEntry> desired = entries != null ? entries
                : ctx.previouslyDeclared("Entries") ? List.of() : existing.currentEntries();
        EntryChanges changes = EntryChanges.between(existing.currentEntries(), desired);
        boolean resized = !Objects.equals(maxEntries, existing.getMaxEntries());
        if (!changes.isEmpty() && resized) {
            throw new AwsException("ValidationError", PREFIX_LIST + " cannot change MaxEntries (from "
                    + existing.getMaxEntries() + " to " + maxEntries + ") and Entries ("
                    + (changes.add().size() + changes.readd().size()) + " to add, "
                    + (changes.remove().size() + changes.redescribe().size()) + " to remove) in the same update", 400);
        }
        String prefixListId = existing.getPrefixListId();
        if (!changes.isEmpty() || resized || !name.equals(existing.getPrefixListName())) {
            ObjectNode prior = inPlacePrior(r, prefixListId, ctx);
            ObjectNode before = prior.putObject("prefixList");
            before.put("name", existing.getPrefixListName());
            before.put("maxEntries", existing.getMaxEntries());
            ArrayNode saved = before.putArray("entries");
            for (PrefixListEntry entry : existing.currentEntries()) {
                ObjectNode row = saved.addObject().put("cidr", entry.getCidr());
                if (entry.getDescription() != null) {
                    row.put("description", entry.getDescription());
                }
            }
            writeInPlacePrior(r, prior);
        }
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            applyTags(r, true, prefixListId, props, ctx);
            modifyPrefixList(ctx.region(), existing, name, maxEntries, changes);
        });
    }

    /**
     * Gives a prefix list {@code name} and {@code maxEntries} and applies {@code changes}, or does
     * nothing when none of them changes it. EC2 refuses a request that removes and adds the same CIDR,
     * which is how an entry's description changes, so such an entry is added back by a second call.
     * The first call carries everything EC2 could refuse, and the capacity the second needs is checked
     * before the first, so a change EC2 refuses leaves the list as it was; only another change to the
     * list landing between the two calls can still fail the second. Each call that changes entries
     * makes a version.
     */
    private ManagedPrefixList modifyPrefixList(String region, ManagedPrefixList list, String name, int maxEntries,
                                               EntryChanges changes) {
        boolean resized = !Objects.equals(maxEntries, list.getMaxEntries());
        if (changes.isEmpty() && !resized && name.equals(list.getPrefixListName())) {
            return list;
        }
        if (!changes.readd().isEmpty()) {
            int capacity = resized ? maxEntries : list.getMaxEntries();
            int after = list.currentEntries().size() - changes.remove().size() - changes.redescribe().size()
                    + changes.add().size() + changes.readd().size();
            if (after > capacity) {
                throw new AwsException("InvalidParameterValue",
                        "The number of entries exceeds the maximum of " + capacity + ".", 400);
            }
        }
        List<String> removals = new ArrayList<>(changes.remove());
        removals.addAll(changes.redescribe());
        ManagedPrefixList current = ec2Service.modifyManagedPrefixList(region, list.getPrefixListId(),
                list.getVersion(), name, resized ? maxEntries : null, changes.add(), removals);
        if (!changes.readd().isEmpty()) {
            current = ec2Service.modifyManagedPrefixList(region, current.getPrefixListId(), current.getVersion(),
                    null, null, changes.readd(), List.of());
        }
        return current;
    }

    /**
     * The template's Entries, with what {@code AWS::NoValue} stands for left out, or null when it does
     * not declare them. A CIDR is passed on as written, as Floci's CreateManagedPrefixList takes it.
     */
    private static List<PrefixListEntry> prefixListEntries(JsonNode props, ProvisionContext ctx) {
        JsonNode rows = props.has("Entries") ? ctx.engine().resolveNodeOmittingNoValue(props.get("Entries")) : null;
        if (rows == null || rows.isNull() || rows.isMissingNode()) {
            return null;
        }
        if (!rows.isArray()) {
            throw new AwsException("ValidationError", PREFIX_LIST + " Entries must be a list", 400);
        }
        List<PrefixListEntry> entries = new ArrayList<>();
        for (JsonNode row : rows) {
            String cidr = JsonNodes.asText(row.path("Cidr"), null);
            require(PREFIX_LIST, "Entries.Cidr", cidr);
            entries.add(new PrefixListEntry(cidr, JsonNodes.asText(row.path("Description"), null)));
        }
        return entries;
    }

    /**
     * What takes a prefix list from its current entries to the desired ones: the entries to add and the
     * CIDRs to remove, with an entry whose block is both removed and added back (a changed description)
     * kept apart as a CIDR to {@code redescribe} and an entry to {@code readd}. Validated entries match
     * when their CIDRs identify the same block and their descriptions are the same.
     */
    private record EntryChanges(List<PrefixListEntry> add, List<String> remove, List<String> redescribe,
                                List<PrefixListEntry> readd) {

        static EntryChanges between(List<PrefixListEntry> current, List<PrefixListEntry> desired) {
            Set<List<String>> held = current.stream().map(EntryChanges::key).collect(Collectors.toSet());
            Set<List<String>> wanted = desired.stream().map(EntryChanges::key).collect(Collectors.toSet());
            List<PrefixListEntry> leaving = current.stream().filter(entry -> !wanted.contains(key(entry))).toList();
            List<PrefixListEntry> arriving = desired.stream().filter(entry -> !held.contains(key(entry))).toList();
            Set<String> leavingBlocks = leaving.stream().map(entry -> block(entry.getCidr())).collect(Collectors.toSet());
            Set<String> arrivingBlocks = arriving.stream().map(entry -> block(entry.getCidr())).collect(Collectors.toSet());
            List<PrefixListEntry> add = new ArrayList<>();
            List<PrefixListEntry> readd = new ArrayList<>();
            for (PrefixListEntry entry : arriving) {
                if (leavingBlocks.contains(block(entry.getCidr()))) {
                    readd.add(entry);
                } else {
                    add.add(entry);
                }
            }
            List<String> remove = new ArrayList<>();
            List<String> redescribe = new ArrayList<>();
            for (PrefixListEntry entry : leaving) {
                if (arrivingBlocks.contains(block(entry.getCidr()))) {
                    redescribe.add(entry.getCidr());
                } else {
                    remove.add(entry.getCidr());
                }
            }
            return new EntryChanges(add, remove, redescribe, readd);
        }

        boolean isEmpty() {
            return add.isEmpty() && remove.isEmpty() && redescribe.isEmpty() && readd.isEmpty();
        }

        /** An entry's block and description; a list, which unlike {@code List.of} holds a null description. */
        private static List<String> key(PrefixListEntry entry) {
            return Arrays.asList(block(entry.getCidr()), entry.getDescription());
        }

        private static String block(String cidr) {
            return CidrCanonicalizer.canonicalize(cidr).orElse(cidr);
        }
    }
}
