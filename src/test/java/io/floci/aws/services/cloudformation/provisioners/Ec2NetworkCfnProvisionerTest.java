package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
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
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.mockito.stubbing.OngoingStubbing;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The EC2 networking provisioner in isolation: one mocked service. Every case asserts the exact
 * physical id and the exact {@code Fn::GetAtt} attribute keys, since an unmapped type still reports
 * CREATE_COMPLETE through the dispatcher's stub arm.
 */
class Ec2NetworkCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String VPC_ID = "vpc-0123456789abcdef0";
    private static final String SUBNET_ID = "subnet-0123456789abcdef0";
    private static final String RTB_ID = "rtb-0123456789abcdef0";
    private static final String IGW_ID = "igw-0123456789abcdef0";
    private static final String EIGW_ID = "eigw-0123456789abcdef0";
    private static final String NAT_ID = "nat-0123456789abcdef0";
    private static final String TGW_ID = "tgw-0123456789abcdef0";
    private static final String ASSOC_ID = "rtbassoc-0123456789abcdef0";
    private static final String CIDR_ASSOC_ID = "vpc-cidr-assoc-0123456789abcdef0";
    private static final String ALLOC_ID = "eipalloc-0123456789abcdef0";
    private static final String PUBLIC_IP = "54.0.0.1";
    private static final String PREFIX_LIST_ID = "pl-0123456789abcdef0";
    private static final PrefixListEntry OFFICE = new PrefixListEntry("192.0.2.0/24", "office");

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2NetworkCfnProvisioner provisioner = new Ec2NetworkCfnProvisioner(ec2);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    /** The tags EC2 holds per resource id: DescribeTags, CreateTags and DeleteTags of the mock read and write it. */
    private final Map<String, Map<String, String>> liveTags = new HashMap<>();

    Ec2NetworkCfnProvisionerTest() {
        when(ec2.describeTags(eq(REGION), any())).thenAnswer(call -> {
            Map<String, List<String>> filters = call.getArgument(1);
            List<Map<String, String>> out = new ArrayList<>();
            liveTags.getOrDefault(filters.get("resource-id").getFirst(), Map.of()).forEach((key, value) -> {
                Map<String, String> entry = new HashMap<>();
                entry.put("key", key);
                entry.put("value", value);
                out.add(entry);
            });
            return out;
        });
        doAnswer(call -> {
            List<String> resourceIds = call.getArgument(1);
            List<Tag> tags = call.getArgument(2);
            tags.forEach(tag -> liveTags.computeIfAbsent(resourceIds.getFirst(), id -> new LinkedHashMap<>())
                    .put(tag.getKey(), tag.getValue()));
            return null;
        }).when(ec2).createTags(eq(REGION), any(), any());
        doAnswer(call -> {
            List<String> resourceIds = call.getArgument(1);
            List<Tag> tags = call.getArgument(2);
            Map<String, String> live = liveTags.getOrDefault(resourceIds.getFirst(), Map.of());
            // As EC2 does: a tag named with a value goes only when it holds that value.
            tags.forEach(tag -> live.entrySet().removeIf(entry -> entry.getKey().equals(tag.getKey())
                    && (tag.getValue() == null || tag.getValue().equals(entry.getValue()))));
            return null;
        }).when(ec2).deleteTags(eq(REGION), any(), any());
    }

    private void carries(String resourceId, List<Tag> tags) {
        Map<String, String> live = new LinkedHashMap<>();
        tags.forEach(tag -> live.put(tag.getKey(), tag.getValue()));
        liveTags.put(resourceId, live);
    }

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        return ctx(priorPhysicalId, null);
    }

    private ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveStringList(any())).thenCallRealMethod();
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId, event -> { },
                priorProperties);
    }

    private static StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static NatGateway natGateway(String natGatewayId) {
        NatGateway nat = new NatGateway();
        nat.setNatGatewayId(natGatewayId);
        return nat;
    }

    /** A gateway with the one primary address CreateNatGateway gives it. */
    private static NatGateway natGateway(String natGatewayId, String eniId, String privateIp) {
        NatGateway nat = natGateway(natGatewayId);
        NatGatewayAddress primary = new NatGatewayAddress();
        primary.setNetworkInterfaceId(eniId);
        primary.setPrivateIp(privateIp);
        nat.getNatGatewayAddresses().add(primary);
        return nat;
    }

    private static Subnet subnet() {
        Subnet s = new Subnet();
        s.setSubnetId(SUBNET_ID);
        s.setVpcId(VPC_ID);
        s.setCidrBlock("10.0.1.0/24");
        s.setAvailabilityZone("us-east-1a");
        return s;
    }

    @Test
    void subnetSetsItsIdAndAttributesAndAppliesMapPublicIpOnLaunch() {
        when(ec2.createSubnet(REGION, VPC_ID, "10.0.1.0/24", "us-east-1a", null, null)).thenReturn(subnet());
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24")
                .put("AvailabilityZone", "us-east-1a").put("MapPublicIpOnLaunch", true);
        StackResource r = resource("AWS::EC2::Subnet", "Subnet");

        provisioner.provision(r, props, ctx());

        assertEquals(SUBNET_ID, r.getPhysicalId());
        assertEquals(Set.of("SubnetId", "VpcId", "AvailabilityZone", "AvailabilityZoneId", "Ipv6CidrBlocks"),
                r.getAttributes().keySet());
        assertEquals("us-east-1a", r.getAttributes().get("AvailabilityZone"));
        verify(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "true");
    }

    @Test
    void subnetWithoutMapPublicIpOnLaunchLeavesTheAttributeAlone() {
        when(ec2.createSubnet(eq(REGION), eq(VPC_ID), eq("10.0.1.0/24"), isNull(), isNull(), isNull())).thenReturn(subnet());

        provisioner.provision(resource("AWS::EC2::Subnet", "Subnet"),
                mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), ctx());

        verify(ec2, never()).modifySubnetAttribute(any(), any(), any(), any());
    }

    @Test
    void internetGatewaySetsItsIdAttribute() {
        InternetGateway igw = new InternetGateway();
        igw.setInternetGatewayId(IGW_ID);
        when(ec2.createInternetGateway(REGION)).thenReturn(igw);
        StackResource r = resource("AWS::EC2::InternetGateway", "Igw");

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        assertEquals(IGW_ID, r.getPhysicalId());
        assertEquals(Set.of("InternetGatewayId"), r.getAttributes().keySet());
    }

    @Test
    void egressOnlyInternetGatewayIsCreatedInItsVpcAndSetsTheSchemasIdAttribute() {
        EgressOnlyInternetGateway eigw = new EgressOnlyInternetGateway();
        eigw.setEgressOnlyInternetGatewayId(EIGW_ID);
        when(ec2.createEgressOnlyInternetGateway(REGION, VPC_ID, null, List.of())).thenReturn(eigw);
        StackResource r = resource("AWS::EC2::EgressOnlyInternetGateway", "Eigw");

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", VPC_ID), ctx());

        assertEquals(EIGW_ID, r.getPhysicalId());
        assertEquals(Map.of("Id", EIGW_ID), r.getAttributes());
    }

    @Test
    void egressOnlyInternetGatewayWithoutAVpcIdIsRefused() {
        StackResource r = resource("AWS::EC2::EgressOnlyInternetGateway", "Eigw");

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        verify(ec2, never()).createEgressOnlyInternetGateway(any(), any(), any(), any());
    }

    @Test
    void routeTableSetsItsIdAttribute() {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        when(ec2.createRouteTable(REGION, VPC_ID)).thenReturn(rt);
        StackResource r = resource("AWS::EC2::RouteTable", "Rtb");

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", VPC_ID), ctx());

        assertEquals(RTB_ID, r.getPhysicalId());
        assertEquals(Set.of("RouteTableId"), r.getAttributes().keySet());
    }

    @Test
    void associationSetsTheSchemasIdAttribute() {
        RouteTableAssociation assoc = new RouteTableAssociation();
        assoc.setRouteTableAssociationId(ASSOC_ID);
        when(ec2.associateRouteTable(REGION, RTB_ID, SUBNET_ID)).thenReturn(assoc);
        StackResource r = resource("AWS::EC2::SubnetRouteTableAssociation", "Assoc");

        provisioner.provision(r, mapper.createObjectNode().put("RouteTableId", RTB_ID).put("SubnetId", SUBNET_ID), ctx());

        assertEquals(ASSOC_ID, r.getPhysicalId());
        assertEquals(Set.of("Id"), r.getAttributes().keySet());
    }

    private static Vpc vpcHolding(VpcCidrBlockAssociation... associations) {
        Vpc vpc = new Vpc();
        vpc.setVpcId(VPC_ID);
        vpc.setCidrBlockAssociationSet(new ArrayList<>(List.of(associations)));
        return vpc;
    }

    private ObjectNode cidrBlockProps(String cidrBlock) {
        return mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", cidrBlock);
    }

    @Test
    void aVpcCidrBlockAssociatesItsIpv4BlockAndSetsItsId() {
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "100.64.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation(CIDR_ASSOC_ID, "100.64.0.0/16"));
        StackResource r = resource("AWS::EC2::VPCCidrBlock", "Block");

        provisioner.provision(r, cidrBlockProps("100.64.0.0/16"), ctx());

        assertEquals(CIDR_ASSOC_ID, r.getPhysicalId());
        assertEquals(Map.of("Id", CIDR_ASSOC_ID), r.getAttributes());
    }

    @Test
    void aVpcCidrBlockAssociatesAnAmazonProvidedIpv6Block() {
        when(ec2.associateAmazonProvidedIpv6CidrBlock(REGION, VPC_ID))
                .thenReturn(new VpcIpv6CidrBlockAssociation(CIDR_ASSOC_ID, "2600:1f18:1:200::/56", REGION));
        StackResource r = resource("AWS::EC2::VPCCidrBlock", "Block");

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", VPC_ID)
                .put("AmazonProvidedIpv6CidrBlock", true), ctx());

        assertEquals(CIDR_ASSOC_ID, r.getPhysicalId());
        assertEquals(Map.of("Id", CIDR_ASSOC_ID, "IpSource", "amazon", "Ipv6AddressAttribute", "public"),
                r.getAttributes());
        verify(ec2, never()).associateVpcCidrBlock(any(), any(), any());
    }

    @Test
    void aVpcCidrBlockFromAnIpamPoolIsAssociatedAsAssociateVpcCidrBlockDoesWithoutABlock() {
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, null))
                .thenReturn(new VpcCidrBlockAssociation(CIDR_ASSOC_ID, null));
        StackResource r = resource("AWS::EC2::VPCCidrBlock", "Block");

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", VPC_ID)
                .put("Ipv4IpamPoolId", "ipam-pool-0123456789abcdef0").put("Ipv4NetmaskLength", 24), ctx());

        assertEquals(CIDR_ASSOC_ID, r.getPhysicalId());
        assertEquals(Map.of("Id", CIDR_ASSOC_ID), r.getAttributes());
    }

    @Test
    void anUnchangedVpcCidrBlockIsKeptAndOneGoneOutOfBandIsAssociatedAnew() {
        when(ec2.describeVpcs(REGION, List.of(VPC_ID), Map.of()))
                .thenReturn(List.of(vpcHolding(new VpcCidrBlockAssociation(CIDR_ASSOC_ID, "100.64.0.0/16"))));
        ObjectNode props = cidrBlockProps("100.64.0.0/16");
        StackResource same = prior("AWS::EC2::VPCCidrBlock", "Block", CIDR_ASSOC_ID, Map.of("Id", CIDR_ASSOC_ID));

        same = ProvisionContexts.provisionUpdate(provisioner, same, props, ctx(CIDR_ASSOC_ID, props));

        assertEquals(CIDR_ASSOC_ID, same.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(same));
        verify(ec2, never()).associateVpcCidrBlock(any(), any(), any());

        when(ec2.describeVpcs(REGION, List.of(VPC_ID), Map.of())).thenReturn(List.of(vpcHolding()));
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "100.64.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation("vpc-cidr-assoc-new", "100.64.0.0/16"));
        StackResource gone = prior("AWS::EC2::VPCCidrBlock", "Block", CIDR_ASSOC_ID, Map.of("Id", CIDR_ASSOC_ID));
        gone = ProvisionContexts.provisionUpdate(provisioner, gone, props, ctx(CIDR_ASSOC_ID, props));
        assertEquals("vpc-cidr-assoc-new", gone.getPhysicalId());
    }

    @Test
    void aChangedVpcCidrBlockIsReplacedAndTheRollbackPutsThePriorOneBack() {
        when(ec2.describeVpcs(REGION, List.of(VPC_ID), Map.of()))
                .thenReturn(List.of(vpcHolding(new VpcCidrBlockAssociation(CIDR_ASSOC_ID, "100.64.0.0/16"))));
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "100.65.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation("vpc-cidr-assoc-new", "100.65.0.0/16"));
        ObjectNode before = mapper.createObjectNode().put("VpcId", VPC_ID).put("AmazonProvidedIpv6CidrBlock", true);
        Map<String, String> ipv6Attributes = Map.of("Id", CIDR_ASSOC_ID, "IpSource", "amazon",
                "Ipv6AddressAttribute", "public");
        StackResource r = prior("AWS::EC2::VPCCidrBlock", "Block", CIDR_ASSOC_ID, ipv6Attributes);

        r = ProvisionContexts.provisionUpdate(provisioner, r, cidrBlockProps("100.65.0.0/16"), ctx(CIDR_ASSOC_ID, before));

        assertEquals("vpc-cidr-assoc-new", r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey("IpSource"));
        assertFalse(r.getAttributes().containsKey("Ipv6AddressAttribute"));
        assertEquals(CIDR_ASSOC_ID, provisioner.updateCleanupPhysicalId(r));
        verify(ec2, never()).disassociateVpcCidrBlock(any(), any());

        assertTrue(provisioner.rollbackUpdate(r));
        verify(ec2).disassociateVpcCidrBlock(REGION, "vpc-cidr-assoc-new");
        verify(ec2, never()).disassociateVpcCidrBlock(REGION, CIDR_ASSOC_ID);
        assertEquals(CIDR_ASSOC_ID, r.getPhysicalId());
        assertEquals(ipv6Attributes, r.getAttributes());
    }

    @Test
    void aStubbedVpcCidrBlockOfAnOlderFlociIsAssociatedOnTheNextUpdate() {
        ObjectNode props = cidrBlockProps("100.64.0.0/16");
        when(ec2.describeVpcs(REGION, List.of(VPC_ID), Map.of())).thenReturn(List.of(vpcHolding()));
        when(ec2.associateVpcCidrBlock(REGION, VPC_ID, "100.64.0.0/16"))
                .thenReturn(new VpcCidrBlockAssociation(CIDR_ASSOC_ID, "100.64.0.0/16"));
        StackResource r = prior("AWS::EC2::VPCCidrBlock", "Block", "Block-1a2b3c4d",
                Map.of("Arn", "arn:aws:stub:::Block"));

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx("Block-1a2b3c4d", props));

        assertEquals(CIDR_ASSOC_ID, r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void routePassesEveryTargetAndExposesTheDestinationAsCidrBlock() {
        StackResource r = resource("AWS::EC2::Route", "Default");
        ObjectNode props = mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationCidrBlock", "0.0.0.0/0").put("GatewayId", IGW_ID);

        provisioner.provision(r, props, ctx());

        verify(ec2).createRoute(REGION, RTB_ID, "0.0.0.0/0", null, null, IGW_ID, null, null, null, null, null, null);
        assertEquals(RTB_ID + "|0.0.0.0/0", r.getPhysicalId(), "Ref is the registry primary identifier");
        assertEquals(Set.of("CidrBlock"), r.getAttributes().keySet());
        assertEquals("0.0.0.0/0", r.getAttributes().get("CidrBlock"));
    }

    @Test
    void routeToAPrefixListExposesThatAsCidrBlock() {
        StackResource r = resource("AWS::EC2::Route", "S3Route");
        ObjectNode props = mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationPrefixListId", "pl-63a5400a").put("NatGatewayId", NAT_ID);

        provisioner.provision(r, props, ctx());

        verify(ec2).createRoute(REGION, RTB_ID, null, null, "pl-63a5400a", null, NAT_ID, null, null, null, null, null);
        assertEquals("pl-63a5400a", r.getAttributes().get("CidrBlock"));
    }

    @Test
    void routePassesATransitGatewayTarget() {
        StackResource r = resource("AWS::EC2::Route", "ToTgw");
        ObjectNode props = mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationCidrBlock", "10.20.0.0/16").put("TransitGatewayId", TGW_ID);

        provisioner.provision(r, props, ctx());

        verify(ec2).createRoute(REGION, RTB_ID, "10.20.0.0/16", null, null, null, null, null, null, null, null, TGW_ID);
    }

    @Test
    void routePassesInstanceAndNetworkInterfaceTargets() {
        ObjectNode toInstance = mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationCidrBlock", "10.21.0.0/16").put("InstanceId", "i-0123456789abcdef0");
        ObjectNode toInterface = mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationCidrBlock", "10.22.0.0/16").put("NetworkInterfaceId", "eni-0123456789abcdef0");

        provisioner.provision(resource("AWS::EC2::Route", "ToInstance"), toInstance, ctx());
        provisioner.provision(resource("AWS::EC2::Route", "ToInterface"), toInterface, ctx());

        verify(ec2).createRoute(REGION, RTB_ID, "10.21.0.0/16", null, null, null, null, null, null,
                "i-0123456789abcdef0", null, null);
        verify(ec2).createRoute(REGION, RTB_ID, "10.22.0.0/16", null, null, null, null, null, null, null,
                "eni-0123456789abcdef0", null);
    }

    @Test
    void natGatewayIsCreatedPublicWithNoTags() {
        NatGateway nat = natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.10");
        when(ec2.createNatGateway(REGION, SUBNET_ID, ALLOC_ID, "public", null, List.of(), List.of(), null, List.of())).thenReturn(nat);
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");

        provisioner.provision(r, mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID), ctx());

        assertEquals(NAT_ID, r.getPhysicalId());
        assertEquals(Set.of("NatGatewayId", "EniId"), r.getAttributes().keySet().stream()
                .filter(key -> !key.startsWith("__Floci")).collect(Collectors.toSet()));
        assertEquals("eni-0123456789abcdef0", r.getAttributes().get("EniId"));
    }

    /**
     * A gateway records the subnet and the Elastic IP it holds under hidden keys, by their physical
     * ids, so a stack that no longer names it still deletes it before them.
     */
    @Test
    void natGatewayRecordsTheSubnetAndElasticIpItUsesUnderHiddenKeys() {
        NatGateway nat = natGateway(NAT_ID);
        nat.setSubnetId(SUBNET_ID);
        when(ec2.createNatGateway(REGION, SUBNET_ID, ALLOC_ID, "public", null, List.of(), List.of(), null, List.of())).thenReturn(nat);
        Address addr = new Address();
        addr.setAllocationId(ALLOC_ID);
        addr.setPublicIp(PUBLIC_IP);
        when(ec2.describeAddresses(REGION, List.of(ALLOC_ID), Map.of())).thenReturn(List.of(addr));
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");

        provisioner.provision(r, mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID), ctx());

        assertEquals(SUBNET_ID, r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "SubnetId"));
        assertEquals(PUBLIC_IP, r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "PublicIp"));
    }

    @Test
    void eipRefIsThePublicIpAndAllocationIdIsAnAttribute() {
        Address addr = new Address();
        addr.setAllocationId(ALLOC_ID);
        addr.setPublicIp(PUBLIC_IP);
        when(ec2.allocateAddress(REGION)).thenReturn(addr);
        StackResource r = resource("AWS::EC2::EIP", "Eip");

        provisioner.provision(r, mapper.createObjectNode().put("Domain", "vpc"), ctx());

        assertEquals(PUBLIC_IP, r.getPhysicalId());
        assertEquals(Set.of("AllocationId", "PublicIp"), r.getAttributes().keySet());
        assertEquals(ALLOC_ID, r.getAttributes().get("AllocationId"));
    }

    @Test
    void deletesUseEachTypesOwnApiAndTolerateOnlyItsNotFoundCode() {
        provisioner.delete("AWS::EC2::Subnet", SUBNET_ID, REGION);
        provisioner.delete("AWS::EC2::InternetGateway", IGW_ID, REGION);
        provisioner.delete("AWS::EC2::EgressOnlyInternetGateway", EIGW_ID, REGION);
        provisioner.delete("AWS::EC2::RouteTable", RTB_ID, REGION);
        provisioner.delete("AWS::EC2::NatGateway", NAT_ID, REGION);
        provisioner.delete("AWS::EC2::SubnetRouteTableAssociation", ASSOC_ID, REGION);
        verify(ec2).deleteSubnet(REGION, SUBNET_ID);
        verify(ec2).deleteInternetGateway(REGION, IGW_ID);
        verify(ec2).deleteEgressOnlyInternetGateway(REGION, EIGW_ID);
        verify(ec2).deleteRouteTable(REGION, RTB_ID);
        verify(ec2).deleteNatGateway(REGION, NAT_ID);
        verify(ec2).disassociateRouteTable(REGION, ASSOC_ID);
        provisioner.delete("AWS::EC2::VPCCidrBlock", CIDR_ASSOC_ID, REGION);
        verify(ec2).disassociateVpcCidrBlock(REGION, CIDR_ASSOC_ID);

        doThrow(new AwsException("InvalidSubnetID.NotFound", "gone", 400)).when(ec2).deleteSubnet(REGION, "subnet-gone");
        assertDoesNotThrow(() -> provisioner.delete("AWS::EC2::Subnet", "subnet-gone", REGION));
        doThrow(new AwsException("InvalidGatewayID.NotFound", "gone", 400))
                .when(ec2).deleteEgressOnlyInternetGateway(REGION, "eigw-gone");
        assertDoesNotThrow(() -> provisioner.delete("AWS::EC2::EgressOnlyInternetGateway", "eigw-gone", REGION));
        doThrow(new AwsException("DependencyViolation", "has dependencies", 400)).when(ec2).deleteSubnet(REGION, "subnet-busy");
        AwsException e = assertThrows(AwsException.class, () -> provisioner.delete("AWS::EC2::Subnet", "subnet-busy", REGION));
        assertEquals("DependencyViolation", e.getErrorCode());
    }

    @Test
    void routeDeleteParsesTheTableAndDestinationFromItsId() {
        provisioner.delete("AWS::EC2::Route", RTB_ID + "|0.0.0.0/0", REGION);
        provisioner.delete("AWS::EC2::Route", RTB_ID + "|::/0", REGION);
        provisioner.delete("AWS::EC2::Route", RTB_ID + "|pl-63a5400a", REGION);

        verify(ec2).deleteRoute(REGION, RTB_ID, "0.0.0.0/0", null, null);
        verify(ec2).deleteRoute(REGION, RTB_ID, null, "::/0", null);
        verify(ec2).deleteRoute(REGION, RTB_ID, null, null, "pl-63a5400a");
    }

    @Test
    void routeDeleteToleratesAMissingRouteOrTableAndSkipsALegacyGeneratedId() {
        doThrow(new AwsException("InvalidRouteTableID.NotFound", "gone", 400))
                .when(ec2).deleteRoute(REGION, "rtb-gone", "10.0.0.0/8", null, null);

        assertDoesNotThrow(() -> provisioner.delete("AWS::EC2::Route", "rtb-gone|10.0.0.0/8", REGION));
        assertDoesNotThrow(() -> provisioner.delete("AWS::EC2::Route", "Default-1a2b3c4d", REGION));
        verify(ec2, never()).deleteRoute(eq(REGION), eq("Default-1a2b3c4d"), any(), any(), any());
    }

    @Test
    void eipReleaseUsesTheRecordedAllocationIdOrLooksTheAddressUpByIp() {
        StackResource r = resource("AWS::EC2::EIP", "Eip");
        r.setPhysicalId(PUBLIC_IP);
        r.getAttributes().put("AllocationId", ALLOC_ID);
        provisioner.delete(r, REGION);
        verify(ec2).releaseAddress(REGION, ALLOC_ID);
        verify(ec2, never()).describeAddresses(any(), any(), any());

        Address addr = new Address();
        addr.setAllocationId("eipalloc-byip");
        addr.setPublicIp("54.0.0.2");
        when(ec2.describeAddresses(REGION, List.of(), Map.of("public-ip", List.of("54.0.0.2")))).thenReturn(List.of(addr));
        provisioner.delete("AWS::EC2::EIP", "54.0.0.2", REGION);
        verify(ec2).releaseAddress(REGION, "eipalloc-byip");

        when(ec2.describeAddresses(REGION, List.of(), Map.of("public-ip", List.of("54.0.0.3")))).thenReturn(List.of());
        assertDoesNotThrow(() -> provisioner.delete("AWS::EC2::EIP", "54.0.0.3", REGION));
    }

    private static StackResource prior(String type, String logicalId, String physicalId, Map<String, String> attributes) {
        StackResource r = resource(type, logicalId);
        r.setPhysicalId(physicalId);
        r.getAttributes().putAll(attributes);
        return r;
    }

    @Test
    void anUnchangedSubnetIsKeptAndOnlyMapPublicIpOnLaunchIsApplied() {
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(subnet()));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID, "VpcId", VPC_ID, "AvailabilityZone", "us-east-1a"));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24")
                .put("AvailabilityZone", "us-east-1a").put("MapPublicIpOnLaunch", false);

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(SUBNET_ID));

        verify(ec2, never()).createSubnet(any(), any(), any(), any(), any(), any());
        verify(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "false");
        assertEquals(SUBNET_ID, r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertTrue(provisioner.rollbackUpdate(r), "the prior MapPublicIpOnLaunch is restored from the snapshot");
        verify(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "false");
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void anIpv6BlockSetOutsideTheStackStaysOnASubnetWhoseTemplateNeverDeclaredOne() {
        Subnet live = subnet();
        live.getIpv6CidrBlockAssociationSet().add(
                new VpcIpv6CidrBlockAssociation("subnet-cidr-assoc-1", "2001:db8:1:1::/64", null));
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(live));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24");

        provisioner.provision(r, props, ctx(SUBNET_ID, props));

        verify(ec2, never()).replaceSubnetIpv6CidrBlock(any(), any(), any());
        assertEquals("2001:db8:1:1::/64", r.getAttributes().get("Ipv6CidrBlocks"));
        assertEquals(mapper.valueToTree(List.of("2001:db8:1:1::/64")),
                provisioner.attributeValue("AWS::EC2::Subnet", "Ipv6CidrBlocks", "2001:db8:1:1::/64"));
    }

    @Test
    void aRestoreThatThrowsKeepsTheSnapshotForTheRetry() {
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(subnet()));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID, "VpcId", VPC_ID, "AvailabilityZone", "us-east-1a"));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24")
                .put("AvailabilityZone", "us-east-1a").put("MapPublicIpOnLaunch", true);
        provisioner.provision(r, props, ctx(SUBNET_ID));
        String snapshot = r.getAttributes().get(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR);
        assertTrue(snapshot != null, "the prior MapPublicIpOnLaunch is snapshotted");
        doThrow(new AwsException("InternalError", "ec2 is down", 500))
                .when(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "false");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("InternalError", failure.getErrorCode());
        assertEquals(snapshot, r.getAttributes().get(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR),
                "a failed restore keeps the snapshot for a ContinueUpdateRollback retry");
    }

    @Test
    void anUnchangedSubnetWhoseTemplateCidrHasHostBitsIsKept() {
        Subnet current = subnet();
        current.setCidrBlock("10.0.1.0/24");
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.9/24");

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(SUBNET_ID));

        verify(ec2, never()).createSubnet(any(), any(), any(), any(), any(), any());
        assertEquals(SUBNET_ID, r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aSubnetSavedWithHostBitsBeforeCanonicalizationIsKept() {
        // State persisted by an older build can still hold the template's spelling, host bits and all.
        Subnet current = subnet();
        current.setCidrBlock("10.0.1.9/24");
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.9/24")
                .put("MapPublicIpOnLaunch", true);

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(SUBNET_ID));

        verify(ec2, never()).createSubnet(any(), any(), any(), any(), any(), any());
        assertEquals(SUBNET_ID, r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aSubnetWithAChangedCidrIsReplacedAndThePriorOneIsOwedToCleanup() {
        Subnet current = subnet();
        current.setCidrBlock("10.0.1.0/24");
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        Subnet replacement = subnet();
        replacement.setSubnetId("subnet-replacement");
        when(ec2.createSubnet(REGION, VPC_ID, "10.0.2.0/24", "us-east-1a", null, null)).thenReturn(replacement);
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.2.0/24").put("AvailabilityZone", "us-east-1a");

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(SUBNET_ID));

        assertEquals("subnet-replacement", r.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(SUBNET_ID, provisioner.updateCleanupPhysicalId(r));
        provisioner.completeUpdate(r);
        verify(ec2).deleteSubnet(REGION, SUBNET_ID);
    }

    @Test
    void aSubnetDeclaredByAvailabilityZoneIdIsCreatedInThatZone() {
        Subnet created = subnet();
        created.setAvailabilityZone("us-east-1b");
        created.setAvailabilityZoneId("use1-az2");
        when(ec2.createSubnet(REGION, VPC_ID, "10.0.1.0/24", null, "use1-az2", null)).thenReturn(created);
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24")
                .put("AvailabilityZoneId", "use1-az2");
        StackResource r = resource("AWS::EC2::Subnet", "Subnet");

        provisioner.provision(r, props, ctx());

        assertEquals("us-east-1b", r.getAttributes().get("AvailabilityZone"));
        assertEquals("use1-az2", r.getAttributes().get("AvailabilityZoneId"));
        verify(ec2).createSubnet(REGION, VPC_ID, "10.0.1.0/24", null, "use1-az2", null);
    }

    @Test
    void aSubnetWithAChangedAvailabilityZoneIdIsReplaced() {
        Subnet current = subnet();
        current.setAvailabilityZoneId("use1-az1");
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        Subnet replacement = subnet();
        replacement.setSubnetId("subnet-replacement");
        when(ec2.createSubnet(REGION, VPC_ID, "10.0.1.0/24", null, "use1-az2", null)).thenReturn(replacement);
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24")
                .put("AvailabilityZoneId", "use1-az2");

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(SUBNET_ID));

        assertEquals("subnet-replacement", r.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aSubnetWithABlankAvailabilityZoneIdIsKept() {
        Subnet current = subnet();
        current.setAvailabilityZoneId("use1-az1");
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24")
                .put("AvailabilityZoneId", "");

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(SUBNET_ID));

        verify(ec2, never()).createSubnet(any(), any(), any(), any(), any(), any());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aSubnetWithTheSameAvailabilityZoneIdIsKept() {
        Subnet current = subnet();
        current.setAvailabilityZoneId("use1-az1");
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24")
                .put("AvailabilityZoneId", "use1-az1");

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(SUBNET_ID));

        verify(ec2, never()).createSubnet(any(), any(), any(), any(), any(), any());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aSubnetGoneOutOfBandIsCreatedAnew() {
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of()))
                .thenThrow(new AwsException("InvalidSubnetID.NotFound", "gone", 400));
        when(ec2.createSubnet(REGION, VPC_ID, "10.0.1.0/24", null, null, null)).thenReturn(subnet());
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of());

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), ctx(SUBNET_ID));

        assertEquals(SUBNET_ID, r.getPhysicalId());
    }

    @Test
    void anInternetGatewayAndARouteTableInTheSameVpcAreKeptAndRollBackAsComplete() {
        InternetGateway igw = new InternetGateway();
        igw.setInternetGatewayId(IGW_ID);
        when(ec2.describeInternetGateways(REGION, List.of(IGW_ID), Map.of())).thenReturn(List.of(igw));
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        StackResource igwResource = prior("AWS::EC2::InternetGateway", "Igw", IGW_ID, Map.of("InternetGatewayId", IGW_ID));
        StackResource rtResource = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID));

        provisioner.provision(igwResource, mapper.createObjectNode(), ctx(IGW_ID));
        provisioner.provision(rtResource, mapper.createObjectNode().put("VpcId", VPC_ID), ctx(RTB_ID));

        verify(ec2, never()).createInternetGateway(any());
        verify(ec2, never()).createRouteTable(any(), any());
        assertTrue(provisioner.rollbackUpdate(igwResource));
        assertTrue(provisioner.rollbackUpdate(rtResource));
    }

    @Test
    void aRouteTableMovedToAnotherVpcIsReplaced() {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        RouteTable replacement = new RouteTable();
        replacement.setRouteTableId("rtb-replacement");
        when(ec2.createRouteTable(REGION, "vpc-other")).thenReturn(replacement);
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID));

        r = ProvisionContexts.provisionUpdate(provisioner, r, mapper.createObjectNode().put("VpcId", "vpc-other"), ctx(RTB_ID));

        assertEquals("rtb-replacement", r.getPhysicalId());
        assertEquals(RTB_ID, provisioner.updateCleanupPhysicalId(r));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(ec2).deleteRouteTable(REGION, "rtb-replacement");
        assertEquals(RTB_ID, r.getPhysicalId());
    }

    @Test
    void aNatGatewayWithTheSameSubnetAndAllocationIsKeptAndAChangedSubnetReplacesIt() {
        NatGateway nat = natGateway(NAT_ID);
        nat.setSubnetId(SUBNET_ID);
        nat.setAllocationId(ALLOC_ID);
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(nat));
        StackResource same = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
        provisioner.provision(same, mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID), ctx(NAT_ID));
        verify(ec2, never()).createNatGateway(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(NAT_ID, same.getPhysicalId());

        NatGateway replacement = natGateway("nat-replacement");
        when(ec2.createNatGateway(REGION, "subnet-other", ALLOC_ID, "public", null, List.of(), List.of(), null, List.of())).thenReturn(replacement);
        StackResource moved = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
        moved = ProvisionContexts.provisionUpdate(provisioner, moved,
                mapper.createObjectNode().put("SubnetId", "subnet-other").put("AllocationId", ALLOC_ID), ctx(NAT_ID));
        assertEquals("nat-replacement", moved.getPhysicalId());
        assertEquals(NAT_ID, provisioner.updateCleanupPhysicalId(moved));
    }

    @Test
    void anAllocatedEipIsKeptAcrossUpdates() {
        Address addr = new Address();
        addr.setAllocationId(ALLOC_ID);
        addr.setPublicIp(PUBLIC_IP);
        when(ec2.describeAddresses(REGION, List.of(ALLOC_ID), Map.of())).thenReturn(List.of(addr));
        StackResource r = prior("AWS::EC2::EIP", "Eip", PUBLIC_IP, Map.of("AllocationId", ALLOC_ID, "PublicIp", PUBLIC_IP));

        provisioner.provision(r, mapper.createObjectNode().put("Domain", "vpc"), ctx(PUBLIC_IP));

        verify(ec2, never()).allocateAddress(any());
        assertEquals(PUBLIC_IP, r.getPhysicalId());
    }

    @Test
    void anAssociationWithTheSamePairIsKeptAndAnotherSubnetReplacesIt() {
        RouteTableAssociation assoc = new RouteTableAssociation();
        assoc.setRouteTableAssociationId(ASSOC_ID);
        assoc.setRouteTableId(RTB_ID);
        assoc.setSubnetId(SUBNET_ID);
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setAssociations(List.of(assoc));
        when(ec2.describeRouteTables(REGION, List.of(), Map.of("association.route-table-association-id", List.of(ASSOC_ID))))
                .thenReturn(List.of(rt));
        StackResource same = prior("AWS::EC2::SubnetRouteTableAssociation", "Assoc", ASSOC_ID, Map.of("Id", ASSOC_ID));
        provisioner.provision(same, mapper.createObjectNode().put("RouteTableId", RTB_ID).put("SubnetId", SUBNET_ID), ctx(ASSOC_ID));
        verify(ec2, never()).associateRouteTable(any(), any(), any());

        RouteTableAssociation replacement = new RouteTableAssociation();
        replacement.setRouteTableAssociationId("rtbassoc-replacement");
        when(ec2.associateRouteTable(REGION, RTB_ID, "subnet-other")).thenReturn(replacement);
        StackResource moved = prior("AWS::EC2::SubnetRouteTableAssociation", "Assoc", ASSOC_ID, Map.of("Id", ASSOC_ID));
        moved = ProvisionContexts.provisionUpdate(provisioner, moved,
                mapper.createObjectNode().put("RouteTableId", RTB_ID).put("SubnetId", "subnet-other"), ctx(ASSOC_ID));
        assertEquals("rtbassoc-replacement", moved.getPhysicalId());
        assertEquals(ASSOC_ID, provisioner.updateCleanupPhysicalId(moved));
        provisioner.completeUpdate(moved);
        verify(ec2).disassociateRouteTable(REGION, ASSOC_ID);
    }

    @Test
    void aRouteWithTheSameTableAndDestinationChangesItsTargetInPlace() {
        stubTableOf(route("0.0.0.0/0", route -> route.setGatewayId(IGW_ID)));
        StackResource r = prior("AWS::EC2::Route", "Default", RTB_ID + "|0.0.0.0/0", Map.of("CidrBlock", "0.0.0.0/0"));
        ObjectNode props = mapper.createObjectNode().put("RouteTableId", RTB_ID).put("DestinationCidrBlock", "0.0.0.0/0").put("NatGatewayId", NAT_ID);

        provisioner.provision(r, props, ctx(RTB_ID + "|0.0.0.0/0"));

        verify(ec2).replaceRoute(REGION, RTB_ID, "0.0.0.0/0", null, null, null, NAT_ID, null, null, null, null, false);
        verify(ec2, never()).createRoute(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        assertEquals(RTB_ID + "|0.0.0.0/0", r.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(r), "the prior target is restored from the snapshot");
        verify(ec2).replaceRoute(REGION, RTB_ID, "0.0.0.0/0", null, null, IGW_ID, null, null, null, null, null, false);
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void anEgressOnlyTargetWithAnotherIsRefusedBeforeTheRouteIsDeleted() {
        Route route = new Route();
        route.setDestinationIpv6CidrBlock("::/0");
        route.setGatewayId(IGW_ID);
        stubTableOf(route);
        StackResource r = prior("AWS::EC2::Route", "Ipv6Default", RTB_ID + "|::/0", Map.of("CidrBlock", "::/0"));
        ObjectNode props = mapper.createObjectNode().put("RouteTableId", RTB_ID).put("DestinationIpv6CidrBlock", "::/0")
                .put("EgressOnlyInternetGatewayId", "eigw-0123456789abcdef0").put("TransitGatewayId", TGW_ID);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props, ctx(RTB_ID + "|::/0")));

        assertEquals("InvalidParameterCombination", refused.getErrorCode());
        verify(ec2, never()).deleteRoute(any(), any(), any(), any(), any());
    }

    static Stream<Arguments> priorRouteTargets() {
        return Stream.of(
                Arguments.of("network interface", "eni-0123456789abcdef0", null),
                Arguments.of("transit gateway", null, TGW_ID));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("priorRouteTargets")
    void aRouteRepointedFromAnotherTargetGetsItBackOnRollback(String target, String priorInterface, String priorTgw) {
        stubTableOf(route("10.20.0.0/16", route -> {
            route.setNetworkInterfaceId(priorInterface);
            route.setTransitGatewayId(priorTgw);
        }));
        StackResource r = prior("AWS::EC2::Route", "Repointed", RTB_ID + "|10.20.0.0/16",
                Map.of("CidrBlock", "10.20.0.0/16"));
        ObjectNode props = mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationCidrBlock", "10.20.0.0/16").put("NatGatewayId", NAT_ID);

        provisioner.provision(r, props, ctx(RTB_ID + "|10.20.0.0/16"));

        verify(ec2).replaceRoute(REGION, RTB_ID, "10.20.0.0/16", null, null, null, NAT_ID, null, null, null, null,
                false);
        assertTrue(provisioner.rollbackUpdate(r), "the prior target is restored from the snapshot");
        verify(ec2).replaceRoute(REGION, RTB_ID, "10.20.0.0/16", null, null, null, null, null, null, priorInterface,
                priorTgw, false);
    }

    @Test
    void aRouteWithAChangedDestinationIsANewRouteAndThePriorOneIsOwedToCleanup() {
        StackResource r = prior("AWS::EC2::Route", "Default", RTB_ID + "|0.0.0.0/0", Map.of("CidrBlock", "0.0.0.0/0"));
        ObjectNode props = mapper.createObjectNode().put("RouteTableId", RTB_ID).put("DestinationCidrBlock", "10.1.0.0/16").put("GatewayId", IGW_ID);

        r = ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(RTB_ID + "|0.0.0.0/0"));

        verify(ec2).createRoute(REGION, RTB_ID, "10.1.0.0/16", null, null, IGW_ID, null, null, null, null, null, null);
        assertEquals(RTB_ID + "|10.1.0.0/16", r.getPhysicalId());
        assertEquals(RTB_ID + "|0.0.0.0/0", provisioner.updateCleanupPhysicalId(r));
        provisioner.completeUpdate(r);
        verify(ec2).deleteRoute(REGION, RTB_ID, "0.0.0.0/0", null, null);
    }

    /** A route to {@code destination}, its target set by {@code target}. */
    private static Route route(String destination, Consumer<Route> target) {
        Route route = new Route();
        route.setDestinationCidrBlock(destination);
        target.accept(route);
        return route;
    }

    /** Stubs the stack's route table, {@code RTB_ID}, as holding {@code route} alone. */
    private void stubTableOf(Route route) {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setRoutes(List.of(route));
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
    }

    /** The EC2 Tag model has no equals, so tag lists are compared as key=value pairs. */
    private static List<String> pairs(List<Tag> tags) {
        return tags.stream().map(t -> t.getKey() + "=" + t.getValue()).toList();
    }

    @SuppressWarnings("unchecked")
    private List<String> tagsWritten(String resourceId) {
        ArgumentCaptor<List<Tag>> tags = ArgumentCaptor.forClass(List.class);
        verify(ec2).createTags(eq(REGION), eq(List.of(resourceId)), tags.capture());
        return pairs(tags.getValue());
    }

    private static ObjectNode withTags(ObjectNode props, String... keyValues) {
        ArrayNode tags = props.putArray("Tags");
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            tags.addObject().put("Key", keyValues[i]).put("Value", keyValues[i + 1]);
        }
        return props;
    }

    @Test
    void tagsAreWrittenOnCreateForEveryTaggableType() {
        when(ec2.createSubnet(eq(REGION), eq(VPC_ID), eq("10.0.1.0/24"), isNull(), isNull(), isNull())).thenReturn(subnet());
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        when(ec2.createRouteTable(REGION, VPC_ID)).thenReturn(rt);
        InternetGateway igw = new InternetGateway();
        igw.setInternetGatewayId(IGW_ID);
        when(ec2.createInternetGateway(REGION)).thenReturn(igw);
        Address addr = new Address();
        addr.setAllocationId(ALLOC_ID);
        addr.setPublicIp(PUBLIC_IP);
        when(ec2.allocateAddress(REGION)).thenReturn(addr);

        provisioner.provision(resource("AWS::EC2::Subnet", "Subnet"),
                withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), "Name", "public"), ctx());
        provisioner.provision(resource("AWS::EC2::RouteTable", "Rtb"),
                withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "Name", "public-rt"), ctx());
        provisioner.provision(resource("AWS::EC2::InternetGateway", "Igw"), withTags(mapper.createObjectNode(), "Name", "igw"), ctx());
        provisioner.provision(resource("AWS::EC2::EIP", "Eip"), withTags(mapper.createObjectNode(), "Name", "nat-ip"), ctx());

        assertEquals(List.of("Name=public"), tagsWritten(SUBNET_ID));
        assertEquals(List.of("Name=public-rt"), tagsWritten(RTB_ID));
        assertEquals(List.of("Name=igw"), tagsWritten(IGW_ID));
        assertEquals(List.of("Name=nat-ip"), tagsWritten(ALLOC_ID));
        verify(ec2, never()).deleteTags(any(), any(), any());
    }

    @Test
    void aNewNatGatewayRecordsItsOwnTagKeysOverTheOnesOfTheGatewayItReplaces() {
        NatGateway nat = natGateway(NAT_ID);
        when(ec2.createNatGateway(eq(REGION), eq(SUBNET_ID), isNull(), eq("private"), isNull(), eq(List.of()), eq(List.of()), isNull(), any())).thenReturn(nat);
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");
        r.getAttributes().put(Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]");

        provisioner.provision(r, withTags(mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("ConnectivityType", "private"),
                "env", "test"), ctx());

        assertEquals("[\"env\"]", r.getAttributes().get(Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void aPrivateNatGatewayNeedsNoAllocationAndAPublicOneRequiresIt() {
        NatGateway nat = natGateway(NAT_ID);
        when(ec2.createNatGateway(eq(REGION), eq(SUBNET_ID), isNull(), eq("private"), isNull(), eq(List.of()), eq(List.of()), isNull(), any())).thenReturn(nat);
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");

        provisioner.provision(r, mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("ConnectivityType", "private"), ctx());
        assertEquals(NAT_ID, r.getPhysicalId());

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource("AWS::EC2::NatGateway", "Nat2"),
                mapper.createObjectNode().put("SubnetId", SUBNET_ID), ctx()));
        assertEquals("ValidationError", e.getErrorCode());
        AwsException e2 = assertThrows(AwsException.class, () -> provisioner.provision(resource("AWS::EC2::NatGateway", "Nat3"),
                mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("ConnectivityType", "private").put("AllocationId", ALLOC_ID), ctx()));
        assertEquals("ValidationError", e2.getErrorCode());
    }

    /** A regional gateway the service made: no subnet, a route table, and one Elastic IP in us-east-1a. */
    private static NatGateway regionalNatGateway(boolean automatic) {
        NatGateway nat = natGateway(NAT_ID);
        nat.setAvailabilityMode("regional");
        nat.setVpcId(VPC_ID);
        nat.setRouteTableId(RTB_ID);
        nat.setAutoProvisionZones(automatic);
        NatGatewayAddress address = new NatGatewayAddress();
        address.setAllocationId(ALLOC_ID);
        address.setPublicIp(PUBLIC_IP);
        address.setAvailabilityZone("us-east-1a");
        address.setAvailabilityZoneId("use1-az1");
        nat.getNatGatewayAddresses().add(address);
        return nat;
    }

    @Test
    void anAutomaticRegionalNatGatewayPublishesItsRouteTableAndIsKeptByAnUnchangedUpdate() {
        NatGateway nat = regionalNatGateway(true);
        when(ec2.createRegionalNatGateway(REGION, VPC_ID, List.of(), List.of(), null, false)).thenReturn(nat);
        ObjectNode props = mapper.createObjectNode().put("AvailabilityMode", "regional").put("VpcId", VPC_ID);
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");
        r.getAttributes().put("EniId", "eni-of-the-zonal-gateway-it-replaces");

        provisioner.provision(r, props, ctx());

        assertEquals(NAT_ID, r.getPhysicalId());
        assertEquals(RTB_ID, r.getAttributes().get("RouteTableId"));
        assertEquals("enabled", r.getAttributes().get("AutoProvisionZones"));
        assertEquals("enabled", r.getAttributes().get("AutoScalingIps"));
        assertFalse(r.getAttributes().containsKey("EniId"));

        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(nat));
        StackResource kept = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
        provisioner.provision(kept, props, ctx(NAT_ID));
        assertEquals(NAT_ID, kept.getPhysicalId());
        verify(ec2).createRegionalNatGateway(any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void aManualRegionalNatGatewayKeepsItsZoneAddressesAndRefusesToChangeThemInPlace() {
        NatGateway nat = regionalNatGateway(false);
        when(ec2.createRegionalNatGateway(REGION, VPC_ID,
                List.of(new NatGatewayZoneAddress("us-east-1a", null, List.of(ALLOC_ID))), List.of(), null, false))
                .thenReturn(nat);
        ObjectNode props = mapper.createObjectNode().put("AvailabilityMode", "regional").put("VpcId", VPC_ID);
        ObjectNode zone = props.putArray("AvailabilityZoneAddresses").addObject().put("AvailabilityZone", "us-east-1a");
        zone.putArray("AllocationIds").add(ALLOC_ID);
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");

        provisioner.provision(r, props, ctx());

        assertEquals("disabled", r.getAttributes().get("AutoProvisionZones"));
        assertEquals(PUBLIC_IP, r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "ZonePublicIp.0"));

        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(nat));
        // The same zone by its id is no change.
        zone.remove("AvailabilityZone");
        zone.put("AvailabilityZoneId", "use1-az1");
        provisioner.provision(prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of()), props, ctx(NAT_ID));

        // One address listed twice is refused, not taken for two the gateway holds.
        zone.withArray("AllocationIds").add(ALLOC_ID);
        AwsException twice = assertThrows(AwsException.class, () -> provisioner.provision(
                prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of()), props, ctx(NAT_ID)));
        assertEquals("InvalidParameterValue", twice.getErrorCode());
        zone.withArray("AllocationIds").remove(1);

        zone.put("AvailabilityZoneId", "use1-az2");
        ObjectNode automatic = mapper.createObjectNode().put("AvailabilityMode", "regional").put("VpcId", VPC_ID);
        for (ObjectNode changed : List.of(props, automatic)) {
            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                    prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of()), changed, ctx(NAT_ID)));
            assertEquals("UnsupportedOperation", e.getErrorCode());
        }
        verify(ec2).createRegionalNatGateway(any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void aNatGatewayPropertyOfTheOtherAvailabilityModeIsRefused() {
        for (ObjectNode props : List.of(
                mapper.createObjectNode().put("SubnetId", SUBNET_ID),
                mapper.createObjectNode().put("AllocationId", ALLOC_ID),
                mapper.createObjectNode().put("ConnectivityType", "private"))) {
            props.put("AvailabilityMode", "regional").put("VpcId", VPC_ID);
            AwsException e = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource("AWS::EC2::NatGateway", "Nat"), props, ctx()));
            assertEquals("InvalidParameterCombination", e.getErrorCode());
        }
        // The schema's enum is exact-case, so a value that is neither mode is invalid, not zonal.
        AwsException invalid = assertThrows(AwsException.class, () -> provisioner.provision(resource("AWS::EC2::NatGateway", "Nat"),
                mapper.createObjectNode().put("AvailabilityMode", "Regional").put("SubnetId", SUBNET_ID)
                        .put("ConnectivityType", "private"), ctx()));
        assertEquals("InvalidParameterValue", invalid.getErrorCode());
        verify(ec2, never()).createNatGateway(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(ec2, never()).createRegionalNatGateway(any(), any(), any(), any(), any(), anyBoolean());
    }

    /**
     * The three secondary-address properties reach CreateNatGateway, each secondary Elastic IP is
     * recorded as held, and the gateway is kept whether or not they change.
     */
    @Test
    void aNatGatewayIsCreatedWithItsSecondaryAddressesAndChangedOnesUpdateItInPlace() {
        String secondaryAlloc = "eipalloc-0fedcba9876543210";
        NatGateway nat = natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50");
        nat.setSubnetId(SUBNET_ID);
        nat.setAllocationId(ALLOC_ID);
        nat.setConnectivityType("public");
        nat.getNatGatewayAddresses().get(0).setAllocationId(ALLOC_ID);
        NatGatewayAddress secondary = new NatGatewayAddress();
        secondary.setPrimary(false);
        secondary.setNetworkInterfaceId("eni-0123456789abcdef0");
        secondary.setPrivateIp("10.0.1.70");
        secondary.setAllocationId(secondaryAlloc);
        secondary.setPublicIp("203.0.113.70");
        nat.getNatGatewayAddresses().add(secondary);
        when(ec2.createNatGateway(REGION, SUBNET_ID, ALLOC_ID, "public", null, List.of(secondaryAlloc),
                List.of("10.0.1.70"), null, List.of())).thenReturn(nat);
        ObjectNode props = mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID);
        props.putArray("SecondaryAllocationIds").add(secondaryAlloc);
        props.putArray("SecondaryPrivateIpAddresses").add("10.0.1.70");
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");

        provisioner.provision(r, props, ctx());

        assertEquals(NAT_ID, r.getPhysicalId());
        assertEquals("203.0.113.70", r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.0"));

        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(nat));
        StackResource kept = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
        provisioner.provision(kept, props, ctx(NAT_ID));
        assertEquals(NAT_ID, kept.getPhysicalId());

        verify(ec2, never()).updateNatGatewaySecondaryAddresses(any(), any(), any(), any(), any());

        when(ec2.updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(), List.of(), null))
                .thenReturn(natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50"));
        StackResource changed = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
        provisioner.provision(changed, mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID),
                ctx(NAT_ID, props));
        verify(ec2).updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(), List.of(), null);
        verify(ec2).createNatGateway(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(NAT_ID, changed.getPhysicalId(), "changed secondaries keep the gateway");
        assertFalse(changed.getAttributes().containsKey(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.0"));
    }

    private static final String OUTSIDE_ALLOC = "eipalloc-0aaaaaaaaaaaaaaaa";
    private static final String OUTSIDE_PUBLIC_IP = "203.0.113.80";

    /** A gateway holding a secondary address that no template of the stack declared. */
    private static NatGateway natGatewayHoldingAnOutsideSecondary(String connectivityType) {
        NatGateway nat = natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50");
        nat.setSubnetId(SUBNET_ID);
        nat.setConnectivityType(connectivityType);
        NatGatewayAddress secondary = new NatGatewayAddress();
        secondary.setPrimary(false);
        secondary.setNetworkInterfaceId("eni-0123456789abcdef0");
        secondary.setPrivateIp("10.0.1.80");
        if ("public".equals(connectivityType)) {
            nat.setAllocationId(ALLOC_ID);
            nat.getNatGatewayAddresses().get(0).setAllocationId(ALLOC_ID);
            secondary.setAllocationId(OUTSIDE_ALLOC);
            secondary.setPublicIp(OUTSIDE_PUBLIC_IP);
        }
        nat.getNatGatewayAddresses().add(secondary);
        return nat;
    }

    private ObjectNode publicNatProps() {
        return mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID);
    }

    /**
     * A property the stack never declared keeps the value set outside it: with none of the three
     * secondary-address properties in either template, the update leaves the gateway's secondaries
     * alone, and the attributes list what it holds.
     */
    @Test
    void aNatGatewayWhoseTemplatesNeverDeclaredSecondariesKeepsTheOnesAddedOutsideTheStack() {
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of()))
                .thenReturn(List.of(natGatewayHoldingAnOutsideSecondary("public")));
        // Only reached by an implementation that clears the set: it reports a gateway with none left.
        when(ec2.updateNatGatewaySecondaryAddresses(any(), any(), any(), any(), any()))
                .thenReturn(natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50"));

        for (ProvisionContext context : List.of(ctx(NAT_ID, publicNatProps()), ctx(NAT_ID))) {
            StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
            provisioner.provision(r, publicNatProps(), context);

            assertEquals(NAT_ID, r.getPhysicalId());
            assertEquals(OUTSIDE_PUBLIC_IP, r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.0"));
        }
        verify(ec2, never()).updateNatGatewaySecondaryAddresses(any(), any(), any(), any(), any());
        verify(ec2, never()).createNatGateway(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** A JSON null counts as not declared, as {@code AWS::NoValue} does, so the set is not the stack's. */
    @Test
    void aNullSecondaryPropertyCountsAsNotDeclaredAndKeepsTheSecondariesAddedOutsideTheStack() {
        ObjectNode props = publicNatProps();
        props.putNull("SecondaryAllocationIds");
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of()))
                .thenReturn(List.of(natGatewayHoldingAnOutsideSecondary("public")));
        // Only reached by an implementation that clears the set: it reports a gateway with none left.
        when(ec2.updateNatGatewaySecondaryAddresses(any(), any(), any(), any(), any()))
                .thenReturn(natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50"));
        StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));

        provisioner.provision(r, props, ctx(NAT_ID, publicNatProps()));

        assertEquals(NAT_ID, r.getPhysicalId());
        assertEquals(OUTSIDE_PUBLIC_IP, r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.0"));
        verify(ec2, never()).updateNatGatewaySecondaryAddresses(any(), any(), any(), any(), any());
    }

    /** Each of the three properties makes the set the stack's once the previous template declared it. */
    @Test
    void droppingAnyOneOfTheSecondaryPropertiesThePreviousTemplateDeclaredClearsTheSet() {
        ObjectNode previousAlloc = publicNatProps();
        previousAlloc.putArray("SecondaryAllocationIds").add(OUTSIDE_ALLOC);
        ObjectNode previousIp = publicNatProps();
        previousIp.putArray("SecondaryPrivateIpAddresses").add("10.0.1.80");
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of()))
                .thenReturn(List.of(natGatewayHoldingAnOutsideSecondary("public")));
        when(ec2.updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(), List.of(), null))
                .thenReturn(natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50"));

        for (ObjectNode previous : List.of(previousAlloc, previousIp)) {
            StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
            provisioner.provision(r, publicNatProps(), ctx(NAT_ID, previous));

            assertEquals(NAT_ID, r.getPhysicalId(), "the gateway is kept");
            assertFalse(r.getAttributes().containsKey(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.0"));
        }
        verify(ec2, times(2)).updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(), List.of(), null);
    }

    @Test
    void droppingTheSecondaryAddressCountThePreviousTemplateDeclaredClearsTheSet() {
        ObjectNode privateNat = mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("ConnectivityType", "private");
        ObjectNode previous = privateNat.deepCopy().put("SecondaryPrivateIpAddressCount", 1);
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of()))
                .thenReturn(List.of(natGatewayHoldingAnOutsideSecondary("private")));
        when(ec2.updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(), List.of(), null))
                .thenReturn(natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50"));
        StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));

        provisioner.provision(r, privateNat, ctx(NAT_ID, previous));

        verify(ec2).updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(), List.of(), null);
        assertEquals(NAT_ID, r.getPhysicalId());
    }

    /** An explicit empty list is a declaration: it asks for no secondary, and a template that never declared one still gets it. */
    @Test
    void anExplicitlyEmptySecondaryListClearsTheSecondariesAddedOutsideTheStack() {
        ObjectNode props = publicNatProps();
        props.putArray("SecondaryAllocationIds");
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of()))
                .thenReturn(List.of(natGatewayHoldingAnOutsideSecondary("public")));
        when(ec2.updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(), List.of(), null))
                .thenReturn(natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50"));
        StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));

        provisioner.provision(r, props, ctx(NAT_ID, publicNatProps()));

        verify(ec2).updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(), List.of(), null);
        assertEquals(NAT_ID, r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.0"));
    }

    /**
     * The three properties are one address set: a template that declares only the Elastic IP list
     * manages the private-address and count properties too, so a secondary added outside the stack
     * goes when the update brings the set to what the template says.
     */
    @Test
    void aDeclaredSecondaryPropertyManagesTheWholeSetAndRemovesAnOutsideSecondary() {
        String declaredAlloc = "eipalloc-0bbbbbbbbbbbbbbbb";
        ObjectNode props = publicNatProps();
        props.putArray("SecondaryAllocationIds").add(declaredAlloc);
        NatGateway held = natGatewayHoldingAnOutsideSecondary("public");
        NatGatewayAddress declared = new NatGatewayAddress();
        declared.setPrimary(false);
        declared.setNetworkInterfaceId("eni-0123456789abcdef0");
        declared.setPrivateIp("10.0.1.81");
        declared.setAllocationId(declaredAlloc);
        declared.setPublicIp("203.0.113.81");
        held.getNatGatewayAddresses().add(declared);
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(held));
        NatGateway reconciled = natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50");
        reconciled.getNatGatewayAddresses().add(declared);
        when(ec2.updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(declaredAlloc), List.of(), null))
                .thenReturn(reconciled);
        StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));

        provisioner.provision(r, props, ctx(NAT_ID, props));

        verify(ec2).updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(declaredAlloc), List.of(), null);
        assertEquals(NAT_ID, r.getPhysicalId());
        assertEquals("203.0.113.81", r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.0"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.1"),
                "the secondary added outside the stack is gone");
    }

    /** Declaring a secondary for the first time on a kept gateway brings the set to the template's. */
    @Test
    void aSecondaryDeclaredForTheFirstTimeOnAKeptGatewayIsAppliedInPlace() {
        ObjectNode props = publicNatProps();
        props.putArray("SecondaryAllocationIds").add(OUTSIDE_ALLOC);
        NatGateway bare = natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50");
        bare.setSubnetId(SUBNET_ID);
        bare.setAllocationId(ALLOC_ID);
        bare.getNatGatewayAddresses().get(0).setAllocationId(ALLOC_ID);
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(bare));
        when(ec2.updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(OUTSIDE_ALLOC), List.of(), null))
                .thenReturn(natGatewayHoldingAnOutsideSecondary("public"));
        StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));

        provisioner.provision(r, props, ctx(NAT_ID, publicNatProps()));

        verify(ec2).updateNatGatewaySecondaryAddresses(REGION, NAT_ID, List.of(OUTSIDE_ALLOC), List.of(), null);
        assertEquals(NAT_ID, r.getPhysicalId());
        assertEquals(OUTSIDE_PUBLIC_IP, r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp.0"));
    }

    @Test
    void aPrivateNatGatewayPassesItsSecondaryAddressCount() {
        when(ec2.createNatGateway(REGION, SUBNET_ID, null, "private", null, List.of(), List.of(), "2", List.of()))
                .thenReturn(natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50"));
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");

        provisioner.provision(r, mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("ConnectivityType", "private")
                .put("SecondaryPrivateIpAddressCount", 2), ctx());

        assertEquals(NAT_ID, r.getPhysicalId());
    }

    @Test
    void aNatGatewayIsCreatedWithThePrivateIpAddressTheTemplateNames() {
        when(ec2.createNatGateway(REGION, SUBNET_ID, null, "private", "10.0.1.50", List.of(), List.of(), null, List.of()))
                .thenReturn(natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50"));
        StackResource r = resource("AWS::EC2::NatGateway", "Nat");

        provisioner.provision(r, mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("ConnectivityType", "private")
                .put("PrivateIpAddress", "10.0.1.50"), ctx());

        verify(ec2).createNatGateway(REGION, SUBNET_ID, null, "private", "10.0.1.50", List.of(), List.of(), null, List.of());
        assertEquals(NAT_ID, r.getPhysicalId());
    }

    /**
     * PrivateIpAddress is createOnly: the gateway's own address keeps it, in whatever form the
     * template writes it, and so does a template that names none. A different address replaces it.
     */
    @Test
    void aNatGatewayKeepsItsPrivateIpAddressAndAChangedOneReplacesIt() {
        NatGateway nat = natGateway(NAT_ID, "eni-0123456789abcdef0", "10.0.1.50");
        nat.setSubnetId(SUBNET_ID);
        nat.setConnectivityType("private");
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(nat));
        ObjectNode privateNat = mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("ConnectivityType", "private");
        for (ObjectNode props : List.of(privateNat.deepCopy().put("PrivateIpAddress", "10.0.1.50"),
                privateNat.deepCopy().put("PrivateIpAddress", "10.0.1.050"), privateNat)) {
            StackResource kept = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
            provisioner.provision(kept, props, ctx(NAT_ID));
            assertEquals(NAT_ID, kept.getPhysicalId());
        }
        verify(ec2, never()).createNatGateway(any(), any(), any(), any(), any(), any(), any(), any(), any());

        when(ec2.createNatGateway(REGION, SUBNET_ID, null, "private", "10.0.1.60", List.of(), List.of(), null, List.of()))
                .thenReturn(natGateway("nat-replacement", "eni-0fedcba9876543210", "10.0.1.60"));
        StackResource moved = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));
        moved = ProvisionContexts.provisionUpdate(provisioner, moved, privateNat.deepCopy().put("PrivateIpAddress", "10.0.1.60"), ctx(NAT_ID));
        assertEquals("nat-replacement", moved.getPhysicalId());
        assertEquals(NAT_ID, provisioner.updateCleanupPhysicalId(moved));
    }

    @Test
    void aNatGatewayWhoseConnectivityTypeChangedIsReplaced() {
        NatGateway nat = natGateway(NAT_ID);
        nat.setSubnetId(SUBNET_ID);
        nat.setAllocationId(ALLOC_ID);
        nat.setConnectivityType("public");
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(nat));
        NatGateway replacement = natGateway("nat-private", "eni-0fedcba9876543210", "10.0.1.11");
        when(ec2.createNatGateway(eq(REGION), eq(SUBNET_ID), isNull(), eq("private"), isNull(), eq(List.of()), eq(List.of()), isNull(), any())).thenReturn(replacement);
        StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID,
                Map.of("NatGatewayId", NAT_ID, "EniId", "eni-0123456789abcdef0"));

        r = ProvisionContexts.provisionUpdate(provisioner, r,
                mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("ConnectivityType", "private"), ctx(NAT_ID));

        assertEquals("nat-private", r.getPhysicalId());
        assertEquals(NAT_ID, provisioner.updateCleanupPhysicalId(r));
        // The update arrives with the displaced gateway's attributes; its interface goes with it.
        assertEquals("eni-0fedcba9876543210", r.getAttributes().get("EniId"));
    }

    @Test
    void natGatewayTagsGoThroughItsCreateCall() {
        NatGateway nat = natGateway(NAT_ID);
        when(ec2.createNatGateway(eq(REGION), eq(SUBNET_ID), eq(ALLOC_ID), eq("public"), isNull(), eq(List.of()), eq(List.of()), isNull(), any())).thenReturn(nat);

        provisioner.provision(resource("AWS::EC2::NatGateway", "Nat"),
                withTags(mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID), "Name", "nat"), ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> tags = ArgumentCaptor.forClass(List.class);
        verify(ec2).createNatGateway(eq(REGION), eq(SUBNET_ID), eq(ALLOC_ID), eq("public"), isNull(), eq(List.of()), eq(List.of()), isNull(), tags.capture());
        assertEquals(List.of("Name=nat"), pairs(tags.getValue()));
        verify(ec2, never()).createTags(any(), any(), any());
    }

    @Test
    void aReusedSubnetDropsTheTagKeysTheTemplateRemovedAndWritesTheRest() {
        Subnet current = subnet();
        carries(SUBNET_ID, List.of(new Tag("Name", "old"), new Tag("team", "net"),
                new Tag("aws:cloudformation:stack-id", "stack"), new Tag("AWS:service", "owner")));
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), "Name", "new");

        provisioner.provision(r, props, ctx(SUBNET_ID, withTags(mapper.createObjectNode(), "Name", "old", "team", "net")));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> removed = ArgumentCaptor.forClass(List.class);
        verify(ec2).deleteTags(eq(REGION), eq(List.of(SUBNET_ID)), removed.capture());
        assertEquals(List.of("team=net"), pairs(removed.getValue()));
        assertEquals(List.of("Name=new"), tagsWritten(SUBNET_ID));
    }

    @Test
    void aRollbackPutsATagWithNoValueBackWithoutOne() {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        carries(RTB_ID, List.of(new Tag("marker", null)));
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID));

        provisioner.provision(r, withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "marker", "set"),
                ctx(RTB_ID, withTags(mapper.createObjectNode(), "marker", "")));
        assertEquals("set", liveTags.get(RTB_ID).get("marker"));

        assertTrue(provisioner.rollbackUpdate(r));

        assertTrue(liveTags.get(RTB_ID).containsKey("marker"));
        assertEquals(null, liveTags.get(RTB_ID).get("marker"), "not the text \"null\"");
    }

    @Test
    void aSnapshotFromBeforeTheSharedHelperStillRollsBack() {
        carries(RTB_ID, List.of(new Tag("Name", "new"), new Tag("env", "test"), new Tag("cost-center", "outside")));
        ObjectNode snapshot = mapper.createObjectNode().put("region", REGION).put("entityId", RTB_ID);
        snapshot.putObject("tags").put("Name", "old").put("team", "net");
        snapshot.putArray("appliedKeys").add("Name").add("env");
        snapshot.put("tagKeys", "[\"Name\",\"team\"]");
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID,
                Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR, snapshot.toString(),
                Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR, "[\"Name\",\"env\"]"));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(Map.of("Name", "old", "team", "net", "cost-center", "outside"), liveTags.get(RTB_ID));
        assertEquals("[\"Name\",\"team\"]", r.getAttributes().get(Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void aTagChangeOnAReusedEntityIsRolledBackToThePriorTags() {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        carries(RTB_ID, List.of(new Tag("Name", "old"), new Tag("team", "net"),
                new Tag("aws:cloudformation:stack-id", "stack")));
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID));

        provisioner.provision(r, withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "Name", "new", "env", "test"),
                ctx(RTB_ID, withTags(mapper.createObjectNode(), "Name", "old", "team", "net")));
        assertTrue(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR), "the prior tags are snapshotted");
        assertEquals("[\"Name\",\"env\"]", r.getAttributes().get(Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> removed = ArgumentCaptor.forClass(List.class);
        verify(ec2, Mockito.times(2)).deleteTags(eq(REGION), eq(List.of(RTB_ID)), removed.capture());
        assertEquals(List.of("env=test"), pairs(removed.getAllValues().get(1)), "the key the update added is removed");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> written = ArgumentCaptor.forClass(List.class);
        verify(ec2, Mockito.times(2)).createTags(eq(REGION), eq(List.of(RTB_ID)), written.capture());
        assertEquals(List.of("Name=old", "team=net"), pairs(written.getAllValues().get(1)), "the prior tags are written back");
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR),
                "the record goes back to what it was: absent, from before records were kept");
    }

    @Test
    void anUnchangedReuseLeavesNoSnapshotAndRollsBackAsComplete() {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        carries(RTB_ID, List.of(new Tag("Name", "same")));
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID));

        provisioner.provision(r, withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "Name", "same"),
                ctx(RTB_ID, withTags(mapper.createObjectNode(), "Name", "same")));

        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(ec2, never()).deleteTags(any(), any(), any());
    }

    @Test
    void aTagAddedOutsideTheStackSurvivesAChangeAndADropOfTheTemplateTags() {
        List<Tag> live = List.of(new Tag("team", "net"), new Tag("CostCenter", "42"));
        JsonNode previous = withTags(mapper.createObjectNode(), "team", "net");

        List<StackResource> changed = reusedEntitiesCarrying(live);
        provisioner.provision(changed.get(1), withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "env", "test"),
                ctx(RTB_ID, previous));

        ArgumentCaptor<List<Tag>> removed = ArgumentCaptor.captor();
        verify(ec2).deleteTags(eq(REGION), eq(List.of(RTB_ID)), removed.capture());
        assertEquals(List.of("team=net"), pairs(removed.getValue()), "only the key the stack wrote goes");
        assertEquals(List.of("env=test"), tagsWritten(RTB_ID));

        updateWithoutTags(List.of(changed.get(0), resource("AWS::EC2::RouteTable", "Unused"), changed.get(2),
                changed.get(3), changed.get(4)), previous, false);
        for (String id : List.of(SUBNET_ID, IGW_ID, NAT_ID, ALLOC_ID)) {
            ArgumentCaptor<List<Tag>> dropped = ArgumentCaptor.captor();
            verify(ec2).deleteTags(eq(REGION), eq(List.of(id)), dropped.capture());
            assertEquals(List.of("team=net"), pairs(dropped.getValue()), id);
        }
    }

    @Test
    void theRecordedKeysDecideWhatAnUpdateRemovesNotThePreviousTemplate() {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        carries(RTB_ID, List.of(new Tag("team", "net"), new Tag("stage", "prod")));
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID,
                Map.of("RouteTableId", RTB_ID, Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]"));

        // The previous template names "stage" too, but the last deployment recorded only "team".
        provisioner.provision(r, withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "env", "test"),
                ctx(RTB_ID, withTags(mapper.createObjectNode(), "team", "net", "stage", "prod")));

        ArgumentCaptor<List<Tag>> removed = ArgumentCaptor.captor();
        verify(ec2).deleteTags(eq(REGION), eq(List.of(RTB_ID)), removed.capture());
        assertEquals(List.of("team=net"), pairs(removed.getValue()));
        assertEquals("[\"env\"]", r.getAttributes().get(Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("[\"team\"]", r.getAttributes().get(Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR),
                "a rollback puts the record back with the tags");
    }

    @Test
    void completingOrClearingAnUpdateDropsTheSnapshot() {
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR, "{}"));
        provisioner.completeUpdate(r);
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        r.getAttributes().put(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR, "{}");
        provisioner.clearUpdate(r);
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aTemplateWithoutTagsLeavesExistingTagsAlone() {
        Subnet current = subnet();
        carries(SUBNET_ID, List.of(new Tag("Name", "kept")));
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), ctx(SUBNET_ID));

        verify(ec2, never()).deleteTags(any(), any(), any());
        verify(ec2, never()).createTags(any(), any(), any());
    }

    /** Stubs one reused entity of each taggable type, every one carrying the given tags, and returns their resources. */
    private List<StackResource> reusedEntitiesCarrying(List<Tag> tags) {
        Subnet subnet = subnet();
        carries(SUBNET_ID, tags);
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(subnet));
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        carries(RTB_ID, tags);
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        InternetGateway igw = new InternetGateway();
        igw.setInternetGatewayId(IGW_ID);
        carries(IGW_ID, tags);
        when(ec2.describeInternetGateways(REGION, List.of(IGW_ID), Map.of())).thenReturn(List.of(igw));
        NatGateway nat = natGateway(NAT_ID);
        nat.setSubnetId(SUBNET_ID);
        nat.setAllocationId(ALLOC_ID);
        carries(NAT_ID, tags);
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(nat));
        Address addr = new Address();
        addr.setAllocationId(ALLOC_ID);
        addr.setPublicIp(PUBLIC_IP);
        carries(ALLOC_ID, tags);
        when(ec2.describeAddresses(REGION, List.of(ALLOC_ID), Map.of())).thenReturn(List.of(addr));
        return List.of(
                prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID)),
                prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID)),
                prior("AWS::EC2::InternetGateway", "Igw", IGW_ID, Map.of("InternetGatewayId", IGW_ID)),
                prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID)),
                prior("AWS::EC2::EIP", "Eip", PUBLIC_IP, Map.of("AllocationId", ALLOC_ID, "PublicIp", PUBLIC_IP)));
    }

    /** Updates each of those resources to a template that has no Tags, after {@code previous} as the prior properties. */
    private void updateWithoutTags(List<StackResource> resources, JsonNode previous) {
        updateWithoutTags(resources, previous, true);
    }

    private void updateWithoutTags(List<StackResource> resources, JsonNode previous, boolean routeTable) {
        provisioner.provision(resources.get(0), mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"),
                ctx(SUBNET_ID, previous));
        if (routeTable) {
            provisioner.provision(resources.get(1), mapper.createObjectNode().put("VpcId", VPC_ID), ctx(RTB_ID, previous));
        }
        provisioner.provision(resources.get(2), mapper.createObjectNode(), ctx(IGW_ID, previous));
        provisioner.provision(resources.get(3),
                mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID), ctx(NAT_ID, previous));
        provisioner.provision(resources.get(4), mapper.createObjectNode(), ctx(PUBLIC_IP, previous));
    }

    @Test
    void droppingTheTagsThePreviousTemplateDeclaredRemovesThemFromEveryTaggableType() {
        List<StackResource> resources = reusedEntitiesCarrying(List.of(new Tag("team", "net"),
                new Tag("aws:cloudformation:stack-id", "stack")));

        updateWithoutTags(resources, withTags(mapper.createObjectNode(), "team", "net"));

        for (String id : List.of(SUBNET_ID, RTB_ID, IGW_ID, NAT_ID, ALLOC_ID)) {
            ArgumentCaptor<List<Tag>> removed = ArgumentCaptor.captor();
            verify(ec2).deleteTags(eq(REGION), eq(List.of(id)), removed.capture());
            assertEquals(List.of("team=net"), pairs(removed.getValue()), id);
        }
        verify(ec2, never()).createTags(any(), any(), any());
    }

    @Test
    void tagsNoTemplateEverDeclaredStayOnEveryTaggableType() {
        List<StackResource> resources = reusedEntitiesCarrying(List.of(new Tag("owner", "ops")));

        updateWithoutTags(resources, mapper.createObjectNode());

        verify(ec2, never()).deleteTags(any(), any(), any());
        verify(ec2, never()).createTags(any(), any(), any());
    }

    @Test
    void aStackRolledBackAfterItsTagsWereClearedGetsThemBack() {
        List<StackResource> resources = reusedEntitiesCarrying(List.of(new Tag("team", "net"), new Tag("Name", "rt")));

        updateWithoutTags(resources, withTags(mapper.createObjectNode(), "team", "net"));
        StackResource routeTable = resources.get(1);
        assertTrue(routeTable.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        assertTrue(provisioner.rollbackUpdate(routeTable));

        ArgumentCaptor<List<Tag>> written = ArgumentCaptor.captor();
        verify(ec2).createTags(eq(REGION), eq(List.of(RTB_ID)), written.capture());
        assertEquals(List.of("team=net"), pairs(written.getValue()), "Name was never the stack's, so it was never touched");
        assertFalse(routeTable.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aFailedSubnetAttributeChangeAfterTheTagsWereClearedPutsThemBack() {
        Subnet current = subnet();
        current.setMapPublicIpOnLaunch(true);
        carries(SUBNET_ID, List.of(new Tag("team", "net")));
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        doThrow(new AwsException("InvalidParameterValue", "nope", 400))
                .when(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "false");
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        JsonNode previous = withTags(mapper.createObjectNode().put("MapPublicIpOnLaunch", true), "team", "net");

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), ctx(SUBNET_ID, previous)));

        verify(ec2).deleteTags(eq(REGION), eq(List.of(SUBNET_ID)), any());
        assertEquals(List.of("team=net"), tagsWritten(SUBNET_ID));
        verify(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "true");
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void droppingMapPublicIpOnLaunchThePreviousTemplateDeclaredTurnsItOffAndARollbackTurnsItOn() {
        Subnet current = subnet();
        current.setMapPublicIpOnLaunch(true);
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        JsonNode previous = mapper.createObjectNode().put("MapPublicIpOnLaunch", true);

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"),
                ctx(SUBNET_ID, previous));

        verify(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "false");
        assertTrue(provisioner.rollbackUpdate(r));
        verify(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "true");
    }

    @Test
    void aSubnetWhoseTemplatesNeverDeclaredMapPublicIpOnLaunchKeepsTheValueItCarries() {
        Subnet current = subnet();
        current.setMapPublicIpOnLaunch(true);
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"),
                ctx(SUBNET_ID, mapper.createObjectNode().put("VpcId", VPC_ID)));

        verify(ec2, never()).modifySubnetAttribute(any(), any(), any(), any());
    }

    @Test
    void requiredPropertiesAreValidatedBeforeAnyServiceCall() {
        record Case(String type, ObjectNode props, String expected) { }
        List<Case> cases = List.of(
                new Case("AWS::EC2::Subnet", mapper.createObjectNode().put("CidrBlock", "10.0.1.0/24"), "AWS::EC2::Subnet requires VpcId"),
                new Case("AWS::EC2::RouteTable", mapper.createObjectNode(), "AWS::EC2::RouteTable requires VpcId"),
                new Case("AWS::EC2::SubnetRouteTableAssociation", mapper.createObjectNode().put("SubnetId", SUBNET_ID),
                        "AWS::EC2::SubnetRouteTableAssociation requires RouteTableId"),
                new Case("AWS::EC2::SubnetRouteTableAssociation", mapper.createObjectNode().put("RouteTableId", RTB_ID),
                        "AWS::EC2::SubnetRouteTableAssociation requires SubnetId"),
                new Case("AWS::EC2::VPCCidrBlock", mapper.createObjectNode().put("CidrBlock", "100.64.0.0/16"),
                        "AWS::EC2::VPCCidrBlock requires VpcId"),
                new Case("AWS::EC2::NatGateway", mapper.createObjectNode().put("AllocationId", ALLOC_ID), "AWS::EC2::NatGateway requires SubnetId"),
                new Case("AWS::EC2::Route", mapper.createObjectNode().put("DestinationCidrBlock", "0.0.0.0/0"), "AWS::EC2::Route requires RouteTableId"),
                new Case("AWS::EC2::Route", mapper.createObjectNode().put("RouteTableId", RTB_ID),
                        "AWS::EC2::Route requires exactly one of DestinationCidrBlock, DestinationIpv6CidrBlock or DestinationPrefixListId"),
                new Case("AWS::EC2::Route", mapper.createObjectNode().put("RouteTableId", RTB_ID).put("DestinationCidrBlock", "0.0.0.0/0").put("DestinationIpv6CidrBlock", "::/0"),
                        "AWS::EC2::Route requires exactly one of DestinationCidrBlock, DestinationIpv6CidrBlock or DestinationPrefixListId"));
        for (Case c : cases) {
            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(c.type(), "R"), c.props(), ctx()), c.expected());
            assertEquals("ValidationError", e.getErrorCode());
            assertEquals(c.expected(), e.getMessage());
        }
        verify(ec2, never()).createSubnet(any(), any(), any(), any(), any(), any());
        verify(ec2, never()).createRouteTable(any(), any());
        verify(ec2, never()).associateRouteTable(any(), any(), any());
        verify(ec2, never()).associateVpcCidrBlock(any(), any(), any());
        verify(ec2, never()).createRoute(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        verify(ec2, never()).createNatGateway(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aNonCanonicalIpv4DestinationIsKeyedByItsCanonicalFormAndReusedAsSuch() {
        StackResource created = resource("AWS::EC2::Route", "Default");
        provisioner.provision(created, mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationCidrBlock", "10.40.0.18/24").put("GatewayId", IGW_ID), ctx());
        assertEquals(RTB_ID + "|10.40.0.0/24", created.getPhysicalId(), "the id carries the canonical CIDR the service stores");
        assertEquals("10.40.0.0/24", created.getAttributes().get("CidrBlock"));
        verify(ec2).createRoute(REGION, RTB_ID, "10.40.0.18/24", null, null, IGW_ID, null, null, null, null, null, null);

        Route stored = new Route();
        stored.setDestinationCidrBlock("10.40.0.0/24");
        stored.setGatewayId(IGW_ID);
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setRoutes(List.of(stored));
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        StackResource updated = prior("AWS::EC2::Route", "Default", RTB_ID + "|10.40.0.0/24", Map.of("CidrBlock", "10.40.0.0/24"));
        provisioner.provision(updated, mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationCidrBlock", "10.40.0.18/24").put("GatewayId", IGW_ID), ctx(RTB_ID + "|10.40.0.0/24"));
        verify(ec2).replaceRoute(REGION, RTB_ID, "10.40.0.18/24", null, null, IGW_ID, null, null, null, null, null, false);
        verify(ec2, Mockito.times(1)).createRoute(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
        assertEquals(RTB_ID + "|10.40.0.0/24", updated.getPhysicalId());
    }

    @Test
    void aFailedStepAfterACreateDeletesWhatWasJustCreatedAndPropagates() {
        when(ec2.createSubnet(eq(REGION), eq(VPC_ID), eq("10.0.1.0/24"), isNull(), isNull(), isNull())).thenReturn(subnet());
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        when(ec2.createRouteTable(REGION, VPC_ID)).thenReturn(rt);
        InternetGateway igw = new InternetGateway();
        igw.setInternetGatewayId(IGW_ID);
        when(ec2.createInternetGateway(REGION)).thenReturn(igw);
        Address addr = new Address();
        addr.setAllocationId(ALLOC_ID);
        addr.setPublicIp(PUBLIC_IP);
        when(ec2.allocateAddress(REGION)).thenReturn(addr);
        doThrow(new AwsException("TagLimitExceeded", "too many tags", 400)).when(ec2).createTags(any(), any(), any());

        for (Map.Entry<String, ObjectNode> attempt : List.of(
                Map.entry("AWS::EC2::Subnet", withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), "k", "v")),
                Map.entry("AWS::EC2::RouteTable", withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "k", "v")),
                Map.entry("AWS::EC2::InternetGateway", withTags(mapper.createObjectNode(), "k", "v")),
                Map.entry("AWS::EC2::EIP", withTags(mapper.createObjectNode(), "k", "v")))) {
            AwsException e = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource(attempt.getKey(), "R"), attempt.getValue(), ctx()), attempt.getKey());
            assertEquals("TagLimitExceeded", e.getErrorCode());
        }
        verify(ec2).deleteSubnet(REGION, SUBNET_ID);
        verify(ec2).deleteRouteTable(REGION, RTB_ID);
        verify(ec2).deleteInternetGateway(REGION, IGW_ID);
        verify(ec2).releaseAddress(REGION, ALLOC_ID);
    }

    @Test
    void aSuccessfulCreateLeavesNoRollbackOwnedMarker() {
        when(ec2.createSubnet(eq(REGION), eq(VPC_ID), eq("10.0.1.0/24"), isNull(), isNull(), isNull())).thenReturn(subnet());
        StackResource r = resource("AWS::EC2::Subnet", "Subnet");

        provisioner.provision(r, withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), "k", "v"), ctx());

        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aFailedUndoOfACreateLeavesTheEntityRollbackOwnedAndReportsTheReason() {
        when(ec2.createSubnet(eq(REGION), eq(VPC_ID), eq("10.0.1.0/24"), isNull(), isNull(), isNull())).thenReturn(subnet());
        doThrow(new AwsException("TagLimitExceeded", "too many tags", 400)).when(ec2).createTags(any(), any(), any());
        doThrow(new AwsException("DependencyViolation", "in use", 400)).when(ec2).deleteSubnet(REGION, SUBNET_ID);
        StackResource r = resource("AWS::EC2::Subnet", "Subnet");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), "k", "v"), ctx()));

        assertEquals("TagLimitExceeded", e.getErrorCode());
        assertEquals(1, e.getSuppressed().length);
        assertEquals(SUBNET_ID, r.getPhysicalId(), "the id stays so the engine's rollback can delete it");
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertTrue(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR).contains("Could not remove " + SUBNET_ID));
    }

    @Test
    void aReplacementThatCouldNotBeRemovedAfterAFailedStepIsOwedToTheNextCleanup() {
        Subnet current = subnet();
        current.setCidrBlock("10.0.1.0/24");
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        Subnet replacement = subnet();
        replacement.setSubnetId("subnet-replacement");
        when(ec2.createSubnet(REGION, VPC_ID, "10.0.2.0/24", "us-east-1a", null, null)).thenReturn(replacement);
        doThrow(new AwsException("TagLimitExceeded", "too many tags", 400)).when(ec2).createTags(any(), any(), any());
        doThrow(new AwsException("DependencyViolation", "in use", 400)).when(ec2).deleteSubnet(REGION, "subnet-replacement");
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.2.0/24").put("AvailabilityZone", "us-east-1a"), "k", "v");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx(SUBNET_ID)));

        assertTrue(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR).contains("Could not remove subnet-replacement"));
        assertTrue(provisioner.hasReplacementUpdate(r), "the replacement is listed in the attempt's cleanup record");
        // The engine restores the previous resource and carries the record across (mergeFailedUpdateResourceTracking).
        StackResource previous = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ReplacementCleanup.mergeDisplaced(previous, r);
        assertEquals("subnet-replacement", provisioner.updateCleanupPhysicalId(previous), "the replacement stays owed a delete");
        provisioner.completeUpdate(previous);
        verify(ec2, Mockito.times(2)).deleteSubnet(REGION, "subnet-replacement");
    }

    @Test
    void aFreshCreateThatCouldNotBeRemovedRecordsNoCleanupEntry() {
        when(ec2.createSubnet(eq(REGION), eq(VPC_ID), eq("10.0.1.0/24"), isNull(), isNull(), isNull())).thenReturn(subnet());
        doThrow(new AwsException("TagLimitExceeded", "too many tags", 400)).when(ec2).createTags(any(), any(), any());
        doThrow(new AwsException("DependencyViolation", "in use", 400)).when(ec2).deleteSubnet(REGION, SUBNET_ID);
        StackResource r = resource("AWS::EC2::Subnet", "Subnet");

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), "k", "v"), ctx()));

        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR), "the engine's create rollback owns it");
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aFailedRestoreOfAReusedEntityKeepsTheSnapshotAndReportsTheReason() {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        carries(RTB_ID, List.of(new Tag("Name", "old")));
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        // Two distinct instances: the attempt's failure and the restore's, since a throwable cannot suppress itself.
        doThrow(new AwsException("TagLimitExceeded", "too many tags", 400))
                .doThrow(new AwsException("TagLimitExceeded", "still too many tags", 400))
                .when(ec2).createTags(eq(REGION), eq(List.of(RTB_ID)), any());
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "Name", "new"), ctx(RTB_ID)));

        assertEquals("TagLimitExceeded", e.getErrorCode());
        assertEquals(1, e.getSuppressed().length);
        assertTrue(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR), "the snapshot is kept");
        assertTrue(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR).contains("Could not restore " + RTB_ID));
        verify(ec2, never()).deleteRouteTable(any(), any());
    }

    @Test
    void aFailureMidWayThroughAnInPlaceTagChangePutsThePriorTagsBack() {
        RouteTable rt = new RouteTable();
        rt.setRouteTableId(RTB_ID);
        rt.setVpcId(VPC_ID);
        carries(RTB_ID, List.of(new Tag("Name", "old"), new Tag("team", "net")));
        when(ec2.describeRouteTables(REGION, List.of(RTB_ID), Map.of())).thenReturn(List.of(rt));
        // deleteTags (of "team") succeeds, then the createTags of the new set throws; the restore's createTags succeeds.
        doThrow(new AwsException("TagLimitExceeded", "too many tags", 400)).doNothing()
                .when(ec2).createTags(eq(REGION), eq(List.of(RTB_ID)), any());
        StackResource r = prior("AWS::EC2::RouteTable", "Rtb", RTB_ID, Map.of("RouteTableId", RTB_ID));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(mapper.createObjectNode().put("VpcId", VPC_ID), "Name", "new", "env", "test"),
                ctx(RTB_ID, withTags(mapper.createObjectNode(), "Name", "old", "team", "net"))));

        assertEquals("TagLimitExceeded", e.getErrorCode());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> written = ArgumentCaptor.forClass(List.class);
        verify(ec2, Mockito.times(2)).createTags(eq(REGION), eq(List.of(RTB_ID)), written.capture());
        assertEquals(List.of("Name=old", "team=net"), pairs(written.getAllValues().get(1)), "the prior tags are put back");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> removed = ArgumentCaptor.forClass(List.class);
        verify(ec2).deleteTags(eq(REGION), eq(List.of(RTB_ID)), removed.capture());
        assertEquals(List.of("team=net"), pairs(removed.getValue()), "the key the failed update never wrote needs no removal");
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR), "a successful restore reports nothing");
        verify(ec2, never()).deleteRouteTable(any(), any());
    }

    @Test
    void aFailedSubnetAttributeChangeAfterTagsPutsTheTagsBack() {
        Subnet current = subnet();
        carries(SUBNET_ID, List.of(new Tag("Name", "old")));
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(current));
        doThrow(new AwsException("InvalidParameterValue", "nope", 400))
                .when(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "true");
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));
        ObjectNode props = withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24")
                .put("MapPublicIpOnLaunch", true), "Name", "new");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx(SUBNET_ID)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> written = ArgumentCaptor.forClass(List.class);
        verify(ec2, Mockito.times(2)).createTags(eq(REGION), eq(List.of(SUBNET_ID)), written.capture());
        assertEquals(List.of("Name=old"), pairs(written.getAllValues().get(1)));
        // the snapshot recorded the prior value before the flip was attempted, so the restore writes it back
        verify(ec2).modifySubnetAttribute(REGION, SUBNET_ID, "mapPublicIpOnLaunch", "false");
        verify(ec2, Mockito.times(2)).modifySubnetAttribute(any(), any(), any(), any());
        verify(ec2, never()).deleteSubnet(any(), any());
    }

    @Test
    void aFailedRouteRetargetPutsThePriorTargetBack() {
        stubTableOf(route("0.0.0.0/0", route -> route.setGatewayId(IGW_ID)));
        doThrow(new AwsException("InvalidNatGatewayID.NotFound", "gone", 400)).doNothing()
                .when(ec2).replaceRoute(eq(REGION), eq(RTB_ID), eq("0.0.0.0/0"), isNull(), isNull(), any(), any(), any(), any(),
                        any(), any(), anyBoolean());
        StackResource r = prior("AWS::EC2::Route", "Default", RTB_ID + "|0.0.0.0/0", Map.of("CidrBlock", "0.0.0.0/0"));

        assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode().put("RouteTableId", RTB_ID)
                .put("DestinationCidrBlock", "0.0.0.0/0").put("NatGatewayId", NAT_ID), ctx(RTB_ID + "|0.0.0.0/0")));

        verify(ec2).replaceRoute(REGION, RTB_ID, "0.0.0.0/0", null, null, null, NAT_ID, null, null, null, null, false);
        verify(ec2).replaceRoute(REGION, RTB_ID, "0.0.0.0/0", null, null, IGW_ID, null, null, null, null, null, false);
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aFailedNatGatewayTagChangePutsThePriorTagsBack() {
        NatGateway nat = natGateway(NAT_ID);
        nat.setSubnetId(SUBNET_ID);
        nat.setAllocationId(ALLOC_ID);
        carries(NAT_ID, List.of(new Tag("Name", "old")));
        when(ec2.describeNatGateways(REGION, List.of(NAT_ID), Map.of())).thenReturn(List.of(nat));
        doThrow(new AwsException("TagLimitExceeded", "too many tags", 400)).doNothing()
                .when(ec2).createTags(eq(REGION), eq(List.of(NAT_ID)), any());
        StackResource r = prior("AWS::EC2::NatGateway", "Nat", NAT_ID, Map.of("NatGatewayId", NAT_ID));

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(mapper.createObjectNode().put("SubnetId", SUBNET_ID).put("AllocationId", ALLOC_ID), "Name", "new"), ctx(NAT_ID)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> written = ArgumentCaptor.forClass(List.class);
        verify(ec2, Mockito.times(2)).createTags(eq(REGION), eq(List.of(NAT_ID)), written.capture());
        assertEquals(List.of("Name=old"), pairs(written.getAllValues().get(1)));
        verify(ec2, never()).deleteNatGateway(any(), any());
    }

    @Test
    void aFailedStepOnAReusedEntityLeavesItAlone() {
        when(ec2.describeSubnets(REGION, List.of(SUBNET_ID), Map.of())).thenReturn(List.of(subnet()));
        doThrow(new AwsException("TagLimitExceeded", "too many tags", 400)).when(ec2).createTags(any(), any(), any());
        StackResource r = prior("AWS::EC2::Subnet", "Subnet", SUBNET_ID, Map.of("SubnetId", SUBNET_ID));

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(mapper.createObjectNode().put("VpcId", VPC_ID).put("CidrBlock", "10.0.1.0/24"), "k", "v"), ctx(SUBNET_ID)));

        verify(ec2, never()).deleteSubnet(any(), any());
    }

    private static ManagedPrefixList prefixList(long version, int maxEntries, PrefixListEntry... entries) {
        ManagedPrefixList list = new ManagedPrefixList();
        list.setPrefixListId(PREFIX_LIST_ID);
        list.setPrefixListName("firewall");
        list.setPrefixListArn("arn:aws:ec2:us-east-1:000000000000:prefix-list/" + PREFIX_LIST_ID);
        list.setOwnerId("000000000000");
        list.setAddressFamily("IPv4");
        list.setMaxEntries(maxEntries);
        list.setVersion(version);
        list.getEntriesByVersion().put(String.valueOf(version), List.of(entries));
        return list;
    }

    /** PrefixList properties with the given capacity and entries, each a CIDR followed by its description. */
    private ObjectNode prefixListProps(int maxEntries, String... cidrsAndDescriptions) {
        ObjectNode props = mapper.createObjectNode().put("PrefixListName", "firewall").put("AddressFamily", "IPv4")
                .put("MaxEntries", maxEntries);
        ArrayNode entries = props.putArray("Entries");
        for (int i = 0; i + 1 < cidrsAndDescriptions.length; i += 2) {
            entries.addObject().put("Cidr", cidrsAndDescriptions[i]).put("Description", cidrsAndDescriptions[i + 1]);
        }
        return props;
    }

    private static List<String> entryPairs(List<PrefixListEntry> entries) {
        return entries.stream().map(entry -> entry.getCidr() + "=" + entry.getDescription()).toList();
    }

    /** DescribeManagedPrefixLists answers with each state in turn, then keeps answering with the last. */
    private void describesPrefixList(ManagedPrefixList first, ManagedPrefixList... then) {
        OngoingStubbing<List<ManagedPrefixList>> answers =
                when(ec2.describeManagedPrefixLists(REGION, List.of(PREFIX_LIST_ID), Map.of())).thenReturn(List.of(first));
        for (ManagedPrefixList next : then) {
            answers = answers.thenReturn(List.of(next));
        }
    }

    @Test
    void prefixListUsesTheEc2IdAndItsFourRegistryAttributes() {
        ManagedPrefixList created = prefixList(1, 2, new PrefixListEntry("192.0.2.19/24", "office"));
        when(ec2.createManagedPrefixList(eq(REGION), eq("firewall"), eq("IPv4"), eq(2), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EC2::PrefixList", "Firewall");

        provisioner.provision(r, withTags(prefixListProps(2, "192.0.2.19/24", "office"), "team", "network"), ctx());

        assertEquals(PREFIX_LIST_ID, r.getPhysicalId());
        assertEquals(Map.of("PrefixListId", PREFIX_LIST_ID, "Arn", created.getPrefixListArn(),
                "OwnerId", "000000000000", "Version", "1",
                Ec2NetworkCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]"), r.getAttributes());
        ArgumentCaptor<List<PrefixListEntry>> entries = ArgumentCaptor.captor();
        verify(ec2).createManagedPrefixList(eq(REGION), eq("firewall"), eq("IPv4"), eq(2), entries.capture(), eq(List.of()));
        assertEquals(List.of("192.0.2.19/24=office"), entryPairs(entries.getValue()), "a CIDR is passed on as written");
        assertEquals(List.of("team=network"), tagsWritten(PREFIX_LIST_ID), "tags go through CreateTags, which checks them");
    }

    @Test
    void prefixListRequiredPropertiesAreValidatedBeforeAnyServiceCall() {
        record Case(ObjectNode props, String expected) { }
        List<Case> cases = List.of(
                new Case(prefixListProps(1).without("PrefixListName"), "AWS::EC2::PrefixList requires PrefixListName"),
                new Case(prefixListProps(1).without("AddressFamily"), "AWS::EC2::PrefixList requires AddressFamily"),
                new Case(prefixListProps(1).without("MaxEntries"), "AWS::EC2::PrefixList requires MaxEntries"),
                new Case(prefixListProps(1).put("MaxEntries", "ten"), "Value of property MaxEntries must be an integer."),
                new Case(prefixListProps(1).put("MaxEntries", ""), "Value of property MaxEntries must be an integer."),
                new Case(withEntry(prefixListProps(1), mapper.createObjectNode().put("Description", "no cidr")),
                        "AWS::EC2::PrefixList requires Entries.Cidr"));
        for (Case c : cases) {
            AwsException e = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource("AWS::EC2::PrefixList", "Firewall"), c.props(), ctx()), c.expected());
            assertEquals("ValidationError", e.getErrorCode());
            assertEquals(c.expected(), e.getMessage());
        }
        verify(ec2, never()).createManagedPrefixList(any(), any(), any(), any(), any(), any());
    }

    private static ObjectNode withEntry(ObjectNode props, ObjectNode entry) {
        ((ArrayNode) props.get("Entries")).add(entry);
        return props;
    }

    @Test
    void prefixListDeleteToleratesOnlyItsOwnNotFoundCode() {
        provisioner.delete("AWS::EC2::PrefixList", PREFIX_LIST_ID, REGION);
        verify(ec2).deleteManagedPrefixList(REGION, PREFIX_LIST_ID);

        doThrow(new AwsException("InvalidPrefixListID.NotFound", "gone", 400)).when(ec2).deleteManagedPrefixList(REGION, "pl-gone");
        assertDoesNotThrow(() -> provisioner.delete("AWS::EC2::PrefixList", "pl-gone", REGION));
        doThrow(new AwsException("DependencyViolation", "in use", 400)).when(ec2).deleteManagedPrefixList(REGION, "pl-busy");
        AwsException e = assertThrows(AwsException.class, () -> provisioner.delete("AWS::EC2::PrefixList", "pl-busy", REGION));
        assertEquals("DependencyViolation", e.getErrorCode());
    }

    @Test
    void aChangedDescriptionIsAddedBackByASecondCallAfterTheFirstCarriesTheRestAndARollbackDoesTheSame() {
        ManagedPrefixList changed = prefixList(3, 3, new PrefixListEntry("192.0.2.0/24", "head office"),
                new PrefixListEntry("198.51.100.0/24", "branch"));
        describesPrefixList(prefixList(1, 3, OFFICE), changed, changed);
        when(ec2.modifyManagedPrefixList(eq(REGION), eq(PREFIX_LIST_ID), any(), any(), any(), any(), any()))
                .thenReturn(prefixList(2, 3), changed, prefixList(4, 3), prefixList(5, 3, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID,
                Map.of("PrefixListId", PREFIX_LIST_ID, "Version", "1"));

        provisioner.provision(r, prefixListProps(3, "192.0.2.0/24", "head office", "198.51.100.0/24", "branch"),
                ctx(PREFIX_LIST_ID));

        assertEquals(PREFIX_LIST_ID, r.getPhysicalId());
        assertEquals("3", r.getAttributes().get("Version"));
        assertEquals(List.of(
                "version=1 name=firewall max=null add=[198.51.100.0/24=branch] remove=[192.0.2.0/24]",
                "version=2 name=null max=null add=[192.0.2.0/24=head office] remove=[]"),
                modifyCalls(), "EC2 refuses one call that removes and adds the same CIDR");

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(List.of(
                "version=3 name=firewall max=null add=[] remove=[198.51.100.0/24, 192.0.2.0/24]",
                "version=4 name=null max=null add=[192.0.2.0/24=office] remove=[]"),
                modifyCalls().subList(2, 4));
        assertEquals("5", r.getAttributes().get("Version"), "the restore makes new versions, and Version follows them");
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aCidrWrittenWithHostBitsIsMatchedByBlockWhenItsDescriptionChanges() {
        describesPrefixList(prefixList(1, 2, new PrefixListEntry("192.0.2.19/24", "office")));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));
        when(ec2.modifyManagedPrefixList(eq(REGION), eq(PREFIX_LIST_ID), any(), any(), any(), any(), any()))
                .thenReturn(prefixList(2, 2), prefixList(3, 2, new PrefixListEntry("192.0.2.0/24", "head office")));

        provisioner.provision(r, prefixListProps(2, "192.0.2.0/24", "head office"), ctx(PREFIX_LIST_ID));

        assertEquals(List.of(
                "version=1 name=firewall max=null add=[] remove=[192.0.2.19/24]",
                "version=2 name=null max=null add=[192.0.2.0/24=head office] remove=[]"), modifyCalls());
    }

    @Test
    void aDescriptionChangeThatWouldOverflowTheCapacityFailsBeforeAnyCall() {
        ManagedPrefixList current = prefixList(1, 2, OFFICE);
        carries(PREFIX_LIST_ID, List.of(new Tag("team", "network")));
        describesPrefixList(current);
        // What EC2 would answer: a removal goes through, an addition past the capacity does not.
        when(ec2.modifyManagedPrefixList(eq(REGION), eq(PREFIX_LIST_ID), any(), any(), any(), any(), any()))
                .thenReturn(prefixList(2, 2))
                .thenThrow(new AwsException("InvalidParameterValue", "The number of entries exceeds the maximum of 2.", 400));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));
        ObjectNode props = withTags(prefixListProps(2, "192.0.2.0/24", "head office", "198.51.100.0/24", "branch",
                "203.0.113.0/24", "lab"), "team", "platform");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx(PREFIX_LIST_ID)));

        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals("The number of entries exceeds the maximum of 2.", e.getMessage());
        assertEquals(List.of(), modifyCalls(), "the list is never left half changed");
        ArgumentCaptor<List<Tag>> written = ArgumentCaptor.captor();
        verify(ec2, times(2)).createTags(eq(REGION), eq(List.of(PREFIX_LIST_ID)), written.capture());
        assertEquals(List.of("team=network"), pairs(written.getAllValues().get(1)), "the prior tags are written back");
    }

    @Test
    void aRenameKeepsTheVersionAndARollbackPutsTheNameBack() {
        ManagedPrefixList renamed = prefixList(1, 2, OFFICE);
        renamed.setPrefixListName("firewall-renamed");
        describesPrefixList(prefixList(1, 2, OFFICE), renamed, renamed);
        when(ec2.modifyManagedPrefixList(eq(REGION), eq(PREFIX_LIST_ID), any(), any(), any(), any(), any()))
                .thenReturn(renamed, prefixList(1, 2, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));

        provisioner.provision(r, prefixListProps(2, "192.0.2.0/24", "office").put("PrefixListName", "firewall-renamed"),
                ctx(PREFIX_LIST_ID));

        assertEquals("1", r.getAttributes().get("Version"), "a rename makes no new version");
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals(List.of("version=1 name=firewall-renamed max=null add=[] remove=[]",
                "version=1 name=firewall max=null add=[] remove=[]"), modifyCalls());
    }

    @Test
    void anUnchangedPrefixListIsKeptWithoutAModifyOrASnapshot() {
        describesPrefixList(prefixList(1, 2, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));

        provisioner.provision(r, prefixListProps(2, "192.0.2.0/24", "office"), ctx(PREFIX_LIST_ID));

        assertEquals(PREFIX_LIST_ID, r.getPhysicalId());
        assertEquals("1", r.getAttributes().get("Version"));
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR),
                "an unchanged canonical entry needs no update");
        verify(ec2, never()).modifyManagedPrefixList(any(), any(), any(), any(), any(), any(), any());
        verify(ec2, never()).createManagedPrefixList(any(), any(), any(), any(), any(), any());
    }

    @Test
    void invalidUpdateEntriesAreRejectedBeforeDiffingOrTags() {
        describesPrefixList(prefixList(1, 2, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));
        doThrow(new AwsException("InvalidParameterValue", "invalid CIDR", 400))
                .when(ec2).validatePrefixListEntry(any(), eq("IPv4"));

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(prefixListProps(2, "192.0.2.19/24", "office"), "team", "changed"), ctx(PREFIX_LIST_ID)));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        verify(ec2, never()).modifyManagedPrefixList(any(), any(), any(), any(), any(), any(), any());
        verify(ec2, never()).createTags(any(), any(), any());
        verify(ec2, never()).deleteTags(any(), any(), any());
    }

    @Test
    void aResizeAloneChangesOnlyMaxEntriesAndARollbackPutsTheCapacityBack() {
        ManagedPrefixList resized = prefixList(1, 5, OFFICE);
        describesPrefixList(prefixList(1, 2, OFFICE), resized, resized);
        when(ec2.modifyManagedPrefixList(eq(REGION), eq(PREFIX_LIST_ID), any(), any(), any(), any(), any()))
                .thenReturn(resized, prefixList(1, 2, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));

        provisioner.provision(r, prefixListProps(5, "192.0.2.0/24", "office"), ctx(PREFIX_LIST_ID));
        assertEquals("1", r.getAttributes().get("Version"), "only an entry change makes a new version");
        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(List.of("version=1 name=firewall max=5 add=[] remove=[]",
                "version=1 name=firewall max=2 add=[] remove=[]"), modifyCalls());
    }

    @Test
    void anUpdateWithoutMaxEntriesKeepsTheCapacity() {
        describesPrefixList(prefixList(1, 5, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));

        provisioner.provision(r, prefixListProps(5, "192.0.2.0/24", "office").without("MaxEntries"), ctx(PREFIX_LIST_ID));

        verify(ec2, never()).modifyManagedPrefixList(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anAddressFamilyChangeFailsTheUpdateBeforeAnythingChanges() {
        describesPrefixList(prefixList(1, 2, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));
        ObjectNode props = withTags(prefixListProps(2), "team", "network").put("AddressFamily", "IPv6");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx(PREFIX_LIST_ID)));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::EC2::PrefixList cannot change the AddressFamily of prefix list " + PREFIX_LIST_ID
                + " from IPv4 to IPv6", e.getMessage());
        verify(ec2, never()).modifyManagedPrefixList(any(), any(), any(), any(), any(), any(), any());
        verify(ec2, never()).createTags(any(), any(), any());
        verify(ec2, never()).createManagedPrefixList(any(), any(), any(), any(), any(), any());
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void changingMaxEntriesAndEntriesTogetherFailsTheUpdateBeforeAnythingChanges() {
        describesPrefixList(prefixList(1, 2, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));
        ObjectNode props = withTags(prefixListProps(3, "192.0.2.0/24", "office", "198.51.100.0/24", "branch"),
                "team", "network");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx(PREFIX_LIST_ID)));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::EC2::PrefixList cannot change MaxEntries (from 2 to 3) and Entries (1 to add, 0 to remove)"
                + " in the same update", e.getMessage());
        verify(ec2, never()).modifyManagedPrefixList(any(), any(), any(), any(), any(), any(), any());
        verify(ec2, never()).createTags(any(), any(), any());
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aPrefixListGoneOutOfBandIsCreatedAnewAndThePriorIdIsOwedToCleanup() {
        when(ec2.describeManagedPrefixLists(REGION, List.of("pl-gone"), Map.of()))
                .thenThrow(new AwsException("InvalidPrefixListID.NotFound", "gone", 400));
        when(ec2.createManagedPrefixList(eq(REGION), eq("firewall"), eq("IPv4"), eq(2), any(), any()))
                .thenReturn(prefixList(1, 2, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", "pl-gone", Map.of("PrefixListId", "pl-gone"));

        r = ProvisionContexts.provisionUpdate(provisioner, r, prefixListProps(2, "192.0.2.0/24", "office"), ctx("pl-gone"));

        assertEquals(PREFIX_LIST_ID, r.getPhysicalId());
        assertEquals("pl-gone", provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void droppingTheTagsThePreviousTemplateDeclaredRemovesThem() {
        ManagedPrefixList current = prefixList(1, 2, OFFICE);
        carries(PREFIX_LIST_ID, List.of(new Tag("team", "network"), new Tag("aws:cloudformation:stack-id", "stack")));
        describesPrefixList(current);
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));
        JsonNode previous = withTags(prefixListProps(2, "192.0.2.0/24", "office"), "team", "network");

        provisioner.provision(r, prefixListProps(2, "192.0.2.0/24", "office"), ctx(PREFIX_LIST_ID, previous));

        ArgumentCaptor<List<Tag>> removed = ArgumentCaptor.captor();
        verify(ec2).deleteTags(eq(REGION), eq(List.of(PREFIX_LIST_ID)), removed.capture());
        assertEquals(List.of("team=network"), pairs(removed.getValue()));
        verify(ec2, never()).createTags(any(), any(), any());
    }

    @Test
    void aPrefixListWhoseTemplatesNeverDeclaredTagsKeepsTheTagsItCarries() {
        ManagedPrefixList current = prefixList(1, 2, OFFICE);
        carries(PREFIX_LIST_ID, List.of(new Tag("owner", "ops")));
        describesPrefixList(current);
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));

        provisioner.provision(r, prefixListProps(2, "192.0.2.0/24", "office"),
                ctx(PREFIX_LIST_ID, prefixListProps(2, "192.0.2.0/24", "office")));

        verify(ec2, never()).deleteTags(any(), any(), any());
        verify(ec2, never()).createTags(any(), any(), any());
    }

    @Test
    void aRejectedModifyPutsThePriorTagsBackAndLeavesTheListOnItsVersion() {
        ManagedPrefixList current = prefixList(1, 1, OFFICE);
        carries(PREFIX_LIST_ID, List.of(new Tag("team", "network")));
        describesPrefixList(current);
        doThrow(new AwsException("InvalidParameterValue", "The number of entries exceeds the maximum of 1.", 400))
                .when(ec2).modifyManagedPrefixList(any(), any(), any(), any(), any(), any(), any());
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));
        ObjectNode props = withTags(prefixListProps(1, "192.0.2.0/24", "office", "198.51.100.0/24", "branch"),
                "team", "platform");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx(PREFIX_LIST_ID)));

        assertEquals("InvalidParameterValue", e.getErrorCode());
        ArgumentCaptor<List<Tag>> written = ArgumentCaptor.captor();
        verify(ec2, times(2)).createTags(eq(REGION), eq(List.of(PREFIX_LIST_ID)), written.capture());
        assertEquals(List.of("team=platform"), pairs(written.getAllValues().get(0)));
        assertEquals(List.of("team=network"), pairs(written.getAllValues().get(1)), "the prior tags are written back");
        verify(ec2, times(1)).modifyManagedPrefixList(any(), any(), any(), any(), any(), any(), any());
        assertFalse(r.getAttributes().containsKey(Ec2NetworkCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aStubLeftByAnOlderFlociBecomesARealListAndARollbackPutsTheStubBack() {
        when(ec2.describeManagedPrefixLists(REGION, List.of("Firewall-1a2b3c4d"), Map.of()))
                .thenThrow(new AwsException("InvalidPrefixListID.NotFound", "gone", 400));
        when(ec2.createManagedPrefixList(eq(REGION), eq("firewall"), eq("IPv4"), eq(2), any(), any()))
                .thenReturn(prefixList(1, 2, OFFICE));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", "Firewall-1a2b3c4d",
                Map.of("Arn", "arn:aws:stub:::Firewall"));

        r = ProvisionContexts.provisionUpdate(provisioner, r, prefixListProps(2, "192.0.2.0/24", "office"), ctx("Firewall-1a2b3c4d"));

        assertEquals(PREFIX_LIST_ID, r.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(r));
        verify(ec2).deleteManagedPrefixList(REGION, PREFIX_LIST_ID);
        assertEquals("Firewall-1a2b3c4d", r.getPhysicalId());
        assertEquals("arn:aws:stub:::Firewall", r.getAttributes().get("Arn"));
    }

    @Test
    void entriesNoTemplateDeclaredAreLeftAloneAndDoNotBlockAResize() {
        PrefixListEntry outside = new PrefixListEntry("203.0.113.0/24", "added outside the stack");
        ManagedPrefixList resized = prefixList(2, 6, outside);
        describesPrefixList(prefixList(2, 5, outside), resized);
        when(ec2.modifyManagedPrefixList(eq(REGION), eq(PREFIX_LIST_ID), any(), any(), any(), any(), any()))
                .thenReturn(resized);
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));

        provisioner.provision(r, prefixListProps(6).without("Entries"), ctx(PREFIX_LIST_ID, prefixListProps(5).without("Entries")));

        assertEquals(List.of("version=2 name=firewall max=6 add=[] remove=[]"), modifyCalls());
    }

    @Test
    void droppingTheEntriesThePreviousTemplateDeclaredClearsThem() {
        describesPrefixList(prefixList(1, 2, OFFICE), prefixList(2, 2));
        when(ec2.modifyManagedPrefixList(eq(REGION), eq(PREFIX_LIST_ID), any(), any(), any(), any(), any()))
                .thenReturn(prefixList(2, 2));
        StackResource r = prior("AWS::EC2::PrefixList", "Firewall", PREFIX_LIST_ID, Map.of("PrefixListId", PREFIX_LIST_ID));

        provisioner.provision(r, prefixListProps(2).without("Entries"),
                ctx(PREFIX_LIST_ID, prefixListProps(2, "192.0.2.0/24", "office")));

        assertEquals(List.of("version=1 name=firewall max=null add=[] remove=[192.0.2.0/24]"), modifyCalls());
    }

    @Test
    void aTagEc2RefusesFailsTheCreateAndRemovesTheNewList() {
        when(ec2.createManagedPrefixList(eq(REGION), eq("firewall"), eq("IPv4"), eq(2), any(), any()))
                .thenReturn(prefixList(1, 2, OFFICE));
        doThrow(new AwsException("InvalidParameterValue", "Tag key exceeds the maximum length of 128 characters", 400))
                .when(ec2).createTags(any(), any(), any());
        StackResource r = resource("AWS::EC2::PrefixList", "Firewall");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(prefixListProps(2, "192.0.2.0/24", "office"), "k".repeat(129), "x"), ctx()));

        assertEquals("InvalidParameterValue", e.getErrorCode());
        verify(ec2).deleteManagedPrefixList(REGION, PREFIX_LIST_ID);
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR), "the list was removed again");
    }

    @Test
    void aCreateWhoseTagsAndUndoBothFailLeavesTheNewListOwnedAndNamed() {
        when(ec2.createManagedPrefixList(eq(REGION), eq("firewall"), eq("IPv4"), eq(2), any(), any()))
                .thenReturn(prefixList(1, 2, OFFICE));
        doThrow(new AwsException("InvalidParameterValue", "refused tag", 400)).when(ec2).createTags(any(), any(), any());
        doThrow(new AwsException("InternalError", "delete failed", 500)).when(ec2).deleteManagedPrefixList(REGION, PREFIX_LIST_ID);
        StackResource r = resource("AWS::EC2::PrefixList", "Firewall");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                withTags(prefixListProps(2, "192.0.2.0/24", "office"), "team", "network"), ctx()));

        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals(PREFIX_LIST_ID, r.getPhysicalId(), "the list left behind is the one the resource names");
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR), "so the engine's rollback deletes it");
        assertTrue(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR).contains(PREFIX_LIST_ID));
    }

    /** Every ModifyManagedPrefixList call so far: the version it named, the name, the capacity, the entries added and the CIDRs removed. */
    private List<String> modifyCalls() {
        List<String> calls = new ArrayList<>();
        for (Invocation call : mockingDetails(ec2).getInvocations()) {
            if ("modifyManagedPrefixList".equals(call.getMethod().getName())) {
                List<PrefixListEntry> added = call.getArgument(5);
                calls.add("version=" + call.getArgument(2) + " name=" + call.getArgument(3) + " max=" + call.getArgument(4)
                        + " add=" + entryPairs(added) + " remove=" + call.getArgument(6));
            }
        }
        return calls;
    }

    @Test
    void unknownTypeIsRejected() {
        StackResource r = resource("AWS::EC2::SecurityGroup", "Sg");

        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
    }
}
