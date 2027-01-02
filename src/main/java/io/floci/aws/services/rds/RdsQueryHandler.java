package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RdsFamilyQuerySupport;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerRejectedException;
import io.floci.aws.services.docdb.DocDbQueryHandler;
import io.floci.aws.services.neptune.NeptuneQueryHandler;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.rds.model.BlueGreenDeployment;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterAutomatedBackup;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.services.rds.model.DbClusterMonitoringSettings;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceAutomatedBackup;
import io.floci.aws.services.rds.model.DbInstanceScalingChanges;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import io.floci.aws.services.rds.model.DbProxyEndpoint;
import io.floci.aws.services.rds.model.DbProxyTarget;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import io.floci.aws.services.rds.model.DbRoleAssociation;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.aws.services.rds.model.EventSubscription;
import io.floci.aws.services.rds.model.ExportTask;
import io.floci.aws.services.rds.model.GlobalCluster;
import io.floci.aws.services.rds.model.GlobalClusterMember;
import io.floci.aws.services.rds.model.Integration;
import io.floci.aws.services.rds.model.LogExportChanges;
import io.floci.aws.services.rds.model.OptionGroup;
import io.floci.aws.services.rds.model.OptionGroupOption;
import io.floci.aws.services.rds.model.PointInTimeRestoreRequest;
import io.floci.aws.services.rds.model.RdsEvent;
import io.floci.aws.services.rds.model.ReadReplicaRequest;
import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Query-protocol handler for all RDS actions (form-encoded POST, XML response).
 */
@ApplicationScoped
public class RdsQueryHandler {

    /** The botocore client RDS's API is modeled as, which its responses are written by. */
    static final String CLIENT = "rds";

    // Route 53 resolves aliases by DNS name; use the captured us-east-1 zone when no regional fact exists.
    private static final String UNSOURCED_RDS_HOSTED_ZONE_ID = "Z2R2ITUGPM61AM"; // partition-literal: RDS fallback for uncaptured regions

    private static final Logger LOG = Logger.getLogger(RdsQueryHandler.class);

    private final RdsService service;
    private final RdsExportTaskService exportTaskService;
    private final RdsIntegrationService integrationService;
    private final DocDbQueryHandler docDbQueryHandler;
    private final NeptuneQueryHandler neptuneQueryHandler;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;

    @Inject
    public RdsQueryHandler(RdsService service, RdsExportTaskService exportTaskService,
                           RdsIntegrationService integrationService, EmulatorConfig config,
                           RegionResolver regionResolver, DocDbQueryHandler docDbQueryHandler,
                           NeptuneQueryHandler neptuneQueryHandler) {
        this.exportTaskService = exportTaskService;
        this.integrationService = integrationService;
        this.docDbQueryHandler = docDbQueryHandler;
        this.neptuneQueryHandler = neptuneQueryHandler;
        this.service = service;
        this.config = config;
        this.regionResolver = regionResolver;
    }

    public Response handle(String action, MultivaluedMap<String, String> params) {
        return handle(action, params, null);
    }

    public Response handle(String action, MultivaluedMap<String, String> params, String region) {
        LOG.infov("RDS action: {0}", action);
        try {
            return switch (action) {
                case "CreateDBInstance" -> handleCreateDbInstance(params, region);
                case "DescribeDBInstances" -> handleDescribeDbInstances(params, region);
                case "DeleteDBInstance" -> handleDeleteDbInstance(params, region);
                case "ModifyDBInstance" -> handleModifyDbInstance(params, region);
                case "RebootDBInstance" -> handleRebootDbInstance(params, region);
                case "StopDBInstance" -> handleStopDbInstance(params, region);
                case "StartDBInstance" -> handleStartDbInstance(params, region);
                case "StopDBCluster" -> handleStopDbCluster(params, region);
                case "StartDBCluster" -> handleStartDbCluster(params, region);
                case "RebootDBCluster" -> handleRebootDbCluster(params, region);
                case "CreateDBInstanceReadReplica" -> handleCreateDbInstanceReadReplica(params, region);
                case "PromoteReadReplica" -> handlePromoteReadReplica(params, region);
                case "SwitchoverReadReplica" -> handleSwitchoverReadReplica(params, region);
                case "PromoteReadReplicaDBCluster" -> handlePromoteReadReplicaDbCluster(params, region);
                case "DescribeDBEngineVersions" -> handleDescribeDbEngineVersions(params);
                case "DescribeEngineDefaultParameters" -> handleDescribeEngineDefaultParameters(params,
                        "DescribeEngineDefaultParameters");
                case "DescribeEngineDefaultClusterParameters" -> handleDescribeEngineDefaultParameters(params,
                        "DescribeEngineDefaultClusterParameters");
                case "DescribeValidDBInstanceModifications" -> handleDescribeValidDbInstanceModifications(params, region);
                case "DescribeOrderableDBInstanceOptions" -> handleDescribeOrderableDbInstanceOptions(params);
                case "DescribeEvents" -> handleDescribeEvents(params, region);
                case "DescribeCertificates" -> handleDescribeCertificates(params, region);
                case "ModifyCertificates" -> handleModifyCertificates(params, region);
                case "CreateEventSubscription" -> handleCreateEventSubscription(params, region);
                case "DescribeEventSubscriptions" -> handleDescribeEventSubscriptions(params, region);
                case "DescribeEventCategories" -> handleDescribeEventCategories(params);
                case "ModifyEventSubscription" -> handleModifyEventSubscription(params, region);
                case "DeleteEventSubscription" -> handleDeleteEventSubscription(params, region);
                case "CreateDBClusterEndpoint" -> handleCreateDbClusterEndpoint(params, region);
                case "DescribeDBClusterEndpoints" -> handleDescribeDbClusterEndpoints(params, region);
                case "ModifyDBClusterEndpoint" -> handleModifyDbClusterEndpoint(params, region);
                case "DeleteDBClusterEndpoint" -> handleDeleteDbClusterEndpoint(params, region);
                case "EnableHttpEndpoint" -> handleSetHttpEndpoint("EnableHttpEndpoint", params, region, true);
                case "DisableHttpEndpoint" -> handleSetHttpEndpoint("DisableHttpEndpoint", params, region, false);
                case "DescribeDBLogFiles" -> handleDescribeDbLogFiles(params, region);
                case "DownloadDBLogFilePortion" -> handleDownloadDbLogFilePortion(params, region);
                case "AddRoleToDBCluster" -> handleAddRoleToDbCluster(params, region);
                case "RemoveRoleFromDBCluster" -> handleRemoveRoleFromDbCluster(params, region);
                case "AddRoleToDBInstance" -> handleAddRoleToDbInstance(params, region);
                case "RemoveRoleFromDBInstance" -> handleRemoveRoleFromDbInstance(params, region);
                case "AddSourceIdentifierToSubscription" ->
                        handleAddSourceIdentifierToSubscription(params, region);
                case "RemoveSourceIdentifierFromSubscription" ->
                        handleRemoveSourceIdentifierFromSubscription(params, region);
                case "CreateDBSubnetGroup" -> handleCreateDbSubnetGroup(params, region);
                case "DescribeDBSubnetGroups" -> handleDescribeDbSubnetGroups(params, region);
                case "ModifyDBSubnetGroup" -> handleModifyDbSubnetGroup(params, region);
                case "DeleteDBSubnetGroup" -> handleDeleteDbSubnetGroup(params, region);
                case "CreateDBCluster" -> handleCreateDbCluster(params, region);
                case "DescribeDBClusters" -> handleDescribeDbClusters(params, region);
                case "DeleteDBCluster" -> handleDeleteDbCluster(params, region);
                case "ModifyDBCluster" -> handleModifyDbCluster(params, region);
                case "CreateDBParameterGroup" -> handleCreateDbParameterGroup(params, region);
                case "DescribeDBParameterGroups" -> handleDescribeDbParameterGroups(params, region);
                case "DeleteDBParameterGroup" -> handleDeleteDbParameterGroup(params, region);
                case "ModifyDBParameterGroup" -> handleModifyDbParameterGroup(params, region);
                case "CopyDBParameterGroup" -> handleCopyDbParameterGroup(params, region);
                case "ResetDBParameterGroup" -> handleResetDbParameterGroup(params, region);
                case "DescribeDBParameters" -> handleDescribeDbParameters(params, region);
                case "CreateDBClusterParameterGroup" -> handleCreateDbClusterParameterGroup(params, region);
                case "DescribeDBClusterParameterGroups" -> handleDescribeDbClusterParameterGroups(params, region);
                case "DeleteDBClusterParameterGroup" -> handleDeleteDbClusterParameterGroup(params, region);
                case "ModifyDBClusterParameterGroup" -> handleModifyDbClusterParameterGroup(params, region);
                case "CopyDBClusterParameterGroup" -> handleCopyDbClusterParameterGroup(params, region);
                case "ResetDBClusterParameterGroup" -> handleResetDbClusterParameterGroup(params, region);
                case "DescribeDBClusterParameters" -> handleDescribeDbClusterParameters(params, region);
                case "CreateOptionGroup" -> handleCreateOptionGroup(params, region);
                case "CopyOptionGroup" -> handleCopyOptionGroup(params, region);
                case "DescribeOptionGroups" -> handleDescribeOptionGroups(params, region);
                case "ModifyOptionGroup" -> handleModifyOptionGroup(params, region);
                case "DeleteOptionGroup" -> handleDeleteOptionGroup(params, region);
                case "CreateDBSnapshot" -> handleCreateDbSnapshot(params, region);
                case "DeleteDBSnapshot" -> handleDeleteDbSnapshot(params, region);
                case "CopyDBSnapshot" -> handleCopyDbSnapshot(params, region);
                case "ModifyDBSnapshot" -> handleModifyDbSnapshot(params, region);
                case "RestoreDBInstanceFromDBSnapshot" -> handleRestoreDbInstanceFromDbSnapshot(params, region);
                case "RestoreDBInstanceToPointInTime" -> handleRestoreDbInstanceToPointInTime(params, region);
                case "DescribeDBInstanceAutomatedBackups" -> handleDescribeDbInstanceAutomatedBackups(params, region);
                case "DeleteDBInstanceAutomatedBackup" -> handleDeleteDbInstanceAutomatedBackup(params, region);
                case "StartDBInstanceAutomatedBackupsReplication" ->
                        handleStartDbInstanceAutomatedBackupsReplication(params, region);
                case "StopDBInstanceAutomatedBackupsReplication" ->
                        handleStopDbInstanceAutomatedBackupsReplication(params, region);
                case "DescribeDBSnapshots" -> handleDescribeDbSnapshots(params, region);
                case "DescribeDBSnapshotAttributes" -> handleDescribeDbSnapshotAttributes(params, region);
                case "ModifyDBSnapshotAttribute" -> handleModifyDbSnapshotAttribute(params, region);
                case "DescribeDBProxies" -> handleDescribeDbProxies(params, region);
                case "CreateDBProxy" -> handleCreateDbProxy(params, region);
                case "ModifyDBProxy" -> handleModifyDbProxy(params, region);
                case "DeleteDBProxy" -> handleDeleteDbProxy(params, region);
                case "CreateDBProxyEndpoint" -> handleCreateDbProxyEndpoint(params, region);
                case "DescribeDBProxyEndpoints" -> handleDescribeDbProxyEndpoints(params, region);
                case "ModifyDBProxyEndpoint" -> handleModifyDbProxyEndpoint(params, region);
                case "DeleteDBProxyEndpoint" -> handleDeleteDbProxyEndpoint(params, region);
                case "RegisterDBProxyTargets" -> handleRegisterDbProxyTargets(params, region);
                case "DeregisterDBProxyTargets" -> handleDeregisterDbProxyTargets(params, region);
                case "DescribeDBProxyTargetGroups" -> handleDescribeDbProxyTargetGroups(params, region);
                case "ModifyDBProxyTargetGroup" -> handleModifyDbProxyTargetGroup(params, region);
                case "DescribeDBProxyTargets" -> handleDescribeDbProxyTargets(params, region);
                case "DescribeDBClusterSnapshots" -> handleDescribeDbClusterSnapshots(params, region);
                case "CreateDBClusterSnapshot" -> handleCreateDbClusterSnapshot(params, region);
                case "DeleteDBClusterSnapshot" -> handleDeleteDbClusterSnapshot(params, region);
                case "CopyDBClusterSnapshot" -> handleCopyDbClusterSnapshot(params, region);
                case "RestoreDBClusterFromSnapshot" -> handleRestoreDbClusterFromSnapshot(params, region);
                case "RestoreDBClusterToPointInTime" -> handleRestoreDbClusterToPointInTime(params, region);
                case "DescribeDBClusterAutomatedBackups" -> handleDescribeDbClusterAutomatedBackups(params, region);
                case "DeleteDBClusterAutomatedBackup" -> handleDeleteDbClusterAutomatedBackup(params, region);
                case "DescribeDBClusterSnapshotAttributes" -> handleDescribeDbClusterSnapshotAttributes(params, region);
                case "ModifyDBClusterSnapshotAttribute" -> handleModifyDbClusterSnapshotAttribute(params, region);
                case "StartExportTask" -> handleStartExportTask(params, region);
                case "DescribeExportTasks" -> handleDescribeExportTasks(params, region);
                case "CancelExportTask" -> handleCancelExportTask(params, region);
                case "CreateIntegration" -> handleCreateIntegration(params, region);
                case "DescribeIntegrations" -> handleDescribeIntegrations(params, region);
                case "ModifyIntegration" -> handleModifyIntegration(params, region);
                case "DeleteIntegration" -> handleDeleteIntegration(params, region);
                case "DescribeGlobalClusters" -> handleDescribeGlobalClusters(params);
                case "CreateGlobalCluster" -> handleCreateGlobalCluster(params, region);
                case "ModifyGlobalCluster" -> handleModifyGlobalCluster(params);
                case "DeleteGlobalCluster" -> handleDeleteGlobalCluster(params);
                case "RemoveFromGlobalCluster" -> handleRemoveFromGlobalCluster(params, region);
                case "FailoverGlobalCluster" -> handleFailoverGlobalCluster(params, region);
                case "SwitchoverGlobalCluster" -> handleSwitchoverGlobalCluster(params, region);
                case "FailoverDBCluster" -> handleFailoverDbCluster(params, region);
                case "CreateBlueGreenDeployment" -> handleCreateBlueGreenDeployment(params, region);
                case "DescribeBlueGreenDeployments" -> handleDescribeBlueGreenDeployments(params, region);
                case "SwitchoverBlueGreenDeployment" -> handleSwitchoverBlueGreenDeployment(params, region);
                case "DeleteBlueGreenDeployment" -> handleDeleteBlueGreenDeployment(params, region);
                case "AddTagsToResource" -> handleAddTagsToResource(params, region);
                case "ListTagsForResource" -> handleListTagsForResource(params, region);
                case "RemoveTagsFromResource" -> handleRemoveTagsFromResource(params, region);
                default -> AwsQueryResponse.error("UnsupportedOperation",
                        "Operation " + action + " is not supported.", AwsNamespaces.RDS, 400);
            };
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        } catch (ContainerRejectedException e) {
            // A 500 makes SDKs retry the same rejected create for minutes.
            LOG.warnv("RDS {0} failed: {1}", action, e.getMessage());
            return AwsQueryResponse.error("InsufficientDBInstanceCapacity", e.getMessage(), AwsNamespaces.RDS, 400);
        } catch (Exception e) {
            LOG.errorv(e, "Unexpected error in RDS {0}", action);
            return AwsQueryResponse.error("InternalFailure",
                    "Unexpected error: " + AwsErrorMessages.describe(e), AwsNamespaces.RDS, 500);
        }
    }

    // ── Blue/Green deployments ────────────────────────────────────────────────

    private Response handleCreateBlueGreenDeployment(MultivaluedMap<String, String> params, String region) {
        BlueGreenDeployment deployment = service.createBlueGreenDeployment(
                new RdsService.BlueGreenDeploymentRequest(
                        params.getFirst("BlueGreenDeploymentName"),
                        params.getFirst("Source"),
                        params.getFirst("TargetEngineVersion"),
                        params.getFirst("TargetDBParameterGroupName"),
                        params.getFirst("TargetDBClusterParameterGroupName"),
                        params.getFirst("TargetDBInstanceClass"),
                        parseOptionalInteger(params, "TargetAllocatedStorage"),
                        params.getFirst("TargetStorageType"),
                        parseTags(params)),
                region);
        return Response.ok(AwsQueryResponse.envelope("CreateBlueGreenDeployment", AwsNamespaces.RDS,
                blueGreenDeploymentXml("BlueGreenDeployment", deployment))).build();
    }

    private Response handleDescribeBlueGreenDeployments(MultivaluedMap<String, String> params, String region) {
        Map<String, List<String>> filters = new LinkedHashMap<>();
        for (int i = 1; params.getFirst("Filters.Filter." + i + ".Name") != null; i++) {
            String name = params.getFirst("Filters.Filter." + i + ".Name");
            filters.put(name, extractRdsFilterValues(params, name));
        }
        RdsService.BlueGreenDeploymentPage page = service.describeBlueGreenDeployments(region,
                params.getFirst("BlueGreenDeploymentIdentifier"), filters,
                optionalInt(params.getFirst("MaxRecords")), params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder().start("BlueGreenDeployments");
        for (BlueGreenDeployment deployment : page.deployments()) {
            xml.raw(listedBlueGreenDeploymentXml(deployment));
        }
        xml.end("BlueGreenDeployments");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeBlueGreenDeployments", AwsNamespaces.RDS,
                xml.build())).build();
    }

    private Response handleSwitchoverBlueGreenDeployment(MultivaluedMap<String, String> params, String region) {
        BlueGreenDeployment deployment = service.switchoverBlueGreenDeployment(
                params.getFirst("BlueGreenDeploymentIdentifier"),
                parseOptionalInteger(params, "SwitchoverTimeout"), region);
        return Response.ok(AwsQueryResponse.envelope("SwitchoverBlueGreenDeployment", AwsNamespaces.RDS,
                blueGreenDeploymentXml("BlueGreenDeployment", deployment))).build();
    }

    private Response handleDeleteBlueGreenDeployment(MultivaluedMap<String, String> params, String region) {
        BlueGreenDeployment deployment = service.deleteBlueGreenDeployment(
                params.getFirst("BlueGreenDeploymentIdentifier"),
                parseOptionalBoolean(params, "DeleteTarget"), region);
        return Response.ok(AwsQueryResponse.envelope("DeleteBlueGreenDeployment", AwsNamespaces.RDS,
                blueGreenDeploymentXml("BlueGreenDeployment", deployment))).build();
    }

    /** A blue/green deployment as DescribeBlueGreenDeployments lists it. */
    static String listedBlueGreenDeploymentXml(BlueGreenDeployment deployment) {
        return blueGreenDeploymentXml("member", deployment);
    }

    private static String blueGreenDeploymentXml(String element, BlueGreenDeployment d) {
        XmlBuilder xml = new XmlBuilder().start(element)
                .elem("BlueGreenDeploymentIdentifier", d.getBlueGreenDeploymentIdentifier())
                .elem("BlueGreenDeploymentName", d.getBlueGreenDeploymentName())
                .elem("Source", d.getSource())
                .elem("Target", d.getTarget())
                .start("SwitchoverDetails");
        for (BlueGreenDeployment.SwitchoverDetail detail : d.getSwitchoverDetails()) {
            xml.start("member")
               .elem("SourceMember", detail.getSourceMember())
               .elem("TargetMember", detail.getTargetMember())
               .elem("Status", detail.getStatus())
               .end("member");
        }
        xml.end("SwitchoverDetails").start("Tasks");
        for (BlueGreenDeployment.Task task : d.getTasks()) {
            xml.start("member").elem("Name", task.getName()).elem("Status", task.getStatus()).end("member");
        }
        xml.end("Tasks").elem("Status", d.getStatus());
        if (d.getStatusDetails() != null) {
            xml.elem("StatusDetails", d.getStatusDetails());
        }
        if (d.getCreateTime() != null) {
            xml.elem("CreateTime", d.getCreateTime().toString());
        }
        if (d.getDeleteTime() != null) {
            xml.elem("DeleteTime", d.getDeleteTime().toString());
        }
        xml.start("TagList");
        writeTags(xml, d.getTags());
        xml.end("TagList");
        return xml.end(element).build();
    }

    // ── DB Instances ──────────────────────────────────────────────────────────

    private Response handleCreateDbInstance(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }

        String engine = params.getFirst("Engine");
        String engineVersion = params.getFirst("EngineVersion");
        String masterUsername = params.getFirst("MasterUsername");
        String masterPassword = params.getFirst("MasterUserPassword");
        String dbName = params.getFirst("DBName");
        String dbInstanceClass = params.getFirst("DBInstanceClass");
        String allocatedStorageStr = params.getFirst("AllocatedStorage");
        int allocatedStorage = allocatedStorageStr != null ? parseIntSafe(allocatedStorageStr, 20) : 20;
        boolean iamEnabled;
        String paramGroupName = params.getFirst("DBParameterGroupName");
        String optionGroupName = params.getFirst("OptionGroupName");
        String dbSubnetGroupName = params.getFirst("DBSubnetGroupName");
        String dbClusterIdentifier = params.getFirst("DBClusterIdentifier");
        boolean manageMasterUserPassword;
        String masterUserSecretKmsKeyId = params.getFirst("MasterUserSecretKmsKeyId");
        Map<String, String> tags = parseTags(params);
        String availabilityZone = params.getFirst("AvailabilityZone");
        boolean multiAz;
        // AWS defaults this to true when the request omits it - unlike most boolean flags here,
        // which default to false.
        boolean autoMinorVersionUpgrade;
        Boolean publiclyAccessible;
        Boolean deletionProtection;
        try {
            iamEnabled = Boolean.TRUE.equals(parseOptionalBoolean(params, "EnableIAMDatabaseAuthentication"));
            manageMasterUserPassword = Boolean.TRUE.equals(parseOptionalBoolean(params, "ManageMasterUserPassword"));
            multiAz = Boolean.TRUE.equals(parseOptionalBoolean(params, "MultiAZ"));
            Boolean requestedAutoMinorVersionUpgrade = parseOptionalBoolean(params, "AutoMinorVersionUpgrade");
            autoMinorVersionUpgrade = requestedAutoMinorVersionUpgrade == null || requestedAutoMinorVersionUpgrade;
            publiclyAccessible = parseOptionalBoolean(params, "PubliclyAccessible");
            deletionProtection = parseOptionalBoolean(params, "DeletionProtection");
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }

        if (dbInstanceClass == null) {
            dbInstanceClass = "db.t3.micro";
        }
        if (engineVersion == null && (dbClusterIdentifier == null || dbClusterIdentifier.isBlank())) {
            engineVersion = defaultEngineVersion(engine);
        }

        try {
            DbInstanceSettings settings = instanceSettings(params);
            Integer promotionTier = parseIntegerParam(params, "PromotionTier");
            RdsService.validatePromotionTier(promotionTier);
            List<String> vpcSecurityGroupIds = vpcSecurityGroupIds(params);
            Integer requestedPort = parseIntegerParam(params, "Port");
            DbInstance instance = service.beginCreateDbInstance(id, engine, engineVersion, masterUsername,
                    masterPassword, dbName, dbInstanceClass, allocatedStorage, iamEnabled,
                    paramGroupName, dbSubnetGroupName, dbClusterIdentifier, availabilityZone, multiAz,
                    manageMasterUserPassword, masterUserSecretKmsKeyId, tags, vpcSecurityGroupIds,
                    optionGroupName, region, autoMinorVersionUpgrade, settings, publiclyAccessible,
                    requestedPort, deletionProtection);
            if (promotionTier != null) {
                service.setInstancePromotionTier(region, id, promotionTier);
                instance.setPromotionTier(promotionTier);
            }
            String result = dbInstanceXml(instance);
            return Response.ok(AwsQueryResponse.envelope("CreateDBInstance", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDescribeDbInstances(
            MultivaluedMap<String, String> params, String region) {
        String identifier = params.getFirst("DBInstanceIdentifier");
        String filterId = identifier;
        if (filterId == null || filterId.isBlank()) {
            filterId = extractRdsFilterValue(params, "db-instance-id");
        }
        try {
            Collection<DbInstance> result;
            if (filterId != null && !filterId.isBlank()) {
                result = service.listDbInstances(filterId, region);
            } else {
                List<String> resourceIds = extractRdsFilterValues(params, "dbi-resource-id");
                result = resourceIds.isEmpty()
                        ? service.listDbInstances(null, region)
                        : service.listDbInstancesByDbiResourceIds(resourceIds, region);
            }
            // AWS parity: the DBInstanceIdentifier PARAMETER faults with
            // DBInstanceNotFound when no instance matches, while the
            // db-instance-id Filters form returns an empty list.
            if (identifier != null && !identifier.isBlank() && result.isEmpty()) {
                throw new AwsException("DBInstanceNotFound",
                        "DBInstance " + identifier + " not found.", 404);
            }
            // The db-cluster-id filter keeps the instances of the named clusters (identifiers or ARNs); without it
            // a caller asking for one cluster's instances got every instance in the account.
            List<String> clusterIds = extractRdsFilterValues(params, "db-cluster-id");
            if (!clusterIds.isEmpty()) {
                result = result.stream()
                        .filter(i -> RdsFamilyQuerySupport.inCluster(i.getDbClusterIdentifier(), i.getDbInstanceArn(), clusterIds))
                        .toList();
            }
            List<String> engines = engineFilter(params);
            XmlBuilder xml = new XmlBuilder().start("DBInstances");
            for (DbInstance i : result) {
                DbInstance reconciled = service.refreshDbInstanceRuntimeHealth(i);
                if (reconciled == null) {
                    reconciled = i;
                }
                if (engines.isEmpty() || engines.contains(instanceEngine(reconciled))) {
                    xml.start("DBInstance").raw(dbInstanceInnerXml(reconciled)).end("DBInstance");
                }
            }
            boolean listForm = (identifier == null || identifier.isBlank())
                    && extractRdsFilterValues(params, "dbi-resource-id").isEmpty();
            if (listForm && (engines.isEmpty() || engines.contains(DOCDB_ENGINE))) {
                for (String row : clusterIds.isEmpty() ? docDbQueryHandler.instanceRowsXml(filterId)
                        : docDbQueryHandler.instanceRowsXml(filterId, clusterIds)) {
                    xml.start("DBInstance").raw(row).end("DBInstance");
                }
            }
            if (listForm && (engines.isEmpty() || engines.contains(NEPTUNE_ENGINE))) {
                for (String row : clusterIds.isEmpty() ? neptuneQueryHandler.instanceRowsXml(filterId, region)
                        : neptuneQueryHandler.instanceRowsXml(filterId, region, clusterIds)) {
                    xml.start("DBInstance").raw(row).end("DBInstance");
                }
            }
            xml.end("DBInstances");
            return Response.ok(AwsQueryResponse.envelope("DescribeDBInstances", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    // ── Event notification subscriptions ────────────────────────────────────

    private Response handleCreateEventSubscription(MultivaluedMap<String, String> params, String region) {
        EventSubscription subscription = service.createEventSubscription(region,
                params.getFirst("SubscriptionName"),
                params.getFirst("SnsTopicArn"),
                params.getFirst("SourceType"),
                memberList(params, "SourceIds"),
                memberList(params, "EventCategories"),
                parseOptionalBoolean(params, "Enabled"),
                parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("CreateEventSubscription", AwsNamespaces.RDS,
                new XmlBuilder().raw(eventSubscriptionXml(subscription)).build())).build();
    }

    private Response handleModifyEventSubscription(MultivaluedMap<String, String> params, String region) {
        EventSubscription subscription = service.modifyEventSubscription(region,
                params.getFirst("SubscriptionName"),
                params.getFirst("SnsTopicArn"),
                params.getFirst("SourceType"),
                memberList(params, "EventCategories"),
                parseOptionalBoolean(params, "Enabled"));
        return Response.ok(AwsQueryResponse.envelope("ModifyEventSubscription", AwsNamespaces.RDS,
                new XmlBuilder().raw(eventSubscriptionXml(subscription)).build())).build();
    }

    private Response handleAddSourceIdentifierToSubscription(
            MultivaluedMap<String, String> params, String region) {
        EventSubscription subscription = service.addSourceIdentifierToSubscription(region,
                params.getFirst("SubscriptionName"), params.getFirst("SourceIdentifier"));
        return Response.ok(AwsQueryResponse.envelope("AddSourceIdentifierToSubscription",
                AwsNamespaces.RDS, new XmlBuilder().raw(eventSubscriptionXml(subscription)).build())).build();
    }

    private Response handleRemoveSourceIdentifierFromSubscription(
            MultivaluedMap<String, String> params, String region) {
        EventSubscription subscription = service.removeSourceIdentifierFromSubscription(region,
                params.getFirst("SubscriptionName"), params.getFirst("SourceIdentifier"));
        return Response.ok(AwsQueryResponse.envelope("RemoveSourceIdentifierFromSubscription",
                AwsNamespaces.RDS, new XmlBuilder().raw(eventSubscriptionXml(subscription)).build())).build();
    }

    private Response handleDeleteEventSubscription(MultivaluedMap<String, String> params, String region) {
        EventSubscription subscription = service.deleteEventSubscription(region,
                params.getFirst("SubscriptionName"));
        return Response.ok(AwsQueryResponse.envelope("DeleteEventSubscription", AwsNamespaces.RDS,
                new XmlBuilder().raw(eventSubscriptionXml(subscription)).build())).build();
    }

    private Response handleSetHttpEndpoint(String action, MultivaluedMap<String, String> params, String region,
                                           boolean enabled) {
        DbCluster cluster = service.setHttpEndpointByArn(region, params.getFirst("ResourceArn"), enabled);
        String result = new XmlBuilder()
                .elem("ResourceArn", cluster.getDbClusterArn())
                .elem("HttpEndpointEnabled", cluster.isHttpEndpointEnabled())
                .build();
        return Response.ok(AwsQueryResponse.envelope(action, AwsNamespaces.RDS, result)).build();
    }

    private Response handleDescribeDbLogFiles(MultivaluedMap<String, String> params, String region) {
        RdsService.LogFilePage page = service.describeDbLogFiles(region,
                params.getFirst("DBInstanceIdentifier"),
                params.getFirst("FilenameContains"),
                optionalLong(params, "FileLastWritten"),
                optionalLong(params, "FileSize"),
                optionalInt(params.getFirst("MaxRecords")),
                params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder().start("DescribeDBLogFiles");
        for (RdsLogFiles.LogFile file : page.files()) {
            xml.start("DescribeDBLogFilesDetails")
               .elem("LogFileName", file.name())
               .elem("LastWritten", file.lastWritten().toEpochMilli())
               .elem("Size", file.size())
               .end("DescribeDBLogFilesDetails");
        }
        xml.end("DescribeDBLogFiles");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeDBLogFiles", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleDownloadDbLogFilePortion(MultivaluedMap<String, String> params, String region) {
        RdsLogFiles.Portion portion = service.downloadDbLogFilePortion(region,
                params.getFirst("DBInstanceIdentifier"),
                params.getFirst("LogFileName"),
                params.getFirst("Marker"),
                optionalInt(params.getFirst("NumberOfLines")));
        String result = new XmlBuilder()
                .elem("LogFileData", portion.data())
                .elem("Marker", portion.marker())
                .elem("AdditionalDataPending", portion.additionalDataPending())
                .build();
        return Response.ok(AwsQueryResponse.envelope("DownloadDBLogFilePortion", AwsNamespaces.RDS, result)).build();
    }

    private static Long optionalLong(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " must be a number: " + value, 400);
        }
    }

    private Response handleAddRoleToDbCluster(MultivaluedMap<String, String> params, String region) {
        service.addRoleToDbCluster(region, params.getFirst("DBClusterIdentifier"),
                params.getFirst("RoleArn"), params.getFirst("FeatureName"));
        return Response.ok(AwsQueryResponse.envelopeNoResult("AddRoleToDBCluster", AwsNamespaces.RDS)).build();
    }

    private Response handleRemoveRoleFromDbCluster(MultivaluedMap<String, String> params, String region) {
        service.removeRoleFromDbCluster(region, params.getFirst("DBClusterIdentifier"),
                params.getFirst("RoleArn"), params.getFirst("FeatureName"));
        return Response.ok(AwsQueryResponse.envelopeNoResult("RemoveRoleFromDBCluster", AwsNamespaces.RDS)).build();
    }

    private Response handleAddRoleToDbInstance(MultivaluedMap<String, String> params, String region) {
        service.addRoleToDbInstance(region, params.getFirst("DBInstanceIdentifier"),
                params.getFirst("RoleArn"), params.getFirst("FeatureName"));
        return Response.ok(AwsQueryResponse.envelopeNoResult("AddRoleToDBInstance", AwsNamespaces.RDS)).build();
    }

    private Response handleRemoveRoleFromDbInstance(MultivaluedMap<String, String> params, String region) {
        service.removeRoleFromDbInstance(region, params.getFirst("DBInstanceIdentifier"),
                params.getFirst("RoleArn"), params.getFirst("FeatureName"));
        return Response.ok(AwsQueryResponse.envelopeNoResult("RemoveRoleFromDBInstance", AwsNamespaces.RDS)).build();
    }

    /**
     * The {@code AssociatedRoles} a {@code CreateDBCluster} request names. botocore and the Java SDK
     * send the model's member name ({@code AssociatedRoles.DBClusterAssociatedRole.N.RoleArn});
     * {@code .member.N} is read too, as the other RDS lists accept it.
     */
    private static List<DbRoleAssociation> parseAssociatedRoles(MultivaluedMap<String, String> params) {
        List<DbRoleAssociation> roles = new ArrayList<>();
        for (String prefix : List.of("AssociatedRoles.DBClusterAssociatedRole", "AssociatedRoles.member")) {
            // Every index the request names, in order, whichever field it carries: an entry with a
            // FeatureName and no RoleArn reaches validation and is refused there, and a gap in the
            // numbering does not hide the entries after it.
            Pattern field = Pattern.compile(Pattern.quote(prefix) + "\\.(\\d+)\\.(RoleArn|FeatureName)");
            SortedSet<Integer> indexes = new TreeSet<>();
            for (String key : params.keySet()) {
                Matcher matcher = field.matcher(key);
                if (matcher.matches()) {
                    indexes.add(Integer.parseInt(matcher.group(1)));
                }
            }
            for (int i : indexes) {
                roles.add(new DbRoleAssociation(params.getFirst(prefix + "." + i + ".RoleArn"),
                        params.getFirst(prefix + "." + i + ".FeatureName")));
            }
        }
        return roles;
    }

    private Response handleCreateDbClusterEndpoint(MultivaluedMap<String, String> params, String region) {
        DbClusterEndpoint endpoint = service.createDbClusterEndpoint(region,
                params.getFirst("DBClusterIdentifier"),
                params.getFirst("DBClusterEndpointIdentifier"),
                params.getFirst("EndpointType"),
                memberList(params, "StaticMembers"),
                memberList(params, "ExcludedMembers"),
                parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("CreateDBClusterEndpoint", AwsNamespaces.RDS,
                dbClusterEndpointInnerXml(endpoint))).build();
    }

    private Response handleModifyDbClusterEndpoint(MultivaluedMap<String, String> params, String region) {
        // A list left out of the request keeps the endpoint's lists; one given replaces them.
        DbClusterEndpoint endpoint = service.modifyDbClusterEndpoint(region,
                params.getFirst("DBClusterEndpointIdentifier"),
                params.getFirst("EndpointType"),
                hasMemberKeys(params, "StaticMembers") ? memberList(params, "StaticMembers") : null,
                hasMemberKeys(params, "ExcludedMembers") ? memberList(params, "ExcludedMembers") : null);
        return Response.ok(AwsQueryResponse.envelope("ModifyDBClusterEndpoint", AwsNamespaces.RDS,
                dbClusterEndpointInnerXml(endpoint))).build();
    }

    private Response handleDeleteDbClusterEndpoint(MultivaluedMap<String, String> params, String region) {
        DbClusterEndpoint endpoint = service.deleteDbClusterEndpoint(region,
                params.getFirst("DBClusterEndpointIdentifier"));
        return Response.ok(AwsQueryResponse.envelope("DeleteDBClusterEndpoint", AwsNamespaces.RDS,
                dbClusterEndpointInnerXml(endpoint))).build();
    }

    private Response handleDescribeDbClusterEndpoints(MultivaluedMap<String, String> params, String region) {
        Map<String, List<String>> filters = new LinkedHashMap<>();
        for (String name : List.of("db-cluster-endpoint-type", "db-cluster-endpoint-custom-type",
                "db-cluster-endpoint-id", "db-cluster-endpoint-status")) {
            List<String> values = extractRdsFilterValues(params, name);
            if (!values.isEmpty()) {
                filters.put(name, values);
            }
        }
        RdsService.ClusterEndpointPage page = service.describeDbClusterEndpoints(region,
                params.getFirst("DBClusterIdentifier"),
                params.getFirst("DBClusterEndpointIdentifier"),
                filters,
                optionalInt(params.getFirst("MaxRecords")),
                params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder().start("DBClusterEndpoints");
        for (DbClusterEndpoint endpoint : page.endpoints()) {
            xml.start("DBClusterEndpointList").raw(dbClusterEndpointInnerXml(endpoint)).end("DBClusterEndpointList");
        }
        xml.end("DBClusterEndpoints");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeDBClusterEndpoints", AwsNamespaces.RDS,
                xml.build())).build();
    }

    /** The DBClusterEndpoint members; a built-in endpoint has no identifier, ARN, custom type or lists. */
    private static String dbClusterEndpointInnerXml(DbClusterEndpoint e) {
        XmlBuilder xml = new XmlBuilder();
        if (e.getDbClusterEndpointIdentifier() != null) {
            xml.elem("DBClusterEndpointIdentifier", e.getDbClusterEndpointIdentifier());
        }
        xml.elem("DBClusterIdentifier", e.getDbClusterIdentifier());
        if (e.getDbClusterEndpointResourceIdentifier() != null) {
            xml.elem("DBClusterEndpointResourceIdentifier", e.getDbClusterEndpointResourceIdentifier());
        }
        if (e.getEndpoint() != null) {
            xml.elem("Endpoint", e.getEndpoint());
        }
        xml.elem("Status", e.getStatus())
           .elem("EndpointType", e.getEndpointType());
        if (e.getCustomEndpointType() != null) {
            xml.elem("CustomEndpointType", e.getCustomEndpointType());
            xml.start("StaticMembers");
            e.getStaticMembers().forEach(member -> xml.elem("member", member));
            xml.end("StaticMembers");
            xml.start("ExcludedMembers");
            e.getExcludedMembers().forEach(member -> xml.elem("member", member));
            xml.end("ExcludedMembers");
        }
        if (e.getDbClusterEndpointArn() != null) {
            xml.elem("DBClusterEndpointArn", e.getDbClusterEndpointArn());
        }
        return xml.build();
    }

    private Response handleDescribeEventSubscriptions(MultivaluedMap<String, String> params, String region) {
        RdsService.EventSubscriptionPage page = service.describeEventSubscriptions(region,
                params.getFirst("SubscriptionName"),
                optionalInt(params.getFirst("MaxRecords")),
                params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder().start("EventSubscriptionsList");
        for (EventSubscription subscription : page.subscriptions()) {
            xml.raw(eventSubscriptionXml(subscription));
        }
        xml.end("EventSubscriptionsList");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeEventSubscriptions", AwsNamespaces.RDS,
                xml.build())).build();
    }

    private Response handleDescribeEventCategories(MultivaluedMap<String, String> params) {
        XmlBuilder xml = new XmlBuilder().start("EventCategoriesMapList");
        service.describeEventCategories(params.getFirst("SourceType")).forEach((sourceType, categories) -> {
            xml.start("EventCategoriesMap")
                    .elem("SourceType", sourceType)
                    .start("EventCategories");
            categories.forEach(category -> xml.elem("EventCategory", category));
            xml.end("EventCategories")
                    .end("EventCategoriesMap");
        });
        xml.end("EventCategoriesMapList");
        return Response.ok(AwsQueryResponse.envelope("DescribeEventCategories", AwsNamespaces.RDS,
                xml.build())).build();
    }

    private static String eventSubscriptionXml(EventSubscription s) {
        XmlBuilder xml = new XmlBuilder().start("EventSubscription")
                .elem("CustomerAwsId", s.getCustomerAwsId())
                .elem("CustSubscriptionId", s.getCustSubscriptionId())
                .elem("SnsTopicArn", s.getSnsTopicArn())
                .elem("Status", s.getStatus())
                .elem("SubscriptionCreationTime", s.getSubscriptionCreationTime())
                .elem("Enabled", String.valueOf(s.isEnabled()))
                .elem("EventSubscriptionArn", s.getEventSubscriptionArn());
        if (s.getSourceType() != null) {
            xml.elem("SourceType", s.getSourceType());
        }
        xml.start("SourceIdsList");
        for (String id : s.getSourceIdsList()) {
            xml.elem("SourceId", id);
        }
        xml.end("SourceIdsList");
        xml.start("EventCategoriesList");
        for (String category : s.getEventCategoriesList()) {
            xml.elem("EventCategory", category);
        }
        xml.end("EventCategoriesList");
        return xml.end("EventSubscription").build();
    }

    private Response handleDescribeCertificates(MultivaluedMap<String, String> params, String region) {
        RdsService.CertificatePage page = service.describeCertificates(region, params.getFirst("CertificateIdentifier"),
                parseOptionalInt(params.getFirst("MaxRecords")), params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder()
                .elem("DefaultCertificateForNewLaunches", page.defaultForNewLaunches())
                .start("Certificates");
        for (RdsService.Certificate certificate : page.certificates()) {
            certificateXml(xml, certificate);
        }
        xml.end("Certificates");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeCertificates", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleModifyCertificates(MultivaluedMap<String, String> params, String region) {
        RdsService.Certificate certificate = service.modifyCertificates(region,
                params.getFirst("CertificateIdentifier"), parseOptionalBoolean(params, "RemoveCustomerOverride"));
        XmlBuilder xml = new XmlBuilder();
        certificateXml(xml, certificate);
        return Response.ok(AwsQueryResponse.envelope("ModifyCertificates", AwsNamespaces.RDS, xml.build())).build();
    }

    private static void certificateXml(XmlBuilder xml, RdsService.Certificate certificate) {
        xml.start("Certificate")
                .elem("CertificateIdentifier", certificate.certificateIdentifier())
                .elem("CertificateType", "CA")
                .elem("Thumbprint", certificate.thumbprint())
                .elem("ValidFrom", certificate.validFrom().toString())
                .elem("ValidTill", certificate.validTill().toString())
                .elem("CertificateArn", certificate.certificateArn())
                .elem("CustomerOverride", certificate.customerOverride());
        if (certificate.customerOverrideValidTill() != null) {
            xml.elem("CustomerOverrideValidTill", certificate.customerOverrideValidTill().toString());
        }
        xml.end("Certificate");
    }

    private Response handleDescribeEvents(MultivaluedMap<String, String> params, String region) {
        String sourceIdentifier = params.getFirst("SourceIdentifier");
        String sourceType = params.getFirst("SourceType");
        if (sourceIdentifier != null && (sourceType == null || sourceType.isBlank())) {
            throw new AwsException("InvalidParameterCombination",
                    "SourceType must be provided when SourceIdentifier is specified.", 400);
        }
        if (sourceType != null && !List.of("db-instance", "db-parameter-group", "db-security-group",
                "db-snapshot", "db-cluster", "db-cluster-snapshot", "custom-engine-version",
                "db-proxy", "blue-green-deployment", "db-shard-group", "zero-etl").contains(sourceType)) {
            throw new AwsException("InvalidParameterValue", "SourceType is invalid.", 400);
        }
        Integer duration = parseOptionalInt(params.getFirst("Duration"));
        if (duration != null && (duration < 1 || duration > 20_160)) {
            throw new AwsException("InvalidParameterValue", "Duration must be between 1 and 20160.", 400);
        }
        int limit = recordPageLimit(params);
        Instant start = parseOptionalInstant(params.getFirst("StartTime"));
        Instant end = parseOptionalInstant(params.getFirst("EndTime"));
        if (start != null && end != null && start.isAfter(end)) {
            throw new AwsException("InvalidParameterCombination", "StartTime must be before EndTime.", 400);
        }

        // Only instance events depend on container health. Preserve the unfiltered reconciliation,
        // but do not inspect unrelated instances for a source-scoped or non-instance query.
        if (sourceType == null || "db-instance".equals(sourceType)) {
            for (DbInstance instance : service.listDbInstances(sourceIdentifier, region)) {
                service.refreshDbInstanceRuntimeHealth(instance);
            }
        }
        List<RdsEvent> all = service.describeEvents(region, sourceIdentifier, sourceType, start, end, duration);
        int offset = parseMarker(params.getFirst("Marker"));
        PaginatedResult<RdsEvent> page = recordPage(all, offset, limit);
        XmlBuilder xml = new XmlBuilder().start("Events");
        for (RdsEvent event : page.items()) {
            xml.start("Event")
                    .elem("SourceIdentifier", event.sourceIdentifier())
                    .elem("SourceType", event.sourceType())
                    .elem("Message", event.message())
                    .start("EventCategories");
            for (String category : event.eventCategories()) {
                xml.elem("EventCategory", category);
            }
            xml.end("EventCategories")
                    .elem("Date", event.date().toString())
                    .elem("SourceArn", event.sourceArn())
                    .end("Event");
        }
        xml.end("Events");
        if (page.nextToken() != null) {
            xml.elem("Marker", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeEvents", AwsNamespaces.RDS, xml.build())).build();
    }

    private static int recordPageLimit(MultivaluedMap<String, String> params) {
        Integer limit = parseOptionalInt(params.getFirst("MaxRecords"));
        if (limit != null && (limit < 20 || limit > 100)) {
            throw new AwsException("InvalidParameterValue", "MaxRecords must be between 20 and 100.", 400);
        }
        return limit != null ? limit : 100;
    }

    private static <T> PaginatedResult<T> recordPage(List<T> records, int offset, int limit) {
        int from = Math.min(offset, records.size());
        int to = Math.min(from + limit, records.size());
        return new PaginatedResult<>(records.subList(from, to), to < records.size() ? String.valueOf(to) : null);
    }

    private static Integer parseOptionalInt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", "The parameter must be an integer.", 400);
        }
    }

    private static Instant parseOptionalInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new AwsException("InvalidParameterValue", "Invalid timestamp.", 400);
        }
    }

    private static int parseMarker(String marker) {
        if (marker == null || marker.isBlank()) {
            return 0;
        }
        try {
            int value = Integer.parseInt(marker);
            if (value < 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", "Marker is invalid.", 400);
        }
    }

    private Response handleDeleteDbInstance(
            MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbInstance instance = service.getDbInstance(id, region);
            service.deleteDbInstance(id, region, !Boolean.FALSE.equals(parseOptionalBoolean(params, "DeleteAutomatedBackups")));
            String result = dbInstanceXml(instance);
            return Response.ok(AwsQueryResponse.envelope("DeleteDBInstance", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleModifyDbInstance(
            MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        String newPassword = params.getFirst("MasterUserPassword");
        Boolean iamEnabled;
        String dbSubnetGroupName = params.getFirst("DBSubnetGroupName");
        String optionGroupName = params.getFirst("OptionGroupName");
        Boolean autoMinorVersionUpgrade;
        Boolean publiclyAccessible;
        Boolean deletionProtection;
        try {
            // MultiAZ is accepted, but its modify behavior is not yet emulated; the managed-password members are validated below.
            parseOptionalBoolean(params, "MultiAZ");
            Boolean manage = parseOptionalBoolean(params, "ManageMasterUserPassword");
            String secretKey = params.getFirst("MasterUserSecretKmsKeyId");
            RdsService.validatePasswordNotManaged(manage, newPassword);
            if (secretKey != null || Boolean.FALSE.equals(manage)) {
                boolean currentlyManaged = service.getDbInstance(id, region).getMasterUserSecretArn() != null;
                RdsService.validateSecretKeyNeedsManagement(manage, secretKey, currentlyManaged);
                RdsService.validatePasswordNeededToUnmanage(manage, newPassword, currentlyManaged);
            }
            iamEnabled = parseOptionalBoolean(params, "EnableIAMDatabaseAuthentication");
            autoMinorVersionUpgrade = parseOptionalBoolean(params, "AutoMinorVersionUpgrade");
            publiclyAccessible = parseOptionalBoolean(params, "PubliclyAccessible");
            deletionProtection = parseOptionalBoolean(params, "DeletionProtection");
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
        try {
            DbInstanceSettings settings = instanceSettings(params, false);
            Integer promotionTier = parseIntegerParam(params, "PromotionTier");
            RdsService.validatePromotionTier(promotionTier);
            DbInstanceScalingChanges scaling = scalingChanges(params);
            List<String> vpcSecurityGroupIds = vpcSecurityGroupIds(params);
            DbInstance instance = service.modifyDbInstance(
                    id, newPassword, iamEnabled, dbSubnetGroupName,
                    vpcSecurityGroupIds, optionGroupName, region, autoMinorVersionUpgrade,
                    settings, publiclyAccessible, scaling, deletionProtection,
                    params.getFirst("DBParameterGroupName"));
            if (promotionTier != null) {
                instance = service.setInstancePromotionTier(region, id, promotionTier);
            }
            String result = dbInstanceXml(instance);
            return Response.ok(AwsQueryResponse.envelope("ModifyDBInstance", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    /**
     * The members a modify scales the instance by. Reading them here is why an SDK request to
     * resize a live instance, or to upgrade its engine version, used to be accepted and dropped.
     */
    private static DbInstanceScalingChanges scalingChanges(MultivaluedMap<String, String> params) {
        return new DbInstanceScalingChanges(
                params.getFirst("DBInstanceClass"),
                optionalInt(params.getFirst("AllocatedStorage")),
                params.getFirst("EngineVersion"),
                parseOptionalBoolean(params, "AllowMajorVersionUpgrade"));
    }

    private static DbInstanceSettings instanceSettings(MultivaluedMap<String, String> params) {
        return instanceSettings(params, true);
    }

    /**
     * ModifyDBInstance has no StorageEncrypted or KmsKeyId in its request shape — encryption is
     * fixed at create — so a modify reads only the backup settings and the windows.
     */
    private static DbInstanceSettings instanceSettings(MultivaluedMap<String, String> params,
                                                       boolean includeEncryption) {
        return new DbInstanceSettings(
                includeEncryption ? parseOptionalBoolean(params, "StorageEncrypted") : null,
                includeEncryption ? params.getFirst("KmsKeyId") : null,
                optionalInt(params.getFirst("BackupRetentionPeriod")),
                params.getFirst("PreferredBackupWindow"),
                params.getFirst("PreferredMaintenanceWindow"),
                parseOptionalBoolean(params, "CopyTagsToSnapshot"),
                optionalInt(params.getFirst("MonitoringInterval")),
                params.getFirst("MonitoringRoleArn"),
                parseOptionalBoolean(params, "EnablePerformanceInsights"),
                optionalInt(params.getFirst("PerformanceInsightsRetentionPeriod")),
                params.getFirst("EngineLifecycleSupport"),
                includeEncryption ? cloudwatchLogsExports(params) : null,
                includeEncryption ? null : cloudwatchLogsExportChanges(params),
                optionalInt(params.getFirst("MaxAllocatedStorage")),
                params.getFirst("StorageType"),
                params.getFirst("CACertificateIdentifier"),
                params.getFirst("LicenseModel"),
                optionalInt(params.getFirst("Iops")),
                optionalInt(params.getFirst("StorageThroughput")),
                params.getFirst("PerformanceInsightsKMSKeyId"),
                params.getFirst("DatabaseInsightsMode"));
    }

    /**
     * CreateDBInstance names the log types once, as EnableCloudwatchLogsExports.member.N. The
     * response member is EnabledCloudwatchLogsExports, so the two never line up on the wire.
     * An absent list is null (leave it alone) rather than empty (clear it).
     */
    private static List<String> cloudwatchLogsExports(MultivaluedMap<String, String> params) {
        List<String> types = memberList(params, "EnableCloudwatchLogsExports");
        return types.isEmpty() ? null : types;
    }

    /**
     * ModifyDBInstance has no EnableCloudwatchLogsExports at all. It carries
     * CloudwatchLogsExportConfiguration with an EnableLogTypes list and a DisableLogTypes list,
     * which are applied to the stored set as deltas rather than as a replacement. Reading the
     * create-only key here is why an SDK request to change exports on a live instance did nothing.
     */
    private static LogExportChanges cloudwatchLogsExportChanges(MultivaluedMap<String, String> params) {
        List<String> enable = memberList(params,
                "CloudwatchLogsExportConfiguration.EnableLogTypes");
        List<String> disable = memberList(params,
                "CloudwatchLogsExportConfiguration.DisableLogTypes");
        if (enable.isEmpty() && disable.isEmpty()) {
            return null;
        }
        return new LogExportChanges(enable, disable);
    }


    private static Boolean optionalBoolean(String value) {
        return value == null ? null : Boolean.parseBoolean(value);
    }

    private static Integer optionalInt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue",
                    "Value " + value + " is not a valid integer.", 400);
        }
    }

    private Response handleDescribeDbEngineVersions(MultivaluedMap<String, String> params) {
        Map<String, List<String>> filters = new LinkedHashMap<>();
        for (String name : List.of("db-parameter-group-family", "engine", "engine-mode", "engine-version", "status")) {
            List<String> values = extractRdsFilterValues(params, name);
            if (!values.isEmpty()) {
                filters.put(name, values);
            }
        }
        RdsService.EngineVersionPage page = service.describeDbEngineVersions(
                params.getFirst("Engine"),
                params.getFirst("EngineVersion"),
                params.getFirst("DBParameterGroupFamily"),
                Boolean.parseBoolean(params.getFirst("DefaultOnly")),
                filters,
                optionalInt(params.getFirst("MaxRecords")),
                params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder().start("DBEngineVersions");
        for (RdsEngineCatalog.EngineVersion v : page.versions()) {
            xml.start("DBEngineVersion")
               .elem("Engine", v.engine())
               .elem("MajorEngineVersion", v.majorVersion())
               .elem("EngineVersion", v.version())
               .elem("DBParameterGroupFamily", v.family())
               .elem("DBEngineDescription", v.engineDescription())
               .elem("DBEngineVersionDescription", v.versionDescription())
               .start("ValidUpgradeTarget");
            for (RdsEngineCatalog.EngineVersion target : RdsEngineCatalog.upgradeTargets(v)) {
                xml.start("UpgradeTarget")
                   .elem("Engine", target.engine())
                   .elem("EngineVersion", target.version())
                   .elem("Description", target.versionDescription())
                   .elem("AutoUpgrade", false)
                   .elem("IsMajorVersionUpgrade", !target.majorVersion().equals(v.majorVersion()))
                   .end("UpgradeTarget");
            }
            xml.end("ValidUpgradeTarget").start("ExportableLogTypes");
            RdsEngineCatalog.exportableLogTypes(v).forEach(type -> xml.elem("member", type));
            xml.end("ExportableLogTypes")
               .elem("SupportsLogExportsToCloudwatchLogs", !RdsEngineCatalog.exportableLogTypes(v).isEmpty())
               .elem("SupportsReadReplica", RdsEngineCatalog.supportsReadReplica(v))
               .start("SupportedEngineModes");
            v.engineModes().forEach(mode -> xml.elem("member", mode));
            xml.end("SupportedEngineModes").start("SupportedFeatureNames");
            RdsEngineCatalog.supportedFeatureNames(v).forEach(name -> xml.elem("member", name));
            xml.end("SupportedFeatureNames")
               .elem("Status", "available")
               .elem("SupportsParallelQuery", false)
               .elem("SupportsGlobalDatabases", RdsEngineCatalog.supportsGlobalDatabases(v))
               .elem("SupportsBabelfish", false)
               .end("DBEngineVersion");
        }
        xml.end("DBEngineVersions");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeDBEngineVersions", AwsNamespaces.RDS,
                xml.build())).build();
    }

    /** Serves both engine default calls; they share the request and the EngineDefaults shape. */
    private Response handleDescribeEngineDefaultParameters(MultivaluedMap<String, String> params, String action) {
        String family = params.getFirst("DBParameterGroupFamily");
        List<Map<String, String>> parameters = service.describeEngineDefaultParameters(family);
        XmlBuilder xml = new XmlBuilder().start("EngineDefaults")
                .elem("DBParameterGroupFamily", family)
                .start("Parameters");
        for (Map<String, String> parameter : parameters) {
            xml.start("Parameter")
               .elem("ParameterName", parameter.get("name"))
               .elem("ParameterValue", parameter.get("value"))
               .end("Parameter");
        }
        xml.end("Parameters").end("EngineDefaults");
        return Response.ok(AwsQueryResponse.envelope(action, AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleDescribeValidDbInstanceModifications(MultivaluedMap<String, String> params, String region) {
        List<RdsService.StorageModification> storage = service.describeValidDbInstanceModifications(
                params.getFirst("DBInstanceIdentifier"), region);
        XmlBuilder xml = new XmlBuilder().start("ValidDBInstanceModificationsMessage").start("Storage");
        for (RdsService.StorageModification option : storage) {
            xml.start("ValidStorageOptions")
               .elem("StorageType", option.storageType())
               .start("StorageSize");
            for (RdsService.SizeRange range : option.sizes()) {
                xml.start("Range")
                   .elem("From", range.from())
                   .elem("To", range.to())
                   .elem("Step", 1)
                   .end("Range");
            }
            xml.end("StorageSize")
               .elem("SupportsStorageAutoscaling", true)
               .end("ValidStorageOptions");
        }
        xml.end("Storage")
           .start("ValidProcessorFeatures").end("ValidProcessorFeatures")
           .elem("SupportsDedicatedLogVolume", false)
           .end("ValidDBInstanceModificationsMessage");
        return Response.ok(AwsQueryResponse.envelope("DescribeValidDBInstanceModifications", AwsNamespaces.RDS,
                xml.build())).build();
    }

    private Response handleDescribeOrderableDbInstanceOptions(MultivaluedMap<String, String> params) {
        Collection<Map<String, String>> options = service.describeOrderableDbInstanceOptions(
                params.getFirst("Engine"),
                params.getFirst("EngineVersion"),
                params.getFirst("DBInstanceClass"));
        XmlBuilder xml = new XmlBuilder().start("OrderableDBInstanceOptions");
        for (Map<String, String> option : options) {
            xml.start("OrderableDBInstanceOption")
               .elem("Engine", option.get("engine"))
               .elem("EngineVersion", option.get("engineVersion"))
               .elem("DBInstanceClass", option.get("dbInstanceClass"))
               .elem("LicenseModel", licenseModel(option.get("engine")))
               .start("AvailabilityZones")
                 .start("AvailabilityZone")
                   .elem("Name", AvailabilityZones.defaultFor(regionResolver.getRegion(), config))
                 .end("AvailabilityZone")
               .end("AvailabilityZones")
               .end("OrderableDBInstanceOption");
        }
        xml.end("OrderableDBInstanceOptions");
        return Response.ok(AwsQueryResponse.envelope("DescribeOrderableDBInstanceOptions",
                AwsNamespaces.RDS, xml.build())).build();
    }

    private static String licenseModel(String engine) {
        if (engine != null && engine.regionMatches(true, 0, "sqlserver", 0, 9)) {
            return "license-included";
        }
        if (engine != null && (engine.toLowerCase().contains("mysql") || engine.equalsIgnoreCase("mariadb"))) {
            return "general-public-license";
        }
        return "postgresql-license";
    }

    private Response handleAddTagsToResource(MultivaluedMap<String, String> params, String region) {
        String resourceName = params.getFirst("ResourceName");
        try {
            service.addTagsToResource(resourceName, parseTags(params), region);
            return Response.ok(AwsQueryResponse.envelope("AddTagsToResource", AwsNamespaces.RDS, "")).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleListTagsForResource(MultivaluedMap<String, String> params, String region) {
        String resourceName = params.getFirst("ResourceName");
        try {
            XmlBuilder xml = new XmlBuilder().start("TagList");
            writeTags(xml, service.listTagsForResource(resourceName, region));
            xml.end("TagList");
            return Response.ok(AwsQueryResponse.envelope("ListTagsForResource", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleRemoveTagsFromResource(MultivaluedMap<String, String> params, String region) {
        String resourceName = params.getFirst("ResourceName");
        try {
            service.removeTagsFromResource(resourceName, memberList(params, "TagKeys"), region);
            return Response.ok(AwsQueryResponse.envelope("RemoveTagsFromResource", AwsNamespaces.RDS, "")).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleCreateDbSubnetGroup(MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBSubnetGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("MissingParameter",
                    "The request must contain the parameter DBSubnetGroupName.", AwsNamespaces.RDS, 400);
        }
        String description = params.getFirst("DBSubnetGroupDescription");
        List<String> subnetIds = memberList(params, "SubnetIds");
        try {
            DbSubnetGroup group = service.createDbSubnetGroup(name, description, subnetIds, region,
                    parseTags(params));
            return Response.ok(AwsQueryResponse.envelope("CreateDBSubnetGroup",
                    AwsNamespaces.RDS, dbSubnetGroupXml(group))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDescribeDbSubnetGroups(MultivaluedMap<String, String> params, String region) {
        String filterName = params.getFirst("DBSubnetGroupName");
        try {
            Collection<DbSubnetGroup> result = service.listDbSubnetGroups(filterName, region);
            XmlBuilder xml = new XmlBuilder().start("DBSubnetGroups");
            for (DbSubnetGroup group : result) {
                xml.start("DBSubnetGroup").raw(dbSubnetGroupInnerXml(group)).end("DBSubnetGroup");
            }
            xml.end("DBSubnetGroups");
            return Response.ok(AwsQueryResponse.envelope("DescribeDBSubnetGroups", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleModifyDbSubnetGroup(MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBSubnetGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBSubnetGroupName is required.", AwsNamespaces.RDS, 400);
        }
        List<String> subnetIds = memberList(params, "SubnetIds");
        try {
            DbSubnetGroup group = service.modifyDbSubnetGroup(name, subnetIds, region);
            return Response.ok(AwsQueryResponse.envelope("ModifyDBSubnetGroup",
                    AwsNamespaces.RDS, dbSubnetGroupXml(group))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDeleteDbSubnetGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBSubnetGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "DBSubnetGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            service.deleteDbSubnetGroup(name, region);
            return Response.ok(AwsQueryResponse.envelope("DeleteDBSubnetGroup", AwsNamespaces.RDS, "")).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleStopDbInstance(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        Response missing = firstMissingParam("DBInstanceIdentifier", id);
        if (missing != null) {
            return missing;
        }
        DbInstance instance = service.stopDbInstance(id, params.getFirst("DBSnapshotIdentifier"), region);
        return Response.ok(AwsQueryResponse.envelope("StopDBInstance", AwsNamespaces.RDS, dbInstanceXml(instance))).build();
    }

    private Response handleStartDbInstance(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        Response missing = firstMissingParam("DBInstanceIdentifier", id);
        if (missing != null) {
            return missing;
        }
        DbInstance instance = service.startDbInstance(id, region);
        return Response.ok(AwsQueryResponse.envelope("StartDBInstance", AwsNamespaces.RDS, dbInstanceXml(instance))).build();
    }

    private Response handleStopDbCluster(MultivaluedMap<String, String> params, String region) {
        return clusterLifecycleResponse("StopDBCluster", params, region, service::stopDbCluster);
    }

    private Response handleStartDbCluster(MultivaluedMap<String, String> params, String region) {
        return clusterLifecycleResponse("StartDBCluster", params, region, service::startDbCluster);
    }

    private Response handleRebootDbCluster(MultivaluedMap<String, String> params, String region) {
        return clusterLifecycleResponse("RebootDBCluster", params, region, service::rebootDbCluster);
    }

    private Response clusterLifecycleResponse(String action, MultivaluedMap<String, String> params, String region,
                                              BiFunction<String, String, DbCluster> operation) {
        String id = params.getFirst("DBClusterIdentifier");
        Response missing = firstMissingParam("DBClusterIdentifier", id);
        if (missing != null) {
            return missing;
        }
        DbCluster cluster = operation.apply(id, region);
        return Response.ok(AwsQueryResponse.envelope(action, AwsNamespaces.RDS, dbClusterXml(cluster))).build();
    }

    private Response handleRebootDbInstance(
            MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbInstance instance = service.rebootDbInstance(id, region);
            String result = dbInstanceXml(instance);
            return Response.ok(AwsQueryResponse.envelope("RebootDBInstance", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    // ── Read replicas ─────────────────────────────────────────────────────────

    private Response handleCreateDbInstanceReadReplica(
            MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            ReadReplicaRequest request = new ReadReplicaRequest(
                    id,
                    params.getFirst("SourceDBInstanceIdentifier"),
                    params.getFirst("DBInstanceClass"),
                    params.getFirst("AvailabilityZone"),
                    parseOptionalBoolean(params, "MultiAZ"),
                    parseOptionalBoolean(params, "AutoMinorVersionUpgrade"),
                    params.getFirst("OptionGroupName"),
                    params.getFirst("DBParameterGroupName"),
                    parseOptionalBoolean(params, "PubliclyAccessible"),
                    params.getFirst("DBSubnetGroupName"),
                    hasMemberKeys(params, "VpcSecurityGroupIds") ? vpcSecurityGroupIds(params) : null,
                    parseOptionalBoolean(params, "CopyTagsToSnapshot"),
                    parseOptionalBoolean(params, "EnableIAMDatabaseAuthentication"),
                    optionalInt(params.getFirst("AllocatedStorage")),
                    params.getFirst("ReplicaMode"),
                    parseTags(params), params.getFirst("StorageType"), params.getFirst("CACertificateIdentifier"));
            DbInstance replica = service.createDbInstanceReadReplica(request, region);
            return Response.ok(AwsQueryResponse.envelope(
                    "CreateDBInstanceReadReplica", AwsNamespaces.RDS, dbInstanceXml(replica))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handlePromoteReadReplica(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbInstance instance = service.promoteReadReplica(id,
                    optionalInt(params.getFirst("BackupRetentionPeriod")),
                    params.getFirst("PreferredBackupWindow"), region);
            return Response.ok(AwsQueryResponse.envelope(
                    "PromoteReadReplica", AwsNamespaces.RDS, dbInstanceXml(instance))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleSwitchoverReadReplica(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBInstanceIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbInstance instance = service.switchoverReadReplica(id, region);
            return Response.ok(AwsQueryResponse.envelope(
                    "SwitchoverReadReplica", AwsNamespaces.RDS, dbInstanceXml(instance))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handlePromoteReadReplicaDbCluster(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbCluster cluster = service.promoteReadReplicaDbCluster(id, region);
            return Response.ok(AwsQueryResponse.envelope(
                    "PromoteReadReplicaDBCluster", AwsNamespaces.RDS, dbClusterXml(cluster))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    // ── DB Clusters ───────────────────────────────────────────────────────────

    private Response handleCreateDbCluster(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }

        String engine = params.getFirst("Engine");
        String engineVersion = params.getFirst("EngineVersion");
        String masterUsername = params.getFirst("MasterUsername");
        String masterPassword = params.getFirst("MasterUserPassword");
        String databaseName = params.getFirst("DatabaseName");
        boolean iamEnabled = "true".equalsIgnoreCase(params.getFirst("EnableIAMDatabaseAuthentication"));
        String paramGroupName = params.getFirst("DBClusterParameterGroupName");
        String dbSubnetGroupName = params.getFirst("DBSubnetGroupName");
        String availabilityZone = params.getFirst("AvailabilityZone");
        boolean multiAz = "true".equalsIgnoreCase(params.getFirst("MultiAZ"));
        boolean manageMasterUserPassword = "true".equalsIgnoreCase(params.getFirst("ManageMasterUserPassword"));
        String masterUserSecretKmsKeyId = params.getFirst("MasterUserSecretKmsKeyId");
        String engineMode = params.getFirst("EngineMode");
        boolean storageEncrypted = "true".equalsIgnoreCase(params.getFirst("StorageEncrypted"));
        Integer backupRetentionPeriodParam = parseIntegerParam(params, "BackupRetentionPeriod");
        int backupRetentionPeriod = backupRetentionPeriodParam != null ? backupRetentionPeriodParam : 1;
        RdsService.validateBackupRetentionPeriod(backupRetentionPeriod);

        if (engineVersion == null) {
            engineVersion = defaultEngineVersion(engine);
        }

        try {
            Boolean copyTagsToSnapshot = parseOptionalBoolean(params, "CopyTagsToSnapshot");
            List<String> exports = cloudwatchLogsExports(params);
            List<DbRoleAssociation> associatedRoles = parseAssociatedRoles(params);
            service.validateClusterRoleAssociations(id, engine, associatedRoles);
            boolean enableHttpEndpoint = Boolean.TRUE.equals(parseOptionalBoolean(params, "EnableHttpEndpoint"));
            Boolean deletionProtection = parseOptionalBoolean(params, "DeletionProtection");
            String globalCluster = params.getFirst("GlobalClusterIdentifier");
            if (enableHttpEndpoint && (globalCluster == null || globalCluster.isBlank())) {
                // A global cluster's members take its Aurora engine; any other create names its own.
                RdsService.requireDataApiEngine(engine);
            }
            Double serverlessV2Min = parseDoubleParam(params, "ServerlessV2ScalingConfiguration.MinCapacity");
            Double serverlessV2Max = parseDoubleParam(params, "ServerlessV2ScalingConfiguration.MaxCapacity");
            Integer serverlessV2SecondsUntilAutoPause = parseIntegerParam(
                    params, "ServerlessV2ScalingConfiguration.SecondsUntilAutoPause");
            Integer requestedPort = parseIntegerParam(params, "Port");
            String globalClusterIdentifier = params.getFirst("GlobalClusterIdentifier");
            boolean protectedCluster = Boolean.TRUE.equals(deletionProtection);
            String[] windows = BackupWindows.effectiveWindows(true,
                    params.getFirst("PreferredBackupWindow"), params.getFirst("PreferredMaintenanceWindow"), null, null);
            // parsed before any mutating call so a malformed value leaves no cluster behind
            List<String> securityGroupIds = hasMemberKeys(params, "VpcSecurityGroupIds")
                    ? vpcSecurityGroupIds(params) : null;
            Integer instanceStorage = parseIntegerParam(params, "AllocatedStorage");
            Integer instanceIops = parseIntegerParam(params, "Iops");
            DbClusterMonitoringSettings monitoring = clusterMonitoringSettings(params);
            monitoring.validate();
            List<String> availabilityZones = service.requireClusterAvailabilityZones(region, dbSubnetGroupName,
                    availabilityZone, clusterAvailabilityZones(params));
            availabilityZone = RdsService.clusterWriterZone(availabilityZone, multiAz, availabilityZones);
            DbCluster cluster;
            if (globalClusterIdentifier != null && !globalClusterIdentifier.isBlank()) {
                cluster = service.createDbClusterInGlobalCluster(globalClusterIdentifier, id, engine,
                        params.getFirst("EngineVersion"), masterUsername, masterPassword, databaseName,
                        iamEnabled, paramGroupName, dbSubnetGroupName, availabilityZone, multiAz, region,
                        serverlessV2Min, serverlessV2Max, serverlessV2SecondsUntilAutoPause,
                        manageMasterUserPassword, masterUserSecretKmsKeyId, engineMode, storageEncrypted,
                        requestedPort, protectedCluster);
            } else {
                cluster = service.createDbCluster(id, engine, engineVersion, masterUsername,
                        masterPassword, databaseName, iamEnabled, paramGroupName,
                        dbSubnetGroupName, availabilityZone, multiAz, region,
                        serverlessV2Min, serverlessV2Max, serverlessV2SecondsUntilAutoPause,
                        manageMasterUserPassword, masterUserSecretKmsKeyId, engineMode, storageEncrypted,
                        requestedPort, protectedCluster);
            }
            Map<String, String> tags = parseTags(params);
            String kmsKeyId = params.getFirst("KmsKeyId");
            if (!tags.isEmpty()) {
                service.addTagsToResource(cluster.getDbClusterArn(), tags, region);
            }
            if (kmsKeyId != null && !kmsKeyId.isBlank()) {
                cluster = service.setNewDbClusterKmsKeyId(region, id, kmsKeyId);
            } else if (!tags.isEmpty()) {
                cluster = service.getDbCluster(id, region);
            }
            // Checks that need the stored cluster; a refusal deletes the cluster this request created.
            try {
                // the groups are checked against the VPC the new cluster was placed in
                service.requireClusterSecurityGroups(region, id, securityGroupIds);
                service.setClusterAvailabilityZones(region, id, availabilityZones);
                service.setMultiAzClusterInstances(region, id, params.getFirst("DBClusterInstanceClass"),
                        instanceStorage, params.getFirst("StorageType"), instanceIops);
                service.setClusterMonitoringSettings(region, id, monitoring, true);
                if (!associatedRoles.isEmpty()) {
                    cluster = service.addRolesToNewDbCluster(region, id, associatedRoles);
                }
            } catch (AwsException e) {
                if (protectedCluster) {
                    service.setDeletionProtection(region, id, false);
                }
                service.deleteDbCluster(id, region);
                throw e;
            }
            if (enableHttpEndpoint) {
                cluster = service.setHttpEndpoint(region, id, true);
            }
            if (backupRetentionPeriodParam != null) {
                cluster = service.setBackupRetentionPeriod(region, id, backupRetentionPeriod);
            }
            if (copyTagsToSnapshot != null || exports != null) {
                cluster = service.setClusterSnapshotAndLogSettings(region, id, copyTagsToSnapshot, exports, null);
            }
            cluster = service.setDbClusterRequestSettings(id, region, securityGroupIds, windows[0], windows[1]);
            String result = dbClusterXml(cluster);
            return Response.ok(AwsQueryResponse.envelope("CreateDBCluster", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private static List<String> clusterAvailabilityZones(MultivaluedMap<String, String> params) {
        return AwsQueryLists.values(params, "AvailabilityZones", "AvailabilityZone");
    }

    /** The Enhanced Monitoring, Performance Insights and Database Insights members of a Create/ModifyDBCluster. */
    private static DbClusterMonitoringSettings clusterMonitoringSettings(MultivaluedMap<String, String> params) {
        return new DbClusterMonitoringSettings(
                parseIntegerParam(params, "MonitoringInterval"),
                params.getFirst("MonitoringRoleArn"),
                parseOptionalBoolean(params, "EnablePerformanceInsights"),
                parseIntegerParam(params, "PerformanceInsightsRetentionPeriod"),
                params.getFirst("DatabaseInsightsMode"));
    }

    private static Double parseDoubleParam(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " must be a number.", 400);
        }
    }

    private static Integer parseIntegerParam(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " must be an integer.", 400);
        }
    }

    private Response handleDescribeDbClusters(
            MultivaluedMap<String, String> params, String region) {
        String identifier = params.getFirst("DBClusterIdentifier");
        String filterId = identifier;
        if (filterId == null || filterId.isBlank()) {
            filterId = extractRdsFilterValue(params, "db-cluster-id");
        }
        try {
            Collection<DbCluster> result = service.listDbClusters(filterId, region);
            // AWS parity: the DBClusterIdentifier PARAMETER faults with
            // DBClusterNotFoundFault when no cluster matches, while the
            // db-cluster-id Filters form returns an empty list.
            if (identifier != null && !identifier.isBlank() && result.isEmpty()) {
                throw new AwsException("DBClusterNotFoundFault",
                        "DBCluster " + identifier + " not found.", 404);
            }
            List<String> engines = engineFilter(params);
            XmlBuilder xml = new XmlBuilder().start("DBClusters");
            for (DbCluster c : result) {
                if (engines.isEmpty() || engines.contains(clusterEngine(c))) {
                    xml.start("DBCluster").raw(dbClusterInnerXml(c)).end("DBCluster");
                }
            }
            // The list form covers the whole RDS family: a live account lists DocumentDB and
            // Neptune clusters here too. The identifier form is routed to the store that owns the
            // identifier.
            if (identifier == null || identifier.isBlank()) {
                if (engines.isEmpty() || engines.contains(DOCDB_ENGINE)) {
                    for (String row : docDbQueryHandler.clusterRowsXml(filterId)) {
                        xml.start("DBCluster").raw(row).end("DBCluster");
                    }
                }
                if (engines.isEmpty() || engines.contains(NEPTUNE_ENGINE)) {
                    for (String row : neptuneQueryHandler.clusterRowsXml(filterId, region)) {
                        xml.start("DBCluster").raw(row).end("DBCluster");
                    }
                }
            }
            xml.end("DBClusters");
            return Response.ok(AwsQueryResponse.envelope("DescribeDBClusters", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDeleteDbCluster(
            MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbCluster cluster = service.getDbCluster(id, region);
            service.deleteDbCluster(id, region, !Boolean.FALSE.equals(parseOptionalBoolean(params, "DeleteAutomatedBackups")));
            String result = dbClusterXml(cluster);
            return Response.ok(AwsQueryResponse.envelope("DeleteDBCluster", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleModifyDbCluster(
            MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        String newPassword = params.getFirst("MasterUserPassword");
        String iamStr = params.getFirst("EnableIAMDatabaseAuthentication");
        Boolean iamEnabled = iamStr != null ? Boolean.parseBoolean(iamStr) : null;
        String manageStr = params.getFirst("ManageMasterUserPassword");
        Boolean manageMasterUserPassword = manageStr != null ? Boolean.parseBoolean(manageStr) : null;
        String masterUserSecretKmsKeyId = params.getFirst("MasterUserSecretKmsKeyId");
        try {
            RdsService.validatePasswordNotManaged(manageMasterUserPassword, newPassword);
            Boolean copyTagsToSnapshot = parseOptionalBoolean(params, "CopyTagsToSnapshot");
            LogExportChanges exportChanges = cloudwatchLogsExportChanges(params);
            Double serverlessV2Min = parseDoubleParam(params, "ServerlessV2ScalingConfiguration.MinCapacity");
            Double serverlessV2Max = parseDoubleParam(params, "ServerlessV2ScalingConfiguration.MaxCapacity");
            Integer serverlessV2SecondsUntilAutoPause = parseIntegerParam(
                    params, "ServerlessV2ScalingConfiguration.SecondsUntilAutoPause");
            Boolean enableHttpEndpoint = parseOptionalBoolean(params, "EnableHttpEndpoint");
            Integer modifyBackupRetentionPeriod = parseIntegerParam(params, "BackupRetentionPeriod");
            if (modifyBackupRetentionPeriod != null) {
                RdsService.validateBackupRetentionPeriod(modifyBackupRetentionPeriod);
            }
            Boolean deletionProtection = parseOptionalBoolean(params, "DeletionProtection");
            DbCluster current;
            try {
                current = service.getDbCluster(id, region);
            } catch (AwsException notFound) {
                if (!"DBClusterNotFoundFault".equals(notFound.getErrorCode())) {
                    throw notFound;
                }
                // AWS words a modify of a missing cluster this way, unlike the describe and delete paths
                throw new AwsException("DBClusterNotFoundFault", "DBCluster not found", 404);
            }
            if (Boolean.TRUE.equals(enableHttpEndpoint)) {
                RdsService.requireDataApiEngine(current.getEngineIdentifier());
            }
            BackupWindows.effectiveWindows(false, params.getFirst("PreferredBackupWindow"),
                    params.getFirst("PreferredMaintenanceWindow"), current.getPreferredBackupWindow(),
                    current.getPreferredMaintenanceWindow());
            // parsed before any mutating call so a malformed value changes nothing
            List<String> securityGroupIds = hasMemberKeys(params, "VpcSecurityGroupIds")
                    ? vpcSecurityGroupIds(params) : null;
            Integer instanceStorage = parseIntegerParam(params, "AllocatedStorage");
            Integer instanceIops = parseIntegerParam(params, "Iops");
            service.requireClusterSecurityGroups(region, id, securityGroupIds);
            DbClusterMonitoringSettings monitoring = clusterMonitoringSettings(params);
            if (!monitoring.isEmpty()) {
                service.validateClusterMonitoringSettings(region, id, monitoring);
            }
            DbCluster cluster = service.modifyDbCluster(id, newPassword, iamEnabled,
                    serverlessV2Min, serverlessV2Max, serverlessV2SecondsUntilAutoPause,
                    manageMasterUserPassword, masterUserSecretKmsKeyId,
                    params.getFirst("DBClusterParameterGroupName"),
                    Boolean.TRUE.equals(parseOptionalBoolean(params, "RotateMasterUserPassword")),
                    Boolean.TRUE.equals(parseOptionalBoolean(params, "ApplyImmediately")), region);
            if (enableHttpEndpoint != null) {
                cluster = service.setHttpEndpoint(region, id, enableHttpEndpoint);
            }
            if (modifyBackupRetentionPeriod != null) {
                cluster = service.setBackupRetentionPeriod(region, id, modifyBackupRetentionPeriod);
            }
            if (copyTagsToSnapshot != null || exportChanges != null) {
                cluster = service.setClusterSnapshotAndLogSettings(region, id, copyTagsToSnapshot, null, exportChanges);
            }
            // A Multi-AZ DB cluster's instances, which ModifyDBCluster resizes as CreateDBCluster sized them.
            service.setMultiAzClusterInstances(region, id, params.getFirst("DBClusterInstanceClass"), instanceStorage,
                    params.getFirst("StorageType"), instanceIops);
            cluster = service.setDbClusterRequestSettings(id, region, securityGroupIds,
                    params.getFirst("PreferredBackupWindow"), params.getFirst("PreferredMaintenanceWindow"));
            if (!monitoring.isEmpty()) {
                cluster = service.setClusterMonitoringSettings(region, id, monitoring, false);
            }
            if (deletionProtection != null) {
                cluster = service.setDeletionProtection(region, id, deletionProtection);
            }
            String result = dbClusterXml(cluster);
            return Response.ok(AwsQueryResponse.envelope("ModifyDBCluster", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    // ── Parameter Groups ──────────────────────────────────────────────────────

    private Response handleCreateDbParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBParameterGroupName");
        String family = params.getFirst("DBParameterGroupFamily");
        String description = params.getFirst("Description");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbParameterGroup group = service.createDbParameterGroup(
                    name, family, description, region);
            // Tags given at create are readable back on a live account.
            Map<String, String> tags = parseTags(params);
            if (!tags.isEmpty()) {
                service.addTagsToResource(group.getDbParameterGroupArn(), tags, region);
            }
            String result = paramGroupXml(group);
            return Response.ok(AwsQueryResponse.envelope("CreateDBParameterGroup", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDescribeDbParameterGroups(
            MultivaluedMap<String, String> params, String region) {
        String filterName = params.getFirst("DBParameterGroupName");
        try {
            int limit = recordPageLimit(params);
            int offset = parseMarker(params.getFirst("Marker"));
            PaginatedResult<DbParameterGroup> page = recordPage(
                    List.copyOf(service.listDbParameterGroups(filterName, region)), offset, limit);
            XmlBuilder xml = new XmlBuilder().start("DBParameterGroups");
            for (DbParameterGroup g : page.items()) {
                xml.start("DBParameterGroup").raw(paramGroupInnerXml(g)).end("DBParameterGroup");
            }
            xml.end("DBParameterGroups");
            if (page.nextToken() != null) {
                xml.elem("Marker", page.nextToken());
            }
            return Response.ok(AwsQueryResponse.envelope("DescribeDBParameterGroups", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDeleteDbParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBParameterGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            service.deleteDbParameterGroup(name, region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("DeleteDBParameterGroup", AwsNamespaces.RDS)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleModifyDbParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBParameterGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        Map<String, String> parameters = parseParameterMember(params, "ParameterValue");
        try {
            DbParameterGroup group = service.modifyDbParameterGroup(name, parameters, parseApplyMethods(params), region);
            String result = new XmlBuilder()
                    .elem("DBParameterGroupName", group.getDbParameterGroupName())
                    .build();
            return Response.ok(AwsQueryResponse.envelope("ModifyDBParameterGroup", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    /**
     * ApplyMethod of each modified parameter; omitted means the provider default. The RDS model
     * declares the {@code ApplyMethod} enum as {@code immediate | pending-reboot}, so anything else
     * is refused before the group is touched.
     */
    private static Map<String, String> parseApplyMethods(MultivaluedMap<String, String> params) {
        Map<String, String> methods = parseParameterMember(params, "ApplyMethod");
        for (Map.Entry<String, String> e : methods.entrySet()) {
            if (!"immediate".equals(e.getValue()) && !"pending-reboot".equals(e.getValue())) {
                throw new AwsException("InvalidParameterValue", "Invalid ApplyMethod '" + e.getValue()
                        + "' for parameter " + e.getKey() + ". Valid values: immediate, pending-reboot.", 400);
            }
        }
        return methods;
    }

    /**
     * Parses {@code member} of each entry in the {@code Parameters} list of a modify request, keyed
     * by name; entries without it are skipped. The RDS model declares the list
     * with {@code locationName: Parameter}, so every SDK and the CLI send
     * {@code Parameters.Parameter.N.*}; the {@code Parameters.member.N.*} form is the plain Query
     * encoding older or hand-built callers use, and is accepted as well.
     */
    private static Map<String, String> parseParameterMember(MultivaluedMap<String, String> params, String member) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String prefix : List.of("Parameters.Parameter", "Parameters.member")) {
            for (int n = 1; ; n++) {
                String paramName = params.getFirst(prefix + "." + n + ".ParameterName");
                if (paramName == null) {
                    break;
                }
                String value = params.getFirst(prefix + "." + n + "." + member);
                if (value != null) {
                    values.put(paramName, value);
                }
            }
        }
        return values;
    }

    private Response handleCopyDbParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String source = params.getFirst("SourceDBParameterGroupIdentifier");
        String target = params.getFirst("TargetDBParameterGroupIdentifier");
        String description = params.getFirst("TargetDBParameterGroupDescription");
        Response missing = firstMissingParam(
                "SourceDBParameterGroupIdentifier", source,
                "TargetDBParameterGroupIdentifier", target,
                "TargetDBParameterGroupDescription", description);
        if (missing != null) {
            return missing;
        }
        try {
            DbParameterGroup group = service.copyDbParameterGroup(source, target, description, region);
            Map<String, String> tags = parseTags(params);
            if (!tags.isEmpty()) {
                service.addTagsToResource(group.getDbParameterGroupArn(), tags, region);
            }
            return Response.ok(AwsQueryResponse.envelope("CopyDBParameterGroup", AwsNamespaces.RDS,
                    paramGroupXml(group))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleResetDbParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBParameterGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbParameterGroup group = service.resetDbParameterGroup(name,
                    Boolean.TRUE.equals(parseOptionalBoolean(params, "ResetAllParameters")), parameterNames(params), region);
            String result = new XmlBuilder()
                    .elem("DBParameterGroupName", group.getDbParameterGroupName())
                    .build();
            return Response.ok(AwsQueryResponse.envelope("ResetDBParameterGroup", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    /** The parameter names of a modify or reset request, in either list encoding. */
    private static List<String> parameterNames(MultivaluedMap<String, String> params) {
        List<String> names = new ArrayList<>();
        for (String prefix : List.of("Parameters.Parameter", "Parameters.member")) {
            for (int n = 1; ; n++) {
                String paramName = params.getFirst(prefix + "." + n + ".ParameterName");
                if (paramName == null) {
                    break;
                }
                names.add(paramName);
            }
        }
        return names;
    }

    /** Floci models no system parameters: a describe of those sources lists nothing. */
    private static boolean requestsUnmodeledSource(String source) {
        return "system".equals(source) || "engine-default".equals(source);
    }

    /**
     * Writes parameter rows to the XML builder, applying the Source filter.
     */
    private static void writeParameterRows(XmlBuilder xml, Map<String, String> parameters,
                                           Map<String, String> applyMethods, String sourceFilter) {
        if (requestsUnmodeledSource(sourceFilter)) {
            return;
        }
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            xml.start("Parameter")
               .elem("ParameterName", entry.getKey())
               .elem("ParameterValue", entry.getValue())
               .elem("Source", "user")
               .elem("IsModifiable", true)
               .elem("ApplyMethod", applyMethods.getOrDefault(entry.getKey(), "immediate"))
               .end("Parameter");
        }
    }



    private Response handleDescribeDbParameters(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBParameterGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbParameterGroup group = service.getDbParameterGroup(name, region);
            XmlBuilder xml = new XmlBuilder().start("Parameters");
            writeParameterRows(xml, group.getParameters(), group.getApplyMethods(), params.getFirst("Source"));
            xml.end("Parameters");
            return Response.ok(AwsQueryResponse.envelope("DescribeDBParameters", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    // ── Cluster Parameter Groups ──────────────────────────────────────────────

    private Response handleCreateDbClusterParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBClusterParameterGroupName");
        String family = params.getFirst("DBParameterGroupFamily");
        String description = params.getFirst("Description");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbClusterParameterGroup group = service.createDbClusterParameterGroup(
                    name, family, description, region);
            Map<String, String> tags = parseTags(params);
            if (!tags.isEmpty()) {
                service.addTagsToResource(group.getDbClusterParameterGroupArn(), tags, region);
            }
            String result = clusterParamGroupXml(group);
            return Response.ok(AwsQueryResponse.envelope("CreateDBClusterParameterGroup", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDescribeDbClusterParameterGroups(
            MultivaluedMap<String, String> params, String region) {
        String filterName = params.getFirst("DBClusterParameterGroupName");
        try {
            int limit = recordPageLimit(params);
            int offset = parseMarker(params.getFirst("Marker"));
            List<DbClusterParameterGroup> all = new ArrayList<>(
                    service.listDbClusterParameterGroups(filterName, region));
            PaginatedResult<DbClusterParameterGroup> page = recordPage(all, offset, limit);
            XmlBuilder xml = new XmlBuilder().start("DBClusterParameterGroups");
            for (DbClusterParameterGroup g : page.items()) {
                xml.start("DBClusterParameterGroup").raw(clusterParamGroupInnerXml(g)).end("DBClusterParameterGroup");
            }
            xml.end("DBClusterParameterGroups");
            if (page.nextToken() != null) {
                xml.elem("Marker", page.nextToken());
            }
            return Response.ok(AwsQueryResponse.envelope("DescribeDBClusterParameterGroups", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDeleteDbClusterParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBClusterParameterGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            service.deleteDbClusterParameterGroup(name, region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("DeleteDBClusterParameterGroup", AwsNamespaces.RDS)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleModifyDbClusterParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBClusterParameterGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        Map<String, String> parameters = parseParameterMember(params, "ParameterValue");
        try {
            DbClusterParameterGroup group = service.modifyDbClusterParameterGroup(
                    name, parameters, parseApplyMethods(params), region);
            String result = new XmlBuilder()
                    .elem("DBClusterParameterGroupName", group.getDbClusterParameterGroupName())
                    .build();
            return Response.ok(AwsQueryResponse.envelope("ModifyDBClusterParameterGroup", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleCopyDbClusterParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String source = params.getFirst("SourceDBClusterParameterGroupIdentifier");
        String target = params.getFirst("TargetDBClusterParameterGroupIdentifier");
        String description = params.getFirst("TargetDBClusterParameterGroupDescription");
        Response missing = firstMissingParam(
                "SourceDBClusterParameterGroupIdentifier", source,
                "TargetDBClusterParameterGroupIdentifier", target,
                "TargetDBClusterParameterGroupDescription", description);
        if (missing != null) {
            return missing;
        }
        try {
            DbClusterParameterGroup group = service.copyDbClusterParameterGroup(source, target, description, region);
            Map<String, String> tags = parseTags(params);
            if (!tags.isEmpty()) {
                service.addTagsToResource(group.getDbClusterParameterGroupArn(), tags, region);
            }
            return Response.ok(AwsQueryResponse.envelope("CopyDBClusterParameterGroup", AwsNamespaces.RDS,
                    clusterParamGroupXml(group))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleResetDbClusterParameterGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBClusterParameterGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbClusterParameterGroup group = service.resetDbClusterParameterGroup(name,
                    Boolean.TRUE.equals(parseOptionalBoolean(params, "ResetAllParameters")), parameterNames(params), region);
            String result = new XmlBuilder()
                    .elem("DBClusterParameterGroupName", group.getDbClusterParameterGroupName())
                    .build();
            return Response.ok(AwsQueryResponse.envelope("ResetDBClusterParameterGroup", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDescribeDbClusterParameters(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBClusterParameterGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterParameterGroupName is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbClusterParameterGroup group = service.getDbClusterParameterGroup(name, region);
            XmlBuilder xml = new XmlBuilder().start("Parameters");
            writeParameterRows(xml, group.getParameters(), group.getApplyMethods(), params.getFirst("Source"));
            xml.end("Parameters");
            return Response.ok(AwsQueryResponse.envelope("DescribeDBClusterParameters", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    // ── Option Groups ─────────────────────────────────────────────────────────

    private Response handleCreateOptionGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("OptionGroupName");
        String engineName = params.getFirst("EngineName");
        String majorEngineVersion = params.getFirst("MajorEngineVersion");
        String description = params.getFirst("OptionGroupDescription");
        Response missing = firstMissingParam(
                "OptionGroupName", name,
                "EngineName", engineName,
                "MajorEngineVersion", majorEngineVersion,
                "OptionGroupDescription", description);
        if (missing != null) {
            return missing;
        }
        OptionGroup group = service.createOptionGroup(
                name, engineName, majorEngineVersion, description, parseTags(params), region);
        return Response.ok(AwsQueryResponse.envelope(
                "CreateOptionGroup", AwsNamespaces.RDS, optionGroupXml(group))).build();
    }

    private Response handleCopyOptionGroup(
            MultivaluedMap<String, String> params, String region) {
        String source = params.getFirst("SourceOptionGroupIdentifier");
        String target = params.getFirst("TargetOptionGroupIdentifier");
        String description = params.getFirst("TargetOptionGroupDescription");
        Response missing = firstMissingParam(
                "SourceOptionGroupIdentifier", source,
                "TargetOptionGroupIdentifier", target,
                "TargetOptionGroupDescription", description);
        if (missing != null) {
            return missing;
        }
        OptionGroup group = service.copyOptionGroup(source, target, description, parseTags(params), region);
        return Response.ok(AwsQueryResponse.envelope(
                "CopyOptionGroup", AwsNamespaces.RDS, optionGroupXml(group))).build();
    }

    private Response handleDescribeOptionGroups(
            MultivaluedMap<String, String> params, String region) {
        Collection<OptionGroup> result = service.listOptionGroups(
                params.getFirst("OptionGroupName"),
                params.getFirst("EngineName"),
                params.getFirst("MajorEngineVersion"),
                region);
        XmlBuilder xml = new XmlBuilder().start("OptionGroupsList");
        for (OptionGroup group : result) {
            xml.start("OptionGroup").raw(optionGroupInnerXml(group)).end("OptionGroup");
        }
        xml.end("OptionGroupsList");
        return Response.ok(AwsQueryResponse.envelope(
                "DescribeOptionGroups", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleModifyOptionGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("OptionGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "OptionGroupName is required.", AwsNamespaces.RDS, 400);
        }
        OptionGroup group = service.modifyOptionGroup(name,
                parseOptionConfigurations(params),
                memberList(params, "OptionsToRemove"),
                region);
        return Response.ok(AwsQueryResponse.envelope(
                "ModifyOptionGroup", AwsNamespaces.RDS, optionGroupXml(group))).build();
    }

    private Response handleDeleteOptionGroup(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("OptionGroupName");
        if (name == null || name.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "OptionGroupName is required.", AwsNamespaces.RDS, 400);
        }
        service.deleteOptionGroup(name, region);
        return Response.ok(AwsQueryResponse.envelopeNoResult(
                "DeleteOptionGroup", AwsNamespaces.RDS)).build();
    }

    /**
     * Returns an {@code InvalidParameterValue} response for the first blank value in the given
     * name/value pairs, or {@code null} when they are all present.
     */
    private static Response firstMissingParam(String... nameValuePairs) {
        for (int i = 0; i < nameValuePairs.length; i += 2) {
            String value = nameValuePairs[i + 1];
            if (value == null || value.isBlank()) {
                return AwsQueryResponse.error("InvalidParameterValue",
                        nameValuePairs[i] + " is required.", AwsNamespaces.RDS, 400);
            }
        }
        return null;
    }

    /**
     * Parses {@code OptionsToInclude.OptionConfiguration.N.*}, and the generic {@code OptionsToInclude.member.N.*} and
     * bare encodings, as every Query list is read ({@link AwsQueryLists}): every N, in order, past a gap too, as IAM
     * reads the roles the option settings pass. An option naming no {@code OptionName} is left out.
     */
    private static List<OptionGroupOption> parseOptionConfigurations(
            MultivaluedMap<String, String> params) {
        List<OptionGroupOption> options = new ArrayList<>();
        for (AwsQueryLists.IndexedMember member
                : AwsQueryLists.members(params, "OptionsToInclude", "OptionConfiguration")) {
            String base = member.prefix() + ".";
            String optionName = params.getFirst(base + "OptionName");
            if (optionName != null) {
                OptionGroupOption option = new OptionGroupOption(optionName);
                option.setOptionVersion(params.getFirst(base + "OptionVersion"));
                String port = params.getFirst(base + "Port");
                if (port != null && !port.isBlank()) {
                    try {
                        option.setPort(Integer.parseInt(port.trim()));
                    } catch (NumberFormatException e) {
                        throw new AwsException("InvalidParameterValue",
                                "Port must be an integer for option " + optionName + ".", 400);
                    }
                }
                option.setOptionSettings(parseOptionSettings(params, base));
                option.setVpcSecurityGroupMemberships(
                        memberList(params, base + "VpcSecurityGroupMemberships"));
                option.setDbSecurityGroupMemberships(
                        memberList(params, base + "DBSecurityGroupMemberships"));
                options.add(option);
            }
        }
        return options;
    }

    /**
     * An option's {@code OptionSettings}, read as {@link #parseOptionConfigurations} reads the options: every setting,
     * past a gap too, the last of a name winning; a setting naming no {@code Name} is left out.
     */
    private static Map<String, String> parseOptionSettings(
            MultivaluedMap<String, String> params, String optionPrefix) {
        Map<String, String> settings = new LinkedHashMap<>();
        for (AwsQueryLists.IndexedMember setting
                : AwsQueryLists.members(params, optionPrefix + "OptionSettings", "OptionSetting")) {
            String settingName = params.getFirst(setting.prefix() + ".Name");
            if (settingName != null) {
                settings.put(settingName, params.getFirst(setting.prefix() + ".Value"));
            }
        }
        return settings;
    }

    private Response handleCreateDbSnapshot(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBSnapshotIdentifier");
        String instanceId = params.getFirst("DBInstanceIdentifier");
        if (snapshotId == null || snapshotId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBSnapshotIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        if (instanceId == null || instanceId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbSnapshot snapshot =
                    service.createDbSnapshot(snapshotId, instanceId, parseTags(params), region);
            String result = dbSnapshotXml(snapshot);
            return Response.ok(AwsQueryResponse.envelope("CreateDBSnapshot", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDeleteDbSnapshot(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBSnapshotIdentifier");
        Response missing = firstMissingParam("DBSnapshotIdentifier", snapshotId);
        if (missing != null) {
            return missing;
        }
        DbSnapshot snapshot = service.deleteDbSnapshot(snapshotId, region);
        return Response.ok(AwsQueryResponse.envelope(
                "DeleteDBSnapshot", AwsNamespaces.RDS, dbSnapshotXml(snapshot))).build();
    }

    private Response handleCopyDbSnapshot(MultivaluedMap<String, String> params, String region) {
        String sourceId = params.getFirst("SourceDBSnapshotIdentifier");
        String targetId = params.getFirst("TargetDBSnapshotIdentifier");
        Response missing = firstMissingParam(
                "SourceDBSnapshotIdentifier", sourceId,
                "TargetDBSnapshotIdentifier", targetId);
        if (missing != null) {
            return missing;
        }
        Boolean copyTags = parseOptionalBoolean(params, "CopyTags");
        DbSnapshot snapshot = service.copyDbSnapshot(
                sourceId, targetId, Boolean.TRUE.equals(copyTags), parseTags(params),
                params.getFirst("OptionGroupName"), params.getFirst("KmsKeyId"), region);
        return Response.ok(AwsQueryResponse.envelope(
                "CopyDBSnapshot", AwsNamespaces.RDS, dbSnapshotXml(snapshot))).build();
    }

    private Response handleModifyDbSnapshot(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBSnapshotIdentifier");
        Response missing = firstMissingParam("DBSnapshotIdentifier", snapshotId);
        if (missing != null) {
            return missing;
        }
        DbSnapshot snapshot = service.modifyDbSnapshot(
                snapshotId, params.getFirst("EngineVersion"),
                params.getFirst("OptionGroupName"), region);
        return Response.ok(AwsQueryResponse.envelope(
                "ModifyDBSnapshot", AwsNamespaces.RDS, dbSnapshotXml(snapshot))).build();
    }

    private Response handleRestoreDbInstanceFromDbSnapshot(MultivaluedMap<String, String> params, String region) {
        String instanceId = params.getFirst("DBInstanceIdentifier");
        String snapshotId = params.getFirst("DBSnapshotIdentifier");
        String clusterSnapshotId = params.getFirst("DBClusterSnapshotIdentifier");
        if (instanceId == null || instanceId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBInstanceIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        // Exactly one names the snapshot: DBSnapshotIdentifier "Can't be specified when DBClusterSnapshotIdentifier is
        // specified. Must be specified when DBClusterSnapshotIdentifier isn't specified."
        boolean fromSnapshot = snapshotId != null && !snapshotId.isBlank();
        boolean fromClusterSnapshot = clusterSnapshotId != null && !clusterSnapshotId.isBlank();
        if (fromSnapshot == fromClusterSnapshot) {
            return AwsQueryResponse.error("InvalidParameterCombination", fromSnapshot
                    ? "DBSnapshotIdentifier can't be specified when DBClusterSnapshotIdentifier is specified"
                    : "DBSnapshotIdentifier must be specified when DBClusterSnapshotIdentifier isn't specified",
                    AwsNamespaces.RDS, 400);
        }
        String dbInstanceClass = params.getFirst("DBInstanceClass");
        String availabilityZone = params.getFirst("AvailabilityZone");
        boolean multiAz = Boolean.TRUE.equals(parseOptionalBoolean(params, "MultiAZ"));
        String dbSubnetGroupName = params.getFirst("DBSubnetGroupName");

        List<String> vpcSecurityGroupIds = new ArrayList<>();
        for (int i = 1; ; i++) {
            String sg = params.getFirst("VpcSecurityGroupIds.VpcSecurityGroupId." + i);
            if (sg == null) break;
            vpcSecurityGroupIds.add(sg);
        }

        Map<String, String> tags = parseTags(params);

        try {
            Integer requestedPort = parseIntegerParam(params, "Port");
            Boolean iamEnabled = parseOptionalBoolean(params, "EnableIAMDatabaseAuthentication");
            Integer iops = parseIntegerParam(params, "Iops");
            DbInstance instance = fromSnapshot
                    ? service.restoreDbInstanceFromDbSnapshot(instanceId, snapshotId,
                            dbInstanceClass, availabilityZone, multiAz, dbSubnetGroupName,
                            vpcSecurityGroupIds, tags, region, requestedPort, iamEnabled,
                            params.getFirst("StorageType"), params.getFirst("CACertificateIdentifier"), iops,
                            params.getFirst("Engine"))
                    : service.restoreDbInstanceFromDbClusterSnapshot(instanceId, clusterSnapshotId,
                            dbInstanceClass, availabilityZone, multiAz, dbSubnetGroupName,
                            vpcSecurityGroupIds, tags, region, requestedPort, iamEnabled,
                            params.getFirst("StorageType"), params.getFirst("CACertificateIdentifier"), iops,
                            params.getFirst("Engine"));
            String result = dbInstanceXml(instance);
            return Response.ok(AwsQueryResponse.envelope("RestoreDBInstanceFromDBSnapshot", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleStartExportTask(MultivaluedMap<String, String> params, String region) {
        String exportTaskIdentifier = params.getFirst("ExportTaskIdentifier");
        String sourceArn = params.getFirst("SourceArn");
        String s3BucketName = params.getFirst("S3BucketName");
        String iamRoleArn = params.getFirst("IamRoleArn");
        String kmsKeyId = params.getFirst("KmsKeyId");
        Response missing = firstMissingParam(
                "ExportTaskIdentifier", exportTaskIdentifier,
                "SourceArn", sourceArn,
                "S3BucketName", s3BucketName,
                "IamRoleArn", iamRoleArn,
                "KmsKeyId", kmsKeyId);
        if (missing != null) {
            return missing;
        }
        ExportTask task = exportTaskService.startExportTask(exportTaskIdentifier, sourceArn, s3BucketName,
                params.getFirst("S3Prefix"), iamRoleArn, kmsKeyId, memberList(params, "ExportOnly"), region);
        return Response.ok(AwsQueryResponse.envelope("StartExportTask", AwsNamespaces.RDS, exportTaskXml(task)))
                .build();
    }

    private Response handleDescribeExportTasks(MultivaluedMap<String, String> params, String region) {
        String sourceType = params.getFirst("SourceType");
        if (sourceType != null && !List.of("SNAPSHOT", "CLUSTER").contains(sourceType)) {
            throw new AwsException("InvalidParameterValue", "SourceType must be SNAPSHOT or CLUSTER.", 400);
        }
        int limit = recordPageLimit(params);
        Map<String, List<String>> filters = new LinkedHashMap<>();
        for (int i = 1; params.getFirst("Filters.Filter." + i + ".Name") != null; i++) {
            String name = params.getFirst("Filters.Filter." + i + ".Name");
            filters.put(name, extractRdsFilterValues(params, name));
        }
        List<ExportTask> all = exportTaskService.describeExportTasks(params.getFirst("ExportTaskIdentifier"),
                params.getFirst("SourceArn"), sourceType, filters, region);
        PaginatedResult<ExportTask> page = recordPage(all, parseMarker(params.getFirst("Marker")), limit);
        XmlBuilder xml = new XmlBuilder().start("ExportTasks");
        for (ExportTask task : page.items()) {
            xml.start("ExportTask").raw(exportTaskXml(task)).end("ExportTask");
        }
        xml.end("ExportTasks");
        if (page.nextToken() != null) {
            xml.elem("Marker", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeExportTasks", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleCancelExportTask(MultivaluedMap<String, String> params, String region) {
        String exportTaskIdentifier = params.getFirst("ExportTaskIdentifier");
        Response missing = firstMissingParam("ExportTaskIdentifier", exportTaskIdentifier);
        if (missing != null) {
            return missing;
        }
        ExportTask task = exportTaskService.cancelExportTask(exportTaskIdentifier, region);
        return Response.ok(AwsQueryResponse.envelope("CancelExportTask", AwsNamespaces.RDS, exportTaskXml(task)))
                .build();
    }

    static String exportTaskXml(ExportTask task) {
        XmlBuilder xml = new XmlBuilder()
                .elem("ExportTaskIdentifier", task.getExportTaskIdentifier())
                .elem("SourceArn", task.getSourceArn())
                .elem("SourceType", task.getSourceType());
        if (!task.getExportOnly().isEmpty()) {
            xml.start("ExportOnly");
            for (String entry : task.getExportOnly()) {
                xml.elem("member", entry);
            }
            xml.end("ExportOnly");
        }
        xml.elem("SnapshotTime", task.getSnapshotTime() != null ? task.getSnapshotTime().toString() : null)
                .elem("TaskStartTime", task.getTaskStartTime() != null ? task.getTaskStartTime().toString() : null)
                .elem("TaskEndTime", task.getTaskEndTime() != null ? task.getTaskEndTime().toString() : null)
                .elem("S3Bucket", task.getS3Bucket())
                .elem("S3Prefix", task.getS3Prefix())
                .elem("IamRoleArn", task.getIamRoleArn())
                .elem("KmsKeyId", task.getKmsKeyId())
                .elem("Status", task.getStatus())
                .elem("PercentProgress", task.getPercentProgress())
                .elem("TotalExtractedDataInGB", task.getTotalExtractedDataInGb())
                .elem("FailureCause", task.getFailureCause())
                .elem("WarningMessage", task.getWarningMessage());
        return xml.build();
    }

    // ── Zero-ETL integrations ─────────────────────────────────────────────────

    private Response handleCreateIntegration(MultivaluedMap<String, String> params, String region) {
        String integrationName = params.getFirst("IntegrationName");
        String sourceArn = params.getFirst("SourceArn");
        String targetArn = params.getFirst("TargetArn");
        Response missing = firstMissingParam(
                "SourceArn", sourceArn,
                "TargetArn", targetArn,
                "IntegrationName", integrationName);
        if (missing != null) {
            return missing;
        }
        Integration integration = integrationService.createIntegration(new RdsIntegrationService.CreateRequest(
                integrationName, sourceArn, targetArn, params.getFirst("KMSKeyId"),
                encryptionContext(params), parseTags(params), params.getFirst("DataFilter"),
                params.getFirst("Description")), region);
        return Response.ok(AwsQueryResponse.envelope("CreateIntegration", AwsNamespaces.RDS,
                integrationXml(integration))).build();
    }

    private Response handleDescribeIntegrations(MultivaluedMap<String, String> params, String region) {
        int limit = recordPageLimit(params);
        Map<String, List<String>> filters = new LinkedHashMap<>();
        for (int i = 1; params.getFirst("Filters.Filter." + i + ".Name") != null; i++) {
            String name = params.getFirst("Filters.Filter." + i + ".Name");
            filters.put(name, extractRdsFilterValues(params, name));
        }
        List<Integration> all = integrationService.describeIntegrations(
                params.getFirst("IntegrationIdentifier"), filters, region);
        PaginatedResult<Integration> page = recordPage(all, parseMarker(params.getFirst("Marker")), limit);
        XmlBuilder xml = new XmlBuilder().start("Integrations");
        for (Integration integration : page.items()) {
            xml.start("Integration").raw(integrationXml(integration)).end("Integration");
        }
        xml.end("Integrations");
        if (page.nextToken() != null) {
            xml.elem("Marker", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeIntegrations", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleModifyIntegration(MultivaluedMap<String, String> params, String region) {
        String identifier = params.getFirst("IntegrationIdentifier");
        Response missing = firstMissingParam("IntegrationIdentifier", identifier);
        if (missing != null) {
            return missing;
        }
        Integration integration = integrationService.modifyIntegration(identifier,
                params.getFirst("IntegrationName"), params.getFirst("DataFilter"),
                params.getFirst("Description"), region);
        return Response.ok(AwsQueryResponse.envelope("ModifyIntegration", AwsNamespaces.RDS,
                integrationXml(integration))).build();
    }

    private Response handleDeleteIntegration(MultivaluedMap<String, String> params, String region) {
        String identifier = params.getFirst("IntegrationIdentifier");
        Response missing = firstMissingParam("IntegrationIdentifier", identifier);
        if (missing != null) {
            return missing;
        }
        Integration integration = integrationService.deleteIntegration(identifier, region);
        return Response.ok(AwsQueryResponse.envelope("DeleteIntegration", AwsNamespaces.RDS,
                integrationXml(integration))).build();
    }

    /** Reads an {@code AdditionalEncryptionContext.entry.N.key} / {@code .value} map. */
    private static Map<String, String> encryptionContext(MultivaluedMap<String, String> params) {
        Map<String, String> context = new LinkedHashMap<>();
        for (int i = 1; ; i++) {
            String key = params.getFirst("AdditionalEncryptionContext.entry." + i + ".key");
            String value = params.getFirst("AdditionalEncryptionContext.entry." + i + ".value");
            if (key == null && value == null) {
                break;
            }
            if (key == null) {
                throw new AwsException("InvalidParameterValue",
                        "AdditionalEncryptionContext.entry." + i + ".key is required.", 400);
            }
            if (value == null) {
                throw new AwsException("InvalidParameterValue",
                        "AdditionalEncryptionContext.entry." + i + ".value is required.", 400);
            }
            context.put(key, value);
        }
        return context;
    }

    static String integrationXml(Integration integration) {
        XmlBuilder xml = new XmlBuilder()
                .elem("SourceArn", integration.getSourceArn())
                .elem("TargetArn", integration.getTargetArn())
                .elem("IntegrationName", integration.getIntegrationName())
                .elem("IntegrationArn", integration.getIntegrationArn())
                .elem("KMSKeyId", integration.getKmsKeyId());
        if (!integration.getAdditionalEncryptionContext().isEmpty()) {
            xml.start("AdditionalEncryptionContext");
            integration.getAdditionalEncryptionContext().forEach((key, value) -> xml.start("entry")
                    .elem("key", key)
                    .elem("value", value)
                    .end("entry"));
            xml.end("AdditionalEncryptionContext");
        }
        xml.elem("Status", integration.getStatus()).start("Tags");
        writeTags(xml, integration.getTags());
        xml.end("Tags")
                .elem("DataFilter", integration.getDataFilter())
                .elem("Description", integration.getDescription())
                .elem("CreateTime", integration.getCreateTime() != null
                        ? integration.getCreateTime().toString() : null)
                .start("Errors");
        for (Integration.IntegrationError error : integration.getErrors()) {
            xml.start("IntegrationError")
                    .elem("ErrorCode", error.getErrorCode())
                    .elem("ErrorMessage", error.getErrorMessage())
                    .end("IntegrationError");
        }
        xml.end("Errors");
        return xml.build();
    }

    private Response handleDescribeDbSnapshots(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBSnapshotIdentifier");
        String instanceId = params.getFirst("DBInstanceIdentifier");
        try {
            Collection<DbSnapshot> result =
                    service.describeDbSnapshots(snapshotId, instanceId, region);
            XmlBuilder xml = new XmlBuilder().start("DBSnapshots");
            for (DbSnapshot s : result) {
                xml.raw(dbSnapshotXml(s));
            }
            xml.end("DBSnapshots");
            return Response.ok(AwsQueryResponse.envelope("DescribeDBSnapshots", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDescribeDbSnapshotAttributes(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBSnapshotIdentifier");
        try {
            DbSnapshot snapshot =
                    service.describeDbSnapshotAttributes(snapshotId, region);
            String result = dbSnapshotAttributesResultXml(snapshot);
            return Response.ok(AwsQueryResponse.envelope(
                    "DescribeDBSnapshotAttributes", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleModifyDbSnapshotAttribute(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBSnapshotIdentifier");
        String attributeName = params.getFirst("AttributeName");
        try {
            DbSnapshot snapshot = service.modifyDbSnapshotAttribute(
                    snapshotId, attributeName, memberList(params, "ValuesToAdd"), memberList(params, "ValuesToRemove"), region);
            String result = dbSnapshotAttributesResultXml(snapshot);
            return Response.ok(AwsQueryResponse.envelope(
                    "ModifyDBSnapshotAttribute", AwsNamespaces.RDS, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDescribeDbProxies(MultivaluedMap<String, String> params, String region) {
        XmlBuilder xml = new XmlBuilder().start("DBProxies");
        for (DbProxy p : service.listDbProxies(params.getFirst("DBProxyName"), region)) {
            xml.start("member").raw(dbProxyInnerXml(p)).end("member");
        }
        xml.end("DBProxies");
        return Response.ok(AwsQueryResponse.envelope("DescribeDBProxies", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleCreateDbProxy(MultivaluedMap<String, String> params, String region) {
        String endpointNetworkType = params.getFirst("EndpointNetworkType");
        String targetConnectionNetworkType = params.getFirst("TargetConnectionNetworkType");
        validateDbProxyNetworkType(endpointNetworkType, "EndpointNetworkType", true, "IPV4, IPV6, or DUAL");
        validateDbProxyNetworkType(targetConnectionNetworkType, "TargetConnectionNetworkType", false, "IPV4 or IPV6");
        String name = params.getFirst("DBProxyName");
        String engineFamily = params.getFirst("EngineFamily");
        boolean requireTls = Boolean.TRUE.equals(parseOptionalBoolean(params, "RequireTLS"));
        boolean debugLogging = Boolean.TRUE.equals(parseOptionalBoolean(params, "DebugLogging"));
        int idleClientTimeout = 1800;
        String idleClientTimeoutValue = params.getFirst("IdleClientTimeout");
        if (idleClientTimeoutValue != null) {
            try {
                idleClientTimeout = Integer.parseInt(idleClientTimeoutValue);
            } catch (NumberFormatException e) {
                throw new AwsException("InvalidParameterValue", "IdleClientTimeout must be an integer.", 400);
            }
        }
        String roleArn = params.getFirst("RoleArn");
        List<String> subnetIds = memberList(params, "VpcSubnetIds");
        List<String> sgIds = memberList(params, "VpcSecurityGroupIds");
        List<DbProxyAuth> auth = parseProxyAuth(params);
        String defaultAuthScheme = params.getFirst("DefaultAuthScheme");
        boolean iamEnabled = auth.stream().anyMatch(a ->
                "REQUIRED".equalsIgnoreCase(a.getIamAuth())
                        || "ENABLED".equalsIgnoreCase(a.getIamAuth()));
        iamEnabled = iamEnabled || "IAM_AUTH".equalsIgnoreCase(defaultAuthScheme);
        DbProxy proxy = service.createDbProxy(
                name, engineFamily, requireTls, iamEnabled, defaultAuthScheme, roleArn,
                subnetIds, sgIds, auth, idleClientTimeout, debugLogging, parseTags(params), region,
                endpointNetworkType, targetConnectionNetworkType);
        String result = new XmlBuilder().start("DBProxy").raw(dbProxyInnerXml(proxy)).end("DBProxy").build();
        return Response.ok(AwsQueryResponse.envelope("CreateDBProxy", AwsNamespaces.RDS, result)).build();
    }

    private Response handleModifyDbProxy(MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBProxyName");
        String newName = params.getFirst("NewDBProxyName");
        if (newName != null && !newName.isBlank()) {
            throw new AwsException("UnsupportedOperation",
                    "NewDBProxyName is not supported; renaming a persisted proxy requires "
                            + "an atomic storage-key migration.", 400);
        }
        List<DbProxyAuth> auth = hasProxyAuthKeys(params) ? parseProxyAuth(params) : null;
        List<String> securityGroups = hasMemberKeys(params, "SecurityGroups")
                ? memberList(params, "SecurityGroups")
                : (hasMemberKeys(params, "VpcSecurityGroupIds")
                ? vpcSecurityGroupIds(params) : null);
        DbProxy proxy = service.modifyDbProxy(
                name,
                params.getFirst("DefaultAuthScheme"),
                auth,
                parseOptionalBoolean(params, "RequireTLS"),
                parseOptionalInteger(params, "IdleClientTimeout"),
                parseOptionalBoolean(params, "DebugLogging"),
                params.getFirst("RoleArn"),
                securityGroups,
                null,
                region);
        String result = new XmlBuilder().start("DBProxy")
                .raw(dbProxyInnerXml(proxy)).end("DBProxy").build();
        return Response.ok(AwsQueryResponse.envelope(
                "ModifyDBProxy", AwsNamespaces.RDS, result)).build();
    }

    private Response handleDeleteDbProxy(MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBProxyName");
        DbProxy proxy = service.getDbProxy(name, region);
        String result = new XmlBuilder().start("DBProxy").raw(dbProxyInnerXml(proxy)).end("DBProxy").build();
        service.deleteDbProxy(name, region);
        return Response.ok(AwsQueryResponse.envelope("DeleteDBProxy", AwsNamespaces.RDS, result)).build();
    }

    private Response handleCreateDbProxyEndpoint(MultivaluedMap<String, String> params, String region) {
        DbProxyEndpoint endpoint = service.createDbProxyEndpoint(region,
                params.getFirst("DBProxyName"),
                params.getFirst("DBProxyEndpointName"),
                memberList(params, "VpcSubnetIds"),
                memberList(params, "VpcSecurityGroupIds"),
                params.getFirst("TargetRole"),
                params.getFirst("EndpointNetworkType"),
                parseTags(params));
        return Response.ok(AwsQueryResponse.envelope("CreateDBProxyEndpoint", AwsNamespaces.RDS,
                dbProxyEndpointXml(endpoint))).build();
    }

    private Response handleDescribeDbProxyEndpoints(MultivaluedMap<String, String> params, String region) {
        RdsService.ProxyEndpointPage page = service.describeDbProxyEndpoints(region,
                params.getFirst("DBProxyName"),
                params.getFirst("DBProxyEndpointName"),
                optionalInt(params.getFirst("MaxRecords")),
                params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder().start("DBProxyEndpoints");
        for (DbProxyEndpoint endpoint : page.endpoints()) {
            xml.start("member").raw(dbProxyEndpointInnerXml(endpoint)).end("member");
        }
        xml.end("DBProxyEndpoints");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeDBProxyEndpoints", AwsNamespaces.RDS,
                xml.build())).build();
    }

    private Response handleModifyDbProxyEndpoint(MultivaluedMap<String, String> params, String region) {
        // Security groups left out of the request are kept; a list given replaces them.
        DbProxyEndpoint endpoint = service.modifyDbProxyEndpoint(region,
                params.getFirst("DBProxyEndpointName"),
                params.getFirst("NewDBProxyEndpointName"),
                hasMemberKeys(params, "VpcSecurityGroupIds") ? memberList(params, "VpcSecurityGroupIds") : null);
        return Response.ok(AwsQueryResponse.envelope("ModifyDBProxyEndpoint", AwsNamespaces.RDS,
                dbProxyEndpointXml(endpoint))).build();
    }

    private Response handleDeleteDbProxyEndpoint(MultivaluedMap<String, String> params, String region) {
        DbProxyEndpoint endpoint = service.deleteDbProxyEndpoint(region, params.getFirst("DBProxyEndpointName"));
        return Response.ok(AwsQueryResponse.envelope("DeleteDBProxyEndpoint", AwsNamespaces.RDS,
                dbProxyEndpointXml(endpoint))).build();
    }

    private static String dbProxyEndpointXml(DbProxyEndpoint e) {
        return new XmlBuilder().start("DBProxyEndpoint").raw(dbProxyEndpointInnerXml(e)).end("DBProxyEndpoint").build();
    }

    /** The DBProxyEndpoint members; a proxy's default endpoint has no ARN. */
    private static String dbProxyEndpointInnerXml(DbProxyEndpoint e) {
        XmlBuilder xml = new XmlBuilder().elem("DBProxyEndpointName", e.getDbProxyEndpointName());
        if (e.getDbProxyEndpointArn() != null) {
            xml.elem("DBProxyEndpointArn", e.getDbProxyEndpointArn());
        }
        xml.elem("DBProxyName", e.getDbProxyName())
           .elem("Status", e.getStatus());
        if (e.getVpcId() != null) {
            xml.elem("VpcId", e.getVpcId());
        }
        xml.start("VpcSecurityGroupIds");
        e.getVpcSecurityGroupIds().forEach(id -> xml.elem("member", id));
        xml.end("VpcSecurityGroupIds");
        xml.start("VpcSubnetIds");
        e.getVpcSubnetIds().forEach(id -> xml.elem("member", id));
        xml.end("VpcSubnetIds");
        xml.elem("Endpoint", e.getEndpoint());
        if (e.getCreatedDate() != null) {
            xml.elem("CreatedDate", e.getCreatedDate().toString());
        }
        xml.elem("TargetRole", e.getTargetRole())
           .elem("IsDefault", String.valueOf(e.isDefault()))
           .elem("EndpointNetworkType", e.getEndpointNetworkType() != null ? e.getEndpointNetworkType() : "IPV4");
        return xml.build();
    }

    private Response handleRegisterDbProxyTargets(MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBProxyName");
        String tgName = params.getFirst("TargetGroupName");
        validateOptionalTargetGroupName(tgName);
        List<String> clusterIds = memberList(params, "DBClusterIdentifiers");
        List<String> instanceIds = memberList(params, "DBInstanceIdentifiers");
        DbProxyTargetGroup tg = service.registerDbProxyTargets(
                name, tgName, clusterIds, instanceIds, 0, 0, region);
        XmlBuilder xml = new XmlBuilder().start("DBProxyTargets");
        for (DbProxyTarget t : tg.getTargets()) {
            xml.start("member").raw(dbProxyTargetInnerXml(t)).end("member");
        }
        xml.end("DBProxyTargets");
        return Response.ok(AwsQueryResponse.envelope("RegisterDBProxyTargets", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleDeregisterDbProxyTargets(MultivaluedMap<String, String> params, String region) {
        String targetGroupName = params.getFirst("TargetGroupName");
        validateOptionalTargetGroupName(targetGroupName);
        service.deregisterDbProxyTargets(params.getFirst("DBProxyName"), targetGroupName,
                memberList(params, "DBClusterIdentifiers"), memberList(params, "DBInstanceIdentifiers"), region);
        return Response.ok(AwsQueryResponse.envelope("DeregisterDBProxyTargets", AwsNamespaces.RDS, "")).build();
    }

    private Response handleDescribeDbProxyTargetGroups(
            MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBProxyName");
        XmlBuilder xml = new XmlBuilder().start("TargetGroups");
        for (DbProxyTargetGroup tg : service.describeDbProxyTargetGroups(
                name, params.getFirst("TargetGroupName"), region)) {
            xml.start("member").raw(dbProxyTargetGroupInnerXml(tg)).end("member");
        }
        xml.end("TargetGroups");
        return Response.ok(AwsQueryResponse.envelope("DescribeDBProxyTargetGroups", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleModifyDbProxyTargetGroup(
            MultivaluedMap<String, String> params, String region) {
        String targetGroupName = params.getFirst("TargetGroupName");
        if (targetGroupName == null || targetGroupName.isBlank()) {
            throw new AwsException("InvalidParameterValue",
                    "TargetGroupName is required.", 400);
        }
        String newName = params.getFirst("NewName");
        if (newName != null && !newName.isBlank()) {
            throw new AwsException("UnsupportedOperation",
                    "The default DB proxy target group cannot be renamed.", 400);
        }
        String poolPrefix = "ConnectionPoolConfig.";
        List<String> pinningFilters = hasMemberKeys(
                params, poolPrefix + "SessionPinningFilters")
                ? memberList(params, poolPrefix + "SessionPinningFilters") : null;
        DbProxyTargetGroup targetGroup = service.configureDbProxyTargetGroup(
                params.getFirst("DBProxyName"),
                targetGroupName,
                parseOptionalInteger(params, poolPrefix + "MaxConnectionsPercent"),
                parseOptionalInteger(params, poolPrefix + "MaxIdleConnectionsPercent"),
                parseOptionalInteger(params, poolPrefix + "ConnectionBorrowTimeout"),
                params.containsKey(poolPrefix + "InitQuery")
                        ? params.getFirst(poolPrefix + "InitQuery") : null,
                pinningFilters,
                region);
        String result = new XmlBuilder().start("DBProxyTargetGroup")
                .raw(dbProxyTargetGroupInnerXml(targetGroup)).end("DBProxyTargetGroup").build();
        return Response.ok(AwsQueryResponse.envelope(
                "ModifyDBProxyTargetGroup", AwsNamespaces.RDS, result)).build();
    }

    private Response handleDescribeDbProxyTargets(MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("DBProxyName");
        String tgName = params.getFirst("TargetGroupName");
        validateOptionalTargetGroupName(tgName);
        XmlBuilder xml = new XmlBuilder().start("Targets");
        for (DbProxyTarget t : service.describeDbProxyTargets(name, tgName, region)) {
            xml.start("member").raw(dbProxyTargetInnerXml(t)).end("member");
        }
        xml.end("Targets");
        return Response.ok(AwsQueryResponse.envelope("DescribeDBProxyTargets", AwsNamespaces.RDS, xml.build())).build();
    }

    private void validateOptionalTargetGroupName(String targetGroupName) {
        if (targetGroupName != null && targetGroupName.isBlank()) {
            throw new AwsException("InvalidParameterValue",
                    "TargetGroupName must be at least 1 character.", 400);
        }
    }

    private String dbProxyInnerXml(DbProxy p) {
        XmlBuilder xml = new XmlBuilder()
                .elem("DBProxyName", p.getDbProxyName())
                .elem("DBProxyArn", p.getDbProxyArn())
                .elem("Status", p.getStatus())
                .elem("EngineFamily", p.getEngineFamily())
                .elem("Endpoint", p.getEndpoint())
                .elem("RequireTLS", String.valueOf(p.isRequireTls()))
                .elem("DefaultAuthScheme", p.getDefaultAuthScheme())
                .elem("EndpointNetworkType", p.getEndpointNetworkType() != null
                        ? p.getEndpointNetworkType() : "IPV4")
                .elem("TargetConnectionNetworkType", p.getTargetConnectionNetworkType() != null
                        ? p.getTargetConnectionNetworkType() : "IPV4")
                .elem("IdleClientTimeout", p.getIdleClientTimeout())
                .elem("DebugLogging", String.valueOf(p.isDebugLogging()));
        if (p.getVpcId() != null) {
            xml.elem("VpcId", p.getVpcId());
        }
        if (p.getRoleArn() != null) {
            xml.elem("RoleArn", p.getRoleArn());
        }
        xml.start("Auth");
        for (DbProxyAuth a : p.getAuth()) {
            xml.start("member")
               .elem("AuthScheme", a.getAuthScheme())
               .elem("SecretArn", a.getSecretArn())
               .elem("IAMAuth", a.getIamAuth());
            if (a.getClientPasswordAuthType() != null) {
                xml.elem("ClientPasswordAuthType", a.getClientPasswordAuthType());
            }
            if (a.getDescription() != null) {
                xml.elem("Description", a.getDescription());
            }
            if (a.getUserName() != null) {
                xml.elem("UserName", a.getUserName());
            }
            xml.end("member");
        }
        xml.end("Auth");
        xml.start("VpcSubnetIds");
        for (String s : p.getVpcSubnetIds()) {
            xml.elem("member", s);
        }
        xml.end("VpcSubnetIds");
        xml.start("VpcSecurityGroupIds");
        for (String securityGroupId : p.getVpcSecurityGroupIds()) {
            xml.elem("member", securityGroupId);
        }
        xml.end("VpcSecurityGroupIds");
        if (p.getCreatedAt() != null) {
            xml.elem("CreatedDate", p.getCreatedAt().toString());
        }
        if (p.getUpdatedAt() != null) {
            xml.elem("UpdatedDate", p.getUpdatedAt().toString());
        }
        return xml.build();
    }

    private static void validateDbProxyNetworkType(
            String value, String parameterName, boolean dualAllowed, String validValues) {
        if (value == null || "IPV4".equalsIgnoreCase(value)) {
            return;
        }
        boolean supportedAwsValue = "IPV6".equalsIgnoreCase(value)
                || (dualAllowed && "DUAL".equalsIgnoreCase(value));
        if (value.isBlank() || !supportedAwsValue) {
            throw new AwsException("InvalidParameterValue",
                    parameterName + " must be " + validValues + ".", 400);
        }
    }

    private String dbProxyTargetGroupInnerXml(DbProxyTargetGroup tg) {
        XmlBuilder xml = new XmlBuilder()
                .elem("DBProxyName", tg.getDbProxyName())
                .elem("TargetGroupName", tg.getTargetGroupName())
                .elem("TargetGroupArn", tg.getTargetGroupArn())
                .elem("Status", tg.getStatus())
                .elem("IsDefault", String.valueOf(tg.isDefaultTargetGroup()))
                .start("ConnectionPoolConfig")
                  .elem("MaxConnectionsPercent", tg.getMaxConnectionsPercent())
                  .elem("MaxIdleConnectionsPercent", tg.getMaxIdleConnectionsPercent())
                  .elem("ConnectionBorrowTimeout", tg.getConnectionBorrowTimeout());
        if (tg.getInitQuery() != null) {
            xml.elem("InitQuery", tg.getInitQuery());
        }
        xml.start("SessionPinningFilters");
        for (String filter : tg.getSessionPinningFilters()) {
            xml.elem("member", filter);
        }
        xml.end("SessionPinningFilters")
                .end("ConnectionPoolConfig");
        if (tg.getCreatedAt() != null) {
            xml.elem("CreatedDate", tg.getCreatedAt().toString());
        }
        if (tg.getUpdatedAt() != null) {
            xml.elem("UpdatedDate", tg.getUpdatedAt().toString());
        }
        return xml.build();
    }

    private String dbProxyTargetInnerXml(DbProxyTarget t) {
        XmlBuilder xml = new XmlBuilder()
                .elem("Type", t.getType())
                .elem("RdsResourceId", t.getRdsResourceId())
                .elem("Endpoint", t.getEndpoint())
                .elem("Port", t.getPort())
                .start("TargetHealth").elem("State", t.getTargetHealth()).end("TargetHealth");
        if (t.getTargetArn() != null) {
            xml.elem("TargetArn", t.getTargetArn());
        }
        return xml.build();
    }

    // ── Global clusters ───────────────────────────────────────────────────────

    private Response handleDescribeGlobalClusters(MultivaluedMap<String, String> params) {
        String maxRecords = params.getFirst("MaxRecords");
        if (maxRecords != null && !maxRecords.isBlank()) {
            int max = -1;
            try {
                max = Integer.parseInt(maxRecords.trim());
            } catch (NumberFormatException e) {
                LOG.debugv("Non-numeric MaxRecords {0} on DescribeGlobalClusters", maxRecords);
            }
            if (max < 20 || max > 100) {
                return AwsQueryResponse.error("InvalidParameterValue",
                        "Invalid value " + maxRecords + " for MaxRecords. Must be between 20 and 100",
                        AwsNamespaces.RDS, 400);
            }
        }
        try {
            // AWS resolves the identifier before it looks at the marker, so a bad marker with an
            // unknown identifier answers not found.
            String identifier = params.getFirst("GlobalClusterIdentifier");
            List<GlobalCluster> result = identifier != null && !identifier.isBlank()
                    ? List.of(service.describeGlobalCluster(identifier))
                    : service.listGlobalClusters();
            String marker = params.getFirst("Marker");
            if (marker != null && !marker.isBlank()) {
                return AwsQueryResponse.error("InvalidParameterValue", "The request token is invalid.", AwsNamespaces.RDS, 400);
            }
            XmlBuilder xml = new XmlBuilder().start("GlobalClusters");
            for (GlobalCluster global : result) {
                xml.raw(globalClusterXml(global, "GlobalClusterMember"));
            }
            xml.end("GlobalClusters");
            return Response.ok(AwsQueryResponse.envelope("DescribeGlobalClusters", AwsNamespaces.RDS, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleCreateGlobalCluster(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("GlobalClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "GlobalClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            GlobalCluster global = service.createGlobalCluster(id,
                    params.getFirst("SourceDBClusterIdentifier"),
                    params.getFirst("Engine"),
                    params.getFirst("EngineVersion"),
                    params.getFirst("DatabaseName"),
                    parseOptionalBoolean(params, "StorageEncrypted"),
                    parseOptionalBoolean(params, "DeletionProtection"),
                    parseTags(params), region);
            return Response.ok(AwsQueryResponse.envelope("CreateGlobalCluster", AwsNamespaces.RDS,
                    globalClusterXml(global, "GlobalCluster"))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleModifyGlobalCluster(MultivaluedMap<String, String> params) {
        String id = params.getFirst("GlobalClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "GlobalClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            GlobalCluster global = service.modifyGlobalCluster(id,
                    params.getFirst("NewGlobalClusterIdentifier"),
                    parseOptionalBoolean(params, "DeletionProtection"),
                    params.getFirst("EngineVersion"),
                    parseOptionalBoolean(params, "AllowMajorVersionUpgrade"));
            return Response.ok(AwsQueryResponse.envelope("ModifyGlobalCluster", AwsNamespaces.RDS,
                    globalClusterXml(global, "GlobalCluster"))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleDeleteGlobalCluster(MultivaluedMap<String, String> params) {
        String id = params.getFirst("GlobalClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "GlobalClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            GlobalCluster global = service.deleteGlobalCluster(id);
            return Response.ok(AwsQueryResponse.envelope("DeleteGlobalCluster", AwsNamespaces.RDS,
                    globalClusterXml(global, "GlobalCluster"))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleRemoveFromGlobalCluster(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("GlobalClusterIdentifier");
        String clusterId = params.getFirst("DbClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "GlobalClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        if (clusterId == null || clusterId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DbClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            GlobalCluster global = service.removeFromGlobalCluster(id, clusterId, region);
            return Response.ok(AwsQueryResponse.envelope("RemoveFromGlobalCluster", AwsNamespaces.RDS,
                    globalClusterXml(global, "GlobalCluster"))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleFailoverGlobalCluster(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("GlobalClusterIdentifier");
        String target = params.getFirst("TargetDbClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "GlobalClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        if (target == null || target.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "TargetDbClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            GlobalCluster global = service.failoverGlobalCluster(id, target,
                    parseOptionalBoolean(params, "AllowDataLoss"),
                    parseOptionalBoolean(params, "Switchover"), region);
            return Response.ok(AwsQueryResponse.envelope("FailoverGlobalCluster", AwsNamespaces.RDS,
                    globalClusterXml(global, "GlobalCluster"))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleSwitchoverGlobalCluster(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("GlobalClusterIdentifier");
        String target = params.getFirst("TargetDbClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "GlobalClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        if (target == null || target.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "TargetDbClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            GlobalCluster global = service.switchoverGlobalCluster(id, target, region);
            return Response.ok(AwsQueryResponse.envelope("SwitchoverGlobalCluster", AwsNamespaces.RDS,
                    globalClusterXml(global, "GlobalCluster"))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleFailoverDbCluster(MultivaluedMap<String, String> params, String region) {
        String id = params.getFirst("DBClusterIdentifier");
        if (id == null || id.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "DBClusterIdentifier is required.", AwsNamespaces.RDS, 400);
        }
        try {
            DbCluster cluster = service.failoverDbCluster(id, params.getFirst("TargetDBInstanceIdentifier"), region);
            return Response.ok(AwsQueryResponse.envelope("FailoverDBCluster", AwsNamespaces.RDS,
                    dbClusterXml(cluster))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    /**
     * The GlobalCluster shape. The list element of DescribeGlobalClusters is named
     * GlobalClusterMember by the service model, the same name as the entries of GlobalClusterMembers.
     */
    private static String globalClusterXml(GlobalCluster g, String elementName) {
        XmlBuilder xml = new XmlBuilder().start(elementName)
                .elem("GlobalClusterIdentifier", g.getGlobalClusterIdentifier())
                .elem("GlobalClusterResourceId", g.getGlobalClusterResourceId())
                .elem("GlobalClusterArn", g.getGlobalClusterArn())
                .elem("Status", g.getStatus())
                .elem("Engine", g.getEngine())
                .elem("EngineVersion", g.getEngineVersion());
        if (g.getDatabaseName() != null && !g.getDatabaseName().isBlank()) {
            xml.elem("DatabaseName", g.getDatabaseName());
        }
        xml.elem("StorageEncrypted", g.isStorageEncrypted())
           .elem("DeletionProtection", g.isDeletionProtection());
        List<String> readerArns = g.getMembers().stream()
                .filter(member -> !member.isWriter())
                .map(GlobalClusterMember::getDbClusterArn)
                .toList();
        xml.start("GlobalClusterMembers");
        for (GlobalClusterMember member : g.getMembers()) {
            xml.start("GlobalClusterMember")
               .elem("DBClusterArn", member.getDbClusterArn());
            xml.start("Readers");
            if (member.isWriter()) {
                readerArns.forEach(arn -> xml.elem("member", arn));
            }
            xml.end("Readers");
            xml.elem("IsWriter", member.isWriter())
               .elem("SynchronizationStatus", "connected")
               .end("GlobalClusterMember");
        }
        xml.end("GlobalClusterMembers");
        xml.start("TagList");
        writeTags(xml, g.getTags());
        xml.end("TagList");
        return xml.end(elementName).build();
    }

    private Response handleDescribeDbClusterSnapshots(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBClusterSnapshotIdentifier");
        XmlBuilder xml = new XmlBuilder().start("DBClusterSnapshots");
        for (DbClusterSnapshot s : service.describeDbClusterSnapshots(
                snapshotId, params.getFirst("DBClusterIdentifier"),
                params.getFirst("SnapshotType"), region)) {
            xml.raw(dbClusterSnapshotXml(s));
        }
        // The list form covers the whole RDS family, as DescribeDBClusters does: a live account
        // lists DocumentDB cluster snapshots here too. The identifier form is routed to the store
        // that owns the identifier.
        if (snapshotId == null || snapshotId.isBlank()) {
            String clusterId = params.getFirst("DBClusterIdentifier");
            if (clusterId == null || clusterId.isBlank()) {
                clusterId = extractRdsFilterValue(params, "db-cluster-id");
            }
            for (String row : docDbQueryHandler.clusterSnapshotRowsXml(clusterId, params.getFirst("SnapshotType"))) {
                xml.start("DBClusterSnapshot").raw(row).end("DBClusterSnapshot");
            }
        }
        xml.end("DBClusterSnapshots");
        return Response.ok(AwsQueryResponse.envelope("DescribeDBClusterSnapshots", AwsNamespaces.RDS, xml.build())).build();
    }

    private Response handleCreateDbClusterSnapshot(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBClusterSnapshotIdentifier");
        String clusterId = params.getFirst("DBClusterIdentifier");
        Response missing = firstMissingParam(
                "DBClusterSnapshotIdentifier", snapshotId,
                "DBClusterIdentifier", clusterId);
        if (missing != null) {
            return missing;
        }
        DbClusterSnapshot snapshot = service.createDbClusterSnapshot(snapshotId, clusterId, parseTags(params), region);
        return Response.ok(AwsQueryResponse.envelope("CreateDBClusterSnapshot", AwsNamespaces.RDS,
                dbClusterSnapshotXml(snapshot))).build();
    }

    private Response handleDeleteDbClusterSnapshot(MultivaluedMap<String, String> params, String region) {
        String snapshotId = params.getFirst("DBClusterSnapshotIdentifier");
        Response missing = firstMissingParam("DBClusterSnapshotIdentifier", snapshotId);
        if (missing != null) {
            return missing;
        }
        DbClusterSnapshot snapshot = service.deleteDbClusterSnapshot(snapshotId, region);
        return Response.ok(AwsQueryResponse.envelope("DeleteDBClusterSnapshot", AwsNamespaces.RDS,
                dbClusterSnapshotXml(snapshot))).build();
    }

    private Response handleCopyDbClusterSnapshot(MultivaluedMap<String, String> params, String region) {
        String sourceId = params.getFirst("SourceDBClusterSnapshotIdentifier");
        String targetId = params.getFirst("TargetDBClusterSnapshotIdentifier");
        Response missing = firstMissingParam(
                "SourceDBClusterSnapshotIdentifier", sourceId,
                "TargetDBClusterSnapshotIdentifier", targetId);
        if (missing != null) {
            return missing;
        }
        boolean copyTags = Boolean.TRUE.equals(parseOptionalBoolean(params, "CopyTags"));
        DbClusterSnapshot copy = service.copyDbClusterSnapshot(sourceId, targetId, copyTags, parseTags(params), region);
        return Response.ok(AwsQueryResponse.envelope("CopyDBClusterSnapshot", AwsNamespaces.RDS,
                dbClusterSnapshotXml(copy))).build();
    }

    private Response handleRestoreDbInstanceToPointInTime(MultivaluedMap<String, String> params, String region) {
        try {
            PointInTimeRestoreRequest request = new PointInTimeRestoreRequest(
                    params.getFirst("TargetDBInstanceIdentifier"),
                    params.getFirst("SourceDBInstanceIdentifier"),
                    params.getFirst("SourceDbiResourceId"),
                    params.getFirst("SourceDBInstanceAutomatedBackupsArn"),
                    parseOptionalInstant(params.getFirst("RestoreTime")),
                    parseOptionalBoolean(params, "UseLatestRestorableTime"),
                    params.getFirst("DBInstanceClass"),
                    parseIntegerParam(params, "Port"),
                    params.getFirst("AvailabilityZone"),
                    parseOptionalBoolean(params, "MultiAZ"),
                    parseOptionalBoolean(params, "AutoMinorVersionUpgrade"),
                    params.getFirst("DBName"),
                    params.getFirst("OptionGroupName"),
                    params.getFirst("DBParameterGroupName"),
                    parseOptionalBoolean(params, "PubliclyAccessible"),
                    params.getFirst("DBSubnetGroupName"),
                    hasMemberKeys(params, "VpcSecurityGroupIds") ? vpcSecurityGroupIds(params) : null,
                    parseOptionalBoolean(params, "CopyTagsToSnapshot"),
                    parseOptionalBoolean(params, "EnableIAMDatabaseAuthentication"),
                    parseIntegerParam(params, "BackupRetentionPeriod"),
                    params.getFirst("PreferredBackupWindow"),
                    parseOptionalBoolean(params, "DeletionProtection"),
                    parseTags(params), params.getFirst("StorageType"), params.getFirst("CACertificateIdentifier"),
                    params.getFirst("Engine"));
            DbInstance instance = service.restoreDbInstanceToPointInTime(request, region);
            return Response.ok(AwsQueryResponse.envelope(
                    "RestoreDBInstanceToPointInTime", AwsNamespaces.RDS, dbInstanceXml(instance))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleRestoreDbClusterToPointInTime(MultivaluedMap<String, String> params, String region) {
        String clusterId = params.getFirst("DBClusterIdentifier");
        Response missing = firstMissingParam("DBClusterIdentifier", clusterId);
        if (missing != null) {
            return missing;
        }
        try {
            RestoreSettings settings = RestoreSettings.parse(params);
            DbCluster cluster = service.restoreDbClusterToPointInTime(clusterId,
                    params.getFirst("SourceDBClusterIdentifier"), params.getFirst("SourceDbClusterResourceId"),
                    params.getFirst("RestoreType"),
                    parseOptionalInstant(params.getFirst("RestoreToTime")),
                    parseOptionalBoolean(params, "UseLatestRestorableTime"),
                    optionalInt(params.getFirst("Port")), params.getFirst("DBSubnetGroupName"),
                    params.getFirst("DBClusterParameterGroupName"),
                    parseOptionalBoolean(params, "EnableIAMDatabaseAuthentication"),
                    params.getFirst("EngineMode"),
                    Boolean.TRUE.equals(parseOptionalBoolean(params, "DeletionProtection")),
                    parseTags(params), region);
            cluster = settings.applyTo(service, clusterId, region);
            return Response.ok(AwsQueryResponse.envelope("RestoreDBClusterToPointInTime", AwsNamespaces.RDS,
                    dbClusterXml(cluster))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    private Response handleRestoreDbClusterFromSnapshot(MultivaluedMap<String, String> params, String region) {
        String clusterId = params.getFirst("DBClusterIdentifier");
        String snapshotId = params.getFirst("SnapshotIdentifier");
        String engine = params.getFirst("Engine");
        Response missing = firstMissingParam(
                "DBClusterIdentifier", clusterId,
                "SnapshotIdentifier", snapshotId,
                "Engine", engine);
        if (missing != null) {
            return missing;
        }
        try {
            RestoreSettings settings = RestoreSettings.parse(params);
            service.restoreDbClusterFromSnapshot(clusterId, snapshotId, engine,
                    params.getFirst("EngineVersion"), optionalInt(params.getFirst("Port")),
                    params.getFirst("DatabaseName"), params.getFirst("DBSubnetGroupName"),
                    params.getFirst("DBClusterParameterGroupName"),
                    clusterAvailabilityZones(params),
                    parseOptionalBoolean(params, "EnableIAMDatabaseAuthentication"),
                    params.getFirst("EngineMode"),
                    Boolean.TRUE.equals(parseOptionalBoolean(params, "DeletionProtection")),
                    parseTags(params), region);
            DbCluster cluster = settings.applyTo(service, clusterId, region);
            return Response.ok(AwsQueryResponse.envelope("RestoreDBClusterFromSnapshot", AwsNamespaces.RDS,
                    dbClusterXml(cluster))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.RDS, e.getHttpStatus());
        }
    }

    /**
     * What a cluster restore request says about security groups, backup window, and a Multi-AZ DB cluster's instances
     * (DBClusterInstanceClass, StorageType and Iops, which the restored cluster takes over its source's).
     */
    private record RestoreSettings(List<String> securityGroupIds, String[] windows, String instanceClass,
                                   String storageType, Integer iops) {
        // parsed before the restore so a malformed value leaves no cluster behind
        static RestoreSettings parse(MultivaluedMap<String, String> params) {
            return new RestoreSettings(
                    hasMemberKeys(params, "VpcSecurityGroupIds") ? vpcSecurityGroupIds(params) : null,
                    BackupWindows.effectiveWindows(true, params.getFirst("PreferredBackupWindow"), null, null, null),
                    params.getFirst("DBClusterInstanceClass"), params.getFirst("StorageType"),
                    parseIntegerParam(params, "Iops"));
        }

        DbCluster applyTo(RdsService service, String id, String region) {
            service.setMultiAzClusterInstances(region, id, instanceClass, null, storageType, iops);
            return service.setDbClusterRequestSettings(id, region, securityGroupIds, windows[0], windows[1]);
        }
    }

    private Response handleDescribeDbClusterSnapshotAttributes(MultivaluedMap<String, String> params, String region) {
        DbClusterSnapshot snapshot = service.describeDbClusterSnapshotAttributes(
                params.getFirst("DBClusterSnapshotIdentifier"), region);
        return Response.ok(AwsQueryResponse.envelope("DescribeDBClusterSnapshotAttributes", AwsNamespaces.RDS,
                dbClusterSnapshotAttributesResultXml(snapshot))).build();
    }

    private Response handleModifyDbClusterSnapshotAttribute(MultivaluedMap<String, String> params, String region) {
        DbClusterSnapshot snapshot = service.modifyDbClusterSnapshotAttribute(
                params.getFirst("DBClusterSnapshotIdentifier"), params.getFirst("AttributeName"),
                memberList(params, "ValuesToAdd"), memberList(params, "ValuesToRemove"), region);
        return Response.ok(AwsQueryResponse.envelope("ModifyDBClusterSnapshotAttribute", AwsNamespaces.RDS,
                dbClusterSnapshotAttributesResultXml(snapshot))).build();
    }

    // ── XML builders ──────────────────────────────────────────────────────────

    // ── Automated backups ─────────────────────────────────────────────────────

    private Response handleDescribeDbInstanceAutomatedBackups(MultivaluedMap<String, String> params, String region) {
        RdsService.AutomatedBackupPage<DbInstanceAutomatedBackup> page = service.describeDbInstanceAutomatedBackups(
                region, params.getFirst("DbiResourceId"), params.getFirst("DBInstanceIdentifier"),
                params.getFirst("DBInstanceAutomatedBackupsArn"),
                extractRdsFilterValues(params, "status"),
                extractRdsFilterValues(params, "db-instance-id"),
                extractRdsFilterValues(params, "dbi-resource-id"),
                optionalInt(params.getFirst("MaxRecords")), params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder().start("DBInstanceAutomatedBackups");
        for (DbInstanceAutomatedBackup backup : page.backups()) {
            xml.raw(instanceAutomatedBackupXml(backup));
        }
        xml.end("DBInstanceAutomatedBackups");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeDBInstanceAutomatedBackups", AwsNamespaces.RDS,
                xml.build())).build();
    }

    private Response handleDeleteDbInstanceAutomatedBackup(MultivaluedMap<String, String> params, String region) {
        DbInstanceAutomatedBackup backup = service.deleteDbInstanceAutomatedBackup(region,
                params.getFirst("DbiResourceId"), params.getFirst("DBInstanceAutomatedBackupsArn"));
        return Response.ok(AwsQueryResponse.envelope("DeleteDBInstanceAutomatedBackup", AwsNamespaces.RDS,
                instanceAutomatedBackupXml(backup))).build();
    }

    private Response handleStartDbInstanceAutomatedBackupsReplication(MultivaluedMap<String, String> params,
                                                                      String region) {
        DbInstanceAutomatedBackup backup = service.startDbInstanceAutomatedBackupsReplication(region,
                params.getFirst("SourceDBInstanceArn"), parseIntegerParam(params, "BackupRetentionPeriod"),
                params.getFirst("KmsKeyId"));
        return Response.ok(AwsQueryResponse.envelope("StartDBInstanceAutomatedBackupsReplication", AwsNamespaces.RDS,
                instanceAutomatedBackupXml(backup))).build();
    }

    private Response handleStopDbInstanceAutomatedBackupsReplication(MultivaluedMap<String, String> params,
                                                                     String region) {
        DbInstanceAutomatedBackup backup = service.stopDbInstanceAutomatedBackupsReplication(region,
                params.getFirst("SourceDBInstanceArn"));
        return Response.ok(AwsQueryResponse.envelope("StopDBInstanceAutomatedBackupsReplication", AwsNamespaces.RDS,
                instanceAutomatedBackupXml(backup))).build();
    }

    private Response handleDescribeDbClusterAutomatedBackups(MultivaluedMap<String, String> params, String region) {
        RdsService.AutomatedBackupPage<DbClusterAutomatedBackup> page = service.describeDbClusterAutomatedBackups(
                region, params.getFirst("DbClusterResourceId"), params.getFirst("DBClusterIdentifier"),
                extractRdsFilterValues(params, "status"),
                extractRdsFilterValues(params, "db-cluster-id"),
                extractRdsFilterValues(params, "db-cluster-resource-id"),
                optionalInt(params.getFirst("MaxRecords")), params.getFirst("Marker"));
        XmlBuilder xml = new XmlBuilder().start("DBClusterAutomatedBackups");
        for (DbClusterAutomatedBackup backup : page.backups()) {
            xml.raw(clusterAutomatedBackupXml(backup));
        }
        xml.end("DBClusterAutomatedBackups");
        if (page.marker() != null) {
            xml.elem("Marker", page.marker());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeDBClusterAutomatedBackups", AwsNamespaces.RDS,
                xml.build())).build();
    }

    private Response handleDeleteDbClusterAutomatedBackup(MultivaluedMap<String, String> params, String region) {
        DbClusterAutomatedBackup backup = service.deleteDbClusterAutomatedBackup(region,
                params.getFirst("DbClusterResourceId"));
        return Response.ok(AwsQueryResponse.envelope("DeleteDBClusterAutomatedBackup", AwsNamespaces.RDS,
                clusterAutomatedBackupXml(backup))).build();
    }

    String instanceAutomatedBackupXml(DbInstanceAutomatedBackup backup) {
        DbInstance i = backup.getInstance();
        String engine = instanceEngine(i);
        XmlBuilder xml = new XmlBuilder().start("DBInstanceAutomatedBackup")
                .elem("DBInstanceArn", i.getDbInstanceArn())
                .elem("DbiResourceId", i.getDbiResourceId())
                .elem("Region", backup.getRegion())
                .elem("DBInstanceIdentifier", i.getDbInstanceIdentifier())
                .start("RestoreWindow")
                .elem("EarliestTime", backup.getEarliestTime().toString())
                .elem("LatestTime", backup.getLatestTime().toString())
                .end("RestoreWindow")
                .elem("AllocatedStorage", i.getAllocatedStorage())
                .elem("Status", backup.getStatus())
                .elem("Port", i.getEndpoint() != null ? i.getEndpoint().port() : i.getProxyPort())
                .elem("AvailabilityZone", i.getAvailabilityZone() != null
                        ? i.getAvailabilityZone() : AvailabilityZones.defaultFor(backup.getRegion(), config));
        if (i.getVpcId() != null) {
            xml.elem("VpcId", i.getVpcId());
        }
        if (i.getCreatedAt() != null) {
            xml.elem("InstanceCreateTime", i.getCreatedAt().toString());
        }
        xml.elem("MasterUsername", i.getMasterUsername())
           .elem("Engine", engine)
           .elem("EngineVersion", i.getEngineVersion())
           .elem("LicenseModel", licenseModel(engine))
           .elem("Iops", iops(i))
           .elem("StorageThroughput", storageThroughput(i));
        if (i.getOptionGroupName() != null) {
            xml.elem("OptionGroupName", i.getOptionGroupName());
        }
        xml.elem("Encrypted", i.isStorageEncrypted())
           .elem("StorageType", i.getStorageType());
        if (backup.getKmsKeyId() != null) {
            xml.elem("KmsKeyId", backup.getKmsKeyId());
        }
        xml.elem("IAMDatabaseAuthenticationEnabled", i.isIamDatabaseAuthenticationEnabled())
           .elem("BackupRetentionPeriod", backup.getBackupRetentionPeriod())
           .elem("PreferredBackupWindow", i.getPreferredBackupWindow() != null
                   ? i.getPreferredBackupWindow() : DbInstanceSettings.DEFAULT_BACKUP_WINDOW)
           .elem("DBInstanceAutomatedBackupsArn", backup.getDbInstanceAutomatedBackupsArn());
        // Only the source's own backup lists where it replicates to.
        if (DbInstanceAutomatedBackup.ACTIVE.equals(backup.getStatus())) {
            xml.raw(automatedBackupReplicationsXml(i));
        }
        xml.elem("BackupTarget", "region");
        return xml.end("DBInstanceAutomatedBackup").build();
    }

    private static String automatedBackupReplicationsXml(DbInstance i) {
        XmlBuilder xml = new XmlBuilder().start("DBInstanceAutomatedBackupsReplications");
        for (String arn : i.getAutomatedBackupReplicationArns()) {
            xml.start("DBInstanceAutomatedBackupsReplication")
               .elem("DBInstanceAutomatedBackupsArn", arn)
               .end("DBInstanceAutomatedBackupsReplication");
        }
        return xml.end("DBInstanceAutomatedBackupsReplications").build();
    }

    private String clusterAutomatedBackupXml(DbClusterAutomatedBackup backup) {
        DbCluster c = backup.getCluster();
        String engine = clusterEngine(c);
        XmlBuilder xml = new XmlBuilder().start("DBClusterAutomatedBackup")
                .elem("Engine", engine);
        if (c.getVpcId() != null) {
            xml.elem("VpcId", c.getVpcId());
        }
        xml.elem("DBClusterAutomatedBackupsArn", backup.getDbClusterAutomatedBackupsArn())
           .elem("DBClusterIdentifier", c.getDbClusterIdentifier())
           .start("RestoreWindow")
           .elem("EarliestTime", backup.getEarliestTime().toString())
           .elem("LatestTime", backup.getLatestTime().toString())
           .end("RestoreWindow")
           .elem("MasterUsername", c.getMasterUsername())
           .elem("DbClusterResourceId", c.getDbClusterResourceId())
           .elem("Region", backup.getRegion())
           .elem("LicenseModel", licenseModel(engine))
           .elem("Status", backup.getStatus())
           .elem("IAMDatabaseAuthenticationEnabled", c.isIamDatabaseAuthenticationEnabled());
        if (c.getCreatedAt() != null) {
            xml.elem("ClusterCreateTime", c.getCreatedAt().toString());
        }
        xml.elem("StorageEncrypted", c.isStorageEncrypted())
           .elem("EngineVersion", c.getEngineVersion())
           .elem("DBClusterArn", c.getDbClusterArn())
           .elem("BackupRetentionPeriod", backup.getBackupRetentionPeriod())
           .elem("PreferredBackupWindow", c.getPreferredBackupWindow() != null
                   ? c.getPreferredBackupWindow() : BackupWindows.DEFAULT_BACKUP_WINDOW)
           .elem("EngineMode", c.getEngineMode() != null ? c.getEngineMode() : "provisioned");
        if (c.getEndpoint() != null) {
            xml.elem("Port", c.getEndpoint().port());
        }
        return xml.end("DBClusterAutomatedBackup").build();
    }

    String dbInstanceXml(DbInstance i) {
        return new XmlBuilder().start("DBInstance").raw(dbInstanceInnerXml(i)).end("DBInstance").build();
    }

    /** The Engine DescribeDBSnapshots reports of a DB snapshot. */
    static String snapshotEngine(DbSnapshot s) {
        return s.getEngine() != null ? s.getEngine().name().toLowerCase() : "";
    }

    String dbSnapshotXml(DbSnapshot s) {
        String engineStr = snapshotEngine(s);
        XmlBuilder xml = new XmlBuilder().start("DBSnapshot")
                .elem("DBSnapshotIdentifier", s.getDbSnapshotIdentifier())
                .elem("DBInstanceIdentifier", s.getDbInstanceIdentifier())
                .elem("SnapshotCreateTime", s.getSnapshotCreateTime() != null ? s.getSnapshotCreateTime().toString() : "")
                .elem("Engine", engineStr)
                .elem("EngineVersion", s.getEngineVersion())
                .elem("AllocatedStorage", s.getAllocatedStorage())
                .elem("StorageType", s.getStorageType())
                .elem("Status", s.getStatus())
                .elem("MasterUsername", s.getMasterUsername())
                .elem("SnapshotType", s.getSnapshotType() != null
                        && !s.getSnapshotType().isBlank() ? s.getSnapshotType() : "manual");
        if (s.getSourceDbSnapshotIdentifier() != null
                && !s.getSourceDbSnapshotIdentifier().isBlank()) {
            xml.elem("SourceDBSnapshotIdentifier", s.getSourceDbSnapshotIdentifier());
        }
        if (s.getIops() != null) {
            xml.elem("Iops", s.getIops());
        }
        if (s.getOptionGroupName() != null && !s.getOptionGroupName().isBlank()) {
            xml.elem("OptionGroupName", s.getOptionGroupName());
        }
        if (s.getKmsKeyId() != null && !s.getKmsKeyId().isBlank()) {
            xml.elem("KmsKeyId", s.getKmsKeyId());
        }
        xml.elem("Encrypted", s.isStorageEncrypted());
        if (s.getAvailabilityZone() != null) xml.elem("AvailabilityZone", s.getAvailabilityZone());
        if (s.getVpcId() != null) xml.elem("VpcId", s.getVpcId());
        xml.elem("InstanceCreateTime", s.getInstanceCreateTime() != null ? s.getInstanceCreateTime().toString() : "")
                .elem("Port", s.getPort())
                .elem("IAMDatabaseAuthenticationEnabled", s.isIamDatabaseAuthenticationEnabled());
        if (s.getDbiResourceId() != null) xml.elem("DbiResourceId", s.getDbiResourceId());
        if (s.getDbSnapshotArn() != null) xml.elem("DBSnapshotArn", s.getDbSnapshotArn());
        xml.start("TagList");
        writeTags(xml, s.getTags());
        xml.end("TagList");
        return xml.end("DBSnapshot").build();
    }

    String dbClusterSnapshotXml(DbClusterSnapshot s) {
        XmlBuilder xml = new XmlBuilder().start("DBClusterSnapshot");
        xml.start("AvailabilityZones");
        for (String zone : s.getAvailabilityZones()) {
            xml.elem("AvailabilityZone", zone);
        }
        xml.end("AvailabilityZones");
        xml.elem("DBClusterSnapshotIdentifier", s.getDbClusterSnapshotIdentifier())
                .elem("DBClusterIdentifier", s.getDbClusterIdentifier())
                .elem("SnapshotCreateTime", s.getSnapshotCreateTime() != null ? s.getSnapshotCreateTime().toString() : "")
                .elem("Engine", s.getEngineIdentifier() != null ? s.getEngineIdentifier() : "")
                .elem("EngineMode", s.getEngineMode() != null ? s.getEngineMode() : "provisioned")
                .elem("AllocatedStorage", s.getAllocatedStorage())
                .elem("Status", s.getStatus())
                .elem("Port", s.getPort());
        if (s.getStorageType() != null) {
            xml.elem("StorageType", s.getStorageType());
        }
        if (s.getVpcId() != null) xml.elem("VpcId", s.getVpcId());
        xml.elem("ClusterCreateTime", s.getClusterCreateTime() != null ? s.getClusterCreateTime().toString() : "")
                .elem("MasterUsername", s.getMasterUsername())
                .elem("EngineVersion", s.getEngineVersion());
        if (s.getLicenseModel() != null) xml.elem("LicenseModel", s.getLicenseModel());
        xml.elem("SnapshotType", s.getSnapshotType())
                .elem("PercentProgress", s.getPercentProgress())
                .elem("StorageEncrypted", s.isStorageEncrypted());
        if (s.getKmsKeyId() != null) xml.elem("KmsKeyId", s.getKmsKeyId());
        xml.elem("DBClusterSnapshotArn", s.getDbClusterSnapshotArn());
        if (s.getSourceDbClusterSnapshotArn() != null) xml.elem("SourceDBClusterSnapshotArn", s.getSourceDbClusterSnapshotArn());
        xml.elem("IAMDatabaseAuthenticationEnabled", s.isIamDatabaseAuthenticationEnabled());
        if (s.getDbClusterResourceId() != null) xml.elem("DbClusterResourceId", s.getDbClusterResourceId());
        xml.start("TagList");
        writeTags(xml, s.getTags());
        xml.end("TagList");
        return xml.end("DBClusterSnapshot").build();
    }

    private String dbClusterSnapshotAttributesResultXml(DbClusterSnapshot s) {
        XmlBuilder xml = new XmlBuilder().start("DBClusterSnapshotAttributesResult")
                .elem("DBClusterSnapshotIdentifier", s.getDbClusterSnapshotIdentifier());
        xml.start("DBClusterSnapshotAttributes").start("DBClusterSnapshotAttribute")
                .elem("AttributeName", "restore");
        xml.start("AttributeValues");
        s.getRestoreAccountIds().forEach(id -> xml.elem("AttributeValue", id));
        xml.end("AttributeValues");
        xml.end("DBClusterSnapshotAttribute").end("DBClusterSnapshotAttributes");
        return xml.end("DBClusterSnapshotAttributesResult").build();
    }

    private String dbSnapshotAttributesResultXml(DbSnapshot s) {
        XmlBuilder xml = new XmlBuilder().start("DBSnapshotAttributesResult")
                .elem("DBSnapshotIdentifier", s.getDbSnapshotIdentifier());
        xml.start("DBSnapshotAttributes").start("DBSnapshotAttribute")
                .elem("AttributeName", "restore");
        xml.start("AttributeValues");
        s.getRestoreAccountIds().forEach(id -> xml.elem("AttributeValue", id));
        xml.end("AttributeValues");
        xml.end("DBSnapshotAttribute").end("DBSnapshotAttributes");
        return xml.end("DBSnapshotAttributesResult").build();
    }

    private String dbInstanceInnerXml(DbInstance i) {
        RdsService.PerformanceInsightsSettings insights = service.effectivePerformanceInsights(i);
        DbEndpoint ep = i.getEndpoint();
        String engineStr = instanceEngine(i);
        String statusStr = statusLabel(reportedStatus(i));

        XmlBuilder xml = new XmlBuilder()
                .elem("DBInstanceIdentifier", i.getDbInstanceIdentifier())
                .elem("DBInstanceStatus", statusStr)
                .elem("Engine", engineStr.toLowerCase())
                .elem("EngineVersion", i.getEngineVersion())
                .elem("LicenseModel", i.getLicenseModel() != null ? i.getLicenseModel() : licenseModel(engineStr))
                .elem("MasterUsername", i.getMasterUsername());
        if (i.getDbName() != null && !i.getDbName().isBlank()) {
            xml.elem("DBName", i.getDbName());
        }
        xml.elem("DBInstanceClass", i.getDbInstanceClass())
           .elem("AllocatedStorage", i.getAllocatedStorage());
        if (ep != null) {
            xml.start("Endpoint")
               .elem("Address", ep.address())
               .elem("Port", ep.port())
               .elem("HostedZoneId", AwsRegionFacts.rdsHostedZoneId(regionResolver.regionOf(i.getDbInstanceArn()))
                       .orElse(UNSOURCED_RDS_HOSTED_ZONE_ID))
               .end("Endpoint");
        }
        RdsService.InstanceCertificate ca = service.instanceCertificate(i);
        xml.elem("CACertificateIdentifier", ca.caIdentifier())
           .start("CertificateDetails").elem("CAIdentifier", ca.caIdentifier());
        if (ca.validTill() != null) {
            xml.elem("ValidTill", ca.validTill().toString());
        }
        xml.end("CertificateDetails");
        xml.elem("IAMDatabaseAuthenticationEnabled", i.isIamDatabaseAuthenticationEnabled())
           .elem("MultiAZ", i.isMultiAz())
           .elem("AutoMinorVersionUpgrade", i.isAutoMinorVersionUpgrade())
           .elem("StorageType", i.getStorageType())
           .elem("Iops", iops(i))
           .elem("StorageThroughput", storageThroughput(i))
           .elem("PubliclyAccessible", i.isPubliclyAccessible())
           .elem("AvailabilityZone", i.getAvailabilityZone() != null ? i.getAvailabilityZone() : defaultZoneOf(i.getDbInstanceArn()));
        String secondaryZone = service.standbyAvailabilityZone(i);
        if (secondaryZone != null) {
            xml.elem("SecondaryAvailabilityZone", secondaryZone);
        }
        xml.elem("PreferredMaintenanceWindow", i.getPreferredMaintenanceWindow() != null
                   ? i.getPreferredMaintenanceWindow() : DbInstanceSettings.DEFAULT_MAINTENANCE_WINDOW)
           .elem("PreferredBackupWindow", i.getPreferredBackupWindow() != null
                   ? i.getPreferredBackupWindow() : DbInstanceSettings.DEFAULT_BACKUP_WINDOW)
           .elem("BackupRetentionPeriod", i.getBackupRetentionPeriod())
           .elem("StorageEncrypted", i.isStorageEncrypted())
           .elem("CopyTagsToSnapshot", i.isCopyTagsToSnapshot())
           .elem("DeletionProtection", i.isDeletionProtection())
           .raw(vpcSecurityGroupsXml(i))
           .raw(dbParameterGroupsXml(i))
           .raw(optionGroupMembershipsXml(i))
           .raw(dbSubnetGroupXml(dbSubnetGroupForInstance(i)))
           .elem("DbiResourceId", i.getDbiResourceId())
           .elem("DBInstanceArn", i.getDbInstanceArn())
           .elem("MonitoringInterval", i.getMonitoringInterval())
           .elem("PerformanceInsightsEnabled", insights.enabled())
           .elem("EngineLifecycleSupport", i.getEngineLifecycleSupport());
        if (i.getBackupRetentionPeriod() > 0) {
            // Point in time restore copies the source's current data, so the latest restorable time is now.
            xml.elem("LatestRestorableTime", Instant.now().toString());
        }
        if (i.getMonitoringRoleArn() != null && !i.getMonitoringRoleArn().isBlank()) {
            xml.elem("MonitoringRoleArn", i.getMonitoringRoleArn());
        }
        if (insights.mode() != null) {
            xml.elem("DatabaseInsightsMode", insights.mode());
        }
        if (insights.enabled()) {
            if (i.getPerformanceInsightsKmsKeyId() != null) {
                xml.elem("PerformanceInsightsKMSKeyId", i.getPerformanceInsightsKmsKeyId());
            }
            xml.elem("PerformanceInsightsRetentionPeriod", insights.retentionDays());
        }
        if (i.getMaxAllocatedStorage() != null) {
            xml.elem("MaxAllocatedStorage", i.getMaxAllocatedStorage());
        }
        if (i.getEnabledCloudwatchLogsExports() != null && !i.getEnabledCloudwatchLogsExports().isEmpty()) {
            xml.start("EnabledCloudwatchLogsExports");
            i.getEnabledCloudwatchLogsExports().forEach(t -> xml.elem("member", t));
            xml.end("EnabledCloudwatchLogsExports");
        }
        if (i.getKmsKeyId() != null && !i.getKmsKeyId().isBlank()) {
            xml.elem("KmsKeyId", i.getKmsKeyId());
        }
        if (i.getMasterUserSecretArn() != null && !i.getMasterUserSecretArn().isBlank()) {
            xml.start("MasterUserSecret")
                    .elem("SecretArn", i.getMasterUserSecretArn())
                    .elem("SecretStatus", i.getMasterUserSecretStatus() == null ? "active" : i.getMasterUserSecretStatus());
            if (i.getMasterUserSecretKmsKeyId() != null && !i.getMasterUserSecretKmsKeyId().isBlank()) {
                xml.elem("KmsKeyId", i.getMasterUserSecretKmsKeyId());
            }
            xml.end("MasterUserSecret");
        }
        if (i.getDbClusterIdentifier() != null && !i.getDbClusterIdentifier().isBlank()) {
            xml.elem("DBClusterIdentifier", i.getDbClusterIdentifier())
                    .elem("PromotionTier", i.getPromotionTier());
        }
        xml.raw(readReplicaXml(i));
        writeAssociatedRoles(xml, i.getAssociatedRoles(), "DBInstanceRole");
        xml.start("TagList");
        writeTags(xml, i.getTags());
        xml.end("TagList");
        return xml.build();
    }

    /**
     * The replication links as DescribeDBInstances reports them: the replica list is always
     * present (empty on a standalone), the source and the "read replication" status entry only
     * on a replica. Message is blank unless the entry reports an error, and terminated (the
     * cross-Region source is gone) is the one non-normal state modelled.
     */
    private static String readReplicaXml(DbInstance i) {
        XmlBuilder xml = new XmlBuilder();
        if (i.hasReadReplicaSource()) {
            xml.elem("ReadReplicaSourceDBInstanceIdentifier", i.getReadReplicaSourceDbInstanceIdentifier());
        }
        xml.raw(automatedBackupReplicationsXml(i));
        xml.start("ReadReplicaDBInstanceIdentifiers");
        for (String replicaId : i.getReadReplicaDbInstanceIdentifiers()) {
            xml.elem("ReadReplicaDBInstanceIdentifier", replicaId);
        }
        xml.end("ReadReplicaDBInstanceIdentifiers");
        if (i.hasReadReplicaSource()) {
            String status = i.getReadReplicationStatus() != null
                    ? i.getReadReplicationStatus() : RdsService.READ_REPLICATION_REPLICATING;
            xml.start("StatusInfos")
                    .start("DBInstanceStatusInfo")
                    .elem("StatusType", "read replication")
                    .elem("Normal", RdsService.READ_REPLICATION_REPLICATING.equals(status))
                    .elem("Status", status)
                    .elem("Message", "")
                    .end("DBInstanceStatusInfo")
                    .end("StatusInfos");
        }
        return xml.build();
    }

    /** Iops as Describe reports it: on io1, io2 and gp3, the stored value, else the gp3 baseline. */
    static String iops(DbInstance i) {
        String type = i.getStorageType();
        boolean gp3 = "gp3".equals(type);
        if (!gp3 && !"io1".equals(type) && !"io2".equals(type)) {
            return null;
        }
        if (i.getIops() != null) {
            return i.getIops().toString();
        }
        return gp3 ? (gp3BaselineSteppedUp(i) ? "12000" : "3000") : null;
    }

    /** StorageThroughput as Describe reports it: on gp3 the stored value, else the baseline; 0 on any other type. */
    private static String storageThroughput(DbInstance i) {
        if (!"gp3".equals(i.getStorageType())) {
            return "0";
        }
        if (i.getStorageThroughput() != null) {
            return i.getStorageThroughput().toString();
        }
        return gp3BaselineSteppedUp(i) ? "500" : "125";
    }

    /**
     * Whether the gp3 baseline has stepped up from 3000 IOPS / 125 MiB/s to 12000 / 500: at 400 GiB
     * (Db2, MariaDB, MySQL, PostgreSQL) or 200 GiB (Oracle), never on SQL Server.
     * https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/CHAP_Storage.html#gp3-storage
     */
    private static boolean gp3BaselineSteppedUp(DbInstance i) {
        String engine = instanceEngine(i);
        int threshold = engine.startsWith("sqlserver") ? Integer.MAX_VALUE : engine.startsWith("oracle") ? 200 : 400;
        return i.getAllocatedStorage() >= threshold;
    }

    private String vpcSecurityGroupsXml(DbInstance i) {
        List<String> groupIds = i.getVpcSecurityGroupIds();
        if (groupIds.isEmpty()) {
            groupIds = service.defaultVpcSecurityGroupIds(i);
        }
        if (groupIds.isEmpty()) {
            groupIds = List.of("sg-00000000");
        }
        return vpcSecurityGroupsXml(groupIds);
    }

    private String vpcSecurityGroupsXml(List<String> vpcSecurityGroupIds) {
        XmlBuilder xml = new XmlBuilder().start("VpcSecurityGroups");
        for (String groupId : vpcSecurityGroupIds) {
            xml.start("VpcSecurityGroupMembership")
                    .elem("VpcSecurityGroupId", groupId)
                    .elem("Status", "active")
                    .end("VpcSecurityGroupMembership");
        }
        return xml.end("VpcSecurityGroups").build();
    }

    private static List<String> vpcSecurityGroupIds(MultivaluedMap<String, String> params) {
        List<String> values = memberList(params, "VpcSecurityGroupIds");
        if (values.isEmpty() && hasMemberKeys(params, "VpcSecurityGroupIds")) {
            throw new AwsException("InvalidParameterValue",
                    "VpcSecurityGroupIds must contain at least one non-empty VpcSecurityGroupId.", 400);
        }
        return values;
    }

    private static String dbParameterGroupsXml(DbInstance instance) {
        String name = dbParameterGroupName(instance);

        XmlBuilder xml = new XmlBuilder().start("DBParameterGroups");
        xml.start("DBParameterGroup")
           .elem("DBParameterGroupName", name)
           .elem("ParameterApplyStatus", "in-sync")
           .end("DBParameterGroup");
        return xml.end("DBParameterGroups").build();
    }

    private static String dbParameterGroupName(DbInstance instance) {
        String name = instance.getParameterGroupName();
        if (name != null && !name.isBlank()) {
            return name;
        }

        // older state records name SQL Server without an edition; the catalogue runs Standard
        String engine = instanceEngine(instance).equals("sqlserver") ? "sqlserver-se" : instanceEngine(instance);
        String version = dbEngineMajorVersion(instance, engine);
        // AWS writes the Oracle, SQL Server and Db2 families with a hyphen: oracle-ee-19, sqlserver-se-15.0
        boolean hyphenated = !version.isEmpty() && isHyphenatedFamilyEngine(engine);
        return "default." + (engine.isEmpty() ? "unknown" : engine) + (hyphenated ? "-" : "") + version;
    }

    private static boolean isHyphenatedFamilyEngine(String engine) {
        return engine.matches("(?:custom-)?(?:oracle|sqlserver|db2)-.*");
    }

    /**
     * AWS uses major.minor for the MySQL family's default parameter group name
     * (e.g. {@code default.aurora-mysql8.0}), but only the major version for the
     * Postgres family ({@code default.aurora-postgresql16}).
     */
    private static String dbEngineMajorVersion(DbInstance instance, String engine) {
        String engineVersion = instance.getEngineVersion();
        if ((engineVersion == null || engineVersion.isBlank()) && instance.getEngine() != null) {
            engineVersion = defaultEngineVersion(engine);
        }
        if (engineVersion == null || engineVersion.isBlank()) {
            return "";
        }

        String trimmed = engineVersion.trim();
        int end = 0;
        while (end < trimmed.length() && Character.isDigit(trimmed.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return "";
        }
        boolean mysqlFamily = engine.contains("mysql") || engine.equals("mariadb");
        boolean majorMinor = mysqlFamily || (isHyphenatedFamilyEngine(engine) && !engine.contains("oracle-"));
        if (!majorMinor || end >= trimmed.length() || trimmed.charAt(end) != '.') {
            // a bare major (EngineVersion=8) has no family of its own: report the catalogue's, which resolves
            return mysqlFamily ? catalogueMajorMinor(engine, trimmed.substring(0, end)) : trimmed.substring(0, end);
        }
        int minorEnd = end + 1;
        while (minorEnd < trimmed.length() && Character.isDigit(trimmed.charAt(minorEnd))) {
            minorEnd++;
        }
        if (minorEnd == end + 1) {
            return trimmed.substring(0, end);
        }
        String minor = trimmed.substring(end + 1, minorEnd);
        // SQL Server writes its minor as 00; the family is sqlserver-se-15.0
        return engine.contains("sqlserver-")
                ? trimmed.substring(0, end) + "." + minor.replaceFirst("^0+(?=\\d)", "")
                : trimmed.substring(0, minorEnd);
    }

    /** The major.minor the catalogue lists for a bare major, its default one first; the major when none. */
    private static String catalogueMajorMinor(String engine, String major) {
        String catalogued = engine.equals("aurora") ? "aurora-mysql" : engine;
        return RdsEngineCatalog.VERSIONS.stream()
                .filter(v -> v.engine().equals(catalogued) && RdsEngineCatalog.versionMatches(v.version(), major))
                .min(Comparator.comparing(v -> !v.isDefault()))
                .map(RdsEngineCatalog.EngineVersion::majorVersion)
                .orElse(major);
    }

    private static void writeTags(XmlBuilder xml, Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        tags.forEach((key, value) -> xml.start("Tag")
                .elem("Key", key)
                .elem("Value", value)
                .end("Tag"));
    }

    /**
     * The cluster's DB cluster parameter group, or the engine's default group when it was created
     * without one, as AWS reports it. Null when the engine has no default group that
     * DescribeDBClusterParameterGroups lists.
     */
    private String dbClusterParameterGroupName(DbCluster cluster, String engine) {
        String name = cluster.getParameterGroupName();
        if (name != null && !name.isBlank()) {
            return name;
        }
        String defaultGroup;
        try {
            defaultGroup = "default." + service.expectedClusterParameterGroupFamily(engine, cluster.getEngineVersion());
        } catch (AwsException e) {
            return null;
        }
        return service.isManagedClusterParameterGroup(defaultGroup) ? defaultGroup : null;
    }

    String dbClusterXml(DbCluster c) {
        return new XmlBuilder().start("DBCluster").raw(dbClusterInnerXml(c)).end("DBCluster").build();
    }

    private String dbClusterInnerXml(DbCluster c) {
        DbEndpoint ep = c.getEndpoint();
        DbEndpoint readerEp = c.getReaderEndpoint();
        String engineStr = c.getEngineIdentifier() != null
                ? c.getEngineIdentifier()
                : c.getEngine() != null ? c.getEngine().name() : "";
        String statusStr = c.getStatus() != null ? statusLabel(c.getStatus()) : "available";

        XmlBuilder xml = new XmlBuilder()
                .elem("DBClusterIdentifier", c.getDbClusterIdentifier())
                .elem("Status", statusStr)
                .elem("Engine", engineStr.toLowerCase())
                .elem("EngineVersion", c.getEngineVersion())
                .elem("EngineMode", c.getEngineMode() != null ? c.getEngineMode() : "provisioned")
                .elem("MasterUsername", c.getMasterUsername());
        if (c.getDatabaseName() != null && !c.getDatabaseName().isBlank()) {
            xml.elem("DatabaseName", c.getDatabaseName());
        }
        if (ep != null) {
            xml.elem("Endpoint", ep.address())
               .elem("Port", ep.port());
        }
        xml.elem("HostedZoneId", AwsRegionFacts.rdsHostedZoneId(regionResolver.regionOf(c.getDbClusterArn()))
                .orElse(UNSOURCED_RDS_HOSTED_ZONE_ID));
        if (readerEp != null) {
            xml.elem("ReaderEndpoint", readerEp.address());
        }
        if (c.getCreatedAt() != null) {
            // The restorable window runs from creation to now; see RestoreDBClusterToPointInTime.
            xml.elem("EarliestRestorableTime", c.getCreatedAt().toString())
               .elem("LatestRestorableTime", Instant.now().toString());
        }
        xml.elem("IAMDatabaseAuthenticationEnabled", c.isIamDatabaseAuthenticationEnabled())
           .elem("HttpEndpointEnabled", c.isHttpEndpointEnabled())
           .elem("MultiAZ", c.isMultiAz())
           .elem("StorageEncrypted", c.isStorageEncrypted())
           .elem("BackupRetentionPeriod", c.getBackupRetentionPeriod())
           .elem("DeletionProtection", c.isDeletionProtection())
           .elem("CopyTagsToSnapshot", c.isCopyTagsToSnapshot())
           .elem("KmsKeyId", c.getKmsKeyId());
        // A Multi-AZ DB cluster's instances, as CreateDBCluster gave them.
        if (c.getDbClusterInstanceClass() != null) {
            xml.elem("DBClusterInstanceClass", c.getDbClusterInstanceClass());
        }
        if (c.getAllocatedStorage() != null) {
            xml.elem("AllocatedStorage", c.getAllocatedStorage());
        }
        if (c.getStorageType() != null) {
            xml.elem("StorageType", c.getStorageType());
        }
        if (c.getIops() != null) {
            xml.elem("Iops", c.getIops());
        }
        xml.start("AvailabilityZones");
        for (String zone : service.clusterAvailabilityZones(c)) {
            xml.elem("AvailabilityZone", zone);
        }
        xml.end("AvailabilityZones")
           .elem("PreferredMaintenanceWindow", c.getPreferredMaintenanceWindow() != null
                   ? c.getPreferredMaintenanceWindow() : BackupWindows.DEFAULT_MAINTENANCE_WINDOW)
           .elem("PreferredBackupWindow", c.getPreferredBackupWindow() != null
                   ? c.getPreferredBackupWindow() : BackupWindows.DEFAULT_BACKUP_WINDOW)
           .raw(vpcSecurityGroupsXml(c.getVpcSecurityGroupIds()))
           .elem("MonitoringInterval", c.getMonitoringInterval());
        if (c.getMonitoringRoleArn() != null && !c.getMonitoringRoleArn().isBlank()) {
            xml.elem("MonitoringRoleArn", c.getMonitoringRoleArn());
        }
        xml.elem("PerformanceInsightsEnabled", c.isPerformanceInsightsEnabled());
        if (c.isPerformanceInsightsEnabled() && c.getPerformanceInsightsRetentionPeriod() != null) {
            xml.elem("PerformanceInsightsRetentionPeriod", c.getPerformanceInsightsRetentionPeriod());
        }
        if (c.getDatabaseInsightsMode() != null) {
            xml.elem("DatabaseInsightsMode", c.getDatabaseInsightsMode());
        }
        xml.elem("DBSubnetGroup", c.getDbSubnetGroupName() != null ? c.getDbSubnetGroupName() : "default");
        String clusterParameterGroup = dbClusterParameterGroupName(c, engineStr);
        if (clusterParameterGroup != null) {
            xml.elem("DBClusterParameterGroup", clusterParameterGroup);
        }
        xml.elem("DbClusterResourceId", c.getDbClusterResourceId())
           .elem("DBClusterArn", c.getDbClusterArn());
        if (c.getMasterUserSecretArn() != null && !c.getMasterUserSecretArn().isBlank()) {
            xml.start("MasterUserSecret")
                    .elem("SecretArn", c.getMasterUserSecretArn())
                    .elem("SecretStatus", c.getMasterUserSecretStatus() == null ? "active" : c.getMasterUserSecretStatus());
            if (c.getMasterUserSecretKmsKeyId() != null && !c.getMasterUserSecretKmsKeyId().isBlank()) {
                xml.elem("KmsKeyId", c.getMasterUserSecretKmsKeyId());
            }
            xml.end("MasterUserSecret");
        }
        if (c.getServerlessV2MinCapacity() != null || c.getServerlessV2MaxCapacity() != null) {
            xml.start("ServerlessV2ScalingConfiguration");
            if (c.getServerlessV2MinCapacity() != null) {
                xml.elem("MinCapacity", String.valueOf(c.getServerlessV2MinCapacity()));
            }
            if (c.getServerlessV2MaxCapacity() != null) {
                xml.elem("MaxCapacity", String.valueOf(c.getServerlessV2MaxCapacity()));
            }
            if (c.getServerlessV2SecondsUntilAutoPause() != null) {
                xml.elem("SecondsUntilAutoPause", String.valueOf(c.getServerlessV2SecondsUntilAutoPause()));
            }
            xml.end("ServerlessV2ScalingConfiguration");
        }
        if (c.getGlobalClusterIdentifier() != null && !c.getGlobalClusterIdentifier().isBlank()) {
            xml.elem("GlobalClusterIdentifier", c.getGlobalClusterIdentifier());
        }
        if (c.getEnabledCloudwatchLogsExports() != null && !c.getEnabledCloudwatchLogsExports().isEmpty()) {
            xml.start("EnabledCloudwatchLogsExports");
            c.getEnabledCloudwatchLogsExports().forEach(type -> xml.elem("member", type));
            xml.end("EnabledCloudwatchLogsExports");
        }
        xml.start("DBClusterMembers");
        if (c.getDbClusterMembers() != null) {
            String writer = c.resolveWriterIdentifier();
            for (String memberId : c.getDbClusterMembers()) {
                xml.start("member")
                   .elem("DBInstanceIdentifier", memberId)
                   .elem("IsClusterWriter", memberId.equals(writer))
                   .elem("PromotionTier", service.clusterMemberPromotionTier(c, memberId))
                   .end("member");
            }
        }
        xml.end("DBClusterMembers");
        writeAssociatedRoles(xml, c.getAssociatedRoles(), "DBClusterRole");
        xml.start("TagList");
        writeTags(xml, c.getTags());
        xml.end("TagList");
        return xml.build();
    }

    /** {@code AssociatedRoles}, each entry named as the model names it for the resource. */
    private static void writeAssociatedRoles(XmlBuilder xml, List<DbRoleAssociation> roles, String elementName) {
        xml.start("AssociatedRoles");
        for (DbRoleAssociation role : roles) {
            xml.start(elementName).elem("RoleArn", role.getRoleArn());
            if (role.getFeatureName() != null) {
                xml.elem("FeatureName", role.getFeatureName());
            }
            xml.elem("Status", role.getStatus()).end(elementName);
        }
        xml.end("AssociatedRoles");
    }

    private String paramGroupXml(DbParameterGroup g) {
        return new XmlBuilder().start("DBParameterGroup").raw(paramGroupInnerXml(g)).end("DBParameterGroup").build();
    }

    private String dbSubnetGroupXml(DbSubnetGroup g) {
        return new XmlBuilder().start("DBSubnetGroup").raw(dbSubnetGroupInnerXml(g)).end("DBSubnetGroup").build();
    }

    private String dbSubnetGroupInnerXml(DbSubnetGroup g) {
        XmlBuilder xml = new XmlBuilder()
                .elem("DBSubnetGroupName", g.getDbSubnetGroupName())
                .elem("DBSubnetGroupDescription", g.getDescription())
                .elem("VpcId", g.getVpcId() != null ? g.getVpcId() : "vpc-00000000")
                .elem("SubnetGroupStatus", g.getSubnetGroupStatus() != null ? g.getSubnetGroupStatus() : "Complete")
                .elem("DBSubnetGroupArn", g.getDbSubnetGroupArn())
                .start("Subnets");
        for (String subnetId : g.getSubnetIds()) {
            String az = g.getSubnetAvailabilityZones().get(subnetId);
            xml.start("Subnet")
               .elem("SubnetIdentifier", subnetId)
               .start("SubnetAvailabilityZone")
                 .elem("Name", az != null ? az : defaultZoneOf(g.getDbSubnetGroupArn()))
               .end("SubnetAvailabilityZone")
               .elem("SubnetStatus", "Active")
               .end("Subnet");
        }
        return xml.end("Subnets").build();
    }

    /** The zone a record with none reports: the default zone of the Region its ARN names. */
    private String defaultZoneOf(String arn) {
        return AvailabilityZones.defaultForArn(arn, config);
    }

    private DbSubnetGroup dbSubnetGroupForInstance(DbInstance instance) {
        String groupName = instance.getDbSubnetGroupName();
        if (groupName == null || groupName.isBlank() || "default".equalsIgnoreCase(groupName)) {
            return fallbackSubnetGroup(instance, "default", "default subnet group");
        }
        return service.getDbSubnetGroup(groupName, regionResolver.regionOf(instance.getDbInstanceArn()));
    }

    private DbSubnetGroup fallbackSubnetGroup(DbInstance instance, String name, String description) {
        DbSubnetGroup fallback = new DbSubnetGroup();
        fallback.setDbSubnetGroupName(name);
        fallback.setDescription(description);
        fallback.setVpcId(instance.getVpcId() != null ? instance.getVpcId() : "vpc-00000000");
        fallback.setSubnetGroupStatus("Complete");
        fallback.setDbSubnetGroupArn(subnetGroupArnForInstance(instance, name));
        Map<String, String> zones = instance.getSubnetAvailabilityZones();
        if (!zones.isEmpty()) {
            fallback.setSubnetIds(List.copyOf(zones.keySet()));
            fallback.setSubnetAvailabilityZones(zones);
        } else {
            fallback.setSubnetIds(List.of("subnet-00000000"));
            fallback.setSubnetAvailabilityZones(Map.of("subnet-00000000", defaultZoneOf(instance.getDbInstanceArn())));
        }
        return fallback;
    }

    private static String subnetGroupArnForInstance(DbInstance instance, String name) {
        String arn = instance.getDbInstanceArn();
        if (!AwsArnUtils.isArn(arn)) {
            return null;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return new AwsArnUtils.Arn(parsed.partition(), parsed.service(), parsed.region(), parsed.accountId(),
                "subgrp:" + name).toString();
    }

    private String paramGroupInnerXml(DbParameterGroup g) {
        return new XmlBuilder()
                .elem("DBParameterGroupName", g.getDbParameterGroupName())
                .elem("DBParameterGroupFamily", g.getDbParameterGroupFamily())
                .elem("Description", g.getDescription())
                .elem("DBParameterGroupArn", g.getDbParameterGroupArn())
                .build();
    }

    private String optionGroupXml(OptionGroup g) {
        return new XmlBuilder().start("OptionGroup").raw(optionGroupInnerXml(g)).end("OptionGroup").build();
    }

    private String optionGroupInnerXml(OptionGroup g) {
        XmlBuilder xml = new XmlBuilder()
                .elem("OptionGroupName", g.getOptionGroupName())
                .elem("OptionGroupDescription", g.getOptionGroupDescription())
                .elem("EngineName", g.getEngineName())
                .elem("MajorEngineVersion", g.getMajorEngineVersion())
                .start("Options");
        for (OptionGroupOption option : g.getOptions()) {
            xml.start("Option").raw(optionInnerXml(option)).end("Option");
        }
        return xml.end("Options")
                .elem("AllowsVpcAndNonVpcInstanceMemberships",
                        g.isAllowsVpcAndNonVpcInstanceMemberships())
                .elem("OptionGroupArn", g.getOptionGroupArn())
                .build();
    }

    private String optionInnerXml(OptionGroupOption o) {
        XmlBuilder xml = new XmlBuilder()
                .elem("OptionName", o.getOptionName())
                .elem("OptionDescription", o.getOptionDescription())
                .elem("OptionVersion", o.getOptionVersion());
        if (o.getPort() != null) {
            xml.elem("Port", o.getPort().longValue());
        }
        xml.elem("Persistent", o.isPersistent())
           .elem("Permanent", o.isPermanent())
           .start("OptionSettings");
        for (Map.Entry<String, String> setting : o.getOptionSettings().entrySet()) {
            xml.start("OptionSetting")
               .elem("Name", setting.getKey())
               .elem("Value", setting.getValue())
               .elem("IsModifiable", true)
               .elem("IsCollection", false)
               .end("OptionSetting");
        }
        xml.end("OptionSettings").start("VpcSecurityGroupMemberships");
        for (String securityGroupId : o.getVpcSecurityGroupMemberships()) {
            xml.start("VpcSecurityGroupMembership")
               .elem("VpcSecurityGroupId", securityGroupId)
               .elem("Status", "active")
               .end("VpcSecurityGroupMembership");
        }
        xml.end("VpcSecurityGroupMemberships").start("DBSecurityGroupMemberships");
        for (String securityGroupName : o.getDbSecurityGroupMemberships()) {
            xml.start("DBSecurityGroup")
               .elem("DBSecurityGroupName", securityGroupName)
               .elem("Status", "authorized")
               .end("DBSecurityGroup");
        }
        return xml.end("DBSecurityGroupMemberships").build();
    }

    private static String optionGroupMembershipsXml(DbInstance instance) {
        return new XmlBuilder().start("OptionGroupMemberships")
                .start("OptionGroupMembership")
                  .elem("OptionGroupName", instanceOptionGroupName(instance))
                  .elem("Status", "in-sync")
                .end("OptionGroupMembership")
                .end("OptionGroupMemberships")
                .build();
    }

    private static String instanceOptionGroupName(DbInstance instance) {
        String name = instance.getOptionGroupName();
        if (name != null && !name.isBlank()) {
            return name;
        }
        String engine = instance.getEngine() != null
                ? instance.getEngine().name().toLowerCase()
                : "unknown";
        String majorVersion = optionGroupMajorVersion(instance);
        return majorVersion.isEmpty()
                ? "default:" + engine
                : RdsService.defaultOptionGroupName(engine, majorVersion);
    }

    private static String optionGroupMajorVersion(DbInstance instance) {
        String engineVersion = instance.getEngineVersion();
        if ((engineVersion == null || engineVersion.isBlank()) && instance.getEngine() != null) {
            engineVersion = defaultEngineVersion(instance.getEngine().name());
        }
        String engine = instance.getEngine() == null ? null : instance.getEngine().name();
        return RdsService.optionGroupMajorVersion(engine, engineVersion);
    }

    private String clusterParamGroupXml(DbClusterParameterGroup g) {
        return new XmlBuilder().start("DBClusterParameterGroup").raw(clusterParamGroupInnerXml(g)).end("DBClusterParameterGroup").build();
    }

    private String clusterParamGroupInnerXml(DbClusterParameterGroup g) {
        return new XmlBuilder()
                .elem("DBClusterParameterGroupName", g.getDbClusterParameterGroupName())
                .elem("DBParameterGroupFamily", g.getDbParameterGroupFamily())
                .elem("Description", g.getDescription())
                .elem("DBClusterParameterGroupArn", g.getDbClusterParameterGroupArn())
                .build();
    }

    /** An available instance whose database refused its parameter group reports incompatible-parameters, as on AWS. */
    private DbInstanceStatus reportedStatus(DbInstance instance) {
        DbInstanceStatus status = instance.getStatus() != null ? instance.getStatus() : DbInstanceStatus.AVAILABLE;
        return status == DbInstanceStatus.AVAILABLE && service.databaseRefusedParameterGroup(instance)
                ? DbInstanceStatus.INCOMPATIBLE_PARAMETERS : status;
    }

    private String statusLabel(DbInstanceStatus status) {
        return switch (status) {
            case CREATING -> "creating";
            case AVAILABLE -> "available";
            case DELETING -> "deleting";
            case REBOOTING -> "rebooting";
            case MODIFYING -> "modifying";
            case FAILED -> "failed";
            case STOPPING -> "stopping";
            case STOPPED -> "stopped";
            case STARTING -> "starting";
            case INCOMPATIBLE_PARAMETERS -> "incompatible-parameters";
        };
    }

    /**
     * Extracts the first value for a named filter from RDS Query API encoded params:
     * {@code Filters.Filter.N.Name=filterName} / {@code Filters.Filter.N.Values.Value.1=value}.
     * Returns null if no matching filter is present.
     */
    private static final String DOCDB_ENGINE = "docdb";
    private static final String NEPTUNE_ENGINE = "neptune";

    /**
     * Every engine name the RDS family knows (the CreateDBInstance / CreateDBCluster lists in the
     * API reference, plus DocumentDB and Neptune, which share the API and whose records the list
     * form merges in). A live account refuses an {@code engine} filter naming anything else, and
     * answers an empty list for a known engine it holds nothing of — including ones Floci cannot
     * create.
     */
    private static final Set<String> KNOWN_ENGINES = Set.of(
            "aurora", "aurora-mysql", "aurora-postgresql", "mysql", "mariadb", "postgres",
            "custom-oracle-ee", "custom-oracle-ee-cdb", "custom-oracle-se2", "custom-oracle-se2-cdb",
            "custom-sqlserver-dev", "custom-sqlserver-ee", "custom-sqlserver-se", "custom-sqlserver-web",
            "db2-ae", "db2-se", "oracle-ee", "oracle-ee-cdb", "oracle-se2", "oracle-se2-cdb",
            "sqlserver-ee", "sqlserver-ex", "sqlserver-se", "sqlserver-web",
            DOCDB_ENGINE, NEPTUNE_ENGINE);

    /** The {@code engine} filter, lower-cased: a live account matches engine names case-insensitively. */
    private static List<String> engineFilter(MultivaluedMap<String, String> params) {
        List<String> engines = extractRdsFilterValues(params, "engine").stream().map(String::toLowerCase).toList();
        for (String engine : engines) {
            if (!KNOWN_ENGINES.contains(engine)) {
                throw new AwsException("InvalidParameterValue", "Unrecognized engine name: " + engine, 400);
            }
        }
        return engines;
    }

    /** The Engine DescribeDBClusters reports of a DB cluster. */
    static String clusterEngine(DbCluster c) {
        String engine = c.getEngineIdentifier() != null
                ? c.getEngineIdentifier()
                : c.getEngine() != null ? c.getEngine().name() : "";
        return engine.toLowerCase();
    }

    /**
     * The engine name AWS reports for the instance: the one the request gave (an Aurora member
     * says aurora-postgresql, not postgres), or the enum for a record persisted before it was kept.
     */
    static String instanceEngine(DbInstance i) {
        if (i.getEngineIdentifier() != null && !i.getEngineIdentifier().isBlank()) {
            return i.getEngineIdentifier().toLowerCase();
        }
        return i.getEngine() != null ? i.getEngine().name().toLowerCase() : "";
    }

    private static String extractRdsFilterValue(MultivaluedMap<String, String> params, String filterName) {
        List<String> values = extractRdsFilterValues(params, filterName);
        return values.isEmpty() ? null : values.getFirst();
    }

    /**
     * Extracts all values for a named RDS filter. Values within one filter use
     * AWS OR semantics and are encoded as {@code Values.Value.N}.
     */
    private static List<String> extractRdsFilterValues(MultivaluedMap<String, String> params, String filterName) {
        for (int i = 1; ; i++) {
            String name = params.getFirst("Filters.Filter." + i + ".Name");
            if (name == null) {
                break;
            }
            if (filterName.equals(name)) {
                ArrayList<String> values = new ArrayList<>();
                for (int valueIndex = 1; ; valueIndex++) {
                    String value = params.getFirst("Filters.Filter." + i + ".Values.Value." + valueIndex);
                    if (value == null) {
                        break;
                    }
                    if (!value.isBlank()) {
                        values.add(value);
                    }
                }
                return List.copyOf(values);
            }
        }
        return List.of();
    }

    private static List<String> memberList(MultivaluedMap<String, String> params, String baseName) {
        return AwsQueryLists.values(params, baseName, memberName(baseName));
    }

    private static boolean hasMemberKeys(MultivaluedMap<String, String> params, String baseName) {
        Pattern keys = AwsQueryLists.memberKeys(baseName, memberName(baseName));
        return params.keySet().stream().anyMatch(key -> keys.matcher(key).matches());
    }

    /** The name the list {@code baseName}'s shape gives its members, or null for a list whose shape names none. */
    private static String memberName(String baseName) {
        return switch (baseName) {
            case "SubnetIds" -> "SubnetIdentifier";
            case "VpcSecurityGroupIds" -> "VpcSecurityGroupId";
            case "SourceIds" -> "SourceId";
            case "EventCategories" -> "EventCategory";
            case "OptionsToRemove" -> "OptionName";
            case "ValuesToAdd", "ValuesToRemove" -> "AttributeValue";
            default -> {
                // Option configurations nest their membership lists under an indexed prefix,
                // so the alternate member names have to be matched on the suffix.
                if (baseName.endsWith("VpcSecurityGroupMemberships")) {
                    yield "VpcSecurityGroupId";
                }
                if (baseName.endsWith("DBSecurityGroupMemberships")) {
                    yield "DBSecurityGroupName";
                }
                yield null;
            }
        };
    }

    private static List<DbProxyAuth> parseProxyAuth(MultivaluedMap<String, String> params) {
        List<DbProxyAuth> auth = new ArrayList<>();
        for (int index = 1; ; index++) {
            String prefix = "Auth.member." + index + ".";
            String authScheme = params.getFirst(prefix + "AuthScheme");
            String secretArn = params.getFirst(prefix + "SecretArn");
            String iamAuth = params.getFirst(prefix + "IAMAuth");
            String passwordType = params.getFirst(prefix + "ClientPasswordAuthType");
            String description = params.getFirst(prefix + "Description");
            String userName = params.getFirst(prefix + "UserName");
            if (authScheme == null && secretArn == null && iamAuth == null
                    && passwordType == null && description == null && userName == null) {
                break;
            }
            DbProxyAuth entry = new DbProxyAuth(
                    authScheme, secretArn, iamAuth, passwordType, description);
            entry.setUserName(userName);
            auth.add(entry);
        }
        return auth;
    }

    private static boolean hasProxyAuthKeys(MultivaluedMap<String, String> params) {
        return params.keySet().stream().anyMatch(key -> key.startsWith("Auth.member."));
    }

    private static Boolean parseOptionalBoolean(
            MultivaluedMap<String, String> params, String parameterName) {
        String value = params.getFirst(parameterName);
        if (value == null) {
            return null;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new AwsException("InvalidParameterValue",
                parameterName + " must be true or false.", 400);
    }

    private static Integer parseOptionalInteger(
            MultivaluedMap<String, String> params, String parameterName) {
        String value = params.getFirst(parameterName);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue",
                    parameterName + " must be an integer.", 400);
        }
    }

    private static Map<String, String> parseTags(MultivaluedMap<String, String> params) {
        Map<String, String> tags = new LinkedHashMap<>();
        readTags(params, "Tags.member", tags);
        readTags(params, "Tags.Tag", tags);
        readTags(params, "Tag", tags);
        return tags;
    }

    private static void readTags(MultivaluedMap<String, String> params, String prefix, Map<String, String> tags) {
        for (int i = 1; ; i++) {
            String key = params.getFirst(prefix + "." + i + ".Key");
            if (key == null) {
                break;
            }
            // A key given without a value is stored as an empty value, as AWS stores it —
            // a null would also break the immutable copy the read hands back.
            String value = params.getFirst(prefix + "." + i + ".Value");
            tags.put(key, value == null ? "" : value);
        }
    }

    private static int parseIntSafe(String value, int defaultValue) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** The catalogue's default for the engine, or {@code 1.0} for an engine it does not list. */
    private static String defaultEngineVersion(String engine) {
        String version = RdsEngineCatalog.defaultVersion(engine);
        return version != null ? version : "1.0";
    }
}
