package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.redshift.RedshiftEventCatalog.EventInfo;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterParameterGroup;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.EndpointAccess;
import io.floci.aws.services.redshift.model.EndpointAuthorization;
import io.floci.aws.services.redshift.model.EventSubscription;
import io.floci.aws.services.redshift.model.Integration;
import io.floci.aws.services.redshift.model.Parameter;
import io.floci.aws.services.redshift.model.RedshiftEvent;
import io.floci.aws.services.redshift.model.ResizeStatus;
import io.floci.aws.services.redshift.model.ScheduledAction;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.model.SnapshotCopyGrant;
import io.floci.aws.services.redshift.model.SnapshotSchedule;
import io.floci.aws.services.redshift.model.TableRestoreStatus;
import io.floci.aws.services.redshift.model.UsageLimit;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class RedshiftQueryHandler {

    private static final Logger LOG = Logger.getLogger(RedshiftQueryHandler.class);

    private static final Pattern FILTER_NAME =
            Pattern.compile("Filters\\.DescribeIntegrationsFilter\\.(\\d+)\\.Name");

    private static final DateTimeFormatter EVENT_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    // GetClusterCredentials DurationSeconds bounds, inclusive (AWS: 900 to 3600).
    private static final int MIN_CREDENTIAL_DURATION_SECONDS = 900;
    private static final int MAX_CREDENTIAL_DURATION_SECONDS = 3600;

    private final RedshiftService service;
    private final RedshiftCredentialBroker credentialBroker;
    private final EmulatorConfig config;
    private final RedshiftIamDbUserResolver iamDbUserResolver;
    private final RegionResolver regionResolver;
    private final RedshiftDynamoDbZeroEtlConsumer zeroEtlConsumer;
    private final RedshiftResourcePolicies resourcePolicies;
    private final RedshiftScheduledActionService scheduledActions;
    private final RedshiftTableRestoreService tableRestores;
    private final RedshiftUsageLimitService usageLimits;
    private final RedshiftEndpointAccessService endpointAccess;

    @Inject
    public RedshiftQueryHandler(RedshiftService service, RedshiftCredentialBroker credentialBroker,
                                EmulatorConfig config, RedshiftIamDbUserResolver iamDbUserResolver,
                                RegionResolver regionResolver,
                                RedshiftDynamoDbZeroEtlConsumer zeroEtlConsumer,
                                RedshiftResourcePolicies resourcePolicies,
                                RedshiftScheduledActionService scheduledActions,
                                RedshiftTableRestoreService tableRestores,
                                RedshiftUsageLimitService usageLimits,
                                RedshiftEndpointAccessService endpointAccess) {
        this.service = service;
        this.credentialBroker = credentialBroker;
        this.config = config;
        this.iamDbUserResolver = iamDbUserResolver;
        this.regionResolver = regionResolver;
        this.zeroEtlConsumer = zeroEtlConsumer;
        this.resourcePolicies = resourcePolicies;
        this.scheduledActions = scheduledActions;
        this.tableRestores = tableRestores;
        this.usageLimits = usageLimits;
        this.endpointAccess = endpointAccess;
    }

    public Response handle(String action, MultivaluedMap<String, String> params) {
        return handle(action, params, null);
    }

    public Response handle(String action, MultivaluedMap<String, String> params, String authorizationHeader) {
        switch (action) {
        case "CreateCluster" -> {
            String identifier = params.getFirst("ClusterIdentifier");
            String nodeType = params.getFirst("NodeType");
            String masterUsername = params.getFirst("MasterUsername");
            String masterUserPassword = params.getFirst("MasterUserPassword");
            boolean manageMasterPassword = Boolean.parseBoolean(params.getFirst("ManageMasterPassword"));
            String clusterSubnetGroupName = params.getFirst("ClusterSubnetGroupName");
            List<String> vpcSecurityGroupIds = memberList(params, "VpcSecurityGroupIds");
            List<String> iamRoleArns = memberList(params, "IamRoles");

            String region = regionResolver.resolveRegionFromAuth(authorizationHeader);
            String defaultIamRoleArn = params.getFirst("DefaultIamRoleArn");
            Integer automatedRetention = parseOptionalInteger(params, "AutomatedSnapshotRetentionPeriod");
            String parameterGroupName = params.getFirst("ClusterParameterGroupName");
            boolean hasParameterGroup = parameterGroupName != null && !parameterGroupName.isBlank();
            String clusterType = params.getFirst("ClusterType");
            Integer numberOfNodes = parseOptionalInteger(params, "NumberOfNodes");
            String normalizedClusterType = RedshiftService.validateClusterTopology(
                    clusterType, numberOfNodes, "InvalidParameterValue");
            if (RedshiftService.CLUSTER_TYPE_MULTI_NODE.equals(normalizedClusterType) && numberOfNodes == null) {
                throw new AwsException("InvalidParameterValue",
                        "NumberOfNodes is required when ClusterType is multi-node", 400);
            }
            Integer resolvedNodes = RedshiftService.CLUSTER_TYPE_SINGLE_NODE.equals(normalizedClusterType)
                    ? Integer.valueOf(1) : numberOfNodes;
            if (hasParameterGroup) {
                // Refused before the cluster is created, as Redshift refuses a CreateCluster naming no group.
                service.describeClusterParameterGroups(parameterGroupName);
            }
            Map<String, String> tags = parseTags(params);
            Cluster cluster = manageMasterPassword
                    ? service.createClusterWithManagedMasterPassword(identifier, nodeType, masterUsername,
                            clusterSubnetGroupName, vpcSecurityGroupIds, iamRoleArns,
                            params.getFirst("MasterPasswordSecretKmsKeyId"), region, defaultIamRoleArn,
                            automatedRetention, tags, resolvedNodes)
                    : service.createCluster(identifier, nodeType, masterUsername, masterUserPassword,
                            clusterSubnetGroupName, vpcSecurityGroupIds, iamRoleArns, defaultIamRoleArn,
                            automatedRetention, tags, resolvedNodes);
            String multiAz = params.getFirst("MultiAZ");
            if (hasParameterGroup || multiAz != null) {
                try {
                    cluster = service.modifyCluster(identifier, null, null, null, parameterGroupName, null,
                            multiAz == null ? null : Boolean.parseBoolean(multiAz));
                } catch (AwsException refused) {
                    // The group was deleted after the check above: the create fails as a whole, leaving no cluster.
                    try {
                        service.deleteCluster(identifier);
                    } catch (RuntimeException cleanupFailure) {
                        refused.addSuppressed(cleanupFailure);
                    }
                    throw refused;
                }
            }
            String xml = new XmlBuilder()
                    .start("CreateClusterResponse")
                      .start("CreateClusterResult")
                        .raw(buildClusterXml(cluster))
                      .end("CreateClusterResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("CreateClusterResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeClusters" -> {
            String identifier = params.getFirst("ClusterIdentifier");
            PaginatedResult<Cluster> page = service.describeClusters(identifier,
                    intParam(params, "MaxRecords"), params.getFirst("Marker"));
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeClustersResponse")
                      .start("DescribeClustersResult");
            if (page.nextToken() != null) {
                xmlBuilder.elem("Marker", page.nextToken());
            }
            xmlBuilder.start("Clusters");
            for (Cluster cluster : page.items()) {
                xmlBuilder.raw(buildClusterXml(cluster));
            }
            String xml = xmlBuilder
                        .end("Clusters")
                      .end("DescribeClustersResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeClustersResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DeleteCluster" -> {
            String identifier = params.getFirst("ClusterIdentifier");
            String rawSkip = params.getFirst("SkipFinalClusterSnapshot");
            if (rawSkip != null && !"true".equalsIgnoreCase(rawSkip) && !"false".equalsIgnoreCase(rawSkip)) {
                throw new AwsException("InvalidParameterValue", "SkipFinalClusterSnapshot must be a boolean.", 400);
            }
            Cluster cluster = service.deleteCluster(identifier, rawSkip == null ? null : Boolean.valueOf(rawSkip),
                    params.getFirst("FinalClusterSnapshotIdentifier"), intParam(params, "FinalClusterSnapshotRetentionPeriod"));
            String xml = new XmlBuilder()
                    .start("DeleteClusterResponse")
                      .start("DeleteClusterResult")
                        .raw(buildClusterXml(cluster))
                      .end("DeleteClusterResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteClusterResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "CreateClusterSnapshot" -> {
            String snapshotIdentifier = params.getFirst("SnapshotIdentifier");
            String clusterIdentifier = params.getFirst("ClusterIdentifier");
            Snapshot snapshot = service.createSnapshot(snapshotIdentifier, clusterIdentifier, parseTags(params));
            String xml = new XmlBuilder()
                    .start("CreateClusterSnapshotResponse")
                      .start("CreateClusterSnapshotResult")
                        .raw(buildSnapshotXml(snapshot))
                      .end("CreateClusterSnapshotResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("CreateClusterSnapshotResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeClusterSnapshots" -> {
            String snapshotIdentifier = params.getFirst("SnapshotIdentifier");
            String clusterIdentifier = params.getFirst("ClusterIdentifier");
            String ownerAccount = params.getFirst("OwnerAccount");
            boolean shared = service.isOtherAccount(ownerAccount);
            List<Snapshot> snapshots = shared
                    ? service.describeSharedSnapshots(ownerAccount, snapshotIdentifier, clusterIdentifier)
                    : service.describeSnapshots(snapshotIdentifier, clusterIdentifier);
            String owner = shared ? ownerAccount : regionResolver.getAccountId();
            String snapshotType = params.getFirst("SnapshotType");
            if (snapshotType != null) {
                if (!List.of("manual", "automated").contains(snapshotType)) {
                    throw new AwsException("InvalidParameterValue", "SnapshotType must be manual or automated", 400);
                }
                snapshots = snapshots.stream().filter(snapshot -> snapshotType.equals(snapshot.getSnapshotType())).toList();
            }
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeClusterSnapshotsResponse")
                      .start("DescribeClusterSnapshotsResult")
                        .start("Snapshots");
            for (Snapshot snapshot : snapshots) {
                xmlBuilder.raw(buildSnapshotXml(snapshot, owner));
            }
            String xml = xmlBuilder
                        .end("Snapshots")
                      .end("DescribeClusterSnapshotsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeClusterSnapshotsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "AuthorizeSnapshotAccess", "RevokeSnapshotAccess" -> {
            boolean authorize = "AuthorizeSnapshotAccess".equals(action);
            String snapshotIdentifier = params.getFirst("SnapshotIdentifier");
            String snapshotClusterIdentifier = params.getFirst("SnapshotClusterIdentifier");
            RestoredSnapshot named = resolveSnapshot(snapshotIdentifier, snapshotClusterIdentifier,
                    params.getFirst("SnapshotArn"), authorizationHeader);
            if (named.owner() != null) {
                throw new AwsException("ClusterSnapshotNotFound", "Snapshot " + named.name() + " not found", 404);
            }
            String accountId = requireParam(params, "AccountWithRestoreAccess");
            Snapshot snapshot = authorize
                    ? service.authorizeSnapshotAccess(named.name(), named.cluster(), accountId)
                    : service.revokeSnapshotAccess(named.name(), named.cluster(), accountId);
            String xml = new XmlBuilder()
                    .start(action + "Response")
                      .start(action + "Result")
                        .raw(buildSnapshotXml(snapshot))
                      .end(action + "Result")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end(action + "Response")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DeleteClusterSnapshot" -> {
            String snapshotIdentifier = params.getFirst("SnapshotIdentifier");
            Snapshot snapshot = service.deleteSnapshot(snapshotIdentifier, params.getFirst("SnapshotClusterIdentifier"));
            String xml = new XmlBuilder()
                    .start("DeleteClusterSnapshotResponse")
                      .start("DeleteClusterSnapshotResult")
                        .raw(buildSnapshotXml(snapshot))
                      .end("DeleteClusterSnapshotResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteClusterSnapshotResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "ModifyClusterSnapshot" -> {
            String snapshotIdentifier = requireParam(params, "SnapshotIdentifier");
            Integer manualRetention = parseOptionalInteger(params, "ManualSnapshotRetentionPeriod");
            Boolean force = booleanParam(params, "Force");
            Snapshot snapshot = service.modifyClusterSnapshot(snapshotIdentifier, manualRetention, force);
            String xml = new XmlBuilder()
                    .start("ModifyClusterSnapshotResponse")
                      .start("ModifyClusterSnapshotResult")
                        .raw(buildSnapshotXml(snapshot))
                      .end("ModifyClusterSnapshotResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("ModifyClusterSnapshotResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "CopyClusterSnapshot" -> {
            String sourceSnapshotId = requireParam(params, "SourceSnapshotIdentifier");
            String targetSnapshotId = requireParam(params, "TargetSnapshotIdentifier");
            String sourceClusterId = params.getFirst("SourceSnapshotClusterIdentifier");
            Integer manualRetention = parseOptionalInteger(params, "ManualSnapshotRetentionPeriod");

            Snapshot snapshot = service.copyClusterSnapshot(sourceSnapshotId, targetSnapshotId,
                    sourceClusterId, manualRetention);

            String xml = new XmlBuilder()
                    .start("CopyClusterSnapshotResponse")
                      .start("CopyClusterSnapshotResult")
                        .raw(buildSnapshotXml(snapshot))
                      .end("CopyClusterSnapshotResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("CopyClusterSnapshotResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "RestoreFromClusterSnapshot" -> {
            String clusterIdentifier = params.getFirst("ClusterIdentifier");
            String snapshotIdentifier = params.getFirst("SnapshotIdentifier");
            String snapshotArn = params.getFirst("SnapshotArn");
            String nodeType = params.getFirst("NodeType");
            RestoredSnapshot snapshot = resolveSnapshot(snapshotIdentifier,
                    params.getFirst("SnapshotClusterIdentifier"), snapshotArn, authorizationHeader);
            String ownerAccount = snapshot.owner() != null ? snapshot.owner() : params.getFirst("OwnerAccount");
            Integer numberOfNodes = parseOptionalInteger(params, "NumberOfNodes");
            Cluster cluster = service.restoreFromClusterSnapshot(clusterIdentifier, snapshot.name(),
                    snapshot.cluster(), nodeType, ownerAccount, numberOfNodes);
            String xml = new XmlBuilder()
                    .start("RestoreFromClusterSnapshotResponse")
                      .start("RestoreFromClusterSnapshotResult")
                        .raw(buildClusterXml(cluster))
                      .end("RestoreFromClusterSnapshotResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("RestoreFromClusterSnapshotResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "RestoreTableFromClusterSnapshot" -> {
            TableRestoreStatus status = tableRestores.restoreTable(new RedshiftTableRestoreService.Request(
                    requireParam(params, "ClusterIdentifier"), requireParam(params, "SnapshotIdentifier"),
                    requireParam(params, "SourceDatabaseName"), params.getFirst("SourceSchemaName"),
                    requireParam(params, "SourceTableName"), params.getFirst("TargetDatabaseName"),
                    params.getFirst("TargetSchemaName"), requireParam(params, "NewTableName"),
                    Boolean.TRUE.equals(booleanParam(params, "EnableCaseSensitiveIdentifier"))));
            String xml = new XmlBuilder()
                    .start("RestoreTableFromClusterSnapshotResponse")
                      .start("RestoreTableFromClusterSnapshotResult")
                        .raw(tableRestoreStatusXml(status))
                      .end("RestoreTableFromClusterSnapshotResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("RestoreTableFromClusterSnapshotResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeTableRestoreStatus" -> {
            PaginatedResult<TableRestoreStatus> page = tableRestores.describeTableRestoreStatus(
                    params.getFirst("ClusterIdentifier"), params.getFirst("TableRestoreRequestId"),
                    intParam(params, "MaxRecords"), params.getFirst("Marker"));
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeTableRestoreStatusResponse")
                      .start("DescribeTableRestoreStatusResult")
                        .start("TableRestoreStatusDetails");
            for (TableRestoreStatus status : page.items()) {
                xml.raw(tableRestoreStatusXml(status));
            }
            xml.end("TableRestoreStatusDetails");
            if (page.nextToken() != null) {
                xml.elem("Marker", page.nextToken());
            }
            String body = xml
                      .end("DescribeTableRestoreStatusResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeTableRestoreStatusResponse")
                    .build();
            return Response.ok(body).type(MediaType.APPLICATION_XML).build();
        }
        case "CreateClusterParameterGroup" -> {
            String parameterGroupName = params.getFirst("ParameterGroupName");
            String parameterGroupFamily = params.getFirst("ParameterGroupFamily");
            String description = params.getFirst("Description");
            ClusterParameterGroup group = service.createClusterParameterGroup(parameterGroupName, parameterGroupFamily,
                    description, parseTags(params));
            String xml = new XmlBuilder()
                    .start("CreateClusterParameterGroupResponse")
                      .start("CreateClusterParameterGroupResult")
                        .raw(buildClusterParameterGroupXml(group))
                      .end("CreateClusterParameterGroupResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("CreateClusterParameterGroupResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeClusterParameterGroups" -> {
            String parameterGroupName = params.getFirst("ParameterGroupName");
            List<ClusterParameterGroup> groups = service.describeClusterParameterGroups(parameterGroupName);
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeClusterParameterGroupsResponse")
                      .start("DescribeClusterParameterGroupsResult")
                        .start("ParameterGroups");
            for (ClusterParameterGroup group : groups) {
                xmlBuilder.raw(buildClusterParameterGroupXml(group));
            }
            String xml = xmlBuilder
                        .end("ParameterGroups")
                      .end("DescribeClusterParameterGroupsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeClusterParameterGroupsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeClusterParameters" -> {
            String parameterGroupName = params.getFirst("ParameterGroupName");
            if (parameterGroupName == null || parameterGroupName.isBlank()) {
                throw new AwsException("InvalidParameterValue", "ParameterGroupName is required", 400);
            }
            List<Parameter> parameters = service.describeClusterParameters(parameterGroupName);
            String source = params.getFirst("Source");
            if (source != null) {
                if (!"user".equals(source) && !"engine-default".equals(source)) {
                    throw new AwsException("InvalidParameterValue", "Source must be user or engine-default.", 400);
                }
                parameters = parameters.stream().filter(parameter -> source.equals(parameter.getSource())).toList();
            }

            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeClusterParametersResponse")
                      .start("DescribeClusterParametersResult")
                        .start("Parameters");
            for (Parameter param : parameters) {
                xmlBuilder.raw(buildParameterXml(param));
            }
            String xml = xmlBuilder.end("Parameters")
                      .end("DescribeClusterParametersResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeClusterParametersResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "ModifyClusterParameterGroup" -> {
            String parameterGroupName = params.getFirst("ParameterGroupName");
            if (parameterGroupName == null || parameterGroupName.isBlank()) {
                throw new AwsException("InvalidParameterValue", "ParameterGroupName is required", 400);
            }
            List<Parameter> updates = parseParameters(params);
            service.modifyClusterParameterGroup(parameterGroupName, updates);
            String xml = new XmlBuilder()
                    .start("ModifyClusterParameterGroupResponse")
                      .start("ModifyClusterParameterGroupResult")
                        .elem("ParameterGroupName", parameterGroupName)
                        .elem("ParameterGroupStatus", "pending-reboot")
                      .end("ModifyClusterParameterGroupResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("ModifyClusterParameterGroupResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "ResetClusterParameterGroup" -> {
            List<String> parameterNames = parseParameters(params).stream().map(Parameter::getParameterName).toList();
            String rawResetAll = params.getFirst("ResetAllParameters");
            if (rawResetAll != null && !"true".equalsIgnoreCase(rawResetAll) && !"false".equalsIgnoreCase(rawResetAll)) {
                throw new AwsException("InvalidParameterValue", "ResetAllParameters must be a boolean.", 400);
            }
            boolean resetAll = rawResetAll == null ? parameterNames.isEmpty() : Boolean.parseBoolean(rawResetAll);
            String parameterGroupName = params.getFirst("ParameterGroupName");
            service.resetClusterParameterGroup(parameterGroupName, resetAll, parameterNames);
            String xml = new XmlBuilder()
                    .start("ResetClusterParameterGroupResponse", AwsNamespaces.REDSHIFT)
                      .start("ResetClusterParameterGroupResult")
                        .elem("ParameterGroupName", parameterGroupName)
                        .elem("ParameterGroupStatus", "Your parameter group has been updated.")
                      .end("ResetClusterParameterGroupResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("ResetClusterParameterGroupResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DeleteClusterParameterGroup" -> {
            String parameterGroupName = params.getFirst("ParameterGroupName");
            service.deleteClusterParameterGroup(parameterGroupName);
            String xml = new XmlBuilder()
                    .start("DeleteClusterParameterGroupResponse")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteClusterParameterGroupResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "CreateTags" -> {
            String resourceName = params.getFirst("ResourceName");
            service.createTags(resourceName, parseTags(params));
            String xml = new XmlBuilder()
                    .start("CreateTagsResponse")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("CreateTagsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DeleteTags" -> {
            String resourceName = params.getFirst("ResourceName");
            List<String> tagKeys = memberList(params, "TagKeys");
            service.deleteTags(resourceName, tagKeys);
            String xml = new XmlBuilder()
                    .start("DeleteTagsResponse")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteTagsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeTags" -> {
            String resourceName = params.getFirst("ResourceName");
            String resourceType = params.getFirst("ResourceType");
            List<RedshiftService.TaggedResource> tagged = service.describeTags(resourceName, resourceType,
                    memberList(params, "TagKeys"), memberList(params, "TagValues"));
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeTagsResponse")
                      .start("DescribeTagsResult")
                        .start("TaggedResources");
            for (RedshiftService.TaggedResource t : tagged) {
                xmlBuilder.start("TaggedResource")
                        .elem("ResourceName", t.resourceName())
                        .elem("ResourceType", t.resourceType())
                        .start("Tag")
                          .elem("Key", t.tagKey())
                          .elem("Value", t.tagValue())
                        .end("Tag")
                      .end("TaggedResource");
            }
            String xml = xmlBuilder
                        .end("TaggedResources")
                      .end("DescribeTagsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeTagsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "CreateClusterSubnetGroup" -> {
            String name = params.getFirst("ClusterSubnetGroupName");
            if (name == null || name.isBlank()) {
                throw new AwsException("InvalidParameterValue", "ClusterSubnetGroupName is required", 400);
            }
            String description = params.getFirst("Description");
            List<String> subnetIds = memberList(params, "SubnetIds");
            ClusterSubnetGroup group = service.createClusterSubnetGroup(name, description, null, subnetIds, parseTags(params));
            String xml = new XmlBuilder()
                    .start("CreateClusterSubnetGroupResponse")
                      .start("CreateClusterSubnetGroupResult")
                        .raw(buildClusterSubnetGroupXml(group))
                      .end("CreateClusterSubnetGroupResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("CreateClusterSubnetGroupResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "CreateIntegration" -> {
            Integration integration = service.createIntegration(
                    params.getFirst("IntegrationName"),
                    params.getFirst("SourceArn"),
                    params.getFirst("TargetArn"),
                    params.getFirst("KMSKeyId"),
                    params.getFirst("Description"),
                    encryptionContextMap(params),
                    tagMap(params),
                    regionResolver.resolveRegionFromAuth(authorizationHeader));
            if (integration.isPollingEnabled()) {
                zeroEtlConsumer.startPolling(integration);
            }
            String xml = new XmlBuilder()
                    .start("CreateIntegrationResponse")
                      .start("CreateIntegrationResult")
                        .raw(buildIntegrationXml(integration, false))
                      .end("CreateIntegrationResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("CreateIntegrationResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeIntegrations" -> {
            RedshiftService.IntegrationPage found = service.describeIntegrations(
                    params.getFirst("IntegrationArn"),
                    intParam(params, "MaxRecords"),
                    params.getFirst("Marker"),
                    integrationFilters(params));
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeIntegrationsResponse")
                      .start("DescribeIntegrationsResult")
                        .start("Integrations");
            for (Integration integration : found.integrations()) {
                xmlBuilder.start("Integration")
                        .raw(buildIntegrationXml(integration, true))
                        .end("Integration");
            }
            xmlBuilder.end("Integrations");
            // Marker only when a further page exists: real Redshift omits it on the terminal page,
            // and an absent marker is what stops a caller's pagination loop.
            if (found.marker() != null) {
                xmlBuilder.elem("Marker", found.marker());
            }
            String xml = xmlBuilder
                      .end("DescribeIntegrationsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeIntegrationsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "ModifyIntegration" -> {
            Integration integration = service.modifyIntegration(
                    params.getFirst("IntegrationArn"),
                    params.getFirst("IntegrationName"),
                    params.getFirst("Description"));
            String xml = new XmlBuilder()
                    .start("ModifyIntegrationResponse")
                      .start("ModifyIntegrationResult")
                        .raw(buildIntegrationXml(integration, false))
                      .end("ModifyIntegrationResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("ModifyIntegrationResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DeleteIntegration" -> {
            Integration integration = service.deleteIntegration(params.getFirst("IntegrationArn"));
            zeroEtlConsumer.stopPolling(integration.getIntegrationArn());
            String xml = new XmlBuilder()
                    .start("DeleteIntegrationResponse")
                      .start("DeleteIntegrationResult")
                        .raw(buildIntegrationXml(integration, false))
                      .end("DeleteIntegrationResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteIntegrationResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "PutResourcePolicy" -> {
            RedshiftResourcePolicies.ResourcePolicy stored = resourcePolicies.put(
                    params.getFirst("ResourceArn"), params.getFirst("Policy"));
            return resourcePolicyResponse("PutResourcePolicy", stored);
        }
        case "GetResourcePolicy" -> {
            return resourcePolicyResponse("GetResourcePolicy", resourcePolicies.get(params.getFirst("ResourceArn")));
        }
        case "DeleteResourcePolicy" -> {
            resourcePolicies.delete(params.getFirst("ResourceArn"));
            String xml = new XmlBuilder()
                    .start("DeleteResourcePolicyResponse")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteResourcePolicyResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeClusterSubnetGroups" -> {
            String name = params.getFirst("ClusterSubnetGroupName");
            List<ClusterSubnetGroup> groups = service.describeClusterSubnetGroups(name);
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeClusterSubnetGroupsResponse")
                      .start("DescribeClusterSubnetGroupsResult")
                        .start("ClusterSubnetGroups");
            for (ClusterSubnetGroup group : groups) {
                xmlBuilder.raw(buildClusterSubnetGroupXml(group));
            }
            String xml = xmlBuilder
                        .end("ClusterSubnetGroups")
                      .end("DescribeClusterSubnetGroupsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeClusterSubnetGroupsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "ModifyClusterSubnetGroup" -> {
            String name = params.getFirst("ClusterSubnetGroupName");
            String description = params.getFirst("Description");
            List<String> subnetIds = memberList(params, "SubnetIds");
            ClusterSubnetGroup group = service.modifyClusterSubnetGroup(name, description, subnetIds);
            String xml = new XmlBuilder()
                    .start("ModifyClusterSubnetGroupResponse")
                      .start("ModifyClusterSubnetGroupResult")
                        .raw(buildClusterSubnetGroupXml(group))
                      .end("ModifyClusterSubnetGroupResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("ModifyClusterSubnetGroupResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DeleteClusterSubnetGroup" -> {
            String name = params.getFirst("ClusterSubnetGroupName");
            service.deleteClusterSubnetGroup(name);
            String xml = new XmlBuilder()
                    .start("DeleteClusterSubnetGroupResponse")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteClusterSubnetGroupResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "CreateSnapshotCopyGrant" -> {
            String name = params.getFirst("SnapshotCopyGrantName");
            if (name == null || name.isBlank()) {
                throw new AwsException("InvalidParameterValue", "SnapshotCopyGrantName is required", 400);
            }
            String kmsKeyId = params.getFirst("KmsKeyId");
            SnapshotCopyGrant grant = service.createSnapshotCopyGrant(name, kmsKeyId, parseTags(params));
            String xml = new XmlBuilder()
                    .start("CreateSnapshotCopyGrantResponse")
                      .start("CreateSnapshotCopyGrantResult")
                        .raw(buildSnapshotCopyGrantXml(grant))
                      .end("CreateSnapshotCopyGrantResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("CreateSnapshotCopyGrantResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeSnapshotCopyGrants" -> {
            String name = params.getFirst("SnapshotCopyGrantName");
            Integer maxRecords = parseOptionalInteger(params, "MaxRecords");
            String marker = params.getFirst("Marker");
            PaginatedResult<SnapshotCopyGrant> page = service.describeSnapshotCopyGrants(name, maxRecords, marker);
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeSnapshotCopyGrantsResponse")
                      .start("DescribeSnapshotCopyGrantsResult");
            // AWS returns Marker only while further pages remain, and a paginating client
            // stops when it is absent.
            if (page.nextToken() != null) {
                xmlBuilder.elem("Marker", page.nextToken());
            }
            xmlBuilder.start("SnapshotCopyGrants");
            for (SnapshotCopyGrant grant : page.items()) {
                xmlBuilder.raw(buildSnapshotCopyGrantXml(grant));
            }
            String xml = xmlBuilder
                        .end("SnapshotCopyGrants")
                      .end("DescribeSnapshotCopyGrantsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeSnapshotCopyGrantsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DeleteSnapshotCopyGrant" -> {
            String name = params.getFirst("SnapshotCopyGrantName");
            if (name == null || name.isBlank()) {
                throw new AwsException("InvalidParameterValue", "SnapshotCopyGrantName is required", 400);
            }
            service.deleteSnapshotCopyGrant(name);
            String xml = new XmlBuilder()
                    .start("DeleteSnapshotCopyGrantResponse")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteSnapshotCopyGrantResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeEvents" -> {
            PaginatedResult<RedshiftEvent> page = service.describeEvents(params.getFirst("SourceIdentifier"),
                    params.getFirst("SourceType"), timestampParam(params, "StartTime"),
                    timestampParam(params, "EndTime"), intParam(params, "Duration"),
                    intParam(params, "MaxRecords"), params.getFirst("Marker"));
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeEventsResponse", AwsNamespaces.REDSHIFT)
                      .start("DescribeEventsResult");
            if (page.nextToken() != null) {
                xmlBuilder.elem("Marker", page.nextToken());
            }
            xmlBuilder.start("Events");
            for (RedshiftEvent event : page.items()) {
                xmlBuilder.raw(buildEventXml(event));
            }
            String xml = xmlBuilder
                        .end("Events")
                      .end("DescribeEventsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeEventsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeEventCategories" -> {
            Map<String, List<EventInfo>> bySourceType = service.describeEventCategories(params.getFirst("SourceType"));
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeEventCategoriesResponse", AwsNamespaces.REDSHIFT)
                      .start("DescribeEventCategoriesResult")
                        .start("EventCategoriesMapList");
            for (Map.Entry<String, List<EventInfo>> entry : bySourceType.entrySet()) {
                xmlBuilder.start("EventCategoriesMap")
                            .elem("SourceType", entry.getKey())
                            .start("Events");
                for (EventInfo info : entry.getValue()) {
                    xmlBuilder.start("EventInfoMap")
                                .elem("Severity", info.severity())
                                .elem("EventDescription", info.description())
                                .elem("EventId", info.id())
                                .start("EventCategories")
                                  .elem("EventCategory", info.category())
                                .end("EventCategories")
                              .end("EventInfoMap");
                }
                xmlBuilder.end("Events").end("EventCategoriesMap");
            }
            String xml = xmlBuilder
                        .end("EventCategoriesMapList")
                      .end("DescribeEventCategoriesResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeEventCategoriesResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "CreateEventSubscription" -> {
            EventSubscription subscription = service.createEventSubscription(
                    params.getFirst("SubscriptionName"), params.getFirst("SnsTopicArn"),
                    params.getFirst("SourceType"), memberList(params, "SourceIds"),
                    memberList(params, "EventCategories"), params.getFirst("Severity"),
                    booleanParam(params, "Enabled"), parseTags(params));
            return eventSubscriptionResponse(action, subscription);
        }
        case "ModifyEventSubscription" -> {
            EventSubscription subscription = service.modifyEventSubscription(
                    params.getFirst("SubscriptionName"), params.getFirst("SnsTopicArn"),
                    params.getFirst("SourceType"), optionalEventList(params, "SourceIds"),
                    optionalEventList(params, "EventCategories"), params.getFirst("Severity"),
                    booleanParam(params, "Enabled"));
            return eventSubscriptionResponse(action, subscription);
        }
        case "DeleteEventSubscription" -> {
            service.deleteEventSubscription(params.getFirst("SubscriptionName"));
            String xml = new XmlBuilder()
                    .start("DeleteEventSubscriptionResponse", AwsNamespaces.REDSHIFT)
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DeleteEventSubscriptionResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeEventSubscriptions" -> {
            PaginatedResult<EventSubscription> page = service.describeEventSubscriptions(
                    params.getFirst("SubscriptionName"), memberList(params, "TagKeys"),
                    memberList(params, "TagValues"), intParam(params, "MaxRecords"), params.getFirst("Marker"));
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeEventSubscriptionsResponse", AwsNamespaces.REDSHIFT)
                      .start("DescribeEventSubscriptionsResult");
            if (page.nextToken() != null) {
                xmlBuilder.elem("Marker", page.nextToken());
            }
            xmlBuilder.start("EventSubscriptionsList");
            for (EventSubscription subscription : page.items()) {
                xmlBuilder.raw(buildEventSubscriptionXml(subscription));
            }
            String xml = xmlBuilder
                        .end("EventSubscriptionsList")
                      .end("DescribeEventSubscriptionsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeEventSubscriptionsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "EnableSnapshotCopy" -> {
            Cluster cluster = service.enableSnapshotCopy(requireParam(params, "ClusterIdentifier"),
                    requireParam(params, "DestinationRegion"),
                    intParam(params, "RetentionPeriod"),
                    intParam(params, "ManualSnapshotRetentionPeriod"),
                    params.getFirst("SnapshotCopyGrantName"));
            return clusterResponse(action, cluster);
        }
        case "DisableSnapshotCopy" -> {
            return clusterResponse(action, service.disableSnapshotCopy(requireParam(params, "ClusterIdentifier")));
        }
        case "ModifySnapshotCopyRetentionPeriod" -> {
            String clusterIdentifier = requireParam(params, "ClusterIdentifier");
            requireParam(params, "RetentionPeriod");
            Cluster cluster = service.modifySnapshotCopyRetentionPeriod(clusterIdentifier,
                    intParam(params, "RetentionPeriod"), Boolean.parseBoolean(params.getFirst("Manual")));
            return clusterResponse(action, cluster);
        }
        case "CreateScheduledAction" -> {
            ScheduledAction request = scheduledActionRequest(params);
            return scheduledActionResponse(action, scheduledActions.createScheduledAction(request));
        }
        case "ModifyScheduledAction" -> {
            ScheduledAction changes = scheduledActionRequest(params);
            Boolean enable = booleanParam(params, "Enable");
            return scheduledActionResponse(action, scheduledActions.modifyScheduledAction(changes, enable));
        }
        case "DeleteScheduledAction" -> {
            scheduledActions.deleteScheduledAction(requireParam(params, "ScheduledActionName"));
            return emptyResponse(action);
        }
        case "DescribeScheduledActions" -> {
            return describeScheduledActionsResponse(params);
        }
        case "CreateUsageLimit" -> {
            Long amount = longParam(params, "Amount");
            if (amount == null) {
                throw new AwsException("InvalidParameterValue", "Amount is required", 400);
            }
            UsageLimit limit = usageLimits.createUsageLimit(requireParam(params, "ClusterIdentifier"),
                    requireParam(params, "FeatureType"), requireParam(params, "LimitType"), amount,
                    params.getFirst("Period"), params.getFirst("BreachAction"), parseTags(params));
            return usageLimitResponse(action, limit);
        }
        case "ModifyUsageLimit" -> {
            UsageLimit limit = usageLimits.modifyUsageLimit(requireParam(params, "UsageLimitId"),
                    longParam(params, "Amount"), params.getFirst("BreachAction"));
            return usageLimitResponse(action, limit);
        }
        case "DeleteUsageLimit" -> {
            usageLimits.deleteUsageLimit(requireParam(params, "UsageLimitId"));
            return emptyResponse(action);
        }
        case "DescribeUsageLimits" -> {
            return describeUsageLimitsResponse(params);
        }
        case "CreateEndpointAccess" -> {
            EndpointAccess endpoint = endpointAccess.createEndpointAccess(requireParam(params, "EndpointName"),
                    params.getFirst("ClusterIdentifier"), params.getFirst("ResourceOwner"),
                    requireParam(params, "SubnetGroupName"), memberList(params, "VpcSecurityGroupIds"));
            return endpointAccessResponse(action, endpoint);
        }
        case "ModifyEndpointAccess" -> {
            EndpointAccess endpoint = endpointAccess.modifyEndpointAccess(requireParam(params, "EndpointName"),
                    memberList(params, "VpcSecurityGroupIds"));
            return endpointAccessResponse(action, endpoint);
        }
        case "DeleteEndpointAccess" -> {
            EndpointAccess endpoint = endpointAccess.deleteEndpointAccess(requireParam(params, "EndpointName"));
            return endpointAccessResponse(action, endpoint);
        }
        case "DescribeEndpointAccess" -> {
            return describeEndpointAccessResponse(params);
        }
        case "AuthorizeEndpointAccess" -> {
            EndpointAuthorization authorization = endpointAccess.authorizeEndpointAccess(
                    params.getFirst("ClusterIdentifier"), params.getFirst("Account"),
                    memberList(params, "VpcIds"));
            return endpointAuthorizationResponse(action, authorization);
        }
        case "RevokeEndpointAccess" -> {
            boolean force = Boolean.TRUE.equals(booleanParam(params, "Force"));
            EndpointAuthorization authorization = endpointAccess.revokeEndpointAccess(
                    params.getFirst("ClusterIdentifier"), params.getFirst("Account"),
                    memberList(params, "VpcIds"), force);
            return endpointAuthorizationResponse(action, authorization);
        }
        case "DescribeEndpointAuthorization" -> {
            return describeEndpointAuthorizationResponse(params);
        }
        case "CreateSnapshotSchedule" -> {
            Map<String, String> tags = parseTags(params);
            boolean dryRun = Boolean.TRUE.equals(booleanParam(params, "DryRun"));
            SnapshotSchedule schedule = service.createSnapshotSchedule(params.getFirst("ScheduleIdentifier"),
                    params.getFirst("ScheduleDescription"), memberList(params, "ScheduleDefinitions"),
                    tags, dryRun);
            return snapshotScheduleResponse(action, schedule);
        }
        case "ModifySnapshotSchedule" -> {
            SnapshotSchedule schedule = service.modifySnapshotSchedule(requireParam(params, "ScheduleIdentifier"),
                    memberList(params, "ScheduleDefinitions"));
            return snapshotScheduleResponse(action, schedule);
        }
        case "DescribeSnapshotSchedules" -> {
            PaginatedResult<SnapshotSchedule> page = service.describeSnapshotSchedules(
                    params.getFirst("ScheduleIdentifier"), params.getFirst("ClusterIdentifier"),
                    memberList(params, "TagKeys"), memberList(params, "TagValues"),
                    intParam(params, "MaxRecords"), params.getFirst("Marker"));
            XmlBuilder xmlBuilder = new XmlBuilder()
                    .start("DescribeSnapshotSchedulesResponse")
                      .start("DescribeSnapshotSchedulesResult")
                        .start("SnapshotSchedules");
            for (SnapshotSchedule schedule : page.items()) {
                xmlBuilder.start("SnapshotSchedule")
                        .raw(buildSnapshotScheduleFields(schedule))
                        .end("SnapshotSchedule");
            }
            xmlBuilder.end("SnapshotSchedules");
            if (page.nextToken() != null) {
                xmlBuilder.elem("Marker", page.nextToken());
            }
            String xml = xmlBuilder
                      .end("DescribeSnapshotSchedulesResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeSnapshotSchedulesResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DeleteSnapshotSchedule" -> {
            service.deleteSnapshotSchedule(requireParam(params, "ScheduleIdentifier"));
            return emptyResponse(action);
        }
        case "ModifyClusterSnapshotSchedule" -> {
            service.modifyClusterSnapshotSchedule(requireParam(params, "ClusterIdentifier"),
                    params.getFirst("ScheduleIdentifier"),
                    Boolean.parseBoolean(params.getFirst("DisassociateSchedule")));
            return emptyResponse(action);
        }
        case "ModifyCluster" -> {
            String clusterIdentifier = params.getFirst("ClusterIdentifier");
            if (clusterIdentifier == null || clusterIdentifier.isBlank()) {
                throw new AwsException("InvalidParameterValue", "ClusterIdentifier is required", 400);
            }
            String clusterType = params.getFirst("ClusterType");
            String nodeType = params.getFirst("NodeType");
            Integer numberOfNodes = parseOptionalInteger(params, "NumberOfNodes");
            String masterUserPassword = params.getFirst("MasterUserPassword");
            String clusterParameterGroupName = params.getFirst("ClusterParameterGroupName");
            List<String> vpcSecurityGroupIds = memberList(params, "VpcSecurityGroupIds");
            String multiAz = params.getFirst("MultiAZ");
            Integer automatedRetention = parseOptionalInteger(params, "AutomatedSnapshotRetentionPeriod");
            Boolean parsedMultiAz = multiAz == null ? null : Boolean.parseBoolean(multiAz);
            Cluster cluster = service.modifyCluster(clusterIdentifier, nodeType, numberOfNodes,
                    masterUserPassword, clusterParameterGroupName, vpcSecurityGroupIds,
                    parsedMultiAz, automatedRetention, clusterType);
            String xml = new XmlBuilder()
                    .start("ModifyClusterResponse")
                      .start("ModifyClusterResult")
                        .raw(buildClusterXml(cluster))
                      .end("ModifyClusterResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("ModifyClusterResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeClusterVersions" -> {
            String requested = params.getFirst("ClusterVersion");
            XmlBuilder builder = new XmlBuilder()
                    .start("DescribeClusterVersionsResponse")
                      .start("DescribeClusterVersionsResult")
                        .start("ClusterVersions");
            if (requested == null || requested.isBlank() || RedshiftClusterCatalog.CLUSTER_VERSION.equals(requested)) {
                builder.start("ClusterVersion")
                        .elem("ClusterVersion", RedshiftClusterCatalog.CLUSTER_VERSION)
                        .elem("ClusterParameterGroupFamily", RedshiftClusterCatalog.PARAMETER_GROUP_FAMILY)
                        .elem("Description", "Amazon Redshift emulated engine")
                        .end("ClusterVersion");
            }
            String xml = builder
                        .end("ClusterVersions")
                      .end("DescribeClusterVersionsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeClusterVersionsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeOrderableClusterOptions" -> {
            String zone = regionResolver.resolveRegionFromAuth(authorizationHeader) + "a";
            XmlBuilder builder = new XmlBuilder()
                    .start("DescribeOrderableClusterOptionsResponse")
                      .start("DescribeOrderableClusterOptionsResult")
                        .start("OrderableClusterOptions");
            for (RedshiftClusterCatalog.OrderableOption option : RedshiftClusterCatalog.orderableOptions(
                    params.getFirst("ClusterVersion"), params.getFirst("NodeType"))) {
                builder.start("OrderableClusterOption")
                        .elem("ClusterVersion", RedshiftClusterCatalog.CLUSTER_VERSION)
                        .elem("ClusterType", option.clusterType())
                        .elem("NodeType", option.nodeType())
                        .start("AvailabilityZones")
                          .start("AvailabilityZone").elem("Name", zone).end("AvailabilityZone")
                        .end("AvailabilityZones")
                        .end("OrderableClusterOption");
            }
            String xml = builder
                        .end("OrderableClusterOptions")
                      .end("DescribeOrderableClusterOptionsResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("DescribeOrderableClusterOptionsResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "ModifyClusterIamRoles" -> {
            String clusterIdentifier = params.getFirst("ClusterIdentifier");
            if (clusterIdentifier == null || clusterIdentifier.isBlank()) {
                throw new AwsException("InvalidParameterValue", "ClusterIdentifier is required", 400);
            }
            Cluster cluster = service.modifyClusterIamRoles(clusterIdentifier,
                    memberList(params, "AddIamRoles"), memberList(params, "RemoveIamRoles"),
                    params.getFirst("DefaultIamRoleArn"));
            String xml = new XmlBuilder()
                    .start("ModifyClusterIamRolesResponse")
                      .start("ModifyClusterIamRolesResult")
                        .raw(buildClusterXml(cluster))
                      .end("ModifyClusterIamRolesResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("ModifyClusterIamRolesResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeLoggingStatus" -> {
            String clusterIdentifier = requireParam(params, "ClusterIdentifier");
            return loggingStatusResponse(action, service.describeLoggingStatus(clusterIdentifier));
        }
        case "EnableLogging" -> {
            String clusterIdentifier = requireParam(params, "ClusterIdentifier");
            Cluster cluster = service.enableLogging(clusterIdentifier, params.getFirst("BucketName"),
                    params.getFirst("S3KeyPrefix"), params.getFirst("LogDestinationType"),
                    memberList(params, "LogExports"),
                    params.getFirst("S3TableKmsKeyId"),
                    params.getFirst("S3TableGranularity"));
            return loggingStatusResponse(action, cluster);
        }
        case "DisableLogging" -> {
            String clusterIdentifier = requireParam(params, "ClusterIdentifier");
            return loggingStatusResponse(action, service.disableLogging(clusterIdentifier));
        }
        case "ResizeCluster" -> {
            String clusterIdentifier = requireParam(params, "ClusterIdentifier");
            String clusterType = params.getFirst("ClusterType");
            String nodeType = params.getFirst("NodeType");
            Integer numberOfNodes = parseOptionalInteger(params, "NumberOfNodes");
            Boolean classic = booleanParam(params, "Classic");
            Cluster cluster = service.resizeCluster(clusterIdentifier, clusterType, nodeType, numberOfNodes, classic);
            String xml = new XmlBuilder()
                    .start("ResizeClusterResponse", AwsNamespaces.REDSHIFT)
                      .start("ResizeClusterResult")
                        .raw(buildClusterXml(cluster))
                      .end("ResizeClusterResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("ResizeClusterResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "DescribeResize", "CancelResize" -> {
            String clusterIdentifier = requireParam(params, "ClusterIdentifier");
            ResizeStatus resize = "DescribeResize".equals(action)
                    ? service.describeResize(clusterIdentifier) : service.cancelResize(clusterIdentifier);
            String xml = new XmlBuilder()
                    .start(action + "Response", AwsNamespaces.REDSHIFT)
                      .start(action + "Result")
                        .raw(buildResizeProgressXml(resize))
                      .end(action + "Result")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end(action + "Response")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "PauseCluster", "ResumeCluster" -> {
            String clusterIdentifier = requireParam(params, "ClusterIdentifier");
            Cluster cluster = "PauseCluster".equals(action)
                    ? service.pauseCluster(clusterIdentifier) : service.resumeCluster(clusterIdentifier);
            String xml = new XmlBuilder()
                    .start(action + "Response", AwsNamespaces.REDSHIFT)
                      .start(action + "Result")
                        .raw(buildClusterXml(cluster))
                      .end(action + "Result")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end(action + "Response")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "RebootCluster" -> {
            String clusterIdentifier = params.getFirst("ClusterIdentifier");
            if (clusterIdentifier == null || clusterIdentifier.isBlank()) {
                throw new AwsException("InvalidParameterValue", "ClusterIdentifier is required", 400);
            }
            Cluster cluster = service.rebootCluster(clusterIdentifier);
            String xml = new XmlBuilder()
                    .start("RebootClusterResponse")
                      .start("RebootClusterResult")
                        .raw(buildClusterXml(cluster))
                      .end("RebootClusterResult")
                      .start("ResponseMetadata")
                        .elem("RequestId", "test-req-id")
                      .end("ResponseMetadata")
                    .end("RebootClusterResponse")
                    .build();
            return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
        }
        case "GetClusterCredentials" -> {
            String clusterId = requireParam(params, "ClusterIdentifier");
            String dbUser = requireParam(params, "DbUser");
            boolean autoCreate = Boolean.parseBoolean(params.getFirst("AutoCreate"));
            List<String> dbGroups = memberList(params, "DbGroups");
            // describeClusters throws ClusterNotFound (404) for an unknown id.
            service.describeClusters(clusterId);
            // AWS prefixes the returned name IAMA: when AutoCreate is true, IAM: when it is false.
            String effectiveDbUser = (autoCreate ? "IAMA:" : "IAM:") + dbUser;
            int duration = resolveDurationSeconds(params);

            TempCredential credential = credentialBroker.issue(
                    regionResolver.getAccountId(), clusterId, effectiveDbUser, dbGroups, duration,
                    dbUser, autoCreate);
            return Response.ok(getClusterCredentialsXml("GetClusterCredentials", credential))
                    .type(MediaType.APPLICATION_XML).build();
        }
        case "GetClusterCredentialsWithIAM" -> {
            String clusterId = requireParam(params, "ClusterIdentifier");
            service.describeClusters(clusterId);
            String dbUser = iamDbUserResolver.resolveDbUser(authorizationHeader);
            int duration = resolveDurationSeconds(params);

            TempCredential credential = credentialBroker.issue(
                    regionResolver.getAccountId(), clusterId, dbUser, List.of(), duration,
                    dbUser, true);
            return Response.ok(getClusterCredentialsXml("GetClusterCredentialsWithIAM", credential))
                    .type(MediaType.APPLICATION_XML).build();
        }
        default -> throw new AwsException("InvalidAction", "Action " + action + " is not supported", 400);
        }
    }

    private static Response resourcePolicyResponse(String operation, RedshiftResourcePolicies.ResourcePolicy policy) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .start("ResourcePolicy")
                      .elem("ResourceArn", policy.resourceArn())
                      .elem("Policy", policy.policy())
                    .end("ResourcePolicy")
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private static String requireParam(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidParameterValue", name + " is required", 400);
        }
        return value;
    }

    private int resolveDurationSeconds(MultivaluedMap<String, String> params) {
        String raw = params.getFirst("DurationSeconds");
        if (raw == null || raw.isBlank()) {
            return defaultDurationSeconds();
        }
        int duration;
        try {
            duration = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", "DurationSeconds must be an integer", 400);
        }
        if (duration < MIN_CREDENTIAL_DURATION_SECONDS || duration > MAX_CREDENTIAL_DURATION_SECONDS) {
            throw new AwsException("InvalidParameterValue",
                    "DurationSeconds must be between " + MIN_CREDENTIAL_DURATION_SECONDS
                            + " and " + MAX_CREDENTIAL_DURATION_SECONDS, 400);
        }
        return duration;
    }

    // The YAML default is operator-supplied, so hold it to the same AWS bounds as a request
    // value: an out-of-range override falls back to the AWS minimum rather than minting a
    // credential that is already expired or outlives the documented range.
    private int defaultDurationSeconds() {
        int configured = config.services().redshift().defaultCredentialDurationSeconds();
        if (configured < MIN_CREDENTIAL_DURATION_SECONDS || configured > MAX_CREDENTIAL_DURATION_SECONDS) {
            LOG.warnv("floci.services.redshift.default-credential-duration-seconds={0} is outside the "
                    + "AWS range {1} to {2}; using {1}", configured,
                    MIN_CREDENTIAL_DURATION_SECONDS, MAX_CREDENTIAL_DURATION_SECONDS);
            return MIN_CREDENTIAL_DURATION_SECONDS;
        }
        return configured;
    }

    private String getClusterCredentialsXml(String operation, TempCredential credential) {
        XmlBuilder builder = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .elem("DbUser", credential.dbUser())
                    .elem("DbPassword", credential.password())
                    .elem("Expiration", DateTimeFormatter.ISO_INSTANT.format(credential.expiresAt()));
        if (!credential.dbGroups().isEmpty()) {
            builder.start("DbGroups");
            for (String group : credential.dbGroups()) {
                builder.elem("DbGroup", group);
            }
            builder.end("DbGroups");
        }
        return builder
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
    }

    private String buildClusterXml(Cluster cluster) {
        XmlBuilder builder = new XmlBuilder()
            .start("Cluster")
            .elem("ClusterIdentifier", cluster.getClusterIdentifier())
            .elem("NodeType", cluster.getNodeType())
            .elem("NumberOfNodes", String.valueOf(cluster.getNumberOfNodes()))
            .elem("MasterUsername", cluster.getMasterUsername())
            .elem("ClusterStatus", cluster.getClusterStatus())
            .elem("AutomatedSnapshotRetentionPeriod", String.valueOf(cluster.getAutomatedSnapshotRetentionPeriod()))
            .elem("ClusterAvailabilityStatus", availabilityStatus(cluster.getClusterStatus()))
            .elem("AvailabilityZoneRelocationStatus", "disabled")
            // AWS always returns "enabled" or "disabled" here, never blank.
            .elem("MultiAZ", cluster.isMultiAZ() ? "enabled" : "disabled")
            .elem("ClusterSubnetGroupName", cluster.getClusterSubnetGroupName());

        if (cluster.getMasterPasswordSecretArn() != null) {
            builder.elem("MasterPasswordSecretArn", cluster.getMasterPasswordSecretArn())
                .elem("MasterPasswordSecretKmsKeyId", cluster.getMasterPasswordSecretKmsKeyId());
        }

        if (cluster.getVpcSecurityGroupIds() != null && !cluster.getVpcSecurityGroupIds().isEmpty()) {
            builder.start("VpcSecurityGroups");
            for (String sgId : cluster.getVpcSecurityGroupIds()) {
                builder.start("VpcSecurityGroup").elem("VpcSecurityGroupId", sgId).end("VpcSecurityGroup");
            }
            builder.end("VpcSecurityGroups");
        }

        if (cluster.getDefaultIamRoleArn() != null) {
            builder.elem("DefaultIamRoleArn", cluster.getDefaultIamRoleArn());
        }
        if (cluster.getIamRoleArns() != null && !cluster.getIamRoleArns().isEmpty()) {
            builder.start("IamRoles");
            for (String iamRoleArn : cluster.getIamRoleArns()) {
                builder.start("IamRole").elem("IamRoleArn", iamRoleArn).elem("ApplyStatus", "in-sync").end("IamRole");
            }
            builder.end("IamRoles");
        }

        // Clusters persisted before the default was assigned on create have no name stored.
        String parameterGroupName = cluster.getClusterParameterGroupName() != null
                ? cluster.getClusterParameterGroupName()
                : RedshiftService.DEFAULT_PARAMETER_GROUP_NAME;
        builder.start("ClusterParameterGroups")
            .start("ClusterParameterGroup")
              .elem("ParameterGroupName", parameterGroupName)
              .elem("ParameterApplyStatus", "in-sync")
            .end("ClusterParameterGroup")
          .end("ClusterParameterGroups");

        if (cluster.getTags() != null && !cluster.getTags().isEmpty()) {
            builder.raw(tagsXml(cluster.getTags()));
        }

        if (cluster.getSnapshotCopyDestinationRegion() != null) {
            builder.start("ClusterSnapshotCopyStatus")
                .elem("DestinationRegion", cluster.getSnapshotCopyDestinationRegion())
                .elem("RetentionPeriod", String.valueOf(cluster.getSnapshotCopyRetentionPeriod()))
                .elem("ManualSnapshotRetentionPeriod", String.valueOf(cluster.getSnapshotCopyManualRetentionPeriod()))
                .elem("SnapshotCopyGrantName", cluster.getSnapshotCopyGrantName())
              .end("ClusterSnapshotCopyStatus");
        }

        if (cluster.getSnapshotScheduleIdentifier() != null) {
            builder.elem("SnapshotScheduleIdentifier", cluster.getSnapshotScheduleIdentifier())
                .elem("SnapshotScheduleState", "ACTIVE");
        }

        if (cluster.getLastResize() != null && "IN_PROGRESS".equals(cluster.getLastResize().getStatus())) {
            builder.start("ResizeInfo")
                .elem("ResizeType", cluster.getLastResize().getResizeType())
                .elem("AllowCancelResize", String.valueOf(cluster.getLastResize().isAllowCancelResize()))
                .end("ResizeInfo");
        }

        if (cluster.getEndpoint() != null) {
            builder.start("Endpoint")
                .elem("Address", cluster.getEndpoint().getAddress())
                .elem("Port", String.valueOf(cluster.getEndpoint().getPort()))
                .end("Endpoint");
        }

        return builder.end("Cluster").build();
    }

    private String buildResizeProgressXml(ResizeStatus resize) {
        XmlBuilder builder = new XmlBuilder()
            .elem("TargetNodeType", resize.getTargetNodeType())
            .elem("TargetNumberOfNodes", String.valueOf(resize.getTargetNumberOfNodes()))
            .elem("TargetClusterType", resize.getTargetClusterType())
            .elem("Status", resize.getStatus())
            .start("ImportTablesCompleted").end("ImportTablesCompleted")
            .start("ImportTablesInProgress").end("ImportTablesInProgress")
            .start("ImportTablesNotStarted").end("ImportTablesNotStarted")
            .elem("AvgResizeRateInMegaBytesPerSecond", String.valueOf(resize.getAvgResizeRateInMegaBytesPerSecond()))
            .elem("TotalResizeDataInMegaBytes", String.valueOf(resize.getTotalResizeDataInMegaBytes()))
            .elem("ProgressInMegaBytes", String.valueOf(resize.getProgressInMegaBytes()))
            .elem("ElapsedTimeInSeconds", String.valueOf(resize.getElapsedTimeInSeconds()))
            .elem("EstimatedTimeToCompletionInSeconds", String.valueOf(resize.getEstimatedTimeToCompletionInSeconds()))
            .elem("ResizeType", resize.getResizeType());
        if (resize.getMessage() != null) {
            builder.elem("Message", resize.getMessage());
        }
        builder.elem("DataTransferProgressPercent", String.valueOf(resize.getDataTransferProgressPercent()));
        return builder.build();
    }

    // Terraform's AWS provider polls ClusterAvailabilityStatus during create and validates it on
    // read, so DescribeClusters must always carry it. Floci has no maintenance window concept, and
    // every transient lifecycle state (creating, deleting, rebooting, modifying) maps to Modifying.
    private static String availabilityStatus(String clusterStatus) {
        if (clusterStatus == null) {
            return "Modifying";
        }
        return switch (clusterStatus) {
            case "available" -> "Available";
            case "unavailable" -> "Unavailable";
            case "failed" -> "Failed";
            default -> "Modifying";
        };
    }

    /**
     * The snapshot a restore names: its name, and the cluster it was taken from, which the request is checked on.
     * {@code owner} is the account an ARN names when it is not the caller's, otherwise null.
     */
    private record RestoredSnapshot(String cluster, String name, String owner) {
        RestoredSnapshot(String cluster, String name) {
            this(cluster, name, null);
        }
    }

    /**
     * RestoreFromClusterSnapshot accepts SnapshotIdentifier, with SnapshotClusterIdentifier, or SnapshotArn. An ARN
     * naming no cluster, or another cluster than SnapshotClusterIdentifier, names no snapshot.
     */
    private RestoredSnapshot resolveSnapshot(String snapshotIdentifier, String snapshotClusterIdentifier,
            String snapshotArn, String authorizationHeader) {
        boolean hasIdentifier = snapshotIdentifier != null && !snapshotIdentifier.isBlank();
        boolean hasArn = snapshotArn != null && !snapshotArn.isBlank();
        if (hasIdentifier && hasArn) {
            throw new AwsException("InvalidParameterCombination",
                    "You must specify either SnapshotIdentifier or SnapshotArn, but not both.", 400);
        }
        if (hasIdentifier) {
            return new RestoredSnapshot(snapshotClusterIdentifier, snapshotIdentifier);
        }
        if (!hasArn) {
            throw new AwsException("InvalidParameterValue", "SnapshotIdentifier or SnapshotArn is required", 400);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(snapshotArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue", "Invalid SnapshotArn: " + snapshotArn, 400);
        }
        // arn:aws:redshift:<region>:<account>:snapshot:<clusterIdentifier>/<snapshotIdentifier>
        String resource = arn.resource();
        int slash = resource.lastIndexOf('/');
        if (!"redshift".equals(arn.service()) || !resource.startsWith("snapshot:")
                || slash < 0 || slash == resource.length() - 1) {
            throw new AwsException("InvalidParameterValue", "Invalid SnapshotArn: " + snapshotArn, 400);
        }
        // An ARN from another region must not match a local snapshot by name. One from another account names that
        // account's snapshot, which the service checks was shared with the caller.
        String requestRegion = regionResolver.resolveRegionFromAuth(authorizationHeader);
        if (!arn.region().equals(requestRegion)
                || !arn.partition().equals(regionResolver.partitionForRegion(requestRegion))) {
            throw new AwsException("ClusterSnapshotNotFound", "Snapshot " + snapshotArn + " not found", 404);
        }
        String owner = arn.accountId().equals(regionResolver.getAccountId()) ? null : arn.accountId();
        String cluster = resource.substring("snapshot:".length(), slash);
        if (cluster.isBlank() || snapshotClusterIdentifier != null && !snapshotClusterIdentifier.isBlank()
                && !snapshotClusterIdentifier.equals(cluster)) {
            throw new AwsException("ClusterSnapshotNotFound", "Snapshot " + snapshotArn + " not found", 404);
        }
        return new RestoredSnapshot(cluster, resource.substring(slash + 1), owner);
    }

    private String buildSnapshotXml(Snapshot snapshot) {
        return buildSnapshotXml(snapshot, regionResolver.getAccountId());
    }

    private String buildSnapshotXml(Snapshot snapshot, String ownerAccount) {
        // Both are absent on snapshots persisted before these fields existed; omit them.
        String createTime = snapshot.getSnapshotCreateTime() != null
                ? DateTimeFormatter.ISO_INSTANT.format(snapshot.getSnapshotCreateTime())
                : null;
        XmlBuilder builder = new XmlBuilder()
            .start("Snapshot")
            .elem("SnapshotIdentifier", snapshot.getSnapshotIdentifier())
            .elem("ClusterIdentifier", snapshot.getClusterIdentifier())
            .elem("SnapshotArn", snapshot.getSnapshotArn())
            .elem("SnapshotCreateTime", createTime)
            .elem("SnapshotType", snapshot.getSnapshotType())
            .elem("ManualSnapshotRetentionPeriod", snapshot.getManualSnapshotRetentionPeriod().toString())
            .elem("Status", snapshot.getStatus())
            .elem("NumberOfNodes", String.valueOf(snapshot.getNumberOfNodes()))
            .elem("Port", String.valueOf(snapshot.getPort()))
            .elem("MasterUsername", snapshot.getMasterUsername())
            .elem("SourceRegion", snapshot.getSourceRegion())
            .elem("OwnerAccount", ownerAccount)
            .start("AccountsWithRestoreAccess");
        for (String account : snapshot.getAccountsWithRestoreAccess()) {
            builder.start("AccountWithRestoreAccess").elem("AccountId", account).end("AccountWithRestoreAccess");
        }
        builder.end("AccountsWithRestoreAccess");
        if (snapshot.getKmsKeyId() != null) {
            builder.elem("Encrypted", "true").elem("KmsKeyId", snapshot.getKmsKeyId());
        }
        return builder.raw(tagsXml(snapshot.getTags())).end("Snapshot").build();
    }

    private Response clusterResponse(String operation, Cluster cluster) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .raw(buildClusterXml(cluster))
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    // Create/ModifySnapshotSchedule return the SnapshotSchedule members directly inside the Result.
    private Response snapshotScheduleResponse(String operation, SnapshotSchedule schedule) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .raw(buildSnapshotScheduleFields(schedule))
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    /**
     * The members a Create or ModifyScheduledAction request carries; a member left out stays null.
     * TargetAction is a union of which exactly one member may be set; the service says which it supports.
     */
    private static ScheduledAction scheduledActionRequest(MultivaluedMap<String, String> params) {
        ScheduledAction request = new ScheduledAction();
        request.setScheduledActionName(requireParam(params, "ScheduledActionName"));
        request.setIamRole(params.getFirst("IamRole"));
        request.setSchedule(params.getFirst("Schedule"));
        request.setDescription(params.getFirst("ScheduledActionDescription"));
        request.setStartTime(timestampParam(params, "StartTime"));
        request.setEndTime(timestampParam(params, "EndTime"));
        Boolean enable = booleanParam(params, "Enable");
        if (enable != null) {
            request.setEnabled(enable);
        }
        List<String> targets = params.keySet().stream()
                .filter(key -> key.startsWith("TargetAction."))
                .map(key -> key.substring("TargetAction.".length()).split("\\.")[0])
                .distinct()
                .toList();
        if (targets.size() > 1) {
            throw new AwsException("InvalidScheduledAction", "TargetAction must set exactly one member.", 400);
        }
        if (!targets.isEmpty()) {
            String type = targets.get(0);
            String prefix = "TargetAction." + type + ".";
            request.setTargetActionType(type);
            request.setClusterIdentifier(requireParam(params, prefix + "ClusterIdentifier"));
            if (ScheduledAction.RESIZE_CLUSTER.equals(type)) {
                request.setResizeClusterType(optionalNonBlankParam(params, prefix + "ClusterType"));
                request.setResizeNodeType(optionalNonBlankParam(params, prefix + "NodeType"));
                request.setResizeNumberOfNodes(intParam(params, prefix + "NumberOfNodes"));
                request.setResizeClassic(booleanParam(params, prefix + "Classic"));
                request.setResizeReservedNodeId(optionalNonBlankParam(params, prefix + "ReservedNodeId"));
                request.setResizeTargetReservedNodeOfferingId(
                        optionalNonBlankParam(params, prefix + "TargetReservedNodeOfferingId"));
            }
        }
        return request;
    }

    private static String optionalNonBlankParam(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        return value == null || value.isBlank() ? null : value;
    }

    private Response describeScheduledActionsResponse(MultivaluedMap<String, String> params) {
        List<String> clusterIdentifiers = new ArrayList<>();
        List<String> iamRoles = new ArrayList<>();
        for (AwsQueryLists.IndexedMember filter : AwsQueryLists.members(params, "Filters", "ScheduledActionFilter")) {
            String name = params.getFirst(filter.prefix() + ".Name");
            List<String> values = AwsQueryLists.values(params, filter.prefix() + ".Values", "item");
            if ("cluster-identifier".equals(name)) {
                clusterIdentifiers.addAll(values);
            } else if ("iam-role".equals(name)) {
                iamRoles.addAll(values);
            } else {
                throw new AwsException("InvalidParameterValue",
                        "Filter name must be cluster-identifier or iam-role.", 400);
            }
        }
        PaginatedResult<ScheduledAction> page = scheduledActions.describeScheduledActions(
                params.getFirst("ScheduledActionName"), params.getFirst("TargetActionType"),
                timestampParam(params, "StartTime"), timestampParam(params, "EndTime"),
                booleanParam(params, "Active"),
                clusterIdentifiers, iamRoles,
                intParam(params, "MaxRecords"), params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeScheduledActionsResponse")
                  .start("DescribeScheduledActionsResult")
                    .start("ScheduledActions");
        for (ScheduledAction scheduledAction : page.items()) {
            xml.start("ScheduledAction").raw(buildScheduledActionFields(scheduledAction)).end("ScheduledAction");
        }
        xml.end("ScheduledActions");
        if (page.nextToken() != null) {
            xml.elem("Marker", page.nextToken());
        }
        String body = xml
                  .end("DescribeScheduledActionsResult")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end("DescribeScheduledActionsResponse")
                .build();
        return Response.ok(body).type(MediaType.APPLICATION_XML).build();
    }

    // Create/ModifyScheduledAction return the ScheduledAction members directly inside the Result.
    private Response scheduledActionResponse(String operation, ScheduledAction scheduledAction) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .raw(buildScheduledActionFields(scheduledAction))
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private String buildScheduledActionFields(ScheduledAction scheduledAction) {
        XmlBuilder xml = new XmlBuilder()
                .elem("ScheduledActionName", scheduledAction.getScheduledActionName())
                .start("TargetAction")
                  .start(scheduledAction.getTargetActionType())
                    .elem("ClusterIdentifier", scheduledAction.getClusterIdentifier());
        if (ScheduledAction.RESIZE_CLUSTER.equals(scheduledAction.getTargetActionType())) {
            if (scheduledAction.getResizeClusterType() != null) {
                xml.elem("ClusterType", scheduledAction.getResizeClusterType());
            }
            if (scheduledAction.getResizeNodeType() != null) {
                xml.elem("NodeType", scheduledAction.getResizeNodeType());
            }
            if (scheduledAction.getResizeNumberOfNodes() != null) {
                xml.elem("NumberOfNodes", String.valueOf(scheduledAction.getResizeNumberOfNodes()));
            }
            if (scheduledAction.getResizeClassic() != null) {
                xml.elem("Classic", String.valueOf(scheduledAction.getResizeClassic()));
            }
            if (scheduledAction.getResizeReservedNodeId() != null) {
                xml.elem("ReservedNodeId", scheduledAction.getResizeReservedNodeId());
            }
            if (scheduledAction.getResizeTargetReservedNodeOfferingId() != null) {
                xml.elem("TargetReservedNodeOfferingId", scheduledAction.getResizeTargetReservedNodeOfferingId());
            }
        }
        xml.end(scheduledAction.getTargetActionType())
                .end("TargetAction")
                .elem("Schedule", scheduledAction.getSchedule())
                .elem("IamRole", scheduledAction.getIamRole());
        if (scheduledAction.getDescription() != null) {
            xml.elem("ScheduledActionDescription", scheduledAction.getDescription());
        }
        xml.elem("State", scheduledAction.isEnabled() ? "ACTIVE" : "DISABLED");
        xml.start("NextInvocations");
        for (Instant invocation : scheduledActions.upcomingInvocations(scheduledAction, 5)) {
            xml.elem("ScheduledActionTime", DateTimeFormatter.ISO_INSTANT.format(invocation));
        }
        xml.end("NextInvocations");
        if (scheduledAction.getStartTime() != null) {
            xml.elem("StartTime", DateTimeFormatter.ISO_INSTANT.format(scheduledAction.getStartTime()));
        }
        if (scheduledAction.getEndTime() != null) {
            xml.elem("EndTime", DateTimeFormatter.ISO_INSTANT.format(scheduledAction.getEndTime()));
        }
        return xml.build();
    }

    private Response describeUsageLimitsResponse(MultivaluedMap<String, String> params) {
        PaginatedResult<UsageLimit> page = usageLimits.describeUsageLimits(
                params.getFirst("UsageLimitId"), params.getFirst("ClusterIdentifier"), params.getFirst("FeatureType"),
                memberList(params, "TagKeys"), memberList(params, "TagValues"),
                intParam(params, "MaxRecords"), params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeUsageLimitsResponse")
                  .start("DescribeUsageLimitsResult")
                    .start("UsageLimits");
        for (UsageLimit limit : page.items()) {
            xml.start("member").raw(buildUsageLimitFields(limit)).end("member");
        }
        xml.end("UsageLimits");
        if (page.nextToken() != null) {
            xml.elem("Marker", page.nextToken());
        }
        String body = xml
                  .end("DescribeUsageLimitsResult")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end("DescribeUsageLimitsResponse")
                .build();
        return Response.ok(body).type(MediaType.APPLICATION_XML).build();
    }

    // Create/ModifyUsageLimit return the UsageLimit members directly inside the Result.
    private static Response usageLimitResponse(String operation, UsageLimit limit) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .raw(buildUsageLimitFields(limit))
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private static String buildUsageLimitFields(UsageLimit limit) {
        return new XmlBuilder()
                .elem("UsageLimitId", limit.getUsageLimitId())
                .elem("ClusterIdentifier", limit.getClusterIdentifier())
                .elem("FeatureType", limit.getFeatureType())
                .elem("LimitType", limit.getLimitType())
                .elem("Amount", limit.getAmount())
                .elem("Period", limit.getPeriod())
                .elem("BreachAction", limit.getBreachAction())
                .raw(tagsXml(limit.getTags()))
                .build();
    }

    private Response describeEndpointAccessResponse(MultivaluedMap<String, String> params) {
        PaginatedResult<EndpointAccess> page = endpointAccess.describeEndpointAccess(
                params.getFirst("ClusterIdentifier"), params.getFirst("ResourceOwner"),
                params.getFirst("EndpointName"), params.getFirst("VpcId"),
                intParam(params, "MaxRecords"), params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeEndpointAccessResponse")
                  .start("DescribeEndpointAccessResult")
                    .start("EndpointAccessList");
        for (EndpointAccess endpoint : page.items()) {
            xml.start("member").raw(buildEndpointAccessFields(endpoint)).end("member");
        }
        xml.end("EndpointAccessList");
        if (page.nextToken() != null) {
            xml.elem("Marker", page.nextToken());
        }
        String body = xml
                  .end("DescribeEndpointAccessResult")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end("DescribeEndpointAccessResponse")
                .build();
        return Response.ok(body).type(MediaType.APPLICATION_XML).build();
    }

    // Create/Modify/DeleteEndpointAccess return the EndpointAccess members directly inside the Result.
    private static Response endpointAccessResponse(String operation, EndpointAccess endpoint) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .raw(buildEndpointAccessFields(endpoint))
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private static String buildEndpointAccessFields(EndpointAccess endpoint) {
        XmlBuilder xml = new XmlBuilder()
                .elem("ClusterIdentifier", endpoint.getClusterIdentifier())
                .elem("ResourceOwner", endpoint.getResourceOwner())
                .elem("SubnetGroupName", endpoint.getSubnetGroupName())
                .elem("EndpointStatus", endpoint.getEndpointStatus())
                .elem("EndpointName", endpoint.getEndpointName())
                .elem("EndpointCreateTime", DateTimeFormatter.ISO_INSTANT.format(endpoint.getEndpointCreateTime()));
        if (endpoint.getPort() != null) {
            xml.elem("Port", endpoint.getPort());
        }
        xml.elem("Address", endpoint.getAddress())
                .start("VpcSecurityGroups");
        for (String securityGroupId : endpoint.getVpcSecurityGroupIds()) {
            xml.start("VpcSecurityGroup")
                    .elem("VpcSecurityGroupId", securityGroupId)
                    .elem("Status", "active")
                    .end("VpcSecurityGroup");
        }
        xml.end("VpcSecurityGroups")
                .start("VpcEndpoint")
                .elem("VpcEndpointId", endpoint.getVpcEndpointId())
                .elem("VpcId", endpoint.getVpcId())
                .start("NetworkInterfaces");
        for (EndpointAccess.NetworkInterface networkInterface : endpoint.getNetworkInterfaces()) {
            xml.start("NetworkInterface")
                    .elem("NetworkInterfaceId", networkInterface.networkInterfaceId())
                    .elem("SubnetId", networkInterface.subnetId())
                    .elem("AvailabilityZone", networkInterface.availabilityZone())
                    .end("NetworkInterface");
        }
        return xml.end("NetworkInterfaces").end("VpcEndpoint").build();
    }

    private Response describeEndpointAuthorizationResponse(MultivaluedMap<String, String> params) {
        boolean grantee = Boolean.TRUE.equals(booleanParam(params, "Grantee"));
        PaginatedResult<EndpointAuthorization> page = endpointAccess.describeEndpointAuthorization(
                params.getFirst("ClusterIdentifier"), params.getFirst("Account"), grantee,
                intParam(params, "MaxRecords"), params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeEndpointAuthorizationResponse")
                  .start("DescribeEndpointAuthorizationResult")
                    .start("EndpointAuthorizationList");
        for (EndpointAuthorization authorization : page.items()) {
            xml.start("member").raw(buildEndpointAuthorizationFields(authorization)).end("member");
        }
        xml.end("EndpointAuthorizationList");
        if (page.nextToken() != null) {
            xml.elem("Marker", page.nextToken());
        }
        String body = xml
                  .end("DescribeEndpointAuthorizationResult")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end("DescribeEndpointAuthorizationResponse")
                .build();
        return Response.ok(body).type(MediaType.APPLICATION_XML).build();
    }

    // AuthorizeEndpointAccess and RevokeEndpointAccess return EndpointAuthorization members directly in the Result.
    private static Response endpointAuthorizationResponse(String operation, EndpointAuthorization authorization) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .raw(buildEndpointAuthorizationFields(authorization))
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private static String buildEndpointAuthorizationFields(EndpointAuthorization authorization) {
        XmlBuilder xml = new XmlBuilder()
                .elem("Grantor", authorization.getGrantor())
                .elem("Grantee", authorization.getGrantee())
                .elem("ClusterIdentifier", authorization.getClusterIdentifier())
                .elem("AuthorizeTime", DateTimeFormatter.ISO_INSTANT.format(authorization.getAuthorizeTime()));
        if (authorization.getClusterStatus() != null) {
            xml.elem("ClusterStatus", authorization.getClusterStatus());
        }
        xml.elem("Status", authorization.getStatus())
                .elem("AllowedAllVPCs", String.valueOf(authorization.isAllowedAllVpcs()))
                .start("AllowedVPCs");
        for (String vpcId : authorization.getAllowedVpcs()) {
            xml.elem("VpcIdentifier", vpcId);
        }
        return xml.end("AllowedVPCs")
                .elem("EndpointCount", authorization.getEndpointCount())
                .build();
    }

    private static Response emptyResponse(String operation) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    // No snapshots are taken on a schedule, so NextInvocations is omitted. An association
    // takes effect immediately, hence ACTIVE.
    private String buildSnapshotScheduleFields(SnapshotSchedule schedule) {
        XmlBuilder builder = new XmlBuilder().start("ScheduleDefinitions");
        for (String definition : schedule.getScheduleDefinitions()) {
            builder.elem("ScheduleDefinition", definition);
        }
        builder.end("ScheduleDefinitions")
            .elem("ScheduleIdentifier", schedule.getScheduleIdentifier())
            .elem("ScheduleDescription", schedule.getScheduleDescription())
            .raw(tagsXml(schedule.getTags()));
        List<String> associated = service.clustersUsingSnapshotSchedule(schedule.getScheduleIdentifier());
        builder.elem("AssociatedClusterCount", associated.size()).start("AssociatedClusters");
        for (String clusterIdentifier : associated) {
            builder.start("ClusterAssociatedToSchedule")
                .elem("ClusterIdentifier", clusterIdentifier)
                .elem("ScheduleAssociationState", "ACTIVE")
              .end("ClusterAssociatedToSchedule");
        }
        return builder.end("AssociatedClusters").build();
    }

    private Response loggingStatusResponse(String operation, Cluster cluster) {
        String xml = new XmlBuilder()
                .start(operation + "Response")
                  .start(operation + "Result")
                    .raw(buildLoggingStatusXml(cluster))
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private String buildLoggingStatusXml(Cluster cluster) {
        String lastSuccessful = cluster.getLastSuccessfulDeliveryTime() != null
                ? DateTimeFormatter.ISO_INSTANT.format(cluster.getLastSuccessfulDeliveryTime())
                : null;
        String lastFailure = cluster.getLastFailureTime() != null
                ? DateTimeFormatter.ISO_INSTANT.format(cluster.getLastFailureTime())
                : null;
        XmlBuilder builder = new XmlBuilder()
            .elem("LoggingEnabled", cluster.isLoggingEnabled())
            .elem("BucketName", cluster.getLoggingBucketName())
            .elem("S3KeyPrefix", cluster.getLoggingS3KeyPrefix())
            .elem("LastSuccessfulDeliveryTime", lastSuccessful)
            .elem("LastFailureTime", lastFailure)
            .elem("LastFailureMessage", cluster.getLastFailureMessage())
            .elem("LogDestinationType", cluster.getLoggingDestinationType());
        if (cluster.getLoggingExports() != null) {
            builder.start("LogExports");
            for (String export : cluster.getLoggingExports()) {
                builder.elem("member", export);
            }
            builder.end("LogExports");
        }
        if ("s3table".equalsIgnoreCase(cluster.getLoggingDestinationType())) {
            builder.start("S3Tables");
            List<String> exports = cluster.getLoggingExports();
            if (exports != null && !exports.isEmpty()) {
                builder.start("S3Tables");
                for (String export : exports) {
                    builder.elem("member", export);
                }
                builder.end("S3Tables");
            }
            if (cluster.getLoggingS3TableGranularity() != null) {
                builder.elem("S3TableGranularity", cluster.getLoggingS3TableGranularity());
            }
            builder.elem("EnabledAll", exports == null || exports.isEmpty() || exports.contains("all"));
            builder.end("S3Tables");
        }
        return builder.build();
    }

    private String buildClusterParameterGroupXml(ClusterParameterGroup group) {
        return new XmlBuilder()
            .start("ClusterParameterGroup")
            .elem("ParameterGroupName", group.getParameterGroupName())
            .elem("ParameterGroupFamily", group.getParameterGroupFamily())
            .elem("Description", group.getDescription())
            .raw(tagsXml(group.getTags()))
            .end("ClusterParameterGroup").build();
    }

    private String buildClusterSubnetGroupXml(ClusterSubnetGroup group) {
        XmlBuilder builder = new XmlBuilder()
            .start("ClusterSubnetGroup")
            .elem("ClusterSubnetGroupName", group.getClusterSubnetGroupName())
            .elem("Description", group.getDescription())
            .elem("VpcId", group.getVpcId())
            .elem("SubnetGroupStatus", "Complete")
            .start("Subnets");
        Map<String, String> zones = group.getSubnetZones() == null ? Map.of() : group.getSubnetZones();
        for (String subnetId : group.getSubnetIds()) {
            builder.start("Subnet").elem("SubnetIdentifier", subnetId);
            if (zones.get(subnetId) != null) {
                builder.start("SubnetAvailabilityZone").elem("Name", zones.get(subnetId)).end("SubnetAvailabilityZone");
            }
            builder.elem("SubnetStatus", "Active").end("Subnet");
        }
        return builder.end("Subnets").raw(tagsXml(group.getTags())).end("ClusterSubnetGroup").build();
    }

    private Response eventSubscriptionResponse(String operation, EventSubscription subscription) {
        String xml = new XmlBuilder()
                .start(operation + "Response", AwsNamespaces.REDSHIFT)
                  .start(operation + "Result")
                    .raw(buildEventSubscriptionXml(subscription))
                  .end(operation + "Result")
                  .start("ResponseMetadata")
                    .elem("RequestId", "test-req-id")
                  .end("ResponseMetadata")
                .end(operation + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private String buildEventSubscriptionXml(EventSubscription subscription) {
        XmlBuilder builder = new XmlBuilder()
                .start("EventSubscription")
                .elem("Severity", subscription.getSeverity())
                .elem("CustSubscriptionId", subscription.getCustSubscriptionId());
        if (subscription.getSourceType() != null) {
            builder.elem("SourceType", subscription.getSourceType());
        }
        builder.elem("SnsTopicArn", subscription.getSnsTopicArn())
                .start("SourceIdsList");
        for (String sourceId : subscription.getSourceIdsList()) {
            builder.elem("SourceId", sourceId);
        }
        builder.end("SourceIdsList").start("EventCategoriesList");
        for (String category : subscription.getEventCategoriesList()) {
            builder.elem("EventCategory", category);
        }
        return builder.end("EventCategoriesList")
                .elem("SubscriptionCreationTime", EVENT_TIMESTAMP.format(subscription.getSubscriptionCreationTime()))
                .elem("Enabled", String.valueOf(subscription.isEnabled()))
                .raw(tagsXml(subscription.getTags()))
                .elem("Status", subscription.getStatus())
                .elem("CustomerAwsId", subscription.getCustomerAwsId())
                .end("EventSubscription").build();
    }

    private String buildEventXml(RedshiftEvent event) {
        XmlBuilder builder = new XmlBuilder()
                .start("Event")
                .elem("Date", EVENT_TIMESTAMP.format(event.getDate()))
                .elem("Severity", event.getSeverity())
                .elem("EventId", event.getEventId())
                .elem("SourceIdentifier", event.getSourceIdentifier())
                .elem("SourceType", event.getSourceType())
                .start("EventCategories");
        for (String category : event.getEventCategories()) {
            builder.elem("EventCategory", category);
        }
        return builder.end("EventCategories")
                .elem("Message", event.getMessage())
                .end("Event").build();
    }

    private static String tableRestoreStatusXml(TableRestoreStatus status) {
        XmlBuilder xml = new XmlBuilder().start("TableRestoreStatus")
                .elem("TableRestoreRequestId", status.getTableRestoreRequestId())
                .elem("Status", status.getStatus())
                .elem("Message", status.getMessage())
                .elem("RequestTime", status.getRequestTime() == null ? null
                        : DateTimeFormatter.ISO_INSTANT.format(status.getRequestTime()))
                .elem("ClusterIdentifier", status.getClusterIdentifier())
                .elem("SnapshotIdentifier", status.getSnapshotIdentifier())
                .elem("SourceDatabaseName", status.getSourceDatabaseName())
                .elem("SourceSchemaName", status.getSourceSchemaName())
                .elem("SourceTableName", status.getSourceTableName())
                .elem("TargetDatabaseName", status.getTargetDatabaseName())
                .elem("TargetSchemaName", status.getTargetSchemaName())
                .elem("NewTableName", status.getNewTableName());
        if (status.getProgressInMegaBytes() != null) {
            xml.elem("ProgressInMegaBytes", status.getProgressInMegaBytes());
        }
        if (status.getTotalDataInMegaBytes() != null) {
            xml.elem("TotalDataInMegaBytes", status.getTotalDataInMegaBytes());
        }
        return xml.end("TableRestoreStatus").build();
    }

    private static Boolean booleanParam(MultivaluedMap<String, String> params, String name) {
        String raw = params.getFirst(name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (!"true".equalsIgnoreCase(raw) && !"false".equalsIgnoreCase(raw)) {
            throw new AwsException("InvalidParameterValue", name + " must be true or false.", 400);
        }
        return Boolean.valueOf(raw);
    }

    private static List<String> optionalEventList(MultivaluedMap<String, String> params, String name) {
        return params.keySet().stream().anyMatch(key -> key.equals(name) || key.startsWith(name + "."))
                ? memberList(params, name) : null;
    }

    /** ISO 8601 as the SDKs send it, with or without seconds, or epoch seconds. */
    private static Instant timestampParam(MultivaluedMap<String, String> params, String name) {
        String raw = params.getFirst(name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (DateTimeParseException e) {
            try {
                return Instant.ofEpochMilli(new BigDecimal(raw).movePointRight(3).longValueExact());
            } catch (NumberFormatException | ArithmeticException ignored) {
                // Neither form: the ISO 8601 failure below names the parameter.
                throw new AwsException("InvalidParameterValue", name + " must be an ISO 8601 timestamp.", 400);
            }
        }
    }

    private String buildSnapshotCopyGrantXml(SnapshotCopyGrant grant) {
        XmlBuilder builder = new XmlBuilder()
            .start("SnapshotCopyGrant")
            .elem("SnapshotCopyGrantName", grant.getSnapshotCopyGrantName())
            .elem("KmsKeyId", grant.getKmsKeyId());

        if (grant.getTags() != null && !grant.getTags().isEmpty()) {
            builder.raw(tagsXml(grant.getTags()));
        }

        return builder.end("SnapshotCopyGrant").build();
    }

    private String buildParameterXml(Parameter param) {
        XmlBuilder builder = new XmlBuilder()
            .start("Parameter")
            .elem("ParameterName", param.getParameterName())
            .elem("ParameterValue", param.getParameterValue());

        if (param.getDescription() != null) {
            builder.elem("Description", param.getDescription());
        }
        if (param.getDataType() != null) {
            builder.elem("DataType", param.getDataType());
        }
        builder.elem("Source", param.getSource());
        return builder.end("Parameter").build();
    }


    /**
     * Renders one integration. {@code Errors} is emitted even when empty, which is what a live
     * integration returns, and {@code Status} stays lower case for the same reason.
     */
    private String buildIntegrationXml(Integration integration, boolean includeErrors) {
        XmlBuilder builder = new XmlBuilder()
                .elem("IntegrationArn", integration.getIntegrationArn())
                .elem("IntegrationName", integration.getIntegrationName())
                .elem("SourceArn", integration.getSourceArn())
                .elem("TargetArn", integration.getTargetArn())
                .elem("Status", integration.getStatus())
                .elem("CreateTime", integration.getCreateTime());
        if (integration.getSourceType() != null) {
            builder.elem("SourceType", integration.getSourceType());
        }
        if (integration.getDescription() != null) {
            builder.elem("Description", integration.getDescription());
        }
        if (integration.getKmsKeyId() != null) {
            builder.elem("KMSKeyId", integration.getKmsKeyId());
        }
        if (integration.getAdditionalEncryptionContext() != null
                && !integration.getAdditionalEncryptionContext().isEmpty()) {
            builder.start("AdditionalEncryptionContext");
            for (Map.Entry<String, String> entry : integration.getAdditionalEncryptionContext().entrySet()) {
                builder.start("entry")
                    .elem("key", entry.getKey())
                    .elem("value", entry.getValue())
                  .end("entry");
            }
            builder.end("AdditionalEncryptionContext");
        }
        if (includeErrors) {
            builder.start("Errors").end("Errors");
        }
        if (integration.getTags() != null && !integration.getTags().isEmpty()) {
            builder.raw(tagsXml(integration.getTags()));
        }
        return builder.build();
    }

    private static String tagsXml(Map<String, String> tags) {
        XmlBuilder builder = new XmlBuilder().start("Tags");
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            builder.start("Tag").elem("Key", tag.getKey()).elem("Value", tag.getValue()).end("Tag");
        }
        return builder.end("Tags").build();
    }

    /**
     * Reads the {@code TagList.Tag.N.Key} / {@code .Value} pairs of a Query request.
     *
     * <p>The member is {@code TagList}, not {@code Tags}: an SDK serialises the list under its own
     * member name, so reading {@code Tags.Tag.N} silently drops every tag a real client sends.
     */
    private static Map<String, String> tagMap(MultivaluedMap<String, String> params) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (String key : params.keySet()) {
            if (key.matches("TagList\\.Tag\\.\\d+\\.Key")) {
                String value = params.getFirst(key.replaceAll("\\.Key$", ".Value"));
                String name = params.getFirst(key);
                if (name != null && !name.isBlank()) {
                    tags.put(name, value == null ? "" : value);
                }
            }
        }
        return tags;
    }

    /** Reads an {@code AdditionalEncryptionContext.entry.N.key} / {@code .value} map. */
    private static Map<String, String> encryptionContextMap(MultivaluedMap<String, String> params) {
        Map<String, String> context = new LinkedHashMap<>();
        for (String key : params.keySet()) {
            if (key.matches("AdditionalEncryptionContext\\.entry\\.\\d+\\.key")) {
                String value = params.getFirst(key.replaceAll("\\.key$", ".value"));
                String name = params.getFirst(key);
                if (name != null && !name.isBlank()) {
                    context.put(name, value == null ? "" : value);
                }
            }
        }
        return context;
    }

    /** Reads {@code Filters.DescribeIntegrationsFilter.N.Name} and its {@code Values.Value.M} list. */
    private static List<RedshiftService.IntegrationFilter> integrationFilters(MultivaluedMap<String, String> params) {
        Map<String, RedshiftService.IntegrationFilter> byIndex = new LinkedHashMap<>();
        for (String key : params.keySet()) {
            Matcher matcher = FILTER_NAME.matcher(key);
            if (!matcher.matches()) {
                continue;
            }
            String index = matcher.group(1);
            String name = params.getFirst(key);
            List<String> values = params.keySet().stream()
                    .filter(candidate -> candidate.matches(
                            "Filters\\.DescribeIntegrationsFilter\\." + index + "\\.Values\\.Value\\.\\d+"))
                    .sorted(Comparator.comparingInt(AwsQueryLists::memberIndex))
                    .map(params::getFirst)
                    .toList();
            byIndex.put(index, new RedshiftService.IntegrationFilter(name, values));
        }
        return List.copyOf(byIndex.values());
    }

    private static Integer intParam(MultivaluedMap<String, String> params, String name) {
        return integerParam(params, name, Integer::valueOf);
    }

    private static Long longParam(MultivaluedMap<String, String> params, String name) {
        return integerParam(params, name, Long::valueOf);
    }

    /** A whole-number parameter read with {@code parse}, null when the request leaves it out. */
    private static <T extends Number> T integerParam(MultivaluedMap<String, String> params, String name,
                                                     Function<String, T> parse) {
        String raw = params.getFirst(name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return parse.apply(raw);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " must be an integer.", 400);
        }
    }

    private static List<String> memberList(MultivaluedMap<String, String> params, String baseName) {
        String member = memberName(baseName);
        // Blank TagValues filter for that literal value; blank VpcIds must reach validation instead of
        // silently widening AuthorizeEndpointAccess to all VPCs or RevokeEndpointAccess to a full revoke.
        return "TagValues".equals(baseName) || "VpcIds".equals(baseName)
                ? AwsQueryLists.sentValues(params, baseName, member)
                : AwsQueryLists.values(params, baseName, member);
    }

    /**
     * The name the list {@code baseName}'s shape gives its members, which the real Redshift SDK sends
     * ("SubnetIds.SubnetIdentifier.N", not "SubnetIds.member.N"), or null for a list whose shape names none.
     */
    private static String memberName(String baseName) {
        return switch (baseName) {
            case "SubnetIds" -> "SubnetIdentifier";
            case "VpcIds" -> "VpcIdentifier";
            case "VpcSecurityGroupIds" -> "VpcSecurityGroupId";
            case "IamRoles", "AddIamRoles", "RemoveIamRoles" -> "IamRoleArn";
            case "TagKeys" -> "TagKey";
            case "TagValues" -> "TagValue";
            case "SourceIds" -> "SourceId";
            case "EventCategories" -> "EventCategory";
            case "ScheduleDefinitions" -> "ScheduleDefinition";
            case "DbGroups" -> "DbGroup";
            default -> null;
        };
    }

    private static List<Parameter> parseParameters(MultivaluedMap<String, String> params) {
        Map<String, Parameter> parsed = new LinkedHashMap<>();
        for (String key : params.keySet().stream().sorted().toList()) {
            if ("Parameters".equals(key)) {
                if (!"".equals(params.getFirst(key))) {
                    throw new AwsException("InvalidParameterValue", "Parameters must be an indexed list or empty.", 400);
                }
                continue;
            }
            if (!key.startsWith("Parameters.")) {
                continue;
            }
            if (!key.matches("Parameters\\.(?:member|Parameter)\\.[1-9]\\d*\\.[A-Za-z]+")) {
                throw new AwsException("InvalidParameterValue", "Invalid Parameters member: " + key, 400);
            }
            String prefix = key.substring(0, key.lastIndexOf('.'));
            String name = params.getFirst(prefix + ".ParameterName");
            if (name == null || name.isBlank()) {
                throw new AwsException("InvalidParameterValue", "Each parameter must have a ParameterName.", 400);
            }
            parsed.putIfAbsent(prefix, new Parameter(name, params.getFirst(prefix + ".ParameterValue")));
        }
        return parsed.entrySet().stream()
                .sorted(Comparator.comparingInt(entry -> AwsQueryLists.memberIndex(entry.getKey())))
                .map(Map.Entry::getValue).toList();
    }

    private static Map<String, String> parseTags(MultivaluedMap<String, String> params) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (AwsQueryLists.IndexedMember tag : AwsQueryLists.members(params, "Tags", "Tag")) {
            String key = params.getFirst(tag.prefix() + ".Key");
            if (key != null) {
                tags.put(key, Objects.requireNonNullElse(params.getFirst(tag.prefix() + ".Value"), ""));
            }
        }
        return tags;
    }

    private static Integer parseOptionalInteger(MultivaluedMap<String, String> params, String parameterName) {
        String value = params.getFirst(parameterName);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", parameterName + " must be an integer.", 400);
        }
    }
}
