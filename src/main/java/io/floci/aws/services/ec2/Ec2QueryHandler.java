package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.Ec2ErrorResponses;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.PlannedResources;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SshPublicKeys;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogDisk;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.AsnAssociation;
import io.floci.aws.services.ec2.model.BlockDeviceMapping;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.DhcpConfiguration;
import io.floci.aws.services.ec2.model.DhcpOptions;
import io.floci.aws.services.ec2.model.EbsBlockDevice;
import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.EgressOnlyInternetGatewayListResult;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Host;
import io.floci.aws.services.ec2.model.IamInstanceProfileAssociation;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceConnectEndpoint;
import io.floci.aws.services.ec2.model.InstanceCreditSpecification;
import io.floci.aws.services.ec2.model.InstanceCreditSpecificationListResult;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.InternetGatewayAttachment;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipam;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.IpamPoolCidr;
import io.floci.aws.services.ec2.model.IpamScope;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.KeyPair;
import io.floci.aws.services.ec2.model.LaunchSpecification;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.ManagedPrefixList;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.services.ec2.model.NatGatewayZoneAddress;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkAclAssociation;
import io.floci.aws.services.ec2.model.NetworkAclEntry;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAssociation;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.NetworkInterfacePermission;
import io.floci.aws.services.ec2.model.NetworkInterfacePrivateIpAddress;
import io.floci.aws.services.ec2.model.PrefixList;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.ReferencedSecurityGroup;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.SpotInstanceRequest;
import io.floci.aws.services.ec2.model.SpotPrice;
import io.floci.aws.services.ec2.model.SpotPriceHistoryResult;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayAssociation;
import io.floci.aws.services.ec2.model.TransitGatewayOptions;
import io.floci.aws.services.ec2.model.TransitGatewayPeeringAttachment;
import io.floci.aws.services.ec2.model.TransitGatewayRoute;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTable;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTablePropagation;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachmentOptions;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.model.VolumeModification;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcEndpointDnsEntry;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.model.VpcEndpointSubnetConfiguration;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
import io.floci.aws.services.ec2.model.VpcPeeringConnectionVpcInfo;
import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.anyParamStartsWith;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.boolParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.booleanResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.endResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getFiltersList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.startResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.tagSetXml;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.xmlResponse;

@ApplicationScoped
public class Ec2QueryHandler {

    private static final Logger LOG = Logger.getLogger(Ec2QueryHandler.class);
    private static final DateTimeFormatter ISO_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    /** ModifyNetworkInterfaceAttribute members Floci does not apply, as their query names prefix them. */
    private static final List<String> UNAPPLIED_INTERFACE_ATTRIBUTES = List.of("EnablePrimaryIpv6",
            "EnaSrdSpecification", "ConnectionTrackingSpecification", "AssociatePublicIpAddress", "AssociatedSubnetId",
            "Attachment.DefaultEnaQueueCount", "Attachment.EnaQueueCount");
    /**
     * Route targets AWS accepts that ReplaceRoute can't set here, counted towards a route's one target by CreateRoute
     * (which stores the egress-only gateway, so leaves it out) and ReplaceRoute.
     */
    private static final List<String> UNSUPPORTED_ROUTE_TARGETS = List.of(
            "CarrierGatewayId", "CoreNetworkArn", "EgressOnlyInternetGatewayId",
            "LocalGatewayId", "OdbNetworkArn", "VpcEndpointId");

    /**
     * The resource types CreateImage and CopyImage can tag: the AMI either action creates and
     * the snapshots it takes. RegisterImage creates no snapshots, so it allows only the image.
     */
    private static final Set<String> IMAGE_TAG_RESOURCE_TYPES = Set.of("image", "snapshot");
    /** The RunInstances parameters a retry with the same ClientToken may change. */
    private static final Set<String> RUN_INSTANCES_UNCOMPARED = Set.of("Action", "Version", "ClientToken", "DryRun");
    /**
     * The ModifyInstanceAttribute members each holding the new value of the attribute it names, as botocore models the
     * request ({@code InstanceType.Value}, {@code EnclaveOptions.Enabled}).
     */
    private static final List<String> INSTANCE_ATTRIBUTE_MEMBERS = List.of("DisableApiStop", "DisableApiTermination",
            "EbsOptimized", "EnaSupport", "EnclaveOptions", "InstanceInitiatedShutdownBehavior", "InstanceType",
            "Kernel", "Ramdisk", "SourceDestCheck", "SriovNetSupport", "UserData");

    private final Ec2Service service;
    private final EmulatorConfig config;
    private final FlowLogService flowLogService;
    private final Ec2EbsEncryptionService ebsEncryptionService;
    private final Ec2BlockPublicAccessService blockPublicAccessService;
    private final Ec2IpamService ipamService;
    private final RegionResolver regionResolver;
    private final Ec2ClientVpnHandler clientVpnHandler;
    private final Ec2PrivateLinkService privateLink;
    private final Ec2PrivateLinkHandler privateLinkHandler;
    private final Ec2CustomerGatewayHandler customerGatewayHandler;

    @Inject
    public Ec2QueryHandler(Ec2Service service, EmulatorConfig config, FlowLogService flowLogService,
                           Ec2EbsEncryptionService ebsEncryptionService,
                           Ec2BlockPublicAccessService blockPublicAccessService,
                           Ec2IpamService ipamService, RegionResolver regionResolver,
                           Ec2ClientVpnService clientVpnService, Ec2PrivateLinkService privateLink,
                           Ec2CustomerGatewayService customerGateways) {
        this.service = service;
        this.config = config;
        this.flowLogService = flowLogService;
        this.ebsEncryptionService = ebsEncryptionService;
        this.blockPublicAccessService = blockPublicAccessService;
        this.ipamService = ipamService;
        this.regionResolver = regionResolver;
        this.clientVpnHandler = clientVpnService == null ? null : new Ec2ClientVpnHandler(clientVpnService, service);
        this.privateLink = privateLink;
        this.privateLinkHandler = privateLink == null ? null : new Ec2PrivateLinkHandler(privateLink, service);
        this.customerGatewayHandler = customerGateways == null ? null
                : new Ec2CustomerGatewayHandler(customerGateways, service);
    }

    /** For unit tests that exercise no Client VPN, VPC endpoint service or customer gateway operation. */
    public Ec2QueryHandler(Ec2Service service, EmulatorConfig config, FlowLogService flowLogService,
                           Ec2EbsEncryptionService ebsEncryptionService,
                           Ec2BlockPublicAccessService blockPublicAccessService,
                           Ec2IpamService ipamService, RegionResolver regionResolver) {
        this(service, config, flowLogService, ebsEncryptionService, blockPublicAccessService, ipamService,
                regionResolver, null, null, null);
    }

    public Response handle(String action, MultivaluedMap<String, String> params, String region) {
        LOG.debugv("EC2 action: {0}", action);
        try {
            return switch (action) {
                // Instances
                case "RunInstances" -> handleRunInstances(params, region);
                case "CreateFleet" -> handleCreateFleet(NAMESPACE + ":" + action, params, region);
                case "DescribeInstances" -> handleDescribeInstances(params, region);
                case "DescribeIamInstanceProfileAssociations" ->
                        handleDescribeIamInstanceProfileAssociations(params, region);
                case "AssociateIamInstanceProfile" -> handleAssociateIamInstanceProfile(params, region);
                case "ReplaceIamInstanceProfileAssociation" ->
                        handleReplaceIamInstanceProfileAssociation(params, region);
                case "DisassociateIamInstanceProfile" -> handleDisassociateIamInstanceProfile(params, region);
                case "TerminateInstances" -> handleTerminateInstances(params, region);
                case "StartInstances" -> handleStartInstances(params, region);
                case "StopInstances" -> handleStopInstances(params, region);
                case "RebootInstances" -> handleRebootInstances(params, region);
                case "GetConsoleOutput" -> handleGetConsoleOutput(params, region);
                case "MonitorInstances" -> handleMonitoring(params, region, "MonitorInstances", true);
                case "UnmonitorInstances" -> handleMonitoring(params, region, "UnmonitorInstances", false);
                case "DescribeInstanceStatus" -> handleDescribeInstanceStatus(params, region);
                case "DescribeInstanceCreditSpecifications" -> handleDescribeInstanceCreditSpecifications(params, region);
                case "DescribeInstanceAttribute" -> handleDescribeInstanceAttribute(params, region);
                case "ModifyInstanceAttribute" -> handleModifyInstanceAttribute(params, region);
                case "ModifyInstanceMetadataOptions" -> handleModifyInstanceMetadataOptions(params, region);
                // EBS encryption defaults
                case "GetEbsEncryptionByDefault" -> handleGetEbsEncryptionByDefault(params, region);
                case "EnableEbsEncryptionByDefault" -> handleEnableEbsEncryptionByDefault(params, region);
                case "DisableEbsEncryptionByDefault" -> handleDisableEbsEncryptionByDefault(params, region);
                case "GetEbsDefaultKmsKeyId" -> handleGetEbsDefaultKmsKeyId(params, region);
                case "ModifyEbsDefaultKmsKeyId" -> handleModifyEbsDefaultKmsKeyId(params, region);
                case "ResetEbsDefaultKmsKeyId" -> handleResetEbsDefaultKmsKeyId(params, region);
                // AMI block public access
                case "EnableImageBlockPublicAccess" -> handleEnableImageBlockPublicAccess(params, region);
                case "DisableImageBlockPublicAccess" -> handleDisableImageBlockPublicAccess(params, region);
                case "GetImageBlockPublicAccessState" -> handleGetImageBlockPublicAccessState(params, region);
                // Snapshot block public access
                case "EnableSnapshotBlockPublicAccess" -> handleEnableSnapshotBlockPublicAccess(params, region);
                case "DisableSnapshotBlockPublicAccess" -> handleDisableSnapshotBlockPublicAccess(params, region);
                case "GetSnapshotBlockPublicAccessState" -> handleGetSnapshotBlockPublicAccessState(params, region);
                // VPCs
                case "CreateVpc" -> handleCreateVpc(params, region);
                case "DescribeVpcs" -> handleDescribeVpcs(params, region);
                case "DeleteVpc" -> handleDeleteVpc(params, region);
                case "ModifyVpcAttribute" -> handleModifyVpcAttribute(params, region);
                case "DescribeVpcAttribute" -> handleDescribeVpcAttribute(params, region);
                case "CreateDhcpOptions" -> handleCreateDhcpOptions(params, region);
                case "DescribeDhcpOptions" -> handleDescribeDhcpOptions(params, region);
                case "AssociateDhcpOptions" -> handleAssociateDhcpOptions(params, region);
                case "DeleteDhcpOptions" -> handleDeleteDhcpOptions(params, region);
                case "DescribeVpcEndpointServices" -> handleDescribeVpcEndpointServices(params, region);
                case "CreateVpcEndpointServiceConfiguration" -> privateLinkHandler.create(params, region,
                        parseTagsForResource(params, "vpc-endpoint-service"));
                case "DescribeVpcEndpointServiceConfigurations" -> privateLinkHandler.describe(params, region);
                case "ModifyVpcEndpointServiceConfiguration" -> privateLinkHandler.modify(params, region);
                case "DeleteVpcEndpointServiceConfigurations" -> privateLinkHandler.delete(params, region);
                case "DescribeVpcEndpointServicePermissions" ->
                        privateLinkHandler.describePermissions(params, region);
                case "ModifyVpcEndpointServicePermissions" -> privateLinkHandler.modifyPermissions(params, region);
                case "CreateVpcEndpoint" -> handleCreateVpcEndpoint(params, region);
                case "DescribeVpcEndpoints" -> handleDescribeVpcEndpoints(params, region);
                case "ModifyVpcEndpoint" -> handleModifyVpcEndpoint(params, region);
                case "DeleteVpcEndpoints" -> handleDeleteVpcEndpoints(params, region);
                // Flow Logs
                case "CreateFlowLogs" -> handleCreateFlowLogs(params, region);
                case "DescribeFlowLogs" -> handleDescribeFlowLogs(params, region);
                case "DeleteFlowLogs" -> handleDeleteFlowLogs(params, region);
                // Client VPN
                case "CreateClientVpnEndpoint" -> clientVpnHandler.create(params, region,
                        parseTagsForResource(params, "client-vpn-endpoint"));
                case "DescribeClientVpnEndpoints" -> clientVpnHandler.describe(params, region);
                case "ModifyClientVpnEndpoint" -> clientVpnHandler.modify(params, region);
                case "DeleteClientVpnEndpoint" -> clientVpnHandler.delete(params, region);
                case "AssociateClientVpnTargetNetwork" -> clientVpnHandler.associate(params, region);
                case "DescribeClientVpnTargetNetworks" -> clientVpnHandler.describeTargetNetworks(params, region);
                case "DisassociateClientVpnTargetNetwork" -> clientVpnHandler.disassociate(params, region);
                case "ApplySecurityGroupsToClientVpnTargetNetwork" ->
                        clientVpnHandler.applySecurityGroups(params, region);
                case "AuthorizeClientVpnIngress" -> clientVpnHandler.authorize(params, region);
                case "DescribeClientVpnAuthorizationRules" ->
                        clientVpnHandler.describeAuthorizationRules(params, region);
                case "RevokeClientVpnIngress" -> clientVpnHandler.revoke(params, region);
                case "CreateClientVpnRoute" -> clientVpnHandler.createRoute(params, region);
                case "DescribeClientVpnRoutes" -> clientVpnHandler.describeRoutes(params, region);
                case "DeleteClientVpnRoute" -> clientVpnHandler.deleteRoute(params, region);
                case "ExportClientVpnClientConfiguration" ->
                        clientVpnHandler.exportClientConfiguration(params, region);
                case "DescribePrefixLists" -> handleDescribePrefixLists(params, region);
                case "CreateManagedPrefixList" -> handleCreateManagedPrefixList(params, region);
                case "DescribeManagedPrefixLists" -> handleDescribeManagedPrefixLists(params, region);
                case "GetManagedPrefixListEntries" -> handleGetManagedPrefixListEntries(params, region);
                case "ModifyManagedPrefixList" -> handleModifyManagedPrefixList(params, region);
                case "DeleteManagedPrefixList" -> handleDeleteManagedPrefixList(params, region);
                // Transit Gateways
                case "CreateTransitGateway" -> handleCreateTransitGateway(params, region);
                case "DescribeTransitGateways" -> handleDescribeTransitGateways(params, region);
                case "ModifyTransitGateway" -> handleModifyTransitGateway(params, region);
                case "DeleteTransitGateway" -> handleDeleteTransitGateway(params, region);
                case "CreateTransitGatewayVpcAttachment" ->
                        handleCreateTransitGatewayVpcAttachment(params, region);
                case "DescribeTransitGatewayVpcAttachments" ->
                        handleDescribeTransitGatewayVpcAttachments(params, region);
                case "DescribeTransitGatewayAttachments" ->
                        handleDescribeTransitGatewayAttachments(params, region);
                case "DescribeTransitGatewayConnects" -> handleDescribeTransitGatewayConnects(params, region);
                case "ModifyTransitGatewayVpcAttachment" ->
                        handleModifyTransitGatewayVpcAttachment(params, region);
                case "DeleteTransitGatewayVpcAttachment" ->
                        handleDeleteTransitGatewayVpcAttachment(params, region);
                case "AcceptTransitGatewayVpcAttachment" ->
                        handleAcceptTransitGatewayVpcAttachment(params, region);
                case "RejectTransitGatewayVpcAttachment" ->
                        handleRejectTransitGatewayVpcAttachment(params, region);
                case "CreateTransitGatewayPeeringAttachment" ->
                        handleCreateTransitGatewayPeeringAttachment(params, region);
                case "DescribeTransitGatewayPeeringAttachments" ->
                        handleDescribeTransitGatewayPeeringAttachments(params, region);
                case "AcceptTransitGatewayPeeringAttachment" ->
                        handleAcceptTransitGatewayPeeringAttachment(params, region);
                case "DeleteTransitGatewayPeeringAttachment" ->
                        handleDeleteTransitGatewayPeeringAttachment(params, region);
                // Transit Gateway route tables, associations, propagations and routes
                case "CreateTransitGatewayRouteTable" -> handleCreateTransitGatewayRouteTable(params, region);
                case "DescribeTransitGatewayRouteTables" ->
                        handleDescribeTransitGatewayRouteTables(params, region);
                case "DeleteTransitGatewayRouteTable" -> handleDeleteTransitGatewayRouteTable(params, region);
                case "AssociateTransitGatewayRouteTable" ->
                        handleAssociateTransitGatewayRouteTable(params, region);
                case "DisassociateTransitGatewayRouteTable" ->
                        handleDisassociateTransitGatewayRouteTable(params, region);
                case "GetTransitGatewayRouteTableAssociations" ->
                        handleGetTransitGatewayRouteTableAssociations(params, region);
                case "EnableTransitGatewayRouteTablePropagation" ->
                        handleEnableTransitGatewayRouteTablePropagation(params, region);
                case "DisableTransitGatewayRouteTablePropagation" ->
                        handleDisableTransitGatewayRouteTablePropagation(params, region);
                case "GetTransitGatewayRouteTablePropagations" ->
                        handleGetTransitGatewayRouteTablePropagations(params, region);
                case "CreateTransitGatewayRoute" -> handleCreateTransitGatewayRoute(params, region);
                case "DeleteTransitGatewayRoute" -> handleDeleteTransitGatewayRoute(params, region);
                case "ReplaceTransitGatewayRoute" -> handleReplaceTransitGatewayRoute(params, region);
                case "SearchTransitGatewayRoutes" -> handleSearchTransitGatewayRoutes(params, region);
                case "ExportTransitGatewayRoutes" -> handleExportTransitGatewayRoutes(params, region);
                case "CreateEgressOnlyInternetGateway" -> handleCreateEgressOnlyInternetGateway(params, region);
                case "DescribeEgressOnlyInternetGateways" ->
                        handleDescribeEgressOnlyInternetGateways(params, region);
                case "DeleteEgressOnlyInternetGateway" -> handleDeleteEgressOnlyInternetGateway(params, region);
                case "CreateDefaultVpc" -> handleCreateDefaultVpc(params, region);
                case "AssociateVpcCidrBlock" -> handleAssociateVpcCidrBlock(params, region);
                case "DisassociateVpcCidrBlock" -> handleDisassociateVpcCidrBlock(params, region);
                // Subnets
                case "CreateSubnet" -> handleCreateSubnet(params, region);
                case "DescribeSubnets" -> handleDescribeSubnets(params, region);
                case "DeleteSubnet" -> handleDeleteSubnet(params, region);
                case "ModifySubnetAttribute" -> handleModifySubnetAttribute(params, region);
                // Security Groups
                case "CreateSecurityGroup" -> handleCreateSecurityGroup(params, region);
                case "DescribeSecurityGroups" -> handleDescribeSecurityGroups(params, region);
                case "GetSecurityGroupsForVpc" -> handleGetSecurityGroupsForVpc(params, region);
                case "DeleteSecurityGroup" -> handleDeleteSecurityGroup(params, region);
                case "AuthorizeSecurityGroupIngress" -> handleAuthorizeSecurityGroupIngress(params, region);
                case "AuthorizeSecurityGroupEgress" -> handleAuthorizeSecurityGroupEgress(params, region);
                case "RevokeSecurityGroupIngress" -> handleRevokeSecurityGroupIngress(params, region);
                case "RevokeSecurityGroupEgress" -> handleRevokeSecurityGroupEgress(params, region);
                case "DescribeSecurityGroupRules" -> handleDescribeSecurityGroupRules(params, region);
                case "ModifySecurityGroupRules" -> handleModifySecurityGroupRules(params, region);
                case "UpdateSecurityGroupRuleDescriptionsIngress" ->
                        handleUpdateSgRuleDescriptionsIngress(params, region);
                case "UpdateSecurityGroupRuleDescriptionsEgress" ->
                        handleUpdateSgRuleDescriptionsEgress(params, region);
                // Key Pairs
                case "CreateKeyPair" -> handleCreateKeyPair(params, region);
                case "DescribeKeyPairs" -> handleDescribeKeyPairs(params, region);
                case "DeleteKeyPair" -> handleDeleteKeyPair(params, region);
                case "ImportKeyPair" -> handleImportKeyPair(params, region);
                // AMIs
                case "DescribeImages" -> handleDescribeImages(params, region);
                case "CreateImage" -> handleCreateImage(params, region);
                case "RegisterImage" -> handleRegisterImage(params, region);
                case "DeregisterImage" -> handleDeregisterImage(params, region);
                case "CopyImage" -> handleCopyImage(params, region);
                case "DescribeSnapshots" -> handleDescribeSnapshots(params, region);
                case "CreateSnapshot" -> handleCreateSnapshot(params, region);
                case "DeleteSnapshot" -> handleDeleteSnapshot(params, region);
                case "CopySnapshot" -> handleCopySnapshot(params, region);
                // Tags
                case "CreateTags" -> handleCreateTags(params, region);
                case "DeleteTags" -> handleDeleteTags(params, region);
                case "DescribeTags" -> handleDescribeTags(params, region);
                // Internet Gateways
                case "CreateInternetGateway" -> handleCreateInternetGateway(params, region);
                case "DescribeInternetGateways" -> handleDescribeInternetGateways(params, region);
                case "DeleteInternetGateway" -> handleDeleteInternetGateway(params, region);
                case "AttachInternetGateway" -> handleAttachInternetGateway(params, region);
                case "DetachInternetGateway" -> handleDetachInternetGateway(params, region);
                // VPN Gateways. There is no VPN gateway model; an empty set is
                // AWS-accurate for an account without VPN gateways and unblocks the
                // CDK VPC context provider, which always issues this describe.
                case "DescribeVpnGateways" -> handleDescribeVpnGateways(params);
                // Customer Gateways
                case "CreateCustomerGateway" -> customerGatewayHandler.create(params, region,
                        parseTagsForResource(params, "customer-gateway", Set.of("customer-gateway")));
                case "DescribeCustomerGateways" -> customerGatewayHandler.describe(params, region);
                case "DeleteCustomerGateway" -> customerGatewayHandler.delete(params, region);

                // Route Tables
                case "CreateRouteTable" -> handleCreateRouteTable(params, region);
                case "DescribeRouteTables" -> handleDescribeRouteTables(params, region);
                case "DeleteRouteTable" -> handleDeleteRouteTable(params, region);
                case "AssociateRouteTable" -> handleAssociateRouteTable(params, region);
                case "DisassociateRouteTable" -> handleDisassociateRouteTable(params, region);
                case "CreateVpcPeeringConnection" -> handleCreateVpcPeeringConnection(params, region);
                case "AcceptVpcPeeringConnection" -> handleAcceptVpcPeeringConnection(params, region);
                case "DescribeVpcPeeringConnections" -> handleDescribeVpcPeeringConnections(params, region);
                case "ModifyVpcPeeringConnectionOptions" -> handleModifyVpcPeeringConnectionOptions(params, region);
                case "DeleteVpcPeeringConnection" -> handleDeleteVpcPeeringConnection(params, region);

                case "CreateRoute" -> handleCreateRoute(params, region);
                case "ReplaceRoute" -> handleReplaceRoute(params, region);
                case "DeleteRoute" -> handleDeleteRoute(params, region);
                // Network ACLs
                case "CreateNetworkAcl" -> handleCreateNetworkAcl(params, region);
                case "DescribeNetworkAcls" -> handleDescribeNetworkAcls(params, region);
                case "DeleteNetworkAcl" -> handleDeleteNetworkAcl(params, region);
                case "CreateNetworkAclEntry" -> handleNetworkAclEntry(params, region, "CreateNetworkAclEntry");
                case "ReplaceNetworkAclEntry" -> handleNetworkAclEntry(params, region, "ReplaceNetworkAclEntry");
                case "DeleteNetworkAclEntry" -> handleDeleteNetworkAclEntry(params, region);
                case "ReplaceNetworkAclAssociation" -> handleReplaceNetworkAclAssociation(params, region);
                // NAT Gateways
                case "CreateNatGateway" -> handleCreateNatGateway(params, region);
                case "DescribeNatGateways" -> handleDescribeNatGateways(params, region);
                case "CreateInstanceConnectEndpoint" -> handleCreateInstanceConnectEndpoint(params, region);
                case "DescribeInstanceConnectEndpoints" -> handleDescribeInstanceConnectEndpoints(params, region);
                case "DeleteInstanceConnectEndpoint" -> handleDeleteInstanceConnectEndpoint(params, region);
                case "DeleteNatGateway" -> handleDeleteNatGateway(params, region);
                // Capacity Reservations
                case "CreateCapacityReservation" -> handleCreateCapacityReservation(params, region);
                case "DescribeCapacityReservations" -> handleDescribeCapacityReservations(params, region);
                case "GetCapacityReservationUsage" -> handleGetCapacityReservationUsage(params, region);
                case "ModifyCapacityReservation" -> handleModifyCapacityReservation(params, region);
                case "CancelCapacityReservation" -> handleCancelCapacityReservation(params, region);
                // Dedicated Hosts
                case "AllocateHosts" -> handleAllocateHosts(params, region);
                case "DescribeHosts" -> handleDescribeHosts(params, region);
                case "ModifyHosts" -> handleModifyHosts(params, region);
                case "ReleaseHosts" -> handleReleaseHosts(params, region);
                // Elastic IPs
                case "AllocateAddress" -> handleAllocateAddress(params, region);
                case "AssociateAddress" -> handleAssociateAddress(params, region);
                case "DisassociateAddress" -> handleDisassociateAddress(params, region);
                case "ReleaseAddress" -> handleReleaseAddress(params, region);
                case "DescribeAddresses" -> handleDescribeAddresses(params, region);
                case "DescribeAddressesAttribute" -> handleDescribeAddressesAttribute(params, region);
                // Regions & Account
                case "DescribeAvailabilityZones" -> handleDescribeAvailabilityZones(params, region);
                case "DescribeRegions" -> handleDescribeRegions(params, region);
                case "DescribeAccountAttributes" -> handleDescribeAccountAttributes(params, region);
                // Instance Types
                case "DescribeInstanceTypes" -> handleDescribeInstanceTypes(params, region);
                case "DescribeInstanceTypeOfferings" -> handleDescribeInstanceTypeOfferings(params, region);
                // Launch Templates
                case "CreateLaunchTemplate" -> handleCreateLaunchTemplate(params, region);
                case "CreateLaunchTemplateVersion" -> handleCreateLaunchTemplateVersion(params, region);
                case "DescribeLaunchTemplates" -> handleDescribeLaunchTemplates(params, region);
                case "DescribeLaunchTemplateVersions" -> handleDescribeLaunchTemplateVersions(params, region);
                case "ModifyLaunchTemplate" -> handleModifyLaunchTemplate(params, region);
                case "DeleteLaunchTemplate" -> handleDeleteLaunchTemplate(params, region);
                case "DeleteLaunchTemplateVersions" -> handleDeleteLaunchTemplateVersions(params, region);
                // Network Interfaces
                case "DescribeNetworkInterfaces" -> handleDescribeNetworkInterfaces(params, region);
                case "DescribeNetworkInterfaceAttribute" -> handleDescribeNetworkInterfaceAttribute(params, region);
                case "CreateNetworkInterface" -> handleCreateNetworkInterface(params, region);
                case "DeleteNetworkInterface" -> handleDeleteNetworkInterface(params, region);
                case "AttachNetworkInterface" -> handleAttachNetworkInterface(params, region);
                case "DetachNetworkInterface" -> handleDetachNetworkInterface(params, region);
                case "ModifyNetworkInterfaceAttribute" -> handleModifyNetworkInterfaceAttribute(params, region);
                case "AssignIpv6Addresses" -> handleAssignIpv6Addresses(params, region);
                case "UnassignIpv6Addresses" -> handleUnassignIpv6Addresses(params, region);
                case "CreateNetworkInterfacePermission" -> handleCreateNetworkInterfacePermission(params, region);
                case "DescribeNetworkInterfacePermissions" ->
                        handleDescribeNetworkInterfacePermissions(params, region);
                // Volumes
                case "CreateVolume" -> handleCreateVolume(params, region);
                case "DescribeVolumes" -> handleDescribeVolumes(params, region);
                case "DescribeVolumeStatus" -> handleDescribeVolumeStatus(params, region);
                case "DeleteVolume" -> handleDeleteVolume(params, region);
                case "ModifyVolume" -> handleModifyVolume(params, region);
                case "DescribeVolumesModifications" -> handleDescribeVolumesModifications(params, region);
                case "AttachVolume" -> handleAttachVolume(params, region);
                case "DetachVolume" -> handleDetachVolume(params, region);
                // Spot Instances
                case "RequestSpotInstances" -> handleRequestSpotInstances(params, region);
                case "DescribeSpotInstanceRequests" -> handleDescribeSpotInstanceRequests(params, region);
                case "CancelSpotInstanceRequests" -> handleCancelSpotInstanceRequests(params, region);
                case "DescribeSpotPriceHistory" -> handleDescribeSpotPriceHistory(params, region);
                // IPAM
                case "EnableIpamOrganizationAdminAccount" -> handleEnableIpamOrgAdmin(params);
                case "DisableIpamOrganizationAdminAccount" -> handleDisableIpamOrgAdmin(params);
                case "CreateIpam" -> handleCreateIpam(params, region);
                case "DescribeIpams" -> handleDescribeIpams(params, region);
                case "DescribeIpamScopes" -> handleDescribeIpamScopes(params, region);
                case "DeleteIpam" -> handleDeleteIpam(params, region);
                case "ModifyIpam" -> handleModifyIpam(params, region);
                case "CreateIpamPool" -> handleCreateIpamPool(params, region);
                case "DescribeIpamPools" -> handleDescribeIpamPools(params, region);
                case "DeleteIpamPool" -> handleDeleteIpamPool(params, region);
                case "ModifyIpamPool" -> handleModifyIpamPool(params, region);
                case "AssociateIpamByoasn" -> handleAssociateIpamByoasn(params, region);
                case "DescribeIpamByoasn" -> handleDescribeIpamByoasn(params, region);
                case "DisassociateIpamByoasn" -> handleDisassociateIpamByoasn(params, region);
                case "ProvisionIpamPoolCidr" -> handleProvisionIpamPoolCidr(params, region);
                case "GetIpamPoolCidrs" -> handleGetIpamPoolCidrs(params, region);
                case "AllocateIpamPoolCidr" -> handleAllocateIpamPoolCidr(params, region);
                case "ReleaseIpamPoolAllocation" -> handleReleaseIpamPoolAllocation(params, region);
                case "GetIpamPoolAllocations" -> handleGetIpamPoolAllocations(params, region);
                default -> Ec2ErrorResponses.of("UnsupportedOperation",
                        "Operation " + action + " is not supported.", 400);
            };
        } catch (AwsException e) {
            return Ec2ErrorResponses.of(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ─── Parameter helpers ────────────────────────────────────────────────────

    private String firstPresent(MultivaluedMap<String, String> p, String first, String second) {
        String value = p.getFirst(first);
        return value != null && !value.isBlank() ? value : p.getFirst(second);
    }

    private List<String> getListOrSingle(MultivaluedMap<String, String> p, String prefix) {
        List<String> result = getList(p, prefix);
        if (result.isEmpty()) {
            String single = p.getFirst(prefix);
            if (single != null && !single.isBlank()) {
                result.add(single);
            }
        }
        return result;
    }

    private int parseIntParam(MultivaluedMap<String, String> p, String name, int defaultValue) {
        String val = p.getFirst(name);
        if (val == null || val.isEmpty()) return defaultValue;
        return integerValue(val);
    }

    /**
     * An integer member's value. AWS refuses one that isn't an integer, or is past the integer range, with
     * {@code InvalidParameterValue} "Invalid integer value ..." before anything else, a dry run included (measured in
     * us-east-1 on {@code MaxResults}, {@code RuleNumber}, {@code MinCount}, {@code DeviceIndex}, {@code FromPort}
     * and {@code InstanceCount}).
     */
    private static int integerValue(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalidInteger(value);
        }
    }

    /** As {@link #integerValue}, for a long member: AWS answers the same ({@code TargetVersion}, {@code CurrentVersion}). */
    private static long longValue(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw invalidInteger(value);
        }
    }

    /** The value is echoed as the client wrote it, any character an XML document can't carry replaced. */
    private static AwsException invalidInteger(String value) {
        return new AwsException("InvalidParameterValue", "Invalid integer value " + XmlBuilder.cleaned(value), 400);
    }

    /**
     * {@code MaxResults} when the request sets it, read before a dry run is answered: AWS refuses a value that isn't an
     * integer ahead of {@code DryRunOperation}, and answers the dry run for one outside the call's range (measured in
     * us-east-1).
     */
    private Integer optionalMaxResults(MultivaluedMap<String, String> p) {
        String value = p.getFirst("MaxResults");
        return value == null || value.isEmpty() ? null : parseIntParam(p, "MaxResults", 0);
    }

    private List<BlockDeviceMapping> parseBlockDeviceMappings(MultivaluedMap<String, String> p) {
        List<BlockDeviceMapping> mappings = new ArrayList<>();
        for (int i = 1; ; i++) {
            String prefix = "BlockDeviceMapping." + i;
            String deviceName = p.getFirst(prefix + ".DeviceName");
            String snapshotId = p.getFirst(prefix + ".Ebs.SnapshotId");
            String volumeSize = p.getFirst(prefix + ".Ebs.VolumeSize");
            String volumeType = p.getFirst(prefix + ".Ebs.VolumeType");
            String deleteOnTermination = p.getFirst(prefix + ".Ebs.DeleteOnTermination");
            String encrypted = p.getFirst(prefix + ".Ebs.Encrypted");
            boolean hasEbs = snapshotId != null || volumeSize != null || volumeType != null
                    || deleteOnTermination != null || encrypted != null;
            if (deviceName == null && !hasEbs) {
                break;
            }
            if (deviceName == null || deviceName.isBlank()) {
                throw new AwsException("InvalidParameterValue",
                        "BlockDeviceMapping." + i + ".DeviceName is required.", 400);
            }
            BlockDeviceMapping mapping = new BlockDeviceMapping();
            mapping.setDeviceName(deviceName);
            EbsBlockDevice ebs = new EbsBlockDevice();
            ebs.setSnapshotId(snapshotId);
            ebs.setVolumeSize(parseOptionalInt(volumeSize));
            ebs.setVolumeType(volumeType);
            ebs.setDeleteOnTermination(parseOptionalBoolean(deleteOnTermination,
                    prefix + ".Ebs.DeleteOnTermination"));
            ebs.setEncrypted(parseOptionalBoolean(encrypted, prefix + ".Ebs.Encrypted"));
            mapping.setEbs(ebs);
            mappings.add(mapping);
        }
        return mappings;
    }

    private Integer parseOptionalInt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return integerValue(value);
    }

    private static Boolean parseOptionalBoolean(String value, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new AwsException("InvalidParameterValue", name + " is not a valid boolean.", 400);
    }

    /**
     * Reads the {@code IpPermissions.N} list of an authorize/revoke request.
     *
     * <p>Each permission carries up to four kinds of source, and every one of them has to be read
     * here or it is silently dropped before the service layer ever sees it (#2190). Note the EC2
     * Query protocol serializes the {@code UserIdGroupPairs} member under the wire name
     * {@code Groups}, which is why a group reference arrives as
     * {@code IpPermissions.1.Groups.1.GroupId} rather than under the SDK-facing field name.
     */
    private List<IpPermission> parseIpPermissions(MultivaluedMap<String, String> p, String prefix) {
        List<IpPermission> perms = new ArrayList<>();
        for (int i = 1; ; i++) {
            String proto = p.getFirst(prefix + "." + i + ".IpProtocol");
            if (proto == null) {
                break;
            }
            IpPermission perm = new IpPermission();
            perm.setIpProtocol(proto);
            String fromPort = p.getFirst(prefix + "." + i + ".FromPort");
            String toPort = p.getFirst(prefix + "." + i + ".ToPort");
            if (fromPort != null) {
                perm.setFromPort(integerValue(fromPort));
            }
            if (toPort != null) {
                perm.setToPort(integerValue(toPort));
            }
            for (int j = 1; ; j++) {
                String cidr = p.getFirst(prefix + "." + i + ".IpRanges." + j + ".CidrIp");
                if (cidr == null) {
                    cidr = p.getFirst(prefix + "." + i + ".IpRanges." + j);
                }
                if (cidr == null) {
                    break;
                }
                String desc = p.getFirst(prefix + "." + i + ".IpRanges." + j + ".Description");
                perm.getIpRanges().add(new IpRange(cidr, desc));
            }
            for (int j = 1; ; j++) {
                String cidr = p.getFirst(prefix + "." + i + ".Ipv6Ranges." + j + ".CidrIpv6");
                if (cidr == null) {
                    break;
                }
                String desc = p.getFirst(prefix + "." + i + ".Ipv6Ranges." + j + ".Description");
                perm.getIpv6Ranges().add(new Ipv6Range(cidr, desc));
            }
            for (int j = 1; ; j++) {
                String base = prefix + "." + i + ".Groups." + j;
                String groupId = p.getFirst(base + ".GroupId");
                String groupName = p.getFirst(base + ".GroupName");
                String userId = p.getFirst(base + ".UserId");
                String desc = p.getFirst(base + ".Description");
                // A default-VPC caller may reference a group by name alone, so the loop cannot end
                // on a missing GroupId.
                if (groupId == null && groupName == null && userId == null && desc == null) {
                    break;
                }
                UserIdGroupPair pair = new UserIdGroupPair();
                pair.setGroupId(groupId);
                pair.setGroupName(groupName);
                pair.setUserId(userId);
                pair.setDescription(desc);
                perm.getUserIdGroupPairs().add(pair);
            }
            for (int j = 1; ; j++) {
                String prefixListId = p.getFirst(prefix + "." + i + ".PrefixListIds." + j + ".PrefixListId");
                if (prefixListId == null) {
                    break;
                }
                String desc = p.getFirst(prefix + "." + i + ".PrefixListIds." + j + ".Description");
                perm.getPrefixListIds().add(new PrefixListId(prefixListId, desc));
            }
            perms.add(perm);
        }
        return perms;
    }

    /**
     * Reads a request's tag specifications. Most EC2 actions carry them under the wire name
     * {@code TagSpecification}, but a handful, {@code CreateTransitGatewayVpcAttachment} among
     * them, declare no {@code locationName} and so serialize as {@code TagSpecifications}. Both
     * spellings are read, because an action that used the plural silently lost every tag.
     *
     * <p>Every tag constraint CreateTags enforces that does not need the resource runs here,
     * before the caller creates anything, so a rejected specification leaves nothing behind:
     * reserved keys, key and value lengths and the per-resource limit. A caller whose reference
     * allows only some resource types passes them as {@code allowedResourceTypes}, and a
     * specification naming anything else is rejected; the other callers read only the
     * specification that matches, as they always did.
     */
    private List<Tag> parseTagsForResource(MultivaluedMap<String, String> p, String resourceType) {
        return parseTagsForResource(p, resourceType, Set.of());
    }

    /**
     * A launch template's tags for one resource type with the request's for the same type over them: a launch gets
     * both, and a request tag replaces the template's tag of the same key. The two together count toward the
     * resource's tag limit, so the merged list is checked here, before the launch creates anything.
     */
    private static List<Tag> withTemplateTags(List<Tag> templateTags, List<Tag> requestTags) {
        if (templateTags.isEmpty()) {
            return requestTags;
        }
        Map<String, Tag> merged = new LinkedHashMap<>();
        templateTags.forEach(tag -> merged.put(tag.getKey(), tag));
        requestTags.forEach(tag -> merged.put(tag.getKey(), tag));
        List<Tag> effective = new ArrayList<>(merged.values());
        Ec2Service.validateNewResourceTags(effective);
        return effective;
    }

    private List<Tag> parseTagsForResource(MultivaluedMap<String, String> p, String resourceType,
                                         Set<String> allowedResourceTypes) {
        List<Tag> tags = new ArrayList<>();
        for (String prefix : new String[] {"TagSpecification", "TagSpecifications"}) {
            for (int i = 1; ; i++) {
                String specificationPrefix = prefix + "." + i + ".";
                String resType = p.getFirst(specificationPrefix + "ResourceType");
                if (resType == null && p.keySet().stream().noneMatch(key -> key.startsWith(specificationPrefix))) {
                    break;
                }
                if (!allowedResourceTypes.isEmpty() && (resType == null || !allowedResourceTypes.contains(resType))) {
                    throw new AwsException("InvalidParameterValue",
                            "Tag specification resource type '" + (resType == null ? "" : resType)
                                    + "' is not valid for this operation. "
                                    + validResourceTypeMessage(allowedResourceTypes), 400);
                }
                if (resType == null) {
                    break;
                }
                if (resourceType.equals(resType)) {
                    for (int j = 1; ; j++) {
                        String key = p.getFirst(prefix + "." + i + ".Tag." + j + ".Key");
                        if (key == null) break;
                        String value = p.getFirst(prefix + "." + i + ".Tag." + j + ".Value");
                        tags.add(creationTag(key, value));
                    }
                }
            }
        }
        if (tags.stream().anyMatch(tag -> Ec2Service.isAwsTagKey(tag.getKey()))) {
            String code = switch (resourceType) {
                case "vpc", "subnet", "security-group-rule", "spot-instances-request" -> "InvalidParameter";
                default -> "InvalidParameterValue";
            };
            throw new AwsException(code, "Tag keys starting with 'aws:' are reserved for internal use", 400);
        }
        Ec2Service.validateNewResourceTags(tags);
        return tags;
    }

    private static String validResourceTypeMessage(Set<String> allowedResourceTypes) {
        List<String> types = new ArrayList<>(allowedResourceTypes);
        Collections.sort(types);
        if (types.size() == 1) {
            return "The valid resource type is '" + types.getFirst() + "'.";
        }
        return "The valid resource types are '" + String.join("' and '", types) + "'.";
    }

    /**
     * Reads the {@code SubnetConfiguration.N} list shared by CreateVpcEndpoint and
     * ModifyVpcEndpoint. The EC2 query protocol flattens the list under the member's
     * locationName, so the wire form is {@code SubnetConfiguration.1.SubnetId} alongside
     * {@code .Ipv4} and {@code .Ipv6}, numbered from 1. An entry carrying only addresses and no
     * subnet ends the list, since the subnet is what an address is assigned within.
     */
    private List<VpcEndpointSubnetConfiguration> parseSubnetConfigurations(MultivaluedMap<String, String> p) {
        List<VpcEndpointSubnetConfiguration> configurations = new ArrayList<>();
        for (int i = 1; ; i++) {
            String prefix = "SubnetConfiguration." + i;
            String subnetId = p.getFirst(prefix + ".SubnetId");
            if (subnetId == null) {
                break;
            }
            configurations.add(new VpcEndpointSubnetConfiguration(
                    subnetId, p.getFirst(prefix + ".Ipv4"), p.getFirst(prefix + ".Ipv6")));
        }
        return configurations;
    }

    // Apply tags supplied inline on a create call (TagSpecification) to the resource, so
    // they round-trip on the next Describe* — otherwise the provider sees phantom tag drift.
    private void applyResourceTags(List<Tag> tagList, String region, String resourceId) {
        if (!tagList.isEmpty()) {
            service.createTags(region, List.of(resourceId), tagList);
        }
    }

    // "The same tag is applied to all of the snapshots that are created": every Ebs mapping of
    // the image Floci just recorded carries one of those fresh snapshot ids.
    private void applyImageSnapshotTags(List<Tag> snapshotTags, String region, Image image) {
        if (snapshotTags.isEmpty()) {
            return;
        }
        for (BlockDeviceMapping mapping : image.getBlockDeviceMappings()) {
            if (mapping.getEbs() != null && mapping.getEbs().getSnapshotId() != null) {
                service.createTags(region, List.of(mapping.getEbs().getSnapshotId()), snapshotTags);
            }
        }
    }

    // Each rule gets its own copy so mutating one rule's tag list can never leak into the
    // others authorized in the same batch, and the copy also feeds the response XML.
    private void applySecurityGroupRuleTags(List<Tag> ruleTags, String region, List<SecurityGroupRule> rules) {
        if (ruleTags.isEmpty()) {
            return;
        }
        for (SecurityGroupRule rule : rules) {
            service.createTags(region, List.of(rule.getSecurityGroupRuleId()), ruleTags);
            rule.setTags(new ArrayList<>(ruleTags));
        }
    }

    // ─── EBS encryption defaults ─────────────────────────────────────────────

    private Response handleGetEbsEncryptionByDefault(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return ebsEncryptionBooleanResponse("GetEbsEncryptionByDefaultResponse",
                ebsEncryptionService.getEbsEncryptionByDefault(region));
    }

    private Response handleEnableEbsEncryptionByDefault(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return ebsEncryptionBooleanResponse("EnableEbsEncryptionByDefaultResponse",
                ebsEncryptionService.enableEbsEncryptionByDefault(region));
    }

    private Response handleDisableEbsEncryptionByDefault(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return ebsEncryptionBooleanResponse("DisableEbsEncryptionByDefaultResponse",
                ebsEncryptionService.disableEbsEncryptionByDefault(region));
    }

    private Response handleGetEbsDefaultKmsKeyId(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return ebsKmsKeyResponse("GetEbsDefaultKmsKeyIdResponse",
                ebsEncryptionService.getEbsDefaultKmsKeyId(region));
    }

    private Response handleModifyEbsDefaultKmsKeyId(MultivaluedMap<String, String> p, String region) {
        return ebsKmsKeyResponse("ModifyEbsDefaultKmsKeyIdResponse",
                ebsEncryptionService.modifyEbsDefaultKmsKeyId(region, p.getFirst("KmsKeyId"), dryRun(p)));
    }

    private Response handleResetEbsDefaultKmsKeyId(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return ebsKmsKeyResponse("ResetEbsDefaultKmsKeyIdResponse",
                ebsEncryptionService.resetEbsDefaultKmsKeyId(region));
    }

    private Response ebsEncryptionBooleanResponse(String rootElement, boolean enabled) {
        XmlBuilder xml = new XmlBuilder()
                .start(rootElement, AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("ebsEncryptionByDefault", String.valueOf(enabled))
                .end(rootElement);
        return xmlResponse(xml.build());
    }

    private Response handleEnableImageBlockPublicAccess(MultivaluedMap<String, String> p, String region) {
        String state = p.getFirst(Ec2BlockPublicAccessService.Setting.IMAGE.parameterName());
        blockPublicAccessService.validateEnableState(Ec2BlockPublicAccessService.Setting.IMAGE, state);
        checkDryRun(p);
        return blockPublicAccessResponse("EnableImageBlockPublicAccessResponse", "imageBlockPublicAccessState",
                blockPublicAccessService.enable(Ec2BlockPublicAccessService.Setting.IMAGE, region, state), null);
    }

    private Response handleDisableImageBlockPublicAccess(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return blockPublicAccessResponse("DisableImageBlockPublicAccessResponse", "imageBlockPublicAccessState",
                blockPublicAccessService.disable(Ec2BlockPublicAccessService.Setting.IMAGE, region), null);
    }

    private Response handleGetImageBlockPublicAccessState(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return blockPublicAccessResponse("GetImageBlockPublicAccessStateResponse", "imageBlockPublicAccessState",
                blockPublicAccessService.getState(Ec2BlockPublicAccessService.Setting.IMAGE, region), "account");
    }

    private Response handleEnableSnapshotBlockPublicAccess(MultivaluedMap<String, String> p, String region) {
        // Validate State before honoring DryRun. AWS returns DryRunOperation only once the
        // request would otherwise have succeeded, so a bad State still fails on its own error.
        String state = p.getFirst(Ec2BlockPublicAccessService.Setting.SNAPSHOT.parameterName());
        blockPublicAccessService.validateEnableState(Ec2BlockPublicAccessService.Setting.SNAPSHOT, state);
        checkDryRun(p);
        return blockPublicAccessResponse("EnableSnapshotBlockPublicAccessResponse", "state",
                blockPublicAccessService.enable(Ec2BlockPublicAccessService.Setting.SNAPSHOT, region, state), null);
    }

    private Response handleDisableSnapshotBlockPublicAccess(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return blockPublicAccessResponse("DisableSnapshotBlockPublicAccessResponse", "state",
                blockPublicAccessService.disable(Ec2BlockPublicAccessService.Setting.SNAPSHOT, region), null);
    }

    private Response handleGetSnapshotBlockPublicAccessState(MultivaluedMap<String, String> p, String region) {
        // Only GetSnapshotBlockPublicAccessState carries managedBy, and Floci has no
        // declarative-policy layer, so the account always owns the state.
        checkDryRun(p);
        return blockPublicAccessResponse("GetSnapshotBlockPublicAccessStateResponse", "state",
                blockPublicAccessService.getState(Ec2BlockPublicAccessService.Setting.SNAPSHOT, region), "account");
    }

    private Response blockPublicAccessResponse(String rootElement, String stateElement, String state,
                                               String managedBy) {
        XmlBuilder xml = new XmlBuilder()
                .start(rootElement, AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem(stateElement, state)
                .elem("managedBy", managedBy)
                .end(rootElement);
        return xmlResponse(xml.build());
    }

    private Response ebsKmsKeyResponse(String rootElement, String kmsKeyId) {
        XmlBuilder xml = new XmlBuilder()
                .start(rootElement, AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("kmsKeyId", kmsKeyId)
                .end(rootElement);
        return xmlResponse(xml.build());
    }

    // ─── Instance handlers ────────────────────────────────────────────────────

    private Response handleRunInstances(MultivaluedMap<String, String> p, String region) {
        String clientToken = p.getFirst("ClientToken");
        if (dryRun(p) || !isSet(clientToken)) {
            return runInstances(p, region);
        }
        return service.withRunInstancesClientToken(region, clientToken, () -> runInstances(p, region));
    }

    private Response runInstances(MultivaluedMap<String, String> p, String region) {
        // A retry of a call whose answer was lost gets the first call's reservation, with nothing applied again.
        // It is matched on the request as sent, before a launch template or anything else is resolved.
        String tokenScope = null;
        if (!dryRun(p) && isSet(p.getFirst("ClientToken"))) {
            tokenScope = service.runInstancesTokenScope(region,
                    firstNonBlank(p.getFirst("SubnetId"), p.getFirst("NetworkInterface.1.SubnetId")),
                    p.getFirst("Placement.AvailabilityZone"));
            Optional<Reservation> replay = service.replayRunInstances(region, p.getFirst("ClientToken"), tokenScope,
                    runInstancesRequest(p));
            if (replay.isPresent()) {
                return runInstancesResponse(region, replay.get());
            }
        }
        String imageId = p.getFirst("ImageId");
        String instanceType = p.getFirst("InstanceType");
        int minCount = parseRunInstancesCount(p, "MinCount");
        int maxCount = parseRunInstancesCount(p, "MaxCount");
        if (maxCount < minCount) {
            throw new AwsException("InvalidParameterValue", "MaxCount must be greater than or equal to MinCount", 400);
        }
        String keyName = p.getFirst("KeyName");
        String subnetId = Ec2LaunchTemplateInputs.requestSubnetId(p);
        // The launch-time public-IP override arrives either on the primary
        // network interface spec (the shape Terraform's
        // associate_public_ip_address sends) or as the legacy top-level
        // parameter. AWS rejects both at once, so the interface spec wins when
        // present. Absent means "use the subnet's MapPublicIpOnLaunch default".
        String assocParam = p.getFirst("NetworkInterface.1.AssociatePublicIpAddress");
        if (assocParam == null) {
            assocParam = p.getFirst("AssociatePublicIpAddress");
        }
        Boolean associatePublicIp = assocParam == null ? null : Boolean.parseBoolean(assocParam);
        // The primary private address arrives in three shapes. Terraform's aws_instance moves
        // private_ip onto the interface spec whenever it sends one, and the AWS CLI moves
        // --private-ip-address there too, as the primary PrivateIpAddresses entry, once an
        // interface-only option such as --associate-public-ip-address builds the spec. The
        // top-level form together with any interface spec is refused below.
        String privateIpAddress = p.getFirst("NetworkInterface.1.PrivateIpAddress");
        if (!isSet(privateIpAddress)) {
            privateIpAddress = primaryPrivateIpAddress(p, "NetworkInterface.1");
        }
        if (!isSet(privateIpAddress)) {
            privateIpAddress = p.getFirst("PrivateIpAddress");
        }
        // floci-kt9: override-default-eni hands RunInstances a pre-existing standalone ENI as
        // the instance's primary interface (network_interface { network_interface_id = ... }).
        String networkInterfaceId = p.getFirst("NetworkInterface.1.NetworkInterfaceId");
        int networkInterfaceDeviceIndex = parseIntParam(p, "NetworkInterface.1.DeviceIndex", 0);
        String interfaceDescription = networkInterfaceDeviceIndex == 0 ? p.getFirst("NetworkInterface.1.Description") : null;
        Boolean explicitDeleteOnTermination = parseOptionalBoolean(p.getFirst("NetworkInterface.1.DeleteOnTermination"), "NetworkInterface.1.DeleteOnTermination");
        String clientToken = p.getFirst("ClientToken");
        // With a primary interface spec the groups travel on it: Terraform's aws_instance sends that
        // shape whenever private_ip or associate_public_ip_address is set. A spec with another device
        // index is a secondary interface, whose groups are not the instance's.
        Ec2LaunchTemplateInputs.validateInstanceGroups(!getList(p, "SecurityGroupId").isEmpty(),
                Ec2LaunchTemplateInputs.suppliesInterfaces(p));
        List<String> sgIds = Ec2LaunchTemplateInputs.requestSecurityGroupIds(p);

        // UserData is base64-encoded in the wire format
        String userDataEncoded = p.getFirst("UserData");
        String userData = null;
        if (userDataEncoded != null && !userDataEncoded.isBlank()) {
            userData = Ec2UserDataDecoder.decode(userDataEncoded);
        }

        // Parse TagSpecifications. AWS applies each specification to exactly the resource
        // type it names, so the interfaces and volumes RunInstances creates are tagged only by a
        // ResourceType=network-interface or ResourceType=volume specification - never by the
        // instance's own tags.
        List<Tag> instanceTags = parseTagsForResource(p, "instance");
        List<Tag> networkInterfaceTags = parseTagsForResource(p, "network-interface");
        List<Tag> volumeTags = parseTagsForResource(p, "volume");
        // Resolved after tag parsing so reserved tags are refused before any service call.
        String iamInstanceProfileArn = service.resolveLaunchIamInstanceProfileArn(
                p.getFirst("IamInstanceProfile.Name"), p.getFirst("IamInstanceProfile.Arn"));

        // Absent fields stay null so the launch default, or the launch template's value, applies.
        LaunchTemplateData.MetadataOptions metadataOptions = Ec2LaunchTemplateInputs.metadataOptions(p,
                "MetadataOptions.");
        String creditSpecificationCpuCredits = p.getFirst("CreditSpecification.CpuCredits");
        String marketType = p.getFirst("InstanceMarketOptions.MarketType");

        List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings =
                Ec2LaunchTemplateInputs.blockDeviceMappings(p, "");

        LaunchTemplateData launchTemplateData = resolveRunInstancesLaunchTemplateData(
                p, region, userDataEncoded == null || userDataEncoded.isBlank());
        boolean suppliedInterfaces = Ec2LaunchTemplateInputs.suppliesInterfaces(p);
        // What the launch takes from its template, as its authorization read it (Ec2StoredResourceArns).
        LaunchTemplateData taken = launchTemplateData == null ? null
                : Ec2LaunchTemplateInputs.taken(launchTemplateData, p);
        boolean anyInterfaces = suppliedInterfaces
                || launchTemplateData != null && !launchTemplateData.getNetworkInterfaces().isEmpty();
        Ec2LaunchTemplateInputs.validateInstancePlacement(p.getFirst("SubnetId"), p.getFirst("PrivateIpAddress"),
                anyInterfaces);
        if (launchTemplateData != null) {
            if (marketType == null && launchTemplateData.getInstanceMarketOptions() != null) {
                marketType = launchTemplateData.getInstanceMarketOptions().getMarketType();
            }
            blockDeviceMappings = Ec2LaunchTemplateInputs.launchMappings(launchTemplateData, blockDeviceMappings);
            // With neither request interfaces nor, after the checks above, a request SubnetId
            // or PrivateIpAddress, the template's primary interface places the launch.
            LaunchTemplateData.NetworkInterface templatePrimary = taken.primaryNetworkInterface();
            if (templatePrimary != null) {
                interfaceDescription = templatePrimary.getDescription();
                subnetId = templatePrimary.getSubnetId();
                privateIpAddress = templatePrimary.getPrivateIpAddress();
                if (associatePublicIp == null) {
                    associatePublicIp = templatePrimary.getAssociatePublicIpAddress();
                }
                // An existing interface the template names is the instance's primary, as one
                // named on the request would be.
                if (isSet(templatePrimary.getNetworkInterfaceId())) {
                    networkInterfaceId = templatePrimary.getNetworkInterfaceId();
                    networkInterfaceDeviceIndex = 0;
                }
            }
            metadataOptions = Ec2LaunchTemplateInputs.launchMetadataOptions(launchTemplateData, metadataOptions);
            if (launchTemplateData.getCreditSpecification() != null) {
                creditSpecificationCpuCredits = firstNonBlank(creditSpecificationCpuCredits,
                        launchTemplateData.getCreditSpecification().getCpuCredits());
            }
            imageId = firstNonBlank(imageId, taken.getImageId());
            instanceType = Ec2LaunchTemplateInputs.instanceType(p, taken);
            keyName = firstNonBlank(keyName, taken.getKeyName());
            if (userDataEncoded == null || userDataEncoded.isBlank()) {
                userData = launchTemplateData.getUserData();
                userDataEncoded = launchTemplateData.getEncodedUserData();
            }
            if (iamInstanceProfileArn == null) {
                iamInstanceProfileArn = service.iamInstanceProfileArn(launchTemplateData);
            }
            if (sgIds.isEmpty()) {
                sgIds = new ArrayList<>(taken.getSecurityGroupIds());
            }
            instanceTags = withTemplateTags(launchTemplateData.getInstanceTags(), instanceTags);
            networkInterfaceTags = withTemplateTags(launchTemplateData.tagsForResource("network-interface"),
                    networkInterfaceTags);
            volumeTags = withTemplateTags(launchTemplateData.tagsForResource("volume"), volumeTags);
        }
        // Each device as the launch applies it, a request entry merged into its template's device, as AWS checks it.
        Ec2Service.requireLaunchableIopsAndThroughput(blockDeviceMappings);

        LaunchTemplateData.CapacityReservationSpecification capacitySpecification = taken == null
                ? null : taken.getCapacityReservationSpecification();
        if (anyParamStartsWith(p, "CapacityReservationSpecification.")) {
            capacitySpecification = new LaunchTemplateData.CapacityReservationSpecification();
            capacitySpecification.setCapacityReservationPreference(
                    p.getFirst("CapacityReservationSpecification.CapacityReservationPreference"));
            if (anyParamStartsWith(p, "CapacityReservationSpecification.CapacityReservationTarget.")) {
                LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
                target.setCapacityReservationId(
                        p.getFirst("CapacityReservationSpecification.CapacityReservationTarget.CapacityReservationId"));
                target.setCapacityReservationResourceGroupArn(p.getFirst(
                        "CapacityReservationSpecification.CapacityReservationTarget.CapacityReservationResourceGroupArn"));
                capacitySpecification.setCapacityReservationTarget(target);
            }
        }

        Ec2LaunchTemplateInputs.validateInterfaceDeletion(networkInterfaceId, explicitDeleteOnTermination);

        String shutdownBehavior = p.getFirst("InstanceInitiatedShutdownBehavior");
        if (shutdownBehavior == null && launchTemplateData != null) {
            shutdownBehavior = launchTemplateData.getInstanceInitiatedShutdownBehavior();
        }
        // The request's EbsOptimized wins over a launch template's. CloudFormation, Auto Scaling and Fleet launches
        // pass none, and read false.
        Reservation res = service.runInstances(region, imageId, instanceType, minCount, maxCount,
                keyName, sgIds, subnetId, clientToken, instanceTags, userData, iamInstanceProfileArn,
                associatePublicIp, networkInterfaceId, networkInterfaceDeviceIndex,
                p.getFirst("Placement.AvailabilityZone"), metadataOptions,
                creditSpecificationCpuCredits, userDataEncoded, dryRun(p),
                p.getFirst("Placement.HostId"), p.getFirst("Placement.Tenancy"), blockDeviceMappings,
                "spot".equals(marketType), privateIpAddress, capacitySpecification, shutdownBehavior,
                interfaceDescription, Ec2LaunchTemplateInputs.ebsOptimized(p, taken));

        // Apply an explicit NetworkInterface.1.DeleteOnTermination to the launched instance.
        if (explicitDeleteOnTermination != null) {
            for (Instance inst : res.getInstances()) {
                service.setNetworkInterfaceDeleteOnTermination(region, inst.getInstanceId(),
                        explicitDeleteOnTermination);
            }
        }

        if (!networkInterfaceTags.isEmpty()) {
            List<String> eniIds = new ArrayList<>();
            for (Instance inst : res.getInstances()) {
                inst.getNetworkInterfaces().forEach(eni -> eniIds.add(eni.getNetworkInterfaceId()));
            }
            if (!eniIds.isEmpty()) {
                service.createTags(region, eniIds, networkInterfaceTags);
            }
        }
        if (!volumeTags.isEmpty() && !res.getLaunchVolumeIds().isEmpty()) {
            service.createTags(region, res.getLaunchVolumeIds(), volumeTags);
        }
        // Recorded once the whole call has succeeded, so a retry of a call that failed part way launches again.
        if (tokenScope != null) {
            service.recordRunInstancesRequest(region, res, tokenScope, runInstancesRequest(p));
        }
        return runInstancesResponse(region, res);
    }

    /** A RunInstances request as sent, every parameter but the token and the dry-run flag, in a stable order. */
    private static List<String> runInstancesRequest(MultivaluedMap<String, String> p) {
        List<String> request = new ArrayList<>();
        new TreeMap<>(p).forEach((name, values) -> {
            if (!RUN_INSTANCES_UNCOMPARED.contains(name) && !name.startsWith("X-Amz-")) {
                values.forEach(value -> request.add(name + "=" + value));
            }
        });
        return request;
    }

    private Response runInstancesResponse(String region, Reservation res) {
        XmlBuilder xml = new XmlBuilder()
                .start("RunInstancesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("reservationId", res.getReservationId())
                .elem("ownerId", res.getOwnerId())
                .start("groupSet").end("groupSet")
                .start("instancesSet");
        Map<String, String> capacityAssociations = service.capacityReservationAssociations(region);
        Map<String, List<VolumeAttachment>> volumeAttachments = service.instanceVolumeAttachments(res.getInstances());
        Ec2Service.ElasticAddresses elasticAddresses = service.elasticAddresses(region);
        for (Instance inst : res.getInstances()) {
            xml.start("item").raw(instanceXml(inst, capacityAssociations, volumeAttachments, elasticAddresses))
                    .end("item");
        }
        xml.end("instancesSet")
                .end("RunInstancesResponse");
        return xmlResponse(xml.build());
    }

    private int parseRunInstancesCount(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null) {
            return 1;
        }
        int count = integerValue(value);
        if (count > 0) {
            return count;
        }
        throw new AwsException("InvalidParameterValue", name + " must be a positive integer", 400);
    }

    /**
     * The address of the {@code PrivateIpAddresses} entry an interface spec marks {@code Primary},
     * or null when it marks none. Secondary entries are not applied.
     */
    private static String primaryPrivateIpAddress(MultivaluedMap<String, String> p, String interfacePrefix) {
        for (int i = 1; ; i++) {
            String entry = interfacePrefix + ".PrivateIpAddresses." + i;
            String address = p.getFirst(entry + ".PrivateIpAddress");
            if (address == null) {
                return null;
            }
            if (Boolean.parseBoolean(p.getFirst(entry + ".Primary"))) {
                return address;
            }
        }
    }

    private LaunchTemplateData resolveRunInstancesLaunchTemplateData(MultivaluedMap<String, String> p, String region,
                                                                     boolean decodeUserData) {
        RunInstancesTemplate template = runInstancesTemplate(p);
        if (template == null) {
            return null;
        }
        return service.resolveLaunchTemplateData(region, template.id(), template.name(), template.version(),
                decodeUserData);
    }

    /**
     * What a RunInstances request {@code p} takes from the version of the launch template it names beside its own
     * parameters ({@link Ec2LaunchTemplateInputs#taken}), as the launch then applies it, read without changing the
     * template ({@link Ec2Service#heldLaunchTemplateData}); empty for a request naming no template, or one the caller
     * does not hold.
     */
    Optional<LaunchTemplateData> runInstancesTemplateTaken(MultivaluedMap<String, String> p, String region) {
        RunInstancesTemplate template = runInstancesTemplate(p);
        return template == null ? Optional.empty()
                : service.heldLaunchTemplateData(region, template.id(), template.name(), template.version())
                        .map(data -> Ec2LaunchTemplateInputs.taken(data, p));
    }

    /** The launch template a RunInstances request names, by its id or its name, and the version; null for none. */
    private static RunInstancesTemplate runInstancesTemplate(MultivaluedMap<String, String> p) {
        String id = p.getFirst("LaunchTemplate.LaunchTemplateId");
        String name = p.getFirst("LaunchTemplate.LaunchTemplateName");
        if ((id == null || id.isBlank()) && (name == null || name.isBlank())) {
            return null;
        }
        return new RunInstancesTemplate(id, name, p.getFirst("LaunchTemplate.Version"));
    }

    private record RunInstancesTemplate(String id, String name, String version) {
    }

    /**
     * Handles the synchronous EC2 Fleet form used by Karpenter for node launches and
     * authorization dry-runs. Floci does not model fleet requests as a separate long-lived
     * resource: an instant fleet is represented by the instances it launches, which keeps
     * DescribeInstances and termination behavior consistent with RunInstances.
     *
     * <p>Its configs are read under the wire name botocore gives the operation's
     * {@code LaunchTemplateConfigs}, as the generated IAM table reads them, and each launch takes
     * from its config's template what its authorization checks as {@code ec2:RunInstances}
     * ({@link Ec2LaunchTemplateInputs#fleetConfigs}, {@link Ec2LaunchTemplateInputs#fleetTaken}),
     * so a fleet launches from no template, and takes nothing from one, its authorization has
     * not read.</p>
     */
    private Response handleCreateFleet(String operation, MultivaluedMap<String, String> p, String region) {
        String fleetType = firstNonBlank(p.getFirst("Type"), "instant");
        if (!"instant".equals(fleetType)) {
            throw new AwsException("InvalidParameterValue",
                    "Only instant fleets are supported for local EC2 launches.", 400);
        }
        String capacityType = firstNonBlank(
                p.getFirst("TargetCapacitySpecification.DefaultTargetCapacityType"), "on-demand");
        if (!Set.of("on-demand", "spot").contains(capacityType)) {
            throw new AwsException("InvalidParameterValue",
                    "DefaultTargetCapacityType must be on-demand or spot.", 400);
        }

        int targetCapacity = parseIntParam(p, "TargetCapacitySpecification.TotalTargetCapacity", 0);
        if (targetCapacity <= 0) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter TargetCapacitySpecification.TotalTargetCapacity.", 400);
        }

        List<FleetLaunch> launches = parseFleetLaunches(operation, p, region);
        if (launches.isEmpty()) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter LaunchTemplateConfigs.", 400);
        }

        // Resolve and validate every launch template before honoring DryRun. AWS returns
        // DryRunOperation only after it has established that the request could succeed.
        for (FleetLaunch launch : launches) {
            if (launch.imageId() == null || launch.imageId().isBlank()) {
                throw new AwsException("MissingParameter",
                        "Each fleet launch must specify an ImageId in the launch template or override.", 400);
            }
            if (launch.instanceType() == null || launch.instanceType().isBlank()) {
                throw new AwsException("MissingParameter",
                        "Each fleet launch must specify an InstanceType in the launch template or override.", 400);
            }
            // The template stored them unchecked; the launch would refuse them, so the dry run does.
            Ec2Service.validateMetadataOptions(launch.metadataOptions());
            Ec2Service.requireValidLaunchDevices(launch.blockDeviceMappings());
        }
        if (PlannedResources.capturing()) {
            tellFleetLaunches(region, launches, targetCapacity, capacityType, p.getFirst("ClientToken"));
        }
        checkDryRun(p);

        List<FleetLaunchResult> results = new ArrayList<>(targetCapacity);
        List<Reservation> launched = new ArrayList<>(targetCapacity);
        try {
            for (int i = 0; i < targetCapacity; i++) {
                FleetLaunch launch = Ec2LaunchTemplateInputs.fleetLaunchAt(launches, i);
                Reservation reservation = runFleetLaunch(region, launch, capacityType, p.getFirst("ClientToken"),
                        false);
                Instance instance = reservation.getInstances().get(0);
                launched.add(reservation);
                results.add(new FleetLaunchResult(instance, launch));
            }
        } catch (RuntimeException e) {
            if (!launched.isEmpty()) {
                LOG.warnv("CreateFleet failed after launching instances {0}; rolling them back: {1}",
                        launched.stream().map(r -> r.getInstances().get(0).getInstanceId()).toList(), e.getMessage());
                List<String> rollbackFailureInstanceIds = new ArrayList<>();
                List<RuntimeException> rollbackFailures = new ArrayList<>();
                for (Reservation reservation : launched) {
                    String instanceId = reservation.getInstances().get(0).getInstanceId();
                    try {
                        service.rollBackLaunch(region, reservation);
                    } catch (RuntimeException cleanupFailure) {
                        rollbackFailureInstanceIds.add(instanceId);
                        rollbackFailures.add(cleanupFailure);
                        LOG.errorv(cleanupFailure, "CreateFleet rollback failed for instance {0}: {1}",
                                instanceId, cleanupFailure.getMessage());
                    }
                }
                if (!rollbackFailures.isEmpty()) {
                    String rollbackMessage = "CreateFleet rollback incomplete for instance(s): "
                            + String.join(", ", rollbackFailureInstanceIds);
                    if (e instanceof AwsException awsFailure) {
                        AwsException enrichedFailure = new AwsException(
                                awsFailure.getErrorCode(),
                                awsFailure.getMessage() + " " + rollbackMessage,
                                awsFailure.getHttpStatus());
                        enrichedFailure.addSuppressed(e);
                        rollbackFailures.forEach(enrichedFailure::addSuppressed);
                        throw enrichedFailure;
                    }
                    rollbackFailures.forEach(e::addSuppressed);
                }
            }
            throw e;
        }

        XmlBuilder xml = new XmlBuilder()
                .start("CreateFleetResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("fleetId", "fleet-" + UUID.randomUUID().toString().replace("-", ""))
                .start("fleetInstanceSet");
        // AWS groups instances that share a launch template and overrides into one fleet
        // instance entry. Keep the first-seen order stable while collecting all instance IDs.
        Map<FleetLaunchKey, List<FleetLaunchResult>> groupedResults = new LinkedHashMap<>();
        for (FleetLaunchResult result : results) {
            groupedResults.computeIfAbsent(FleetLaunchKey.from(result.launch()), ignored -> new ArrayList<>())
                    .add(result);
        }
        for (List<FleetLaunchResult> group : groupedResults.values()) {
            FleetLaunchResult first = group.getFirst();
            Instance instance = first.instance();
            FleetLaunch launch = first.launch();
            xml.start("item")
                    .start("instanceIds");
            for (FleetLaunchResult result : group) {
                xml.elem("item", result.instance().getInstanceId());
            }
            xml.end("instanceIds")
                    .elem("instanceType", instance.getInstanceType())
                    .elem("availabilityZone", instance.getPlacement() != null
                            ? instance.getPlacement().getAvailabilityZone() : null)
                    .elem("subnetId", instance.getSubnetId())
                    .elem("lifecycle", capacityType)
                    .start("launchTemplateAndOverrides")
                    .start("launchTemplateSpecification")
                    .elem("launchTemplateId", launch.launchTemplateId())
                    .elem("launchTemplateName", launch.launchTemplateName())
                    .elem("version", launch.launchTemplateVersion())
                    .end("launchTemplateSpecification")
                    .start("overrides")
                    .elem("instanceType", launch.instanceType())
                    .elem("imageId", launch.imageId())
                    .elem("subnetId", launch.subnetId())
                    .elem("availabilityZone", launch.availabilityZone())
                    .end("overrides")
                    .end("launchTemplateAndOverrides")
                    .end("item");
        }
        xml.end("fleetInstanceSet")
                .end("CreateFleetResponse");
        return xmlResponse(xml.build());
    }

    /**
     * Launches one instance of a fleet's launch, as a dry run where {@code dryRun}: not EBS-optimized, which a fleet's
     * launch never is.
     */
    private Reservation runFleetLaunch(String region, FleetLaunch launch, String capacityType, String clientToken,
                                       boolean dryRun) {
        return service.runInstances(region, launch.imageId(), launch.instanceType(), 1, 1, launch.keyName(),
                launch.securityGroupIds(), launch.subnetId(), clientToken, launch.instanceTags(), launch.userData(),
                launch.iamInstanceProfileArn(), launch.associatePublicIpAddress(), null, 0,
                launch.availabilityZone(), launch.metadataOptions(), null, launch.encodedUserData(), dryRun, null,
                null, launch.blockDeviceMappings(), "spot".equals(capacityType), null,
                launch.capacityReservationSpecification());
    }

    /**
     * Tells the authorization CreateFleet is served for as a dry run each launch it makes from a launch template
     * ({@link PlannedResources#launch}): the config naming the template, what the launch takes from it
     * ({@link Ec2LaunchTemplateInputs#fleetTaken}), and, for each launch its target capacity reaches in turn
     * ({@link Ec2LaunchTemplateInputs#fleetLaunchAt}), what the launch's own dry run says it makes and uses
     * ({@link Ec2Service#runInstances}). Past one round the launches only repeat, so one round says what they make.
     * The volumes of the devices its override maps are the fleet's own: the override's mappings define them.
     */
    private void tellFleetLaunches(String region, List<FleetLaunch> launches, int targetCapacity,
                                   String capacityType, String clientToken) {
        int reached = Math.min(targetCapacity, launches.size());
        for (int i = 0; i < launches.size(); i++) {
            FleetLaunch launch = launches.get(i);
            PlannedResources.launch(launch.config(), launch.taken(), made -> made instanceof Volume volume
                    && volume.getAttachments().stream().anyMatch(attachment -> launch.definedMappings().stream()
                            .anyMatch(mapping -> Ec2Service.isSameDevice(mapping.getDeviceName(),
                                    attachment.getDevice()))),
                    i < reached ? () -> runFleetLaunch(region, launch, capacityType, clientToken, true) : null);
        }
    }

    private List<FleetLaunch> parseFleetLaunches(String operation, MultivaluedMap<String, String> p, String region) {
        List<FleetLaunch> launches = new ArrayList<>();
        List<Tag> fleetInstanceTags = parseTagsForResource(p, "instance");
        for (Ec2LaunchTemplateInputs.FleetConfig config : Ec2LaunchTemplateInputs.fleetConfigs(operation, p)) {
            LaunchTemplateData template = service.resolveLaunchTemplateData(
                    region, config.launchTemplateId(), config.launchTemplateName(), config.version());
            for (Ec2LaunchTemplateInputs.FleetOverride override : config.launches()) {
                launches.add(fleetLaunch(region, template, config, override, fleetInstanceTags));
            }
        }
        return launches;
    }

    /**
     * A launch of a fleet's config with one of its overrides: the override's parameters, its block device mappings
     * merged over its template's, and of its template's, those the launch takes
     * ({@link Ec2LaunchTemplateInputs#fleetTaken}), which its authorization reads too.
     */
    private FleetLaunch fleetLaunch(String region, LaunchTemplateData template,
                                    Ec2LaunchTemplateInputs.FleetConfig config,
                                    Ec2LaunchTemplateInputs.FleetOverride override, List<Tag> fleetInstanceTags) {
        List<Tag> tags = withTemplateTags(template.getInstanceTags(), fleetInstanceTags);
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.fleetTaken(template, override);
        String takenSubnetId = taken.getNetworkInterfaces().isEmpty() ? null
                : taken.getNetworkInterfaces().getFirst().getSubnetId();
        String subnetId = firstNonBlank(override.subnetId(), takenSubnetId);
        String availabilityZone = resolveFleetAvailabilityZone(region,
                Ec2LaunchTemplateInputs.fleetPlacement(template, override));
        return new FleetLaunch(
                config.launchTemplateId(),
                config.launchTemplateName(),
                config.version(),
                Ec2LaunchTemplateInputs.fleetInstanceType(template, override),
                firstNonBlank(override.imageId(), taken.getImageId()),
                subnetId,
                availabilityZone,
                taken.getKeyName(),
                template.getUserData(),
                template.getEncodedUserData(),
                service.iamInstanceProfileArn(template),
                template.effectiveAssociatePublicIpAddress(),
                template.getMetadataOptions(),
                taken.getSecurityGroupIds(),
                new ArrayList<>(tags),
                override.blockDeviceMappings().isEmpty() ? template.getBlockDeviceMappings()
                        : Ec2LaunchTemplateInputs.launchMappings(template, override.blockDeviceMappings()),
                taken.getCapacityReservationSpecification(),
                config, taken, override.blockDeviceMappings());
    }

    /**
     * Resolves the placement represented by one CreateFleet launch override.
     *
     * <p>A subnet supplied by an override replaces the subnet inherited from the launch template.
     * Its availability zone therefore also replaces a template placement zone when the override
     * does not carry an explicit zone. Passing the template zone through in that case creates a
     * valid subnet-only AWS override that is incorrectly rejected as a subnet/AZ mismatch. Resolve
     * the subnet here so both the launch request and the response describe the same placement. Which zone and subnet
     * a launch takes is {@link Ec2LaunchTemplateInputs#fleetPlacement}'s, which IAM's check of its instances reads
     * too.</p>
     */
    private String resolveFleetAvailabilityZone(String region, Ec2LaunchTemplateInputs.FleetPlacement placement) {
        if (placement.availabilityZone() != null) {
            return placement.availabilityZone();
        }
        return isSet(placement.subnetId())
                ? service.requireSubnet(region, placement.subnetId()).getAvailabilityZone() : null;
    }

    private record FleetLaunch(String launchTemplateId, String launchTemplateName, String launchTemplateVersion,
                               String instanceType, String imageId, String subnetId, String availabilityZone,
                               String keyName, String userData, String encodedUserData, String iamInstanceProfileArn,
                               Boolean associatePublicIpAddress,
                               LaunchTemplateData.MetadataOptions metadataOptions,
                               List<String> securityGroupIds, List<Tag> instanceTags,
                               List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings,
                               LaunchTemplateData.CapacityReservationSpecification capacityReservationSpecification,
                               Ec2LaunchTemplateInputs.FleetConfig config, LaunchTemplateData taken,
                               List<LaunchTemplateData.BlockDeviceMapping> definedMappings) {}

    private record FleetLaunchKey(String launchTemplateId, String launchTemplateName, String launchTemplateVersion,
                                  String instanceType, String imageId, String subnetId, String availabilityZone) {
        private static FleetLaunchKey from(FleetLaunch launch) {
            return new FleetLaunchKey(launch.launchTemplateId(), launch.launchTemplateName(),
                    launch.launchTemplateVersion(), launch.instanceType(), launch.imageId(), launch.subnetId(),
                    launch.availabilityZone());
        }
    }

    private record FleetLaunchResult(Instance instance, FleetLaunch launch) {}

    private static String firstNonBlank(String first, String fallback) {
        return first != null && !first.isBlank() ? first : fallback;
    }

    private Response handleDescribeIamInstanceProfileAssociations(MultivaluedMap<String, String> p, String region) {
        List<String> associationIds = getList(p, "AssociationId");
        List<List<String>> instanceFilters = Ec2Service.filterValues(getFiltersList(p), "instance-id");

        List<Reservation> reservations = service.describeInstances(region, List.of(), Map.of());
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeIamInstanceProfileAssociationsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("iamInstanceProfileAssociationSet");
        for (Reservation res : reservations) {
            for (Instance inst : res.getInstances()) {
                if (inst.getIamInstanceProfileArn() == null) {
                    continue;
                }
                String assocId = Ec2Service.iamInstanceProfileAssociationId(inst.getInstanceId());
                if (instanceFilters.stream().anyMatch(values -> !values.contains(inst.getInstanceId()))) {
                    continue;
                }
                if (!associationIds.isEmpty() && !associationIds.contains(assocId)) {
                    continue;
                }
                xml.start("item")
                        .elem("associationId", assocId)
                        .elem("instanceId", inst.getInstanceId())
                        .start("iamInstanceProfile")
                        .elem("arn", inst.getIamInstanceProfileArn())
                        .elem("id", inst.getIamInstanceProfileId())
                        .end("iamInstanceProfile")
                        .elem("state", "associated");
                if (inst.getIamInstanceProfileAssociationTime() != null) {
                    xml.elem("timestamp", ISO_FMT.format(inst.getIamInstanceProfileAssociationTime()));
                }
                xml.end("item");
            }
        }
        xml.end("iamInstanceProfileAssociationSet")
                .end("DescribeIamInstanceProfileAssociationsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAssociateIamInstanceProfile(MultivaluedMap<String, String> p, String region) {
        String instanceId = requiredParam(p, "InstanceId");
        String profileArn = resolveIamInstanceProfileArn(p);
        if (profileArn == null) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter IamInstanceProfile", 400);
        }
        return associationResponse("AssociateIamInstanceProfileResponse",
                service.associateIamInstanceProfile(region, instanceId, profileArn));
    }

    private Response handleReplaceIamInstanceProfileAssociation(MultivaluedMap<String, String> p, String region) {
        String associationId = requiredParam(p, "AssociationId");
        String profileArn = resolveIamInstanceProfileArn(p);
        if (profileArn == null) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter IamInstanceProfile", 400);
        }
        return associationResponse("ReplaceIamInstanceProfileAssociationResponse",
                service.replaceIamInstanceProfileAssociation(region, associationId, profileArn));
    }

    private Response handleDisassociateIamInstanceProfile(MultivaluedMap<String, String> p, String region) {
        String associationId = requiredParam(p, "AssociationId");
        return associationResponse("DisassociateIamInstanceProfileResponse",
                service.disassociateIamInstanceProfile(region, associationId));
    }

    private static String requiredParam(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null || value.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter " + name, 400);
        }
        return value;
    }

    private Response associationResponse(String root, IamInstanceProfileAssociation association) {
        XmlBuilder xml = new XmlBuilder()
                .start(root, AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("iamInstanceProfileAssociation")
                .elem("associationId", association.associationId())
                .elem("instanceId", association.instanceId())
                .start("iamInstanceProfile")
                .elem("arn", association.arn())
                .elem("id", association.id())
                .end("iamInstanceProfile")
                .elem("state", association.state());
        if (association.timestamp() != null) {
            xml.elem("timestamp", ISO_FMT.format(association.timestamp()));
        }
        xml.end("iamInstanceProfileAssociation")
                .end(root);
        return xmlResponse(xml.build());
    }

    private Response handleDescribeInstances(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = optionalMaxResults(p);
        checkDryRun(p);
        List<String> ids = getList(p, "InstanceId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        PaginatedResult<Reservation> page = service.describeInstances(region, ids, filters,
                includeManagedResources(p), maxResults, p.getFirst("NextToken"));
        List<Reservation> reservations = page.items();

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInstancesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("reservationSet");
        Map<String, String> capacityAssociations = service.capacityReservationAssociations(region);
        Map<String, List<VolumeAttachment>> volumeAttachments = service.instanceVolumeAttachments(
                reservations.stream().flatMap(res -> res.getInstances().stream()).toList());
        Ec2Service.ElasticAddresses elasticAddresses = service.elasticAddresses(region);
        for (Reservation res : reservations) {
            xml.start("item")
                    .elem("reservationId", res.getReservationId())
                    .elem("ownerId", res.getOwnerId())
                    .start("groupSet").end("groupSet")
                    .start("instancesSet");
            for (Instance inst : res.getInstances()) {
                xml.start("item").raw(instanceXml(inst, capacityAssociations, volumeAttachments, elasticAddresses))
                        .end("item");
            }
            xml.end("instancesSet").end("item");
        }
        xml.end("reservationSet");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        xml.end("DescribeInstancesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleTerminateInstances(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "InstanceId");
        List<Map<String, String>> changes = service.terminateInstances(region, ids, dryRun(p));
        return xmlResponse(buildInstanceStateChangeXml("TerminateInstancesResponse", changes));
    }

    /**
     * The shared {@code instancesSet}/{@code item}/{@code currentState}/{@code previousState}
     * shape that {@code TerminateInstances}, {@code StartInstances}, and {@code StopInstances}
     * each return, keyed only by the top-level response element name.
     */
    private String buildInstanceStateChangeXml(String responseElementName, List<Map<String, String>> changes) {
        XmlBuilder xml = new XmlBuilder()
                .start(responseElementName, AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instancesSet");
        for (Map<String, String> c : changes) {
            xml.start("item")
                    .elem("instanceId", c.get("instanceId"))
                    .start("currentState")
                    .elem("code", c.get("currentCode"))
                    .elem("name", c.get("currentState"))
                    .end("currentState")
                    .start("previousState")
                    .elem("code", c.get("previousCode"))
                    .elem("name", c.get("previousState"))
                    .end("previousState")
                    .end("item");
        }
        xml.end("instancesSet").end(responseElementName);
        return xml.build();
    }

    /**
     * Detailed monitoring is a CloudWatch billing switch with no emulated behaviour behind
     * it, so this acknowledges the requested state without storing it. Answering matters
     * because a single unsupported call fails an entire {@code terraform apply}: an
     * {@code aws_instance} with {@code monitoring = true} calls MonitorInstances right
     * after RunInstances, and rejecting it discards everything else the module built.
     */
    private Response handleMonitoring(MultivaluedMap<String, String> p, String region, String action,
                                      boolean enabled) {
        List<String> changed = service.setInstanceMonitoring(region, getList(p, "InstanceId"), enabled, dryRun(p));
        String state = enabled ? "enabled" : "disabled";
        XmlBuilder xml = new XmlBuilder()
                .start(action + "Response", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instancesSet");
        for (String id : changed) {
            xml.start("item")
                    .elem("instanceId", id)
                    .start("monitoring")
                    .elem("state", state)
                    .end("monitoring")
                    .end("item");
        }
        xml.end("instancesSet").end(action + "Response");
        return xmlResponse(xml.build());
    }

    private Response handleStartInstances(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "InstanceId");
        List<Map<String, String>> changes = service.startInstances(region, ids, dryRun(p));
        return xmlResponse(buildInstanceStateChangeXml("StartInstancesResponse", changes));
    }

    private Response handleStopInstances(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "InstanceId");
        Ec2Service.requireWellFormedInstanceIds(ids);
        List<Map<String, String>> changes = service.stopInstances(region, ids, dryRun(p));
        return xmlResponse(buildInstanceStateChangeXml("StopInstancesResponse", changes));
    }

    private Response handleGetConsoleOutput(MultivaluedMap<String, String> p, String region) {
        // AWS answers a dry run before it looks at the instance, even for an empty or malformed id.
        checkDryRun(p);
        String instanceId = p.getFirst("InstanceId");
        if (instanceId == null || instanceId.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter InstanceId", 400);
        }
        String output = service.getConsoleOutput(region, instanceId);
        String encoded = Base64.getEncoder().encodeToString(
                output.getBytes(StandardCharsets.UTF_8));
        XmlBuilder xml = new XmlBuilder()
                .start("GetConsoleOutputResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("instanceId", instanceId)
                .elem("timestamp", Instant.now().toString())
                .elem("output", encoded)
                .end("GetConsoleOutputResponse");
        return xmlResponse(xml.build());
    }

    private Response handleRebootInstances(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "InstanceId");
        service.rebootInstances(region, ids, dryRun(p));
        return booleanResponse("RebootInstances");
    }

    private Response handleDescribeInstanceStatus(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "InstanceId");
        List<Instance> runningInstances = service.describeInstanceStatus(region, ids,
                includeManagedResources(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInstanceStatusResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instanceStatusSet");
        for (Instance inst : runningInstances) {
            xml.start("item")
                    .elem("instanceId", inst.getInstanceId())
                    .elem("availabilityZone", inst.getPlacement() != null ? inst.getPlacement().getAvailabilityZone() : "");
            operatorXml(xml, inst);
            xml.start("instanceState")
                    .elem("code", String.valueOf(inst.getState().getCode()))
                    .elem("name", inst.getState().getName())
                    .end("instanceState")
                    .start("systemStatus")
                    .elem("status", "ok")
                    .start("details").start("item")
                    .elem("name", "reachability").elem("status", "passed")
                    .end("item").end("details")
                    .end("systemStatus")
                    .start("instanceStatus")
                    .elem("status", "ok")
                    .start("details").start("item")
                    .elem("name", "reachability").elem("status", "passed")
                    .end("item").end("details")
                    .end("instanceStatus")
                    .end("item");
        }
        xml.end("instanceStatusSet").end("DescribeInstanceStatusResponse");
        return xmlResponse(xml.build());
    }

    /**
     * CreditSpecification is not a member of the Instance shape DescribeInstances returns, per the
     * EC2 model, so this dedicated action is the only place an instance's credit option reaches
     * the wire. Terraform's aws_instance resource reads credit_specification from here.
     */
    private Response handleDescribeInstanceCreditSpecifications(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "InstanceId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        int maxResults = parseIntParam(p, "MaxResults", 0);
        String nextToken = p.getFirst("NextToken");

        // Validate the pagination parameters before honoring DryRun. AWS returns DryRunOperation
        // only once the request would otherwise have succeeded, so a MaxResults outside its
        // modeled range still fails on its own error.
        service.validateInstanceCreditSpecificationsPagination(ids, maxResults);
        checkDryRun(p);

        InstanceCreditSpecificationListResult result =
                service.describeInstanceCreditSpecifications(region, ids, filters, maxResults, nextToken);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInstanceCreditSpecificationsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instanceCreditSpecificationSet");
        for (InstanceCreditSpecification spec : result.instanceCreditSpecifications()) {
            xml.start("item")
                    .elem("instanceId", spec.instanceId())
                    .elem("cpuCredits", spec.cpuCredits())
                    .end("item");
        }
        xml.end("instanceCreditSpecificationSet");
        if (result.nextToken() != null) {
            xml.elem("nextToken", result.nextToken());
        }
        xml.end("DescribeInstanceCreditSpecificationsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeInstanceAttribute(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "InstanceId", "Attribute");
        String instanceId = p.getFirst("InstanceId");
        String attribute = p.getFirst("Attribute");
        Instance inst = service.describeInstanceAttribute(region, instanceId, attribute);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInstanceAttributeResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("instanceId", instanceId);
        if ("userData".equals(attribute)) {
            xml.start("userData").elem("value", inst.getEncodedUserData()).end("userData");
        } else if ("instanceType".equals(attribute)) {
            xml.start("instanceType").elem("value", inst.getInstanceType()).end("instanceType");
        } else if ("sourceDestCheck".equals(attribute)) {
            xml.start("sourceDestCheck").elem("value", String.valueOf(inst.isSourceDestCheck())).end("sourceDestCheck");
        } else if ("ebsOptimized".equals(attribute)) {
            xml.start("ebsOptimized").elem("value", String.valueOf(inst.isEbsOptimized())).end("ebsOptimized");
        } else if ("disableApiStop".equals(attribute)) {
            xml.start("disableApiStop").elem("value", String.valueOf(inst.isDisableApiStop())).end("disableApiStop");
        } else if ("disableApiTermination".equals(attribute)) {
            xml.start("disableApiTermination").elem("value", String.valueOf(inst.isDisableApiTermination())).end("disableApiTermination");
        } else if ("instanceInitiatedShutdownBehavior".equals(attribute)) {
            xml.start("instanceInitiatedShutdownBehavior")
                    .elem("value", inst.getInstanceInitiatedShutdownBehavior() == null
                            ? "stop" : inst.getInstanceInitiatedShutdownBehavior())
                    .end("instanceInitiatedShutdownBehavior");
        } else if ("groupSet".equals(attribute)) {
            xml.start("groupSet");
            for (GroupIdentifier gi : inst.getSecurityGroups()) {
                xml.start("item")
                        .elem("groupId", gi.getGroupId())
                        .elem("groupName", gi.getGroupName())
                        .end("item");
            }
            xml.end("groupSet");
        } else if ("blockDeviceMapping".equals(attribute)) {
            instanceBlockDeviceMappingXml(xml, service.instanceVolumeAttachments(List.of(inst))
                    .getOrDefault(instanceId, List.of()));
        }
        xml.end("DescribeInstanceAttributeResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyInstanceAttribute(MultivaluedMap<String, String> p, String region) {
        String instanceId = p.getFirst("InstanceId");
        // UserData arrives base64-encoded, as on RunInstances; both forms are kept so the attribute
        // describes back exactly as sent.
        String userDataEncoded = p.getFirst("UserData.Value");
        String userData = userDataEncoded == null ? null : Ec2UserDataDecoder.decode(userDataEncoded);
        // Find which attribute is being modified
        String attrName = null;
        String attrValue = null;
        for (String attr : List.of("InstanceType.Value", "SourceDestCheck.Value", "EbsOptimized.Value",
                "InstanceInitiatedShutdownBehavior.Value")) {
            String val = p.getFirst(attr);
            if (val != null) {
                attrName = attr.replace(".Value", "");
                attrName = Character.toLowerCase(attrName.charAt(0)) + attrName.substring(1);
                attrValue = val;
                break;
            }
        }
        // Security group reassignment: --groups maps to GroupId.1, GroupId.2, ...
        List<String> groupIds = new ArrayList<>();
        for (int i = 1; ; i++) {
            String groupId = p.getFirst("GroupId." + i);
            if (groupId == null) {
                break;
            }
            groupIds.add(groupId);
        }
        List<Ec2Service.InstanceBlockDeviceMappingChange> blockDeviceMappings = new ArrayList<>();
        SortedSet<Integer> mappingIndices = new TreeSet<>();
        for (String key : p.keySet()) {
            if (!key.startsWith("BlockDeviceMapping.")) {
                continue;
            }
            String[] parts = key.split("\\.", 3);
            if (parts.length != 3) {
                throw new AwsException("InvalidParameterValue", "Invalid block device mapping parameter: " + key,
                        400);
            }
            int index;
            try {
                index = Integer.parseInt(parts[1]);
            } catch (NumberFormatException exception) {
                throw new AwsException("InvalidParameterValue", "Invalid block device mapping index.", 400);
            }
            if (index < 1 || !Set.of("DeviceName", "Ebs.VolumeId",
                    "Ebs.DeleteOnTermination").contains(parts[2])) {
                throw new AwsException("InvalidParameterValue", "Unsupported block device mapping parameter: " + key,
                        400);
            }
            mappingIndices.add(index);
        }
        for (int i : mappingIndices) {
            String prefix = "BlockDeviceMapping." + i;
            String deviceName = p.getFirst(prefix + ".DeviceName");
            String volumeId = p.getFirst(prefix + ".Ebs.VolumeId");
            String deleteOnTermination = p.getFirst(prefix + ".Ebs.DeleteOnTermination");
            if ((deviceName != null && deviceName.isBlank()) || (volumeId != null && volumeId.isBlank())
                    || (deviceName == null && volumeId == null)) {
                throw new AwsException("InvalidParameterValue",
                        prefix + " must identify an attached device or volume.", 400);
            }
            Boolean value = parseOptionalBoolean(deleteOnTermination, prefix + ".Ebs.DeleteOnTermination");
            blockDeviceMappings.add(new Ec2Service.InstanceBlockDeviceMappingChange(
                    deviceName, volumeId, value == null || value));
        }
        if (namedInstanceAttributes(p, !groupIds.isEmpty(), !blockDeviceMappings.isEmpty()).size() > 1) {
            throw new AwsException("InvalidParameterCombination", "You can specify only one attribute at a time.",
                    400);
        }
        // A dry run naming an instance is answered before the instance is looked up, as AWS answers one naming an
        // instance that doesn't exist, or changing the type of a running one (measured). One naming no instance, or
        // changing block device mappings, still runs the checks first (not measured).
        boolean dryRun = dryRun(p);
        if (dryRun && instanceId != null && !instanceId.isBlank() && blockDeviceMappings.isEmpty()) {
            throw Ec2Service.dryRunOperation();
        }
        if (dryRun || !blockDeviceMappings.isEmpty()) {
            service.checkInstanceAttributeChange(region, instanceId, userDataEncoded != null, attrName, groupIds);
            if (!blockDeviceMappings.isEmpty()) {
                service.checkInstanceBlockDeviceMappings(region, instanceId, blockDeviceMappings);
            }
            if (dryRun) {
                throw Ec2Service.dryRunOperation();
            }
        }
        if (userDataEncoded != null) {
            service.modifyInstanceUserData(region, instanceId, userData, userDataEncoded);
        }
        if (attrName != null) {
            service.modifyInstanceAttribute(region, instanceId, attrName, attrValue);
        }
        if (!groupIds.isEmpty()) {
            service.modifyInstanceGroups(region, instanceId, groupIds);
        }
        if (!blockDeviceMappings.isEmpty()) {
            service.modifyInstanceBlockDeviceMappings(region, instanceId, blockDeviceMappings);
        }
        return booleanResponse("ModifyInstanceAttribute");
    }

    /**
     * The attributes a ModifyInstanceAttribute request names, by the names its {@code Attribute} takes: the one its
     * {@code Attribute} names, the one each member holding an attribute's new value sets
     * ({@link #INSTANCE_ATTRIBUTE_MEMBERS}), the groups ({@code groupSet}) and the block device mappings
     * ({@code blockDeviceMapping}). AWS takes "only one attribute at a time", so a request naming two is refused before
     * either changes: a condition on the attribute a request sets then cannot let one through to change another.
     */
    private static Set<String> namedInstanceAttributes(MultivaluedMap<String, String> p, boolean groups,
                                                       boolean blockDeviceMappings) {
        Set<String> named = new HashSet<>();
        String attribute = p.getFirst("Attribute");
        if (attribute != null) {
            named.add(attribute);
        }
        for (String member : INSTANCE_ATTRIBUTE_MEMBERS) {
            if (p.keySet().stream().anyMatch(key -> key.startsWith(member + "."))) {
                named.add(Character.toLowerCase(member.charAt(0)) + member.substring(1));
            }
        }
        if (groups) {
            named.add("groupSet");
        }
        if (blockDeviceMappings) {
            named.add("blockDeviceMapping");
        }
        return named;
    }

    private Response handleModifyInstanceMetadataOptions(MultivaluedMap<String, String> p, String region) {
        String instanceId = p.getFirst("InstanceId");
        if (instanceId == null || instanceId.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter InstanceId", 400);
        }
        Instance inst = service.modifyInstanceMetadataOptions(region, instanceId,
                Ec2LaunchTemplateInputs.metadataOptions(p, ""),
                dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyInstanceMetadataOptionsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("instanceId", instanceId);
        appendMetadataOptions(xml, "instanceMetadataOptions", inst.effectiveMetadataOptions());
        xml.end("ModifyInstanceMetadataOptionsResponse");
        return xmlResponse(xml.build());
    }

    /** Reads the MetadataOptions fields under {@code prefix}, leaving unspecified ones null. */
    private void appendMetadataOptions(XmlBuilder xml, String element, LaunchTemplateData.MetadataOptions options) {
        xml.start(element)
                .elem("state", options.getState() != null ? options.getState() : "applied")
                .elem("httpTokens", options.getHttpTokens())
                .elem("httpPutResponseHopLimit", str(options.getHttpPutResponseHopLimit()))
                .elem("httpEndpoint", options.getHttpEndpoint())
                .elem("httpProtocolIpv6", options.getHttpProtocolIpv6())
                .elem("instanceMetadataTags", options.getInstanceMetadataTags())
                .end(element);
    }

    // ─── VPC handlers ─────────────────────────────────────────────────────────

    private Response handleCreateVpc(MultivaluedMap<String, String> p, String region) {
        String cidrBlock = p.getFirst("CidrBlock");
        boolean amazonProvidedIpv6 = "true".equalsIgnoreCase(p.getFirst("AmazonProvidedIpv6CidrBlock"));
        List<Tag> vpcTags = parseTagsForResource(p, "vpc");
        // Answered before Ec2Service checks the CIDR block and the tenancy, an order AWS does not document.
        checkDryRun(p);
        Vpc vpc = service.createVpc(region, cidrBlock, false, amazonProvidedIpv6, p.getFirst("InstanceTenancy"));
        applyResourceTags(vpcTags, region, vpc.getVpcId());
        XmlBuilder xml = new XmlBuilder()
                .start("CreateVpcResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("vpc").raw(vpcXml(vpc)).end("vpc")
                .end("CreateVpcResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeVpcs(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "VpcId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        // Resolve the lookup first so unsupported filters retain their error precedence.
        List<Vpc> vpcs = service.describeVpcs(region, ids, filters);
        // Shared service callers decide their own missing-resource behavior, as with subnets.
        for (String vpcId : ids) {
            service.requireVpc(region, vpcId);
        }
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeVpcsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("vpcSet");
        for (Vpc vpc : vpcs) {
            xml.start("item").raw(vpcXml(vpc)).end("item");
        }
        xml.end("vpcSet").end("DescribeVpcsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteVpc(MultivaluedMap<String, String> p, String region) {
        service.deleteVpc(region, p.getFirst("VpcId"), dryRun(p));
        return booleanResponse("DeleteVpc");
    }

    private Response handleCreateDhcpOptions(MultivaluedMap<String, String> p, String region) {
        List<DhcpConfiguration> configurations = new ArrayList<>();
        for (int i : numberedIndices(p, "DhcpConfiguration.")) {
            String prefix = "DhcpConfiguration." + i;
            String key = p.getFirst(prefix + ".Key");
            if (key == null) {
                throw new AwsException("MissingParameter", prefix + ".Key is required", 400);
            }
            List<String> values = numberedIndices(p, prefix + ".Value.").stream()
                    .map(index -> p.getFirst(prefix + ".Value." + index)).toList();
            configurations.add(new DhcpConfiguration(key, values));
        }
        List<Tag> tags = parseTagsForResource(p, "dhcp-options");
        checkDryRun(p);
        DhcpOptions options = service.createDhcpOptions(region, configurations);
        try {
            applyResourceTags(tags, region, options.getDhcpOptionsId());
        } catch (RuntimeException failure) {
            try {
                service.deleteDhcpOptions(region, options.getDhcpOptionsId());
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        return xmlResponse(new XmlBuilder()
                .start("CreateDhcpOptionsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("dhcpOptions").raw(dhcpOptionsXml(region, options)).end("dhcpOptions")
                .end("CreateDhcpOptionsResponse").build());
    }

    private SortedSet<Integer> numberedIndices(MultivaluedMap<String, String> params, String prefix) {
        SortedSet<Integer> indices = new TreeSet<>();
        for (String name : params.keySet()) {
            if (!name.startsWith(prefix)) {
                continue;
            }
            String suffix = name.substring(prefix.length());
            int dot = suffix.indexOf('.');
            String number = dot < 0 ? suffix : suffix.substring(0, dot);
            try {
                int index = Integer.parseInt(number);
                if (index < 1) {
                    throw new NumberFormatException(number);
                }
                indices.add(index);
            } catch (NumberFormatException invalid) {
                throw new AwsException("InvalidParameterValue", "Invalid parameter index in " + name, 400);
            }
        }
        return indices;
    }

    private Response handleDescribeDhcpOptions(MultivaluedMap<String, String> p, String region) {
        int maxResults = parseIntParam(p, "MaxResults", 0);
        checkDryRun(p);
        if (p.containsKey("MaxResults") && maxResults == 0) {
            throw new AwsException("InvalidMaxResults", "MaxResults must be between 5 and 1000", 400);
        }
        PaginatedResult<DhcpOptions> result = service.describeDhcpOptions(region, getList(p, "DhcpOptionsId"),
                getFiltersList(p), maxResults, p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeDhcpOptionsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("dhcpOptionsSet");
        for (DhcpOptions options : result.items()) {
            xml.start("item").raw(dhcpOptionsXml(region, options)).end("item");
        }
        xml.end("dhcpOptionsSet");
        if (result.nextToken() != null) {
            xml.elem("nextToken", result.nextToken());
        }
        return xmlResponse(xml.end("DescribeDhcpOptionsResponse").build());
    }

    private Response handleAssociateDhcpOptions(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        service.associateDhcpOptions(region, p.getFirst("DhcpOptionsId"), p.getFirst("VpcId"));
        return booleanResponse("AssociateDhcpOptions");
    }

    private Response handleDeleteDhcpOptions(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        service.deleteDhcpOptions(region, p.getFirst("DhcpOptionsId"));
        return booleanResponse("DeleteDhcpOptions");
    }

    private String dhcpOptionsXml(String region, DhcpOptions options) {
        XmlBuilder xml = new XmlBuilder()
                .elem("dhcpOptionsId", options.getDhcpOptionsId())
                .elem("ownerId", options.getOwnerId())
                .start("dhcpConfigurationSet");
        for (DhcpConfiguration configuration : options.getConfigurations()) {
            xml.start("item").elem("key", configuration.getKey()).start("valueSet");
            for (String value : configuration.getValues()) {
                xml.start("item").elem("value", value).end("item");
            }
            xml.end("valueSet").end("item");
        }
        xml.end("dhcpConfigurationSet").start("tagSet");
        for (Tag tag : service.resourceTags(region, options.getDhcpOptionsId())) {
            xml.start("item").elem("key", tag.getKey()).elem("value", tag.getValue()).end("item");
        }
        return xml.end("tagSet").build();
    }

    private Response handleModifyVpcAttribute(MultivaluedMap<String, String> p, String region) {
        String vpcId = p.getFirst("VpcId");
        // "You cannot modify the DNS resolution and DNS hostnames attributes in the same request. Use separate requests
        // for each attribute." (the API reference): refused, neither changes.
        if (p.containsKey("EnableDnsSupport.Value") && p.containsKey("EnableDnsHostnames.Value")) {
            throw new AwsException("InvalidParameterCombination",
                    "You cannot modify the DNS resolution and DNS hostnames attributes in the same request.", 400);
        }
        if (p.containsKey("EnableDnsSupport.Value")) {
            service.modifyVpcAttribute(region, vpcId, "enableDnsSupport", p.getFirst("EnableDnsSupport.Value"));
        } else if (p.containsKey("EnableDnsHostnames.Value")) {
            service.modifyVpcAttribute(region, vpcId, "enableDnsHostnames", p.getFirst("EnableDnsHostnames.Value"));
        } else if (p.containsKey("EnableNetworkAddressUsageMetrics.Value")) {
            service.modifyVpcAttribute(region, vpcId, "enableNetworkAddressUsageMetrics", p.getFirst("EnableNetworkAddressUsageMetrics.Value"));
        }
        return booleanResponse("ModifyVpcAttribute");
    }

    private Response handleDescribeVpcAttribute(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "VpcId", "Attribute");
        String vpcId = p.getFirst("VpcId");
        String attribute = p.getFirst("Attribute");
        Vpc vpc = service.describeVpcAttribute(region, vpcId, attribute);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeVpcAttributeResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("vpcId", vpcId);
        if ("enableDnsSupport".equals(attribute)) {
            xml.start("enableDnsSupport").elem("value", String.valueOf(vpc.isEnableDnsSupport())).end("enableDnsSupport");
        } else if ("enableDnsHostnames".equals(attribute)) {
            xml.start("enableDnsHostnames").elem("value", String.valueOf(vpc.isEnableDnsHostnames())).end("enableDnsHostnames");
        } else if ("enableNetworkAddressUsageMetrics".equals(attribute)) {
            xml.start("enableNetworkAddressUsageMetrics").elem("value", String.valueOf(vpc.isEnableNetworkAddressUsageMetrics())).end("enableNetworkAddressUsageMetrics");
        }
        xml.end("DescribeVpcAttributeResponse");
        return xmlResponse(xml.build());
    }

    // The common AWS interface-endpoint services, as short names. Rendered with the
    // region's interface-endpoint prefix: com.amazonaws.<region>.<name>, or the reversed
    // suffix for the (region, service) pairs AwsRegionFacts lists (cn.com.amazonaws in
    // China). CDK's InterfaceVpcEndpoint (lookupSupportedAzs) calls
    // DescribeVpcEndpointServices at synth time; an empty set aborts synth.
    private static final List<String> INTERFACE_ENDPOINT_SERVICES = List.of(
            "ec2", "ec2messages", "ssm", "ssmmessages", "logs", "monitoring", "sts",
            "secretsmanager", "kms", "ecr.api", "ecr.dkr", "ecs", "ecs-agent", "ecs-telemetry",
            "elasticloadbalancing", "sns", "sqs", "kinesis-streams", "kinesis-firehose",
            "states", "events", "lambda", "glue", "athena", "iot.data", "execute-api");

    // The services AWS also offers as a Gateway endpoint, each named com.amazonaws.<region>.<name>.
    private static final List<String> GATEWAY_ENDPOINT_SERVICES = List.of("s3", "dynamodb");

    private Response handleDescribeVpcEndpointServices(MultivaluedMap<String, String> p, String region) {
        List<String> requested = getList(p, "ServiceName");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        checkDryRun(p);
        List<String> azNames = service.describeAvailabilityZones(region, List.of(), List.of(), null).stream()
                .map(z -> z.get("zoneName")).toList();

        // Build the full list of service details with all properties for filtering
        List<ServiceDetail> services = buildServiceDetails(region, requested, azNames);
        try {
            // Apply filters
            services = applyVpcEndpointServiceFilters(services, filters);
        } catch (AwsException e) {
            return Ec2ErrorResponses.of(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeVpcEndpointServicesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("serviceNameSet");
        for (ServiceDetail svc : services) {
            xml.elem("item", svc.serviceName);
        }
        xml.end("serviceNameSet").start("serviceDetailSet");
        for (ServiceDetail svc : services) {
            xml.start("item")
                    .elem("serviceName", svc.serviceName)
                    .elem("serviceId", svc.serviceId)
                    .start("serviceType");
            for (String serviceType : svc.serviceTypes) {
                xml.start("item").elem("serviceType", serviceType).end("item");
            }
            xml.end("serviceType")
                    .start("availabilityZoneSet");
            for (String az : svc.availabilityZones) xml.elem("item", az);
            xml.end("availabilityZoneSet")
                    .elem("owner", svc.owner)
                    .elem("acceptanceRequired", svc.acceptanceRequired)
                    .elem("managesVpcEndpoints", svc.managesVpcEndpoints);
            if (svc.serviceId != null) {
                xml.start("baseEndpointDnsNameSet")
                        .elem("item", Ec2PrivateLinkService.baseEndpointDnsName(region, svc.serviceId))
                        .end("baseEndpointDnsNameSet")
                        .elem("privateDnsName", svc.privateDnsName)
                        .raw(Ec2QueryProtocol.tagSetXml(svc.tags));
            } else if (svc.privateDnsName != null) {
                xml.elem("privateDnsName", svc.privateDnsName);
            }
            xml.end("item");
        }
        xml.end("serviceDetailSet").end("DescribeVpcEndpointServicesResponse");
        return xmlResponse(xml.build());
    }

    /**
     * Service detail for VPC endpoint service, used for filtering.
     */
    private record ServiceDetail(
            String serviceName,
            List<String> serviceTypes,
            List<String> availabilityZones,
            String owner,
            String acceptanceRequired,
            String managesVpcEndpoints,
            String serviceRegion,
            List<String> supportedIpAddressTypes,
            String serviceId,
            String privateDnsName,
            List<Tag> tags) {
    }

    /** The caller's own endpoint services, by service name. */
    private Map<String, ServiceDetail> ownServiceDetails(String region) {
        Map<String, ServiceDetail> own = new LinkedHashMap<>();
        if (privateLink == null) {
            return own;
        }
        for (VpcEndpointServiceConfiguration configuration : privateLink.describe(region, List.of())) {
            String serviceId = configuration.serviceId();
            String serviceName = Ec2PrivateLinkService.serviceName(region, serviceId);
            own.put(serviceName, new ServiceDetail(
                    serviceName,
                    List.of(configuration.gatewayLoadBalancerArns().isEmpty() ? "Interface" : "GatewayLoadBalancer"),
                    privateLink.availabilityZones(region, configuration),
                    regionResolver.getAccountId(),
                    String.valueOf(configuration.acceptanceRequired()),
                    "false",
                    region,
                    configuration.supportedIpAddressTypes(),
                    serviceId,
                    configuration.privateDnsName(),
                    service.resourceTags(region, serviceId)));
        }
        return own;
    }

    private List<ServiceDetail> buildServiceDetails(String region, List<String> requested, List<String> azNames) {
        List<ServiceDetail> services = new ArrayList<>();

        // S3 and DynamoDB are the services with both offerings. The gateway keeps com.amazonaws in
        // every partition; the interface takes the region's prefix, so in China S3's two are named apart.
        Map<String, String> gatewayInterfaces = new LinkedHashMap<>();
        for (String name : GATEWAY_ENDPOINT_SERVICES) {
            gatewayInterfaces.put("com.amazonaws." + region + "." + name,
                    AwsRegionFacts.vpcEndpointServiceName(region, name));
        }

        Map<String, ServiceDetail> own = ownServiceDetails(region);

        // Requested service names are echoed verbatim, exactly as AWS does. The emulator
        // supports any interface service in every AZ, so a requested (often custom) name
        // must come back unchanged with AZs, otherwise CDK's InterfaceVpcEndpoint fails.
        List<String> fullNames;
        if (!requested.isEmpty()) {
            fullNames = new ArrayList<>(requested);
        } else {
            fullNames = new ArrayList<>();
            for (String name : INTERFACE_ENDPOINT_SERVICES) {
                fullNames.add(AwsRegionFacts.vpcEndpointServiceName(region, name));
            }
            for (Map.Entry<String, String> gateway : gatewayInterfaces.entrySet()) {
                fullNames.add(gateway.getKey());
                if (!gateway.getValue().equals(gateway.getKey())) {
                    fullNames.add(gateway.getValue());
                }
            }
        }

        if (requested.isEmpty()) {
            fullNames.addAll(own.keySet());
        }

        for (String full : fullNames) {
            ServiceDetail ownService = own.get(full);
            if (ownService != null) {
                services.add(ownService);
                continue;
            }
            List<String> serviceTypes;
            String gatewayInterface = gatewayInterfaces.get(full);
            if (gatewayInterface == null) {
                serviceTypes = List.of("Interface");
            } else if (gatewayInterface.equals(full)) {
                serviceTypes = List.of("Gateway", "Interface");
            } else {
                serviceTypes = List.of("Gateway");
            }
            services.add(new ServiceDetail(
                    full,
                    serviceTypes,
                    azNames,
                    "amazon",
                    "false",
                    "false",
                    region,
                    List.of("ipv4", "ipv6"),
                    null,
                    gatewayInterfaces.containsKey(full) || gatewayInterfaces.containsValue(full)
                            ? null : regionalServicePrivateDnsName(full, region),
                    List.of()));
        }

        return services;
    }

    /**
     * The private DNS name of an AWS interface service named the way the region names its services
     * ({@code com.amazonaws.<region>.<service>}), null for any other name, such as an endpoint
     * service of another account. The caller leaves out S3 and DynamoDB: their interface endpoints
     * answer to names floci does not model.
     */
    private static String regionalServicePrivateDnsName(String serviceName, String region) {
        String regionSegment = "." + region + ".";
        int at = serviceName.indexOf(regionSegment);
        if (at < 0) {
            return null;
        }
        String service = serviceName.substring(at + regionSegment.length());
        if (service.isEmpty() || !serviceName.equals(AwsRegionFacts.vpcEndpointServiceName(region, service))) {
            return null;
        }
        return Ec2Service.awsServicePrivateDnsName(serviceName, region);
    }

    private List<ServiceDetail> applyVpcEndpointServiceFilters(List<ServiceDetail> services,
                                                                List<Map.Entry<String, List<String>>> filters) {
        if (filters == null || filters.isEmpty()) {
            return services;
        }

        // Validate filter names before iterating services (AWS returns InvalidFilter for unknown names)
        Ec2Service.requireSupportedFilters(
                filters.stream().map(Map.Entry::getKey).toList(),
                Set.of("owner", "service-name", "service-region", "service-type",
                        "supported-ip-address-types", "tag-key"),
                "InvalidFilter");

        // Validate service-name filter values: AWS rejects values containing regex
        // metacharacters other than the supported * and ? wildcards.
        for (Map.Entry<String, List<String>> filter : filters) {
            if ("service-name".equals(filter.getKey())) {
                for (String value : filter.getValue()) {
                    if (!isValidServiceNameFilterValue(value)) {
                        throw new AwsException("InvalidFilter",
                                "The filter value " + value + " contains unsupported characters", 400);
                    }
                }
            }
        }

        return services.stream()
                .filter(svc -> {
                    for (Map.Entry<String, List<String>> filter : filters) {
                        String name = filter.getKey();
                        List<String> values = filter.getValue();
                        if (values.isEmpty()) {
                            continue; // Empty filter matches everything
                        }
                        if (!matchesFilter(svc, name, values)) {
                            return false;
                        }
                    }
                    return true;
                })
                .toList();
    }

    private boolean matchesFilter(ServiceDetail svc, String filterName, List<String> values) {
        return switch (filterName) {
            case "owner" -> values.contains(svc.owner);
            case "service-name" -> values.stream().anyMatch(v -> Ec2Service.wildcardMatches(v, svc.serviceName));
            case "service-region" -> values.contains(svc.serviceRegion);
            case "service-type" -> svc.serviceTypes.stream().anyMatch(t -> values.contains(t));
            case "supported-ip-address-types" -> svc.supportedIpAddressTypes.stream()
                    .anyMatch(t -> values.contains(t));
            // Only the caller's own services carry tags.
            case String n when n.startsWith("tag:") -> Ec2Service.matchesTagFilter(svc.tags, n, values,
                    Ec2Service::matchesFilterValue);
            case "tag-key" -> Ec2Service.matchesTagFilter(svc.tags, filterName, values,
                    Ec2Service::matchesFilterValue);
            default -> throw new AwsException("InvalidFilter",
                    "The filter '" + filterName + "' is invalid.", 400);
        };
    }

    private boolean isValidServiceNameFilterValue(String value) {
        if (value == null || value.isEmpty()) {
            return true;
        }
        // AWS supports only * and ? as wildcards in service-name filters. Values
        // containing other regex metacharacters are rejected with InvalidFilter.
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '*' || c == '?') {
                continue;
            }
            if (!Character.isLetterOrDigit(c) && c != '.' && c != '-') {
                return false;
            }
        }
        return true;
    }

    // ─── Flow Logs ────────────────────────────────────────────────────────────

    /** The filters of DescribeFlowLogs; {@code tag-key} also admits every {@code tag:<key>}. */
    private static final Set<String> FLOW_LOG_FILTERS = Set.of("deliver-log-status", "flow-log-id",
            "log-destination-type", "log-group-name", "resource-id", "tag-key", "traffic-type");

    private Response handleCreateFlowLogs(MultivaluedMap<String, String> p, String region) {
        String resourceType = p.getFirst("ResourceType");
        List<String> resourceIds = getList(p, "ResourceId");
        String trafficType = p.getFirst("TrafficType");
        String logDestinationType = p.getFirst("LogDestinationType");
        String logDestination = p.getFirst("LogDestination");
        if (logDestination == null) {
            logDestination = p.getFirst("LogDestinationArn");
        }
        String logGroupName = p.getFirst("LogGroupName");
        String deliverLogsPermissionArn = p.getFirst("DeliverLogsPermissionArn");
        String logFormat = p.getFirst("LogFormat");
        int maxAgg = parseIntParam(p, "MaxAggregationInterval", 600);
        String fileFormat = p.getFirst("DestinationOptions.FileFormat");
        Boolean hive = parseOptionalBoolean(p.getFirst("DestinationOptions.HiveCompatiblePartitions"),
                "DestinationOptions.HiveCompatiblePartitions");
        Boolean perHour = parseOptionalBoolean(p.getFirst("DestinationOptions.PerHourPartition"),
                "DestinationOptions.PerHourPartition");

        if (resourceIds.isEmpty()) {
            // Some SDKs send ResourceIds.member.N — fall back to that prefix.
            resourceIds = getList(p, "ResourceIds.member");
        }
        if (resourceIds.isEmpty()) {
            return Ec2ErrorResponses.of("MissingParameter", "The request must contain at least one ResourceId.", 400);
        }

        List<Tag> flowLogTags = parseTagsForResource(p, "vpc-flow-log");
        // A batch naming a resource that doesn't exist is refused whole, before any flow log is created, dry run or
        // not, as AWS refuses it.
        service.requireFlowLogResources(region, resourceType, resourceIds);
        // Once the request is one Floci would carry out, as AWS answers a valid one (measured in us-east-1).
        checkDryRun(p);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateFlowLogsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("flowLogIdSet");
        for (String resourceId : resourceIds) {
            FlowLog fl = flowLogService.createFlowLog(region, resourceId, resourceType, trafficType,
                    logDestinationType, logDestination, logGroupName, deliverLogsPermissionArn, logFormat, maxAgg,
                    fileFormat, hive, perHour);
            if (!flowLogTags.isEmpty()) {
                service.createTags(region, List.of(fl.getFlowLogId()), flowLogTags);
            }
            xml.elem("item", fl.getFlowLogId());
        }
        xml.end("flowLogIdSet")
                .start("unsuccessful").end("unsuccessful")
                .end("CreateFlowLogsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeFlowLogs(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "FlowLogId");
        if (ids.isEmpty()) {
            ids = getList(p, "FlowLogIds.member");
        }
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), FLOW_LOG_FILTERS);
        List<FlowLog> matching = flowLogService.describeFlowLogs(region, ids).stream()
                .filter(flowLog -> filters.stream().allMatch(filter -> matchesFlowLogFilter(region, flowLog,
                        filter.getKey(), filter.getValue())))
                .toList();
        // Without MaxResults everything comes in one response.
        int pageSize = Pagination.validatePageSize(intParam(p, "MaxResults"), Integer.MAX_VALUE,
                Ec2PrivateLinkHandler.MAX_PAGE, "InvalidParameterValue");
        PaginatedResult<FlowLog> page = Pagination.paginate(matching, FlowLog::getFlowLogId,
                pageSize, p.getFirst("NextToken"), "ec2-flow-logs",
                token -> new AwsException("InvalidParameterValue", "Invalid NextToken", 400));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeFlowLogsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("flowLogSet");
        for (FlowLog fl : page.items()) {
            xml.start("item")
                    .elem("flowLogId", fl.getFlowLogId())
                    .elem("resourceId", fl.getResourceId())
                    .elem("trafficType", fl.getTrafficType())
                    .elem("logDestinationType", fl.getLogDestinationType())
                    .elem("logDestination", fl.getLogDestination())
                    .elem("logGroupName", fl.getLogGroupName())
                    .elem("deliverLogsPermissionArn", fl.getDeliverLogsPermissionArn())
                    .elem("flowLogStatus", fl.getFlowLogStatus())
                    .elem("logFormat", fl.getLogFormat() != null
                            ? fl.getLogFormat() : FlowLogService.DEFAULT_LOG_FORMAT)
                    .elem("deliverLogsStatus", fl.getDeliverLogsStatus())
                    .elem("maxAggregationInterval", String.valueOf(fl.getMaxAggregationInterval()))
                    .elem("creationTime", ISO_FMT.format(fl.getCreationTime()));
            if (fl.getDestinationFileFormat() != null) {
                xml.start("destinationOptions")
                        .elem("fileFormat", fl.getDestinationFileFormat())
                        .elem("hiveCompatiblePartitions", String.valueOf(fl.getHiveCompatiblePartitions()))
                        .elem("perHourPartition", String.valueOf(fl.getPerHourPartition()))
                        .end("destinationOptions");
            }
            xml.raw(tagSetXml(service.resourceTags(region, fl.getFlowLogId())))
                    .end("item");
        }
        xml.end("flowLogSet");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        xml.end("DescribeFlowLogsResponse");
        return xmlResponse(xml.build());
    }

    private boolean matchesFlowLogFilter(String region, FlowLog flowLog, String filter, List<String> values) {
        return switch (filter) {
            case "deliver-log-status" -> Ec2Service.matchesFilterValue(values, flowLog.getDeliverLogsStatus());
            case "flow-log-id" -> Ec2Service.matchesFilterValue(values, flowLog.getFlowLogId());
            case "log-destination-type" -> Ec2Service.matchesFilterValue(values, flowLog.getLogDestinationType());
            case "log-group-name" -> Ec2Service.matchesFilterValue(values, flowLog.getLogGroupName());
            case "resource-id" -> Ec2Service.matchesFilterValue(values, flowLog.getResourceId());
            case "traffic-type" -> Ec2Service.matchesFilterValue(values, flowLog.getTrafficType());
            default -> Ec2Service.matchesTagFilter(service.resourceTags(region, flowLog.getFlowLogId()), filter,
                    values, Ec2Service::matchesFilterValue);
        };
    }

    private Response handleDeleteFlowLogs(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "FlowLogId");
        if (ids.isEmpty()) {
            ids = getList(p, "FlowLogIds.member");
        }
        flowLogService.deleteFlowLogs(region, ids);
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteFlowLogsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("unsuccessful").end("unsuccessful")
                .end("DeleteFlowLogsResponse");
        return xmlResponse(xml.build());
    }

    // ─── IPAM ─────────────────────────────────────────────────────────────────

    private Response handleEnableIpamOrgAdmin(MultivaluedMap<String, String> p) {
        checkDryRun(p, "DelegatedAdminAccountId");
        ipamService.enableIpamOrganizationAdminAccount(p.getFirst("DelegatedAdminAccountId"));
        XmlBuilder xml = new XmlBuilder()
                .start("EnableIpamOrganizationAdminAccountResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("success", "true")
                .end("EnableIpamOrganizationAdminAccountResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDisableIpamOrgAdmin(MultivaluedMap<String, String> p) {
        checkDryRun(p, "DelegatedAdminAccountId");
        ipamService.disableIpamOrganizationAdminAccount(p.getFirst("DelegatedAdminAccountId"));
        XmlBuilder xml = new XmlBuilder()
                .start("DisableIpamOrganizationAdminAccountResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("success", "true")
                .end("DisableIpamOrganizationAdminAccountResponse");
        return xmlResponse(xml.build());
    }

    private Response handleCreateIpam(MultivaluedMap<String, String> p, String region) {
        List<String> operatingRegions = new ArrayList<>();
        for (int i = 1; p.getFirst("OperatingRegion." + i + ".RegionName") != null; i++) {
            operatingRegions.add(p.getFirst("OperatingRegion." + i + ".RegionName"));
        }
        if (operatingRegions.isEmpty()) {
            operatingRegions.add(region);
        }
        checkDryRun(p);
        Ipam ipam = ipamService.createIpam(region, p.getFirst("Description"), operatingRegions,
                null,
                p.getFirst("EnablePrivateGua") == null ? false : Boolean.parseBoolean(p.getFirst("EnablePrivateGua")),
                p.getFirst("MeteredAccount"), p.getFirst("Tier"), p.getFirst("ClientToken"),
                parseTagsForResource(p, "ipam"));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateIpamResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        writeIpam(xml, "ipam", ipam);
        xml.end("CreateIpamResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeIpams(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "IpamId");
        if (ids.isEmpty()) {
            ids = getList(p, "IpamIds.member");
        }
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeIpamsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("ipamSet");
        for (Ipam ipam : ipamService.describeIpams(region, ids)) {
            writeIpam(xml, "item", ipam);
        }
        xml.end("ipamSet").end("DescribeIpamsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeIpamScopes(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "IpamScopeId");
        if (ids.isEmpty()) {
            ids = getList(p, "IpamScopeIds.member");
        }
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeIpamScopesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("ipamScopeSet");
        Map<String, Long> poolCounts = ipamService.poolCountsByScope();
        for (Ec2IpamService.ScopeOfIpam s : ipamService.describeIpamScopes(region, ids)) {
            IpamScope scope = s.scope();
            xml.start("item")
                    .elem("ownerId", s.ipam().getOwnerId())
                    .elem("ipamScopeId", scope.getIpamScopeId())
                    .elem("ipamScopeArn", scope.getIpamScopeArn())
                    .elem("ipamArn", s.ipam().getIpamArn())
                    .elem("ipamRegion", s.ipam().getRegion())
                    .elem("ipamScopeType", scope.getScopeType())
                    .elem("isDefault", String.valueOf(scope.isDefault()))
                    .elem("poolCount", String.valueOf(poolCounts.getOrDefault(scope.getIpamScopeId(), 0L)))
                    .elem("state", scope.getState())
                    .end("item");
        }
        xml.end("ipamScopeSet").end("DescribeIpamScopesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteIpam(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        Ipam ipam = ipamService.deleteIpam(region, p.getFirst("IpamId"));
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteIpamResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        writeIpam(xml, "ipam", ipam);
        xml.end("DeleteIpamResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAssociateIpamByoasn(MultivaluedMap<String, String> params, String region) {
        checkDryRun(params);
        AsnAssociation association = ipamService.associateIpamByoasn(region, params.getFirst("Asn"), params.getFirst("Cidr"));
        XmlBuilder xml = new XmlBuilder()
                .start("AssociateIpamByoasnResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("asnAssociation")
                .elem("asn", association.getAsn())
                .elem("cidr", association.getCidr())
                .elem("state", association.getState())
                .elem("statusMessage", association.getStatusMessage())
                .end("asnAssociation")
                .end("AssociateIpamByoasnResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeIpamByoasn(MultivaluedMap<String, String> params, String region) {
        checkDryRun(params);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeIpamByoasnResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("byoasnSet");
        for (AsnAssociation association : ipamService.describeIpamByoasn(region)) {
            xml.start("item")
                    .elem("asn", association.getAsn())
                    .elem("ipamId", association.getIpamId())
                    .elem("state", association.getState())
                    .elem("statusMessage", association.getStatusMessage())
                    .end("item");
        }
        xml.end("byoasnSet").end("DescribeIpamByoasnResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDisassociateIpamByoasn(MultivaluedMap<String, String> params, String region) {
        checkDryRun(params);
        AsnAssociation association = ipamService.disassociateIpamByoasn(
                region, params.getFirst("Asn"), params.getFirst("Cidr"));
        XmlBuilder xml = new XmlBuilder()
                .start("DisassociateIpamByoasnResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("asnAssociation")
                .elem("asn", association.getAsn())
                .elem("cidr", association.getCidr())
                .elem("state", association.getState())
                .elem("statusMessage", association.getStatusMessage())
                .end("asnAssociation")
                .end("DisassociateIpamByoasnResponse");
        return xmlResponse(xml.build());
    }

    static void checkDryRun(MultivaluedMap<String, String> params) {
        if (dryRun(params)) {
            throw Ec2Service.dryRunOperation();
        }
    }

    /**
     * As above; a dry run first needs the members the call's model marks required, as their absence refuses the
     * request without a lookup. It answers before any resource is looked up, as AWS answered the address and network
     * interface calls even for an unknown or in-use resource.
     */
    static void checkDryRun(MultivaluedMap<String, String> params, String... required) {
        if (dryRun(params)) {
            for (String name : required) {
                requiredParam(params, name);
            }
            throw Ec2Service.dryRunOperation();
        }
    }

    /** {@code IncludeManagedResources}: whether a list or filter call also returns hidden managed resources. */
    private static boolean includeManagedResources(MultivaluedMap<String, String> params) {
        return flag(params, "IncludeManagedResources");
    }

    /** The request's DryRun flag. A blank or non-boolean value is refused rather than read as false. */
    static boolean dryRun(MultivaluedMap<String, String> params) {
        return flag(params, "DryRun");
    }

    /** An optional boolean parameter, false when absent; a blank value, or one that isn't a boolean, is refused. */
    private static boolean flag(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        if (value != null && value.isBlank()) {
            throw new AwsException("InvalidParameterValue", name + " is not a valid boolean.", 400);
        }
        return Boolean.TRUE.equals(parseOptionalBoolean(value, name));
    }

    private Response handleModifyIpam(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> addOperatingRegions = new ArrayList<>();
        for (int i = 1; p.getFirst("AddOperatingRegion." + i + ".RegionName") != null; i++) {
            addOperatingRegions.add(p.getFirst("AddOperatingRegion." + i + ".RegionName"));
        }
        List<String> removeOperatingRegions = new ArrayList<>();
        for (int i = 1; p.getFirst("RemoveOperatingRegion." + i + ".RegionName") != null; i++) {
            removeOperatingRegions.add(p.getFirst("RemoveOperatingRegion." + i + ".RegionName"));
        }
        Ipam ipam = ipamService.modifyIpam(
                region,
                p.getFirst("IpamId"),
                p.getFirst("Description"),
                addOperatingRegions,
                removeOperatingRegions,
                p.getFirst("EnablePrivateGua") == null ? null : Boolean.parseBoolean(p.getFirst("EnablePrivateGua")),
                p.getFirst("MeteredAccount"),
                p.getFirst("Tier"));
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyIpamResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        writeIpam(xml, "ipam", ipam);
        xml.end("ModifyIpamResponse");
        return xmlResponse(xml.build());
    }

    private Response handleCreateIpamPool(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        IpamPool pool = ipamService.createIpamPool(region,
                p.getFirst("IpamScopeId"),
                p.getFirst("Locale"),
                p.getFirst("SourceIpamPoolId"),
                p.getFirst("AddressFamily"),
                p.getFirst("Description"),
                null,
                p.getFirst("ClientToken"),
                parseTagsForResource(p, "ipam-pool"));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateIpamPoolResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        writeIpamPool(xml, "ipamPool", pool);
        xml.end("CreateIpamPoolResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeIpamPools(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "IpamPoolId");
        if (ids.isEmpty()) {
            ids = getList(p, "IpamPoolIds.member");
        }
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeIpamPoolsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("ipamPoolSet");
        for (IpamPool pool : ipamService.describeIpamPools(region, ids, getFiltersList(p))) {
            writeIpamPool(xml, "item", pool);
        }
        xml.end("ipamPoolSet").end("DescribeIpamPoolsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteIpamPool(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        IpamPool pool = ipamService.deleteIpamPool(region, p.getFirst("IpamPoolId"));
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteIpamPoolResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        writeIpamPool(xml, "ipamPool", pool);
        xml.end("DeleteIpamPoolResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyIpamPool(MultivaluedMap<String, String> p, String region) {
        Integer minNetmaskLength = parseOptionalInt(p.getFirst("AllocationMinNetmaskLength"));
        Integer maxNetmaskLength = parseOptionalInt(p.getFirst("AllocationMaxNetmaskLength"));
        Integer defaultNetmaskLength = parseOptionalInt(p.getFirst("AllocationDefaultNetmaskLength"));
        checkDryRun(p);
        IpamPool pool = ipamService.modifyIpamPool(
                region,
                p.getFirst("IpamPoolId"),
                p.getFirst("Description"),
                p.getFirst("AutoImport") == null ? null : Boolean.parseBoolean(p.getFirst("AutoImport")),
                minNetmaskLength,
                maxNetmaskLength,
                defaultNetmaskLength,
                Boolean.parseBoolean(p.getFirst("ClearAllocationDefaultNetmaskLength")));
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyIpamPoolResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        writeIpamPool(xml, "ipamPool", pool);
        xml.end("ModifyIpamPoolResponse");
        return xmlResponse(xml.build());
    }

    private Response handleProvisionIpamPoolCidr(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "IpamPoolId");
        IpamPoolCidr cidr = ipamService.provisionIpamPoolCidr(region,
                p.getFirst("IpamPoolId"), p.getFirst("Cidr"), p.getFirst("ClientToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("ProvisionIpamPoolCidrResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("ipamPoolCidr")
                .elem("cidr", cidr.getCidr())
                .elem("state", cidr.getState())
                .end("ipamPoolCidr")
                .end("ProvisionIpamPoolCidrResponse");
        return xmlResponse(xml.build());
    }

    private Response handleGetIpamPoolCidrs(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "IpamPoolId");
        XmlBuilder xml = new XmlBuilder()
                .start("GetIpamPoolCidrsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("ipamPoolCidrSet");
        for (IpamPoolCidr cidr : ipamService.getIpamPoolCidrs(region, p.getFirst("IpamPoolId"))) {
            xml.start("item")
                    .elem("cidr", cidr.getCidr())
                    .elem("state", cidr.getState())
                    .end("item");
        }
        xml.end("ipamPoolCidrSet").end("GetIpamPoolCidrsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAllocateIpamPoolCidr(MultivaluedMap<String, String> p, String region) {
        Integer netmaskLength = parseOptionalInt(p.getFirst("NetmaskLength"));
        List<Tag> allocationTags = parseTagsForResource(p, "ipam-pool-allocation");
        checkDryRun(p, "IpamPoolId");
        IpamPoolAllocation allocation = ipamService.allocateIpamPoolCidr(region,
                p.getFirst("IpamPoolId"),
                netmaskLength,
                p.getFirst("Cidr"),
                p.getFirst("Description"),
                p.getFirst("ClientToken"),
                allocationTags);
        XmlBuilder xml = new XmlBuilder()
                .start("AllocateIpamPoolCidrResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        writeIpamPoolAllocation(xml, "ipamPoolAllocation", allocation,
                ipamService.poolRegion(region, p.getFirst("IpamPoolId")));
        xml.end("AllocateIpamPoolCidrResponse");
        return xmlResponse(xml.build());
    }

    private Response handleReleaseIpamPoolAllocation(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "IpamPoolId", "Cidr", "IpamPoolAllocationId");
        ipamService.releaseIpamPoolAllocation(region,
                p.getFirst("IpamPoolId"),
                p.getFirst("IpamPoolAllocationId"),
                p.getFirst("Cidr"));
        XmlBuilder xml = new XmlBuilder()
                .start("ReleaseIpamPoolAllocationResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("success", "true")
                .end("ReleaseIpamPoolAllocationResponse");
        return xmlResponse(xml.build());
    }

    private Response handleGetIpamPoolAllocations(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "IpamPoolId");
        String poolRegion = ipamService.poolRegion(region, p.getFirst("IpamPoolId"));
        XmlBuilder xml = new XmlBuilder()
                .start("GetIpamPoolAllocationsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("ipamPoolAllocationSet");
        for (IpamPoolAllocation allocation
                : ipamService.getIpamPoolAllocations(region, p.getFirst("IpamPoolId"))) {
            writeIpamPoolAllocation(xml, "item", allocation, poolRegion);
        }
        xml.end("ipamPoolAllocationSet").end("GetIpamPoolAllocationsResponse");
        return xmlResponse(xml.build());
    }

    private void writeIpam(XmlBuilder xml, String wrapper, Ipam ipam) {
        xml.start(wrapper)
                .elem("ipamId", ipam.getIpamId())
                .elem("ipamArn", ipam.getIpamArn())
                .elem("ipamRegion", ipam.getRegion())
                .elem("ownerId", ipam.getOwnerId())
                .elem("publicDefaultScopeId", ipam.getPublicDefaultScopeId())
                .elem("privateDefaultScopeId", ipam.getPrivateDefaultScopeId())
                .elem("scopeCount", String.valueOf(ipam.getScopes().size()))
                .elem("state", ipam.getState())
                .elem("enablePrivateGua", String.valueOf(Boolean.TRUE.equals(ipam.getEnablePrivateGua())))
                .elem("meteredAccount", ipam.getMeteredAccount())
                .elem("tier", ipam.getTier());
        if (ipam.getDescription() != null) {
            xml.elem("description", ipam.getDescription());
        }
        xml.start("operatingRegionSet");
        for (String operatingRegion : ipam.getOperatingRegions()) {
            xml.start("item").elem("regionName", operatingRegion).end("item");
        }
        xml.end("operatingRegionSet")
                .raw(tagSetXml(ipam.getTags()))
                .end(wrapper);
    }

    private void writeIpamPool(XmlBuilder xml, String wrapper, IpamPool pool) {
        xml.start(wrapper)
                .elem("ipamPoolId", pool.getIpamPoolId())
                .elem("ipamPoolArn", pool.getIpamPoolArn())
                .elem("ipamScopeId", pool.getIpamScopeId())
                .elem("ownerId", pool.getOwnerId())
                .elem("locale", pool.getLocale())
                .elem("addressFamily", pool.getAddressFamily())
                .elem("state", pool.getState())
                .elem("autoImport", String.valueOf(pool.isAutoImport()));
        ipamService.findScope(pool.getIpamScopeId()).ifPresent(s -> xml
                .elem("ipamScopeArn", s.scope().getIpamScopeArn())
                .elem("ipamScopeType", s.scope().getScopeType())
                .elem("ipamArn", s.ipam().getIpamArn())
                .elem("ipamRegion", s.ipam().getRegion()));
        if (pool.getSourceIpamPoolId() != null) {
            xml.elem("sourceIpamPoolId", pool.getSourceIpamPoolId());
        }
        if (pool.getDescription() != null) {
            xml.elem("description", pool.getDescription());
        }
        if (pool.getAllocationMinNetmaskLength() != null) {
            xml.elem("allocationMinNetmaskLength", String.valueOf(pool.getAllocationMinNetmaskLength()));
        }
        if (pool.getAllocationMaxNetmaskLength() != null) {
            xml.elem("allocationMaxNetmaskLength", String.valueOf(pool.getAllocationMaxNetmaskLength()));
        }
        if (pool.getAllocationDefaultNetmaskLength() != null) {
            xml.elem("allocationDefaultNetmaskLength", String.valueOf(pool.getAllocationDefaultNetmaskLength()));
        }
        xml.raw(tagSetXml(service.resourceTags(pool.getRegion(), pool.getIpamPoolId())))
                .end(wrapper);
    }

    private void writeIpamPoolAllocation(XmlBuilder xml, String wrapper, IpamPoolAllocation allocation,
                                         String poolRegion) {
        xml.start(wrapper)
                .elem("ipamPoolAllocationId", allocation.getIpamPoolAllocationId())
                .elem("cidr", allocation.getCidr())
                .elem("resourceType", allocation.getResourceType())
                .elem("resourceOwner", allocation.getResourceOwner());
        if (allocation.getDescription() != null) {
            xml.elem("description", allocation.getDescription());
        }
        xml.raw(tagSetXml(service.resourceTags(poolRegion, allocation.getIpamPoolAllocationId())))
                .end(wrapper);
    }

    private Response handleCreateVpcEndpoint(MultivaluedMap<String, String> p, String region) {
        VpcEndpoint endpoint = service.createVpcEndpoint(
                region,
                p.getFirst("VpcId"),
                p.getFirst("ServiceName"),
                p.getFirst("VpcEndpointType"),
                getList(p, "RouteTableId"),
                getList(p, "SubnetId"),
                getList(p, "SecurityGroupId"),
                p.getFirst("PrivateDnsEnabled") != null ? Boolean.valueOf(p.getFirst("PrivateDnsEnabled")) : null,
                p.getFirst("PolicyDocument"),
                parseTagsForResource(p, "vpc-endpoint"),
                parseSubnetConfigurations(p), p.getFirst("IpAddressType"), p.getFirst("ClientToken"), dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateVpcEndpointResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("clientToken", p.getFirst("ClientToken"))
                .start("vpcEndpoint").raw(vpcEndpointXml(endpoint)).end("vpcEndpoint")
                .end("CreateVpcEndpointResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyVpcEndpoint(MultivaluedMap<String, String> p, String region) {
        service.modifyVpcEndpoint(
                region,
                p.getFirst("VpcEndpointId"),
                getList(p, "AddRouteTableId"),
                getList(p, "RemoveRouteTableId"),
                getList(p, "AddSubnetId"),
                getList(p, "RemoveSubnetId"),
                getList(p, "AddSecurityGroupId"),
                getList(p, "RemoveSecurityGroupId"),
                p.getFirst("PolicyDocument"),
                p.getFirst("ResetPolicy") != null ? Boolean.valueOf(p.getFirst("ResetPolicy")) : null,
                p.getFirst("PrivateDnsEnabled") != null ? Boolean.valueOf(p.getFirst("PrivateDnsEnabled")) : null,
                parseSubnetConfigurations(p), p.getFirst("IpAddressType"), dryRun(p));
        // ModifyVpcEndpoint returns only a boolean; the caller re-reads the endpoint
        // through DescribeVpcEndpoints to see the result.
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyVpcEndpointResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("return", true)
                .end("ModifyVpcEndpointResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeVpcEndpoints(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> endpointIds = getList(p, "VpcEndpointId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<VpcEndpoint> endpoints = service.describeVpcEndpoints(region, endpointIds, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeVpcEndpointsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("vpcEndpointSet");
        for (VpcEndpoint endpoint : endpoints) {
            xml.start("item").raw(vpcEndpointXml(endpoint)).end("item");
        }
        xml.end("vpcEndpointSet").end("DescribeVpcEndpointsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribePrefixLists(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "PrefixListId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        checkDryRun(p);
        List<PrefixList> lists = service.describePrefixLists(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribePrefixListsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("prefixListSet");
        for (PrefixList pl : lists) {
            xml.start("item")
                    .elem("prefixListId", pl.getPrefixListId())
                    .elem("prefixListName", pl.getPrefixListName())
                    .start("cidrSet");
            for (String cidr : pl.getCidrs()) {
                xml.elem("item", cidr);
            }
            xml.end("cidrSet").end("item");
        }
        xml.end("prefixListSet").end("DescribePrefixListsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleCreateManagedPrefixList(MultivaluedMap<String, String> p, String region) {
        Integer maxEntries = intOrNull(p, "MaxEntries");
        List<PrefixListEntry> entries = parsePrefixListEntries(p, "Entry");
        List<Tag> listTags = parseTagsForResource(p, "prefix-list");
        // An address family or an entry the real call refuses is answered with DryRunOperation too, as AWS answers
        // it (measured in us-east-1).
        checkDryRun(p, "PrefixListName", "MaxEntries", "AddressFamily");
        ManagedPrefixList list = service.createManagedPrefixList(
                region,
                p.getFirst("PrefixListName"),
                p.getFirst("AddressFamily"),
                maxEntries,
                entries,
                listTags);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateManagedPrefixListResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("prefixList").raw(managedPrefixListXml(list)).end("prefixList")
                .end("CreateManagedPrefixListResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeManagedPrefixLists(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "PrefixListId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        checkDryRun(p);
        List<ManagedPrefixList> lists = service.describeManagedPrefixLists(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeManagedPrefixListsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("prefixListSet");
        for (ManagedPrefixList list : lists) {
            xml.start("item").raw(managedPrefixListXml(list)).end("item");
        }
        xml.end("prefixListSet").end("DescribeManagedPrefixListsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleGetManagedPrefixListEntries(MultivaluedMap<String, String> p, String region) {
        Long targetVersion = longOrNull(p, "TargetVersion");
        checkDryRun(p, "PrefixListId");
        List<PrefixListEntry> entries = service.getManagedPrefixListEntries(
                region, p.getFirst("PrefixListId"), targetVersion);
        XmlBuilder xml = new XmlBuilder()
                .start("GetManagedPrefixListEntriesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("entrySet");
        for (PrefixListEntry entry : entries) {
            xml.start("item").elem("cidr", entry.getCidr());
            if (entry.getDescription() != null) {
                xml.elem("description", entry.getDescription());
            }
            xml.end("item");
        }
        xml.end("entrySet").end("GetManagedPrefixListEntriesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyManagedPrefixList(MultivaluedMap<String, String> p, String region) {
        List<PrefixListEntry> removeEntries = parsePrefixListEntries(p, "RemoveEntry");
        Long currentVersion = longOrNull(p, "CurrentVersion");
        Integer maxEntries = intOrNull(p, "MaxEntries");
        List<PrefixListEntry> addEntries = parsePrefixListEntries(p, "AddEntry");
        checkDryRun(p, "PrefixListId");
        ManagedPrefixList list = service.modifyManagedPrefixList(
                region,
                p.getFirst("PrefixListId"),
                currentVersion,
                p.getFirst("PrefixListName"),
                maxEntries,
                addEntries,
                removeEntries.stream().map(PrefixListEntry::getCidr).toList());
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyManagedPrefixListResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("prefixList").raw(managedPrefixListXml(list)).end("prefixList")
                .end("ModifyManagedPrefixListResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteManagedPrefixList(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "PrefixListId");
        ManagedPrefixList list = service.deleteManagedPrefixList(region, p.getFirst("PrefixListId"));
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteManagedPrefixListResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("prefixList").raw(managedPrefixListXml(list)).end("prefixList")
                .end("DeleteManagedPrefixListResponse");
        return xmlResponse(xml.build());
    }

    private Response handleCreateTransitGateway(MultivaluedMap<String, String> p, String region) {
        TransitGatewayOptions options = parseTransitGatewayOptions(p, "Options");
        List<Tag> gatewayTags = parseTagsForResource(p, "transit-gateway");
        // An option that isn't a number is refused first; options the real call refuses (an Amazon side ASN out
        // of range) are answered with DryRunOperation, as AWS answers them (measured in us-east-1).
        checkDryRun(p);
        TransitGateway gateway = service.createTransitGateway(
                region,
                p.getFirst("Description"),
                options,
                gatewayTags);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateTransitGatewayResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGateway").raw(transitGatewayXml(gateway)).end("transitGateway")
                .end("CreateTransitGatewayResponse");
        return xmlResponse(xml.build());
    }

    /** Validates MaxResults only; the transit gateway describes return everything in one page. */
    private void requireTransitGatewayMaxResults(MultivaluedMap<String, String> p) {
        Ec2Service.requireTransitGatewayMaxResults(
                p.getFirst("MaxResults") == null ? null : parseIntParam(p, "MaxResults", 0));
    }

    private Response handleDescribeTransitGateways(MultivaluedMap<String, String> p, String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p);
        List<TransitGateway> gateways = service.describeTransitGateways(
                region, getList(p, "TransitGatewayIds"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTransitGatewaysResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewaySet");
        for (TransitGateway gateway : gateways) {
            xml.start("item").raw(transitGatewayXml(gateway)).end("item");
        }
        xml.end("transitGatewaySet").end("DescribeTransitGatewaysResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyTransitGateway(MultivaluedMap<String, String> p, String region) {
        TransitGatewayOptions options = parseTransitGatewayOptions(p, "Options");
        // An option that isn't a number is refused first; an unknown or malformed gateway is answered with
        // DryRunOperation, as AWS answers it (measured in us-east-1).
        checkDryRun(p, "TransitGatewayId");
        TransitGateway gateway = service.modifyTransitGateway(
                region,
                p.getFirst("TransitGatewayId"),
                p.getFirst("Description"),
                options,
                getList(p, "Options.AddTransitGatewayCidrBlocks"),
                getList(p, "Options.RemoveTransitGatewayCidrBlocks"));
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyTransitGatewayResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                // Verified against a live account: modify echoes the gateway without its tagSet,
                // unlike create and describe.
                .start("transitGateway").raw(transitGatewayXml(gateway, false)).end("transitGateway")
                .end("ModifyTransitGatewayResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteTransitGateway(MultivaluedMap<String, String> p, String region) {
        TransitGateway gateway = service.deleteTransitGateway(region, p.getFirst("TransitGatewayId"), dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteTransitGatewayResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGateway").raw(transitGatewayXml(gateway, false)).end("transitGateway")
                .end("DeleteTransitGatewayResponse");
        return xmlResponse(xml.build());
    }

    private TransitGatewayOptions parseTransitGatewayOptions(MultivaluedMap<String, String> p, String prefix) {
        TransitGatewayOptions options = new TransitGatewayOptions();
        options.setAmazonSideAsn(longOrNull(p, prefix + ".AmazonSideAsn"));
        options.setAutoAcceptSharedAttachments(p.getFirst(prefix + ".AutoAcceptSharedAttachments"));
        options.setDefaultRouteTableAssociation(p.getFirst(prefix + ".DefaultRouteTableAssociation"));
        options.setAssociationDefaultRouteTableId(p.getFirst(prefix + ".AssociationDefaultRouteTableId"));
        options.setDefaultRouteTablePropagation(p.getFirst(prefix + ".DefaultRouteTablePropagation"));
        options.setPropagationDefaultRouteTableId(p.getFirst(prefix + ".PropagationDefaultRouteTableId"));
        options.setVpnEcmpSupport(p.getFirst(prefix + ".VpnEcmpSupport"));
        options.setDnsSupport(p.getFirst(prefix + ".DnsSupport"));
        options.setSecurityGroupReferencingSupport(p.getFirst(prefix + ".SecurityGroupReferencingSupport"));
        options.setMulticastSupport(p.getFirst(prefix + ".MulticastSupport"));
        options.setTransitGatewayCidrBlocks(getList(p, prefix + ".TransitGatewayCidrBlocks"));
        return options;
    }

    private Response handleCreateTransitGatewayVpcAttachment(MultivaluedMap<String, String> p, String region) {
        TransitGatewayVpcAttachment attachment = service.createTransitGatewayVpcAttachment(
                region,
                p.getFirst("TransitGatewayId"),
                p.getFirst("VpcId"),
                getList(p, "SubnetIds"),
                parseVpcAttachmentOptions(p),
                parseTagsForResource(p, "transit-gateway-attachment"),
                dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateTransitGatewayVpcAttachmentResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayVpcAttachment").raw(vpcAttachmentXml(attachment, true, true))
                .end("transitGatewayVpcAttachment")
                .end("CreateTransitGatewayVpcAttachmentResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeTransitGatewayVpcAttachments(MultivaluedMap<String, String> p, String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p);
        List<TransitGatewayVpcAttachment> attachments = service.describeVpcOnlyTransitGatewayVpcAttachments(
                region, getList(p, "TransitGatewayAttachmentIds"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTransitGatewayVpcAttachmentsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayVpcAttachments");
        for (TransitGatewayVpcAttachment attachment : attachments) {
            xml.start("item").raw(vpcAttachmentXml(attachment, true, true)).end("item");
        }
        xml.end("transitGatewayVpcAttachments").end("DescribeTransitGatewayVpcAttachmentsResponse");
        return xmlResponse(xml.build());
    }

    /**
     * The resource-agnostic view of the same attachments. It is a different shape rather than a
     * superset: the subnets and options are gone, the VPC appears as a typed resource, and the
     * route table association shows up here and nowhere else.
     */
    private Response handleDescribeTransitGatewayAttachments(MultivaluedMap<String, String> p, String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p);
        List<TransitGatewayVpcAttachment> attachments = service.describeTransitGatewayVpcAttachments(
                region, getList(p, "TransitGatewayAttachmentIds"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTransitGatewayAttachmentsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayAttachments");
        for (TransitGatewayVpcAttachment attachment : attachments) {
            XmlBuilder item = new XmlBuilder()
                    .elem("transitGatewayAttachmentId", attachment.getTransitGatewayAttachmentId())
                    .elem("transitGatewayId", attachment.getTransitGatewayId())
                    .elem("transitGatewayOwnerId", attachment.getTransitGatewayOwnerId())
                    .elem("resourceOwnerId", attachment.getVpcOwnerId())
                    .elem("resourceType", "vpc")
                    .elem("resourceId", attachment.getVpcId())
                    .elem("state", attachment.getState());
            if (attachment.getAssociationRouteTableId() != null) {
                item.start("association")
                        .elem("transitGatewayRouteTableId", attachment.getAssociationRouteTableId())
                        .elem("state", attachment.getAssociationState())
                        .end("association");
            }
            item.elem("creationTime", attachment.getCreationTime())
                    .raw(tagSetXml(attachment.getTags()));
            xml.start("item").raw(item.build()).end("item");
        }
        xml.end("transitGatewayAttachments").end("DescribeTransitGatewayAttachmentsResponse");
        return xmlResponse(xml.build());
    }

    /** floci does not yet support creating Connect attachments, so this is always an empty list. */
    private Response handleDescribeTransitGatewayConnects(MultivaluedMap<String, String> p, String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p);
        service.describeTransitGatewayConnects(region, getList(p, "TransitGatewayAttachmentIds"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTransitGatewayConnectsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayConnectSet")
                .end("transitGatewayConnectSet")
                .end("DescribeTransitGatewayConnectsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyTransitGatewayVpcAttachment(MultivaluedMap<String, String> p, String region) {
        // An unknown attachment is answered with DryRunOperation, as AWS answers it (measured in us-east-1).
        checkDryRun(p, "TransitGatewayAttachmentId");
        TransitGatewayVpcAttachment attachment = service.modifyTransitGatewayVpcAttachment(
                region,
                p.getFirst("TransitGatewayAttachmentId"),
                getList(p, "AddSubnetIds"),
                getList(p, "RemoveSubnetIds"),
                parseVpcAttachmentOptions(p));
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyTransitGatewayVpcAttachmentResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                // Verified live: modify echoes the attachment without its tagSet.
                .start("transitGatewayVpcAttachment").raw(vpcAttachmentXml(attachment, true, false))
                .end("transitGatewayVpcAttachment")
                .end("ModifyTransitGatewayVpcAttachmentResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteTransitGatewayVpcAttachment(MultivaluedMap<String, String> p, String region) {
        // An unknown or malformed attachment is answered with DryRunOperation, as AWS answers it (measured in
        // us-east-1).
        checkDryRun(p, "TransitGatewayAttachmentId");
        TransitGatewayVpcAttachment attachment = service.deleteTransitGatewayVpcAttachment(
                region, p.getFirst("TransitGatewayAttachmentId"));
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteTransitGatewayVpcAttachmentResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                // Verified live: delete drops the subnets and the tagSet from the echo.
                .start("transitGatewayVpcAttachment").raw(vpcAttachmentXml(attachment, false, false))
                .end("transitGatewayVpcAttachment")
                .end("DeleteTransitGatewayVpcAttachmentResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAcceptTransitGatewayVpcAttachment(MultivaluedMap<String, String> p, String region) {
        return settledVpcAttachmentResponse(p, "AcceptTransitGatewayVpcAttachmentResponse",
                attachmentId -> service.acceptTransitGatewayVpcAttachment(region, attachmentId));
    }

    private Response handleRejectTransitGatewayVpcAttachment(MultivaluedMap<String, String> p, String region) {
        return settledVpcAttachmentResponse(p, "RejectTransitGatewayVpcAttachmentResponse",
                attachmentId -> service.rejectTransitGatewayVpcAttachment(region, attachmentId));
    }

    /** Accept and reject answer with the attachment, its subnets and tags, under the same member name. */
    private Response settledVpcAttachmentResponse(MultivaluedMap<String, String> p, String responseName,
                                                  Function<String, TransitGatewayVpcAttachment> settle) {
        // As for a peering attachment: DryRun is answered once the id is well formed, before it is looked up.
        Ec2Service.requirePeeringAttachmentIdForm(p.getFirst("TransitGatewayAttachmentId"));
        checkDryRun(p);
        TransitGatewayVpcAttachment attachment = settle.apply(p.getFirst("TransitGatewayAttachmentId"));
        XmlBuilder xml = new XmlBuilder()
                .start(responseName, AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayVpcAttachment").raw(vpcAttachmentXml(attachment, true, true))
                .end("transitGatewayVpcAttachment")
                .end(responseName);
        return xmlResponse(xml.build());
    }

    private Response handleCreateTransitGatewayPeeringAttachment(MultivaluedMap<String, String> p, String region) {
        List<Tag> attachmentTags = parseTagsForResource(p, "transit-gateway-attachment");
        // In the real call's order, a missing member, then a malformed gateway, is refused first; an unknown one
        // is answered with DryRunOperation, as AWS answers it (measured in us-east-1).
        checkDryRunOfAWellFormedGateway(p, "PeerTransitGatewayId", "PeerAccountId", "PeerRegion", "TransitGatewayId");
        return peeringAttachmentResponse("CreateTransitGatewayPeeringAttachmentResponse",
                service.createTransitGatewayPeeringAttachment(region,
                        p.getFirst("TransitGatewayId"),
                        p.getFirst("PeerTransitGatewayId"),
                        p.getFirst("PeerAccountId"),
                        p.getFirst("PeerRegion"),
                        p.getFirst("Options.DynamicRouting"),
                        attachmentTags));
    }

    private Response handleAcceptTransitGatewayPeeringAttachment(MultivaluedMap<String, String> p, String region) {
        // AWS answers DryRun once the id is well formed and before it looks the attachment up.
        Ec2Service.requirePeeringAttachmentIdForm(p.getFirst("TransitGatewayAttachmentId"));
        checkDryRun(p);
        return peeringAttachmentResponse("AcceptTransitGatewayPeeringAttachmentResponse",
                service.acceptTransitGatewayPeeringAttachment(region, p.getFirst("TransitGatewayAttachmentId")));
    }

    private Response handleDescribeTransitGatewayPeeringAttachments(MultivaluedMap<String, String> p,
                                                                   String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p);
        List<TransitGatewayPeeringAttachment> attachments = service.describeTransitGatewayPeeringAttachments(
                region, getList(p, "TransitGatewayAttachmentIds"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTransitGatewayPeeringAttachmentsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayPeeringAttachments");
        for (TransitGatewayPeeringAttachment attachment : attachments) {
            xml.start("item").raw(peeringAttachmentXml(attachment)).end("item");
        }
        xml.end("transitGatewayPeeringAttachments").end("DescribeTransitGatewayPeeringAttachmentsResponse");
        return xmlResponse(xml.build());
    }

    /** Create, accept and delete all answer with the attachment under the same member name. */
    private Response peeringAttachmentResponse(String responseName, TransitGatewayPeeringAttachment attachment) {
        XmlBuilder xml = new XmlBuilder()
                .start(responseName, AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayPeeringAttachment").raw(peeringAttachmentXml(attachment))
                .end("transitGatewayPeeringAttachment")
                .end(responseName);
        return xmlResponse(xml.build());
    }

    private String peeringAttachmentXml(TransitGatewayPeeringAttachment attachment) {
        XmlBuilder xml = new XmlBuilder()
                .elem("transitGatewayAttachmentId", attachment.getTransitGatewayAttachmentId());
        List<Map.Entry<String, TransitGatewayPeeringAttachment.TgwInfo>> sides = List.of(
                Map.entry("requesterTgwInfo", attachment.getRequesterTgwInfo()),
                Map.entry("accepterTgwInfo", attachment.getAccepterTgwInfo()));
        for (Map.Entry<String, TransitGatewayPeeringAttachment.TgwInfo> side : sides) {
            xml.start(side.getKey())
                    .elem("transitGatewayId", side.getValue().getTransitGatewayId())
                    .elem("ownerId", side.getValue().getOwnerId())
                    .elem("region", side.getValue().getRegion())
                    .end(side.getKey());
        }
        return xml.start("options").elem("dynamicRouting", attachment.getDynamicRouting()).end("options")
                .start("status").elem("code", attachment.getState()).end("status")
                .elem("state", attachment.getState())
                .elem("creationTime", attachment.getCreationTime())
                .raw(tagSetXml(attachment.getTags()))
                .build();
    }

    private TransitGatewayVpcAttachmentOptions parseVpcAttachmentOptions(MultivaluedMap<String, String> p) {
        TransitGatewayVpcAttachmentOptions options = new TransitGatewayVpcAttachmentOptions();
        options.setDnsSupport(p.getFirst("Options.DnsSupport"));
        options.setSecurityGroupReferencingSupport(p.getFirst("Options.SecurityGroupReferencingSupport"));
        options.setIpv6Support(p.getFirst("Options.Ipv6Support"));
        options.setApplianceModeSupport(p.getFirst("Options.ApplianceModeSupport"));
        return options;
    }

    private Response handleDeleteTransitGatewayPeeringAttachment(MultivaluedMap<String, String> p, String region) {
        // An unknown attachment is answered with DryRunOperation, as AWS answers it (measured in us-east-1).
        checkDryRun(p, "TransitGatewayAttachmentId");
        return peeringAttachmentResponse("DeleteTransitGatewayPeeringAttachmentResponse",
                service.deleteTransitGatewayPeeringAttachment(region, p.getFirst("TransitGatewayAttachmentId")));
    }

    /**
     * As {@link #checkDryRun(MultivaluedMap, String...)}; a dry run also refuses a malformed {@code TransitGatewayId}
     * once the required members are given, as AWS refuses it before it answers. The real call checks the same in its
     * own lookup.
     */
    private static void checkDryRunOfAWellFormedGateway(MultivaluedMap<String, String> p, String... required) {
        if (dryRun(p)) {
            for (String name : required) {
                requiredParam(p, name);
            }
            Ec2Service.requireWellFormedTransitGatewayId(p.getFirst("TransitGatewayId"));
            throw Ec2Service.dryRunOperation();
        }
    }

    private Response handleCreateTransitGatewayRouteTable(MultivaluedMap<String, String> p, String region) {
        List<Tag> routeTableTags = parseTagsForResource(p, "transit-gateway-route-table");
        // A missing, then a malformed, gateway is refused first; an unknown one is answered with DryRunOperation,
        // as AWS answers it (measured in us-east-1).
        checkDryRunOfAWellFormedGateway(p, "TransitGatewayId");
        TransitGatewayRouteTable routeTable = service.createTransitGatewayRouteTable(
                region, p.getFirst("TransitGatewayId"), routeTableTags);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateTransitGatewayRouteTableResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayRouteTable").raw(routeTableXml(routeTable, true))
                .end("transitGatewayRouteTable")
                .end("CreateTransitGatewayRouteTableResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeTransitGatewayRouteTables(MultivaluedMap<String, String> p, String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p);
        List<TransitGatewayRouteTable> routeTables = service.describeTransitGatewayRouteTables(
                region, getList(p, "TransitGatewayRouteTableIds"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTransitGatewayRouteTablesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayRouteTables");
        for (TransitGatewayRouteTable routeTable : routeTables) {
            xml.start("item").raw(routeTableXml(routeTable, true)).end("item");
        }
        xml.end("transitGatewayRouteTables").end("DescribeTransitGatewayRouteTablesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteTransitGatewayRouteTable(MultivaluedMap<String, String> p, String region) {
        // An unknown or malformed route table is answered with DryRunOperation, as AWS answers it (measured in
        // us-east-1).
        checkDryRun(p, "TransitGatewayRouteTableId");
        TransitGatewayRouteTable routeTable = service.deleteTransitGatewayRouteTable(
                region, p.getFirst("TransitGatewayRouteTableId"));
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteTransitGatewayRouteTableResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayRouteTable").raw(routeTableXml(routeTable, false))
                .end("transitGatewayRouteTable")
                .end("DeleteTransitGatewayRouteTableResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAssociateTransitGatewayRouteTable(MultivaluedMap<String, String> p, String region) {
        TransitGatewayAssociation association = service.associateTransitGatewayRouteTable(
                region, p.getFirst("TransitGatewayRouteTableId"), p.getFirst("TransitGatewayAttachmentId"),
                dryRun(p));
        // Verified live: the call reports the transitional state even though the association is
        // already recorded.
        return xmlResponse(new XmlBuilder()
                .start("AssociateTransitGatewayRouteTableResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("association").raw(associationXml(association, "associating", true)).end("association")
                .end("AssociateTransitGatewayRouteTableResponse").build());
    }

    private Response handleDisassociateTransitGatewayRouteTable(MultivaluedMap<String, String> p, String region) {
        // An unknown route table or attachment is answered with DryRunOperation, as AWS answers it (measured in
        // us-east-1).
        checkDryRun(p, "TransitGatewayRouteTableId", "TransitGatewayAttachmentId");
        String routeTableId = p.getFirst("TransitGatewayRouteTableId");
        TransitGatewayAssociation association = service.disassociateTransitGatewayRouteTable(
                region, routeTableId, p.getFirst("TransitGatewayAttachmentId"));
        return xmlResponse(new XmlBuilder()
                .start("DisassociateTransitGatewayRouteTableResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("association").raw(associationXml(association, "disassociating", true))
                .end("association")
                .end("DisassociateTransitGatewayRouteTableResponse").build());
    }

    private Response handleGetTransitGatewayRouteTableAssociations(
            MultivaluedMap<String, String> p, String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p, "TransitGatewayRouteTableId");
        String routeTableId = p.getFirst("TransitGatewayRouteTableId");
        service.getRequiredTransitGatewayRouteTable(region, routeTableId);
        List<TransitGatewayAssociation> associated =
                service.associationsOf(region, routeTableId, getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("GetTransitGatewayRouteTableAssociationsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("associations");
        for (TransitGatewayAssociation association : associated) {
            // The listing form carries no route table id: the caller named it in the request.
            xml.start("item").raw(associationXml(association, association.getState(), false)).end("item");
        }
        xml.end("associations").end("GetTransitGatewayRouteTableAssociationsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleEnableTransitGatewayRouteTablePropagation(
            MultivaluedMap<String, String> p, String region) {
        // An unknown route table or attachment is answered with DryRunOperation, as AWS answers it (measured in
        // us-east-1).
        checkDryRun(p, "TransitGatewayRouteTableId");
        TransitGatewayRouteTablePropagation propagation = service.enableTransitGatewayRouteTablePropagation(
                region, p.getFirst("TransitGatewayRouteTableId"), p.getFirst("TransitGatewayAttachmentId"));
        return xmlResponse(new XmlBuilder()
                .start("EnableTransitGatewayRouteTablePropagationResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("propagation").raw(propagationXml(propagation, true)).end("propagation")
                .end("EnableTransitGatewayRouteTablePropagationResponse").build());
    }

    private Response handleDisableTransitGatewayRouteTablePropagation(
            MultivaluedMap<String, String> p, String region) {
        TransitGatewayRouteTablePropagation propagation = service.disableTransitGatewayRouteTablePropagation(
                region, p.getFirst("TransitGatewayRouteTableId"), p.getFirst("TransitGatewayAttachmentId"),
                dryRun(p));
        return xmlResponse(new XmlBuilder()
                .start("DisableTransitGatewayRouteTablePropagationResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("propagation").raw(propagationXml(propagation, true)).end("propagation")
                .end("DisableTransitGatewayRouteTablePropagationResponse").build());
    }

    private Response handleGetTransitGatewayRouteTablePropagations(
            MultivaluedMap<String, String> p, String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p, "TransitGatewayRouteTableId");
        service.getRequiredTransitGatewayRouteTable(region, p.getFirst("TransitGatewayRouteTableId"));
        List<TransitGatewayRouteTablePropagation> propagations =
                service.propagationsOf(region, p.getFirst("TransitGatewayRouteTableId"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("GetTransitGatewayRouteTablePropagationsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("transitGatewayRouteTablePropagations");
        for (TransitGatewayRouteTablePropagation propagation : propagations) {
            // The listing form drops the route table id that enable and disable both carry.
            xml.start("item").raw(propagationXml(propagation, false)).end("item");
        }
        xml.end("transitGatewayRouteTablePropagations")
                .end("GetTransitGatewayRouteTablePropagationsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleCreateTransitGatewayRoute(MultivaluedMap<String, String> p, String region) {
        TransitGatewayRoute route = service.createTransitGatewayRoute(
                region,
                p.getFirst("TransitGatewayRouteTableId"),
                p.getFirst("DestinationCidrBlock"),
                p.getFirst("TransitGatewayAttachmentId"),
                Boolean.parseBoolean(p.getFirst("Blackhole")),
                dryRun(p));
        return xmlResponse(new XmlBuilder()
                .start("CreateTransitGatewayRouteResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("route").raw(routeXml(route)).end("route")
                .end("CreateTransitGatewayRouteResponse").build());
    }

    private Response handleReplaceTransitGatewayRoute(MultivaluedMap<String, String> p, String region) {
        // An unknown route table or a malformed destination is answered with DryRunOperation, as AWS answers it
        // (measured in us-east-1).
        checkDryRun(p, "TransitGatewayRouteTableId", "DestinationCidrBlock");
        TransitGatewayRoute route = service.replaceTransitGatewayRoute(
                region,
                p.getFirst("TransitGatewayRouteTableId"),
                p.getFirst("DestinationCidrBlock"),
                p.getFirst("TransitGatewayAttachmentId"),
                Boolean.parseBoolean(p.getFirst("Blackhole")));
        return xmlResponse(new XmlBuilder()
                .start("ReplaceTransitGatewayRouteResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("route").raw(routeXml(route)).end("route")
                .end("ReplaceTransitGatewayRouteResponse").build());
    }

    private Response handleDeleteTransitGatewayRoute(MultivaluedMap<String, String> p, String region) {
        // An unknown route table or a malformed destination is answered with DryRunOperation, as AWS answers it
        // (measured in us-east-1).
        checkDryRun(p, "TransitGatewayRouteTableId", "DestinationCidrBlock");
        TransitGatewayRoute route = service.deleteTransitGatewayRoute(
                region, p.getFirst("TransitGatewayRouteTableId"), p.getFirst("DestinationCidrBlock"));
        return xmlResponse(new XmlBuilder()
                .start("DeleteTransitGatewayRouteResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("route").raw(routeXml(route)).end("route")
                .end("DeleteTransitGatewayRouteResponse").build());
    }

    private Response handleSearchTransitGatewayRoutes(MultivaluedMap<String, String> p, String region) {
        requireTransitGatewayMaxResults(p);
        checkDryRun(p, "TransitGatewayRouteTableId", "Filter.1.Name");
        List<TransitGatewayRoute> routes = service.searchTransitGatewayRoutes(
                region, p.getFirst("TransitGatewayRouteTableId"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("SearchTransitGatewayRoutesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("routeSet");
        for (TransitGatewayRoute route : routes) {
            xml.start("item").raw(routeXml(route)).end("item");
        }
        xml.end("routeSet")
                .elem("additionalRoutesAvailable", "false")
                .end("SearchTransitGatewayRoutesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleExportTransitGatewayRoutes(MultivaluedMap<String, String> p, String region) {
        String s3Location = service.exportTransitGatewayRoutes(
                region, p.getFirst("TransitGatewayRouteTableId"), p.getFirst("S3Bucket"));
        checkDryRun(p);
        XmlBuilder xml = new XmlBuilder()
                .start("ExportTransitGatewayRoutesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("s3Location", s3Location)
                .end("ExportTransitGatewayRoutesResponse");
        return xmlResponse(xml.build());
    }

    private String routeTableXml(TransitGatewayRouteTable routeTable, boolean includeTags) {
        XmlBuilder xml = new XmlBuilder()
                .elem("transitGatewayRouteTableId", routeTable.getTransitGatewayRouteTableId())
                .elem("transitGatewayId", routeTable.getTransitGatewayId())
                .elem("state", routeTable.getState())
                .elem("defaultAssociationRouteTable", String.valueOf(routeTable.isDefaultAssociationRouteTable()))
                .elem("defaultPropagationRouteTable", String.valueOf(routeTable.isDefaultPropagationRouteTable()))
                .elem("creationTime", routeTable.getCreationTime());
        if (includeTags) {
            xml.raw(tagSetXml(routeTable.getTags()));
        }
        return xml.build();
    }

    private String associationXml(TransitGatewayAssociation association, String state,
                                  boolean includeRouteTableId) {
        XmlBuilder xml = new XmlBuilder();
        if (includeRouteTableId) {
            xml.elem("transitGatewayRouteTableId", association.getTransitGatewayRouteTableId());
        }
        return xml.elem("transitGatewayAttachmentId", association.getTransitGatewayAttachmentId())
                .elem("resourceId", association.getResourceId())
                .elem("resourceType", association.getResourceType())
                .elem("state", state)
                .build();
    }

    private String propagationXml(TransitGatewayRouteTablePropagation propagation, boolean includeRouteTableId) {
        XmlBuilder xml = new XmlBuilder()
                .elem("transitGatewayAttachmentId", propagation.getTransitGatewayAttachmentId())
                .elem("resourceId", propagation.getResourceId())
                .elem("resourceType", propagation.getResourceType());
        if (includeRouteTableId) {
            xml.elem("transitGatewayRouteTableId", propagation.getTransitGatewayRouteTableId());
        }
        return xml.elem("state", propagation.getState()).build();
    }

    private String routeXml(TransitGatewayRoute route) {
        XmlBuilder xml = new XmlBuilder()
                .elem("destinationCidrBlock", route.getDestinationCidrBlock());
        // A blackhole route, and a deleted one, carry no attachment at all.
        if (route.getTransitGatewayAttachmentId() != null) {
            xml.start("transitGatewayAttachments").start("item")
                    .elem("resourceId", route.getResourceId())
                    .elem("transitGatewayAttachmentId", route.getTransitGatewayAttachmentId())
                    .elem("resourceType", route.getResourceType())
                    .end("item").end("transitGatewayAttachments");
        }
        return xml.elem("type", route.getType())
                .elem("state", route.getState())
                .build();
    }

    private String vpcAttachmentXml(TransitGatewayVpcAttachment attachment, boolean includeSubnets,
                                    boolean includeTags) {
        XmlBuilder xml = new XmlBuilder()
                .elem("transitGatewayAttachmentId", attachment.getTransitGatewayAttachmentId())
                .elem("transitGatewayId", attachment.getTransitGatewayId())
                .elem("vpcId", attachment.getVpcId())
                .elem("vpcOwnerId", attachment.getVpcOwnerId())
                .elem("state", attachment.getState());
        if (includeSubnets) {
            xml.start("subnetIds");
            for (String subnetId : attachment.getSubnetIds()) {
                xml.elem("item", subnetId);
            }
            xml.end("subnetIds");
        }
        xml.elem("creationTime", attachment.getCreationTime())
                .start("options")
                .elem("dnsSupport", attachment.getOptions().getDnsSupport())
                .elem("securityGroupReferencingSupport", attachment.getOptions().getSecurityGroupReferencingSupport())
                .elem("ipv6Support", attachment.getOptions().getIpv6Support())
                .elem("applianceModeSupport", attachment.getOptions().getApplianceModeSupport())
                .end("options");
        if (includeTags) {
            xml.raw(tagSetXml(attachment.getTags()));
        }
        return xml.build();
    }

    private String transitGatewayXml(TransitGateway gateway) {
        return transitGatewayXml(gateway, true);
    }

    private String transitGatewayXml(TransitGateway gateway, boolean includeTags) {
        XmlBuilder xml = new XmlBuilder()
                .elem("transitGatewayId", gateway.getTransitGatewayId())
                .elem("transitGatewayArn", gateway.getTransitGatewayArn())
                .elem("state", gateway.getState())
                .elem("ownerId", gateway.getOwnerId())
                .elem("description", gateway.getDescription())
                .elem("creationTime", gateway.getCreationTime())
                .start("options")
                .elem("amazonSideAsn", String.valueOf(gateway.getOptions().getAmazonSideAsn()));
        List<String> cidrBlocks = gateway.getOptions().getTransitGatewayCidrBlocks();
        // AWS omits the member entirely rather than sending an empty set.
        if (cidrBlocks != null && !cidrBlocks.isEmpty()) {
            // A plain string list (ValueStringList), so each item carries the CIDR as its own text
            // rather than wrapping it in an element.
            xml.start("transitGatewayCidrBlocks");
            for (String cidr : cidrBlocks) {
                xml.elem("item", cidr);
            }
            xml.end("transitGatewayCidrBlocks");
        }
        xml.elem("autoAcceptSharedAttachments", gateway.getOptions().getAutoAcceptSharedAttachments())
                .elem("defaultRouteTableAssociation", gateway.getOptions().getDefaultRouteTableAssociation())
                .elem("associationDefaultRouteTableId", gateway.getOptions().getAssociationDefaultRouteTableId())
                .elem("defaultRouteTablePropagation", gateway.getOptions().getDefaultRouteTablePropagation())
                .elem("propagationDefaultRouteTableId", gateway.getOptions().getPropagationDefaultRouteTableId())
                .elem("vpnEcmpSupport", gateway.getOptions().getVpnEcmpSupport())
                .elem("dnsSupport", gateway.getOptions().getDnsSupport())
                .elem("securityGroupReferencingSupport", gateway.getOptions().getSecurityGroupReferencingSupport())
                .elem("multicastSupport", gateway.getOptions().getMulticastSupport())
                .end("options");
        if (includeTags) {
            xml.raw(tagSetXml(gateway.getTags()));
        }
        return xml.build();
    }

    private String managedPrefixListXml(ManagedPrefixList list) {
        XmlBuilder xml = new XmlBuilder()
                .elem("prefixListId", list.getPrefixListId())
                .elem("addressFamily", list.getAddressFamily())
                .elem("state", list.getState());
        if (list.getStateMessage() != null) {
            xml.elem("stateMessage", list.getStateMessage());
        }
        xml.elem("prefixListArn", list.getPrefixListArn())
                .elem("prefixListName", list.getPrefixListName())
                .elem("maxEntries", list.getMaxEntries() == null ? 0 : list.getMaxEntries())
                .elem("version", list.getVersion())
                .elem("ownerId", list.getOwnerId());
        xml.raw(tagSetXml(list.getTags()));
        return xml.build();
    }

    // Entry lists arrive as Entry.N.Cidr / AddEntry.N.Cidr / RemoveEntry.N.Cidr. RemoveEntry
    // carries only a Cidr on the wire, which parses here as an entry with a null description.
    private List<PrefixListEntry> parsePrefixListEntries(MultivaluedMap<String, String> p, String prefix) {
        List<PrefixListEntry> entries = new ArrayList<>();
        for (int i = 1; ; i++) {
            String cidr = p.getFirst(prefix + "." + i + ".Cidr");
            if (cidr == null) break;
            entries.add(new PrefixListEntry(cidr, p.getFirst(prefix + "." + i + ".Description")));
        }
        return entries;
    }

    // Malformed numerics must surface as a client error, not escape the handler as an
    // unchecked NumberFormatException and turn into a 500. Only an absent parameter is null: a
    // present but blank value is malformed input, and treating it as absent would quietly drop
    // the conditional-version check on ModifyManagedPrefixList.
    private Integer intOrNull(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null) {
            return null;
        }
        return integerValue(value);
    }

    private Long longOrNull(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null) {
            return null;
        }
        return longValue(value);
    }

    private Response handleCreateEgressOnlyInternetGateway(MultivaluedMap<String, String> p, String region) {
        // Tags are validated before anything is created, so a rejected tag leaves no gateway behind.
        List<Tag> resourceTags = parseTagsForResource(p, "egress-only-internet-gateway");
        // AWS answers a dry run whatever VPC it names, an unknown or empty one included (measured in us-east-1).
        checkDryRun(p);
        EgressOnlyInternetGateway eigw = service.createEgressOnlyInternetGateway(
                region, p.getFirst("VpcId"), p.getFirst("ClientToken"), resourceTags);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateEgressOnlyInternetGatewayResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        if (p.getFirst("ClientToken") != null) {
            xml.elem("clientToken", p.getFirst("ClientToken"));
        }
        xml.start("egressOnlyInternetGateway").raw(eigwXml(eigw)).end("egressOnlyInternetGateway")
                .end("CreateEgressOnlyInternetGatewayResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeEgressOnlyInternetGateways(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = p.getFirst("MaxResults") == null ? null : parseIntParam(p, "MaxResults", 0);
        checkDryRun(p);
        EgressOnlyInternetGatewayListResult result = service.describeEgressOnlyInternetGateways(
                region, getList(p, "EgressOnlyInternetGatewayId"), getFiltersList(p), maxResults,
                p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeEgressOnlyInternetGatewaysResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("egressOnlyInternetGatewaySet");
        for (EgressOnlyInternetGateway eigw : result.egressOnlyInternetGateways()) {
            xml.start("item").raw(eigwXml(eigw)).end("item");
        }
        xml.end("egressOnlyInternetGatewaySet");
        if (result.nextToken() != null) {
            xml.elem("nextToken", result.nextToken());
        }
        xml.end("DescribeEgressOnlyInternetGatewaysResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteEgressOnlyInternetGateway(MultivaluedMap<String, String> p, String region) {
        // An unknown gateway is answered with DryRunOperation too, as AWS answers it (measured in us-east-1).
        checkDryRun(p);
        service.deleteEgressOnlyInternetGateway(region, requiredParam(p, "EgressOnlyInternetGatewayId"));
        return xmlResponse(new XmlBuilder()
                .start("DeleteEgressOnlyInternetGatewayResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("returnCode", "true")
                .end("DeleteEgressOnlyInternetGatewayResponse")
                .build());
    }

    private Response emptyDescribeResponse(String action, String resultSet) {
        String response = action + "Response";
        String xml = new XmlBuilder()
                .start(response, AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start(resultSet).end(resultSet)
                .end(response)
                .build();
        return xmlResponse(xml);
    }

    private Response handleDeleteVpcEndpoints(MultivaluedMap<String, String> p, String region) {
        List<String> endpointIds = getList(p, "VpcEndpointId");
        if (endpointIds.isEmpty()) {
            // As AWS refuses a request without one, dry run or not (measured in us-east-1).
            throw new AwsException("InvalidParameter", "vpc_endpoint_id is a required member", 400);
        }
        // An unknown or malformed endpoint is answered with DryRunOperation too, as AWS answers it (measured in
        // us-east-1).
        checkDryRun(p);
        // An unknown or malformed endpoint goes under unsuccessful while the others are deleted, as AWS answers it
        // (measured in us-east-1, with this code). AWS answered "user <account> does not own a resource <id>" for
        // four of the five IDs measured, malformed and short ones among them, and "The Vpc Endpoint Id '<id>' does
        // not exist" for one well-formed ID, with no input that tells the two apart; Floci gives the first.
        String account = service.callerAccountId();
        XmlBuilder unsuccessful = new XmlBuilder();
        for (String notFound : service.deleteEachVpcEndpoint(region, endpointIds).notFound()) {
            // The ID is echoed as the request gave it, a character XML 1.0 can't carry replaced, so the response
            // stays readable after the others were deleted.
            String endpointId = XmlBuilder.cleaned(notFound);
            unsuccessful.start("item")
                    .start("error")
                    .elem("code", "InvalidVpcEndpoint.NotFound")
                    .elem("message", "user " + account + " does not own a resource " + endpointId)
                    .end("error")
                    .elem("resourceId", endpointId)
                    .end("item");
        }
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteVpcEndpointsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("unsuccessful").raw(unsuccessful.build()).end("unsuccessful")
                .end("DeleteVpcEndpointsResponse");
        return xmlResponse(xml.build());
    }


    private Response handleCreateDefaultVpc(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        Vpc vpc = service.createDefaultVpc(region);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateDefaultVpcResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("vpc").raw(vpcXml(vpc)).end("vpc")
                .end("CreateDefaultVpcResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAssociateVpcCidrBlock(MultivaluedMap<String, String> p, String region) {
        String vpcId = p.getFirst("VpcId");
        String cidrBlock = p.getFirst("CidrBlock");
        if ("true".equalsIgnoreCase(p.getFirst("AmazonProvidedIpv6CidrBlock"))) {
            VpcIpv6CidrBlockAssociation ipv6 = service.associateAmazonProvidedIpv6CidrBlock(region, vpcId);
            XmlBuilder ipv6Xml = new XmlBuilder()
                    .start("AssociateVpcCidrBlockResponse", AwsNamespaces.EC2)
                    .elem("requestId", UUID.randomUUID().toString())
                    .elem("vpcId", vpcId)
                    .start("ipv6CidrBlockAssociation")
                    .raw(vpcIpv6AssociationXml(ipv6))
                    .end("ipv6CidrBlockAssociation")
                    .end("AssociateVpcCidrBlockResponse");
            return xmlResponse(ipv6Xml.build());
        }
        VpcCidrBlockAssociation assoc = service.associateVpcCidrBlock(region, vpcId, cidrBlock);
        XmlBuilder xml = new XmlBuilder()
                .start("AssociateVpcCidrBlockResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("vpcId", vpcId)
                .start("cidrBlockAssociation")
                .elem("associationId", assoc.getAssociationId())
                .elem("cidrBlock", assoc.getCidrBlock())
                .start("cidrBlockState").elem("state", assoc.getCidrBlockState()).end("cidrBlockState")
                .end("cidrBlockAssociation")
                .end("AssociateVpcCidrBlockResponse");
        return xmlResponse(xml.build());
    }

    private String vpcIpv6AssociationXml(VpcIpv6CidrBlockAssociation assoc) {
        return new XmlBuilder()
                .elem("associationId", assoc.getAssociationId())
                .elem("ipv6CidrBlock", assoc.getIpv6CidrBlock())
                .start("ipv6CidrBlockState").elem("state", assoc.getIpv6CidrBlockState()).end("ipv6CidrBlockState")
                .elem("ipv6Pool", assoc.getIpv6Pool())
                .elem("networkBorderGroup", assoc.getNetworkBorderGroup())
                .build();
    }

    private Response handleDisassociateVpcCidrBlock(MultivaluedMap<String, String> p, String region) {
        String associationId = p.getFirst("AssociationId");
        service.disassociateVpcCidrBlock(region, associationId);
        return booleanResponse("DisassociateVpcCidrBlock");
    }

    // ─── Subnet handlers ──────────────────────────────────────────────────────

    private Response handleCreateSubnet(MultivaluedMap<String, String> p, String region) {
        String vpcId = p.getFirst("VpcId");
        String cidrBlock = p.getFirst("CidrBlock");
        String az = p.getFirst("AvailabilityZone");
        String azId = p.getFirst("AvailabilityZoneId");
        String ipv6CidrBlock = p.getFirst("Ipv6CidrBlock");
        List<Tag> tags = parseTagsForResource(p, "subnet", Set.of("subnet"));
        // A dry run needs the VPC to exist and is answered before the CIDR, zone and overlap checks.
        requireParameter(p, "VpcId");
        service.requireVpc(region, vpcId);
        checkDryRun(p);
        Subnet subnet = service.createSubnet(region, vpcId, cidrBlock, az, azId, ipv6CidrBlock);
        try {
            if (!tags.isEmpty()) {
                service.createTags(region, List.of(subnet.getSubnetId()), tags);
            }
        } catch (RuntimeException failure) {
            try {
                service.deleteSubnet(region, subnet.getSubnetId());
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
                LOG.warnv(cleanupFailure, "Failed to delete subnet {0} after tagging failed", subnet.getSubnetId());
            }
            throw failure;
        }
        XmlBuilder xml = new XmlBuilder()
                .start("CreateSubnetResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("subnet").raw(subnetXml(subnet)).end("subnet")
                .end("CreateSubnetResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeSubnets(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "SubnetId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        // A requested id that does not exist is an error, not an omission from the result. Returning
        // an empty list tells a caller the subnet is gone when the id may simply be wrong, and a
        // waiter polling for a subnet it just created cannot tell "not yet" from "never".
        //
        // The check belongs here rather than in describeSubnets because that method is shared with
        // ELB, ELBv2, DMS, ElastiCache, RDS and others, each of which reads an absent id as its own
        // error. ElbV2Service raises SubnetNotFound and DmsService raises InvalidSubnet, and both
        // are the codes those APIs are supposed to return. Raising in the service would replace
        // them with this one.
        for (String subnetId : ids) {
            service.requireSubnet(region, subnetId);
        }
        List<Subnet> subnets = service.describeSubnets(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeSubnetsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("subnetSet");
        for (Subnet s : subnets) {
            xml.start("item").raw(subnetXml(s)).end("item");
        }
        xml.end("subnetSet").end("DescribeSubnetsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteSubnet(MultivaluedMap<String, String> p, String region) {
        service.deleteSubnet(region, p.getFirst("SubnetId"), dryRun(p));
        return booleanResponse("DeleteSubnet");
    }

    private Response handleModifySubnetAttribute(MultivaluedMap<String, String> p, String region) {
        String subnetId = p.getFirst("SubnetId");
        String hostnameType = p.getFirst("PrivateDnsHostnameTypeOnLaunch");
        if (hostnameType != null) {
            service.modifySubnetAttribute(region, subnetId, "privateDnsHostnameTypeOnLaunch", hostnameType);
            return booleanResponse("ModifySubnetAttribute");
        }
        for (String attr : List.of(
                "MapPublicIpOnLaunch",
                "AssignIpv6AddressOnCreation",
                "EnableDns64",
                "MapCustomerOwnedIpOnLaunch",
                "EnableResourceNameDnsARecordOnLaunch",
                "EnableResourceNameDnsAAAARecordOnLaunch")) {
            String val = p.getFirst(attr + ".Value");
            if (val != null) {
                String camel = Character.toLowerCase(attr.charAt(0)) + attr.substring(1);
                service.modifySubnetAttribute(region, subnetId, camel, val);
                break;
            }
        }
        return booleanResponse("ModifySubnetAttribute");
    }

    // ─── Security Group handlers ───────────────────────────────────────────────

    private Response handleCreateSecurityGroup(MultivaluedMap<String, String> p, String region) {
        List<Tag> resourceTags = parseTagsForResource(p, "security-group");
        String groupName = requireParameter(p, "GroupName");
        String description = requireParameter(p, "GroupDescription");
        String vpcId = p.getFirst("VpcId");
        // A dry run needs the (default) VPC to exist and is answered before the taken-name check.
        service.requireSecurityGroupVpc(region, vpcId);
        checkDryRun(p);
        SecurityGroup sg = service.createSecurityGroup(region, groupName, description, vpcId);
        applyResourceTags(resourceTags, region, sg.getGroupId());
        XmlBuilder xml = new XmlBuilder()
                .start("CreateSecurityGroupResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("groupId", sg.getGroupId())
                .elem("return", "true")
                .end("CreateSecurityGroupResponse");
        return xmlResponse(xml.build());
    }

    private static String requireParameter(MultivaluedMap<String, String> params, String parameterName) {
        String value = params.getFirst(parameterName);
        if (value == null || value.isBlank()) {
            throw new AwsException(
                    "MissingParameter",
                    "The request must contain the parameter " + parameterName,
                    400);
        }
        return value;
    }

    private Response handleDescribeSecurityGroups(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> groupIds = getList(p, "GroupId");
        List<String> groupNames = getList(p, "GroupName");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<SecurityGroup> sgs = service.describeSecurityGroups(region, groupIds, groupNames, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeSecurityGroupsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("securityGroupInfo");
        for (SecurityGroup sg : sgs) {
            xml.start("item").raw(sgXml(sg)).end("item");
        }
        xml.end("securityGroupInfo").end("DescribeSecurityGroupsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleGetSecurityGroupsForVpc(MultivaluedMap<String, String> p, String region) {
        String vpcId = p.getFirst("VpcId");
        if (dryRun(p)) {
            // AWS looks the VPC up first, so the dry run is answered once it is found (measured in us-east-1).
            service.requireVpc(region, requiredParam(p, "VpcId"));
            throw Ec2Service.dryRunOperation();
        }
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<SecurityGroup> sgs = service.getSecurityGroupsForVpc(region, vpcId, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("GetSecurityGroupsForVpcResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("securityGroupForVpcSet");
        for (SecurityGroup sg : sgs) {
            xml.start("item")
                    .elem("groupId", sg.getGroupId())
                    .elem("groupName", sg.getGroupName())
                    .elem("description", sg.getDescription())
                    .elem("ownerId", sg.getOwnerId())
                    .elem("primaryVpcId", sg.getVpcId())
                    .raw(tagSetXml(sg.getTags()))
                    .end("item");
        }
        xml.end("securityGroupForVpcSet").end("GetSecurityGroupsForVpcResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteSecurityGroup(MultivaluedMap<String, String> p, String region) {
        String groupId = service.deleteSecurityGroup(region, p.getFirst("GroupId"), p.getFirst("GroupName"),
                dryRun(p));
        return xmlResponse(new XmlBuilder().start("DeleteSecurityGroupResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString()).elem("return", "true")
                .elem("groupId", groupId).end("DeleteSecurityGroupResponse").build());
    }

    private Response handleAuthorizeSecurityGroupIngress(MultivaluedMap<String, String> p, String region) {
        List<Tag> ruleTags = parseTagsForResource(p, "security-group-rule");
        String groupId = p.getFirst("GroupId");
        List<IpPermission> perms = parseIpPermissions(p, "IpPermissions");
        List<SecurityGroupRule> rules = service.authorizeSecurityGroupIngress(region, groupId, perms, dryRun(p));
        applySecurityGroupRuleTags(ruleTags, region, rules);
        XmlBuilder xml = new XmlBuilder()
                .start("AuthorizeSecurityGroupIngressResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("return", "true")
                .start("securityGroupRuleSet");
        for (SecurityGroupRule rule : rules) {
            xml.start("item").raw(sgRuleXml(rule)).end("item");
        }
        xml.end("securityGroupRuleSet").end("AuthorizeSecurityGroupIngressResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAuthorizeSecurityGroupEgress(MultivaluedMap<String, String> p, String region) {
        List<Tag> ruleTags = parseTagsForResource(p, "security-group-rule");
        String groupId = p.getFirst("GroupId");
        List<IpPermission> perms = parseIpPermissions(p, "IpPermissions");
        List<SecurityGroupRule> rules = service.authorizeSecurityGroupEgress(region, groupId, perms, dryRun(p));
        applySecurityGroupRuleTags(ruleTags, region, rules);
        XmlBuilder xml = new XmlBuilder()
                .start("AuthorizeSecurityGroupEgressResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("return", "true")
                .start("securityGroupRuleSet");
        for (SecurityGroupRule rule : rules) {
            xml.start("item").raw(sgRuleXml(rule)).end("item");
        }
        xml.end("securityGroupRuleSet").end("AuthorizeSecurityGroupEgressResponse");
        return xmlResponse(xml.build());
    }

    private Response handleRevokeSecurityGroupIngress(MultivaluedMap<String, String> p, String region) {
        String groupId = p.getFirst("GroupId");
        List<IpPermission> perms = parseIpPermissions(p, "IpPermissions");
        List<String> ruleIds = getList(p, "SecurityGroupRuleId");
        boolean dryRun = dryRun(p);
        // A dry run is answered once the group exists, before its rules are matched, as AWS answers one revoking a
        // rule the group doesn't have (measured).
        if (!ruleIds.isEmpty()) {
            service.revokeSecurityGroupRulesByIds(region, groupId, ruleIds, false, dryRun);
        }
        if (!perms.isEmpty() || ruleIds.isEmpty()) {
            service.revokeSecurityGroupIngress(region, groupId, perms, dryRun);
        }
        return booleanResponse("RevokeSecurityGroupIngress");
    }

    private Response handleRevokeSecurityGroupEgress(MultivaluedMap<String, String> p, String region) {
        String groupId = p.getFirst("GroupId");
        List<IpPermission> perms = parseIpPermissions(p, "IpPermissions");
        List<String> ruleIds = getList(p, "SecurityGroupRuleId");
        boolean dryRun = dryRun(p);
        // A dry run is answered before the group is looked up, as AWS answers one naming a group that doesn't exist
        // (measured).
        if (!ruleIds.isEmpty()) {
            service.revokeSecurityGroupRulesByIds(region, groupId, ruleIds, true, dryRun);
        }
        if (!perms.isEmpty() || ruleIds.isEmpty()) {
            service.revokeSecurityGroupEgress(region, groupId, perms, dryRun);
        }
        return booleanResponse("RevokeSecurityGroupEgress");
    }

    private Response handleDescribeSecurityGroupRules(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        // The AWS SDK sends the security group id as a filter with name "group-id". Rule ids can
        // arrive as the SecurityGroupRuleId.N parameter or the "security-group-rule-id" filter;
        // filters are conjunctive with parameters and with each other, so each one narrows the
        // rules the parameter names. A filter without values narrows nothing.
        List<List<String>> ruleIdFilters = Ec2Service.filterValues(filters, "security-group-rule-id");
        List<List<String>> groupIdFilters = Ec2Service.filterValues(filters, "group-id");
        List<SecurityGroupRule> named = service.describeSecurityGroupRules(
                region, List.of(), getList(p, "SecurityGroupRuleId"));
        List<SecurityGroupRule> rules = named.stream()
                .filter(rule -> Ec2Service.everyFilterContains(ruleIdFilters, rule.getSecurityGroupRuleId()))
                .filter(rule -> Ec2Service.everyFilterContains(groupIdFilters, rule.getGroupId()))
                .toList();
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeSecurityGroupRulesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("securityGroupRuleSet");
        for (SecurityGroupRule rule : rules) {
            xml.start("item").raw(sgRuleXml(rule)).end("item");
        }
        xml.end("securityGroupRuleSet").end("DescribeSecurityGroupRulesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifySecurityGroupRules(MultivaluedMap<String, String> p, String region) {
        String groupId = p.getFirst("GroupId");
        List<Map<String, String>> updates = new ArrayList<>();
        for (int i = 1; ; i++) {
            String ruleId = p.getFirst("SecurityGroupRule." + i + ".SecurityGroupRuleId");
            if (ruleId == null) break;
            Map<String, String> update = new LinkedHashMap<>();
            update.put("SecurityGroupRuleId", ruleId);
            String desc = p.getFirst("SecurityGroupRule." + i + ".SecurityGroupRule.Description");
            if (desc != null) update.put("Description", desc);
            updates.add(update);
        }
        service.modifySecurityGroupRules(region, groupId, updates, dryRun(p));
        return booleanResponse("ModifySecurityGroupRules");
    }

    private Response handleUpdateSgRuleDescriptionsIngress(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        String groupId = p.getFirst("GroupId");
        service.updateSecurityGroupRuleDescriptionsIngress(region, groupId, Collections.emptyList());
        return booleanResponse("UpdateSecurityGroupRuleDescriptionsIngress");
    }

    private Response handleUpdateSgRuleDescriptionsEgress(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        String groupId = p.getFirst("GroupId");
        service.updateSecurityGroupRuleDescriptionsEgress(region, groupId, Collections.emptyList());
        return booleanResponse("UpdateSecurityGroupRuleDescriptionsEgress");
    }

    // ─── Key Pair handlers ────────────────────────────────────────────────────

    // KeyName is required on CreateKeyPair and ImportKeyPair. Accepting its absence used to store
    // a nameless key pair, and the first nameless record broke every later CreateKeyPair (#3356).
    private static String requireKeyName(MultivaluedMap<String, String> p) {
        String keyName = p.getFirst("KeyName");
        if (keyName == null || keyName.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter KeyName", 400);
        }
        return keyName;
    }

    private Response handleCreateKeyPair(MultivaluedMap<String, String> p, String region) {
        // AWS answers DryRun before it checks the name or the key type.
        checkDryRun(p);
        String keyName = requireKeyName(p);
        List<Tag> tags = parseTagsForResource(p, "key-pair");
        KeyPair kp = service.createKeyPair(region, keyName, p.getFirst("KeyType"), p.getFirst("KeyFormat"));
        applyResourceTags(tags, region, kp.getKeyPairId());
        XmlBuilder xml = new XmlBuilder()
                .start("CreateKeyPairResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("keyName", kp.getKeyName())
                .elem("keyFingerprint", kp.getKeyFingerprint())
                .elem("keyMaterial", kp.getKeyMaterial())
                .elem("keyPairId", kp.getKeyPairId())
                .raw(tagSetXml(tags))
                .end("CreateKeyPairResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeKeyPairs(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        boolean includePublicKey = Boolean.TRUE.equals(parseOptionalBoolean(p.getFirst("IncludePublicKey"), "IncludePublicKey"));
        List<String> keyNames = getList(p, "KeyName");
        List<String> keyPairIds = getList(p, "KeyPairId");
        List<KeyPair> kps = service.describeKeyPairs(region, keyNames, keyPairIds, getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeKeyPairsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("keySet");
        for (KeyPair kp : kps) {
            xml.start("item")
                    .elem("keyPairId", kp.getKeyPairId())
                    .elem("keyType", Ec2Service.keyTypeOf(kp))
                    .elem("createTime", kp.getCreateTime() != null ? ISO_FMT.format(kp.getCreateTime()) : null)
                    .elem("keyName", kp.getKeyName())
                    .elem("keyFingerprint", kp.getKeyFingerprint());
            if (includePublicKey) {
                xml.elem("publicKey", openSshPublicKeyNamedFor(kp));
            }
            xml.raw(tagSetXml(kp.getTags())).end("item");
        }
        xml.end("keySet").end("DescribeKeyPairsResponse");
        return xmlResponse(xml.build());
    }

    /**
     * The stored public key as an OpenSSH line whose comment is the key-pair name, the form
     * DescribeKeyPairs reports for created and imported keys alike. ImportKeyPair stores one OpenSSH
     * line, but a key pair saved by an earlier version kept the material it was given, so this is
     * null unless the material is a single OpenSSH line whose blob is a whole key of the type the
     * line names: a partial blob, a line labelled with another type and material of more than one
     * line are not one key to report, and PEM, DER and RFC 4716 bodies saved that way are not
     * converted here. The line is rebuilt from the blob's type, the blob and the name rather than
     * copied, so no character of the stored text, such as a NUL that XML cannot carry, reaches the
     * response.
     */
    private static String openSshPublicKeyNamedFor(KeyPair kp) {
        String material = kp.getPublicKey();
        byte[] blob = SshPublicKeys.decodeBlob(material);
        if (!SshPublicKeys.carriesAKey(blob)) {
            return null;
        }
        String line = material.trim();
        // decodeBlob took the blob from the second field; the first has to name the same type. More
        // than one line is not taken apart: authorized_keys reads each line as a key of its own.
        String type = SshPublicKeys.keyType(blob);
        if (line.indexOf('\n') >= 0 || !type.equals(line.split("\\s+", 2)[0])) {
            return null;
        }
        // A key pair stored before KeyName was required has no name, and a name holding a control
        // character, such as a line break that would split this line in two, is no comment either.
        String name = kp.getKeyName();
        boolean nameIsAComment = name != null && !name.isBlank() && name.chars().noneMatch(Character::isISOControl);
        return type + " " + Base64.getEncoder().encodeToString(blob) + (nameIsAComment ? " " + name : "");
    }

    private Response handleDeleteKeyPair(MultivaluedMap<String, String> p, String region) {
        String keyName = p.getFirst("KeyName");
        String keyPairId = p.getFirst("KeyPairId");
        boolean noName = keyName == null || keyName.isBlank();
        boolean noId = keyPairId == null || keyPairId.isBlank();
        if (noName && noId) {
            throw new AwsException("MissingParameter", "The request must contain the parameter KeyName", 400);
        }
        checkDryRun(p);
        KeyPair deleted = service.deleteKeyPair(region, keyName, keyPairId);
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteKeyPairResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("return", "true");
        if (deleted != null) {
            xml.elem("keyPairId", deleted.getKeyPairId());
        }
        xml.end("DeleteKeyPairResponse");
        return xmlResponse(xml.build());
    }

    private Response handleImportKeyPair(MultivaluedMap<String, String> p, String region) {
        String keyName = requireKeyName(p);
        String encoded = p.getFirst("PublicKeyMaterial");
        if (encoded == null || encoded.isBlank()) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter PublicKeyMaterial", 400);
        }
        String publicKeyMaterial;
        try {
            publicKeyMaterial = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidKey.Format", "Key is not in valid OpenSSH public key format", 400);
        }
        List<Tag> tags = parseTagsForResource(p, "key-pair");
        // Material that isn't a public key is answered with DryRunOperation too, as AWS answers it (measured in
        // us-east-1).
        checkDryRun(p);
        KeyPair kp = service.importKeyPair(region, keyName, publicKeyMaterial);
        applyResourceTags(tags, region, kp.getKeyPairId());
        XmlBuilder xml = new XmlBuilder()
                .start("ImportKeyPairResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("keyName", kp.getKeyName())
                .elem("keyFingerprint", kp.getKeyFingerprint())
                .elem("keyPairId", kp.getKeyPairId())
                .raw(tagSetXml(tags))
                .end("ImportKeyPairResponse");
        return xmlResponse(xml.build());
    }

    // ─── AMI handlers ─────────────────────────────────────────────────────────

    private Response handleDescribeImages(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> imageIds = getList(p, "ImageId");
        List<String> owners = getList(p, "Owner");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<Image> images = service.describeImages(region, imageIds, owners, filters);
        // CDK's MachineImage.lookup is a synth-time context provider that queries
        // by a `name` wildcard and aborts `cdk deploy` if the response is empty.
        // When a wildcard name filter matches no seeded AMI, synthesize one that
        // satisfies it, so the lookup resolves — the exact id is a runtime detail.
        List<List<String>> nameFilters = Ec2Service.filterValues(filters, "name");
        if (images.isEmpty() && imageIds.isEmpty() && !nameFilters.isEmpty()) {
            // A filter's values are an OR, so the wildcard is whichever value carries one rather
            // than whichever comes first. Taking the first outright meant an exact value ahead of
            // a wildcard skipped synthesis and the lookup got nothing. Each name filter offers its
            // first wildcard in turn, since the image one builds may fail another.
            for (List<String> nameFilter : nameFilters) {
                String namePattern = nameFilter.stream()
                        .filter(v -> v != null && (v.contains("*") || v.contains("?")))
                        .findFirst()
                        .orElse(null);
                if (namePattern == null) {
                    continue;
                }
                Image synthesized = synthesizeLookupImage(namePattern, filters, owners);
                // Only hand it back if it satisfies everything that was asked for. Returning an
                // AMI that violates the request is worse than the empty result the lookup would
                // otherwise get, and the caller cannot tell the difference. Owner.N is carried
                // outside the filter set, so it has to be checked separately.
                if (service.imageMatchesFilters(synthesized, filters)
                        && service.imageMatchesOwners(synthesized, owners)) {
                    images = List.of(synthesized);
                    break;
                }
            }
        }
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeImagesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("imagesSet");
        for (Image img : images) {
            xml.start("item")
                    .elem("imageId", img.getImageId())
                    .elem("imageLocation", img.getOwnerId() + "/" + img.getName())
                    .elem("imageState", img.getState())
                    .elem("imageOwnerId", img.getOwnerId())
                    .elem("isPublic", String.valueOf(img.isPublic()))
                    .elem("architecture", img.getArchitecture())
                    .elem("imageType", img.getImageType())
                    .elem("name", img.getName())
                    .elem("description", img.getDescription())
                    .elem("rootDeviceType", img.getRootDeviceType())
                    .elem("rootDeviceName", img.getRootDeviceName())
                    .elem("virtualizationType", img.getVirtualizationType())
                    .elem("hypervisor", img.getHypervisor())
                    .elem("imageOwnerAlias", img.getImageOwnerAlias())
                    .elem("creationDate", img.getCreationDate())
                    .elem("sourceImageId", img.getCreationSourceImageId())
                    .elem("sourceImageRegion", img.getCreationSourceImageRegion())
                    .elem("sourceInstanceId", img.getCreationSourceInstanceId())
                    .raw(blockDeviceMappingXml(img.getBlockDeviceMappings()))
                    .raw(tagSetXml(img.getTags()))
                    .end("item");
        }
        xml.end("imagesSet").end("DescribeImagesResponse");
        return xmlResponse(xml.build());
    }

    /** The namespace of the requests this handler serves, an operation of one named {@code <namespace>:<Action>}. */
    private static final String NAMESPACE = "ec2";
    /** The botocore client EC2's API is modeled as, which its responses are written by. */
    static final String CLIENT = "ec2";
    /** Stands in for a {@code *} when turning a lookup pattern into a concrete name. */
    private static final String SYNTH_WILDCARD_TOKEN = "20260101";

    /** Stands in for a {@code ?}, which matches exactly one character. */
    private static final String SYNTH_SINGLE_CHAR_TOKEN = "0";

    /** AWS's own account for the Amazon-owned AMIs, and the default when no owner is requested. */
    private static final String AMAZON_OWNER_ID = "137112412989";

    /** The account behind the {@code aws-marketplace} owner alias. */
    private static final String AWS_MARKETPLACE_OWNER_ID = "679593333241";

    /** Canonical's account, which publishes the Ubuntu images as a verified partner under the amazon alias. */
    private static final String CANONICAL_OWNER_ID = "099720109477";

    /**
     * The owner the synthesized image should carry. {@code Owner.N} takes the aliases {@code self},
     * {@code amazon} and {@code aws-marketplace} as well as bare account ids, and an alias written
     * through verbatim produced an image owned by the literal string. AWS always reports an account
     * id in {@code imageOwnerId}, so each alias resolves to the account it names.
     */
    private String resolveSynthOwner(List<Map.Entry<String, List<String>>> filters, List<String> owners) {
        // An owner-alias filter names an account just as much as Owner.N does, so it is consulted
        // before the default. Without that, filtering on owner-alias alone produced an image
        // carrying that alias beside the default Amazon account id, contradicting itself the same
        // way an unresolved alias did in the other direction.
        List<List<String>> ownerIdFilters = Ec2Service.filterValues(filters, "owner-id");
        List<String> ownerIds = ownerIdFilters.isEmpty()
                ? (owners == null ? List.of() : owners)
                : ownerIdFilters.stream()
                        .flatMap(List::stream)
                        .filter(v -> Ec2Service.everyFilterAdmits(ownerIdFilters, v))
                        .toList();
        String requested = ownerIds.stream().findFirst()
                .orElseGet(() -> firstFilterValue(filters, "owner-alias", AMAZON_OWNER_ID));
        return switch (requested) {
            case "self" -> service.callerAccountId();
            case "amazon" -> AMAZON_OWNER_ID;
            case "aws-marketplace" -> AWS_MARKETPLACE_OWNER_ID;
            default -> requested;
        };
    }

    /**
     * The alias that belongs to a resolved owner account, or null when the account has none. AWS
     * sets imageOwnerAlias only for the public images of Amazon and its verified partners, so
     * defaulting it to amazon reported ownership contradicting the owner id whenever the scope named
     * anything else.
     */
    private static String aliasForOwner(String ownerId) {
        return switch (ownerId) {
            case AMAZON_OWNER_ID, CANONICAL_OWNER_ID -> "amazon";
            case AWS_MARKETPLACE_OWNER_ID -> "aws-marketplace";
            default -> null;
        };
    }

    /**
     * The requested value for a scalar filter, so the synthesized image satisfies it: the first
     * value without a wildcard that every filter of that name admits.
     */
    private static String firstFilterValue(List<Map.Entry<String, List<String>>> filters, String name,
                                           String fallback) {
        List<List<String>> named = Ec2Service.filterValues(filters, name);
        return named.stream()
                .flatMap(List::stream)
                .filter(v -> v != null && !v.contains("*") && !v.contains("?"))
                .filter(v -> Ec2Service.everyFilterAdmits(named, v))
                .findFirst()
                .orElse(fallback);
    }

    /**
     * Builds an AMI that satisfies a lookup's name wildcard and its owner and architecture filters.
     * The id is a hash of the pattern, so repeated lookups resolve to the same image.
     */
    private Image synthesizeLookupImage(String namePattern, List<Map.Entry<String, List<String>>> filters,
                                        List<String> owners) {
        Image img = new Image();
        // 17 hex chars after "ami-", deterministic from the pattern.
        String hash = String.format("%08x", namePattern.hashCode() & 0x7fffffff);
        String id17 = (hash + hash + hash).substring(0, 17);
        img.setImageId("ami-" + id17);
        // Substitute each wildcard rather than truncating at the first one, so an infix pattern
        // like ubuntu-*-20.04-* yields a name that still satisfies it. Truncating produced
        // "ubuntu-20260101", which does not. A ? takes exactly one character, so leaving it in
        // place would hand back a name the requesting filter no longer matches.
        img.setName(namePattern
                .replace("*", SYNTH_WILDCARD_TOKEN)
                .replace("?", SYNTH_SINGLE_CHAR_TOKEN));
        img.setState(firstFilterValue(filters, "state", "available"));
        String ownerId = resolveSynthOwner(filters, owners);
        img.setOwnerId(ownerId);
        img.setImageOwnerAlias(firstFilterValue(filters, "owner-alias", aliasForOwner(ownerId)));
        img.setPublic(true);
        img.setArchitecture(firstFilterValue(filters, "architecture", "x86_64"));
        img.setRootDeviceType(firstFilterValue(filters, "root-device-type", "ebs"));
        img.setRootDeviceName(firstFilterValue(filters, "root-device-name", "/dev/xvda"));
        img.setVirtualizationType(firstFilterValue(filters, "virtualization-type", "hvm"));
        img.setHypervisor(firstFilterValue(filters, "hypervisor", "xen"));
        img.setDescription("Synthesized AMI for MachineImage.lookup(" + namePattern + ")");
        img.setCreationDate("2026-01-01T00:00:00.000Z");
        return img;
    }

    private Response handleCreateImage(MultivaluedMap<String, String> p, String region) {
        List<Tag> imageTags = parseTagsForResource(p, "image", IMAGE_TAG_RESOURCE_TYPES);
        List<Tag> snapshotTags = parseTagsForResource(p, "snapshot", IMAGE_TAG_RESOURCE_TYPES);
        // An unknown or malformed instance is answered with DryRunOperation too, as AWS answers it (measured in
        // us-east-1).
        checkDryRun(p, "InstanceId", "Name");
        Image image = service.createImage(
                region,
                p.getFirst("InstanceId"),
                p.getFirst("Name"),
                p.getFirst("Description"),
                Boolean.parseBoolean(p.getFirst("NoReboot")));
        applyResourceTags(imageTags, region, image.getImageId());
        applyImageSnapshotTags(snapshotTags, region, image);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateImageResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("imageId", image.getImageId())
                .end("CreateImageResponse");
        return xmlResponse(xml.build());
    }

    private Response handleRegisterImage(MultivaluedMap<String, String> p, String region) {
        List<Tag> imageTags = parseTagsForResource(p, "image", Set.of("image"));
        // Parsed first: AWS refuses a volume size that isn't a number before it answers a dry run (measured in
        // us-east-1).
        List<BlockDeviceMapping> mappings = parseBlockDeviceMappings(p);
        // An unknown or malformed snapshot, or no root device at all, is answered with DryRunOperation too, as AWS
        // answers it (measured in us-east-1).
        checkDryRun(p, "Name");
        Image image = service.registerImage(
                region,
                p.getFirst("Name"),
                p.getFirst("Description"),
                p.getFirst("Architecture"),
                p.getFirst("RootDeviceName"),
                mappings);
        applyResourceTags(imageTags, region, image.getImageId());
        XmlBuilder xml = new XmlBuilder()
                .start("RegisterImageResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("imageId", image.getImageId())
                .end("RegisterImageResponse");
        return xmlResponse(xml.build());
    }

    /**
     * DeregisterImage. The documented response is requestId plus {@code return} ("Returns true if
     * the request succeeds; otherwise, it returns an error"), with deleteSnapshotResultSet present
     * only when DeleteAssociatedSnapshots was requested.
     *
     * @see <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DeregisterImage.html">DeregisterImage</a>
     */
    private Response handleDeregisterImage(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<Ec2Service.SnapshotDeletion> deletions = service.deregisterImage(
                region,
                p.getFirst("ImageId"),
                Boolean.parseBoolean(p.getFirst("DeleteAssociatedSnapshots")));
        XmlBuilder xml = new XmlBuilder()
                .start("DeregisterImageResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("return", "true");
        if (!deletions.isEmpty()) {
            xml.start("deleteSnapshotResultSet");
            for (Ec2Service.SnapshotDeletion deletion : deletions) {
                xml.start("item")
                        .elem("snapshotId", deletion.snapshotId())
                        .elem("returnCode", deletion.returnCode())
                        .end("item");
            }
            xml.end("deleteSnapshotResultSet");
        }
        xml.end("DeregisterImageResponse");
        return xmlResponse(xml.build());
    }

    /**
     * CopyImage. "The copy operation must be initiated in the destination Region", so the
     * request's own region is the destination and SourceRegion names where the source AMI lives.
     *
     * @see <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CopyImage.html">CopyImage</a>
     */
    private Response handleCopyImage(MultivaluedMap<String, String> p, String region) {
        List<Tag> imageTags = parseTagsForResource(p, "image", IMAGE_TAG_RESOURCE_TYPES);
        List<Tag> snapshotTags = parseTagsForResource(p, "snapshot", IMAGE_TAG_RESOURCE_TYPES);
        // An unknown or malformed source image, or an unknown source Region, is answered with DryRunOperation too, as
        // AWS answers it (measured in us-east-1).
        checkDryRun(p, "Name", "SourceImageId", "SourceRegion");
        Image image = service.copyImage(
                region,
                p.getFirst("SourceRegion"),
                p.getFirst("SourceImageId"),
                p.getFirst("Name"),
                p.getFirst("Description"),
                Boolean.parseBoolean(p.getFirst("CopyImageTags")),
                imageTags);
        applyResourceTags(imageTags, region, image.getImageId());
        applyImageSnapshotTags(snapshotTags, region, image);
        XmlBuilder xml = new XmlBuilder()
                .start("CopyImageResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("imageId", image.getImageId())
                .end("CopyImageResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeSnapshots(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "SnapshotId");
        List<String> owners = getList(p, "Owner", "OwnerId", "OwnerIds");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<Snapshot> snapshots = service.describeSnapshots(region, ids, owners, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeSnapshotsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("snapshotSet");
        for (Snapshot snapshot : snapshots) {
            xml.start("item").raw(snapshotXml(snapshot)).end("item");
        }
        xml.end("snapshotSet").end("DescribeSnapshotsResponse");
        return xmlResponse(xml.build());
    }

    /**
     * CreateSnapshot. The response reports {@code pending} with no progress yet, as AWS does for
     * a snapshot it has just started; DescribeSnapshots then reports it {@code completed} once the
     * volume's data is copied, at once for a snapshot that holds none.
     */
    private Response handleCreateSnapshot(MultivaluedMap<String, String> p, String region) {
        List<Tag> snapshotTags = parseTagsForResource(p, "snapshot", Set.of("snapshot"));
        Snapshot snapshot = service.createSnapshot(region, p.getFirst("VolumeId"),
                p.getFirst("Description"), snapshotTags, dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateSnapshotResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .raw(snapshotXml(snapshot, "pending", ""))
                .end("CreateSnapshotResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteSnapshot(MultivaluedMap<String, String> p, String region) {
        service.deleteSnapshot(region, p.getFirst("SnapshotId"), dryRun(p));
        return booleanResponse("DeleteSnapshot");
    }

    private Response handleCopySnapshot(MultivaluedMap<String, String> p, String region) {
        List<Tag> snapshotTags = parseTagsForResource(p, "snapshot", Set.of("snapshot"));
        boolean encrypted = Boolean.TRUE.equals(parseOptionalBoolean(p.getFirst("Encrypted"), "Encrypted"));
        Snapshot copy = service.copySnapshot(region, p.getFirst("SourceRegion"),
                p.getFirst("SourceSnapshotId"), p.getFirst("Description"), encrypted, snapshotTags,
                dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("CopySnapshotResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("snapshotId", copy.getSnapshotId())
                .raw(tagSetXml(copy.getTags()))
                .end("CopySnapshotResponse");
        return xmlResponse(xml.build());
    }

    // ─── Tag handlers ─────────────────────────────────────────────────────────

    // AWS stores a tag created without a Value as an empty string. DeleteTags is the exception:
    // there an omitted value means "any value", so it builds its Tag objects directly.
    private static Tag creationTag(String key, String value) {
        return new Tag(key, value == null ? "" : value);
    }

    private Response handleCreateTags(MultivaluedMap<String, String> p, String region) {
        List<String> resourceIds = getList(p, "ResourceId");
        List<Tag> tagList = new ArrayList<>();
        for (int i = 1; ; i++) {
            String k = p.getFirst("Tag." + i + ".Key");
            if (k == null) break;
            String v = p.getFirst("Tag." + i + ".Value");
            tagList.add(creationTag(k, v));
        }
        service.createTags(region, resourceIds, tagList, dryRun(p));
        return booleanResponse("CreateTags");
    }

    private Response handleDeleteTags(MultivaluedMap<String, String> p, String region) {
        List<String> resourceIds = getList(p, "ResourceId");
        List<Tag> tagList = new ArrayList<>();
        for (int i = 1; ; i++) {
            String k = p.getFirst("Tag." + i + ".Key");
            if (k == null) break;
            String v = p.getFirst("Tag." + i + ".Value");
            tagList.add(new Tag(k, v));
        }
        service.deleteTags(region, resourceIds, tagList, dryRun(p));
        return booleanResponse("DeleteTags");
    }

    private Response handleDescribeTags(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = optionalMaxResults(p);
        checkDryRun(p);
        PaginatedResult<Map<String, String>> result = service.describeTags(region, getFiltersList(p), maxResults,
                p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTagsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        if (result.nextToken() != null) {
            xml.elem("nextToken", result.nextToken());
        }
        xml.start("tagSet");
        for (Map<String, String> item : result.items()) {
            xml.start("item")
                    .elem("resourceId", item.get("resourceId"))
                    .elem("resourceType", item.get("resourceType"))
                    .elem("key", item.get("key"))
                    .elem("value", item.get("value"))
                    .end("item");
        }
        xml.end("tagSet").end("DescribeTagsResponse");
        return xmlResponse(xml.build());
    }

    // ─── Internet Gateway handlers ────────────────────────────────────────────

    private Response handleCreateInternetGateway(MultivaluedMap<String, String> p, String region) {
        List<Tag> resourceTags = parseTagsForResource(p, "internet-gateway");
        checkDryRun(p);
        InternetGateway igw = service.createInternetGateway(region);
        applyResourceTags(resourceTags, region, igw.getInternetGatewayId());
        XmlBuilder xml = new XmlBuilder()
                .start("CreateInternetGatewayResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("internetGateway").raw(igwXml(igw)).end("internetGateway")
                .end("CreateInternetGatewayResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeInternetGateways(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "InternetGatewayId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<InternetGateway> igws = service.describeInternetGateways(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInternetGatewaysResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("internetGatewaySet");
        for (InternetGateway igw : igws) {
            xml.start("item").raw(igwXml(igw)).end("item");
        }
        xml.end("internetGatewaySet").end("DescribeInternetGatewaysResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteInternetGateway(MultivaluedMap<String, String> p, String region) {
        service.deleteInternetGateway(region, requiredParam(p, "InternetGatewayId"), dryRun(p));
        return booleanResponse("DeleteInternetGateway");
    }

    private Response handleAttachInternetGateway(MultivaluedMap<String, String> p, String region) {
        service.attachInternetGateway(region, requiredParam(p, "InternetGatewayId"),
                requiredParam(p, "VpcId"), dryRun(p));
        return booleanResponse("AttachInternetGateway");
    }

    private Response handleDetachInternetGateway(MultivaluedMap<String, String> p, String region) {
        service.detachInternetGateway(region, requiredParam(p, "InternetGatewayId"),
                requiredParam(p, "VpcId"), dryRun(p));
        return booleanResponse("DetachInternetGateway");
    }

    // ─── Route Table handlers ─────────────────────────────────────────────────

    private Response handleCreateRouteTable(MultivaluedMap<String, String> p, String region) {
        List<Tag> resourceTags = parseTagsForResource(p, "route-table");
        String vpcId = p.getFirst("VpcId");
        RouteTable rt = service.createRouteTable(region, vpcId, dryRun(p));
        applyResourceTags(resourceTags, region, rt.getRouteTableId());
        XmlBuilder xml = new XmlBuilder()
                .start("CreateRouteTableResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("routeTable").raw(routeTableXml(rt)).end("routeTable")
                .end("CreateRouteTableResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeVpnGateways(MultivaluedMap<String, String> p) {
        checkDryRun(p);
        service.describeVpnGatewayIds(getList(p, "VpnGatewayId"), getFiltersList(p));
        return emptyDescribeResponse("DescribeVpnGateways", "vpnGatewaySet");
    }

    private Response handleDescribeRouteTables(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "RouteTableId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        checkDryRun(p);
        List<RouteTable> rts = service.describeRouteTables(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeRouteTablesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("routeTableSet");
        for (RouteTable rt : rts) {
            xml.start("item").raw(routeTableXml(rt)).end("item");
        }
        xml.end("routeTableSet").end("DescribeRouteTablesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteRouteTable(MultivaluedMap<String, String> p, String region) {
        service.deleteRouteTable(region, p.getFirst("RouteTableId"), dryRun(p));
        return booleanResponse("DeleteRouteTable");
    }

    private Response handleAssociateRouteTable(MultivaluedMap<String, String> p, String region) {
        String rtId = p.getFirst("RouteTableId");
        String subnetId = p.getFirst("SubnetId");
        RouteTableAssociation assoc = service.associateRouteTable(region, rtId, subnetId, dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("AssociateRouteTableResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("associationId", assoc.getRouteTableAssociationId())
                .start("associationState")
                .elem("state", assoc.getAssociationState())
                .end("associationState")
                .end("AssociateRouteTableResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDisassociateRouteTable(MultivaluedMap<String, String> p, String region) {
        service.disassociateRouteTable(region, p.getFirst("AssociationId"), dryRun(p));
        return booleanResponse("DisassociateRouteTable");
    }

    private Response handleCreateRoute(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        String rtId = p.getFirst("RouteTableId");
        String dest = p.getFirst("DestinationCidrBlock");
        String destIpv6 = p.getFirst("DestinationIpv6CidrBlock");
        // A prefix list is a destination in its own right per the CreateRoute reference. The
        // prefix list itself is not modelled, but the id is stored and reported so the route
        // stays addressable by DeleteRoute and ReplaceRoute.
        String destPrefixList = p.getFirst("DestinationPrefixListId");
        String gwId = p.getFirst("GatewayId");
        String natGwId = p.getFirst("NatGatewayId");
        // The gateway id is stored as sent, not checked against the egress-only gateways that
        // exist, so an IPv6 egress route is not silently rewritten into a targetless one.
        String eigwId = p.getFirst("EgressOnlyInternetGatewayId");
        String pcxId = p.getFirst("VpcPeeringConnectionId");
        String instanceId = p.getFirst("InstanceId");
        String networkInterfaceId = p.getFirst("NetworkInterfaceId");
        String transitGatewayId = p.getFirst("TransitGatewayId");
        // The egress-only gateway is a target CreateRoute holds; the others a route can't hold here are only counted,
        // a blank one too, as AWS counts a blank TransitGatewayId.
        List<String> unmodeledTargets = UNSUPPORTED_ROUTE_TARGETS.stream()
                .filter(target -> !"EgressOnlyInternetGatewayId".equals(target) && p.getFirst(target) != null)
                .toList();
        service.createRoute(region, rtId, dest, destIpv6, destPrefixList, gwId, natGwId, eigwId, pcxId,
                instanceId, networkInterfaceId, transitGatewayId, unmodeledTargets);
        return booleanResponse("CreateRoute");
    }

    private Response handleReplaceRoute(MultivaluedMap<String, String> p, String region) {
        String rtId = p.getFirst("RouteTableId");
        String dest = p.getFirst("DestinationCidrBlock");
        String destIpv6 = p.getFirst("DestinationIpv6CidrBlock");
        String destPrefixList = p.getFirst("DestinationPrefixListId");
        String gwId = p.getFirst("GatewayId");
        String natGwId = p.getFirst("NatGatewayId");
        String pcxId = p.getFirst("VpcPeeringConnectionId");
        String instanceId = p.getFirst("InstanceId");
        String networkInterfaceId = p.getFirst("NetworkInterfaceId");
        String transitGatewayId = p.getFirst("TransitGatewayId");
        List<String> unmodeledTargets = UNSUPPORTED_ROUTE_TARGETS.stream()
                .filter(target -> p.getFirst(target) != null).toList();
        service.replaceRoute(region, rtId, dest, destIpv6, destPrefixList, gwId, natGwId, pcxId,
                instanceId, networkInterfaceId, transitGatewayId, unmodeledTargets,
                Boolean.parseBoolean(p.getFirst("LocalTarget")), dryRun(p));
        return booleanResponse("ReplaceRoute");
    }

    private Response handleDeleteRoute(MultivaluedMap<String, String> p, String region) {
        String rtId = p.getFirst("RouteTableId");
        String dest = p.getFirst("DestinationCidrBlock");
        String destIpv6 = p.getFirst("DestinationIpv6CidrBlock");
        String destPrefixList = p.getFirst("DestinationPrefixListId");
        service.deleteRoute(region, rtId, dest, destIpv6, destPrefixList, dryRun(p));
        return booleanResponse("DeleteRoute");
    }

    // ─── VPC Peering Connection handlers ────────────────────────────────────────

    private Response handleCreateVpcPeeringConnection(MultivaluedMap<String, String> p, String region) {
        String vpcId = p.getFirst("VpcId");
        String peerVpcId = p.getFirst("PeerVpcId");
        String peerOwnerId = p.getFirst("PeerOwnerId");
        String peerRegion = p.getFirst("PeerRegion");
        List<Tag> pcxTags = parseTagsForResource(p, "vpc-peering-connection");
        // Whatever VPCs, owner and Region it names, unknown, malformed or the same VPC twice, as AWS answers it
        // (measured in us-east-1).
        checkDryRun(p, "VpcId");
        VpcPeeringConnection pcx = service.createVpcPeeringConnection(region, vpcId, peerVpcId, peerOwnerId,
                peerRegion, pcxTags);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateVpcPeeringConnectionResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("vpcPeeringConnection").raw(vpcPeeringConnectionXml(pcx)).end("vpcPeeringConnection")
                .end("CreateVpcPeeringConnectionResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAcceptVpcPeeringConnection(MultivaluedMap<String, String> p, String region) {
        VpcPeeringConnection pcx = service.acceptVpcPeeringConnection(region, p.getFirst("VpcPeeringConnectionId"),
                dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("AcceptVpcPeeringConnectionResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("vpcPeeringConnection").raw(vpcPeeringConnectionXml(pcx)).end("vpcPeeringConnection")
                .end("AcceptVpcPeeringConnectionResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeVpcPeeringConnections(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "VpcPeeringConnectionId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<VpcPeeringConnection> connections = service.describeVpcPeeringConnections(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeVpcPeeringConnectionsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("vpcPeeringConnectionSet");
        for (VpcPeeringConnection pcx : connections) {
            xml.start("item").raw(vpcPeeringConnectionXml(pcx)).end("item");
        }
        xml.end("vpcPeeringConnectionSet").end("DescribeVpcPeeringConnectionsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyVpcPeeringConnectionOptions(MultivaluedMap<String, String> p, String region) {
        String pcxId = p.getFirst("VpcPeeringConnectionId");
        Boolean accepterDns = parseOptionalBoolean(
                p.getFirst("AccepterPeeringConnectionOptions.AllowDnsResolutionFromRemoteVpc"),
                "AccepterPeeringConnectionOptions.AllowDnsResolutionFromRemoteVpc");
        Boolean requesterDns = parseOptionalBoolean(
                p.getFirst("RequesterPeeringConnectionOptions.AllowDnsResolutionFromRemoteVpc"),
                "RequesterPeeringConnectionOptions.AllowDnsResolutionFromRemoteVpc");
        // An unknown or malformed connection is answered with DryRunOperation too, as AWS answers it (measured in
        // us-east-1).
        checkDryRun(p, "VpcPeeringConnectionId");
        VpcPeeringConnection pcx = service.modifyVpcPeeringConnectionOptions(region, pcxId, accepterDns, requesterDns);
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyVpcPeeringConnectionOptionsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("accepterPeeringConnectionOptions")
                .elem("allowDnsResolutionFromRemoteVpc", String.valueOf(pcx.isAccepterAllowRemoteVpcDnsResolution()))
                .end("accepterPeeringConnectionOptions")
                .start("requesterPeeringConnectionOptions")
                .elem("allowDnsResolutionFromRemoteVpc", String.valueOf(pcx.isRequesterAllowRemoteVpcDnsResolution()))
                .end("requesterPeeringConnectionOptions")
                .end("ModifyVpcPeeringConnectionOptionsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteVpcPeeringConnection(MultivaluedMap<String, String> p, String region) {
        service.deleteVpcPeeringConnection(region, p.getFirst("VpcPeeringConnectionId"), dryRun(p));
        return booleanResponse("DeleteVpcPeeringConnection");
    }

    private String vpcPeeringConnectionXml(VpcPeeringConnection pcx) {
        XmlBuilder xml = new XmlBuilder()
                .elem("vpcPeeringConnectionId", pcx.getVpcPeeringConnectionId());
        xml.raw(vpcPeeringConnectionVpcInfoXml("requesterVpcInfo", pcx.getRequesterVpcInfo(),
                pcx.isRequesterAllowRemoteVpcDnsResolution()));
        xml.raw(vpcPeeringConnectionVpcInfoXml("accepterVpcInfo", pcx.getAccepterVpcInfo(),
                pcx.isAccepterAllowRemoteVpcDnsResolution()));
        if (pcx.getStatus() != null) {
            xml.start("status")
                    .elem("code", pcx.getStatus().getCode())
                    .elem("message", pcx.getStatus().getMessage())
                    .end("status");
        }
        xml.raw(tagSetXml(pcx.getTags()));
        return xml.build();
    }

    private String vpcPeeringConnectionVpcInfoXml(String elementName, VpcPeeringConnectionVpcInfo info,
            boolean allowRemoteVpcDnsResolution) {
        if (info == null) {
            return "";
        }
        XmlBuilder xml = new XmlBuilder()
                .start(elementName)
                .elem("vpcId", info.getVpcId())
                .elem("ownerId", info.getOwnerId())
                .elem("region", info.getRegion());
        if (info.getCidrBlock() != null) {
            xml.elem("cidrBlock", info.getCidrBlock());
        }
        xml.start("peeringOptions")
                .elem("allowDnsResolutionFromRemoteVpc", String.valueOf(allowRemoteVpcDnsResolution))
                .end("peeringOptions");
        xml.end(elementName);
        return xml.build();
    }

    // ─── Network ACL handlers ─────────────────────────────────────────────────

    private Response handleCreateNetworkAcl(MultivaluedMap<String, String> p, String region) {
        List<Tag> tags = parseTagsForResource(p, "network-acl");
        checkDryRun(p, "VpcId");
        NetworkAcl acl = service.createNetworkAcl(region, p.getFirst("VpcId"));
        applyResourceTags(tags, region, acl.getNetworkAclId());
        XmlBuilder xml = new XmlBuilder()
                .start("CreateNetworkAclResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("networkAcl").raw(networkAclXml(acl)).end("networkAcl")
                .end("CreateNetworkAclResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeNetworkAcls(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "NetworkAclId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        checkDryRun(p);
        List<NetworkAcl> acls = service.describeNetworkAcls(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeNetworkAclsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("networkAclSet");
        for (NetworkAcl acl : acls) {
            xml.start("item").raw(networkAclXml(acl)).end("item");
        }
        xml.end("networkAclSet").end("DescribeNetworkAclsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteNetworkAcl(MultivaluedMap<String, String> p, String region) {
        // AWS looks the network ACL up first, so the dry run is answered once it is found (measured in us-east-1).
        boolean dryRun = dryRun(p);
        service.deleteNetworkAcl(region, requiredParam(p, "NetworkAclId"), dryRun);
        return booleanResponse("DeleteNetworkAcl");
    }

    private Response handleNetworkAclEntry(MultivaluedMap<String, String> p, String region, String action) {
        // An unknown or malformed network ACL, a rule number out of range or a malformed CIDR block is answered with
        // DryRunOperation, as AWS answers it (measured in us-east-1).
        // Its numbers are parsed first, so one that isn't a number, or is blank, is refused with InvalidParameterValue
        // rather than failing the request. A missing Egress reads as false, dry run or not.
        Integer ruleNumber = intOrNull(p, "RuleNumber");
        Integer icmpType = intOrNull(p, "Icmp.Type");
        Integer icmpCode = intOrNull(p, "Icmp.Code");
        Integer from = intOrNull(p, "PortRange.From");
        Integer to = intOrNull(p, "PortRange.To");
        checkDryRun(p, "NetworkAclId", "RuleNumber", "Protocol", "RuleAction");
        requiredParam(p, "RuleNumber");
        service.createNetworkAclEntry(region,
                p.getFirst("NetworkAclId"),
                ruleNumber,
                p.getFirst("Protocol"),
                p.getFirst("RuleAction"),
                Boolean.parseBoolean(p.getFirst("Egress")),
                p.getFirst("CidrBlock"),
                p.getFirst("Ipv6CidrBlock"),
                icmpType,
                icmpCode,
                from,
                to,
                "ReplaceNetworkAclEntry".equals(action));
        return booleanResponse(action);
    }

    private Response handleDeleteNetworkAclEntry(MultivaluedMap<String, String> p, String region) {
        Integer ruleNumber = intOrNull(p, "RuleNumber");
        boolean dryRun = dryRun(p);
        requiredParam(p, "NetworkAclId");
        requiredParam(p, "RuleNumber");
        // AWS looks the network ACL up first, so the dry run is answered once it is found (measured in us-east-1).
        service.deleteNetworkAclEntry(region,
                p.getFirst("NetworkAclId"),
                ruleNumber,
                Boolean.parseBoolean(p.getFirst("Egress")),
                dryRun);
        return booleanResponse("DeleteNetworkAclEntry");
    }

    private Response handleReplaceNetworkAclAssociation(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "AssociationId", "NetworkAclId");
        NetworkAclAssociation assoc = service.replaceNetworkAclAssociation(region,
                p.getFirst("AssociationId"), p.getFirst("NetworkAclId"));
        XmlBuilder xml = new XmlBuilder()
                .start("ReplaceNetworkAclAssociationResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("newAssociationId", assoc.getNetworkAclAssociationId())
                .end("ReplaceNetworkAclAssociationResponse");
        return xmlResponse(xml.build());
    }

    // ─── NAT Gateway handlers ─────────────────────────────────────────────────

    private Response handleCreateNatGateway(MultivaluedMap<String, String> p, String region) {
        boolean regional = Ec2Service.isRegionalNatGateway(p.getFirst("AvailabilityMode"));
        List<Tag> resourceTags = parseTagsForResource(p, "natgateway");
        NatGateway natGateway = regional ? createRegionalNatGateway(p, region, resourceTags) : service.createNatGateway(
                region,
                p.getFirst("SubnetId"),
                p.getFirst("AllocationId"),
                p.getFirst("ConnectivityType"),
                p.getFirst("PrivateIpAddress"),
                getList(p, "SecondaryAllocationId"),
                getList(p, "SecondaryPrivateIpAddress"),
                p.getFirst("SecondaryPrivateIpAddressCount"),
                resourceTags,
                p.getFirst("ClientToken"),
                dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateNatGatewayResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("clientToken", p.getFirst("ClientToken"))
                .start("natGateway").raw(natGatewayXml(natGateway)).end("natGateway")
                .end("CreateNatGatewayResponse");
        return xmlResponse(xml.build());
    }

    private NatGateway createRegionalNatGateway(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        Ec2Service.requireRegionalNatGatewayRequest(p.getFirst("ConnectivityType"), p.getFirst("SubnetId"),
                p.getFirst("AllocationId"), p.getFirst("PrivateIpAddress"),
                p.getFirst("SecondaryPrivateIpAddressCount"), getList(p, "SecondaryAllocationId"),
                getList(p, "SecondaryPrivateIpAddress"));
        List<NatGatewayZoneAddress> zoneAddresses = new ArrayList<>();
        for (int i = 1; ; i++) {
            String prefix = "AvailabilityZoneAddress." + i + ".";
            if (p.keySet().stream().noneMatch(key -> key.startsWith(prefix))) {
                break;
            }
            zoneAddresses.add(new NatGatewayZoneAddress(p.getFirst(prefix + "AvailabilityZone"),
                    p.getFirst(prefix + "AvailabilityZoneId"), getList(p, prefix + "AllocationId")));
        }
        return service.createRegionalNatGateway(region, p.getFirst("VpcId"), zoneAddresses, tags,
                p.getFirst("ClientToken"), dryRun(p));
    }

    private Response handleDescribeNatGateways(MultivaluedMap<String, String> p, String region) {
        List<String> natGatewayIds = getList(p, "NatGatewayId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        checkDryRun(p);
        List<NatGateway> natGateways = service.describeNatGateways(region, natGatewayIds, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeNatGatewaysResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("natGatewaySet");
        for (NatGateway natGateway : natGateways) {
            xml.start("item").raw(natGatewayXml(natGateway)).end("item");
        }
        xml.end("natGatewaySet").end("DescribeNatGatewaysResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteNatGateway(MultivaluedMap<String, String> p, String region) {
        // An unknown gateway is answered with DryRunOperation too, as AWS answers it (measured in us-east-1).
        checkDryRun(p);
        NatGateway natGateway = service.deleteNatGateway(region, p.getFirst("NatGatewayId"));
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteNatGatewayResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("natGateway").raw(natGatewayXml(natGateway)).end("natGateway")
                .end("DeleteNatGatewayResponse");
        return xmlResponse(xml.build());
    }

    // ─── EC2 Instance Connect Endpoint handlers ───────────────────────────────

    private Response handleCreateInstanceConnectEndpoint(MultivaluedMap<String, String> p, String region) {
        String preserve = p.getFirst("PreserveClientIp");
        // The service validates the request before answering a DryRun, as AWS does.
        InstanceConnectEndpoint endpoint = service.createInstanceConnectEndpoint(region, p.getFirst("SubnetId"),
                getList(p, "SecurityGroupId"), preserve == null ? null : Boolean.parseBoolean(preserve),
                p.getFirst("IpAddressType"), parseTagsForResource(p, "instance-connect-endpoint"),
                p.getFirst("ClientToken"), dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateInstanceConnectEndpointResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instanceConnectEndpoint").raw(instanceConnectEndpointXml(endpoint)).end("instanceConnectEndpoint")
                .elem("clientToken", p.getFirst("ClientToken"))
                .end("CreateInstanceConnectEndpointResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeInstanceConnectEndpoints(MultivaluedMap<String, String> p, String region) {
        String maxResults = p.getFirst("MaxResults");
        PaginatedResult<InstanceConnectEndpoint> page = service.describeInstanceConnectEndpoints(region,
                getList(p, "InstanceConnectEndpointId"), getFiltersList(p),
                maxResults == null || maxResults.isEmpty() ? null : parseIntParam(p, "MaxResults", 0),
                p.getFirst("NextToken"));
        // After the describe, so an unknown ID, filter or NextToken fails on its own error first.
        checkDryRun(p);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInstanceConnectEndpointsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instanceConnectEndpointSet");
        for (InstanceConnectEndpoint endpoint : page.items()) {
            xml.start("item").raw(instanceConnectEndpointXml(endpoint)).end("item");
        }
        xml.end("instanceConnectEndpointSet");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        xml.end("DescribeInstanceConnectEndpointsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteInstanceConnectEndpoint(MultivaluedMap<String, String> p, String region) {
        String id = p.getFirst("InstanceConnectEndpointId");
        if (id == null || id.isBlank()) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter InstanceConnectEndpointId", 400);
        }
        service.describeInstanceConnectEndpoints(region, List.of(id), List.of());
        checkDryRun(p);
        InstanceConnectEndpoint endpoint = service.deleteInstanceConnectEndpoint(region, id);
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteInstanceConnectEndpointResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instanceConnectEndpoint").raw(instanceConnectEndpointXml(endpoint)).end("instanceConnectEndpoint")
                .end("DeleteInstanceConnectEndpointResponse");
        return xmlResponse(xml.build());
    }

    private String instanceConnectEndpointXml(InstanceConnectEndpoint endpoint) {
        XmlBuilder xml = new XmlBuilder()
                .elem("ownerId", endpoint.getOwnerId())
                .elem("instanceConnectEndpointId", endpoint.getInstanceConnectEndpointId())
                .elem("instanceConnectEndpointArn", endpoint.getInstanceConnectEndpointArn())
                .elem("state", endpoint.getState())
                .elem("stateMessage", "")
                .elem("dnsName", endpoint.getDnsName())
                .elem("fipsDnsName", endpoint.getFipsDnsName())
                .start("networkInterfaceIdSet");
        endpoint.getNetworkInterfaceIds().forEach(id -> xml.elem("item", id));
        xml.end("networkInterfaceIdSet")
                .elem("vpcId", endpoint.getVpcId())
                .elem("availabilityZone", endpoint.getAvailabilityZone())
                .elem("availabilityZoneId", endpoint.getAvailabilityZoneId())
                .elem("createdAt", endpoint.getCreatedAt() == null ? null : ISO_FMT.format(endpoint.getCreatedAt()))
                .elem("subnetId", endpoint.getSubnetId())
                .elem("preserveClientIp", endpoint.isPreserveClientIp())
                .start("securityGroupIdSet");
        endpoint.getSecurityGroupIds().forEach(id -> xml.elem("item", id));
        xml.end("securityGroupIdSet")
                .elem("ipAddressType", endpoint.getIpAddressType())
                .start("publicDnsNames")
                .start("ipv4")
                .elem("dnsName", endpoint.getDnsName())
                .elem("fipsDnsName", endpoint.getFipsDnsName())
                .end("ipv4");
        // The dualstack name pattern AWS uses is not published; this uses the ipv4 name with
        // "-dualstack" on the first label, so it stays under the single-label TLS wildcard. Only the
        // member's presence is modelled (InstanceConnectEndpointPublicDnsNames). Endpoints stored
        // before these names existed have none, and get no member.
        if (endpoint.getDualstackDnsName() != null) {
            xml.start("dualstack")
                    .elem("dnsName", endpoint.getDualstackDnsName())
                    .elem("fipsDnsName", endpoint.getDualstackFipsDnsName())
                    .end("dualstack");
        }
        xml.end("publicDnsNames");
        xml.raw(tagSetXml(endpoint.getTags()));
        return xml.build();
    }

    // ─── Capacity Reservation handlers ────────────────────────────────────────

    private Response handleCreateCapacityReservation(MultivaluedMap<String, String> p, String region) {
        List<Tag> resourceTags = parseTagsForResource(p, "capacity-reservation");
        Integer instanceCount = intOrNull(p, "InstanceCount");
        Instant endDate = instantOrNull(p, "EndDate");
        Instant startDate = instantOrNull(p, "StartDate");
        Long commitmentDuration = longOrNull(p, "CommitmentDuration");
        // An unknown instance type, a count of 0 or no Availability Zone is answered with DryRunOperation too, as
        // AWS answers it (measured in us-east-1).
        checkDryRun(p, "InstanceType", "InstancePlatform", "InstanceCount");
        CapacityReservation reservation = service.createCapacityReservation(
                region,
                p.getFirst("InstanceType"),
                p.getFirst("InstancePlatform"),
                p.getFirst("AvailabilityZone"),
                p.getFirst("AvailabilityZoneId"),
                instanceCount,
                p.getFirst("Tenancy"),
                p.getFirst("EbsOptimized") != null ? Boolean.valueOf(p.getFirst("EbsOptimized")) : null,
                p.getFirst("EphemeralStorage") != null ? Boolean.valueOf(p.getFirst("EphemeralStorage")) : null,
                p.getFirst("EndDateType"),
                endDate,
                p.getFirst("InstanceMatchCriteria"),
                p.getFirst("OutpostArn"),
                p.getFirst("PlacementGroupArn"),
                startDate, commitmentDuration,
                p.getFirst("DeliveryPreference"), p.getFirst("ClientToken"), resourceTags);
        XmlBuilder xml = new XmlBuilder()
                .start("CreateCapacityReservationResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("capacityReservation").raw(capacityReservationXml(reservation)).end("capacityReservation")
                .end("CreateCapacityReservationResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeCapacityReservations(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "CapacityReservationId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        checkDryRun(p);
        List<CapacityReservation> reservations = service.describeCapacityReservations(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeCapacityReservationsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("capacityReservationSet");
        for (CapacityReservation reservation : reservations) {
            xml.start("item").raw(capacityReservationXml(reservation)).end("item");
        }
        xml.end("capacityReservationSet").end("DescribeCapacityReservationsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleGetCapacityReservationUsage(MultivaluedMap<String, String> p, String region) {
        String id = requiredParam(p, "CapacityReservationId");
        Integer maxResults = optionalMaxResults(p);
        checkDryRun(p);
        CapacityReservation reservation = service.getCapacityReservationUsage(region, id, maxResults,
                p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("GetCapacityReservationUsageResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("capacityReservationId", reservation.getCapacityReservationId())
                .elem("instanceType", reservation.getInstanceType())
                .elem("state", reservation.getState())
                .elem("totalInstanceCount", reservation.getTotalInstanceCount())
                .elem("availableInstanceCount", reservation.getAvailableInstanceCount())
                .start("instanceUsageSet").start("item")
                .elem("accountId", reservation.getOwnerId())
                .elem("usedInstanceCount", reservation.getInstanceIds().size())
                .end("item").end("instanceUsageSet").end("GetCapacityReservationUsageResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyCapacityReservation(MultivaluedMap<String, String> p, String region) {
        service.modifyCapacityReservation(
                region,
                p.getFirst("CapacityReservationId"),
                intOrNull(p, "InstanceCount"),
                instantOrNull(p, "EndDate"),
                p.getFirst("EndDateType"),
                p.getFirst("InstanceMatchCriteria"),
                dryRun(p));
        return booleanResponse("ModifyCapacityReservation");
    }

    private Response handleCancelCapacityReservation(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "CapacityReservationId");
        service.cancelCapacityReservation(region, p.getFirst("CapacityReservationId"));
        return booleanResponse("CancelCapacityReservation");
    }

    private String capacityReservationXml(CapacityReservation reservation) {
        XmlBuilder xml = new XmlBuilder()
                .elem("capacityReservationId", reservation.getCapacityReservationId())
                .elem("ownerId", reservation.getOwnerId())
                .elem("capacityReservationArn", reservation.getCapacityReservationArn())
                .elem("availabilityZoneId", reservation.getAvailabilityZoneId())
                .elem("availabilityZone", reservation.getAvailabilityZone())
                .elem("instanceType", reservation.getInstanceType())
                .elem("instancePlatform", reservation.getInstancePlatform())
                .elem("tenancy", reservation.getTenancy())
                .elem("totalInstanceCount", reservation.getTotalInstanceCount())
                .elem("availableInstanceCount", reservation.getAvailableInstanceCount())
                .elem("ebsOptimized", reservation.isEbsOptimized())
                .elem("ephemeralStorage", reservation.isEphemeralStorage())
                .elem("state", reservation.getState())
                .elem("deliveryPreference", reservation.getDeliveryPreference())
                .elem("startDate", reservation.getStartDate() != null ? ISO_FMT.format(reservation.getStartDate()) : null)
                .elem("endDate", reservation.getEndDate() != null ? ISO_FMT.format(reservation.getEndDate()) : null)
                .elem("endDateType", reservation.getEndDateType())
                .elem("instanceMatchCriteria", reservation.getInstanceMatchCriteria())
                .elem("createDate", reservation.getCreateDate() != null ? ISO_FMT.format(reservation.getCreateDate()) : null)
                .elem("outpostArn", reservation.getOutpostArn())
                .elem("placementGroupArn", reservation.getPlacementGroupArn())
                .raw(tagSetXml(reservation.getTags()));
        if (reservation.getCommitmentDuration() != null) {
            xml.start("commitmentInfo")
                    .elem("commitmentDuration", reservation.getCommitmentDuration())
                    .elem("commitmentEndDate", ISO_FMT.format(reservation.getCommitmentEndDate()))
                    .elem("committedInstanceCount", reservation.getCommittedInstanceCount())
                    .end("commitmentInfo");
        }
        return xml.build();
    }

    // ─── Dedicated Host handlers ──────────────────────────────────────────────

    private Response handleAllocateHosts(MultivaluedMap<String, String> p, String region) {
        List<Tag> resourceTags = parseTagsForResource(p, "dedicated-host");
        List<String> assetIds = getList(p, "AssetId");
        List<Host> allocated = service.allocateHosts(
                region,
                p.getFirst("AvailabilityZone"),
                p.getFirst("InstanceType"),
                p.getFirst("InstanceFamily"),
                intOrNull(p, "Quantity"),
                p.getFirst("AutoPlacement"),
                p.getFirst("HostRecovery"),
                p.getFirst("HostMaintenance"),
                p.getFirst("OutpostArn"),
                assetIds.isEmpty() ? null : assetIds.get(0));
        XmlBuilder xml = new XmlBuilder()
                .start("AllocateHostsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("hostIdSet");
        for (Host host : allocated) {
            applyResourceTags(resourceTags, region, host.getHostId());
            xml.elem("item", host.getHostId());
        }
        xml.end("hostIdSet").end("AllocateHostsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeHosts(MultivaluedMap<String, String> p, String region) {
        List<Host> found = service.describeHosts(region, getList(p, "HostId"), getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeHostsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("hostSet");
        for (Host host : found) {
            xml.start("item").raw(hostXml(region, host)).end("item");
        }
        xml.end("hostSet").end("DescribeHostsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyHosts(MultivaluedMap<String, String> p, String region) {
        // Invalid values fail the whole call rather than landing in each host's unsuccessful item.
        service.validateHostSettings(p.getFirst("AutoPlacement"), p.getFirst("HostRecovery"),
                p.getFirst("HostMaintenance"));
        return hostBatchResponse("ModifyHosts", getList(p, "HostId"), id -> service.modifyHost(region, id,
                p.getFirst("AutoPlacement"), p.getFirst("HostRecovery"), p.getFirst("HostMaintenance"),
                p.getFirst("InstanceType"), p.getFirst("InstanceFamily")));
    }

    private Response handleReleaseHosts(MultivaluedMap<String, String> p, String region) {
        return hostBatchResponse("ReleaseHosts", getList(p, "HostId"), id -> service.releaseHost(region, id));
    }

    // ModifyHosts and ReleaseHosts answer per host: a host that cannot be changed goes to
    // unsuccessful with a Client.-prefixed code instead of failing the whole call.
    private Response hostBatchResponse(String action, List<String> hostIds,
                                       Consumer<String> perHost) {
        if (hostIds.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter HostId.", 400);
        }
        XmlBuilder successful = new XmlBuilder();
        XmlBuilder unsuccessful = new XmlBuilder();
        for (String id : hostIds) {
            try {
                perHost.accept(id);
                successful.elem("item", id);
            } catch (AwsException e) {
                unsuccessful.start("item")
                        .start("error")
                        .elem("code", "Client." + e.getErrorCode())
                        .elem("message", e.getMessage())
                        .end("error")
                        .elem("resourceId", id)
                        .end("item");
            }
        }
        XmlBuilder xml = new XmlBuilder()
                .start(action + "Response", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("successful").raw(successful.build()).end("successful")
                .start("unsuccessful").raw(unsuccessful.build()).end("unsuccessful")
                .end(action + "Response");
        return xmlResponse(xml.build());
    }

    // ponytail: hostProperties cores/sockets/totalVCpus are a fixed m5-sized host shape; derive
    // per family from the instance type catalog if a caller ever asserts on them.
    private String hostXml(String region, Host host) {
        XmlBuilder xml = new XmlBuilder()
                .elem("hostId", host.getHostId())
                .elem("ownerId", host.getOwnerId())
                .elem("availabilityZone", host.getAvailabilityZone())
                .elem("autoPlacement", host.getAutoPlacement())
                .elem("hostRecovery", host.getHostRecovery())
                .elem("hostMaintenance", host.getHostMaintenance())
                .elem("state", host.getState())
                .elem("outpostArn", host.getOutpostArn())
                .elem("assetId", host.getAssetId())
                .elem("allocationTime", host.getAllocationTime() != null ? ISO_FMT.format(host.getAllocationTime()) : null)
                .elem("releaseTime", host.getReleaseTime() != null ? ISO_FMT.format(host.getReleaseTime()) : null)
                .start("hostProperties")
                .elem("instanceFamily", host.getInstanceFamily())
                .elem("instanceType", host.getInstanceType())
                .elem("sockets", 2)
                .elem("cores", 48)
                .elem("totalVCpus", 96)
                .end("hostProperties")
                .start("instances");
        for (Instance inst : service.hostInstances(region, host.getHostId())) {
            xml.start("item")
                    .elem("instanceId", inst.getInstanceId())
                    .elem("instanceType", inst.getInstanceType())
                    .elem("ownerId", host.getOwnerId())
                    .end("item");
        }
        xml.end("instances").raw(tagSetXml(host.getTags()));
        return xml.build();
    }

    // Unlike intOrNull's silent skip of absent values, a present but unparseable timestamp is a
    // caller mistake and is rejected rather than coerced to null.
    private java.time.Instant instantOrNull(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return java.time.Instant.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new AwsException("InvalidParameterValue",
                    "The specified value for " + name + " is not valid.", 400);
        }
    }

    // ─── Elastic IP handlers ──────────────────────────────────────────────────

    private Response handleAllocateAddress(MultivaluedMap<String, String> p, String region) {
        List<Tag> resourceTags = parseTagsForResource(p, "elastic-ip");
        checkDryRun(p);
        Address addr = service.allocateAddress(region, p.getFirst("PublicIpv4Pool"), p.getFirst("NetworkBorderGroup"));
        applyResourceTags(resourceTags, region, addr.getAllocationId());
        XmlBuilder xml = new XmlBuilder()
                .start("AllocateAddressResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("publicIp", addr.getPublicIp())
                .elem("domain", addr.getDomain())
                .elem("allocationId", addr.getAllocationId())
                .elem("publicIpv4Pool", addr.getPublicIpv4Pool())
                .elem("networkBorderGroup", addr.getNetworkBorderGroup())
                .end("AllocateAddressResponse");
        return xmlResponse(xml.build());
    }

    private Response handleAssociateAddress(MultivaluedMap<String, String> p, String region) {
        String allocationId = p.getFirst("AllocationId");
        String instanceId = p.getFirst("InstanceId");
        checkDryRun(p);
        Address addr = service.associateAddress(region, allocationId, instanceId,
                p.getFirst("NetworkInterfaceId"), p.getFirst("PrivateIpAddress"));
        XmlBuilder xml = new XmlBuilder()
                .start("AssociateAddressResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("associationId", addr.getAssociationId())
                .end("AssociateAddressResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDisassociateAddress(MultivaluedMap<String, String> p, String region) {
        service.disassociateAddress(region, p.getFirst("AssociationId"), dryRun(p));
        return booleanResponse("DisassociateAddress");
    }

    private Response handleReleaseAddress(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        service.releaseAddress(region, p.getFirst("AllocationId"));
        return booleanResponse("ReleaseAddress");
    }

    private Response handleDescribeAddresses(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> allocationIds = getList(p, "AllocationId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<Address> addrs = service.describeAddresses(region, allocationIds, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeAddressesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("addressesSet");
        for (Address addr : addrs) {
            xml.start("item").raw(addressXml(addr)).end("item");
        }
        xml.end("addressesSet").end("DescribeAddressesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeAddressesAttribute(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> allocationIds = getList(p, "AllocationId");
        List<Address> addrs = service.describeAddresses(region, allocationIds, Map.of());
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeAddressesAttributeResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("addressSet");
        for (Address addr : addrs) {
            // AddressAttribute carries allocationId, publicIp and (optionally) ptrRecord.
            // Floci does not model reverse DNS, so ptrRecord is omitted (null), matching
            // real EC2 behaviour for EIPs without a configured PTR record.
            xml.start("item")
                    .elem("allocationId", addr.getAllocationId())
                    .elem("publicIp", addr.getPublicIp())
                    .end("item");
        }
        xml.end("addressSet").end("DescribeAddressesAttributeResponse");
        return xmlResponse(xml.build());
    }

    // ─── Region / AZ / Account handlers ──────────────────────────────────────

    private Response handleDescribeAvailabilityZones(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> zoneNames = getList(p, "ZoneName");
        List<String> zoneIds = getList(p, "ZoneId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);

        List<Map<String, String>> zones = service.describeAvailabilityZones(region, zoneNames, zoneIds, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeAvailabilityZonesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("availabilityZoneInfo");
        for (Map<String, String> az : zones) {
            xml.start("item")
                    .elem("zoneName", az.get("zoneName"))
                    .elem("zoneState", az.get("state"))
                    .elem("regionName", az.get("regionName"))
                    .elem("networkBorderGroup", az.get("networkBorderGroup"))
                    .elem("zoneId", az.get("zoneId"))
                    .elem("groupName", az.get("groupName"))
                    .elem("groupLongName", az.get("groupLongName"))
                    .elem("zoneType", az.get("zoneType"))
                    .elem("optInStatus", az.get("optInStatus"))
                    .start("messageSet").end("messageSet")
                    .end("item");
        }
        xml.end("availabilityZoneInfo").end("DescribeAvailabilityZonesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeRegions(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        // The partition the request is scoped to, not the region's own: a region no partition
        // publishes is served in the deployment's partition, where its ARNs are minted too.
        AwsPartition partition = AwsPartitions.byId(regionResolver.partitionForRegion(region));
        boolean allRegions = Boolean.parseBoolean(p.getFirst("AllRegions"));
        Set<String> requested = new HashSet<>(getList(p, "RegionName"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeRegionsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("regionInfo");
        for (AwsPartition.Region r : service.describeRegions(partition, allRegions || !requested.isEmpty(),
                getFiltersList(p))) {
            if (!requested.isEmpty() && !requested.contains(r.id())) {
                continue;
            }
            xml.start("item")
                    .elem("regionName", r.id())
                    .elem("regionEndpoint", partition.regionalHostname("ec2", r.id()))
                    .elem("optInStatus", service.regionOptInStatus(r))
                    .end("item");
        }
        xml.end("regionInfo").end("DescribeRegionsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeAccountAttributes(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        Map<String, String> attrs = service.describeAccountAttributes(region);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeAccountAttributesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("accountAttributeSet");
        for (Map.Entry<String, String> entry : attrs.entrySet()) {
            xml.start("item")
                    .elem("attributeName", entry.getKey())
                    .start("attributeValueSet")
                    .start("item").elem("attributeValue", entry.getValue()).end("item")
                    .end("attributeValueSet")
                    .end("item");
        }
        xml.end("accountAttributeSet").end("DescribeAccountAttributesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeInstanceTypes(MultivaluedMap<String, String> p, String region) {
        List<String> typeNames = getList(p, "InstanceType");
        checkDryRun(p);
        List<Map<String, Object>> types = service.describeInstanceTypes(typeNames, getFiltersList(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInstanceTypesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instanceTypeSet");
        for (Map<String, Object> t : types) {
            xml.start("item")
                    .elem("instanceType", (String) t.get("instanceType"))
                    .elem("currentGeneration", String.valueOf(t.get("currentGeneration")))
                    .start("vCpuInfo")
                    .elem("defaultVCpus", String.valueOf(t.get("vcpu")))
                    .end("vCpuInfo")
                    .start("memoryInfo")
                    .elem("sizeInMiB", String.valueOf(t.get("memoryMib")))
                    .end("memoryInfo")
                    .elem("instanceStorageSupported", String.valueOf(t.get("instanceStorageSupported")))
                    .elem("burstablePerformanceSupported", String.valueOf(t.get("burstablePerformanceSupported")));
            if (Boolean.TRUE.equals(t.get("instanceStorageSupported"))) {
                xml.start("instanceStorageInfo")
                        .elem("totalSizeInGB", String.valueOf(t.get("localStorageGiB")))
                        .elem("nvmeSupport", (String) t.get("instanceStoreNvmeSupport"));
                List<CatalogDisk> disks = (List<CatalogDisk>) t.get("disks");
                if (!disks.isEmpty()) {
                    xml.start("disks");
                    for (CatalogDisk disk : disks) {
                        xml.start("item").elem("count", disk.count()).elem("sizeInGB", disk.sizeInGB())
                                .elem("type", disk.type()).end("item");
                    }
                    xml.end("disks");
                }
                xml.end("instanceStorageInfo");
            }
            xml.start("processorInfo")
                    .elem("manufacturer", (String) t.get("processorManufacturer"))
                    .start("supportedArchitectures");
            for (String arch : (List<String>) t.get("supportedArchitectures")) {
                xml.elem("item", arch);
            }
            xml.end("supportedArchitectures").end("processorInfo")
                    .start("supportedUsageClasses");
            for (String usageClass : (List<String>) t.get("supportedUsageClasses")) {
                xml.elem("item", usageClass);
            }
            xml.end("supportedUsageClasses");
            Map<String, Object> networkInfo = (Map<String, Object>) t.get("networkInfo");
            xml.start("networkInfo")
                    .elem("encryptionInTransitSupported",
                            String.valueOf(networkInfo.get("encryptionInTransitSupported")))
                    .elem("defaultNetworkCardIndex", (Integer) networkInfo.get("defaultNetworkCardIndex"))
                    .elem("ipv4AddressesPerInterface", (Integer) networkInfo.get("ipv4AddressesPerInterface"))
                    .elem("maximumNetworkCards", (Integer) networkInfo.get("maximumNetworkCards"))
                    .elem("maximumNetworkInterfaces", (Integer) networkInfo.get("maximumNetworkInterfaces"))
                    .start("networkCards");
            for (Map<String, Object> card : (List<Map<String, Object>>) networkInfo.get("networkCards")) {
                xml.start("item")
                        .elem("networkCardIndex", (Integer) card.get("networkCardIndex"))
                        .elem("maximumNetworkInterfaces", (Integer) card.get("maximumNetworkInterfaces"))
                        .end("item");
            }
            xml.end("networkCards")
                    .end("networkInfo")
                    .end("item");
        }
        xml.end("instanceTypeSet").end("DescribeInstanceTypesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeInstanceTypeOfferings(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = p.getFirst("MaxResults") == null ? null : parseIntParam(p, "MaxResults", 0);
        checkDryRun(p);
        List<String> typeNames = getList(p, "InstanceType");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        PaginatedResult<Map<String, String>> result = service.describeInstanceTypeOfferings(
                region, typeNames, p.getFirst("LocationType"), filters, maxResults, p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInstanceTypeOfferingsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("instanceTypeOfferingSet");
        for (Map<String, String> offering : result.items()) {
            xml.start("item")
                    .elem("instanceType", offering.get("instanceType"))
                    .elem("locationType", offering.get("locationType"))
                    .elem("location", offering.get("location"))
                    .end("item");
        }
        xml.end("instanceTypeOfferingSet");
        if (result.nextToken() != null) {
            xml.elem("nextToken", result.nextToken());
        }
        xml.end("DescribeInstanceTypeOfferingsResponse");
        return xmlResponse(xml.build());
    }

    // ─── Launch Template handlers ─────────────────────────────────────────────

    private Response handleCreateLaunchTemplate(MultivaluedMap<String, String> p, String region) {
        List<Tag> templateTags = parseTagsForResource(p, "launch-template");
        // A member that isn't a number is refused first; an unknown image or instance type, data the real call
        // refuses, or a name it refuses, is answered with DryRunOperation, as AWS answers it (measured in us-east-1).
        LaunchTemplateData data = parseLaunchTemplateData(p);
        checkDryRun(p, "LaunchTemplateName");
        LaunchTemplate launchTemplate = service.createLaunchTemplate(
                region,
                p.getFirst("LaunchTemplateName"),
                data,
                templateTags,
                p.getFirst("VersionDescription"));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateLaunchTemplateResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("launchTemplate").raw(launchTemplateXml(launchTemplate)).end("launchTemplate")
                .end("CreateLaunchTemplateResponse");
        return xmlResponse(xml.build());
    }

    private Response handleCreateLaunchTemplateVersion(MultivaluedMap<String, String> p, String region) {
        LaunchTemplate launchTemplate = service.createLaunchTemplateVersion(
                region,
                p.getFirst("LaunchTemplateId"),
                p.getFirst("LaunchTemplateName"),
                p.getFirst("SourceVersion"),
                parseLaunchTemplateData(p),
                p.getFirst("VersionDescription"),
                dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateLaunchTemplateVersionResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("launchTemplateVersion").raw(launchTemplateVersionXml(launchTemplate)).end("launchTemplateVersion")
                .end("CreateLaunchTemplateVersionResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeLaunchTemplates(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "LaunchTemplateId");
        List<String> names = getList(p, "LaunchTemplateName");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<LaunchTemplate> launchTemplates = service.describeLaunchTemplates(region, ids, names, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeLaunchTemplatesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("launchTemplates");
        for (LaunchTemplate launchTemplate : launchTemplates) {
            xml.start("item").raw(launchTemplateXml(launchTemplate)).end("item");
        }
        xml.end("launchTemplates").end("DescribeLaunchTemplatesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeLaunchTemplateVersions(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        String id = p.getFirst("LaunchTemplateId");
        String name = p.getFirst("LaunchTemplateName");
        List<String> versions = getList(p, "LaunchTemplateVersion");
        if (versions.isEmpty()) {
            versions = getList(p, "Versions");
        }
        List<LaunchTemplate> launchTemplates = service.describeLaunchTemplateVersions(
                region,
                id,
                name,
                versions, p.getFirst("MinVersion"), p.getFirst("MaxVersion"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeLaunchTemplateVersionsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("launchTemplateVersionSet");
        for (LaunchTemplate launchTemplate : launchTemplates) {
            xml.start("item").raw(launchTemplateVersionXml(launchTemplate)).end("item");
        }
        xml.end("launchTemplateVersionSet").end("DescribeLaunchTemplateVersionsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleModifyLaunchTemplate(MultivaluedMap<String, String> p, String region) {
        LaunchTemplate launchTemplate = service.modifyLaunchTemplate(
                region,
                p.getFirst("LaunchTemplateId"),
                p.getFirst("LaunchTemplateName"),
                firstPresent(p, "SetDefaultVersion", "DefaultVersion"),
                dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyLaunchTemplateResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("launchTemplate").raw(launchTemplateXml(launchTemplate)).end("launchTemplate")
                .end("ModifyLaunchTemplateResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteLaunchTemplate(MultivaluedMap<String, String> p, String region) {
        LaunchTemplate launchTemplate = service.deleteLaunchTemplate(
                region, p.getFirst("LaunchTemplateId"), p.getFirst("LaunchTemplateName"), dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("DeleteLaunchTemplateResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("launchTemplate").raw(launchTemplateXml(launchTemplate)).end("launchTemplate")
                .end("DeleteLaunchTemplateResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteLaunchTemplateVersions(MultivaluedMap<String, String> p, String region) {
        List<Ec2Service.LaunchTemplateVersionDeletion> results = service.deleteLaunchTemplateVersions(
                region, p.getFirst("LaunchTemplateId"), p.getFirst("LaunchTemplateName"),
                getList(p, "LaunchTemplateVersion"), dryRun(p));
        XmlBuilder xml = new XmlBuilder().start("DeleteLaunchTemplateVersionsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
        for (boolean success : List.of(true, false)) {
            String set = success ? "successfullyDeletedLaunchTemplateVersionSet"
                    : "unsuccessfullyDeletedLaunchTemplateVersionSet";
            xml.start(set);
            for (Ec2Service.LaunchTemplateVersionDeletion result : results) {
                if ((result.errorCode() == null) != success) {
                    continue;
                }
                xml.start("item").elem("launchTemplateId", result.launchTemplateId())
                        .elem("launchTemplateName", result.launchTemplateName())
                        .elem("versionNumber", Integer.toString(result.versionNumber()));
                if (!success) {
                    xml.start("responseError").elem("code", result.errorCode())
                            .elem("message", result.errorMessage()).end("responseError");
                }
                xml.end("item");
            }
            xml.end(set);
        }
        return xmlResponse(xml.end("DeleteLaunchTemplateVersionsResponse").build());
    }

    // ─── Network Interface handlers ───────────────────────────────────────────

    private Response handleDescribeNetworkInterfaces(MultivaluedMap<String, String> p, String region) {
        int maxResults = parseIntParam(p, "MaxResults", 0);
        checkDryRun(p);
        List<String> ids = getList(p, "NetworkInterfaceId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);

        String nextToken = p.getFirst("NextToken");

        NetworkInterfaceListResult result = service.describeNetworkInterfaces(region, ids, filters, maxResults, nextToken);
        List<NetworkInterface> nis = result.networkInterfaces();

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeNetworkInterfacesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("networkInterfaceSet");
        for (NetworkInterface ni : nis) {
            xml.start("item").raw(networkInterfaceXml(ni)).end("item");
        }
        xml.end("networkInterfaceSet");
        if (result.nextToken() != null) {
            xml.elem("nextToken", result.nextToken());
        }
        xml.end("DescribeNetworkInterfacesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeNetworkInterfaceAttribute(MultivaluedMap<String, String> p, String region) {
        String id = requireNetworkInterfaceId(p);
        String attribute = requiredParam(p, "Attribute");
        checkDryRun(p);
        NetworkInterface ni = service.networkInterfaceForAttribute(region, id);
        XmlBuilder xml = startResponse("DescribeNetworkInterfaceAttribute").elem("networkInterfaceId", id);
        switch (attribute) {
            case "attachment" -> appendNetworkInterfaceAttachment(xml, ni.getAttachment());
            case "description" -> xml.start("description").elem("value", ni.getDescription()).end("description");
            case "groupSet" -> appendGroupSet(xml, ni.getGroups());
            case "sourceDestCheck" -> xml.start("sourceDestCheck")
                    .elem("value", String.valueOf(ni.isSourceDestCheck())).end("sourceDestCheck");
            case "associatePublicIpAddress" -> xml.elem("associatePublicIpAddress",
                    String.valueOf(service.interfaceLaunchAssignsPublicIp(region, ni.getAttachment())));
            default -> throw new AwsException("InvalidParameterValue",
                    "Invalid network interface attribute: " + attribute, 400);
        }
        return endResponse(xml, "DescribeNetworkInterfaceAttribute");
    }

    /** Shared field emission for a {@code networkInterface} item, used by Describe and Create. */
    private String networkInterfaceXml(NetworkInterface ni) {
        XmlBuilder xml = new XmlBuilder()
                .elem("networkInterfaceId", ni.getNetworkInterfaceId())
                .elem("subnetId", ni.getSubnetId())
                .elem("vpcId", ni.getVpcId())
                .elem("availabilityZone", ni.getAvailabilityZone())
                .elem("description", ni.getDescription())
                .elem("ownerId", ni.getOwnerId())
                // AWS emits requesterManaged on every interface, false included -- see the
                // DescribeNetworkInterfaces sample response -- and requesterId only where
                // there is a requester. floci leaves requesterId unset; see the field's javadoc.
                .elem("requesterId", ni.getRequesterId())
                .elem("requesterManaged", ni.isRequesterManaged())
                .elem("status", ni.getStatus())
                .elem("interfaceType", ni.getInterfaceType())
                .elem("macAddress", ni.getMacAddress())
                .elem("privateIpAddress", ni.getPrivateIpAddress())
                .elem("privateDnsName", ni.getPrivateDnsName())
                .elem("sourceDestCheck", String.valueOf(ni.isSourceDestCheck()));
        appendGroupSet(xml, ni.getGroups());
        xml.raw(tagSetXml(ni.getTagSet()));
        ni.getPrivateIpAddresses().stream()
                .filter(ip -> ip.isPrimary() && ip.getAssociation() != null)
                .findFirst()
                .ifPresent(ip -> xml.raw(networkInterfaceAssociationXml(ip.getAssociation())));
        appendNetworkInterfaceAttachment(xml, ni.getAttachment());
        if (!ni.getPrivateIpAddresses().isEmpty()) {
            xml.start("privateIpAddressesSet");
            for (NetworkInterfacePrivateIpAddress ip : ni.getPrivateIpAddresses()) {
                xml.start("item")
                        .elem("privateIpAddress", ip.getPrivateIpAddress())
                        .elem("privateDnsName", ip.getPrivateDnsName())
                        .elem("primary", String.valueOf(ip.isPrimary()));
                if (ip.getAssociation() != null) {
                    xml.raw(networkInterfaceAssociationXml(ip.getAssociation()));
                }
                xml.end("item");
            }
            xml.end("privateIpAddressesSet");
        }
        if (ni.getIpv6Addresses() != null && !ni.getIpv6Addresses().isEmpty()) {
            xml.elem("ipv6Address", ni.getIpv6Addresses().getFirst());
        }
        xml.raw(ipv6AddressesSetXml(ni.getIpv6Addresses()));
        xml.raw(ipv4PrefixSetXml(ni.getIpv4Prefixes()));
        return xml.build();
    }

    /** An interface's {@code ipv6AddressesSet}, left out when it holds no IPv6 address. */
    private static String ipv6AddressesSetXml(List<String> addresses) {
        if (addresses == null || addresses.isEmpty()) {
            return "";
        }
        XmlBuilder xml = new XmlBuilder().start("ipv6AddressesSet");
        for (String address : addresses) {
            xml.start("item").elem("ipv6Address", address).elem("isPrimaryIpv6", "false").end("item");
        }
        return xml.end("ipv6AddressesSet").build();
    }

    /** The IPv4 prefixes delegated to an interface, as {@code ipv4PrefixSet}; nothing for an interface with none. */
    private static String ipv4PrefixSetXml(List<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) {
            return "";
        }
        XmlBuilder xml = new XmlBuilder().start("ipv4PrefixSet");
        for (String prefix : prefixes) {
            xml.start("item").elem("ipv4Prefix", prefix).end("item");
        }
        return xml.end("ipv4PrefixSet").build();
    }

    private static void appendGroupSet(XmlBuilder xml, List<GroupIdentifier> groups) {
        xml.start("groupSet");
        for (GroupIdentifier group : groups) {
            xml.start("item").elem("groupId", group.getGroupId()).elem("groupName", group.getGroupName()).end("item");
        }
        xml.end("groupSet");
    }

    private static void appendNetworkInterfaceAttachment(XmlBuilder xml, NetworkInterfaceAttachment attachment) {
        if (attachment != null) {
            xml.start("attachment")
                    .elem("attachmentId", attachment.getAttachmentId())
                    .elem("deviceIndex", String.valueOf(attachment.getDeviceIndex()))
                    .elem("status", attachment.getStatus())
                    .elem("attachTime", attachment.getAttachTime())
                    .elem("deleteOnTermination", String.valueOf(attachment.isDeleteOnTermination()))
                    .elem("instanceId", attachment.getInstanceId())
                    .elem("instanceOwnerId", attachment.getInstanceOwnerId())
                    .end("attachment");
        }
    }

    private static String networkInterfaceAssociationXml(NetworkInterfaceAssociation association) {
        return new XmlBuilder().start("association")
                .elem("publicIp", association.getPublicIp())
                .elem("allocationId", association.getAllocationId())
                .elem("associationId", association.getAssociationId())
                .elem("ipOwnerId", association.getIpOwnerId())
                .end("association").build();
    }

    private Response handleCreateNetworkInterface(MultivaluedMap<String, String> p, String region) {
        String subnetId = p.getFirst("SubnetId");
        String description = p.getFirst("Description");
        String privateIpAddress = p.getFirst("PrivateIpAddress");
        List<String> privateIpAddresses = new ArrayList<>();
        String primaryFromList = null;
        for (int i = 1; ; i++) {
            String entry = "PrivateIpAddresses." + i;
            String addr = p.getFirst(entry + ".PrivateIpAddress");
            if (addr == null) {
                break;
            }
            if (Boolean.parseBoolean(p.getFirst(entry + ".Primary"))) {
                if (primaryFromList != null) {
                    throw new AwsException("InvalidParameterValue",
                            "Only one private IP address can be designated as primary", 400);
                }
                primaryFromList = addr;
            } else {
                privateIpAddresses.add(addr);
            }
        }
        // AWS: "If you specify an IP address, you cannot indicate any IP addresses specified in
        // privateIpAddresses as primary (only one IP address can be designated as primary)."
        if (primaryFromList != null) {
            if (privateIpAddress != null && !privateIpAddress.isBlank()) {
                throw new AwsException("InvalidParameterCombination",
                        "PrivateIpAddress cannot be combined with a PrivateIpAddresses entry marked Primary", 400);
            }
            privateIpAddress = primaryFromList;
        }
        List<String> securityGroupIds = getList(p, "SecurityGroupId");
        if (securityGroupIds.isEmpty()) {
            securityGroupIds = getList(p, "Groups.SecurityGroupId");
        }
        List<Tag> tagList = parseTagsForResource(p, "network-interface");
        List<String> ipv6Addresses = new ArrayList<>();
        for (int i = 1; p.getFirst("Ipv6Addresses." + i + ".Ipv6Address") != null; i++) {
            ipv6Addresses.add(p.getFirst("Ipv6Addresses." + i + ".Ipv6Address"));
        }
        Integer ipv6AddressCount = parseOptionalInt(p.getFirst("Ipv6AddressCount"));
        String ipv6Source = !ipv6Addresses.isEmpty() ? "Ipv6Addresses"
                : p.getFirst("Ipv6Prefix.1.Ipv6Prefix") != null ? "Ipv6Prefix"
                : p.getFirst("Ipv6PrefixCount") != null ? "Ipv6PrefixCount" : null;
        Ec2Service.requireIpv6Source(ipv6Source, ipv6AddressCount);
        checkDryRun(p, "SubnetId");

        NetworkInterface ni = service.createNetworkInterface(region, subnetId, description,
                privateIpAddress, privateIpAddresses, ipv6Addresses, ipv6AddressCount, securityGroupIds, tagList,
                intParam(p, "SecondaryPrivateIpAddressCount"));

        XmlBuilder xml = new XmlBuilder()
                .start("CreateNetworkInterfaceResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("networkInterface").raw(networkInterfaceXml(ni)).end("networkInterface")
                .end("CreateNetworkInterfaceResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDeleteNetworkInterface(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "NetworkInterfaceId");
        service.deleteNetworkInterface(region, p.getFirst("NetworkInterfaceId"));
        return booleanResponse("DeleteNetworkInterface");
    }

    private Response handleAttachNetworkInterface(MultivaluedMap<String, String> p, String region) {
        String networkInterfaceId = p.getFirst("NetworkInterfaceId");
        String instanceId = p.getFirst("InstanceId");
        int deviceIndex = parseIntParam(p, "DeviceIndex", 0);
        checkDryRun(p, "NetworkInterfaceId", "InstanceId", "DeviceIndex");
        NetworkInterfaceAttachment attachment =
                service.attachNetworkInterface(region, networkInterfaceId, instanceId, deviceIndex);
        XmlBuilder xml = new XmlBuilder()
                .start("AttachNetworkInterfaceResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("attachmentId", attachment.getAttachmentId())
                .end("AttachNetworkInterfaceResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDetachNetworkInterface(MultivaluedMap<String, String> p, String region) {
        String attachmentId = p.getFirst("AttachmentId");
        boolean force = "true".equalsIgnoreCase(p.getFirst("Force"));
        checkDryRun(p, "AttachmentId");
        service.detachNetworkInterface(region, attachmentId, force);
        return booleanResponse("DetachNetworkInterface");
    }

    private Response handleAssignIpv6Addresses(MultivaluedMap<String, String> p, String region) {
        String networkInterfaceId = requireNetworkInterfaceId(p);
        refuseUnappliedMembers(p, "AssignIpv6Addresses", List.of("Ipv6Prefix", "Ipv6PrefixCount"));
        // botocore's Ipv6Addresses member carries the locationName ipv6Addresses, which the EC2 protocol
        // capitalizes into the query name the SDKs and the CLI send: Ipv6Addresses.N.
        List<String> assigned = service.assignIpv6Addresses(region, networkInterfaceId,
                getList(p, "Ipv6Addresses"), parseOptionalInt(p.getFirst("Ipv6AddressCount")));
        return ipv6AddressesResponse("AssignIpv6Addresses", "assignedIpv6Addresses", networkInterfaceId, assigned);
    }

    private Response handleUnassignIpv6Addresses(MultivaluedMap<String, String> p, String region) {
        String networkInterfaceId = requireNetworkInterfaceId(p);
        refuseUnappliedMembers(p, "UnassignIpv6Addresses", List.of("Ipv6Prefix"));
        List<String> unassigned = service.unassignIpv6Addresses(region, networkInterfaceId,
                getList(p, "Ipv6Addresses"));
        return ipv6AddressesResponse("UnassignIpv6Addresses", "unassignedIpv6Addresses", networkInterfaceId,
                unassigned);
    }

    private static String requireNetworkInterfaceId(MultivaluedMap<String, String> p) {
        String networkInterfaceId = p.getFirst("NetworkInterfaceId");
        if (networkInterfaceId == null || networkInterfaceId.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter NetworkInterfaceId",
                    400);
        }
        return networkInterfaceId;
    }

    /**
     * Refuses a call naming a member Floci does not apply (prefix delegation among them), as ReplaceRoute refuses a
     * target it cannot store, rather than answering as though it had been applied. {@code members} are query-name
     * prefixes.
     */
    private static void refuseUnappliedMembers(MultivaluedMap<String, String> p, String action, List<String> members) {
        for (String member : members) {
            if (p.keySet().stream().anyMatch(name -> name.equals(member) || name.startsWith(member + "."))) {
                throw new AwsException("UnsupportedOperation", action + " with " + member + " is not supported.",
                        400);
            }
        }
    }

    private Response ipv6AddressesResponse(String action, String listName, String networkInterfaceId,
                                           List<String> addresses) {
        XmlBuilder xml = new XmlBuilder()
                .start(action + "Response", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("networkInterfaceId", networkInterfaceId)
                .start(listName);
        for (String address : addresses) {
            xml.elem("item", address);
        }
        xml.end(listName).end(action + "Response");
        return xmlResponse(xml.build());
    }

    private Response handleModifyNetworkInterfaceAttribute(MultivaluedMap<String, String> p, String region) {
        String networkInterfaceId = requireNetworkInterfaceId(p);
        refuseUnappliedMembers(p, "ModifyNetworkInterfaceAttribute", UNAPPLIED_INTERFACE_ATTRIBUTES);
        // The SDKs and the CLI send the group list as SecurityGroupId.N: botocore's Groups member carries that
        // locationName, and the EC2 protocol serializes a list by it.
        Ec2Service.NetworkInterfaceAttributeChange change = new Ec2Service.NetworkInterfaceAttributeChange(
                getList(p, "SecurityGroupId"),
                p.getFirst("Description.Value"),
                parseOptionalBoolean(p.getFirst("SourceDestCheck.Value"), "SourceDestCheck"),
                p.getFirst("Attachment.AttachmentId"),
                parseOptionalBoolean(p.getFirst("Attachment.DeleteOnTermination"), "Attachment.DeleteOnTermination"));
        service.modifyNetworkInterfaceAttribute(region, networkInterfaceId, change, dryRun(p));
        return booleanResponse("ModifyNetworkInterfaceAttribute");
    }

    private Response handleCreateNetworkInterfacePermission(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        NetworkInterfacePermission permission = service.createNetworkInterfacePermission(region,
                p.getFirst("NetworkInterfaceId"), p.getFirst("AwsAccountId"), p.getFirst("AwsService"),
                p.getFirst("Permission"));
        XmlBuilder xml = startResponse("CreateNetworkInterfacePermission")
                .start("interfacePermission").raw(networkInterfacePermissionXml(permission)).end("interfacePermission");
        return endResponse(xml, "CreateNetworkInterfacePermission");
    }

    private Response handleDescribeNetworkInterfacePermissions(MultivaluedMap<String, String> p, String region) {
        Ec2Service.NetworkInterfacePermissionPage page = service.describeNetworkInterfacePermissions(region,
                getList(p, "NetworkInterfacePermissionId"), getFiltersList(p),
                parseOptionalInt(p.getFirst("MaxResults")), p.getFirst("NextToken"));
        XmlBuilder xml = startResponse("DescribeNetworkInterfacePermissions").start("networkInterfacePermissions");
        for (NetworkInterfacePermission permission : page.permissions()) {
            xml.start("item").raw(networkInterfacePermissionXml(permission)).end("item");
        }
        xml.end("networkInterfacePermissions");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        return endResponse(xml, "DescribeNetworkInterfacePermissions");
    }

    private static String networkInterfacePermissionXml(NetworkInterfacePermission permission) {
        return new XmlBuilder()
                .elem("networkInterfacePermissionId", permission.getNetworkInterfacePermissionId())
                .elem("networkInterfaceId", permission.getNetworkInterfaceId())
                .elem("awsAccountId", permission.getAwsAccountId())
                .elem("permission", permission.getPermission())
                .start("permissionState").elem("state", permission.getState()).end("permissionState")
                .build();
    }

    // ─── XML fragment builders ────────────────────────────────────────────────

    /**
     * An instance's {@code operator}, as AWS writes it for every instance: the service that manages a managed one,
     * and {@code managed} and {@code hiddenByDefault} both {@code false}, with no principal, for one the account
     * manages itself (measured on AWS, in DescribeInstances and on a DescribeInstanceStatus item alike).
     */
    private static void operatorXml(XmlBuilder xml, Instance inst) {
        xml.start("operator");
        if (inst.getOperator() == null) {
            xml.elem("managed", "false").elem("hiddenByDefault", "false");
        } else {
            xml.elem("managed", String.valueOf(inst.getOperator().isManaged()))
                    .elem("principal", inst.getOperator().getPrincipal())
                    .elem("hiddenByDefault", String.valueOf(inst.getOperator().isHiddenByDefault()));
        }
        xml.end("operator");
    }

    private String instanceXml(Instance inst, Map<String, String> capacityAssociations,
                               Map<String, List<VolumeAttachment>> volumeAttachments,
                               Ec2Service.ElasticAddresses elasticAddresses) {
        XmlBuilder xml = new XmlBuilder()
                .elem("instanceId", inst.getInstanceId())
                .elem("imageId", inst.getImageId())
                .start("instanceState")
                .elem("code", inst.getState() != null ? String.valueOf(inst.getState().getCode()) : "16")
                .elem("name", inst.getState() != null ? inst.getState().getName() : "running")
                .end("instanceState")
                .elem("privateDnsName", inst.getPrivateDnsName())
                .elem("dnsName", inst.getPublicDnsName())
                .elem("reason", Objects.requireNonNullElse(inst.getStateTransitionReason(), ""))
                .elem("keyName", inst.getKeyName())
                .elem("amiLaunchIndex", String.valueOf(inst.getAmiLaunchIndex()))
                .elem("instanceType", inst.getInstanceType())
                .elem("launchTime", inst.getLaunchTime() != null ? ISO_FMT.format(inst.getLaunchTime()) : "");

        if (inst.isSpot()) {
            xml.elem("instanceLifecycle", "spot");
        }
        operatorXml(xml, inst);

        if (inst.getPlacement() != null) {
            xml.start("placement")
                    .elem("availabilityZone", inst.getPlacement().getAvailabilityZone())
                    .elem("availabilityZoneId", inst.getPlacement().getAvailabilityZoneId())
                    .elem("tenancy", inst.getPlacement().getTenancy())
                    .elem("hostId", inst.getPlacement().getHostId())
                    .end("placement");
        }

        xml.start("monitoring").elem("state", inst.getMonitoring()).end("monitoring")
                .elem("subnetId", inst.getSubnetId())
                .elem("vpcId", inst.getVpcId())
                .elem("privateIpAddress", inst.getPrivateIpAddress())
                .elem("ipAddress", inst.getPublicIpAddress())
                .elem("sourceDestCheck", String.valueOf(inst.isSourceDestCheck()))
                .start("groupSet");
        for (GroupIdentifier gi : inst.getSecurityGroups()) {
            xml.start("item")
                    .elem("groupId", gi.getGroupId())
                    .elem("groupName", gi.getGroupName())
                    .end("item");
        }
        xml.end("groupSet")
                .elem("architecture", inst.getArchitecture())
                .elem("platformDetails", service.platformDetailsForInstance(inst))
                .elem("rootDeviceType", inst.getRootDeviceType())
                .elem("rootDeviceName", inst.getRootDeviceName())
                .elem("virtualizationType", inst.getVirtualizationType())
                .elem("hypervisor", inst.getHypervisor())
                .elem("ebsOptimized", String.valueOf(inst.isEbsOptimized()))
                .elem("enaSupport", String.valueOf(inst.isEnaSupport()))
                .start("networkInterfaceSet");
        for (InstanceNetworkInterface eni : inst.getNetworkInterfaces()) {
            xml.start("item")
                    .elem("networkInterfaceId", eni.getNetworkInterfaceId())
                    .elem("subnetId", eni.getSubnetId())
                    .elem("vpcId", eni.getVpcId())
                    .elem("description", eni.getDescription())
                    .elem("ownerId", eni.getOwnerId())
                    .elem("status", eni.getStatus())
                    .elem("macAddress", eni.getMacAddress())
                    .elem("privateIpAddress", eni.getPrivateIpAddress())
                    .elem("privateDnsName", eni.getPrivateDnsName())
                    .elem("sourceDestCheck", String.valueOf(eni.isSourceDestCheck()))
                    .start("groupSet");
            for (GroupIdentifier gi : eni.getGroups()) {
                xml.start("item")
                        .elem("groupId", gi.getGroupId())
                        .elem("groupName", gi.getGroupName())
                        .end("item");
            }
            xml.end("groupSet");
            // The provider derives associate_public_ip_address from the presence of this element.
            // AWS repeats it on the primary private address, the only one this set renders.
            NetworkInterfaceAssociation association = service.instanceInterfaceAssociation(inst, eni, elasticAddresses);
            String associationXml = association == null ? "" : new XmlBuilder().start("association")
                    .elem("publicIp", association.getPublicIp())
                    .elem("publicDnsName", inst.getPublicDnsName())
                    .elem("ipOwnerId", association.getIpOwnerId())
                    .end("association").build();
            xml.raw(associationXml);
            xml.start("attachment")
                    .elem("attachmentId", eni.getAttachmentId())
                    .elem("deviceIndex", String.valueOf(eni.getDeviceIndex()))
                    .elem("status", InstanceNetworkInterface.ATTACHMENT_STATUS);
            if (eni.getAttachTime() != null) {
                xml.elem("attachTime", eni.getAttachTime());
            }
            boolean deleteOnTermination = eni.isDeleteOnTermination();
            NetworkInterface standalone = service.getNetworkInterface(inst.getRegion(), eni.getNetworkInterfaceId());
            if (standalone != null && standalone.getAttachment() != null) {
                deleteOnTermination = standalone.getAttachment().isDeleteOnTermination();
            }
            xml.elem("deleteOnTermination", String.valueOf(deleteOnTermination))
                    .end("attachment")
                    .start("privateIpAddressesSet")
                    .start("item")
                    .elem("privateIpAddress", eni.getPrivateIpAddress())
                    .elem("privateDnsName", eni.getPrivateDnsName())
                    .elem("primary", "true")
                    .raw(associationXml)
                    .end("item")
                    .end("privateIpAddressesSet")
                    .raw(ipv6AddressesSetXml(eni.getIpv6Addresses()))
                    .raw(ipv4PrefixSetXml(eni.getIpv4Prefixes()))
                    .end("item");
        }
        xml.end("networkInterfaceSet");
        for (InstanceNetworkInterface eni : inst.getNetworkInterfaces()) {
            if (eni.getDeviceIndex() == 0 && !eni.getIpv6Addresses().isEmpty()) {
                xml.elem("ipv6Address", eni.getIpv6Addresses().get(0));
                break;
            }
        }
        xml.elem("clientToken", Objects.requireNonNullElse(inst.getClientToken(), ""));
        if (inst.getStateReasonCode() != null || inst.getStateReasonMessage() != null) {
            xml.start("stateReason")
                    .elem("code", inst.getStateReasonCode())
                    .elem("message", inst.getStateReasonMessage())
                    .end("stateReason");
        }
        xml.start("cpuOptions")
                .elem("coreCount", "1")
                .elem("threadsPerCore", "1")
                .end("cpuOptions");
        appendMetadataOptions(xml, "metadataOptions", inst.effectiveMetadataOptions());
        xml.start("maintenanceOptions")
                .elem("autoRecovery", "default")
                .end("maintenanceOptions")
                .start("enclaveOptions")
                .elem("enabled", "false")
                .end("enclaveOptions")
                .start("hibernationOptions")
                .elem("configured", "false")
                .end("hibernationOptions")
                .start("privateDnsNameOptions")
                .elem("hostnameType", "ip-name")
                .elem("enableResourceNameDnsARecord", "false")
                .elem("enableResourceNameDnsAAAARecord", "false")
                .end("privateDnsNameOptions")
                .start("capacityReservationSpecification");
        if (inst.getCapacityReservationTarget() != null || inst.getCapacityReservationGroupArn() != null) {
            xml.start("capacityReservationTarget")
                    .elem("capacityReservationId", inst.getCapacityReservationTarget())
                    .elem("capacityReservationResourceGroupArn", inst.getCapacityReservationGroupArn())
                    .end("capacityReservationTarget");
        } else {
            xml.elem("capacityReservationPreference", inst.getCapacityReservationPreference());
        }
        xml.end("capacityReservationSpecification");
        String capacityReservationId = capacityAssociations.get(inst.getInstanceId());
        if (capacityReservationId != null) {
            xml.elem("capacityReservationId", capacityReservationId);
        }
        instanceBlockDeviceMappingXml(xml, volumeAttachments.getOrDefault(inst.getInstanceId(), List.of()));
        if (inst.getIamInstanceProfileArn() != null) {
            xml.start("iamInstanceProfile")
                    .elem("arn", inst.getIamInstanceProfileArn())
                    .elem("id", inst.getIamInstanceProfileId())
                    .end("iamInstanceProfile");
        }
        xml.raw(tagSetXml(inst.getTags()));
        return xml.build();
    }

    /** An instance's {@code blockDeviceMapping}: the EBS volumes attached to it, root device first. */
    private void instanceBlockDeviceMappingXml(XmlBuilder xml, List<VolumeAttachment> attachments) {
        xml.start("blockDeviceMapping");
        for (VolumeAttachment attachment : attachments) {
            xml.start("item")
                    .elem("deviceName", attachment.getDevice())
                    .start("ebs")
                    .elem("volumeId", attachment.getVolumeId())
                    .elem("status", attachment.getState())
                    .elem("deleteOnTermination", String.valueOf(attachment.isDeleteOnTermination()));
            if (attachment.getAttachTime() != null) {
                xml.elem("attachTime", ISO_FMT.format(attachment.getAttachTime()));
            }
            xml.end("ebs").end("item");
        }
        xml.end("blockDeviceMapping");
    }

    private String resolveIamInstanceProfileArn(MultivaluedMap<String, String> p) {
        return resolveIamInstanceProfileArn(p, "IamInstanceProfile");
    }

    private String resolveIamInstanceProfileArn(MultivaluedMap<String, String> p, String prefix) {
        return service.resolveIamInstanceProfileArn(p.getFirst(prefix + ".Name"), p.getFirst(prefix + ".Arn"));
    }

    private String vpcXml(Vpc vpc) {
        XmlBuilder xml = new XmlBuilder()
                .elem("vpcId", vpc.getVpcId())
                .elem("state", vpc.getState())
                .elem("cidrBlock", vpc.getCidrBlock())
                .elem("dhcpOptionsId", vpc.getDhcpOptionsId())
                .elem("instanceTenancy", vpc.getInstanceTenancy())
                .elem("isDefault", String.valueOf(vpc.isDefault()))
                .elem("ownerId", vpc.getOwnerId())
                .start("cidrBlockAssociationSet");
        for (VpcCidrBlockAssociation assoc : vpc.getCidrBlockAssociationSet()) {
            xml.start("item")
                    .elem("associationId", assoc.getAssociationId())
                    .elem("cidrBlock", assoc.getCidrBlock())
                    .start("cidrBlockState").elem("state", assoc.getCidrBlockState()).end("cidrBlockState")
                    .end("item");
        }
        xml.end("cidrBlockAssociationSet");
        xml.start("ipv6CidrBlockAssociationSet");
        for (VpcIpv6CidrBlockAssociation assoc : vpc.getIpv6CidrBlockAssociationSet()) {
            xml.start("item").raw(vpcIpv6AssociationXml(assoc)).end("item");
        }
        xml.end("ipv6CidrBlockAssociationSet")
                .raw(tagSetXml(vpc.getTags()));
        return xml.build();
    }

    private String subnetXml(Subnet s) {
        XmlBuilder xml = new XmlBuilder()
                .elem("subnetId", s.getSubnetId())
                .elem("subnetArn", s.getSubnetArn())
                .elem("state", s.getState())
                .elem("vpcId", s.getVpcId())
                .elem("cidrBlock", s.getCidrBlock())
                .elem("availableIpAddressCount", String.valueOf(s.getAvailableIpAddressCount()))
                .elem("availabilityZone", s.getAvailabilityZone())
                .elem("availabilityZoneId", s.getAvailabilityZoneId())
                .elem("defaultForAz", String.valueOf(s.isDefaultForAz()))
                .elem("mapPublicIpOnLaunch", String.valueOf(s.isMapPublicIpOnLaunch()))
                .elem("assignIpv6AddressOnCreation", String.valueOf(s.isAssignIpv6AddressOnCreation()))
                .elem("enableDns64", String.valueOf(s.isEnableDns64()))
                .elem("mapCustomerOwnedIpOnLaunch", String.valueOf(s.isMapCustomerOwnedIpOnLaunch()))
                .start("ipv6CidrBlockAssociationSet");
        for (VpcIpv6CidrBlockAssociation assoc : s.getIpv6CidrBlockAssociationSet()) {
            xml.start("item").raw(subnetIpv6AssociationXml(assoc)).end("item");
        }
        xml.end("ipv6CidrBlockAssociationSet")
                .start("privateDnsNameOptionsOnLaunch")
                    .elem("hostnameType", s.getPrivateDnsHostnameTypeOnLaunch())
                    .elem("enableResourceNameDnsARecord",
                            String.valueOf(s.isEnableResourceNameDnsARecordOnLaunch()))
                    .elem("enableResourceNameDnsAAAARecord",
                            String.valueOf(s.isEnableResourceNameDnsAAAARecordOnLaunch()))
                .end("privateDnsNameOptionsOnLaunch")
                .elem("ownerId", s.getOwnerId())
                .raw(tagSetXml(s.getTags()));
        return xml.build();
    }

    // Subnet's ipv6CidrBlockAssociationSet item carries only ipv6CidrBlock/associationId/state on
    // the wire, unlike the VPC's own association, which also carries ipv6Pool/networkBorderGroup.
    private String subnetIpv6AssociationXml(VpcIpv6CidrBlockAssociation assoc) {
        return new XmlBuilder()
                .elem("ipv6CidrBlock", assoc.getIpv6CidrBlock())
                .elem("associationId", assoc.getAssociationId())
                .start("ipv6CidrBlockState").elem("state", assoc.getIpv6CidrBlockState()).end("ipv6CidrBlockState")
                .build();
    }

    private String sgXml(SecurityGroup sg) {
        XmlBuilder xml = new XmlBuilder()
                .elem("ownerId", sg.getOwnerId())
                .elem("groupId", sg.getGroupId())
                .elem("groupName", sg.getGroupName())
                .elem("groupDescription", sg.getDescription())
                .elem("vpcId", sg.getVpcId());
        xml.raw(ipPermissionsXml(sg.getIpPermissions(), "ipPermissions"));
        xml.raw(ipPermissionsXml(sg.getIpPermissionsEgress(), "ipPermissionsEgress"));
        xml.raw(tagSetXml(sg.getTags()));
        return xml.build();
    }

    private String sgRuleXml(SecurityGroupRule rule) {
        XmlBuilder xml = new XmlBuilder()
                .elem("securityGroupRuleId", rule.getSecurityGroupRuleId())
                .elem("groupId", rule.getGroupId())
                .elem("groupOwnerId", rule.getGroupOwnerId())
                .elem("isEgress", String.valueOf(rule.isEgress()))
                .elem("ipProtocol", rule.getIpProtocol());
        // an all-protocol rule has no ports of its own, whatever the request named (Terraform sends 0 and 0): AWS reports -1
        boolean allProtocols = "-1".equals(rule.getIpProtocol());
        Integer fromPort = allProtocols ? Integer.valueOf(-1) : rule.getFromPort();
        Integer toPort = allProtocols ? Integer.valueOf(-1) : rule.getToPort();
        if (fromPort != null) {
            xml.elem("fromPort", String.valueOf(fromPort));
        }
        if (toPort != null) {
            xml.elem("toPort", String.valueOf(toPort));
        }
        xml.elem("cidrIpv4", rule.getCidrIpv4())
                .elem("cidrIpv6", rule.getCidrIpv6())
                .elem("prefixListId", rule.getPrefixListId());
        // Guarded: unlike elem(), start()/end() emit even when every child is null, which would put
        // an empty <referencedGroupInfo/> on every CIDR rule.
        ReferencedSecurityGroup ref = rule.getReferencedGroupInfo();
        if (ref != null) {
            xml.start("referencedGroupInfo")
                    .elem("groupId", ref.getGroupId())
                    .elem("peeringStatus", ref.getPeeringStatus())
                    .elem("userId", ref.getUserId())
                    .elem("vpcId", ref.getVpcId())
                    .elem("vpcPeeringConnectionId", ref.getVpcPeeringConnectionId())
                    .end("referencedGroupInfo");
        }
        xml.elem("description", rule.getDescription())
                .raw(tagSetXml(rule.getTags()));
        return xml.build();
    }

    private String igwXml(InternetGateway igw) {
        XmlBuilder xml = new XmlBuilder()
                .elem("internetGatewayId", igw.getInternetGatewayId())
                .elem("ownerId", igw.getOwnerId())
                .start("attachmentSet");
        for (InternetGatewayAttachment att : igw.getAttachments()) {
            xml.start("item")
                    .elem("vpcId", att.getVpcId())
                    .elem("state", att.getState())
                    .end("item");
        }
        xml.end("attachmentSet")
                .raw(tagSetXml(igw.getTags()));
        return xml.build();
    }

    private String eigwXml(EgressOnlyInternetGateway eigw) {
        XmlBuilder xml = new XmlBuilder()
                .elem("egressOnlyInternetGatewayId", eigw.getEgressOnlyInternetGatewayId())
                .start("attachmentSet");
        for (InternetGatewayAttachment att : eigw.getAttachments()) {
            xml.start("item")
                    .elem("state", att.getState())
                    .elem("vpcId", att.getVpcId())
                    .end("item");
        }
        xml.end("attachmentSet")
                .raw(tagSetXml(eigw.getTags()));
        return xml.build();
    }

    private String routeTableXml(RouteTable rt) {
        XmlBuilder xml = new XmlBuilder()
                .elem("routeTableId", rt.getRouteTableId())
                .elem("vpcId", rt.getVpcId())
                .elem("ownerId", rt.getOwnerId())
                .start("routeSet");
        for (Route r : rt.getRoutes()) {
            xml.start("item")
                    .elem("destinationCidrBlock", r.getDestinationCidrBlock())
                    .elem("destinationIpv6CidrBlock", r.getDestinationIpv6CidrBlock())
                    .elem("destinationPrefixListId", r.getDestinationPrefixListId())
                    .elem("gatewayId", r.getGatewayId())
                    .elem("instanceId", r.getInstanceId())
                    .elem("instanceOwnerId", r.getInstanceOwnerId())
                    .elem("natGatewayId", r.getNatGatewayId())
                    .elem("networkInterfaceId", r.getNetworkInterfaceId())
                    .elem("egressOnlyInternetGatewayId", r.getEgressOnlyInternetGatewayId())
                    .elem("vpcPeeringConnectionId", r.getVpcPeeringConnectionId())
                    .elem("transitGatewayId", r.getTransitGatewayId())
                    .elem("state", r.getState())
                    .elem("origin", r.getOrigin())
                    .end("item");
        }
        xml.end("routeSet").start("associationSet");
        for (RouteTableAssociation assoc : rt.getAssociations()) {
            xml.start("item")
                    .elem("routeTableAssociationId", assoc.getRouteTableAssociationId())
                    .elem("routeTableId", assoc.getRouteTableId())
                    .elem("subnetId", assoc.getSubnetId())
                    .elem("main", String.valueOf(assoc.isMain()))
                    .start("associationState").elem("state", assoc.getAssociationState()).end("associationState")
                    .end("item");
        }
        xml.end("associationSet")
                .raw(tagSetXml(rt.getTags()));
        return xml.build();
    }

    private String networkAclXml(NetworkAcl acl) {
        XmlBuilder xml = new XmlBuilder()
                .elem("networkAclId", acl.getNetworkAclId())
                .elem("vpcId", acl.getVpcId())
                .elem("default", String.valueOf(acl.isDefault()))
                .elem("ownerId", acl.getOwnerId())
                .start("entrySet");
        for (NetworkAclEntry e : acl.getEntries()) {
            xml.start("item")
                    .elem("ruleNumber", String.valueOf(e.getRuleNumber()))
                    .elem("protocol", e.getProtocol())
                    .elem("ruleAction", e.getRuleAction())
                    .elem("egress", String.valueOf(e.isEgress()))
                    .elem("cidrBlock", e.getCidrBlock())
                    .elem("ipv6CidrBlock", e.getIpv6CidrBlock());
            if (e.getIcmpType() != null || e.getIcmpCode() != null) {
                xml.start("icmpTypeCode")
                        .elem("code", e.getIcmpCode() != null ? String.valueOf(e.getIcmpCode()) : null)
                        .elem("type", e.getIcmpType() != null ? String.valueOf(e.getIcmpType()) : null)
                        .end("icmpTypeCode");
            }
            if (e.getPortRangeFrom() != null || e.getPortRangeTo() != null) {
                xml.start("portRange")
                        .elem("from", String.valueOf(e.getPortRangeFrom()))
                        .elem("to", String.valueOf(e.getPortRangeTo()))
                        .end("portRange");
            }
            xml.end("item");
        }
        xml.end("entrySet").start("associationSet");
        for (NetworkAclAssociation a : acl.getAssociations()) {
            xml.start("item")
                    .elem("networkAclAssociationId", a.getNetworkAclAssociationId())
                    .elem("networkAclId", a.getNetworkAclId())
                    .elem("subnetId", a.getSubnetId())
                    .end("item");
        }
        xml.end("associationSet")
                .raw(tagSetXml(acl.getTags()));
        return xml.build();
    }

    private String natGatewayXml(NatGateway natGateway) {
        boolean regional = "regional".equals(natGateway.getAvailabilityMode());
        String automatic = natGateway.isAutoProvisionZones() ? "enabled" : "disabled";
        XmlBuilder xml = new XmlBuilder()
                .elem("natGatewayId", natGateway.getNatGatewayId())
                .elem("subnetId", natGateway.getSubnetId())
                .elem("vpcId", natGateway.getVpcId())
                .elem("state", natGateway.getState())
                .elem("failureCode", natGateway.getFailureCode())
                .elem("failureMessage", natGateway.getFailureMessage())
                .elem("connectivityType", natGateway.getConnectivityType())
                // The Terraform AWS provider reads network_interface_id, private_ip and public_ip only
                // from a gateway reported as zonal, and the three elements below only from a regional one.
                .elem("availabilityMode", regional ? "regional" : "zonal");
        if (regional) {
            xml.elem("autoProvisionZones", automatic)
                    .elem("autoScalingIps", automatic)
                    .elem("routeTableId", natGateway.getRouteTableId());
        }
        if (natGateway.getCreateTime() != null) {
            xml.elem("createTime", ISO_FMT.format(natGateway.getCreateTime()));
        }
        xml.start("natGatewayAddressSet");
        for (NatGatewayAddress address : natGateway.getNatGatewayAddresses()) {
            xml.start("item");
            if (address.getAllocationId() != null) {
                xml.elem("allocationId", address.getAllocationId());
            }
            if (address.getAssociationId() != null) {
                xml.elem("associationId", address.getAssociationId());
            }
            xml.elem("networkInterfaceId", address.getNetworkInterfaceId())
                    .elem("privateIp", address.getPrivateIp());
            if (address.getPublicIp() != null) {
                xml.elem("publicIp", address.getPublicIp());
            }
            if (regional) {
                xml.elem("availabilityZone", address.getAvailabilityZone())
                        .elem("availabilityZoneId", address.getAvailabilityZoneId());
            } else {
                xml.elem("isPrimary", String.valueOf(address.isPrimary()));
            }
            xml.elem("status", address.getStatus())
                    .end("item");
        }
        // A gateway restored from a store written before addresses were modelled has none, but
        // still knows its allocation id, report what it does know rather than an empty set.
        if (natGateway.getNatGatewayAddresses().isEmpty() && natGateway.getAllocationId() != null) {
            xml.start("item")
                    .elem("allocationId", natGateway.getAllocationId())
                    .end("item");
        }
        xml.end("natGatewayAddressSet");
        xml.raw(tagSetXml(natGateway.getTags()));
        return xml.build();
    }

    private String launchTemplateXml(LaunchTemplate launchTemplate) {
        XmlBuilder xml = new XmlBuilder()
                .elem("launchTemplateId", launchTemplate.getLaunchTemplateId())
                .elem("launchTemplateName", launchTemplate.getLaunchTemplateName());
        if (launchTemplate.getCreateTime() != null) {
            xml.elem("createTime", ISO_FMT.format(launchTemplate.getCreateTime()));
        }
        xml.elem("createdBy", launchTemplate.getCreatedBy())
                .elem("defaultVersionNumber", launchTemplate.getDefaultVersionNumber())
                .elem("latestVersionNumber", launchTemplate.getLatestVersionNumber())
                .raw(tagSetXml(launchTemplate.getTags()));
        return xml.build();
    }

    private String launchTemplateVersionXml(LaunchTemplate launchTemplate) {
        XmlBuilder xml = new XmlBuilder()
                .elem("launchTemplateId", launchTemplate.getLaunchTemplateId())
                .elem("launchTemplateName", launchTemplate.getLaunchTemplateName())
                .elem("versionNumber", launchTemplate.getLatestVersionNumber())
                .elem("defaultVersion", String.valueOf(Objects.equals(
                        launchTemplate.getDefaultVersionNumber(), launchTemplate.getLatestVersionNumber())));
        if (launchTemplate.getCreateTime() != null) {
            xml.elem("createTime", ISO_FMT.format(launchTemplate.getCreateTime()));
        }
        xml.elem("createdBy", launchTemplate.getCreatedBy())
                .elem("versionDescription", launchTemplate.getVersionDescription())
                .start("launchTemplateData")
                .raw(launchTemplateDataXml(launchTemplate.getData()))
                .end("launchTemplateData");
        return xml.build();
    }

    /**
     * Renders {@code ResponseLaunchTemplateData}. Element names are the {@code locationName}s the
     * EC2 service model declares, so what the provider reads back matches what it submitted.
     */
    private String launchTemplateDataXml(LaunchTemplateData data) {
        XmlBuilder xml = new XmlBuilder()
                .elem("imageId", data.getImageId())
                .elem("instanceType", data.getInstanceType())
                .elem("kernelId", data.getKernelId())
                .elem("ramDiskId", data.getRamDiskId())
                .elem("keyName", data.getKeyName())
                .elem("userData", data.getEncodedUserData())
                .elem("ebsOptimized", str(data.getEbsOptimized()))
                .elem("disableApiTermination", str(data.getDisableApiTermination()))
                .elem("disableApiStop", str(data.getDisableApiStop()))
                .elem("instanceInitiatedShutdownBehavior", data.getInstanceInitiatedShutdownBehavior());

        LaunchTemplateData.IamInstanceProfile profile = data.getIamInstanceProfile();
        if (profile != null && (profile.getArn() != null || profile.getName() != null)) {
            xml.start("iamInstanceProfile")
                    .elem("arn", profile.getArn())
                    .elem("name", profile.getName())
                    .end("iamInstanceProfile");
        }

        if (!data.getBlockDeviceMappings().isEmpty()) {
            xml.start("blockDeviceMappingSet");
            for (LaunchTemplateData.BlockDeviceMapping mapping : data.getBlockDeviceMappings()) {
                xml.start("item")
                        .elem("deviceName", mapping.getDeviceName())
                        .elem("virtualName", mapping.getVirtualName())
                        .elem("noDevice", mapping.getNoDevice());
                LaunchTemplateData.Ebs ebs = mapping.getEbs();
                if (ebs != null) {
                    xml.start("ebs")
                            .elem("encrypted", str(ebs.getEncrypted()))
                            .elem("deleteOnTermination", str(ebs.getDeleteOnTermination()))
                            .elem("iops", str(ebs.getIops()))
                            .elem("kmsKeyId", ebs.getKmsKeyId())
                            .elem("snapshotId", ebs.getSnapshotId())
                            .elem("volumeSize", str(ebs.getVolumeSize()))
                            .elem("volumeType", ebs.getVolumeType())
                            .elem("throughput", str(ebs.getThroughput()))
                            .end("ebs");
                }
                xml.end("item");
            }
            xml.end("blockDeviceMappingSet");
        }

        if (!data.getNetworkInterfaces().isEmpty()) {
            xml.start("networkInterfaceSet");
            for (LaunchTemplateData.NetworkInterface networkInterface : data.getNetworkInterfaces()) {
                xml.start("item")
                        .elem("associatePublicIpAddress", str(networkInterface.getAssociatePublicIpAddress()))
                        .elem("associateCarrierIpAddress", str(networkInterface.getAssociateCarrierIpAddress()))
                        .elem("deleteOnTermination", str(networkInterface.getDeleteOnTermination()))
                        .elem("description", networkInterface.getDescription())
                        .elem("deviceIndex", str(networkInterface.getDeviceIndex()))
                        .elem("interfaceType", networkInterface.getInterfaceType())
                        .elem("ipv6AddressCount", str(networkInterface.getIpv6AddressCount()))
                        .elem("networkInterfaceId", networkInterface.getNetworkInterfaceId())
                        .elem("privateIpAddress", networkInterface.getPrivateIpAddress())
                        .elem("secondaryPrivateIpAddressCount", str(networkInterface.getSecondaryPrivateIpAddressCount()))
                        .elem("subnetId", networkInterface.getSubnetId())
                        .elem("networkCardIndex", str(networkInterface.getNetworkCardIndex()));
                if (!networkInterface.getGroups().isEmpty()) {
                    xml.start("groupSet");
                    for (String group : networkInterface.getGroups()) {
                        xml.elem("groupId", group);
                    }
                    xml.end("groupSet");
                }
                LaunchTemplateData.ConnectionTrackingSpecification tracking =
                        networkInterface.getConnectionTrackingSpecification();
                if (tracking != null) {
                    xml.start("connectionTrackingSpecification")
                            .elem("tcpEstablishedTimeout", str(tracking.getTcpEstablishedTimeout()))
                            .elem("udpTimeout", str(tracking.getUdpTimeout()))
                            .elem("udpStreamTimeout", str(tracking.getUdpStreamTimeout()))
                            .end("connectionTrackingSpecification");
                }
                xml.end("item");
            }
            xml.end("networkInterfaceSet");
        }

        LaunchTemplateData.MetadataOptions metadataOptions = data.getMetadataOptions();
        if (metadataOptions != null) {
            xml.start("metadataOptions")
                    .elem("state", metadataOptions.getState() != null ? metadataOptions.getState() : "applied")
                    .elem("httpTokens", metadataOptions.getHttpTokens())
                    .elem("httpPutResponseHopLimit", str(metadataOptions.getHttpPutResponseHopLimit()))
                    .elem("httpEndpoint", metadataOptions.getHttpEndpoint())
                    .elem("httpProtocolIpv6", metadataOptions.getHttpProtocolIpv6())
                    .elem("instanceMetadataTags", metadataOptions.getInstanceMetadataTags())
                    .end("metadataOptions");
        }

        LaunchTemplateData.Monitoring monitoring = data.getMonitoring();
        if (monitoring != null) {
            xml.start("monitoring").elem("enabled", str(monitoring.getEnabled())).end("monitoring");
        }

        LaunchTemplateData.Placement placement = data.getPlacement();
        if (placement != null) {
            xml.start("placement")
                    .elem("availabilityZone", placement.getAvailabilityZone())
                    .elem("availabilityZoneId", placement.getAvailabilityZoneId())
                    .elem("affinity", placement.getAffinity())
                    .elem("groupName", placement.getGroupName())
                    .elem("groupId", placement.getGroupId())
                    .elem("hostId", placement.getHostId())
                    .elem("tenancy", placement.getTenancy())
                    .elem("spreadDomain", placement.getSpreadDomain())
                    .elem("hostResourceGroupArn", placement.getHostResourceGroupArn())
                    .elem("partitionNumber", str(placement.getPartitionNumber()))
                    .end("placement");
        }

        LaunchTemplateData.CpuOptions cpuOptions = data.getCpuOptions();
        if (cpuOptions != null) {
            xml.start("cpuOptions")
                    .elem("coreCount", str(cpuOptions.getCoreCount()))
                    .elem("threadsPerCore", str(cpuOptions.getThreadsPerCore()))
                    .elem("amdSevSnp", cpuOptions.getAmdSevSnp())
                    .end("cpuOptions");
        }

        LaunchTemplateData.InstanceMarketOptions marketOptions = data.getInstanceMarketOptions();
        if (marketOptions != null) {
            xml.start("instanceMarketOptions")
                    .elem("marketType", marketOptions.getMarketType());
            LaunchTemplateData.SpotOptions spotOptions = marketOptions.getSpotOptions();
            if (spotOptions != null) {
                xml.start("spotOptions")
                        .elem("maxPrice", spotOptions.getMaxPrice())
                        .elem("spotInstanceType", spotOptions.getSpotInstanceType())
                        .elem("blockDurationMinutes", str(spotOptions.getBlockDurationMinutes()))
                        .elem("validUntil", spotOptions.getValidUntil())
                        .elem("instanceInterruptionBehavior", spotOptions.getInstanceInterruptionBehavior())
                        .end("spotOptions");
            }
            xml.end("instanceMarketOptions");
        }

        LaunchTemplateData.CreditSpecification creditSpecification = data.getCreditSpecification();
        if (creditSpecification != null) {
            xml.start("creditSpecification")
                    .elem("cpuCredits", creditSpecification.getCpuCredits())
                    .end("creditSpecification");
        }

        LaunchTemplateData.EnclaveOptions enclaveOptions = data.getEnclaveOptions();
        if (enclaveOptions != null) {
            xml.start("enclaveOptions").elem("enabled", str(enclaveOptions.getEnabled())).end("enclaveOptions");
        }

        LaunchTemplateData.HibernationOptions hibernationOptions = data.getHibernationOptions();
        if (hibernationOptions != null) {
            xml.start("hibernationOptions")
                    .elem("configured", str(hibernationOptions.getConfigured()))
                    .end("hibernationOptions");
        }

        LaunchTemplateData.MaintenanceOptions maintenanceOptions = data.getMaintenanceOptions();
        if (maintenanceOptions != null) {
            xml.start("maintenanceOptions")
                    .elem("autoRecovery", maintenanceOptions.getAutoRecovery())
                    .end("maintenanceOptions");
        }

        LaunchTemplateData.PrivateDnsNameOptions privateDnsNameOptions = data.getPrivateDnsNameOptions();
        if (privateDnsNameOptions != null) {
            xml.start("privateDnsNameOptions")
                    .elem("hostnameType", privateDnsNameOptions.getHostnameType())
                    .elem("enableResourceNameDnsARecord", str(privateDnsNameOptions.getEnableResourceNameDnsARecord()))
                    .elem("enableResourceNameDnsAAAARecord", str(privateDnsNameOptions.getEnableResourceNameDnsAAAARecord()))
                    .end("privateDnsNameOptions");
        }

        LaunchTemplateData.CapacityReservationSpecification capacityReservation =
                data.getCapacityReservationSpecification();
        if (capacityReservation != null) {
            xml.start("capacityReservationSpecification")
                    .elem("capacityReservationPreference", capacityReservation.getCapacityReservationPreference());
            LaunchTemplateData.CapacityReservationTarget target = capacityReservation.getCapacityReservationTarget();
            if (target != null) {
                xml.start("capacityReservationTarget")
                        .elem("capacityReservationId", target.getCapacityReservationId())
                        .elem("capacityReservationResourceGroupArn", target.getCapacityReservationResourceGroupArn())
                        .end("capacityReservationTarget");
            }
            xml.end("capacityReservationSpecification");
        }

        if (data.getInstanceRequirements() != null) {
            appendInstanceRequirements(xml, data.getInstanceRequirements());
        }

        if (!data.getSecurityGroupIds().isEmpty()) {
            xml.start("securityGroupIdSet");
            for (String securityGroupId : data.getSecurityGroupIds()) {
                xml.elem("item", securityGroupId);
            }
            xml.end("securityGroupIdSet");
        }

        if (!data.getTagSpecifications().isEmpty()) {
            xml.start("tagSpecificationSet");
            for (LaunchTemplateData.TagSpecification spec : data.getTagSpecifications()) {
                xml.start("item")
                        .elem("resourceType", spec.getResourceType())
                        .raw(tagSetXml(spec.getTags()))
                        .end("item");
            }
            xml.end("tagSpecificationSet");
        }
        return xml.build();
    }

    /** Renders {@code InstanceRequirements}, whose element names differ from the request's. */
    private void appendInstanceRequirements(XmlBuilder xml, LaunchTemplateData.InstanceRequirements requirements) {
        xml.start("instanceRequirements");
        appendIntRange(xml, "vCpuCount", requirements.getVCpuCount());
        appendIntRange(xml, "memoryMiB", requirements.getMemoryMiB());
        appendStringSet(xml, "cpuManufacturerSet", requirements.getCpuManufacturers());
        appendDoubleRange(xml, "memoryGiBPerVCpu", requirements.getMemoryGiBPerVCpu());
        appendStringSet(xml, "excludedInstanceTypeSet", requirements.getExcludedInstanceTypes());
        appendStringSet(xml, "instanceGenerationSet", requirements.getInstanceGenerations());
        xml.elem("spotMaxPricePercentageOverLowestPrice",
                        str(requirements.getSpotMaxPricePercentageOverLowestPrice()))
                .elem("onDemandMaxPricePercentageOverLowestPrice",
                        str(requirements.getOnDemandMaxPricePercentageOverLowestPrice()))
                .elem("bareMetal", requirements.getBareMetal())
                .elem("burstablePerformance", requirements.getBurstablePerformance())
                .elem("requireHibernateSupport", str(requirements.getRequireHibernateSupport()));
        appendIntRange(xml, "networkInterfaceCount", requirements.getNetworkInterfaceCount());
        xml.elem("localStorage", requirements.getLocalStorage());
        appendStringSet(xml, "localStorageTypeSet", requirements.getLocalStorageTypes());
        appendDoubleRange(xml, "totalLocalStorageGB", requirements.getTotalLocalStorageGB());
        appendIntRange(xml, "baselineEbsBandwidthMbps", requirements.getBaselineEbsBandwidthMbps());
        appendStringSet(xml, "acceleratorTypeSet", requirements.getAcceleratorTypes());
        appendIntRange(xml, "acceleratorCount", requirements.getAcceleratorCount());
        appendStringSet(xml, "acceleratorManufacturerSet", requirements.getAcceleratorManufacturers());
        appendStringSet(xml, "acceleratorNameSet", requirements.getAcceleratorNames());
        appendIntRange(xml, "acceleratorTotalMemoryMiB", requirements.getAcceleratorTotalMemoryMiB());
        appendDoubleRange(xml, "networkBandwidthGbps", requirements.getNetworkBandwidthGbps());
        appendStringSet(xml, "allowedInstanceTypeSet", requirements.getAllowedInstanceTypes());
        xml.elem("maxSpotPriceAsPercentageOfOptimalOnDemandPrice",
                str(requirements.getMaxSpotPriceAsPercentageOfOptimalOnDemandPrice()));
        LaunchTemplateData.BaselinePerformanceFactors factors = requirements.getBaselinePerformanceFactors();
        if (factors != null && factors.getCpu() != null) {
            xml.start("baselinePerformanceFactors").start("cpu").start("referenceSet");
            for (LaunchTemplateData.PerformanceFactorReference reference : factors.getCpu().getReferences()) {
                xml.start("item").elem("instanceFamily", reference.getInstanceFamily()).end("item");
            }
            xml.end("referenceSet").end("cpu").end("baselinePerformanceFactors");
        }
        xml.elem("requireEncryptionInTransit", str(requirements.getRequireEncryptionInTransit()))
                .end("instanceRequirements");
    }

    private void appendIntRange(XmlBuilder xml, String element, LaunchTemplateData.IntRange range) {
        if (range == null) {
            return;
        }
        xml.start(element)
                .elem("min", str(range.getMin()))
                .elem("max", str(range.getMax()))
                .end(element);
    }

    private void appendDoubleRange(XmlBuilder xml, String element, LaunchTemplateData.DoubleRange range) {
        if (range == null) {
            return;
        }
        xml.start(element)
                .elem("min", str(range.getMin()))
                .elem("max", str(range.getMax()))
                .end(element);
    }

    private void appendStringSet(XmlBuilder xml, String element, List<String> values) {
        if (values.isEmpty()) {
            return;
        }
        xml.start(element);
        for (String value : values) {
            xml.elem("item", value);
        }
        xml.end(element);
    }

    /**
     * Parses {@code RequestLaunchTemplateData} from the EC2 query wire format. Parameter names are
     * the ones botocore's EC2 serializer emits — list members carry the model's singular
     * {@code locationName}, which is why the prefixes are {@code BlockDeviceMapping.N} rather than
     * {@code BlockDeviceMappings.N}.
     */
    private LaunchTemplateData parseLaunchTemplateData(MultivaluedMap<String, String> p) {
        String prefix = "LaunchTemplateData";
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(p.getFirst(prefix + ".ImageId"));
        data.setInstanceType(p.getFirst(prefix + ".InstanceType"));
        data.setKeyName(p.getFirst(prefix + ".KeyName"));
        data.setKernelId(p.getFirst(prefix + ".KernelId"));
        data.setRamDiskId(p.getFirst(prefix + ".RamDiskId"));
        data.setInstanceInitiatedShutdownBehavior(p.getFirst(prefix + ".InstanceInitiatedShutdownBehavior"));
        data.setEbsOptimized(boolParam(p, prefix + ".EbsOptimized"));
        data.setDisableApiTermination(boolParam(p, prefix + ".DisableApiTermination"));
        data.setDisableApiStop(boolParam(p, prefix + ".DisableApiStop"));

        String encodedUserData = p.getFirst(prefix + ".UserData");
        data.setEncodedUserData(encodedUserData);
        data.setUserData(Ec2UserDataDecoder.decode(encodedUserData));

        String profileArn = p.getFirst(prefix + ".IamInstanceProfile.Arn");
        String profileName = p.getFirst(prefix + ".IamInstanceProfile.Name");
        if (isSet(profileArn) || isSet(profileName)) {
            data.setIamInstanceProfile(new LaunchTemplateData.IamInstanceProfile(
                    isSet(profileArn) ? profileArn : null,
                    isSet(profileName) ? profileName : null));
        }

        // SecurityGroups (the by-name form, as opposed to SecurityGroupId) is deliberately not
        // parsed here. Resolving names to IDs would need real lookup machinery — scanning the
        // security-group store, handling "not found", and handling ambiguity across VPCs — that
        // RunInstances itself doesn't have today (it only accepts SecurityGroupId); see
        // docs/services/ec2.md's launch-template section.
        data.setSecurityGroupIds(getList(p, prefix + ".SecurityGroupId"));
        data.setBlockDeviceMappings(Ec2LaunchTemplateInputs.blockDeviceMappings(p, prefix));
        data.setNetworkInterfaces(parseLaunchTemplateNetworkInterfaces(p, prefix));
        data.setTagSpecifications(parseLaunchTemplateTagSpecifications(p, prefix));

        if (anyParamStartsWith(p, prefix + ".MetadataOptions.")) {
            data.setMetadataOptions(Ec2LaunchTemplateInputs.metadataOptions(p, prefix + ".MetadataOptions."));
        }

        Boolean monitoringEnabled = boolParam(p, prefix + ".Monitoring.Enabled");
        if (monitoringEnabled != null) {
            LaunchTemplateData.Monitoring monitoring = new LaunchTemplateData.Monitoring();
            monitoring.setEnabled(monitoringEnabled);
            data.setMonitoring(monitoring);
        }

        if (anyParamStartsWith(p, prefix + ".Placement.")) {
            LaunchTemplateData.Placement placement = new LaunchTemplateData.Placement();
            placement.setAvailabilityZone(p.getFirst(prefix + ".Placement.AvailabilityZone"));
            placement.setAvailabilityZoneId(p.getFirst(prefix + ".Placement.AvailabilityZoneId"));
            placement.setAffinity(p.getFirst(prefix + ".Placement.Affinity"));
            placement.setGroupName(p.getFirst(prefix + ".Placement.GroupName"));
            placement.setGroupId(p.getFirst(prefix + ".Placement.GroupId"));
            placement.setHostId(p.getFirst(prefix + ".Placement.HostId"));
            placement.setTenancy(p.getFirst(prefix + ".Placement.Tenancy"));
            placement.setSpreadDomain(p.getFirst(prefix + ".Placement.SpreadDomain"));
            placement.setHostResourceGroupArn(p.getFirst(prefix + ".Placement.HostResourceGroupArn"));
            placement.setPartitionNumber(intParam(p, prefix + ".Placement.PartitionNumber"));
            data.setPlacement(placement);
        }

        if (anyParamStartsWith(p, prefix + ".CpuOptions.")) {
            LaunchTemplateData.CpuOptions cpuOptions = new LaunchTemplateData.CpuOptions();
            cpuOptions.setCoreCount(intParam(p, prefix + ".CpuOptions.CoreCount"));
            cpuOptions.setThreadsPerCore(intParam(p, prefix + ".CpuOptions.ThreadsPerCore"));
            cpuOptions.setAmdSevSnp(p.getFirst(prefix + ".CpuOptions.AmdSevSnp"));
            data.setCpuOptions(cpuOptions);
        }

        String cpuCredits = p.getFirst(prefix + ".CreditSpecification.CpuCredits");
        if (isSet(cpuCredits)) {
            LaunchTemplateData.CreditSpecification creditSpecification = new LaunchTemplateData.CreditSpecification();
            creditSpecification.setCpuCredits(cpuCredits);
            data.setCreditSpecification(creditSpecification);
        }

        Boolean enclaveEnabled = boolParam(p, prefix + ".EnclaveOptions.Enabled");
        if (enclaveEnabled != null) {
            LaunchTemplateData.EnclaveOptions enclaveOptions = new LaunchTemplateData.EnclaveOptions();
            enclaveOptions.setEnabled(enclaveEnabled);
            data.setEnclaveOptions(enclaveOptions);
        }

        Boolean hibernationConfigured = boolParam(p, prefix + ".HibernationOptions.Configured");
        if (hibernationConfigured != null) {
            LaunchTemplateData.HibernationOptions hibernationOptions = new LaunchTemplateData.HibernationOptions();
            hibernationOptions.setConfigured(hibernationConfigured);
            data.setHibernationOptions(hibernationOptions);
        }

        String autoRecovery = p.getFirst(prefix + ".MaintenanceOptions.AutoRecovery");
        if (isSet(autoRecovery)) {
            LaunchTemplateData.MaintenanceOptions maintenanceOptions = new LaunchTemplateData.MaintenanceOptions();
            maintenanceOptions.setAutoRecovery(autoRecovery);
            data.setMaintenanceOptions(maintenanceOptions);
        }

        if (anyParamStartsWith(p, prefix + ".PrivateDnsNameOptions.")) {
            LaunchTemplateData.PrivateDnsNameOptions options = new LaunchTemplateData.PrivateDnsNameOptions();
            options.setHostnameType(p.getFirst(prefix + ".PrivateDnsNameOptions.HostnameType"));
            options.setEnableResourceNameDnsARecord(
                    boolParam(p, prefix + ".PrivateDnsNameOptions.EnableResourceNameDnsARecord"));
            options.setEnableResourceNameDnsAAAARecord(
                    boolParam(p, prefix + ".PrivateDnsNameOptions.EnableResourceNameDnsAAAARecord"));
            data.setPrivateDnsNameOptions(options);
        }

        if (anyParamStartsWith(p, prefix + ".CapacityReservationSpecification.")) {
            LaunchTemplateData.CapacityReservationSpecification spec =
                    new LaunchTemplateData.CapacityReservationSpecification();
            spec.setCapacityReservationPreference(
                    p.getFirst(prefix + ".CapacityReservationSpecification.CapacityReservationPreference"));
            String targetPrefix = prefix + ".CapacityReservationSpecification.CapacityReservationTarget.";
            if (anyParamStartsWith(p, targetPrefix)) {
                LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
                target.setCapacityReservationId(p.getFirst(targetPrefix + "CapacityReservationId"));
                target.setCapacityReservationResourceGroupArn(
                        p.getFirst(targetPrefix + "CapacityReservationResourceGroupArn"));
                spec.setCapacityReservationTarget(target);
            }
            data.setCapacityReservationSpecification(spec);
        }

        if (anyParamStartsWith(p, prefix + ".InstanceMarketOptions.")) {
            data.setInstanceMarketOptions(parseLaunchTemplateInstanceMarketOptions(
                    p, prefix + ".InstanceMarketOptions."));
        }

        if (anyParamStartsWith(p, prefix + ".InstanceRequirements.")) {
            data.setInstanceRequirements(parseLaunchTemplateInstanceRequirements(
                    p, prefix + ".InstanceRequirements."));
        }
        return data;
    }

    private LaunchTemplateData.InstanceMarketOptions parseLaunchTemplateInstanceMarketOptions(
            MultivaluedMap<String, String> p, String prefix) {
        LaunchTemplateData.InstanceMarketOptions options = new LaunchTemplateData.InstanceMarketOptions();
        options.setMarketType(p.getFirst(prefix + "MarketType"));
        String spotPrefix = prefix + "SpotOptions.";
        if (anyParamStartsWith(p, spotPrefix)) {
            LaunchTemplateData.SpotOptions spotOptions = new LaunchTemplateData.SpotOptions();
            spotOptions.setMaxPrice(p.getFirst(spotPrefix + "MaxPrice"));
            spotOptions.setSpotInstanceType(p.getFirst(spotPrefix + "SpotInstanceType"));
            spotOptions.setBlockDurationMinutes(intParam(p, spotPrefix + "BlockDurationMinutes"));
            spotOptions.setValidUntil(p.getFirst(spotPrefix + "ValidUntil"));
            spotOptions.setInstanceInterruptionBehavior(p.getFirst(spotPrefix + "InstanceInterruptionBehavior"));
            options.setSpotOptions(spotOptions);
        }
        return options;
    }

    /**
     * Parses {@code InstanceRequirementsRequest}. Its scalar-list members carry a singular
     * {@code locationName}, so the wire names are {@code CpuManufacturer.N} rather than
     * {@code CpuManufacturers.N}, and the nested performance-factor references arrive as
     * {@code BaselinePerformanceFactors.Cpu.Reference.N.InstanceFamily}.
     */
    private LaunchTemplateData.InstanceRequirements parseLaunchTemplateInstanceRequirements(
            MultivaluedMap<String, String> p, String prefix) {
        LaunchTemplateData.InstanceRequirements requirements = new LaunchTemplateData.InstanceRequirements();
        requirements.setVCpuCount(parseIntRange(p, prefix + "VCpuCount."));
        requirements.setMemoryMiB(parseIntRange(p, prefix + "MemoryMiB."));
        requirements.setCpuManufacturers(getList(p, prefix + "CpuManufacturer"));
        requirements.setMemoryGiBPerVCpu(parseDoubleRange(p, prefix + "MemoryGiBPerVCpu."));
        requirements.setExcludedInstanceTypes(getList(p, prefix + "ExcludedInstanceType"));
        requirements.setInstanceGenerations(getList(p, prefix + "InstanceGeneration"));
        requirements.setSpotMaxPricePercentageOverLowestPrice(
                intParam(p, prefix + "SpotMaxPricePercentageOverLowestPrice"));
        requirements.setOnDemandMaxPricePercentageOverLowestPrice(
                intParam(p, prefix + "OnDemandMaxPricePercentageOverLowestPrice"));
        requirements.setBareMetal(p.getFirst(prefix + "BareMetal"));
        requirements.setBurstablePerformance(p.getFirst(prefix + "BurstablePerformance"));
        requirements.setRequireHibernateSupport(boolParam(p, prefix + "RequireHibernateSupport"));
        requirements.setNetworkInterfaceCount(parseIntRange(p, prefix + "NetworkInterfaceCount."));
        requirements.setLocalStorage(p.getFirst(prefix + "LocalStorage"));
        requirements.setLocalStorageTypes(getList(p, prefix + "LocalStorageType"));
        requirements.setTotalLocalStorageGB(parseDoubleRange(p, prefix + "TotalLocalStorageGB."));
        requirements.setBaselineEbsBandwidthMbps(parseIntRange(p, prefix + "BaselineEbsBandwidthMbps."));
        requirements.setAcceleratorTypes(getList(p, prefix + "AcceleratorType"));
        requirements.setAcceleratorCount(parseIntRange(p, prefix + "AcceleratorCount."));
        requirements.setAcceleratorManufacturers(getList(p, prefix + "AcceleratorManufacturer"));
        requirements.setAcceleratorNames(getList(p, prefix + "AcceleratorName"));
        requirements.setAcceleratorTotalMemoryMiB(parseIntRange(p, prefix + "AcceleratorTotalMemoryMiB."));
        requirements.setNetworkBandwidthGbps(parseDoubleRange(p, prefix + "NetworkBandwidthGbps."));
        requirements.setAllowedInstanceTypes(getList(p, prefix + "AllowedInstanceType"));
        requirements.setMaxSpotPriceAsPercentageOfOptimalOnDemandPrice(
                intParam(p, prefix + "MaxSpotPriceAsPercentageOfOptimalOnDemandPrice"));
        requirements.setRequireEncryptionInTransit(boolParam(p, prefix + "RequireEncryptionInTransit"));
        String cpuPrefix = prefix + "BaselinePerformanceFactors.Cpu.";
        if (anyParamStartsWith(p, cpuPrefix)) {
            LaunchTemplateData.CpuPerformanceFactor cpu = new LaunchTemplateData.CpuPerformanceFactor();
            List<LaunchTemplateData.PerformanceFactorReference> references = new ArrayList<>();
            for (int i = 1; ; i++) {
                String instanceFamily = p.getFirst(cpuPrefix + "Reference." + i + ".InstanceFamily");
                if (instanceFamily == null) {
                    break;
                }
                references.add(new LaunchTemplateData.PerformanceFactorReference(instanceFamily));
            }
            cpu.setReferences(references);
            LaunchTemplateData.BaselinePerformanceFactors factors =
                    new LaunchTemplateData.BaselinePerformanceFactors();
            factors.setCpu(cpu);
            requirements.setBaselinePerformanceFactors(factors);
        }
        return requirements;
    }

    private LaunchTemplateData.IntRange parseIntRange(MultivaluedMap<String, String> p, String prefix) {
        Integer min = intParam(p, prefix + "Min");
        Integer max = intParam(p, prefix + "Max");
        if (min == null && max == null) {
            return null;
        }
        return new LaunchTemplateData.IntRange(min, max);
    }

    private LaunchTemplateData.DoubleRange parseDoubleRange(MultivaluedMap<String, String> p, String prefix) {
        Double min = doubleParam(p, prefix + "Min");
        Double max = doubleParam(p, prefix + "Max");
        if (min == null && max == null) {
            return null;
        }
        return new LaunchTemplateData.DoubleRange(min, max);
    }

    private List<LaunchTemplateData.NetworkInterface> parseLaunchTemplateNetworkInterfaces(
            MultivaluedMap<String, String> p, String prefix) {
        List<LaunchTemplateData.NetworkInterface> interfaces = new ArrayList<>();
        for (int i = 1; ; i++) {
            String base = prefix + ".NetworkInterface." + i;
            if (!anyParamStartsWith(p, base + ".")) {
                break;
            }
            LaunchTemplateData.NetworkInterface networkInterface = new LaunchTemplateData.NetworkInterface();
            networkInterface.setAssociatePublicIpAddress(boolParam(p, base + ".AssociatePublicIpAddress"));
            networkInterface.setAssociateCarrierIpAddress(boolParam(p, base + ".AssociateCarrierIpAddress"));
            networkInterface.setDeleteOnTermination(boolParam(p, base + ".DeleteOnTermination"));
            networkInterface.setDescription(p.getFirst(base + ".Description"));
            networkInterface.setDeviceIndex(intParam(p, base + ".DeviceIndex"));
            networkInterface.setInterfaceType(p.getFirst(base + ".InterfaceType"));
            networkInterface.setIpv6AddressCount(intParam(p, base + ".Ipv6AddressCount"));
            networkInterface.setNetworkInterfaceId(p.getFirst(base + ".NetworkInterfaceId"));
            networkInterface.setPrivateIpAddress(p.getFirst(base + ".PrivateIpAddress"));
            networkInterface.setSecondaryPrivateIpAddressCount(intParam(p, base + ".SecondaryPrivateIpAddressCount"));
            networkInterface.setSubnetId(p.getFirst(base + ".SubnetId"));
            networkInterface.setNetworkCardIndex(intParam(p, base + ".NetworkCardIndex"));
            String trackingPrefix = base + ".ConnectionTrackingSpecification.";
            if (anyParamStartsWith(p, trackingPrefix)) {
                LaunchTemplateData.ConnectionTrackingSpecification tracking =
                        new LaunchTemplateData.ConnectionTrackingSpecification();
                tracking.setTcpEstablishedTimeout(intParam(p, trackingPrefix + "TcpEstablishedTimeout"));
                tracking.setUdpTimeout(intParam(p, trackingPrefix + "UdpTimeout"));
                tracking.setUdpStreamTimeout(intParam(p, trackingPrefix + "UdpStreamTimeout"));
                networkInterface.setConnectionTrackingSpecification(tracking);
            }
            networkInterface.setGroups(getList(p, base + ".SecurityGroupId", base + ".Groups", base + ".GroupId"));
            interfaces.add(networkInterface);
        }
        return interfaces;
    }

    private List<LaunchTemplateData.TagSpecification> parseLaunchTemplateTagSpecifications(
            MultivaluedMap<String, String> p, String prefix) {
        List<LaunchTemplateData.TagSpecification> specs = new ArrayList<>();
        for (int i = 1; ; i++) {
            String base = prefix + ".TagSpecification." + i;
            String resourceType = p.getFirst(base + ".ResourceType");
            if (resourceType == null) {
                break;
            }
            List<Tag> tagList = new ArrayList<>();
            for (int j = 1; ; j++) {
                String key = p.getFirst(base + ".Tag." + j + ".Key");
                if (key == null) {
                    break;
                }
                if (key.startsWith("aws:")) {
                    throw new AwsException("InvalidTagKey.Malformed",
                            "The tag key ‘" + key + "’ is not valid. "
                                    + "Tag keys starting with 'aws:' are reserved for internal use.", 400);
                }
                tagList.add(creationTag(key, p.getFirst(base + ".Tag." + j + ".Value")));
            }
            specs.add(new LaunchTemplateData.TagSpecification(resourceType, tagList));
        }
        return specs;
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    private Double doubleParam(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (!isSet(value)) {
            return null;
        }
        try {
            return Double.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " is not a valid number.", 400);
        }
    }

    private static String str(Object value) {
        return value != null ? String.valueOf(value) : null;
    }

    private String vpcEndpointXml(VpcEndpoint endpoint) {
        XmlBuilder xml = new XmlBuilder()
                .elem("vpcEndpointId", endpoint.getVpcEndpointId())
                .elem("vpcEndpointType", endpoint.getVpcEndpointType())
                .elem("vpcId", endpoint.getVpcId())
                .elem("serviceName", endpoint.getServiceName())
                .elem("state", endpoint.getState())
                .elem("ipAddressType", endpoint.getIpAddressType())
                .elem("privateDnsEnabled", String.valueOf(endpoint.isPrivateDnsEnabled()));
        if (endpoint.getCreationTimestamp() != null) {
            xml.elem("creationTimestamp", ISO_FMT.format(endpoint.getCreationTimestamp()));
        }
        if (endpoint.getPolicyDocument() != null) {
            xml.elem("policyDocument", service.endpointPolicyAsKept(endpoint));
        }
        xml.start("routeTableIdSet");
        for (String routeTableId : endpoint.getRouteTableIds()) {
            xml.elem("item", routeTableId);
        }
        xml.end("routeTableIdSet")
                .start("subnetIdSet");
        for (String subnetId : endpoint.getSubnetIds()) {
            xml.elem("item", subnetId);
        }
        xml.end("subnetIdSet")
                .start("groupSet");
        for (String securityGroupId : endpoint.getSecurityGroupIds()) {
            xml.start("item").elem("groupId", securityGroupId).end("item");
        }
        xml.end("groupSet");
        // AWS reports an interface endpoint's ENIs here, and the Terraform provider
        // surfaces them as aws_vpc_endpoint.network_interface_ids. Floci already
        // synthesizes those interfaces deterministically for flow-log attribution; until
        // now nothing said so on the wire, so the attribute came back empty and
        // propagated into every module that feeds it downstream.
        List<String> endpointEniIds = service.endpointNetworkInterfaceIds(endpoint);
        if (!endpointEniIds.isEmpty()) {
            xml.start("networkInterfaceIdSet");
            for (String eniId : endpointEniIds) {
                xml.elem("item", eniId);
            }
            xml.end("networkInterfaceIdSet");
        }
        List<VpcEndpointDnsEntry> dnsEntries = service.endpointDnsEntries(endpoint);
        if (!dnsEntries.isEmpty()) {
            xml.start("dnsEntrySet");
            for (VpcEndpointDnsEntry entry : dnsEntries) {
                xml.start("item")
                        .elem("dnsName", entry.dnsName())
                        .elem("hostedZoneId", entry.hostedZoneId())
                        .end("item");
            }
            xml.end("dnsEntrySet");
        }
        xml.raw(tagSetXml(endpoint.getTags()));
        return xml.build();
    }

    private String addressXml(Address addr) {
        XmlBuilder xml = new XmlBuilder()
                .elem("publicIp", addr.getPublicIp())
                .elem("allocationId", addr.getAllocationId())
                .elem("domain", addr.getDomain())
                .elem("publicIpv4Pool", addr.getPublicIpv4Pool())
                .elem("networkBorderGroup", addr.getNetworkBorderGroup())
                .elem("instanceId", addr.getInstanceId())
                .elem("associationId", addr.getAssociationId())
                .elem("networkInterfaceId", addr.getNetworkInterfaceId())
                .elem("privateIpAddress", addr.getPrivateIpAddress())
                .elem("serviceManaged", addr.getServiceManaged())
                .raw(tagSetXml(addr.getTags()));
        return xml.build();
    }

    private String blockDeviceMappingXml(List<BlockDeviceMapping> mappings) {
        if (mappings == null || mappings.isEmpty()) {
            return "<blockDeviceMapping/>";
        }
        XmlBuilder xml = new XmlBuilder().start("blockDeviceMapping");
        for (BlockDeviceMapping mapping : mappings) {
            xml.start("item")
                    .elem("deviceName", mapping.getDeviceName());
            EbsBlockDevice ebs = mapping.getEbs();
            if (ebs != null) {
                xml.start("ebs");
                if (ebs.getSnapshotId() != null) {
                    xml.elem("snapshotId", ebs.getSnapshotId());
                }
                if (ebs.getVolumeSize() != null) {
                    xml.elem("volumeSize", String.valueOf(ebs.getVolumeSize()));
                }
                if (ebs.getVolumeType() != null) {
                    xml.elem("volumeType", ebs.getVolumeType());
                }
                if (ebs.getDeleteOnTermination() != null) {
                    xml.elem("deleteOnTermination", String.valueOf(ebs.getDeleteOnTermination()));
                }
                if (ebs.getEncrypted() != null) {
                    xml.elem("encrypted", String.valueOf(ebs.getEncrypted()));
                }
                xml.end("ebs");
            }
            xml.end("item");
        }
        xml.end("blockDeviceMapping");
        return xml.build();
    }

    private String snapshotXml(Snapshot snapshot) {
        return snapshotXml(snapshot, snapshot.getState(), snapshot.getProgress());
    }

    private String snapshotXml(Snapshot snapshot, String status, String progress) {
        XmlBuilder xml = new XmlBuilder()
                .elem("snapshotId", snapshot.getSnapshotId())
                .elem("ownerId", snapshot.getOwnerId())
                .elem("status", status)
                .elem("progress", progress)
                .elem("encrypted", String.valueOf(snapshot.isEncrypted()))
                .elem("description", snapshot.getDescription());
        if (snapshot.getVolumeId() != null) {
            xml.elem("volumeId", snapshot.getVolumeId());
        }
        if (snapshot.getVolumeSize() != null) {
            xml.elem("volumeSize", String.valueOf(snapshot.getVolumeSize()));
        }
        if (snapshot.getStartTime() != null) {
            xml.elem("startTime", ISO_FMT.format(snapshot.getStartTime()));
        }
        if (snapshot.getStateMessage() != null) {
            xml.elem("statusMessage", snapshot.getStateMessage());
        }
        xml.raw(tagSetXml(snapshot.getTags()));
        return xml.build();
    }

    // ─── Volume handlers ──────────────────────────────────────────────────────

    /**
     * CreateVolume's size, IOPS and throughput checks, each measured, in AWS's order: a negative size, then a negative
     * Iops or Throughput, is refused, a snapshot or not, before the snapshot is looked up, then an unknown volume type;
     * without a snapshot a volume needs a size, and {@link Ec2Service#requireCreatableVolume} checks the rest (gp2 when
     * the request names no type); with one, 0 counts as unset, and the rest is checked once the snapshot's size is known.
     */
    private static void requireVolumeSize(String sizeStr, int size, String snapshotId, String volumeType,
                                          Integer iops, Integer throughput) {
        Ec2Service.requireNotNegative("size", size);
        Ec2Service.requireNotNegative("iops", iops);
        Ec2Service.requireNotNegative("throughput", throughput);
        Ec2Service.requireCreatableVolumeType(volumeType);
        if (snapshotId != null && !snapshotId.isBlank()) {
            return;
        }
        if (sizeStr == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter size/snapshot", 400);
        }
        Ec2Service.requireCreatableVolume(volumeType, size, iops, throughput);
    }

    private Response handleCreateVolume(MultivaluedMap<String, String> p, String region) {
        Ec2CreateVolumeInputs inputs = Ec2CreateVolumeInputs.from(p);
        String volumeType = inputs.volumeType();
        int size = inputs.size();
        Integer iops = inputs.iops();
        Integer throughput = inputs.throughput();
        String snapshotId = inputs.snapshotId();

        requireVolumeSize(inputs.sizeParameter(), size, snapshotId, volumeType, iops, throughput);
        Ec2Service.requireVolumeZone(region, inputs.availabilityZone());
        List<Tag> volumeTags = parseTagsForResource(p, "volume");
        // An authorization serving it as a dry run is told the volume once its parameters are checked, before its
        // snapshot's state is, which refuses it after its check.
        service.tellCreatedVolume(region, inputs);
        if (dryRun(p) && snapshotId != null && !snapshotId.isBlank()) {
            // A dry run naming a snapshot the Region does not hold, or making a volume outside its type's size range,
            // keeps the real call's error (measured); the real call checks them once a ClientToken retry is ruled out.
            // So does one still pending, or in error (measured for pending). Asking an encrypted snapshot's volume to
            // be unencrypted is refused by the real call only: AWS answers that dry run with DryRunOperation (measured).
            Ec2Service.requireCompletedData(service.requireVolumeSnapshot(region, snapshotId, null, volumeType, size,
                    iops, throughput));
        }
        // Answered once the parameters and tags are read, everything a real create checks, so a
        // dry run stores no volume and creates no backing file.
        checkDryRun(p);

        Volume vol = service.createVolume(region, inputs.availabilityZone(), volumeType, size,
                inputs.encrypted(), inputs.kmsKeyId(), iops, throughput, snapshotId, volumeTags,
                p.getFirst("ClientToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("CreateVolumeResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .raw(volumeXml(vol))
                .end("CreateVolumeResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeVolumes(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "VolumeId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<Volume> volList = service.describeVolumes(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeVolumesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("volumeSet");
        for (Volume vol : volList) {
            xml.start("item").raw(volumeXml(vol)).end("item");
        }
        xml.end("volumeSet")
                .elem("nextToken", "")
                .end("DescribeVolumesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeVolumeStatus(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = optionalMaxResults(p);
        checkDryRun(p);
        PaginatedResult<Volume> result = service.describeVolumeStatus(region, getList(p, "VolumeId"), getFiltersList(p),
                maxResults, p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeVolumeStatusResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("volumeStatusSet");
        for (Volume vol : result.items()) {
            xml.start("item")
                    .elem("volumeId", vol.getVolumeId())
                    .elem("availabilityZone", vol.getAvailabilityZone())
                    .start("volumeStatus").elem("status", "ok").start("details");
            Ec2Service.volumeStatusDetails(vol).forEach((name, status) ->
                    xml.start("item").elem("name", name).elem("status", status).end("item"));
            xml.end("details").end("volumeStatus")
                    .start("eventsSet").end("eventsSet")
                    .start("actionsSet").end("actionsSet")
                    .end("item");
        }
        xml.end("volumeStatusSet");
        if (result.nextToken() != null) {
            xml.elem("nextToken", result.nextToken());
        }
        return xmlResponse(xml.end("DescribeVolumeStatusResponse").build());
    }

    private Response handleDeleteVolume(MultivaluedMap<String, String> p, String region) {
        service.deleteVolume(region, p.getFirst("VolumeId"), dryRun(p));
        return booleanResponse("DeleteVolume");
    }

    private Response handleModifyVolume(MultivaluedMap<String, String> p, String region) {
        String volumeId = p.getFirst("VolumeId");
        if (volumeId == null || volumeId.isBlank()) {
            throw new AwsException("MissingParameter", "The parameter VolumeId is missing", 400);
        }
        Integer size = parseOptionalInt(p.getFirst("Size"));
        String volumeType = p.getFirst("VolumeType");
        Integer iops = parseOptionalInt(p.getFirst("Iops"));
        Integer throughput = parseOptionalInt(p.getFirst("Throughput"));
        Boolean multiAttachEnabled = p.getFirst("MultiAttachEnabled") != null
                ? Boolean.parseBoolean(p.getFirst("MultiAttachEnabled"))
                : null;
        VolumeModification mod = service.modifyVolume(region, volumeId, size, volumeType,
                iops, throughput, multiAttachEnabled, dryRun(p));
        XmlBuilder xml = new XmlBuilder()
                .start("ModifyVolumeResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .raw(volumeModificationXml(mod, "volumeModification"))
                .end("ModifyVolumeResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeVolumesModifications(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "VolumeId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<VolumeModification> modList = service.describeVolumesModifications(region, ids, filters);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeVolumesModificationsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("volumeModificationSet");
        for (VolumeModification mod : modList) {
            xml.raw(volumeModificationXml(mod, "item"));
        }
        xml.end("volumeModificationSet")
                .end("DescribeVolumesModificationsResponse");
        return xmlResponse(xml.build());
    }

    private String volumeModificationXml(VolumeModification mod, String wrapperTag) {
        XmlBuilder xml = new XmlBuilder().start(wrapperTag)
                .elem("volumeId", mod.getVolumeId())
                .elem("modificationState", mod.getModificationState());
        if (mod.getTargetSize() != null) {
            xml.elem("targetSize", String.valueOf(mod.getTargetSize()));
        }
        if (mod.getTargetIops() != null) {
            xml.elem("targetIops", String.valueOf(mod.getTargetIops()));
        }
        if (mod.getTargetVolumeType() != null) {
            xml.elem("targetVolumeType", mod.getTargetVolumeType());
        }
        if (mod.getTargetThroughput() != null) {
            xml.elem("targetThroughput", String.valueOf(mod.getTargetThroughput()));
        }
        if (mod.getTargetMultiAttachEnabled() != null) {
            xml.elem("targetMultiAttachEnabled", String.valueOf(mod.getTargetMultiAttachEnabled()));
        }
        if (mod.getOriginalSize() != null) {
            xml.elem("originalSize", String.valueOf(mod.getOriginalSize()));
        }
        if (mod.getOriginalIops() != null) {
            xml.elem("originalIops", String.valueOf(mod.getOriginalIops()));
        }
        if (mod.getOriginalVolumeType() != null) {
            xml.elem("originalVolumeType", mod.getOriginalVolumeType());
        }
        if (mod.getOriginalThroughput() != null) {
            xml.elem("originalThroughput", String.valueOf(mod.getOriginalThroughput()));
        }
        if (mod.getOriginalMultiAttachEnabled() != null) {
            xml.elem("originalMultiAttachEnabled", String.valueOf(mod.getOriginalMultiAttachEnabled()));
        }
        if (mod.getProgress() != null) {
            xml.elem("progress", String.valueOf(mod.getProgress()));
        }
        if (mod.getStatusMessage() != null) {
            xml.elem("statusMessage", mod.getStatusMessage());
        }
        if (mod.getStartTime() != null) {
            xml.elem("startTime", ISO_FMT.format(mod.getStartTime()));
        }
        if (mod.getEndTime() != null) {
            xml.elem("endTime", ISO_FMT.format(mod.getEndTime()));
        }
        return xml.end(wrapperTag).build();
    }

    private Response handleAttachVolume(MultivaluedMap<String, String> p, String region) {
        String volumeId = p.getFirst("VolumeId");
        String instanceId = p.getFirst("InstanceId");
        String device = p.getFirst("Device");
        VolumeAttachment attachment = service.attachVolume(region, volumeId, instanceId, device,
                dryRun(p));
        return volumeAttachmentResponse("AttachVolume", attachment, "attaching");
    }

    private Response handleDetachVolume(MultivaluedMap<String, String> p, String region) {
        String volumeId = p.getFirst("VolumeId");
        String instanceId = p.getFirst("InstanceId");
        String device = p.getFirst("Device");
        boolean force = "true".equalsIgnoreCase(p.getFirst("Force"));
        VolumeAttachment attachment = service.detachVolume(region, volumeId, instanceId, device, force,
                dryRun(p));
        return volumeAttachmentResponse("DetachVolume", attachment, "detaching");
    }

    private Response volumeAttachmentResponse(String action, VolumeAttachment attachment, String status) {
        XmlBuilder xml = new XmlBuilder()
                .start(action + "Response", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .elem("volumeId", attachment.getVolumeId())
                .elem("instanceId", attachment.getInstanceId())
                .elem("device", attachment.getDevice())
                .elem("status", status)
                .elem("deleteOnTermination", String.valueOf(attachment.isDeleteOnTermination()));
        if (attachment.getAttachTime() != null) {
            xml.elem("attachTime", ISO_FMT.format(attachment.getAttachTime()));
        }
        xml.end(action + "Response");
        return xmlResponse(xml.build());
    }

    private String volumeXml(Volume vol) {
        XmlBuilder xml = new XmlBuilder()
                .elem("volumeId", vol.getVolumeId())
                .elem("size", String.valueOf(vol.getSize()))
                .elem("volumeType", vol.getVolumeType())
                .elem("status", vol.getState())
                .elem("availabilityZone", vol.getAvailabilityZone())
                .elem("encrypted", String.valueOf(vol.isEncrypted()))
                .elem("kmsKeyId", vol.getKmsKeyId());
        if (vol.getMultiAttachEnabled() != null) {
            xml.elem("multiAttachEnabled", String.valueOf(vol.getMultiAttachEnabled()));
        }
        if (vol.getIops() > 0) {
            xml.elem("iops", String.valueOf(vol.getIops()));
        }
        if (vol.getThroughput() != null) {
            xml.elem("throughput", String.valueOf(vol.getThroughput()));
        }
        if (vol.getSnapshotId() != null) {
            xml.elem("snapshotId", vol.getSnapshotId());
        }
        if (vol.getCreateTime() != null) {
            xml.elem("createTime", ISO_FMT.format(vol.getCreateTime()));
        }
        xml.start("attachmentSet");
        for (VolumeAttachment att : vol.getAttachments()) {
            xml.start("item")
                    .elem("volumeId", att.getVolumeId())
                    .elem("instanceId", att.getInstanceId())
                    .elem("device", att.getDevice())
                    .elem("status", att.getState())
                    .elem("deleteOnTermination", String.valueOf(att.isDeleteOnTermination()));
            if (att.getAttachTime() != null) {
                xml.elem("attachTime", ISO_FMT.format(att.getAttachTime()));
            }
            xml.end("item");
        }
        xml.end("attachmentSet")
                .raw(tagSetXml(vol.getTags()));
        return xml.build();
    }

    private String ipPermissionsXml(List<IpPermission> perms, String wrapperTag) {
        XmlBuilder xml = new XmlBuilder().start(wrapperTag);
        for (IpPermission perm : perms) {
            xml.start("item")
                    .elem("ipProtocol", perm.getIpProtocol());
            if (perm.getFromPort() != null) xml.elem("fromPort", String.valueOf(perm.getFromPort()));
            if (perm.getToPort() != null) xml.elem("toPort", String.valueOf(perm.getToPort()));
            xml.start("ipRanges");
            for (IpRange r : perm.getIpRanges()) {
                xml.start("item").elem("cidrIp", r.getCidrIp()).elem("description", r.getDescription()).end("item");
            }
            xml.end("ipRanges")
                    .start("ipv6Ranges");
            for (Ipv6Range r : perm.getIpv6Ranges()) {
                xml.start("item")
                        .elem("cidrIpv6", r.getCidrIpv6())
                        .elem("description", r.getDescription())
                        .end("item");
            }
            xml.end("ipv6Ranges")
                    .start("groups");
            for (UserIdGroupPair g : perm.getUserIdGroupPairs()) {
                xml.start("item")
                        .elem("userId", g.getUserId())
                        .elem("groupId", g.getGroupId())
                        .elem("groupName", g.getGroupName())
                        .elem("description", g.getDescription())
                        .end("item");
            }
            xml.end("groups").start("prefixListIds");
            for (PrefixListId prefixList : perm.getPrefixListIds()) {
                xml.start("item")
                        .elem("prefixListId", prefixList.getPrefixListId())
                        .elem("description", prefixList.getDescription())
                        .end("item");
            }
            xml.end("prefixListIds").end("item");
        }
        xml.end(wrapperTag);
        return xml.build();
    }

    private Response handleRequestSpotInstances(MultivaluedMap<String, String> p, String region) {
        String spotPrice = p.getFirst("SpotPrice");
        Integer instanceCount = parseIntParam(p, "InstanceCount", 1);
        String type = p.getFirst("Type");
        String productDescription = p.getFirst("ProductDescription");

        String imageId = p.getFirst("LaunchSpecification.ImageId");
        String instanceType = p.getFirst("LaunchSpecification.InstanceType");
        String keyName = p.getFirst("LaunchSpecification.KeyName");
        String subnetId = p.getFirst("LaunchSpecification.SubnetId");
        List<String> securityGroupIds = getList(p, "LaunchSpecification.SecurityGroupId");
        String userDataEncoded = p.getFirst("LaunchSpecification.UserData");
        if (userDataEncoded != null && !userDataEncoded.isEmpty() && userDataEncoded.isBlank()) {
            userDataEncoded = null;
        }
        String userData = Ec2UserDataDecoder.decode(userDataEncoded);

        List<Tag> spotRequestTags = parseTagsForResource(p, "spot-instances-request");
        List<Tag> instanceTags = parseTagsForResource(p, "instance");
        // The profile is named by ARN or by name, as for RunInstances.
        String iamInstanceProfileArn = resolveIamInstanceProfileArn(p, "LaunchSpecification.IamInstanceProfile");

        List<SpotInstanceRequest> requests = service.requestSpotInstances(region, spotPrice, instanceCount,
                type, productDescription, imageId, instanceType, keyName, subnetId, securityGroupIds, userData, iamInstanceProfileArn,
                spotRequestTags, instanceTags, userDataEncoded, dryRun(p));

        XmlBuilder xml = new XmlBuilder()
                .start("RequestSpotInstancesResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("spotInstanceRequestSet");
        for (SpotInstanceRequest sir : requests) {
            xml.start("item").raw(spotInstanceRequestXml(sir)).end("item");
        }
        xml.end("spotInstanceRequestSet")
                .end("RequestSpotInstancesResponse");
        return xmlResponse(xml.build());
    }

    private Response handleDescribeSpotInstanceRequests(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<String> ids = getList(p, "SpotInstanceRequestId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        List<SpotInstanceRequest> requests = service.describeSpotInstanceRequests(region, ids, filters);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeSpotInstanceRequestsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("spotInstanceRequestSet");
        for (SpotInstanceRequest sir : requests) {
            xml.start("item").raw(spotInstanceRequestXml(sir)).end("item");
        }
        xml.end("spotInstanceRequestSet")
                .end("DescribeSpotInstanceRequestsResponse");
        return xmlResponse(xml.build());
    }

    private Response handleCancelSpotInstanceRequests(MultivaluedMap<String, String> p, String region) {
        List<String> ids = getList(p, "SpotInstanceRequestId");
        List<SpotInstanceRequest> requests = service.cancelSpotInstanceRequests(region, ids, dryRun(p));

        XmlBuilder xml = new XmlBuilder()
                .start("CancelSpotInstanceRequestsResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("spotInstanceRequestSet");
        for (SpotInstanceRequest sir : requests) {
            xml.start("item")
                    .elem("spotInstanceRequestId", sir.getSpotInstanceRequestId())
                    .elem("state", sir.getState())
                    .end("item");
        }
        xml.end("spotInstanceRequestSet")
                .end("CancelSpotInstanceRequestsResponse");
        return xmlResponse(xml.build());
    }

    /**
     * Return the EC2 Query response shape for spot price history.
     *
     * <p>Floci does not currently maintain a spot-price snapshot. AWS returns an empty
     * {@code spotPriceHistorySet} when no matching records exist, which is sufficient for
     * clients such as Karpenter to distinguish an empty result from an unsupported action.</p>
     */
    private Response handleDescribeSpotPriceHistory(MultivaluedMap<String, String> p, String region) {
        List<String> instanceTypes = getListOrSingle(p, "InstanceType");
        List<String> productDescriptions = getListOrSingle(p, "ProductDescription");
        String availabilityZone = p.getFirst("AvailabilityZone");
        if (availabilityZone == null) {
            availabilityZone = p.getFirst("AvailabilityZone.1");
        }
        String availabilityZoneId = p.getFirst("AvailabilityZoneId");
        if (availabilityZoneId == null) {
            availabilityZoneId = p.getFirst("AvailabilityZoneId.1");
        }
        Instant startTime = instantOrNull(p, "StartTime");
        Instant endTime = instantOrNull(p, "EndTime");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        String nextToken = p.getFirst("NextToken");

        int maxResults = 0;
        String maxResultsStr = p.getFirst("MaxResults");
        if (maxResultsStr != null && !maxResultsStr.isEmpty()) {
            maxResults = integerValue(maxResultsStr);
            if (maxResults < 1) {
                throw new AwsException("InvalidParameterValue",
                        "The parameter MaxResults must be greater than or equal to 1", 400);
            }
        }

        service.validateSpotPriceHistory(productDescriptions, availabilityZone, availabilityZoneId, startTime, endTime, filters);
        checkDryRun(p);

        SpotPriceHistoryResult result = service.describeSpotPriceHistory(region,
                instanceTypes, productDescriptions, availabilityZone, availabilityZoneId,
                startTime, endTime, filters, maxResults, nextToken);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeSpotPriceHistoryResponse", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString())
                .start("spotPriceHistorySet");
        for (SpotPrice sp : result.spotPrices()) {
            xml.start("item")
                    .elem("instanceType", sp.instanceType())
                    .elem("productDescription", sp.productDescription())
                    .elem("spotPrice", sp.spotPrice())
                    .elem("timestamp", ISO_FMT.format(sp.timestamp()))
                    .elem("availabilityZone", sp.availabilityZone());
            if (sp.availabilityZoneId() != null) {
                xml.elem("availabilityZoneId", sp.availabilityZoneId());
            }
            xml.end("item");
        }
        xml.end("spotPriceHistorySet");
        xml.elem("nextToken", result.nextToken() != null ? result.nextToken() : "");
        xml.end("DescribeSpotPriceHistoryResponse");
        return xmlResponse(xml.build());
    }

    private String spotInstanceRequestXml(SpotInstanceRequest sir) {
        XmlBuilder xml = new XmlBuilder()
                .elem("spotInstanceRequestId", sir.getSpotInstanceRequestId())
                .elem("spotPrice", sir.getSpotPrice())
                .elem("type", sir.getType())
                .elem("state", sir.getState())
                .start("status")
                .elem("code", sir.getStatusCode())
                .elem("updateTime", sir.getStatusUpdateTime() != null ? ISO_FMT.format(sir.getStatusUpdateTime()) : "")
                .elem("message", sir.getStatusMessage())
                .end("status");

        if (sir.getLaunchSpecification() != null) {
            LaunchSpecification spec = sir.getLaunchSpecification();
            xml.start("launchSpecification")
                    .elem("imageId", spec.getImageId())
                    .elem("instanceType", spec.getInstanceType())
                    .elem("keyName", spec.getKeyName())
                    .elem("subnetId", spec.getSubnetId());

            xml.start("groupSet");
            for (GroupIdentifier gi : spec.getSecurityGroups()) {
                xml.start("item")
                        .elem("groupId", gi.getGroupId())
                        .elem("groupName", gi.getGroupName())
                        .end("item");
            }
            xml.end("groupSet");

            if (spec.getEncodedUserData() != null || spec.getUserData() != null) {
                String encodedUserData = spec.getEncodedUserData() != null ? spec.getEncodedUserData()
                        : Base64.getEncoder().encodeToString(spec.getUserData().getBytes(StandardCharsets.UTF_8));
                xml.elem("userData", encodedUserData);
            }
            if (spec.getIamInstanceProfileArn() != null) {
                xml.start("iamInstanceProfile")
                        .elem("arn", spec.getIamInstanceProfileArn())
                        .end("iamInstanceProfile");
            }
            xml.end("launchSpecification");
        }

        if (sir.getInstanceId() != null) {
            xml.elem("instanceId", sir.getInstanceId());
        }
        xml.elem("createTime", sir.getCreateTime() != null ? ISO_FMT.format(sir.getCreateTime()) : "")
                .elem("productDescription", sir.getProductDescription());

        if (sir.getTags() != null && !sir.getTags().isEmpty()) {
            xml.start("tagSet");
            for (Tag t : sir.getTags()) {
                xml.start("item")
                        .elem("key", t.getKey())
                        .elem("value", t.getValue())
                        .end("item");
            }
            xml.end("tagSet");
        }

        return xml.build();
    }
}
